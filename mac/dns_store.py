"""Persistent Private DNS providers, per-site selections, and relay/probe hooks."""

from __future__ import annotations

import secrets
import threading
from collections.abc import Callable
from typing import Any

from dns_client import PrivateDnsResolver, probe_tls_with_ips, test_site_dns
from dns_wire import (
    BUILTIN_IDS,
    BUILTIN_PROVIDERS,
    DnsError,
    ParsedProvider,
    find_site_provider,
    validate_provider_address,
    validate_provider_name,
)
from request_fields import opt_str, req_str
from state_store import save_json_dict
from traffic_rules import CLAUDE_HOSTS, CLAUDE_PROBE_HOSTS, is_site_name, normalize_host


class PrivateDnsManager:
    """Thread-safe manager for Private DNS toggle, providers list, and site mappings."""

    def __init__(
        self,
        lock: threading.Lock,
        state: dict[str, Any],
        state_path: Any,
        resolver: PrivateDnsResolver | None = None,
    ) -> None:
        self.lock = lock
        self.state = state
        self.state_path = state_path
        self.resolver = resolver or PrivateDnsResolver()
        self.tls_prober: Callable[[str, int, list[str], float], tuple[bool, str]] = probe_tls_with_ips

    @staticmethod
    def init_state_defaults(state: dict[str, Any]) -> None:
        state.setdefault("dns_enabled", False)
        state.setdefault("dns_providers", [])
        state.setdefault("site_providers", {})

    def _custom_providers_locked(self) -> list[dict[str, Any]]:
        raw = self.state.get("dns_providers")
        return list(raw) if isinstance(raw, list) else []

    def _all_providers_locked(self) -> list[dict[str, Any]]:
        out: list[dict[str, Any]] = [dict(p) for p in BUILTIN_PROVIDERS]
        for entry in self._custom_providers_locked():
            if not isinstance(entry, dict):
                continue
            pid = str(entry.get("id", ""))
            name = str(entry.get("name", ""))
            addr = str(entry.get("address", ""))
            if not (pid and name and addr) or pid in BUILTIN_IDS:
                continue
            try:
                parsed = validate_provider_address(addr)
            except ValueError:
                continue
            out.append({"id": pid, "name": name, "address": parsed.canonical, "kind": parsed.kind, "builtin": False})
        return out

    def _providers_by_id_locked(self) -> dict[str, dict[str, Any]]:
        return {p["id"]: p for p in self._all_providers_locked()}

    def is_enabled(self) -> bool:
        with self.lock:
            return bool(self.state.get("dns_enabled", False))

    def set_enabled(self, enabled: bool) -> None:
        with self.lock:
            self.state["dns_enabled"] = bool(enabled)
            save_json_dict(self.state_path, self.state)

    def clear_cache(self) -> None:
        self.resolver.clear_cache()

    def add_provider(self, raw_name: str, raw_address: str) -> dict[str, Any]:
        name = validate_provider_name(raw_name)
        parsed = validate_provider_address(raw_address)
        with self.lock:
            custom = self._custom_providers_locked()
            existing = self._all_providers_locked()
            if any(p["address"].lower() == parsed.canonical.lower() for p in existing):
                raise ValueError("A provider with this address is already saved.")
            pid = "p_" + secrets.token_hex(4)
            record = {"id": pid, "name": name, "address": parsed.canonical}
            custom.append(record)
            self.state["dns_providers"] = custom
            save_json_dict(self.state_path, self.state)
        self.resolver.clear_cache()
        return {**record, "kind": parsed.kind, "builtin": False}

    def remove_provider(self, provider_id: str) -> dict[str, Any]:
        pid = provider_id.strip()
        if not pid:
            raise ValueError("Missing provider id.")
        if pid in BUILTIN_IDS:
            raise ValueError("Built-in providers cannot be removed.")
        with self.lock:
            custom = self._custom_providers_locked()
            removed = next((p for p in custom if str(p.get("id", "")) == pid), None)
            if removed is None:
                raise ValueError("Provider not found.")
            self.state["dns_providers"] = [p for p in custom if str(p.get("id", "")) != pid]
            site_map = dict(self.state.get("site_providers", {}))
            affected = [host for host, val in site_map.items() if val == pid]
            for host in affected:
                site_map.pop(host, None)
            self.state["site_providers"] = site_map
            save_json_dict(self.state_path, self.state)
        self.resolver.clear_cache()
        return {"removed": dict(removed), "affected_hosts": affected}

    def restore_provider(
        self, raw_id: str, raw_name: str, raw_address: str, affected_hosts: list[str] | None = None
    ) -> dict[str, Any]:
        name = validate_provider_name(raw_name)
        parsed = validate_provider_address(raw_address)
        pid = raw_id.strip()
        if not pid or pid in BUILTIN_IDS:
            raise ValueError("Invalid provider id.")
        with self.lock:
            custom = self._custom_providers_locked()
            if not any(str(p.get("id", "")) == pid for p in custom):
                custom.append({"id": pid, "name": name, "address": parsed.canonical})
                self.state["dns_providers"] = custom
            if affected_hosts:
                site_map = dict(self.state.get("site_providers", {}))
                for raw_h in affected_hosts:
                    norm = normalize_host(str(raw_h))
                    if norm and norm not in site_map:
                        site_map[norm] = pid
                self.state["site_providers"] = site_map
            save_json_dict(self.state_path, self.state)
        self.resolver.clear_cache()
        return {"id": pid, "name": name, "address": parsed.canonical, "kind": parsed.kind, "builtin": False}

    def set_site_provider(self, raw_host: str, raw_provider_id: str) -> None:
        host = normalize_host(raw_host)
        if not host or not is_site_name(host):
            raise ValueError("Invalid site name.")
        pid = raw_provider_id.strip()
        with self.lock:
            if pid and pid not in self._providers_by_id_locked():
                raise ValueError("Provider not found.")
            site_map = dict(self.state.get("site_providers", {}))
            if pid:
                site_map[host] = pid
            else:
                site_map.pop(host, None)
            self.state["site_providers"] = site_map
            save_json_dict(self.state_path, self.state)
        self.resolver.clear_cache()

    def set_group_provider(self, raw_group: str, hosts: list[str], raw_provider_id: str) -> None:
        group = raw_group.strip().lower()
        if not group:
            raise ValueError("Invalid group.")
        pid = raw_provider_id.strip()
        with self.lock:
            if pid and pid not in self._providers_by_id_locked():
                raise ValueError("Provider not found.")
            site_map = dict(self.state.get("site_providers", {}))
            for raw_h in hosts:
                norm = normalize_host(raw_h)
                if not norm:
                    continue
                if pid:
                    site_map[norm] = pid
                else:
                    site_map.pop(norm, None)
            self.state["site_providers"] = site_map
            save_json_dict(self.state_path, self.state)
        self.resolver.clear_cache()

    def drop_hosts(self, hosts: list[str]) -> None:
        if not hosts:
            return
        with self.lock:
            site_map = dict(self.state.get("site_providers", {}))
            changed = False
            for raw_h in hosts:
                norm = normalize_host(raw_h)
                if norm and norm in site_map:
                    site_map.pop(norm, None)
                    changed = True
            if changed:
                self.state["site_providers"] = site_map
                save_json_dict(self.state_path, self.state)
        if changed:
            self.resolver.clear_cache()

    def _lookup_provider_for_host(
        self, host: str, *, require_enabled: bool = True
    ) -> tuple[str, ParsedProvider] | None:
        with self.lock:
            if require_enabled and not self.state.get("dns_enabled", False):
                return None
            site_map = dict(self.state.get("site_providers", {}))
            providers = self._providers_by_id_locked()
        match = find_site_provider(host, site_map, providers)
        if match is None:
            return None
        return str(match["name"]), validate_provider_address(str(match["address"]))

    def resolve_for_host(
        self, host: str, *, require_enabled: bool = True, timeout: float = 5.0
    ) -> tuple[list[str], str] | None:
        """Resolve host via its assigned provider, or return None for Network's DNS.

        Raises DnsError (with provider_name set) when a chosen provider fails.
        """
        target = self._lookup_provider_for_host(host, require_enabled=require_enabled)
        if target is None:
            return None
        name, parsed = target
        try:
            ips = self.resolver.resolve(host, parsed, timeout=timeout)
        except DnsError as exc:
            raise DnsError(f"Could not reach {name}: {exc}", provider_name=name) from exc
        return ips, name

    def probe_direct(
        self,
        host: str,
        port: int,
        fallback_prober: Callable[[str, int], tuple[bool, str]],
        timeout: float = 3.0,
    ) -> tuple[bool, str]:
        """Probe host:port using its Private DNS provider when enabled, else fallback_prober."""
        try:
            target = self._lookup_provider_for_host(host, require_enabled=True)
        except DnsError:
            return False, "private_dns_error:missing provider"
        if target is None:
            return fallback_prober(host, port)
        name, parsed = target
        try:
            ips = self.resolver.resolve(host, parsed, timeout=timeout)
        except DnsError:
            return False, f"private_dns_error:{name}"
        if not ips:
            return False, f"private_dns_no_address:{name}"
        return self.tls_prober(host, port, ips, timeout)

    def test_site(self, raw_host: str, raw_provider_id: str = "", *, paired: bool = True) -> dict[str, Any]:
        host = normalize_host(raw_host)
        if not host:
            raise ValueError("Invalid site name.")
        probe_host = CLAUDE_PROBE_HOSTS.get(host, host)
        pid = raw_provider_id.strip()
        if pid:
            with self.lock:
                entry = self._providers_by_id_locked().get(pid)
            if entry is None:
                raise ValueError("Provider not found.")
            name = str(entry["name"])
            parsed = validate_provider_address(str(entry["address"]))
        else:
            target = self._lookup_provider_for_host(probe_host, require_enabled=False)
            if target is None:
                raise ValueError("Pick a Private DNS provider for this site first.")
            name, parsed = target
        return test_site_dns(probe_host, name, parsed, self.resolver, paired=paired, tls_prober=self.tls_prober)

    def status_fields(self) -> dict[str, Any]:
        with self.lock:
            enabled = bool(self.state.get("dns_enabled", False))
            providers = self._all_providers_locked()
            valid_ids = {p["id"] for p in providers}
            site_map = {
                h: pid
                for h, pid in dict(self.state.get("site_providers", {})).items()
                if pid in valid_ids
            }
            known_hosts = {str(h.get("host", "")) for h in self.state.get("custom_hosts", []) if h.get("host")}
            known_hosts.update(CLAUDE_HOSTS)
            any_assigned = any(h in site_map for h in known_hosts)
        return {
            "dns_enabled": enabled,
            "dns_providers": providers,
            "site_providers": site_map,
            "dns_any_site_assigned": any_assigned,
        }


