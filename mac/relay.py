"""Local 127.0.0.1 HTTP proxy relay that pins TLS to the paired phone and falls back direct."""

from __future__ import annotations

import base64
import contextlib
import socket
import socketserver
import threading
import time
import urllib.parse
from collections.abc import Callable
from dataclasses import dataclass
from typing import Any

from dns_relay import open_direct_socket
from phone_client import open_pinned_tls_socket, probe_direct_tls, read_http_head
from platform_support import IS_WINDOWS
from traffic_rules import RouteDecision
from upstream_store import open_upstream_tunnel

DEFAULT_RELAY_PORT = 8767
_BUFFER_SIZE = 16384
TUNNEL_IDLE_SECONDS = 300.0  # no data either way for this long: close, so a frozen phone cannot hang a tunnel forever
_HEAD_TIMEOUT_SECS = 30.0


@dataclass(frozen=True)
class RelayTarget:
    active: bool
    phone_ip: str
    proxy_port: int
    cert_fp: str
    token: str


@dataclass
class RelayPolicyHooks:
    decide_route: Callable[[str], RouteDecision]
    record_bytes: Callable[[str, int], None]
    should_probe: Callable[[str], bool]
    mark_probed: Callable[[str], None]
    on_auto_blocked: Callable[[str, str], Any]
    direct_connector: Callable[[tuple[str, int], float], socket.socket] = socket.create_connection
    direct_prober: Callable[[str, int], tuple[bool, str]] = probe_direct_tls
    sync_probe: bool = False
    on_refused: Callable[[str], None] = lambda host: None
    resolve_private_dns: Callable[[str], tuple[list[str], str] | None] = lambda _host: None
    record_decision: Callable[[str, str, str, str, str], None] = lambda _h, _c, _r, _m, _d: None
    resolve_upstream: Callable[[str], dict[str, Any] | None] = lambda _host: None


def _parse_int_port(port_str: str) -> int | None:
    try:
        port = int(port_str)
    except ValueError:
        return None
    return port if 1 <= port <= 65535 else None


def _parse_bracketed_host_port(target: str, default_port: int) -> tuple[str, int] | None:
    end = target.find("]")
    host = target[1:end] if end > 0 else ""
    if not host:
        return None
    rest = target[end + 1 :]
    if not rest.startswith(":"):
        return (host, default_port) if not rest else None
    port = _parse_int_port(rest[1:])
    return None if port is None else (host, port)


def _parse_host_port(target: str, default_port: int) -> tuple[str, int] | None:
    if not target:
        return None
    if target.startswith("["):
        return _parse_bracketed_host_port(target, default_port)
    if ":" not in target:
        return target, default_port
    host, port_str = target.rsplit(":", 1)
    if not host:
        return None
    port = _parse_int_port(port_str)
    return None if port is None else (host, port)


def _read_request_head(sock: socket.socket) -> tuple[str, list[str], bytes] | None:
    buf = bytearray()
    sock_to = sock.gettimeout()
    deadline = time.monotonic() + (sock_to if sock_to and sock_to > 0 else _HEAD_TIMEOUT_SECS)
    while b"\r\n\r\n" not in buf:
        if time.monotonic() > deadline:
            raise TimeoutError("Timed out reading request headers")
        chunk = sock.recv(4096)
        if not chunk:
            return None
        buf.extend(chunk)
        if len(buf) > 65536:
            raise OSError("Request headers too large")
    sep = buf.find(b"\r\n\r\n")
    head = bytes(buf[:sep]).decode("iso-8859-1")
    rest = bytes(buf[sep + 4 :])
    lines = head.split("\r\n")
    if not lines or not lines[0]:
        return None
    return lines[0], lines[1:], rest


def _shutdown_tcp(sock: socket.socket, how: int) -> None:
    # Not sock.shutdown(): on an SSLSocket that drops TLS state, so the other
    # pump thread's next recv() would hand raw ciphertext to the client.
    with contextlib.suppress(OSError):
        socket.socket.shutdown(sock, how)


class _IdleClock:
    """Shared by both pump threads of one tunnel: the last time data moved in either direction."""

    def __init__(self) -> None:
        self.last = time.monotonic()

    def touch(self) -> None:
        self.last = time.monotonic()

    def idle_for(self) -> float:
        return time.monotonic() - self.last


