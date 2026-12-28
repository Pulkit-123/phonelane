"""Persistent named network profiles (manual apply + optional Wi-Fi SSID matching)."""

from __future__ import annotations

import threading
from typing import Any

from state_store import save_json_dict

MAX_PROFILES = 20
MAX_PROFILE_NAME_LEN = 40


class ProfileManager:
    """Thread-safe store for named routing profiles (switches + site providers)."""

    def __init__(self, lock: threading.Lock, state: dict[str, Any], state_path: Any) -> None:
        self.lock = lock
        self.state = state
        self.state_path = state_path

    @staticmethod
    def init_state_defaults(state: dict[str, Any]) -> None:
        state.setdefault("network_profiles", [])

    def list_profiles(self) -> list[dict[str, Any]]:
        with self.lock:
            raw = self.state.get("network_profiles")
            return list(raw) if isinstance(raw, list) else []

    def save_profile(
        self,
        raw_name: str,
        *,
        ssid: str = "",
        dns_enabled: bool = False,
        mobile_enabled: bool = False,
        browser_proxy: bool = False,
        site_providers: dict[str, str] | None = None,
    ) -> dict[str, Any]:
        name = (raw_name or "").strip()
        if not name or len(name) > MAX_PROFILE_NAME_LEN:
            raise ValueError(f"Enter a profile name (1-{MAX_PROFILE_NAME_LEN} characters).")
        clean_ssid = (ssid or "").strip()[:64]
        record: dict[str, Any] = {
            "name": name,
            "ssid": clean_ssid,
            "dns_enabled": bool(dns_enabled),
            "mobile_enabled": bool(mobile_enabled),
            "browser_proxy": bool(browser_proxy),
            "site_providers": dict(site_providers or {}),
        }
        with self.lock:
            existing = list(self.state.get("network_profiles", []))
            for idx, item in enumerate(existing):
                if isinstance(item, dict) and str(item.get("name", "")).lower() == name.lower():
                    existing[idx] = record
                    self.state["network_profiles"] = existing
                    save_json_dict(self.state_path, self.state)
                    return record
            if len(existing) >= MAX_PROFILES:
                raise ValueError(f"At most {MAX_PROFILES} profiles allowed.")
            existing.append(record)
            self.state["network_profiles"] = existing
            save_json_dict(self.state_path, self.state)
        return record

    def get_profile(self, raw_name: str) -> dict[str, Any] | None:
        target = (raw_name or "").strip().lower()
        if not target:
            return None
        for item in self.list_profiles():
            if isinstance(item, dict) and str(item.get("name", "")).lower() == target:
                return dict(item)
        return None

    def match_by_ssid(self, raw_ssid: str) -> dict[str, Any] | None:
        target = (raw_ssid or "").strip().lower()
        if not target:
            return None
        for item in self.list_profiles():
            if isinstance(item, dict):
                ssid = str(item.get("ssid", "")).strip().lower()
                if ssid and ssid == target:
                    return dict(item)
        return None

    def delete_profile(self, raw_name: str) -> bool:
        target = (raw_name or "").strip().lower()
        if not target:
            return False
        with self.lock:
            existing = list(self.state.get("network_profiles", []))
            filtered = [
                p for p in existing
                if not (isinstance(p, dict) and str(p.get("name", "")).lower() == target)
            ]
            if len(filtered) == len(existing):
                return False
            self.state["network_profiles"] = filtered
            save_json_dict(self.state_path, self.state)
            return True
