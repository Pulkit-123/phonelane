"""Pure network health diagnostics: plain DNS, DoT (:853), DoH (:443), and TLS check."""

from __future__ import annotations

import secrets
import socket
import ssl
from collections.abc import Callable
from typing import Any

from dns_client import DnsTransport, default_tls_context, default_transport
from dns_wire import TYPE_A, DnsError, ParsedProvider, build_dns_query, parse_dns_response, validate_provider_address
from traffic_rules import CONTROL_PROBE_HOST, is_site_name, normalize_host

DEFAULT_DOH_PROBE = "https://1.1.1.1/dns-query"
DEFAULT_DOT_PROBE = "one.one.one.one"
DEFAULT_TEST_HOST = "example.com"
PROBE_TIMEOUT_SECS = 4.0

TlsChecker = Callable[[str, int, float], tuple[bool, str]]
PlainDnsChecker = Callable[[str, float], bool]


def build_verdict(
    *,
    plain_dns_ok: bool,
    dot_ok: bool,
    doh_ok: bool,
    control_tls_ok: bool,
) -> str:
    """Return a single plain-English recommendation for the current network."""
    if not control_tls_ok:
        return "TLS looks blocked or intercepted on this network. Use Mobile data."
    if doh_ok and not dot_ok:
        return "Port 853 (DNS over TLS) is blocked. Use an https:// DoH provider."
    if dot_ok and not doh_ok:
        return "DoH could not be reached, but DNS over TLS works. Use a bare hostname provider."
    if not doh_ok and not dot_ok:
        if plain_dns_ok:
            return "Private DNS (DoH and DoT) appears blocked. Use Mobile data for blocked sites."
        return "No DNS path responded. Check your connection or switch to Mobile data."
    return "Network looks healthy: DoH, DoT, and TLS all work."


def _default_plain_dns_check(host: str, _timeout: float) -> bool:
    try:
        infos = socket.getaddrinfo(host, 443, type=socket.SOCK_STREAM)
        return bool(infos)
    except OSError:
        return False


def _default_tls_check(host: str, port: int, timeout: float) -> tuple[bool, str]:
    ctx = default_tls_context()
    try:
        with socket.create_connection((host, port), timeout=timeout) as raw:
            with ctx.wrap_socket(raw, server_hostname=host):
                return True, ""
    except ssl.SSLError:
        return False, "tls_error"
    except TimeoutError:
        return False, "timeout"
    except OSError:
        return False, "connect_error"


def _probe_provider(
    address: str,
    host: str,
    transport: DnsTransport,
    timeout: float,
) -> tuple[bool, str]:
    try:
        parsed: ParsedProvider = validate_provider_address(address)
        txid = secrets.randbelow(0x10000)
        query = build_dns_query(host, TYPE_A, txid)
        reply = transport(parsed, query, timeout)
        parse_dns_response(reply, txid, TYPE_A)
        return True, ""
    except (DnsError, ValueError, OSError) as exc:
        return False, str(exc) or "failed"


def run_health_check(
    *,
    doh_address: str = DEFAULT_DOH_PROBE,
    dot_address: str = DEFAULT_DOT_PROBE,
    target_host: str = "",
    transport: DnsTransport | None = None,
    tls_checker: TlsChecker | None = None,
    plain_dns_checker: PlainDnsChecker | None = None,
    timeout: float = PROBE_TIMEOUT_SECS,
) -> dict[str, Any]:
    """Probe plain DNS, DoT (:853), DoH (:443), control TLS, and an optional site."""
    tx = transport or default_transport
    tls = tls_checker or _default_tls_check
    plain = plain_dns_checker or _default_plain_dns_check

    plain_ok = bool(plain(DEFAULT_TEST_HOST, timeout))
    dot_ok, dot_err = _probe_provider(dot_address, DEFAULT_TEST_HOST, tx, timeout)
    doh_ok, doh_err = _probe_provider(doh_address, DEFAULT_TEST_HOST, tx, timeout)
    control_tls_ok, control_err = tls(CONTROL_PROBE_HOST, 443, timeout)

    checks: list[dict[str, Any]] = [
        {"name": "Plain DNS", "ok": plain_ok, "detail": "Reachable" if plain_ok else "No reply"},
        {"name": "DNS over TLS (:853)", "ok": dot_ok, "detail": "Reachable" if dot_ok else (dot_err or "Blocked")},
        {"name": "DNS over HTTPS", "ok": doh_ok, "detail": "Reachable" if doh_ok else (doh_err or "Blocked")},
        {"name": "HTTPS handshake", "ok": control_tls_ok, "detail": "Verified" if control_tls_ok else (control_err or "Failed")},
    ]

    clean_target = normalize_host(target_host) if target_host.strip() else None
    if clean_target and is_site_name(clean_target):
        t_ok, t_err = tls(clean_target, 443, timeout)
        checks.append({
            "name": f"Site ({clean_target})",
            "ok": t_ok,
            "detail": "Connected" if t_ok else (t_err or "Blocked"),
        })

    verdict = build_verdict(
        plain_dns_ok=plain_ok,
        dot_ok=dot_ok,
        doh_ok=doh_ok,
        control_tls_ok=control_tls_ok,
    )
    return {"ok": plain_ok or dot_ok or doh_ok, "verdict": verdict, "checks": checks}
