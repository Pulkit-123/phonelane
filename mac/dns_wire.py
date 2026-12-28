"""Pure DNS wire format encoding/decoding and Private DNS provider validation (no I/O)."""

from __future__ import annotations

import ipaddress
import re
import struct
import urllib.parse
from dataclasses import dataclass
from typing import Any

from traffic_rules import is_ip_address, match_domain

TYPE_A = 1
TYPE_AAAA = 28
CLASS_IN = 1
DOT_PORT = 853
DOH_DEFAULT_PORT = 443
MIN_TTL_SECS = 30
MAX_TTL_SECS = 3600
RCODE_OK = 0
RCODE_NXDOMAIN = 3
MAX_NAME_POINTER_JUMPS = 16
MAX_PROVIDER_NAME_LEN = 60

PROVIDER_ADDR_ERROR = (
    "Enter an address like https://1.1.1.1/dns-query or a hostname like dns.quad9.net."
)

_HOST_LABEL_RE = re.compile(r"^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")

BUILTIN_PROVIDERS: tuple[dict[str, Any], ...] = (
    {
        "id": "cloudflare",
        "name": "Cloudflare",
        "address": "https://1.1.1.1/dns-query",
        "kind": "doh",
        "builtin": True,
    },
    {
        "id": "google",
        "name": "Google",
        "address": "https://8.8.8.8/dns-query",
        "kind": "doh",
        "builtin": True,
    },
    {
        "id": "quad9",
        "name": "Quad9",
        # Quad9's DoH needs HTTP/2, which the standard library cannot speak, so use DoT.
        "address": "dns.quad9.net",
        "kind": "dot",
        "builtin": True,
    },
)
BUILTIN_IDS: frozenset[str] = frozenset(p["id"] for p in BUILTIN_PROVIDERS)


class DnsError(OSError):
    """Raised when a DNS reply is malformed, rejected, or a provider fails."""

    def __init__(self, message: str, provider_name: str = "") -> None:
        super().__init__(message)
        self.provider_name = provider_name


@dataclass(frozen=True)
class ParsedProvider:
    kind: str  # "doh" or "dot"
    host: str
    port: int
    path: str
    canonical: str


def _is_valid_host_or_ip(host: str) -> bool:
    clean = host.strip().lower().rstrip(".")
    if not clean or len(clean) > 253:
        return False
    if is_ip_address(clean):
        return True
    if any(ch in clean for ch in (" ", "\t", "\r", "\n", ":")):
        return False
    labels = clean.split(".")
    if len(labels) < 2 and not is_ip_address(clean):
        return False
    if labels[-1].isdigit():
        return False
    return all(_HOST_LABEL_RE.match(lbl) is not None for lbl in labels)


def _split_doh_url(text: str) -> tuple[urllib.parse.SplitResult, int | None]:
    # http.client cannot send non-ASCII: it would fail at lookup time, not as a DnsError.
    if not (text.isascii() and text.isprintable()) or " " in text:
        raise ValueError(PROVIDER_ADDR_ERROR)
    try:
        parsed = urllib.parse.urlsplit(text)
        port = parsed.port
    except ValueError as exc:
        raise ValueError(PROVIDER_ADDR_ERROR) from exc
    if parsed.scheme.lower() != "https" or parsed.username or parsed.password or parsed.fragment:
        raise ValueError(PROVIDER_ADDR_ERROR)
    return parsed, port


def _parse_doh_address(text: str) -> ParsedProvider:
    parsed, port = _split_doh_url(text)
    host = (parsed.hostname or "").strip().lower().rstrip(".")
    if not _is_valid_host_or_ip(host):
        raise ValueError(PROVIDER_ADDR_ERROR)
    resolved_port = DOH_DEFAULT_PORT if port is None else port
    if not (1 <= resolved_port <= 65535):
        raise ValueError(PROVIDER_ADDR_ERROR)
    path = parsed.path or "/"
    if parsed.query:
        path = f"{path}?{parsed.query}"
    display_host = f"[{host}]" if ":" in host else host
    port_part = "" if resolved_port == DOH_DEFAULT_PORT else f":{resolved_port}"
    canonical = f"https://{display_host}{port_part}{path}"
    return ParsedProvider(kind="doh", host=host, port=resolved_port, path=path, canonical=canonical)


