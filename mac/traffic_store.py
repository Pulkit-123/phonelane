"""Persistent traffic rules, data usage/limits, blocked log, and campus probe manager."""

from __future__ import annotations

import threading
from collections.abc import Callable
from typing import Any

from phone_client import probe_direct_tls
from state_store import save_json_dict
from traffic_rules import (
    AUTO_DETECT_FAIL_THRESHOLD,
    AUTO_DETECT_MIN_SPAN_SECS,
    AUTO_DETECT_WINDOW_SECS,
    AUTO_PROBE_COOLDOWN_SECS,
    CAMPUS_CONFIRM_INTERVAL_SECS,
    CAMPUS_PROBE_INTERVAL_SECS,
    CLAUDE_HOSTS,
    CLAUDE_PROBE_HOSTS,
    CONTROL_PROBE_HOST,
    DEFAULT_RESET_TIME_MINS,
    DEFAULT_RESTORE_DELAY_SECS,
    MAX_AUTO_HOSTS_PER_HOUR,
    MAX_LOG_ENTRIES,
    RouteDecision,
    RoutingState,
    build_groups_view,
    decide_relay_route,
    ensure_today_usage,
    find_matching_claude_host,
    group_bytes_map,
    host_group_name,
    is_daily_limit_reached,
    is_ip_address,
    is_site_limit_reached,
    is_site_name,
    local_date_str,
    normalize_host,
    validate_timings,
)

from relay import RelayPolicyHooks


