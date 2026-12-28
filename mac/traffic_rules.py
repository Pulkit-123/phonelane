"""Pure host matching, URL extraction, timing validation, and data-limit rules."""

from __future__ import annotations

import datetime
import ipaddress
import math
import re
import urllib.parse
from dataclasses import dataclass, field
from typing import Any

CLAUDE_HOSTS = (
    "anthropic.com",
    "claude.ai",
    "claude.com",
    "claudeusercontent.com",
)
CLAUDE_PROBE_HOSTS = {
    "anthropic.com": "api.anthropic.com",
    "claude.ai": "claude.ai",
    "claude.com": "claude.com",
    "claudeusercontent.com": "claudeusercontent.com",
}

DEFAULT_RESTORE_DELAY_SECS = 60
DEFAULT_RESET_TIME_MINS = 10
MIN_RESTORE_DELAY_SECS = 5
MAX_RESTORE_DELAY_SECS = 3600
MIN_RESET_TIME_MINS = 1
MAX_RESET_TIME_MINS = 180
CAMPUS_PROBE_INTERVAL_SECS = 180.0
CAMPUS_CONFIRM_INTERVAL_SECS = 15.0
AUTO_PROBE_COOLDOWN_SECS = 300.0
CONTROL_PROBE_HOST = "connectivitycheck.gstatic.com"
AUTO_DETECT_FAIL_THRESHOLD = 2
AUTO_DETECT_MIN_SPAN_SECS = 15.0
AUTO_DETECT_WINDOW_SECS = 600.0
MAX_AUTO_HOSTS_PER_HOUR = 10
MAX_LOG_ENTRIES = 200