def dispatch_dns_post(ctrl: Any, path: str, body: dict[str, Any]) -> dict[str, Any] | None:
    """Handle /api/dns/* POST routes for PhoneLaneHandler."""
    if path == "/api/dns/on":
        bp = body.get("browser_proxy")
        changed = ctrl.turn_dns_on(browser_proxy=None if bp is None else bool(bp))
        return {"ok": True, "settings_changed": changed}
    if path == "/api/dns/off":
        ctrl.turn_dns_off()
        return {"ok": True}
    if path == "/api/dns/providers/add":
        provider = ctrl.dns.add_provider(req_str(body, "name"), req_str(body, "address"))
        return {"ok": True, "provider": provider}
    if path == "/api/dns/providers/remove":
        return {"ok": True, **ctrl.dns.remove_provider(req_str(body, "id"))}
    if path == "/api/dns/providers/restore":
        affected = body.get("affected_hosts")
        hosts = [str(h) for h in affected] if isinstance(affected, list) else []
        provider = ctrl.dns.restore_provider(
            req_str(body, "id"), req_str(body, "name"), req_str(body, "address"), hosts
        )
        return {"ok": True, "provider": provider}
    if path == "/api/dns/site":
        group = opt_str(body, "group")
        pid = opt_str(body, "provider_id") or ""
        if group:
            ctrl.set_group_provider(group, pid)
        else:
            ctrl.dns.set_site_provider(req_str(body, "host"), pid)
        return {"ok": True}
    if path == "/api/dns/test":
        paired = bool(ctrl.state.get("phone_ip"))
        return ctrl.dns.test_site(req_str(body, "host"), opt_str(body, "provider_id") or "", paired=paired)
    return None