def _parse_dot_address(text: str) -> ParsedProvider:
    if any(ch in text for ch in ("/", "?", "#", " ", "\t", "\r", "\n")) or "://" in text:
        raise ValueError(PROVIDER_ADDR_ERROR)
    candidate = text[1:-1] if text.startswith("[") and text.endswith("]") else text
    if not _is_valid_host_or_ip(candidate):
        raise ValueError(PROVIDER_ADDR_ERROR)
    host = candidate.strip().lower().rstrip(".")
    canonical = f"[{host}]" if ":" in host else host
    return ParsedProvider(kind="dot", host=host, port=DOT_PORT, path="", canonical=canonical)


def validate_provider_address(raw: str) -> ParsedProvider:
    """Validate a Private DNS address: https://... (DoH) or bare hostname/IP (DoT :853)."""
    if not isinstance(raw, str):
        raise ValueError(PROVIDER_ADDR_ERROR)  # noqa: TRY004  # ValueError is what the page reports as a bad request
    text = raw.strip()
    if not text or len(text) > 512:
        raise ValueError(PROVIDER_ADDR_ERROR)
    if text.lower().startswith("https://"):
        return _parse_doh_address(text)
    return _parse_dot_address(text)


def validate_provider_name(raw: str) -> str:
    """Validate a user-chosen provider label."""
    if not isinstance(raw, str):
        raise ValueError("Enter a name for this provider.")  # noqa: TRY004  # ValueError is what the page reports as a bad request
    name = raw.strip()
    if not name:
        raise ValueError("Enter a name for this provider.")
    if len(name) > MAX_PROVIDER_NAME_LEN:
        raise ValueError(f"Provider name must be at most {MAX_PROVIDER_NAME_LEN} characters.")
    return name


def clamp_ttl(ttl: int) -> int:
    """Clamp a DNS record TTL to [30 s, 1 h]."""
    return max(MIN_TTL_SECS, min(MAX_TTL_SECS, int(ttl)))


def _encode_qname(domain: str) -> bytes:
    clean = domain.strip().lower().rstrip(".")
    if not clean or len(clean) > 253:
        raise ValueError(f"Invalid domain name: {domain!r}")
    out = bytearray()
    for label in clean.split("."):
        encoded = label.encode("ascii")
        if not encoded or len(encoded) > 63:
            raise ValueError(f"Invalid domain label: {label!r}")
        out.append(len(encoded))
        out.extend(encoded)
    out.append(0)
    return bytes(out)


def build_dns_query(domain: str, qtype: int, txid: int = 0) -> bytes:
    """Build an RFC 1035 recursive DNS query packet for domain and qtype (A=1, AAAA=28)."""
    if qtype not in (TYPE_A, TYPE_AAAA):
        raise ValueError(f"Unsupported query type: {qtype}")
    header = struct.pack("!HHHHHH", txid & 0xFFFF, 0x0100, 1, 0, 0, 0)
    question = _encode_qname(domain) + struct.pack("!HH", qtype, CLASS_IN)
    return header + question


def _read_pointer_target(data: bytes, pos: int) -> int:
    if pos + 1 >= len(data):
        raise DnsError("Truncated DNS compression pointer")
    target = ((data[pos] & 0x3F) << 8) | data[pos + 1]
    if target >= len(data):
        raise DnsError("DNS compression pointer out of bounds")
    return target


def _skip_dns_name(data: bytes, offset: int) -> int:
    """Advance past a DNS wire name (handling compression pointers) and return the next offset."""
    end, pos, jumps = len(data), offset, 0
    after_jump = -1
    while pos < end:
        length = data[pos]
        if length == 0:
            return after_jump if after_jump >= 0 else pos + 1
        top = length & 0xC0
        if top == 0xC0:
            jumps += 1
            if jumps > MAX_NAME_POINTER_JUMPS:
                raise DnsError("DNS compression pointer loop")
            if after_jump < 0:
                after_jump = pos + 2
            pos = _read_pointer_target(data, pos)
            continue
        if top != 0 or pos + 1 + length > end:
            raise DnsError("Invalid or truncated DNS label")
        pos += 1 + length
    raise DnsError("Unterminated DNS name")