def _pump_one_way(
    src: socket.socket,
    dst: socket.socket,
    on_bytes: Callable[[int], None] | None = None,
    idle: _IdleClock | None = None,
) -> None:
    try:
        while True:
            try:
                data = src.recv(_BUFFER_SIZE)
            except TimeoutError:
                # This direction is quiet; keep going while the other direction still moves data.
                if idle is None or idle.idle_for() >= TUNNEL_IDLE_SECONDS:
                    raise
                continue
            if not data:
                break
            dst.sendall(data)
            if idle is not None:
                idle.touch()
            if on_bytes is not None:
                on_bytes(len(data))
        _shutdown_tcp(dst, socket.SHUT_WR)
    except OSError:
        # One side broke: wake the other thread, or it waits on a silent peer forever.
        _shutdown_tcp(dst, socket.SHUT_RDWR)


def _relay_bidirectional(
    client: socket.socket,
    upstream: socket.socket,
    client_prefix: bytes = b"",
    up_prefix: bytes = b"",
    on_bytes: Callable[[int], None] | None = None,
) -> None:
    idle = _IdleClock()
    client.settimeout(TUNNEL_IDLE_SECONDS)
    upstream.settimeout(TUNNEL_IDLE_SECONDS)
    for dst_sock, prefix in ((upstream, client_prefix), (client, up_prefix)):
        if prefix:
            dst_sock.sendall(prefix)
            if on_bytes is not None:
                on_bytes(len(prefix))
    t = threading.Thread(target=_pump_one_way, args=(client, upstream, on_bytes, idle), daemon=True)
    t.start()
    _pump_one_way(upstream, client, on_bytes, idle)
    t.join(timeout=2.0)


def _send_http_error(client: socket.socket, code: int, reason: str, message: str) -> None:
    body = message.encode("utf-8")
    head = (
        f"HTTP/1.1 {code} {reason}\r\n"
        "Content-Type: text/plain; charset=utf-8\r\n"
        f"Content-Length: {len(body)}\r\n"
        "Connection: close\r\n\r\n"
    ).encode("iso-8859-1")
    client.sendall(head + body)


def _forward_raw_response(
    client: socket.socket, code: int, headers: dict[str, str], rest: bytes, upstream: socket.socket
) -> None:
    client.settimeout(None)
    upstream.settimeout(None)
    header_lines = [f"HTTP/1.1 {code} PhoneLane"]
    for k, v in headers.items():
        if k not in ("connection", "proxy-connection", "transfer-encoding"):
            header_lines.append(f"{k}: {v}")
    header_lines.append("Connection: close")
    raw_head = ("\r\n".join(header_lines) + "\r\n\r\n").encode("iso-8859-1")
    client.sendall(raw_head + rest)
    _pump_one_way(upstream, client)


def _basic_auth_b64(token: str) -> str:
    return base64.b64encode(f"phonelane:{token}".encode()).decode("ascii")


def _try_connect_via_phone(
    target_str: str, phone: RelayTarget
) -> tuple[socket.socket, int, dict[str, str], bytes] | None:
    if not (phone.active and phone.phone_ip and phone.cert_fp):
        return None
    try:
        sock = open_pinned_tls_socket(phone.phone_ip, phone.proxy_port, phone.cert_fp, timeout=3.0)
    except (OSError, ValueError):
        return None
    try:
        req = (
            f"CONNECT {target_str} HTTP/1.1\r\n"
            f"Host: {target_str}\r\n"
            f"Proxy-Authorization: Basic {_basic_auth_b64(phone.token)}\r\n\r\n"
        )
        sock.sendall(req.encode("iso-8859-1"))
        code, headers, rest = read_http_head(sock)
        return sock, code, headers, rest
    except (OSError, ValueError):
        sock.close()
        return None


_CONNECT_ERR_MAP = (
    (socket.gaierror, "dns"),
    (TimeoutError, "timeout"),
    (ConnectionRefusedError, "refused"),
    (ConnectionResetError, "reset"),
)


def _classify_connect_error(exc: OSError) -> str:
    for err_cls, label in _CONNECT_ERR_MAP:
        if isinstance(exc, err_cls):
            return label
    return "connect_error"


def _probe_unknown_host_tls(
    host: str, port: int, target_str: str, phone: RelayTarget, hooks: RelayPolicyHooks
) -> None:
    hooks.mark_probed(host)
    ok, reason = hooks.direct_prober(host, port)
    if ok or not (phone.active and phone.phone_ip and phone.cert_fp):
        return
    phone_conn = _try_connect_via_phone(target_str, phone)
    if phone_conn is None:
        return
    sock, code, _, _ = phone_conn
    sock.close()
    if code == 200:
        hooks.on_auto_blocked(host, reason)


