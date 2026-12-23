"""Reading the fields of a control-page POST body."""

from __future__ import annotations

from typing import Any

from traffic_rules import parse_limit_bytes


class BodyTooLargeError(ValueError):
    """Raised when an HTTP POST body exceeds the size limit."""


def req_str(body: dict[str, Any], key: str) -> str:
    val = body.get(key)
    if not isinstance(val, str):
        raise TypeError(f"{key} must be a string.")
    return val


def opt_str(body: dict[str, Any], key: str) -> str | None:
    val = body.get(key)
    if val is not None and not isinstance(val, str):
        raise TypeError(f"{key} must be a string.")
    return val


def opt_limit(body: dict[str, Any], mb_key: str, bytes_key: str, present: bool = True) -> int | None:
    if not present or (mb_key not in body and bytes_key not in body):
        return None
    return parse_limit_bytes(body.get(mb_key), body.get(bytes_key))


def parse_proxy_port(raw_port: Any) -> int | None:
    if isinstance(raw_port, bool):
        return None
    try:
        port = int(raw_port)
    except (ValueError, TypeError):
        return None
    return port if 1 <= port <= 65535 else None
