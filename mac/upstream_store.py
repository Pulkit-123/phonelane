"""Bring-your-own-channel upstream HTTP CONNECT / SOCKS5 proxy store and tunnel opener."""

from __future__ import annotations

import secrets
import socket
import struct
import threading
from typing import Any

from state_store import save_json_dict
from traffic_rules import match_domain, normalize_host

MAX_UPSTREAMS = 20
SUPPORTED_SCHEMES = frozenset({"http", "socks5"})


def validate_upstream(raw_name: str, raw_scheme: str, raw_host: str, raw_port: Any) -> dict[str, Any]:
    name = (raw_name or "").strip()
    if not name or len(name) > 40:
        raise ValueError("Enter a channel name (1-40 characters).")
    scheme = (raw_scheme or "").strip().lower()
    if scheme not in SUPPORTED_SCHEMES:
        raise ValueError("Scheme must be http or socks5.")
    host = (raw_host or "").strip()
    if not host or any(c.isspace() for c in host) or "/" in host:
        raise ValueError("Enter a valid proxy host or IP (e.g. 127.0.0.1).")
    if isinstance(raw_port, bool):
        raise ValueError("Port must be a number between 1 and 65535.")
    try:
        port = int(raw_port)
    except (TypeError, ValueError) as exc:
        raise ValueError("Port must be a number between 1 and 65535.") from exc
    if not (1 <= port <= 65535):
        raise ValueError("Port must be a number between 1 and 65535.")
    return {"name": name, "scheme": scheme, "host": host, "port": port}


def _recv_exact(sock: socket.socket, count: int) -> bytes:
    buf = bytearray()
    while len(buf) < count:
        chunk = sock.recv(count - len(buf))
        if not chunk:
            raise OSError("Upstream proxy closed connection unexpectedly")
        buf.extend(chunk)
    return bytes(buf)


def open_upstream_tunnel(
    upstream: dict[str, Any],
    target_host: str,
    target_port: int,
    timeout: float = 8.0,
) -> socket.socket:
    """Open a TCP tunnel to (target_host, target_port) via an HTTP CONNECT or SOCKS5 proxy."""
    scheme = str(upstream.get("scheme", "")).lower()
    proxy_host = str(upstream["host"])
    proxy_port = int(upstream["port"])
    sock = socket.create_connection((proxy_host, proxy_port), timeout=timeout)
    try:
        sock.settimeout(timeout)
        if scheme == "http":
            req = (
                f"CONNECT {target_host}:{target_port} HTTP/1.1\r\n"
                f"Host: {target_host}:{target_port}\r\n\r\n"
            ).encode("iso-8859-1")
            sock.sendall(req)
            buf = bytearray()
            while b"\r\n\r\n" not in buf and len(buf) < 8192:
                chunk = sock.recv(1024)
                if not chunk:
                    raise OSError("Upstream HTTP proxy closed connection")
                buf.extend(chunk)
            status_line = buf.split(b"\r\n", 1)[0].decode("iso-8859-1", errors="replace")
            if " 200 " not in status_line:
                raise OSError(f"Upstream HTTP proxy refused CONNECT: {status_line}")
            return sock
        if scheme == "socks5":
            sock.sendall(b"\x05\x01\x00")  # SOCKS5, 1 auth method: no-auth
            greet = _recv_exact(sock, 2)
            if greet != b"\x05\x00":
                raise OSError("Upstream SOCKS5 proxy rejected no-auth handshake")
            host_bytes = target_host.encode("idna")
            if len(host_bytes) > 255:
                raise OSError("Target hostname too long for SOCKS5")
            req = b"\x05\x01\x00\x03" + bytes([len(host_bytes)]) + host_bytes + struct.pack("!H", target_port)
            sock.sendall(req)
            head = _recv_exact(sock, 4)
            if head[0] != 0x05 or head[1] != 0x00:
                raise OSError(f"Upstream SOCKS5 proxy refused target (code {head[1]})")
            atyp = head[3]
            if atyp == 0x01:
                _recv_exact(sock, 4 + 2)
            elif atyp == 0x04:
                _recv_exact(sock, 16 + 2)
            elif atyp == 0x03:
                dlen = _recv_exact(sock, 1)[0]
                _recv_exact(sock, dlen + 2)
            else:
                raise OSError("Upstream SOCKS5 returned unknown address type")
            return sock
        raise ValueError(f"Unsupported upstream scheme: {scheme}")
    except (OSError, ValueError):
        sock.close()
        raise


class UpstreamManager:
    """Thread-safe store of custom upstream proxy channels and per-site assignments."""

    def __init__(self, lock: threading.Lock, state: dict[str, Any], state_path: Any) -> None:
        self.lock = lock
        self.state = state
        self.state_path = state_path

    @staticmethod
    def init_state_defaults(state: dict[str, Any]) -> None:
        state.setdefault("upstreams", [])
        state.setdefault("site_upstreams", {})

    def add_upstream(self, raw_name: str, raw_scheme: str, raw_host: str, raw_port: Any) -> dict[str, Any]:
        validated = validate_upstream(raw_name, raw_scheme, raw_host, raw_port)
        record = {"id": "u_" + secrets.token_hex(4), **validated}
        with self.lock:
            existing = list(self.state.get("upstreams", []))
            if len(existing) >= MAX_UPSTREAMS:
                raise ValueError(f"At most {MAX_UPSTREAMS} upstream channels allowed.")
            existing.append(record)
            self.state["upstreams"] = existing
            save_json_dict(self.state_path, self.state)
        return record

    def remove_upstream(self, upstream_id: str) -> bool:
        uid = (upstream_id or "").strip()
        if not uid:
            return False
        with self.lock:
            existing = list(self.state.get("upstreams", []))
            filtered = [u for u in existing if str(u.get("id", "")) != uid]
            if len(filtered) == len(existing):
                return False
            self.state["upstreams"] = filtered
            site_map = {k: v for k, v in dict(self.state.get("site_upstreams", {})).items() if v != uid}
            self.state["site_upstreams"] = site_map
            save_json_dict(self.state_path, self.state)
            return True

    def assign_site(self, raw_host: str, upstream_id: str) -> None:
        host = normalize_host(raw_host)
        if not host:
            raise ValueError("Enter a valid site hostname.")
        uid = (upstream_id or "").strip()
        with self.lock:
            site_map = dict(self.state.get("site_upstreams", {}))
            if not uid:
                site_map.pop(host, None)
            else:
                known = {str(u.get("id", "")) for u in self.state.get("upstreams", [])}
                if uid not in known:
                    raise ValueError("Upstream channel not found.")
                site_map[host] = uid
            self.state["site_upstreams"] = site_map
            save_json_dict(self.state_path, self.state)

    def resolve_for_host(self, raw_host: str) -> dict[str, Any] | None:
        host = normalize_host(raw_host)
        if not host:
            return None
        with self.lock:
            upstreams = {str(u.get("id", "")): dict(u) for u in self.state.get("upstreams", []) if isinstance(u, dict)}
            site_map = dict(self.state.get("site_upstreams", {}))
        best_domain = ""
        best_id = ""
        for domain, uid in site_map.items():
            if uid in upstreams and match_domain(host, domain) and len(domain) > len(best_domain):
                best_domain = domain
                best_id = uid
        return upstreams.get(best_id) if best_id else None

    def status_fields(self) -> dict[str, Any]:
        with self.lock:
            return {
                "upstreams": list(self.state.get("upstreams", [])),
                "site_upstreams": dict(self.state.get("site_upstreams", {})),
            }