def _finish_phone_connect(
    client: socket.socket, phone_conn: tuple[socket.socket, int, dict[str, str], bytes],
    rest: bytes, on_bytes: Callable[[int], None] | None,
) -> None:
    up, code, headers, up_rest = phone_conn
    with up:
        if code == 200:
            client.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
            _relay_bidirectional(client, up, client_prefix=rest, up_prefix=up_rest, on_bytes=on_bytes)
        else:
            _forward_raw_response(client, code, headers, up_rest, up)


def _make_byte_counter(hooks: RelayPolicyHooks | None, track_host: str) -> Callable[[int], None] | None:
    return None if hooks is None else (lambda n: hooks.record_bytes(track_host, n))


def _handle_connect(
    client: socket.socket, target_str: str, rest: bytes,
    target_provider: Callable[[], RelayTarget], policy_hooks: RelayPolicyHooks | None = None,
) -> None:
    hp = _parse_host_port(target_str, 443)
    if hp is None:
        _send_http_error(client, 400, "Bad Request", "Invalid CONNECT target\n")
        return
    host, port = hp
    phone = target_provider()
    if policy_hooks is None:
        _handle_connect_unfiltered(client, target_str, hp, rest, phone)
        return
    upstream = policy_hooks.resolve_upstream(host)
    if upstream is not None:
        label = f"upstream:{upstream.get('name', 'proxy')}"
        try:
            up_sock = open_upstream_tunnel(upstream, host, port, timeout=8.0)
        except (OSError, ValueError) as exc:
            policy_hooks.record_decision(host, label, "upstream_error", "upstream_rule", "")
            _send_http_error(client, 502, "Bad Gateway", f"Upstream proxy failed: {exc}\n")
            return
        with up_sock:
            policy_hooks.record_decision(host, label, "ok", "upstream_rule", "")
            client.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
            _relay_bidirectional(client, up_sock, client_prefix=rest)
        return
    decision = policy_hooks.decide_route(host)
    if decision.use_phone:
        phone_conn = _try_connect_via_phone(target_str, phone)
        if phone_conn is not None:
            policy_hooks.record_decision(host, "phone", "ok", decision.reason, "")
            _finish_phone_connect(client, phone_conn, rest, _make_byte_counter(policy_hooks, decision.track_host))
            return
        if _refuse_if_wifi_blocked(client, hp, phone, policy_hooks):
            policy_hooks.record_decision(host, "phone", "phone_unavailable", decision.reason, "")
            return
    _handle_connect_direct_first(client, target_str, hp, rest, phone, decision, policy_hooks)


def _refuse_if_wifi_blocked(
    client: socket.socket, hp: tuple[str, int], phone: RelayTarget, hooks: RelayPolicyHooks
) -> bool:
    """The phone did not answer for a phone-routed host. If Wi-Fi cannot reach it either, say both.

    Without this the person only sees the network's certificate error. Where Wi-Fi works, we fall back as before.
    """
    host, port = hp
    if port != 443 or not (phone.active and phone.phone_ip and phone.cert_fp):
        return False
    if hooks.direct_prober(host, port)[0]:
        return False
    hooks.on_refused(host)
    _send_http_error(
        client, 502, "PhoneLane: phone unreachable and Wi-Fi blocked",
        f"PhoneLane could not reach your phone, and this Wi-Fi does not let {host} through. "
        "Check that PhoneLane is started on your phone and both are on the same network.\n",
    )
    return True


def _handle_connect_unfiltered(
    client: socket.socket, target_str: str, hp: tuple[str, int], rest: bytes, phone: RelayTarget
) -> None:
    phone_conn = _try_connect_via_phone(target_str, phone)
    if phone_conn is not None:
        _finish_phone_connect(client, phone_conn, rest, None)
        return
    try:
        direct = socket.create_connection(hp, timeout=10.0)
    except OSError as exc:
        _send_http_error(client, 502, "Bad Gateway", f"Direct connect failed: {exc}\n")
        return
    with direct:
        client.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
        _relay_bidirectional(client, direct, client_prefix=rest)


def _recover_blocked_connect(
    client: socket.socket, target_str: str, host: str, rest: bytes,
    phone: RelayTarget, reason: str, hooks: RelayPolicyHooks,
) -> bool:
    if not (phone.active and phone.phone_ip and phone.cert_fp):
        return False
    phone_conn = _try_connect_via_phone(target_str, phone)
    if phone_conn is None:
        return False
    if phone_conn[1] != 200:
        phone_conn[0].close()
        return False
    should_route = bool(hooks.on_auto_blocked(host, reason))
    if not should_route and not hooks.decide_route(host).use_phone:
        phone_conn[0].close()
        return False
    _finish_phone_connect(client, phone_conn, rest, _make_byte_counter(hooks, host))
    return True


