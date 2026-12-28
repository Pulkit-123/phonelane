"""DoH (HTTPS) and DoT (TLS :853) DNS client with cert verification, cache, and site probe."""

from __future__ import annotations

import http.client
import os
import secrets
import socket
import ssl
import struct
import threading
import time
from collections.abc import Callable
from typing import Any

from dns_wire import (
    TYPE_A,
    TYPE_AAAA,
    DnsError,
    ParsedProvider,
    build_dns_query,
    clamp_ttl,
    parse_dns_response,
)
from traffic_rules import is_ip_address

_MAC_CA_FILE = "/etc/ssl/cert.pem"
_MAX_DNS_PACKET = 65535
DEFAULT_QUERY_TIMEOUT = 5.0
TEST_TIMEOUT_SECS = 10.0

DnsTransport = Callable[[ParsedProvider, bytes, float], bytes]


def default_tls_context() -> ssl.SSLContext:
    """Strict TLS 1.2+ context with hostname and certificate verification enabled."""
    cafile = _MAC_CA_FILE if os.path.exists(_MAC_CA_FILE) else None
    ctx = ssl.create_default_context(cafile=cafile)
    ctx.check_hostname = True
    ctx.verify_mode = ssl.CERT_REQUIRED
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    return ctx


def _recv_exact(sock: socket.socket, count: int) -> bytes:
    buf = bytearray()
    while len(buf) < count:
        chunk = sock.recv(count - len(buf))
        if not chunk:
            raise DnsError("Connection closed before full DNS reply arrived")
        buf.extend(chunk)
    return bytes(buf)


def query_doh(
    provider: ParsedProvider,
    query_bytes: bytes,
    *,
    timeout: float = DEFAULT_QUERY_TIMEOUT,
    ssl_context: ssl.SSLContext | None = None,
) -> bytes:
    """Send an RFC 8484 DNS query via POST over verified HTTPS."""
    ctx = ssl_context or default_tls_context()
    conn = http.client.HTTPSConnection(provider.host, provider.port, timeout=timeout, context=ctx)
    try:
        headers = {
            "Content-Type": "application/dns-message",
            "Accept": "application/dns-message",
            "Content-Length": str(len(query_bytes)),
            "Connection": "close",
        }
        conn.request("POST", provider.path, body=query_bytes, headers=headers)
        resp = conn.getresponse()
        if resp.status != 200:
            raise DnsError(f"DNS provider returned HTTP {resp.status}")
        data = resp.read(_MAX_DNS_PACKET + 1)
    except DnsError:
        raise
    except (OSError, http.client.HTTPException) as exc:
        raise DnsError(f"DoH request failed: {exc}") from exc
    finally:
        conn.close()
    if len(data) > _MAX_DNS_PACKET:
        raise DnsError("DoH response too large")
    return data


def query_dot(
    provider: ParsedProvider,
    query_bytes: bytes,
    *,
    timeout: float = DEFAULT_QUERY_TIMEOUT,
    ssl_context: ssl.SSLContext | None = None,
) -> bytes:
    """Send an RFC 7858 DNS query over verified TLS on port 853."""
    ctx = ssl_context or default_tls_context()
    raw: socket.socket | None = None
    tls_sock: ssl.SSLSocket | None = None
    try:
        raw = socket.create_connection((provider.host, provider.port), timeout=timeout)
        tls_sock = ctx.wrap_socket(raw, server_hostname=provider.host)
        raw = None
        tls_sock.settimeout(timeout)
        frame = struct.pack("!H", len(query_bytes)) + query_bytes
        tls_sock.sendall(frame)
        length = struct.unpack("!H", _recv_exact(tls_sock, 2))[0]
        if length < 12 or length > _MAX_DNS_PACKET:
            raise DnsError("Invalid DoT response length")
        return _recv_exact(tls_sock, length)
    except DnsError:
        raise
    except OSError as exc:
        raise DnsError(f"DoT request failed: {exc}") from exc
    finally:
        if tls_sock is not None:
            tls_sock.close()
        if raw is not None:
            raw.close()


def default_transport(
    provider: ParsedProvider,
    query_bytes: bytes,
    timeout: float,
    ssl_context: ssl.SSLContext | None = None,
) -> bytes:
    if provider.kind == "doh":
        return query_doh(provider, query_bytes, timeout=timeout, ssl_context=ssl_context)
    return query_dot(provider, query_bytes, timeout=timeout, ssl_context=ssl_context)


def connect_with_ips(
    ips: list[str],
    port: int,
    timeout: float = 10.0,
    connector: Callable[[tuple[str, int], float], socket.socket] = socket.create_connection,
) -> socket.socket:
    """Connect to the first reachable IP literal in ips (never calls system DNS)."""
    if not ips:
        raise OSError("No IP addresses to connect to")
    last_exc: OSError | None = None
    deadline = time.monotonic() + max(0.5, timeout)
    for idx, ip in enumerate(ips):
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            break
        per_try = remaining if idx == len(ips) - 1 else max(0.5, min(remaining, 5.0))
        try:
            return connector((ip, port), per_try)
        except OSError as exc:
            last_exc = exc
    raise last_exc or TimeoutError("Timed out connecting to resolved addresses")


