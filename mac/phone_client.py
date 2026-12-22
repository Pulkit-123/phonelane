"""TLS-pinned HTTP client helpers for querying the PhoneLane phone app."""

from __future__ import annotations

import base64
import hashlib
import hmac
import inspect
import json
import os
import socket
import ssl
import subprocess
import threading
import time
from typing import Any

import platform_support

_MAC_CA_FILE = "/etc/ssl/cert.pem"


def _tls_context() -> ssl.SSLContext:
    # python.org builds ship without root certificates; macOS keeps a bundle here.
    cafile = _MAC_CA_FILE if os.path.exists(_MAC_CA_FILE) else None
    return ssl.create_default_context(cafile=cafile)


class PhoneAuthError(OSError):
    """Raised when the phone rejects this laptop's token (HTTP 401)."""


def accepts_fp_arg(fn: Any, min_positional: int) -> bool:
    try:
        params = inspect.signature(fn).parameters
    except (ValueError, TypeError):
        return False
    return "cert_fp" in params or len(params) >= min_positional


def get_laptop_name() -> str:
    """Return this laptop's hostname, or empty string if unavailable."""
    try:
        return socket.gethostname().strip()
    except OSError:
        return ""


def compute_pair_hmac(token: str, cert_fp: str, proxy_port: int) -> str:
    """Compute HMAC-SHA256(secret, fingerprint|port) in lowercase hex."""
    msg = f"{cert_fp.lower()}|{proxy_port}".encode()
    return hmac.new(token.encode("utf-8"), msg, hashlib.sha256).hexdigest()


def open_pinned_tls_socket(
    ip: str, port: int, expected_fp: str, timeout: float = 5.0
) -> ssl.SSLSocket:
    """Open a TLS 1.2+ connection to the phone and verify its SHA-256 cert fingerprint."""
    if not expected_fp:
        raise ssl.SSLError("Missing expected certificate fingerprint")
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    raw = socket.create_connection((ip, port), timeout=timeout)
    try:
        tls_sock = ctx.wrap_socket(raw)
    except BaseException:
        raw.close()
        raise
    try:
        der = tls_sock.getpeercert(binary_form=True)
        if not der:
            raise ssl.SSLError("Phone presented no certificate")
        actual_fp = hashlib.sha256(der).hexdigest().lower()
        if not hmac.compare_digest(actual_fp, expected_fp.lower()):
            raise ssl.SSLError("Phone certificate fingerprint mismatch")
        return tls_sock
    except BaseException:
        tls_sock.close()
        raise