def _maybe_probe_unknown(
    host: str, port: int, target_str: str, phone: RelayTarget, hooks: RelayPolicyHooks
) -> None:
    if not (phone.active and hooks.should_probe(host)):
        return
    if hooks.sync_probe:
        _probe_unknown_host_tls(host, port, target_str, phone, hooks)
    else:
        args = (host, port, target_str, phone, hooks)
        threading.Thread(target=_probe_unknown_host_tls, args=args, daemon=True).start()


def _handle_connect_direct_first(
    client: socket.socket, target_str: str, hp: tuple[str, int], rest: bytes,
    phone: RelayTarget, decision: RouteDecision, hooks: RelayPolicyHooks,
) -> None:
    host, port = hp
    direct, dns_err, exc = open_direct_socket(hp, hooks, timeout=10.0)
    if dns_err is not None:
        if decision.reason == "campus_back" and not decision.limit_reached:
            phone_conn = _try_connect_via_phone(target_str, phone)
            if phone_conn is not None:
                hooks.record_decision(host, "phone", "ok", decision.reason, "")
                _finish_phone_connect(client, phone_conn, rest, _make_byte_counter(hooks, decision.track_host))
                return
        hooks.record_decision(host, "direct", "dns_error", decision.reason, "")
        _send_http_error(client, 502, "Bad Gateway", dns_err)
        return
    if exc is not None:
        reason = _classify_connect_error(exc)
        if decision.reason == "direct_unknown" and _recover_blocked_connect(client, target_str, host, rest, phone, reason, hooks):
            hooks.record_decision(host, "phone", "ok", "auto_blocked", "")
            return
        hooks.record_decision(host, "direct", "blocked", decision.reason, "")
        _send_http_error(client, 502, "Bad Gateway", f"Direct connect failed: {exc}\n")
        return
    assert direct is not None
    hooks.record_decision(host, "direct", "ok", decision.reason, "")
    with direct:
        if decision.reason == "direct_unknown":
            _maybe_probe_unknown(host, port, target_str, phone, hooks)
        client.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
        _relay_bidirectional(client, direct, client_prefix=rest)


def _build_plain_request(
    method: str, origin_target: str, version: str, header_lines: list[str], extra_auth: str | None
) -> bytes:
    out = [f"{method} {origin_target} {version}"]
    for line in header_lines:
        name = line.split(":", 1)[0].strip().lower()
        if name in ("proxy-authorization", "proxy-connection", "connection"):
            continue
        out.append(line)
    if extra_auth:
        out.append(f"Proxy-Authorization: Basic {extra_auth}")
    out.append("Connection: close")
    return ("\r\n".join(out) + "\r\n\r\n").encode("iso-8859-1")


def _try_open_phone_plain(phone: RelayTarget, req_bytes: bytes) -> socket.socket | None:
    if not (phone.active and phone.phone_ip and phone.cert_fp):
        return None
    up: socket.socket | None = None
    try:
        up = open_pinned_tls_socket(phone.phone_ip, phone.proxy_port, phone.cert_fp, timeout=3.0)
        up.sendall(req_bytes)
        return up
    except (OSError, ValueError):
        if up is not None:
            up.close()
        return None


def _relay_plain_via_phone(
    client: socket.socket, phone: RelayTarget, phone_req: bytes,
    rest: bytes, track_host: str, policy_hooks: RelayPolicyHooks | None,
) -> bool:
    up = _try_open_phone_plain(phone, phone_req)
    if up is None:
        return False
    on_bytes = _make_byte_counter(policy_hooks, track_host)
    with up:
        _relay_bidirectional(client, up, client_prefix=rest, on_bytes=on_bytes)
    return True


def _parse_plain_http_parts(client: socket.socket, req_line: str) -> tuple[str, str, str, str, int, str] | None:
    parts = req_line.split(" ", 2)
    if len(parts) != 3:
        _send_http_error(client, 400, "Bad Request", "Malformed request\n")
        return None
    method, target_url, version = parts
    try:
        parsed = urllib.parse.urlparse(target_url)
        port = parsed.port or 80
    except ValueError:
        _send_http_error(client, 400, "Bad Request", "Invalid HTTP target\n")
        return None
    host = parsed.hostname
    if not host or not (1 <= port <= 65535):
        _send_http_error(client, 400, "Bad Request", "Invalid HTTP target\n")
        return None
    origin = (parsed.path or "/") + (f"?{parsed.query}" if parsed.query else "")
    return method, target_url, version, host, port, origin


