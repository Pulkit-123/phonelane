"""Private DNS connection helper for the local HTTP/CONNECT relay."""

from __future__ import annotations

import socket
from typing import Any

from dns_client import connect_with_ips
from dns_wire import DnsError


def open_direct_socket(
    hp: tuple[str, int],
    hooks: Any,
    timeout: float = 10.0,
) -> tuple[socket.socket | None, str | None, OSError | None]:
    """Open a direct socket, resolving with Private DNS when configured.

    Returns (socket, dns_error_message, connect_exc).
    When dns_error_message is set, callers must never fall back to system DNS.
    """
    host, port = hp
    resolver = getattr(hooks, "resolve_private_dns", None)
    if resolver is None:
        return _connect_system_dns(hp, hooks.direct_connector, timeout)
    try:
        dns_result = resolver(host)
    except DnsError as exc:
        provider = exc.provider_name or "Private DNS provider"
        return None, f"Private DNS lookup failed via {provider} for {host}.\n", None
    if dns_result is None:
        return _connect_system_dns(hp, hooks.direct_connector, timeout)
    ips, provider_name = dns_result
    if not ips:
        return None, f"Private DNS failed: {provider_name} has no address for {host}.\n", None
    try:
        sock = connect_with_ips(ips, port, timeout=timeout, connector=hooks.direct_connector)
        return sock, None, None
    except OSError as exc:
        return None, None, exc


def _connect_system_dns(
    hp: tuple[str, int],
    connector: Any,
    timeout: float,
) -> tuple[socket.socket | None, str | None, OSError | None]:
    try:
        return connector(hp, timeout), None, None
    except OSError as exc:
        return None, None, exc