def read_http_head(sock: socket.socket) -> tuple[int, dict[str, str], bytes]:
    """Read HTTP status code, lowercased headers, and any buffered body prefix."""
    buf = bytearray()
    sock_to = sock.gettimeout()
    deadline = time.monotonic() + (sock_to if sock_to and sock_to > 0 else 10.0)
    while b"\r\n\r\n" not in buf:
        if time.monotonic() > deadline:
            raise TimeoutError("Timed out reading HTTP headers")
        chunk = sock.recv(4096)
        if not chunk:
            break
        buf.extend(chunk)
        if len(buf) > 65536:
            raise OSError("HTTP response headers too large")
    sep = buf.find(b"\r\n\r\n")
    if sep < 0:
        raise OSError("Incomplete HTTP response headers")
    head_bytes = bytes(buf[:sep])
    rest = bytes(buf[sep + 4 :])
    lines = head_bytes.decode("iso-8859-1").split("\r\n")
    parts = lines[0].split(" ", 2)
    if len(parts) < 2:
        raise OSError("Malformed HTTP status line")
    code = int(parts[1])
    headers: dict[str, str] = {}
    for line in lines[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            headers[k.strip().lower()] = v.strip()
    return code, headers, rest


def _read_http_body(sock: socket.socket, headers: dict[str, str], prefix: bytes) -> bytes:
    max_body = 1024 * 1024
    chunks = [prefix]
    if "content-length" in headers:
        target = int(headers["content-length"])
        if target < 0 or target > max_body:
            raise OSError("Invalid HTTP Content-Length")
        have = len(prefix)
        while have < target:
            data = sock.recv(min(16384, target - have))
            if not data:
                break
            chunks.append(data)
            have += len(data)
        return b"".join(chunks)[:target]
    have = len(prefix)
    while have < max_body:
        data = sock.recv(min(16384, max_body - have))
        if not data:
            break
        chunks.append(data)
        have += len(data)
    return b"".join(chunks)


def _phone_get_status(
    phone_ip: str, proxy_port: int, token: str | None, cert_fp: str, timeout: float
) -> tuple[int, bytes]:
    with open_pinned_tls_socket(phone_ip, proxy_port, cert_fp, timeout=timeout) as sock:
        req = f"GET /status HTTP/1.1\r\nHost: {phone_ip}:{proxy_port}\r\n"
        if token is not None:
            req += f"X-PhoneLane-Token: {token}\r\n"
        req += "Connection: close\r\n\r\n"
        sock.sendall(req.encode("iso-8859-1"))
        code, headers, rest = read_http_head(sock)
        body = _read_http_body(sock, headers, rest)
        return code, body


def fetch_phone_status(
    phone_ip: str, proxy_port: int, token: str, cert_fp: str = "", timeout: float = 3.0
) -> dict[str, Any]:
    """Fetch /status from the phone over pinned TLS."""
    code, body = _phone_get_status(phone_ip, proxy_port, token, cert_fp, timeout)
    if code == 401:
        raise PhoneAuthError("Phone refused this laptop (removed or invalid token)")
    if code != 200:
        raise OSError(f"Phone /status returned HTTP {code}")
    data = json.loads(body.decode("utf-8"))
    if not isinstance(data, dict):
        raise TypeError("Phone /status did not return a JSON object")
    return data


def probe_phone_unauth(
    phone_ip: str, proxy_port: int, cert_fp: str = "", timeout: float = 2.0
) -> bool:
    """Verify certificate fingerprint via TLS, then check GET /status answers HTTP 401."""
    try:
        code, _ = _phone_get_status(phone_ip, proxy_port, None, cert_fp, timeout)
        return code == 401
    except (OSError, ValueError):
        return False


def push_phone_config(
    phone_ip: str,
    proxy_port: int,
    token: str,
    cert_fp: str,
    reset_timeout_sec: int,
    hosts: list[str],
    timeout: float = 3.0,
) -> dict[str, Any]:
    """Push reset timeout, custom mobile hosts, and laptop name over pinned TLS."""
    body_obj: dict[str, Any] = {
        "resetTimeoutSec": int(reset_timeout_sec),
        "hosts": list(hosts),
    }
    laptop_name = get_laptop_name()
    if laptop_name:
        body_obj["laptopName"] = laptop_name
    payload = json.dumps(body_obj).encode("utf-8")
    with open_pinned_tls_socket(phone_ip, proxy_port, cert_fp, timeout=timeout) as sock:
        req = (
            "POST /config HTTP/1.1\r\n"
            f"Host: {phone_ip}:{proxy_port}\r\n"
            f"X-PhoneLane-Token: {token}\r\n"
            "Content-Type: application/json\r\n"
            f"Content-Length: {len(payload)}\r\n"
            "Connection: close\r\n\r\n"
        ).encode("iso-8859-1") + payload
        sock.sendall(req)
        code, headers, rest = read_http_head(sock)
        body = _read_http_body(sock, headers, rest)
    if code != 200:
        raise OSError(f"Phone /config returned HTTP {code}")
    data = json.loads(body.decode("utf-8"))
    if not isinstance(data, dict):
        raise TypeError("Phone /config did not return a JSON object")
    return data


def probe_direct_tls(host: str, port: int = 443, timeout: float = 3.0) -> tuple[bool, str]:
    """Probe direct TCP + TLS certificate verification to host:port."""
    try:
        raw = socket.create_connection((host, port), timeout=timeout)
    except socket.gaierror:
        return False, "dns"
    except TimeoutError:
        return False, "timeout"
    except ConnectionRefusedError:
        return False, "refused"
    except ConnectionResetError:
        return False, "reset"
    except OSError:
        return False, "connect_error"
    try:
        with _tls_context().wrap_socket(raw, server_hostname=host):
            return True, ""
    except ssl.SSLError:
        return False, "tls_error"
    except OSError:
        return False, "tls_connect_error"
    finally:
        raw.close()


def _infer_path(before: dict[str, Any], after: dict[str, Any]) -> str:
    cell_delta = int(after.get("cellularConnections", 0)) - int(
        before.get("cellularConnections", 0)
    )
    norm_delta = int(after.get("normalConnections", 0)) - int(
        before.get("normalConnections", 0)
    )
    if cell_delta > 0 and norm_delta == 0:
        return "cellular"
    if norm_delta > 0 and cell_delta == 0:
        return "normal"
    if cell_delta > 0:
        return "cellular"
    return "unknown"


def _tunnel_anthropic_status(
    phone_ip: str, proxy_port: int, token: str, cert_fp: str, timeout: float
) -> int:
    auth = base64.b64encode(f"phonelane:{token}".encode()).decode("ascii")
    with open_pinned_tls_socket(phone_ip, proxy_port, cert_fp, timeout=timeout) as sock:
        connect_req = (
            "CONNECT api.anthropic.com:443 HTTP/1.1\r\n"
            "Host: api.anthropic.com:443\r\n"
            f"Proxy-Authorization: Basic {auth}\r\n\r\n"
        )
        sock.sendall(connect_req.encode("iso-8859-1"))
        code, _, _ = read_http_head(sock)
        if code != 200:
            return code
        with _tls_context().wrap_socket(sock, server_hostname="api.anthropic.com") as api_sock:
            api_sock.sendall(
                b"GET /v1/models HTTP/1.1\r\nHost: api.anthropic.com\r\nConnection: close\r\n\r\n"
            )
            api_code, _, _ = read_http_head(api_sock)
            return api_code


def test_anthropic_via_phone(
    phone_ip: str, proxy_port: int, token: str, cert_fp: str = "", timeout: float = 10.0
) -> dict[str, Any]:
    """Verify https://api.anthropic.com/v1/models through the pinned TLS phone proxy."""
    before = fetch_phone_status(phone_ip, proxy_port, token, cert_fp=cert_fp, timeout=3.0)
    status_code = 0
    error_text = ""
    try:
        status_code = _tunnel_anthropic_status(phone_ip, proxy_port, token, cert_fp, timeout)
    except (OSError, ValueError) as exc:
        error_text = str(exc)

    after = fetch_phone_status(phone_ip, proxy_port, token, cert_fp=cert_fp, timeout=3.0)
    path_used = _infer_path(before, after)
    reachable = status_code in (200, 401, 403)
    return {
        "reachable": reachable,
        "http_status": status_code,
        "path_used": path_used,
        "routing_on": bool(after.get("routingOn", False)),
        "cellular_available": bool(after.get("cellularAvailable", False)),
        "error": error_text,
    }


def get_default_gateway(timeout: float = 2.0) -> str | None:
    """Return the current IPv4 default gateway (e.g. phone hotspot), or None."""
    return platform_support.get_default_gateway(timeout=timeout)


def _read_proc_lines(proc: subprocess.Popen[str], stop_marker: str | None) -> list[str]:
    lines: list[str] = []
    if proc.stdout is None:
        return lines
    for line in proc.stdout:
        lines.append(line)
        if stop_marker and stop_marker in line:
            proc.kill()
            break
    return lines


def _run_dns_sd_lines(args: list[str], timeout: float, stop_marker: str | None) -> list[str]:
    try:
        proc = subprocess.Popen(
            ["dns-sd", *args],
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
        )
    except OSError:
        return []
    timer = threading.Timer(timeout, proc.kill)
    timer.start()
    try:
        with proc:
            return _read_proc_lines(proc, stop_marker)
    except OSError:
        return []
    finally:
        timer.cancel()
        if proc.stdout is not None:
            proc.stdout.close()
        try:
            proc.wait(timeout=1.0)
        except (OSError, subprocess.SubprocessError):
            proc.kill()


def _parse_browse_instances(lines: list[str]) -> list[str]:
    instances: list[str] = []
    for line in lines:
        parts = line.split(None, 6)
        if len(parts) == 7 and parts[1] == "Add":
            name = parts[6].strip()
            if name and name not in instances:
                instances.append(name)
    return instances


def _resolve_target_line(line: str) -> list[tuple[str, int]]:
    if "can be reached at " not in line:
        return []
    target = line.split("can be reached at ", 1)[1].split(None, 1)[0]
    if ":" not in target:
        return []
    host, port_str = target.rsplit(":", 1)
    try:
        port = int(port_str)
    except ValueError:
        return []
    try:
        infos = socket.getaddrinfo(host.rstrip("."), port, socket.AF_INET, socket.SOCK_STREAM)
    except OSError:
        return []
    return [(str(info[4][0]), port) for info in infos]


def _resolve_bonjour_instance(instance: str, timeout: float) -> list[tuple[str, int]]:
    lines = _run_dns_sd_lines(
        ["-L", instance, "_phonelane._tcp", "local."],
        timeout=timeout,
        stop_marker="can be reached at ",
    )
    results: list[tuple[str, int]] = []
    for line in lines:
        for endpoint in _resolve_target_line(line):
            if endpoint not in results:
                results.append(endpoint)
    return results


def discover_bonjour_phones(timeout: float = 2.0) -> list[tuple[str, int]]:
    """Browse and resolve _phonelane._tcp via macOS dns-sd (skipped on Windows)."""
    if platform_support.IS_WINDOWS:
        return []
    browse_lines = _run_dns_sd_lines(
        ["-B", "_phonelane._tcp", "local."],
        timeout=timeout,
        stop_marker=None,  # listen for the whole timeout: other phones may answer later
    )
    found: list[tuple[str, int]] = []
    for instance in _parse_browse_instances(browse_lines):
        for endpoint in _resolve_bonjour_instance(instance, timeout=timeout):
            if endpoint not in found:
                found.append(endpoint)
    return found


def collect_phone_candidates(
    current_ip: str,
    default_port: int,
    known_ips: list[str],
    gateway: str | None,
    bonjour_endpoints: list[tuple[str, int]],
) -> list[tuple[str, int]]:
    """Collect deduplicated candidate (ip, port) endpoints in priority order."""
    candidates: list[tuple[str, int]] = []
    seen = {(current_ip, default_port)} if current_ip else set()

    def add_cand(ip: str, port: int) -> None:
        if ip and (ip, port) not in seen:
            seen.add((ip, port))
            candidates.append((ip, port))

    if gateway:
        add_cand(gateway, default_port)
    for ip in known_ips:
        add_cand(ip, default_port)
    for ip, port in bonjour_endpoints:
        add_cand(ip, port)
    return candidates