def _relay_plain_direct(
    client: socket.socket,
    hp: tuple[str, int],
    direct_req: bytes,
    rest: bytes,
    policy_hooks: RelayPolicyHooks | None,
) -> tuple[str | None, OSError | None]:
    if policy_hooks is None:
        try:
            direct = socket.create_connection(hp, 10.0)
        except OSError as exc:
            return None, exc
        dns_err = None
    else:
        direct, dns_err, exc = open_direct_socket(hp, policy_hooks, timeout=10.0)
        if dns_err is not None or exc is not None:
            return dns_err, exc
    assert direct is not None
    with direct:
        direct.sendall(direct_req)
        _relay_bidirectional(client, direct, client_prefix=rest)
    return None, None


def _recover_blocked_plain(
    client: socket.socket, host: str, phone: RelayTarget,
    phone_req: bytes, rest: bytes, reason: str, hooks: RelayPolicyHooks,
) -> bool:
    up = _try_open_phone_plain(phone, phone_req)
    if up is None:
        return False
    if not bool(hooks.on_auto_blocked(host, reason)) and not hooks.decide_route(host).use_phone:
        up.close()
        return False
    with up:
        _relay_bidirectional(client, up, client_prefix=rest, on_bytes=_make_byte_counter(hooks, host))
    return True


def _handle_plain_http(
    client: socket.socket,
    req_line: str,
    header_lines: list[str],
    rest: bytes,
    target_provider: Callable[[], RelayTarget],
    policy_hooks: RelayPolicyHooks | None = None,
) -> None:
    parsed = _parse_plain_http_parts(client, req_line)
    if parsed is None:
        return
    method, target_url, version, host, port, origin = parsed
    phone = target_provider()
    phone_req = _build_plain_request(
        method, target_url, version, header_lines, _basic_auth_b64(phone.token)
    )

    decision = policy_hooks.decide_route(host) if policy_hooks is not None else None
    track = host if decision is None else decision.track_host
    if (decision is None or decision.use_phone) and _relay_plain_via_phone(
        client, phone, phone_req, rest, track, policy_hooks
    ):
        return

    direct_req = _build_plain_request(method, origin, version, header_lines, None)
    dns_err, exc = _relay_plain_direct(client, (host, port), direct_req, rest, policy_hooks)
    if dns_err is not None:
        if decision is not None and decision.reason == "campus_back" and not decision.limit_reached and _relay_plain_via_phone(
            client, phone, phone_req, rest, track, policy_hooks
        ):
            return
        _send_http_error(client, 502, "Bad Gateway", dns_err)
        return
    if exc is None:
        return
    if policy_hooks is not None and decision is not None and decision.reason == "direct_unknown":
        reason = _classify_connect_error(exc)
        if _recover_blocked_plain(client, host, phone, phone_req, rest, reason, policy_hooks):
            return
    _send_http_error(client, 502, "Bad Gateway", f"Direct connect failed: {exc}\n")


class _RelayHandler(socketserver.BaseRequestHandler):
    server: RelayServer

    def handle(self) -> None:
        self.request.settimeout(30.0)
        try:
            parsed = _read_request_head(self.request)
            if parsed is None:
                return
            req_line, header_lines, rest = parsed
            parts = req_line.split(" ", 2)
            if len(parts) != 3:
                return
            method, target, _ = parts
            if method.upper() == "CONNECT":
                _handle_connect(self.request, target, rest, self.server.target_provider, self.server.policy_hooks)
            else:
                _handle_plain_http(self.request, req_line, header_lines, rest, self.server.target_provider, self.server.policy_hooks)
        except (OSError, ValueError):
            return


class RelayServer(socketserver.ThreadingTCPServer):
    """Localhost-only HTTP proxy relay forwarding through pinned TLS to the phone."""

    allow_reuse_address = not IS_WINDOWS
    daemon_threads = True
    request_queue_size = 128

    def __init__(
        self, server_address: tuple[str, int], target_provider: Callable[[], RelayTarget],
        policy_hooks: RelayPolicyHooks | None = None,
    ) -> None:
        self.target_provider, self.policy_hooks = target_provider, policy_hooks
        super().__init__(server_address, _RelayHandler)