class TrafficPolicyManager:
    """Thread-safe manager for host list, blocked log, data limits, and campus probes."""

    def __init__(
        self,
        lock: threading.Lock,
        state: dict[str, Any],
        state_path: Any,
        clock: Callable[[], float],
    ) -> None:
        self.lock = lock
        self.state = state
        self.state_path = state_path
        self.clock = clock
        raw_ok = self.state.get("campus_ok_map")
        self.campus_ok_map: dict[str, bool] = (
            {str(k): bool(v) for k, v in raw_ok.items()} if isinstance(raw_ok, dict) else {}
        )
        self.campus_streak_map: dict[str, int] = {}
        self.last_unknown_probe: dict[str, float] = {}
        self.auto_fail_history: dict[str, list[float]] = {}
        self.auto_added_times: list[float] = []
        self.last_campus_probe_time: float | None = None
        self.last_network_sig: tuple[str, str | None] | None = None
        self.on_hosts_changed: Callable[[], None] | None = None
        self.on_event: Callable[[str, str], None] | None = None

    @staticmethod
    def init_state_defaults(state: dict[str, Any], now: float) -> None:
        defaults: dict[str, Any] = {
            "restore_delay_s": DEFAULT_RESTORE_DELAY_SECS, "reset_time_min": DEFAULT_RESET_TIME_MINS,
            "custom_hosts": [], "blocked_log": [], "daily_limit_bytes": 0,
            "site_limits": {}, "group_limits": {}, "claude_disabled": [], "campus_ok_map": {},
        }
        for k, v in defaults.items():
            state.setdefault(k, v)
        ensure_today_usage(state, local_date_str(now))

    def _build_routing_state_locked(self) -> RoutingState:
        ensure_today_usage(self.state, local_date_str(self.clock()))
        phone_ready = bool(self.state.get("phone_ip") and self.state.get("cert_fp"))
        site_bytes = dict(self.state.get("site_bytes_today", {}))
        return RoutingState(
            active=bool(self.state.get("active", False)),
            phone_ready=phone_ready,
            custom_hosts=list(self.state.get("custom_hosts", [])),
            campus_ok_map=dict(self.campus_ok_map),
            daily_limit_bytes=int(self.state.get("daily_limit_bytes", 0)),
            site_limits=dict(self.state.get("site_limits", {})),
            total_bytes_today=int(self.state.get("total_bytes_today", 0)),
            site_bytes_today=site_bytes,
            claude_disabled=frozenset(str(h) for h in self.state.get("claude_disabled", [])),
            group_limits=dict(self.state.get("group_limits", {})),
            group_bytes_today=group_bytes_map(site_bytes),
        )

    def decide_route(self, host: str) -> RouteDecision:
        with self.lock:
            return decide_relay_route(host, self._build_routing_state_locked())

    def record_bytes(self, track_host: str, count: int) -> None:
        if count <= 0:
            return
        clean_host = track_host.strip().lower().rstrip(".")
        with self.lock:
            ensure_today_usage(self.state, local_date_str(self.clock()))
            self.state["total_bytes_today"] = int(self.state.get("total_bytes_today", 0)) + count
            if clean_host:
                site_map = self.state.setdefault("site_bytes_today", {})
                site_map[clean_host] = int(site_map.get(clean_host, 0)) + count
            try:
                save_json_dict(self.state_path, self.state)
            except OSError:
                return

    def should_probe_unknown(self, host: str) -> bool:
        norm = normalize_host(host)
        if not norm or is_ip_address(norm):
            return False
        now = self.clock()
        with self.lock:
            last = self.last_unknown_probe.get(norm)
            return last is None or (now - last) >= AUTO_PROBE_COOLDOWN_SECS

    def mark_probed_unknown(self, host: str) -> None:
        norm = normalize_host(host)
        if not norm:
            return
        with self.lock:
            self.last_unknown_probe[norm] = self.clock()

    def _control_host_ok(self, direct_prober: Callable[[str, int], tuple[bool, str]]) -> bool:
        ok, _ = direct_prober(CONTROL_PROBE_HOST, 443)
        return ok

    def _is_group_ticked_locked(self, group: str) -> bool:
        return any(
            host_group_name(str(h.get("host", ""))) == group and bool(h.get("enabled", True))
            for h in self.state.get("custom_hosts", [])
        )

    def _record_fail_and_ready_locked(self, host: str, now: float) -> bool:
        hist = [t for t in self.auto_fail_history.get(host, []) if (now - t) <= AUTO_DETECT_WINDOW_SECS]
        if not hist or (now - hist[-1]) >= AUTO_DETECT_MIN_SPAN_SECS:
            hist.append(now)
        self.auto_fail_history[host] = hist
        if len(hist) < AUTO_DETECT_FAIL_THRESHOLD:
            return False
        self.auto_added_times = [t for t in self.auto_added_times if (now - t) < 3600.0]
        return len(self.auto_added_times) < MAX_AUTO_HOSTS_PER_HOUR

    def _add_or_check_auto_host_locked(
        self, host: str, now: float, immediate_mode: bool
    ) -> tuple[bool, bool, bool]:
        hosts: list[dict[str, Any]] = self.state.setdefault("custom_hosts", [])
        existing = next((h for h in hosts if h.get("host") == host), None)
        if existing is not None:
            return True, False, bool(existing.get("enabled", True))
        if not immediate_mode and not self._record_fail_and_ready_locked(host, now):
            return False, False, False
        enabled = True if immediate_mode else self._is_group_ticked_locked(host_group_name(host))
        hosts.append({"host": host, "enabled": enabled, "source": "auto"})
        self.auto_fail_history.pop(host, None)
        if not immediate_mode:
            self.auto_added_times.append(now)
        return True, True, enabled

    def _append_blocked_log_locked(self, host: str, reason: str, now: float) -> None:
        log: list[dict[str, Any]] = self.state.setdefault("blocked_log", [])
        log.append({"host": host, "reason": reason, "ts": now})
        if len(log) > MAX_LOG_ENTRIES:
            self.state["blocked_log"] = log[-MAX_LOG_ENTRIES:]
        save_json_dict(self.state_path, self.state)

    def _notify_auto_blocked(self, host: str, reason: str, enabled_for_route: bool) -> None:
        if self.on_event is not None:
            self.on_event("campus blocked", f"{host} ({reason})")
        if enabled_for_route and self.on_hosts_changed is not None:
            self.on_hosts_changed()

    def record_auto_blocked(
        self,
        raw_host: str,
        reason: str,
        direct_prober: Callable[[str, int], tuple[bool, str]] | None = None,
        immediate: bool = False,
    ) -> bool:
        host = normalize_host(raw_host)
        if not host or is_ip_address(host) or find_matching_claude_host(host) is not None:
            return False
        immediate_mode = immediate or direct_prober is None
        if not immediate_mode and direct_prober is not None and not self._control_host_ok(direct_prober):
            return False
        now = self.clock()
        with self.lock:
            proceed, changed, enabled_for_route = self._add_or_check_auto_host_locked(
                host, now, immediate_mode
            )
            if not proceed:
                return False
            self._append_blocked_log_locked(host, reason, now)
        if changed:
            self._notify_auto_blocked(host, reason, enabled_for_route)
        return enabled_for_route

    def has_custom_host(self, raw: str) -> tuple[bool, bool]:
        host = normalize_host(raw)
        if not host:
            return False, False
        with self.lock:
            existing = next((h for h in self.state.get("custom_hosts", []) if h.get("host") == host), None)
            if existing is None:
                return False, False
            return True, bool(existing.get("enabled", True))

    def add_manual_host(self, raw: str) -> str:
        host = normalize_host(raw)
        if not host or not is_site_name(host):
            raise ValueError("Enter a site name such as poki.com, not an address or a bare ending like co.in.")
        if find_matching_claude_host(host) is not None:
            raise ValueError(f"{host} is already routed in the built-in Claude group.")
        with self.lock:
            hosts: list[dict[str, Any]] = self.state.setdefault("custom_hosts", [])
            existing = next((h for h in hosts if h.get("host") == host), None)
            if existing is not None:
                existing["enabled"] = True
            else:
                hosts.append({"host": host, "enabled": True, "source": "manual"})
            save_json_dict(self.state_path, self.state)
        if self.on_hosts_changed is not None:
            self.on_hosts_changed()
        return host

    def toggle_host(self, raw_host: str, enabled: bool) -> None:
        host = normalize_host(raw_host)
        if not host:
            raise ValueError("Invalid host.")
        with self.lock:
            if host in CLAUDE_HOSTS:
                disabled = [str(h) for h in self.state.get("claude_disabled", []) if h != host]
                if not enabled:
                    disabled.append(host)
                self.state["claude_disabled"] = disabled
            else:
                hosts: list[dict[str, Any]] = self.state.setdefault("custom_hosts", [])
                target = next((h for h in hosts if h.get("host") == host), None)
                if target is None:
                    raise ValueError(f"Host not found: {host}")
                target["enabled"] = bool(enabled)
            save_json_dict(self.state_path, self.state)
        if self.on_hosts_changed is not None:
            self.on_hosts_changed()

    def toggle_group(self, raw_group: str, enabled: bool) -> None:
        group = raw_group.strip().lower()
        if not group:
            raise ValueError("Invalid group.")
        with self.lock:
            if group == "claude":
                self.state["claude_disabled"] = [] if enabled else list(CLAUDE_HOSTS)
            else:
                matched = False
                for entry in self.state.get("custom_hosts", []):
                    h = str(entry.get("host", ""))
                    if h and host_group_name(h) == group:
                        entry["enabled"] = bool(enabled)
                        matched = True
                if not matched:
                    raise ValueError(f"Group not found: {group}")
            save_json_dict(self.state_path, self.state)
        if self.on_hosts_changed is not None:
            self.on_hosts_changed()

    def remove_host(self, raw_host: str) -> None:
        host = normalize_host(raw_host)
        if not host:
            raise ValueError("Invalid host.")
        with self.lock:
            self._remove_host_locked(host)
            save_json_dict(self.state_path, self.state)
        if self.on_hosts_changed is not None:
            self.on_hosts_changed()

    def remove_group(self, raw_group: str) -> None:
        group = raw_group.strip().lower()
        if not group or group == "claude":
            raise ValueError("Cannot remove built-in Claude group.")
        with self.lock:
            members = [
                str(h["host"])
                for h in self.state.get("custom_hosts", [])
                if h.get("host") and host_group_name(str(h["host"])) == group
            ]
            for host in members:
                self._remove_host_locked(host)
            group_limits = self.state.get("group_limits", {})
            if isinstance(group_limits, dict):
                group_limits.pop(group, None)
            save_json_dict(self.state_path, self.state)
        if self.on_hosts_changed is not None:
            self.on_hosts_changed()

    def _remove_host_locked(self, host: str) -> None:
        hosts: list[dict[str, Any]] = self.state.setdefault("custom_hosts", [])
        self.state["custom_hosts"] = [h for h in hosts if h.get("host") != host]
        site_limits = self.state.get("site_limits", {})
        if isinstance(site_limits, dict):
            site_limits.pop(host, None)
        self.campus_ok_map.pop(host, None)
        self.campus_streak_map.pop(host, None)
        self.state["campus_ok_map"] = dict(self.campus_ok_map)

    def clear_log(self) -> None:
        with self.lock:
            self.state["blocked_log"] = []
            save_json_dict(self.state_path, self.state)

    def update_timings(self, restore_delay_s: Any, reset_time_min: Any) -> None:
        delay, reset_min = validate_timings(restore_delay_s, reset_time_min)
        with self.lock:
            self.state["restore_delay_s"] = delay
            self.state["reset_time_min"] = reset_min
            save_json_dict(self.state_path, self.state)
        if self.on_hosts_changed is not None:
            self.on_hosts_changed()

    def update_limits(
        self,
        daily_limit_bytes: int | None = None,
        site_host: str | None = None,
        site_limit_bytes: int | None = None,
        group: str | None = None,
        group_limit_bytes: int | None = None,
    ) -> None:
        with self.lock:
            if daily_limit_bytes is not None:
                self.state["daily_limit_bytes"] = max(0, int(daily_limit_bytes))
            if site_host is not None and site_limit_bytes is not None:
                norm = normalize_host(site_host)
                if not norm:
                    raise ValueError("Invalid host for site limit.")
                self._set_limit_key_locked("site_limits", norm, site_limit_bytes)
            if group is not None and group_limit_bytes is not None:
                clean_grp = group.strip().lower()
                if not clean_grp:
                    raise ValueError("Invalid group for limit.")
                self._set_limit_key_locked("group_limits", clean_grp, group_limit_bytes)
            save_json_dict(self.state_path, self.state)

    def _set_limit_key_locked(self, map_key: str, key: str, limit_bytes: int) -> None:
        limits = self.state.setdefault(map_key, {})
        if limit_bytes <= 0:
            limits.pop(key, None)
        else:
            limits[key] = int(limit_bytes)

    def ticked_custom_hosts(self) -> list[str]:
        with self.lock:
            return [
                str(h["host"])
                for h in self.state.get("custom_hosts", [])
                if h.get("enabled", True) and h.get("host")
            ]

    def _collect_probe_targets_locked(
        self, network_sig: tuple[str, str | None], now: float, force: bool
    ) -> list[tuple[str, str]] | None:
        net_changed = self.last_network_sig is not None and network_sig != self.last_network_sig
        confirm_pending = any(s == 1 for s in self.campus_streak_map.values())
        interval = CAMPUS_CONFIRM_INTERVAL_SECS if confirm_pending else CAMPUS_PROBE_INTERVAL_SECS
        due = (
            force
            or self.last_campus_probe_time is None
            or net_changed
            or (now - self.last_campus_probe_time) >= interval
        )
        if not due:
            return None
        self.last_network_sig = network_sig
        self.last_campus_probe_time = now
        targets: list[tuple[str, str]] = [
            (base, CLAUDE_PROBE_HOSTS[base]) for base in CLAUDE_HOSTS
        ]
        for entry in self.state.get("custom_hosts", []):
            h = str(entry.get("host", ""))
            if h and (entry.get("enabled", True) or entry.get("source") == "auto"):
                targets.append((h, h))
        return targets

    def _update_campus_host_locked(self, rule_host: str, ok: bool) -> tuple[tuple[str, str] | None, bool]:
        was_ok = self.campus_ok_map.get(rule_host)
        if not ok:
            self.campus_streak_map[rule_host] = 0
            self.campus_ok_map[rule_host] = False
            evt = ("campus blocked", rule_host) if was_ok is True else None
            return evt, was_ok is not False
        streak = self.campus_streak_map.get(rule_host, 0) + 1
        self.campus_streak_map[rule_host] = streak
        if streak < 2:
            return None, False
        entry = next((h for h in self.state.get("custom_hosts", []) if h.get("host") == rule_host), None)
        if entry is not None and entry.get("source") == "auto":
            self._remove_host_locked(rule_host)
            return ("campus back", f"{rule_host} (removed)"), True
        self.campus_ok_map[rule_host] = True
        return (("campus back", rule_host) if not was_ok else None), (was_ok is not True)

    def _apply_probe_results_locked(self, results: list[tuple[str, bool]]) -> tuple[list[tuple[str, str]], bool]:
        events: list[tuple[str, str]] = []
        changed = False
        for rule_host, ok in results:
            evt, host_changed = self._update_campus_host_locked(rule_host, ok)
            if evt is not None:
                events.append(evt)
            if host_changed:
                changed = True
        if changed:
            self.state["campus_ok_map"] = dict(self.campus_ok_map)
            save_json_dict(self.state_path, self.state)
        return events, changed

    def probe_campus_hosts_if_needed(
        self,
        network_sig: tuple[str, str | None],
        direct_prober: Callable[[str, int], tuple[bool, str]],
        force: bool = False,
    ) -> None:
        now = self.clock()
        with self.lock:
            targets = self._collect_probe_targets_locked(network_sig, now, force)
        if targets is None:
            return
        results = [(rule_host, direct_prober(probe_host, 443)[0]) for rule_host, probe_host in targets]
        with self.lock:
            events, changed = self._apply_probe_results_locked(results)
        if self.on_event is not None:
            for kind, detail in events:
                self.on_event(kind, detail)
        if changed and self.on_hosts_changed is not None:
            self.on_hosts_changed()

    def make_relay_hooks(
        self,
        direct_prober: Callable[[str, int], tuple[bool, str]] = probe_direct_tls,
        sync_probe: bool = False,
    ) -> RelayPolicyHooks:
        hooks = RelayPolicyHooks(
            decide_route=self.decide_route,
            record_bytes=self.record_bytes,
            should_probe=self.should_probe_unknown,
            mark_probed=self.mark_probed_unknown,
            on_auto_blocked=self.record_auto_blocked,
            direct_prober=direct_prober,
            sync_probe=sync_probe,
        )
        hooks.on_auto_blocked = lambda host, reason: self.record_auto_blocked(
            host, reason, direct_prober=hooks.direct_prober, immediate=sync_probe
        )
        return hooks

    def status_fields(self) -> dict[str, Any]:
        with self.lock:
            ensure_today_usage(self.state, local_date_str(self.clock()))
            daily_limit = int(self.state.get("daily_limit_bytes", 0))
            total_today = int(self.state.get("total_bytes_today", 0))
            site_limits = dict(self.state.get("site_limits", {}))
            group_limits = dict(self.state.get("group_limits", {}))
            site_bytes = dict(self.state.get("site_bytes_today", {}))
            group_bytes = group_bytes_map(site_bytes)
            claude_disabled = {str(h) for h in self.state.get("claude_disabled", [])}
            daily_reached = is_daily_limit_reached(daily_limit, total_today)
            hosts_out = [
                self._host_view(
                    str(h["host"]), bool(h.get("enabled", True)), str(h.get("source", "manual")),
                    site_limits, site_bytes, daily_reached,
                )
                for h in self.state.get("custom_hosts", []) if h.get("host")
            ]
            claude_out = [
                self._host_view(base, base not in claude_disabled, "claude", site_limits, site_bytes, False)
                for base in CLAUDE_HOSTS
            ]
            groups_out = build_groups_view(
                hosts_out, claude_out, group_limits, group_bytes, daily_reached
            )
            return {
                "restore_delay_s": int(self.state.get("restore_delay_s", DEFAULT_RESTORE_DELAY_SECS)),
                "reset_time_min": int(self.state.get("reset_time_min", DEFAULT_RESET_TIME_MINS)),
                "daily_limit_bytes": daily_limit,
                "total_bytes_today": total_today,
                "daily_limit_reached": daily_reached,
                "hosts": hosts_out,
                "claude_hosts": claude_out,
                "groups": groups_out,
                "blocked_log": list(self.state.get("blocked_log", [])),
            }

    def _host_view(
        self, host: str, enabled: bool, source: str,
        site_limits: dict[str, int], site_bytes: dict[str, int], daily_reached: bool,
    ) -> dict[str, Any]:
        site_reached = is_site_limit_reached(host, site_limits, site_bytes)
        return {
            "host": host,
            "enabled": enabled,
            "source": source,
            "bytes_today": int(site_bytes.get(host, 0)),
            "limit_bytes": int(site_limits.get(host, 0)),
            "limit_reached": bool(site_reached or (source != "claude" and daily_reached)),
            "campus_ok": bool(self.campus_ok_map.get(host, False)),
        }
