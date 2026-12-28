"""Controller for PhoneLane pairing, settings, PAC, reconnect, and lifecycle."""

from __future__ import annotations

import contextlib
import json
import secrets
import subprocess
import threading
import time
import urllib.error
from collections.abc import Callable
from pathlib import Path
from typing import Any

import phone_client
import platform_support
import preset_codec
import state_store
import updater
from connection_log import ConnectionInspector
from dns_store import PrivateDnsManager
from event_log import EventLog
from network_health import run_health_check as run_net_health_check
from profile_store import ProfileManager
from upstream_store import UpstreamManager
from relay import DEFAULT_RELAY_PORT, RelayPolicyHooks, RelayTarget
from traffic_rules import (
    CLAUDE_HOSTS,
    DEFAULT_RESET_TIME_MINS,
    DEFAULT_RESTORE_DELAY_SECS,
    host_group_name,
)
from traffic_store import TrafficPolicyManager

DEFAULT_PORT = 8766
MAX_KNOWN_IPS = 5
_STATUS_ERRORS = (urllib.error.URLError, OSError, ValueError, TypeError)
_RESTORE_FAILED_MSG = "Could not restore Claude Code's settings.json. Check that the file is not locked or read-only, then try again."


class PhoneLaneController:
    """Thread-safe controller for pairing, settings toggling, PAC, and reconnect."""

    def __init__(
        self, port: int = DEFAULT_PORT, settings_path: Path | None = None,
        state_dir: Path | None = None, apk_path: Path | None = None,
        status_fetcher: Callable[..., dict[str, Any]] | None = None,
        relay_port: int = DEFAULT_RELAY_PORT,
    ) -> None:
        self.port = port
        self.relay_port = relay_port
        self.settings_path = settings_path or state_store.get_settings_path()
        self.state_dir = state_dir or state_store.get_state_dir()
        self.state_path = self.state_dir / "state.json"
        self.apk_path = apk_path or (Path(__file__).resolve().parent.parent / "build" / "phonelane.apk")
        self.status_fetcher = status_fetcher or phone_client.fetch_phone_status
        self.test_runner: Callable[..., dict[str, Any]] = phone_client.test_anthropic_via_phone
        self.gateway_finder: Callable[[], str | None] = phone_client.get_default_gateway
        self.bonjour_finder: Callable[[], list[tuple[str, int]]] = phone_client.discover_bonjour_phones
        self.unauth_prober: Callable[..., bool] = phone_client.probe_phone_unauth
        self.direct_prober: Callable[[str, int], tuple[bool, str]] = phone_client.probe_direct_tls
        self.config_pusher: Callable[..., dict[str, Any]] = phone_client.push_phone_config
        self.lan_ip_getter: Callable[[], str] = lambda: ""
        self.clock: Callable[[], float] = time.time
        self.on_auto_exit: Callable[[], None] | None = None
        self.csrf_token = secrets.token_urlsafe(24)
        self.boot_id = secrets.token_urlsafe(12)
        self.lock = threading.Lock()
        self._tick_lock = threading.Lock()
        self.refused_host = ""  # last site refused while the phone was away
        self.sites_not_sent = False  # the phone did not take the last site list
        self.last_ok_time: float | None = None
        self.phone_unreachable = False  # set by each watchdog tick; PollPacer polls faster while True
        self.last_tick_time: float | None = None
        self.qr_png_bytes: bytes | None = None
        self.qr_url = ""
        self.should_quit = False
        self.should_restart = False

        self.state = self._load_or_init_state()
        self.event_log = EventLog(self.state_dir / "events.log", self._now)
        self.inspector = ConnectionInspector(clock=self._now)
        self.traffic = TrafficPolicyManager(self.lock, self.state, self.state_path, self._now)
        self.dns = PrivateDnsManager(self.lock, self.state, self.state_path)
        self.profiles = ProfileManager(self.lock, self.state, self.state_path)
        self.upstreams = UpstreamManager(self.lock, self.state, self.state_path)
        self.traffic.on_hosts_changed = self.push_config_best_effort
        self.traffic.on_event = self.event_log.record
        if (
            self.state.get("active")
            or self.state.get("dns_enabled")
            or isinstance(self.state.get("settings_backup"), dict)
            or isinstance(self.state.get("mac_backup"), dict)
        ):
            self._restore_settings(
                clear_wanted=False,
                reason="Recovered after an unexpected stop. Settings were restored.",
                force=True,
            )
        if self._should_auto_enable_at_start():
            self.state["wanted_on"] = True
            with contextlib.suppress(OSError):
                state_store.save_json_dict(self.state_path, self.state)

    def _should_auto_enable_at_start(self) -> bool:
        return bool(self.state.get("phone_ip") and self.state.get("cert_fp") and not self.state.get("last_action_off", False))

    def _load_or_init_state(self) -> dict[str, Any]:
        try:
            loaded = state_store.load_json_dict(self.state_path)
        except (json.JSONDecodeError, ValueError, TypeError):
            loaded = {}
        loaded = state_store.sanitize_state_dict(loaded)
        if not loaded.get("token"):
            loaded["token"] = secrets.token_urlsafe(24)
        defaults = {
            "phone_ip": "", "proxy_port": 8765, "cert_fp": "",
            "active": False, "wanted_on": False, "last_action_off": False,
            "browser_proxy": False, "auto_restored_msg": "", "known_ips": [],
        }
        for k, v in defaults.items():
            loaded.setdefault(k, v)
        TrafficPolicyManager.init_state_defaults(loaded, self.clock())
        PrivateDnsManager.init_state_defaults(loaded)
        ProfileManager.init_state_defaults(loaded)
        UpstreamManager.init_state_defaults(loaded)
        with contextlib.suppress(OSError):
            state_store.save_json_dict(self.state_path, loaded)
        return loaded

    @property
    def token(self) -> str:
        return str(self.state["token"])

    def _relay_url(self) -> str:
        return f"http://127.0.0.1:{self.relay_port}"

    def get_relay_target(self) -> RelayTarget:
        with self.lock:
            return RelayTarget(
                active=bool(self.state.get("active", False)), phone_ip=str(self.state.get("phone_ip", "")),
                proxy_port=int(self.state.get("proxy_port", 8765)), cert_fp=str(self.state.get("cert_fp", "")),
                token=self.token,
            )

    def _now(self) -> float:
        return self.clock()

    def _probe_direct(self, host: str, port: int) -> tuple[bool, str]:
        return self.dns.probe_direct(host, port, self.direct_prober)

    def _record_decision(
        self, host: str, channel: str, result: str, matched_rule: str, dns_provider: str
    ) -> None:
        self.inspector.record(
            host,
            channel=channel,
            result=result,
            matched_rule=matched_rule,
            dns_provider=dns_provider,
        )

    def get_relay_policy_hooks(self, sync_probe: bool = False) -> RelayPolicyHooks:
        hooks = self.traffic.make_relay_hooks(direct_prober=self._probe_direct, sync_probe=sync_probe)
        hooks.on_refused = self._note_refused
        hooks.resolve_private_dns = self.dns.resolve_for_host
        hooks.record_decision = self._record_decision
        hooks.resolve_upstream = self.upstreams.resolve_for_host
        return hooks

    def _note_refused(self, host: str) -> None:
        with self.lock:
            repeat = self.refused_host == host
            self.refused_host = host
        if not repeat:  # Claude retries; one log line is enough
            self.event_log.record("refused", host)
            platform_support.notify(f"Your phone is not reachable and this Wi-Fi blocks {host}. Check PhoneLane on your phone.")

    def _phone_conn_fields_locked(self) -> tuple[str, int, str, str]:
        return str(self.state.get("phone_ip", "")), int(self.state.get("proxy_port", 8765)), str(self.state.get("cert_fp", "")), self.token

    def push_config_best_effort(self) -> None:
        with self.lock:
            phone_ip, proxy_port, cert_fp, token = self._phone_conn_fields_locked()
            reset_sec = int(self.state.get("reset_time_min", DEFAULT_RESET_TIME_MINS)) * 60
        if not (phone_ip and cert_fp):
            return
        hosts = self.traffic.ticked_custom_hosts()
        try:
            self.config_pusher(phone_ip, proxy_port, token, cert_fp, reset_sec, hosts)
        except _STATUS_ERRORS:
            self.sites_not_sent = True  # shown on the page; the watchdog tries again
            return
        self.sites_not_sent = False

    def update_timings(self, restore_delay_s: Any, reset_time_min: Any) -> None:
        self.traffic.update_timings(restore_delay_s, reset_time_min)

    def _call_status(self, phone_ip: str, proxy_port: int, token: str, cert_fp: str) -> dict[str, Any]:
        if phone_client.accepts_fp_arg(self.status_fetcher, 4):
            return self.status_fetcher(phone_ip, proxy_port, token, cert_fp)
        return self.status_fetcher(phone_ip, proxy_port, token)

    def _call_probe(self, phone_ip: str, proxy_port: int, cert_fp: str) -> bool:
        if phone_client.accepts_fp_arg(self.unauth_prober, 3):
            return self.unauth_prober(phone_ip, proxy_port, cert_fp)
        return self.unauth_prober(phone_ip, proxy_port)

    def _record_known_ip_locked(self, phone_ip: str) -> None:
        if not phone_ip:
            return
        raw = self.state.get("known_ips")
        ips = [str(ip) for ip in raw] if isinstance(raw, list) else []
        updated = [phone_ip, *(ip for ip in ips if ip != phone_ip)]
        self.state["known_ips"] = updated[:MAX_KNOWN_IPS]

    def _rollback_apply_locked(
        self, prev: dict[str, Any], settings_backup: dict[str, Any], mac_backup: dict[str, Any] | None,
    ) -> None:
        """Undo a failed turn-on. A backup stays in state if its restore fails, to be retried."""
        self.state.clear()
        self.state.update(prev)
        if "settings_backup" not in prev and not state_store.restore_claude_settings(self.settings_path, settings_backup):
            self.state["settings_backup"] = settings_backup
        if "mac_backup" not in prev and isinstance(mac_backup, dict):
            try:
                state_store.restore_mac_autoproxy(mac_backup)
            except (OSError, subprocess.SubprocessError):
                self.state["mac_backup"] = mac_backup

    def _ensure_settings_applied_locked(self, browser_proxy: bool) -> bool:
        """Apply HTTPS_PROXY and optional PAC; returns True only if settings.json changed."""
        prev = dict(self.state)
        relay_url = self._relay_url()
        already_set = state_store.settings_has_proxy(self.settings_path, relay_url)
        applied = state_store.apply_claude_settings(self.settings_path, relay_url)
        # An existing backup holds the user's own values; `applied` may only hold our proxy.
        existing = self.state.get("settings_backup")
        settings_backup = existing if isinstance(existing, dict) else applied
        mac_backup: dict[str, Any] | None = None
        try:
            mac_backup = self._sync_mac_autoproxy_locked(browser_proxy)
            self.state.update({
                "browser_proxy": browser_proxy,
                "settings_backup": settings_backup,
                "mac_backup": mac_backup,
                "auto_restored_msg": "",
            })
            state_store.save_json_dict(self.state_path, self.state)
            if not already_set:
                print(f"PhoneLane set HTTPS_PROXY in {self.settings_path}. Stop or Quit puts it back; by hand, delete that line.")
            return not already_set
        except BaseException:
            self._rollback_apply_locked(prev, settings_backup, mac_backup)
            raise

    def _apply_on_locked(self, phone_ip: str, proxy_port: int, browser_proxy: bool) -> bool:
        prev = dict(self.state)
        changed = self._ensure_settings_applied_locked(browser_proxy)
        try:
            self.state.update({
                "phone_ip": phone_ip, "proxy_port": proxy_port, "active": True,
                "wanted_on": True, "last_action_off": False,
            })
            self._record_known_ip_locked(phone_ip)
            state_store.save_json_dict(self.state_path, self.state)
            return changed
        except BaseException:
            settings_backup = self.state.get("settings_backup")
            mac_backup = self.state.get("mac_backup")
            if isinstance(settings_backup, dict):
                self._rollback_apply_locked(prev, settings_backup, mac_backup if isinstance(mac_backup, dict) else None)
            raise

    def _sync_mac_autoproxy_locked(self, browser_proxy: bool) -> dict[str, Any] | None:
        existing = self.state.get("mac_backup")
        if browser_proxy:
            if isinstance(existing, dict):
                return existing
            return state_store.apply_mac_autoproxy(f"http://127.0.0.1:{self.port}/proxy.pac")
        if isinstance(existing, dict):
            state_store.restore_mac_autoproxy(existing)
        return None

    def _restore_backups_locked(self) -> tuple[bool, bool]:
        had_backup, restored = False, True
        settings_backup = self.state.get("settings_backup")
        if isinstance(settings_backup, dict):
            restored = state_store.restore_claude_settings(self.settings_path, settings_backup)
            if restored:
                self.state.pop("settings_backup", None)
                had_backup = True
        mac_backup = self.state.get("mac_backup")
        if isinstance(mac_backup, dict):
            with contextlib.suppress(OSError, subprocess.SubprocessError):
                state_store.restore_mac_autoproxy(mac_backup)
                self.state.pop("mac_backup", None)
            had_backup = True
        return had_backup, restored

    def _restore_settings(
        self, clear_wanted: bool, reason: str = "", *, force: bool = False, clear_active: bool = True
    ) -> bool:
        """Put the user's settings back when both switches are off (or force=True)."""
        had_backup, restored = False, True
        with self.lock:
            self._clear_switches_locked(clear_wanted, force=force, clear_active=clear_active)
            keep_open = not force and (
                bool(self.state.get("active", False)) or bool(self.state.get("dns_enabled", False))
            )
            if not keep_open:
                had_backup, restored = self._restore_backups_locked()
            if reason:
                self.state["auto_restored_msg"] = reason
            if not restored:
                self.state["auto_restored_msg"] = _RESTORE_FAILED_MSG
            with contextlib.suppress(OSError):
                state_store.save_json_dict(self.state_path, self.state)
        if had_backup:
            self.event_log.record("settings restored")
        return restored

    def _clear_switches_locked(self, clear_wanted: bool, *, force: bool, clear_active: bool) -> None:
        if clear_active or force:
            self.state["active"] = False
        if force:
            self.state["dns_enabled"] = False
        if clear_wanted:
            self.state["wanted_on"] = False
            self.state["auto_restored_msg"] = ""
            self.last_ok_time = None

    def _restore_or_raise(
        self, clear_wanted: bool, reason: str = "", *, force: bool = False, clear_active: bool = True
    ) -> None:
        if not self._restore_settings(clear_wanted, reason, force=force, clear_active=clear_active):
            raise RuntimeError(_RESTORE_FAILED_MSG)

    def pair_phone(self, phone_ip: str, proxy_port: int, cert_fp: str = "") -> None:
        with self.lock:
            port = int(proxy_port)
            prev_ip = str(self.state.get("phone_ip", ""))
            prev_port = int(self.state.get("proxy_port", 8765))
            self.state["phone_ip"] = phone_ip
            self.state["proxy_port"] = port
            if cert_fp:
                self.state["cert_fp"] = cert_fp.lower()
            self._record_known_ip_locked(phone_ip)
            if self.state.get("active"):
                state_store.apply_claude_settings(self.settings_path, self._relay_url())
            else:
                self.state["last_action_off"] = False
                self.state["wanted_on"] = True
            state_store.save_json_dict(self.state_path, self.state)
        if prev_ip and (prev_ip != phone_ip or prev_port != port):
            self.event_log.record("address change", f"{phone_ip}:{port}")
        else:
            self.event_log.record("phone found", f"{phone_ip}:{port}")

    def _query_phone_status(self, phone_ip: str, proxy_port: int, token: str, cert_fp: str) -> tuple[dict[str, Any], str, int, int]:
        if not phone_ip:
            return {"ok": False, "error": "Not paired yet"}, "", 0, 0
        try:
            raw = self._call_status(phone_ip, proxy_port, token, cert_fp)
        except phone_client.PhoneAuthError as exc:
            return {"ok": False, "error": str(exc), "refused_reason": "removed"}, "removed", 0, 0
        except _STATUS_ERRORS as exc:
            # A one-argument SSLError prints as a tuple, so show its message instead.
            error = str(exc.args[0]) if len(exc.args) == 1 else str(exc)
            return {"ok": False, "error": error}, "", 0, 0
        refused = "limit" if raw.get("limitReached") else ""
        return {"ok": True, **raw}, refused, int(raw.get("laptopBytesToday", 0) or 0), int(raw.get("laptopLimitBytes", 0) or 0)

    def get_status_snapshot(self) -> dict[str, Any]:
        with self.lock:
            phone_ip, proxy_port, cert_fp, token = self._phone_conn_fields_locked()
            active = bool(self.state.get("active", False))
            wanted_on = bool(self.state.get("wanted_on", False))
            browser_proxy = bool(self.state.get("browser_proxy", False))
            msg = str(self.state.get("auto_restored_msg", ""))
        phone_status, refused_reason, laptop_bytes, laptop_limit = self._query_phone_status(phone_ip, proxy_port, token, cert_fp)
        if phone_status.get("ok"):
            self.refused_host = ""
        return {
            "refused_host": self.refused_host,
            "sites_not_sent": self.sites_not_sent,
            "active": active, "wanted_on": wanted_on, "browser_proxy": browser_proxy,
            "phone_ip": phone_ip, "proxy_port": proxy_port, "relay_port": self.relay_port,
            "paired": bool(phone_ip), "auto_restored_msg": msg, "phone_status": phone_status,
            "refused_reason": refused_reason, "laptop_bytes_today": laptop_bytes,
            "laptop_limit_bytes": laptop_limit, "boot_id": self.boot_id, "version": updater.VERSION,
            "events": self.event_log.tail(),
            "recent_connections": self.inspector.snapshot(25),
            "network_profiles": self.profiles.list_profiles(),
            **self.traffic.status_fields(), **self.dns.status_fields(),
            **self.upstreams.status_fields(),
        }

    def apply_profile(self, raw_name: str) -> dict[str, Any]:
        profile = self.profiles.get_profile(raw_name)
        if profile is None:
            raise ValueError("Profile not found.")
        site_providers = profile.get("site_providers")
        if isinstance(site_providers, dict):
            with self.lock:
                self.state["site_providers"] = dict(site_providers)
                state_store.save_json_dict(self.state_path, self.state)
            self.dns.clear_cache()
        if profile.get("dns_enabled"):
            self.turn_dns_on(bool(profile.get("browser_proxy", False)))
        else:
            self.turn_dns_off()
        return {"ok": True, "profile": profile}

    def run_health_check(self, target_host: str = "") -> dict[str, Any]:
        return run_net_health_check(target_host=target_host)

    def export_preset(self, name: str = "PhoneLane preset") -> dict[str, Any]:
        dns_fields = self.dns.status_fields()
        with self.lock:
            sites = list(self.state.get("custom_hosts", []))
            site_providers = dict(self.state.get("site_providers", {}))
        return preset_codec.export_preset(
            name=name,
            providers=list(dns_fields.get("dns_providers", [])),
            sites=sites,
            site_providers=site_providers,
        )

    def import_preset(self, raw_json: str, *, preview_only: bool = True) -> dict[str, Any]:
        parsed = preset_codec.parse_preset(raw_json)
        if preview_only:
            return {"ok": True, "preview": True, **parsed}
        added_providers = 0
        added_sites = 0
        existing_addrs = {
            str(p.get("address", "")).lower(): str(p.get("id", ""))
            for p in self.dns.status_fields().get("dns_providers", [])
        }
        for prov in parsed["providers"]:
            key = prov["address"].lower()
            if key not in existing_addrs:
                created = self.dns.add_provider(prov["name"], prov["address"])
                existing_addrs[key] = str(created["id"])
                added_providers += 1
        for site in parsed["sites"]:
            host = site["host"]
            exists, _ = self.traffic.has_custom_host(host)
            if not exists:
                self.traffic.add_manual_host(host)
                added_sites += 1
            self.traffic.toggle_host(host, bool(site.get("use_phone", True)))
            paddr = str(site.get("provider_address", "")).lower()
            if paddr and paddr in existing_addrs:
                self.dns.set_site_provider(host, existing_addrs[paddr])
        return {
            "ok": True,
            "preview": False,
            "name": parsed["name"],
            "added_providers": added_providers,
            "added_sites": added_sites,
            "skipped": parsed["skipped"],
        }

    def turn_dns_on(self, browser_proxy: bool | None = None) -> bool:
        """Enable Private DNS (works with no phone paired). Returns True if settings.json changed."""
        with self.lock:
            bp = bool(self.state.get("browser_proxy", False)) if browser_proxy is None else bool(browser_proxy)
            changed = self._ensure_settings_applied_locked(bp)
            self.state["dns_enabled"] = True
            state_store.save_json_dict(self.state_path, self.state)
        self.event_log.record("private dns on")
        return changed

    def turn_dns_off(self) -> None:
        with self.lock:
            self.state["dns_enabled"] = False
            state_store.save_json_dict(self.state_path, self.state)
        self._restore_or_raise(clear_wanted=False, clear_active=False)
        self.event_log.record("private dns off")

    def set_group_provider(self, raw_group: str, provider_id: str) -> None:
        group = raw_group.strip().lower()
        if group == "claude":
            hosts = list(CLAUDE_HOSTS)
        else:
            with self.lock:
                hosts = [
                    str(h["host"])
                    for h in self.state.get("custom_hosts", [])
                    if h.get("host") and host_group_name(str(h["host"])) == group
                ]
        self.dns.set_group_provider(group, hosts, provider_id)

    def remove_host_with_dns(self, raw_host: str) -> None:
        self.traffic.remove_host(raw_host)
        self.dns.drop_hosts([raw_host])

    def remove_group_with_dns(self, raw_group: str) -> None:
        group = raw_group.strip().lower()
        with self.lock:
            members = [
                str(h["host"])
                for h in self.state.get("custom_hosts", [])
                if h.get("host") and host_group_name(str(h["host"])) == group
            ]
        self.traffic.remove_group(raw_group)
        self.dns.drop_hosts(members)

    def turn_on(self, browser_proxy: bool) -> bool:
        with self.lock:
            phone_ip, proxy_port, cert_fp, token = self._phone_conn_fields_locked()
        if not phone_ip:
            raise RuntimeError("Pair a phone first by scanning the QR code.")
        try:
            self._call_status(phone_ip, proxy_port, token, cert_fp)
        except phone_client.PhoneAuthError as exc:
            raise RuntimeError("Phone refused this laptop (removed on phone). Re-scan the QR code to pair again.") from exc
        except _STATUS_ERRORS as exc:
            if "fingerprint mismatch" in str(exc):
                raise RuntimeError("The phone app was reinstalled or reset. Scan the QR code again to pair.") from exc
            raise RuntimeError(f"Could not reach your phone ({exc}). Check that PhoneLane is started on your phone and both devices are on the same network.") from exc

        with self.lock:
            was_active = bool(self.state.get("active", False))
            changed = self._apply_on_locked(phone_ip, proxy_port, browser_proxy)
            self.last_ok_time = self.clock()
        if not was_active:
            self.event_log.record("on", "browser" if browser_proxy else "claude")
        self.push_config_best_effort()
        return changed

    def turn_off(self, reason: str = "") -> None:
        with self.lock:
            self.state["last_action_off"] = True
        self._restore_or_raise(clear_wanted=True, reason=reason)
        self.event_log.record("off")

    def request_quit(self) -> None:
        with self.lock:
            self.state["last_action_off"] = True
        self._restore_or_raise(clear_wanted=True, force=True)
        self.event_log.record("exit", "quit")
        self.should_quit = True

    def request_restart(self) -> None:
        self._restore_or_raise(clear_wanted=False, force=True)
        self.should_restart = True

    def check_for_updates(self) -> dict[str, Any]:
        return updater.check_for_updates(install_dir=Path(__file__).resolve().parent.parent)

    def apply_update(self) -> dict[str, Any]:
        return updater.apply_update(install_dir=Path(__file__).resolve().parent.parent)

    def shutdown_restore(self) -> bool:
        return self._restore_settings(clear_wanted=False, force=True)

    def run_test(self) -> dict[str, Any]:
        with self.lock:
            phone_ip, proxy_port, cert_fp, token = self._phone_conn_fields_locked()
        if not phone_ip:
            raise RuntimeError("Pair a phone first by scanning the QR code.")
        if phone_client.accepts_fp_arg(self.test_runner, 4):
            return self.test_runner(phone_ip, proxy_port, token, cert_fp)
        return self.test_runner(phone_ip, proxy_port, token)

    def build_pac(self) -> str:
        with self.lock:
            phone_on = bool(self.state.get("active", False)) and bool(self.state.get("phone_ip", ""))
            dns_on = bool(self.state.get("dns_enabled", False))
            browser_proxy = bool(self.state.get("browser_proxy", False))
        if not (phone_on or dns_on) or not browser_proxy:
            return 'function FindProxyForURL(url, host) { return "DIRECT"; }\n'
        return (
            "function FindProxyForURL(url, host) {\n"
            '  if (isPlainHostName(host) || host === "localhost" || host === "::1" || shExpMatch(host, "127.*")) {\n'
            '    return "DIRECT";\n  }\n'
            f'  return "PROXY 127.0.0.1:{self.relay_port}; DIRECT";\n}}\n'
        )

    def _find_new_phone(self, current_ip: str, default_port: int, known_ips: list[str], token: str, cert_fp: str) -> tuple[str, int] | None:
        candidates = phone_client.collect_phone_candidates(current_ip, default_port, known_ips, self.gateway_finder(), self.bonjour_finder())
        for cand_ip, cand_port in candidates:
            if not self._call_probe(cand_ip, cand_port, cert_fp):
                continue
            try:
                self._call_status(cand_ip, cand_port, token, cert_fp)
                return (cand_ip, cand_port)
            except _STATUS_ERRORS:
                continue
        return None

    def _handle_found_phone(self, found_ip: str, found_port: int, current: float, browser_proxy: bool, status: dict[str, Any] | None = None) -> None:
        activated = False
        addr_changed = False
        with self.lock:
            if not self.state.get("wanted_on", False) or self.should_quit or self.should_restart:
                return
            was_active = bool(self.state.get("active", False))
            prev_ip = str(self.state.get("phone_ip", ""))
            prev_port = int(self.state.get("proxy_port", 8765))
            addr_changed = bool(prev_ip and (prev_ip != found_ip or prev_port != found_port))
            self.last_ok_time = current
            if not was_active:
                self._apply_on_locked(found_ip, found_port, browser_proxy)
                activated = True
            else:
                self.state["phone_ip"] = found_ip
                self.state["proxy_port"] = found_port
                self._record_known_ip_locked(found_ip)
                expected_url = self._relay_url()
                if not state_store.settings_has_proxy(self.settings_path, expected_url):
                    state_store.apply_claude_settings(self.settings_path, expected_url)
                state_store.save_json_dict(self.state_path, self.state)
        if addr_changed:
            self.event_log.record("address change", f"{found_ip}:{found_port}")
        if activated:
            self.event_log.record("phone found", f"{found_ip}:{found_port}")
            self.event_log.record("on", "auto")
        self._resend_list_if_phone_lost_it(status)

    def _resend_list_if_phone_lost_it(self, status: dict[str, Any] | None) -> None:
        if status is None or status.get("customHostCount") != len(self.traffic.ticked_custom_hosts()):
            self.push_config_best_effort()

    def watchdog_tick(self, now: float | None = None) -> None:
        if not self._tick_lock.acquire(blocking=False):
            return
        self.phone_unreachable = False
        try:
            self._run_watchdog_tick(self.clock() if now is None else now)
        finally:
            self._tick_lock.release()

    def _try_saved_phone(self, phone_ip: str, proxy_port: int, token: str, cert_fp: str, current: float, browser_proxy: bool) -> bool:
        if not phone_ip:
            return False
        try:
            status = self._call_status(phone_ip, proxy_port, token, cert_fp)
        except _STATUS_ERRORS:
            return False
        self._handle_found_phone(phone_ip, proxy_port, current, browser_proxy, status)
        return True

    def _exit_after_timeout(self, message: str) -> None:
        if self.dns.is_enabled():
            note = message.replace("PhoneLane stopped", "Mobile data stopped").replace(
                "Settings were restored.", "Private DNS stayed on."
            )
            self._restore_settings(clear_wanted=True, reason=note)
            self.event_log.record("phone lost", "auto-stop")
            return
        # Private DNS may have been started since the check above: then stay running.
        if not self._restore_settings(clear_wanted=True, reason=message) or self.dns.is_enabled():
            return
        self.event_log.record("exit", "timeout")
        self.should_quit = True
        if self.on_auto_exit is not None:
            self.on_auto_exit()

    def _run_watchdog_tick(self, current: float) -> None:
        with self.lock:
            wanted_on = bool(self.state.get("wanted_on", False))
            active = bool(self.state.get("active", False))
            reset_secs = float(self.state.get("reset_time_min", DEFAULT_RESET_TIME_MINS)) * 60.0
            if not wanted_on and not active:
                self.last_ok_time = None
                self.last_tick_time = current
                return
            slept_too_long = self.last_tick_time is not None and (current - self.last_tick_time) >= reset_secs
            self.last_tick_time = current
            phone_ip, proxy_port, cert_fp, token = self._phone_conn_fields_locked()
            browser_proxy = bool(self.state.get("browser_proxy", False))
            known_ips = [str(ip) for ip in self.state.get("known_ips", [])]

        if slept_too_long:
            mins = int(reset_secs // 60)
            msg = f"PhoneLane stopped because your laptop slept for over {mins} minutes without the phone. Settings were restored."
            self._exit_after_timeout(msg)
            return
        self.traffic.probe_campus_hosts_if_needed((self.lan_ip_getter(), self.gateway_finder()), self._probe_direct)
        if self._try_saved_phone(phone_ip, proxy_port, token, cert_fp, current, browser_proxy):
            return
        if wanted_on:
            found = self._find_new_phone(phone_ip, proxy_port, known_ips, token, cert_fp)
            if found is not None:
                self._handle_found_phone(found[0], found[1], current, browser_proxy)
                return
        self._handle_unreachable_tick(current)

    def _handle_unreachable_tick(self, current: float) -> None:
        self.phone_unreachable = True
        action = ""
        with self.lock:
            wanted_on = bool(self.state.get("wanted_on", False))
            active = bool(self.state.get("active", False))
            if not wanted_on and not active:
                return
            if self.last_ok_time is None or current < self.last_ok_time:
                self.last_ok_time = current
            elapsed = current - self.last_ok_time
            restore_secs = float(self.state.get("restore_delay_s", DEFAULT_RESTORE_DELAY_SECS))
            reset_mins = int(self.state.get("reset_time_min", DEFAULT_RESET_TIME_MINS))
            if elapsed >= reset_mins * 60.0:
                action = "exit"
            elif active and elapsed >= restore_secs:
                action = "restore"

        if action == "exit":
            self.event_log.record("phone lost", f"{reset_mins}m")
            self._exit_after_timeout(f"PhoneLane stopped because your phone did not answer for {reset_mins} minutes. Settings were restored.")
        elif action == "restore":
            self.event_log.record("phone lost", f"{int(restore_secs)}s")
            done = "Private DNS stayed on" if self.dns.is_enabled() else "settings were restored automatically"
            msg = f"Waiting for phone. It did not answer for {int(restore_secs)} seconds, so {done}."
            self._restore_settings(clear_wanted=False, reason=msg)

    def generate_qr(self, lan_ip: str) -> None:
        swift_script = Path(__file__).resolve().parent / "qr.swift"
        url = f"http://{lan_ip}:{self.port}/p#k={self.token}"
        if url == self.qr_url and self.qr_png_bytes is not None:
            return
        self.qr_url = url
        self.qr_png_bytes = state_store.render_qr_png(swift_script, url, self.state_dir / "qr.png")