_LABEL_RE = re.compile(r"^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
_TWO_PART_SLDS = frozenset({"co", "com", "org", "net", "edu", "gov", "ac"})
_SHARED_HOSTING_DOMAINS = frozenset(
    {
        "cloudfront.net",
        "herokuapp.com",
        "github.io",
        "pages.dev",
        "vercel.app",
        "netlify.app",
        "amazonaws.com",
        "googleapis.com",
        "azurewebsites.net",
        "workers.dev",
    }
)
_CDN_SUFFIXES = (
    "-cdn",
    "-assets",
    "-static",
    "-media",
    "-img",
    "-images",
    "-api",
    "-edge",
    "-cache",
    "-content",
    "-files",
)


@dataclass(frozen=True)
class RouteDecision:
    use_phone: bool
    track_host: str
    reason: str
    limit_reached: bool = False


@dataclass(frozen=True)
class RoutingState:
    active: bool
    phone_ready: bool
    custom_hosts: list[dict[str, Any]]
    campus_ok_map: dict[str, bool]
    daily_limit_bytes: int
    site_limits: dict[str, int]
    total_bytes_today: int
    site_bytes_today: dict[str, int]
    claude_disabled: frozenset[str] = field(default_factory=frozenset)
    group_limits: dict[str, int] = field(default_factory=dict)
    group_bytes_today: dict[str, int] = field(default_factory=dict)


def is_ip_address(host: str) -> bool:
    """Return True if host is a bare IPv4 or IPv6 address."""
    clean = host.strip().strip("[]")
    if not clean:
        return False
    try:
        ipaddress.ip_address(clean)
        return True
    except ValueError:
        return False


def _strip_cdn_suffix(brand: str) -> str:
    for suffix in _CDN_SUFFIXES:
        if brand.endswith(suffix) and len(brand) > len(suffix):
            return brand[: -len(suffix)]
    return brand


def host_group_name(raw_host: str) -> str:
    """Return a brand/group name for related hosts (e.g. poki.com, a.poki-cdn.com, t.poki.io -> 'poki')."""
    host = raw_host.strip().lower().rstrip(".")
    if not host or is_ip_address(host):
        return host
    if find_matching_claude_host(host) is not None:
        return "claude"
    labels = host.split(".")
    if len(labels) < 2:
        return host
    is_two_part = len(labels) >= 3 and len(labels[-1]) == 2 and labels[-2] in _TWO_PART_SLDS
    if not is_two_part and len(labels) >= 3 and ".".join(labels[-2:]) in _SHARED_HOSTING_DOMAINS:
        return f"{labels[-3]}.{labels[-2]}"
    brand = labels[-3] if is_two_part else labels[-2]
    return _strip_cdn_suffix(brand)


def normalize_host(raw: str) -> str | None:
    """Extract and normalize a hostname from a pasted URL, host:port, or bare host."""
    text = raw.strip()
    if not text or len(text) > 2048:
        return None
    if "://" in text:
        parsed = urllib.parse.urlparse(text)
        host = parsed.hostname or ""
    elif any(ch in text for ch in ("/", "?", "#")):
        parsed = urllib.parse.urlparse(f"http://{text}")
        host = parsed.hostname or ""
    else:
        host = _strip_port(text)
    host = host.strip().lower().rstrip(".")
    if not _is_valid_hostname(host):
        return None
    return host


def _strip_port(text: str) -> str:
    if text.startswith("[") and "]" in text:
        return text[1 : text.index("]")]
    if text.count(":") == 1:
        return text.split(":", 1)[0]
    return text


_SHARED_SECOND_LEVELS = ("ac", "co", "com", "edu", "gov", "net", "org")


def is_site_name(host: str) -> bool:
    """A name a person can tick: has an ending, is not an address, and is not just a shared ending."""
    labels = host.split(".")
    if len(labels) < 2 or is_ip_address(host) or labels[-1].isdigit():
        return False
    return not (len(labels) == 2 and len(labels[1]) == 2 and labels[0] in _SHARED_SECOND_LEVELS)


def _is_valid_hostname(host: str) -> bool:
    if not host or len(host) > 253:
        return False
    labels = host.split(".")
    return all(_LABEL_RE.match(lbl) is not None for lbl in labels)


def match_domain(host: str, domain: str) -> bool:
    """Return True if host equals domain or is a subdomain of domain."""
    return host == domain or host.endswith(f".{domain}")


def find_matching_claude_host(host: str) -> str | None:
    """Return the matching base Claude domain for host, or None."""
    for base in CLAUDE_HOSTS:
        if match_domain(host, base):
            return base
    return None


def find_matching_custom_host(
    host: str, custom_hosts: list[dict[str, Any]]
) -> dict[str, Any] | None:
    """Return the most specific custom host entry matching host, or None."""
    best: dict[str, Any] | None = None
    best_len = -1
    for entry in custom_hosts:
        rule = str(entry.get("host", ""))
        if rule and match_domain(host, rule) and len(rule) > best_len:
            best = entry
            best_len = len(rule)
    return best


def validate_timings(restore_delay_s: Any, reset_time_min: Any) -> tuple[int, int]:
    """Validate restore delay (seconds) and reset time (minutes)."""
    if isinstance(restore_delay_s, bool) or isinstance(reset_time_min, bool):
        raise ValueError("Restore delay and reset time must be whole numbers.")  # noqa: TRY004  # ValueError is what the page reports as a bad request
    try:
        delay = int(restore_delay_s)
        reset_min = int(reset_time_min)
    except (ValueError, TypeError) as exc:
        raise ValueError("Restore delay and reset time must be whole numbers.") from exc
    if not (MIN_RESTORE_DELAY_SECS <= delay <= MAX_RESTORE_DELAY_SECS):
        raise ValueError(
            f"Restore delay must be between {MIN_RESTORE_DELAY_SECS} and {MAX_RESTORE_DELAY_SECS} seconds."
        )
    if not (MIN_RESET_TIME_MINS <= reset_min <= MAX_RESET_TIME_MINS):
        raise ValueError(
            f"Reset time must be between {MIN_RESET_TIME_MINS} and {MAX_RESET_TIME_MINS} minutes."
        )
    if delay > reset_min * 60:
        raise ValueError("Restore delay cannot be longer than reset time.")
    return delay, reset_min


def parse_limit_bytes(mb_val: Any = None, bytes_val: Any = None) -> int:
    """Parse an optional limit in MB or bytes into non-negative integer bytes (0 = no limit)."""
    if bytes_val is not None:
        if isinstance(bytes_val, bool):
            raise ValueError("Limit bytes must be a number.")
        try:
            val = int(bytes_val)
        except (ValueError, TypeError) as exc:
            raise ValueError("Limit bytes must be a number.") from exc
        if val < 0:
            raise ValueError("Limit cannot be negative.")
        return val
    if mb_val is None or str(mb_val).strip() == "":
        return 0
    if isinstance(mb_val, bool):
        raise ValueError("Limit (MB) must be a number.")  # noqa: TRY004  # ValueError is what the page reports as a bad request
    try:
        mb = float(mb_val)
    except (ValueError, TypeError) as exc:
        raise ValueError("Limit (MB) must be a number.") from exc
    total = mb * 1024 * 1024
    if not math.isfinite(mb) or mb < 0 or not math.isfinite(total):
        raise ValueError("Limit cannot be negative or non-finite.")
    return int(total)


def local_date_str(ts: float) -> str:
    """Return local YYYY-MM-DD for a unix timestamp."""
    return datetime.datetime.fromtimestamp(ts).strftime("%Y-%m-%d")


def ensure_today_usage(state: dict[str, Any], today: str) -> None:
    """Reset daily mobile byte counters when the local date rolls over."""
    if state.get("usage_date") != today:
        state["usage_date"] = today
        state["total_bytes_today"] = 0
        state["site_bytes_today"] = {}


def is_daily_limit_reached(daily_limit_bytes: int, total_bytes_today: int) -> bool:
    return daily_limit_bytes > 0 and total_bytes_today >= daily_limit_bytes


def _is_key_limit_reached(key: str, limits: dict[str, int], used_map: dict[str, int]) -> bool:
    limit = int(limits.get(key, 0))
    used = int(used_map.get(key, 0))
    return limit > 0 and used >= limit


def is_site_limit_reached(
    rule_host: str, site_limits: dict[str, int], site_bytes_today: dict[str, int]
) -> bool:
    return _is_key_limit_reached(rule_host, site_limits, site_bytes_today)


def is_group_limit_reached(
    group: str, group_limits: dict[str, int], group_bytes_today: dict[str, int]
) -> bool:
    return _is_key_limit_reached(group, group_limits, group_bytes_today)


def decide_relay_route(raw_host: str, state: RoutingState) -> RouteDecision:
    """Decide whether the relay should send raw_host over phone or direct."""
    host = raw_host.strip().lower().rstrip(".")
    if not host:
        return RouteDecision(use_phone=False, track_host="", reason="invalid")

    claude_key = find_matching_claude_host(host)
    if claude_key is not None:
        return _decide_claude_route(claude_key, state)

    entry = find_matching_custom_host(host, state.custom_hosts)
    if entry is not None:
        return _decide_custom_route(entry, state)

    return RouteDecision(use_phone=False, track_host=host, reason="direct_unknown")


def _decide_claude_route(claude_key: str, state: RoutingState) -> RouteDecision:
    if claude_key in state.claude_disabled:
        return RouteDecision(use_phone=False, track_host=claude_key, reason="unticked")
    if not (state.active and state.phone_ready):
        return RouteDecision(use_phone=False, track_host=claude_key, reason="inactive")
    limit_hit = is_site_limit_reached(claude_key, state.site_limits, state.site_bytes_today) or is_group_limit_reached(
        "claude", state.group_limits, state.group_bytes_today
    )
    if state.campus_ok_map.get(claude_key, False):
        return RouteDecision(use_phone=False, track_host=claude_key, reason="campus_back", limit_reached=limit_hit)
    if limit_hit:
        return RouteDecision(use_phone=False, track_host=claude_key, reason="site_limit", limit_reached=True)
    return RouteDecision(use_phone=True, track_host=claude_key, reason="claude")


def _decide_custom_route(entry: dict[str, Any], state: RoutingState) -> RouteDecision:
    rule_host = str(entry.get("host", ""))
    if not entry.get("enabled", True):
        return RouteDecision(use_phone=False, track_host=rule_host, reason="unticked")
    if not (state.active and state.phone_ready):
        return RouteDecision(use_phone=False, track_host=rule_host, reason="inactive")
    group = host_group_name(rule_host)
    limit_hit = (
        is_daily_limit_reached(state.daily_limit_bytes, state.total_bytes_today)
        or is_site_limit_reached(rule_host, state.site_limits, state.site_bytes_today)
        or is_group_limit_reached(group, state.group_limits, state.group_bytes_today)
    )
    if state.campus_ok_map.get(rule_host, False):
        return RouteDecision(use_phone=False, track_host=rule_host, reason="campus_back", limit_reached=limit_hit)
    if limit_hit:
        return RouteDecision(use_phone=False, track_host=rule_host, reason="limit_reached", limit_reached=True)
    return RouteDecision(use_phone=True, track_host=rule_host, reason="custom")


def group_bytes_map(site_bytes: dict[str, int]) -> dict[str, int]:
    """Aggregate per-host byte counts into group totals."""
    totals: dict[str, int] = {}
    for host, val in site_bytes.items():
        grp = host_group_name(str(host))
        totals[grp] = totals.get(grp, 0) + int(val)
    return totals


def _group_entry(
    name: str,
    members: list[dict[str, Any]],
    group_limits: dict[str, int],
    group_bytes: dict[str, int],
    daily_reached: bool,
    is_claude: bool,
) -> dict[str, Any]:
    used = int(group_bytes.get(name, sum(int(m["bytes_today"]) for m in members)))
    lim = int(group_limits.get(name, 0))
    grp_reached = is_group_limit_reached(name, group_limits, group_bytes)
    return {
        "group": name,
        "is_claude": is_claude,
        "enabled": any(bool(m["enabled"]) for m in members),
        "all_enabled": all(bool(m["enabled"]) for m in members),
        "bytes_today": used,
        "limit_bytes": lim,
        "limit_reached": bool(grp_reached or (not is_claude and daily_reached)),
        "campus_ok": bool(members) and all(bool(m["campus_ok"]) for m in members),
        "hosts": members,
    }


def build_groups_view(
    hosts_out: list[dict[str, Any]],
    claude_out: list[dict[str, Any]],
    group_limits: dict[str, int],
    group_bytes: dict[str, int],
    daily_reached: bool,
) -> list[dict[str, Any]]:
    """Group custom host views by brand name and append the built-in Claude group."""
    grouped: dict[str, list[dict[str, Any]]] = {}
    for item in hosts_out:
        grouped.setdefault(host_group_name(item["host"]), []).append(item)
    views = [
        _group_entry(name, members, group_limits, group_bytes, daily_reached, False)
        for name, members in grouped.items()
    ]
    views.append(_group_entry("claude", claude_out, group_limits, group_bytes, False, True))
    return views