def _parse_header(data: bytes, expected_txid: int) -> tuple[int, int, int]:
    if len(data) < 12:
        raise DnsError("DNS response too short")
    txid, flags, qdcount, ancount, _, _ = struct.unpack("!HHHHHH", data[:12])
    if txid != (expected_txid & 0xFFFF):
        raise DnsError("DNS transaction ID mismatch")
    if (flags & 0x8000) == 0:
        raise DnsError("DNS packet is not a response")
    if (flags & 0x0200) != 0:
        raise DnsError("DNS response was truncated")
    rcode = flags & 0x000F
    if rcode == RCODE_NXDOMAIN:
        return qdcount, ancount, rcode
    if rcode != RCODE_OK:
        raise DnsError(f"DNS server returned error code {rcode}")
    return qdcount, ancount, rcode


def _decode_rdata(rtype: int, rdata: bytes) -> str | None:
    if rtype == TYPE_A:
        if len(rdata) != 4:
            raise DnsError("Malformed A record length")
        return str(ipaddress.IPv4Address(rdata))
    if rtype == TYPE_AAAA:
        if len(rdata) != 16:
            raise DnsError("Malformed AAAA record length")
        return str(ipaddress.IPv6Address(rdata))
    return None


def _read_answer_record(
    data: bytes, pos: int, expected_qtype: int
) -> tuple[int, str | None, int | None]:
    pos = _skip_dns_name(data, pos)
    if pos + 10 > len(data):
        raise DnsError("Truncated DNS answer header")
    rtype, rclass, ttl, rdlength = struct.unpack("!HHIH", data[pos : pos + 10])
    pos += 10
    if pos + rdlength > len(data):
        raise DnsError("Truncated DNS answer data")
    rdata = data[pos : pos + rdlength]
    pos += rdlength
    if rclass != CLASS_IN or rtype not in (TYPE_A, TYPE_AAAA):
        return pos, None, None
    addr = _decode_rdata(rtype, rdata)
    if rtype != expected_qtype:
        return pos, None, None
    return pos, addr, ttl


def parse_dns_response(
    data: bytes, expected_txid: int, expected_qtype: int
) -> tuple[list[str], int | None]:
    """Parse A or AAAA records from an RFC 1035 DNS reply.

    Returns (addresses, min_ttl). NXDOMAIN or empty NOERROR returns ([], None).
    Raises DnsError on malformed packets, txid mismatch, truncation, or server errors.
    """
    qdcount, ancount, rcode = _parse_header(data, expected_txid)
    if rcode == RCODE_NXDOMAIN:
        return [], None
    pos = 12
    for _ in range(qdcount):
        pos = _skip_dns_name(data, pos)
        if pos + 4 > len(data):
            raise DnsError("Truncated DNS question section")
        pos += 4

    addresses: list[str] = []
    min_ttl: int | None = None
    for _ in range(ancount):
        pos, addr, ttl = _read_answer_record(data, pos, expected_qtype)
        if addr is None or ttl is None:
            continue
        addresses.append(addr)
        min_ttl = ttl if min_ttl is None else min(min_ttl, ttl)
    return addresses, min_ttl


def find_site_provider(
    raw_host: str,
    site_providers: dict[str, str],
    providers_by_id: dict[str, dict[str, Any]],
) -> dict[str, Any] | None:
    """Return the provider dict for raw_host using most-specific domain match, or None.

    Raises DnsError when the matching row names a provider that is gone: never fall back to Network's DNS.
    """
    host = raw_host.strip().lower().rstrip(".")
    if not host or not site_providers:
        return None
    best_len = -1
    best_pid = ""
    for rule, pid in site_providers.items():
        if not rule or not pid:
            continue
        if match_domain(host, rule) and len(rule) > best_len:
            best_len = len(rule)
            best_pid = pid
    if not best_pid:
        return None
    provider = providers_by_id.get(best_pid)
    if provider is None:
        raise DnsError("The saved provider for this site is missing. Pick one again.", provider_name="a missing provider")
    return provider
