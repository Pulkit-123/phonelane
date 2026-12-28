"""Pure shareable JSON preset export and validated import (no secrets or device IDs)."""

from __future__ import annotations

import json
from typing import Any

from dns_wire import BUILTIN_IDS, BUILTIN_PROVIDERS, validate_provider_address, validate_provider_name
from traffic_rules import is_site_name, normalize_host

PRESET_VERSION = 1
MAX_PRESET_BYTES = 131_072
MAX_PRESET_PROVIDERS = 30
MAX_PRESET_SITES = 200


def export_preset(
    *,
    name: str,
    providers: list[dict[str, Any]],
    sites: list[dict[str, Any]],
    site_providers: dict[str, str],
) -> dict[str, Any]:
    """Build a secret-free versioned preset dict from saved providers and site rules."""
    clean_name = (name or "PhoneLane preset").strip()[:60] or "PhoneLane preset"
    by_id = {str(p.get("id", "")): p for p in providers if isinstance(p, dict)}
    exported_providers: list[dict[str, str]] = []
    for p in providers:
        if not isinstance(p, dict):
            continue
        pid = str(p.get("id", ""))
        if pid in BUILTIN_IDS or bool(p.get("builtin", False)):
            continue
        pname = str(p.get("name", "")).strip()
        addr = str(p.get("address", "")).strip()
        if pname and addr:
            exported_providers.append({"name": pname, "address": addr})

    exported_sites: list[dict[str, Any]] = []
    for item in sites:
        if not isinstance(item, dict):
            continue
        host = normalize_host(str(item.get("host", "")))
        if not host or not is_site_name(host):
            continue
        pid = str(site_providers.get(host, "")).strip()
        provider_addr = ""
        if pid and pid in by_id:
            provider_addr = str(by_id[pid].get("address", "")).strip()
        exported_sites.append({
            "host": host,
            "use_phone": bool(item.get("enabled", True)),
            "provider_address": provider_addr,
        })

    return {
        "version": PRESET_VERSION,
        "name": clean_name,
        "providers": exported_providers,
        "sites": exported_sites,
    }


def _validate_providers_list(raw_list: Any) -> tuple[list[dict[str, str]], list[str]]:
    if not isinstance(raw_list, list):
        return [], ["providers must be a list"]
    builtin_addrs = {p["address"].lower() for p in BUILTIN_PROVIDERS}
    seen_addrs: set[str] = set()
    valid: list[dict[str, str]] = []
    skipped: list[str] = []
    for idx, entry in enumerate(raw_list[:MAX_PRESET_PROVIDERS]):
        if not isinstance(entry, dict):
            skipped.append(f"provider[{idx}]: not an object")
            continue
        try:
            pname = validate_provider_name(str(entry.get("name", "")))
            parsed = validate_provider_address(str(entry.get("address", "")))
        except ValueError as exc:
            skipped.append(f"provider[{idx}]: {exc}")
            continue
        key = parsed.canonical.lower()
        if key in builtin_addrs or key in seen_addrs:
            continue
        seen_addrs.add(key)
        valid.append({"name": pname, "address": parsed.canonical})
    return valid, skipped


def _validate_sites_list(raw_list: Any) -> tuple[list[dict[str, Any]], list[str]]:
    if not isinstance(raw_list, list):
        return [], ["sites must be a list"]
    seen: set[str] = set()
    valid: list[dict[str, Any]] = []
    skipped: list[str] = []
    for idx, entry in enumerate(raw_list[:MAX_PRESET_SITES]):
        if not isinstance(entry, dict):
            skipped.append(f"site[{idx}]: not an object")
            continue
        host = normalize_host(str(entry.get("host", "")))
        if not host or not is_site_name(host):
            skipped.append(f"site[{idx}]: invalid hostname")
            continue
        if host in seen:
            continue
        raw_addr = str(entry.get("provider_address", "")).strip()
        provider_addr = ""
        if raw_addr:
            try:
                provider_addr = validate_provider_address(raw_addr).canonical
            except ValueError:
                skipped.append(f"site[{host}]: invalid provider address ignored")
        seen.add(host)
        valid.append({
            "host": host,
            "use_phone": bool(entry.get("use_phone", True)),
            "provider_address": provider_addr,
        })
    return valid, skipped


def parse_preset(raw_text: str) -> dict[str, Any]:
    """Parse and validate a preset JSON string. Raises ValueError on bad envelope."""
    if not isinstance(raw_text, str) or not raw_text.strip():
        raise ValueError("Paste a preset JSON object first.")
    if len(raw_text.encode("utf-8")) > MAX_PRESET_BYTES:
        raise ValueError("Preset is too large (max 128 KB).")
    try:
        data = json.loads(raw_text)
    except json.JSONDecodeError as exc:
        raise ValueError(f"Invalid JSON: {exc.msg}") from exc
    if not isinstance(data, dict):
        raise ValueError("Preset must be a JSON object.")
    version = data.get("version")
    if isinstance(version, bool) or version != PRESET_VERSION:
        raise ValueError(f"Unsupported preset version: {version}")
    name = str(data.get("name", "Imported preset")).strip()[:60] or "Imported preset"
    providers, prov_skipped = _validate_providers_list(data.get("providers", []))
    sites, site_skipped = _validate_sites_list(data.get("sites", []))
    return {
        "version": PRESET_VERSION,
        "name": name,
        "providers": providers,
        "sites": sites,
        "skipped": prov_skipped + site_skipped,
    }