def probe_tls_with_ips(
    host: str,
    port: int,
    ips: list[str],
    timeout: float = 3.0,
    ssl_context: ssl.SSLContext | None = None,
) -> tuple[bool, str]:
    """Perform a TCP + verified TLS handshake against resolved IP literals only."""
    try:
        raw = connect_with_ips(ips, port, timeout=timeout)
    except TimeoutError:
        return False, "timeout"
    except ConnectionRefusedError:
        return False, "refused"
    except ConnectionResetError:
        return False, "reset"
    except OSError:
        return False, "connect_error"
    ctx = ssl_context or default_tls_context()
    try:
        with ctx.wrap_socket(raw, server_hostname=host):
            return True, ""
    except ssl.SSLError:
        return False, "tls_error"
    except OSError:
        return False, "tls_connect_error"
    finally:
        raw.close()


class PrivateDnsResolver:
    """Thread-safe DoH/DoT resolver with TTL caching (30 s min, 1 h max)."""

    def __init__(
        self,
        *,
        transport: DnsTransport | None = None,
        ssl_context: ssl.SSLContext | None = None,
        clock: Callable[[], float] = time.time,
    ) -> None:
        self._transport = transport
        self._ssl_context = ssl_context
        self._clock = clock
        self._lock = threading.Lock()
        self._cache: dict[tuple[str, str], tuple[float, list[str]]] = {}

    def clear_cache(self) -> None:
        with self._lock:
            self._cache.clear()

    def _send(self, provider: ParsedProvider, query_bytes: bytes, timeout: float) -> bytes:
        if self._transport is not None:
            return self._transport(provider, query_bytes, timeout)
        return default_transport(provider, query_bytes, timeout, ssl_context=self._ssl_context)

    def _lookup_family(
        self, domain: str, provider: ParsedProvider, qtype: int, timeout: float
    ) -> tuple[list[str], int | None]:
        txid = secrets.randbits(16)
        query = build_dns_query(domain, qtype, txid=txid)
        reply = self._send(provider, query, timeout)
        return parse_dns_response(reply, txid, qtype)

    def _get_cached(self, key: tuple[str, str]) -> list[str] | None:
        now = self._clock()
        with self._lock:
            entry = self._cache.get(key)
            if entry is None:
                return None
            expires_at, ips = entry
            if now >= expires_at:
                self._cache.pop(key, None)
                return None
            return list(ips)

    def _put_cached(self, key: tuple[str, str], ips: list[str], ttl: int) -> None:
        expires_at = self._clock() + clamp_ttl(ttl)
        with self._lock:
            self._cache[key] = (expires_at, list(ips))

    def _query_both_families(
        self, clean: str, provider: ParsedProvider, timeout: float
    ) -> tuple[list[str], int | None, list[DnsError]]:
        addrs: list[str] = []
        min_ttl: int | None = None
        errors: list[DnsError] = []
        for qtype in (TYPE_A, TYPE_AAAA):
            try:
                found, ttl = self._lookup_family(clean, provider, qtype, timeout)
            except DnsError as exc:
                errors.append(exc)
                continue
            addrs.extend(found)
            if found and ttl is not None:
                min_ttl = ttl if min_ttl is None else min(min_ttl, ttl)
        return addrs, min_ttl, errors

    def resolve(
        self,
        domain: str,
        provider: ParsedProvider,
        *,
        timeout: float = DEFAULT_QUERY_TIMEOUT,
        use_cache: bool = True,
    ) -> list[str]:
        """Resolve domain to IPv4/IPv6 addresses using provider (queries A and AAAA)."""
        clean = domain.strip().lower().rstrip(".")
        if is_ip_address(clean):
            return [clean.strip("[]")]
        key = (provider.canonical, clean)
        cached = self._get_cached(key) if use_cache else None
        if cached is not None:
            return cached
        addrs, min_ttl, errors = self._query_both_families(clean, provider, timeout)
        if addrs:
            if use_cache and min_ttl is not None:
                self._put_cached(key, addrs, min_ttl)
            return addrs
        if errors:
            raise errors[0]
        return []


def test_site_dns(
    host: str,
    provider_name: str,
    provider: ParsedProvider,
    resolver: PrivateDnsResolver,
    *,
    paired: bool = True,
    tls_prober: Callable[[str, int, list[str], float], tuple[bool, str]] | None = None,
) -> dict[str, Any]:
    """Look up host via provider and test a TLS handshake on 443 over this network."""
    deadline = time.monotonic() + TEST_TIMEOUT_SECS
    try:
        ips = resolver.resolve(host, provider, timeout=min(5.0, TEST_TIMEOUT_SECS), use_cache=False)
    except DnsError:
        return {
            "ok": False,
            "status": "provider_error",
            "message": f"Could not reach {provider_name}. Try another.",
            "addresses": [],
        }
    if not ips:
        return {
            "ok": False,
            "status": "no_address",
            "message": f"{provider_name} has no address for this site.",
            "addresses": [],
        }
    remaining = max(0.5, deadline - time.monotonic())
    probe = tls_prober or probe_tls_with_ips
    ok, _reason = probe(host, 443, ips, remaining)
    if ok:
        return {
            "ok": True,
            "status": "connected",
            "message": "Looked up and connected. Try the site.",
            "addresses": ips,
        }
    tail = "Use the phone." if paired else "Private DNS alone cannot fix this one."
    return {
        "ok": False,
        "status": "blocked",
        "message": f"Looked up, but the network still blocks it. {tail}",
        "addresses": ips,
    }
