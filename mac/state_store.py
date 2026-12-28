"""Atomic state, Claude settings, and OS network proxy management."""

from __future__ import annotations

import contextlib
import json
import os
import tempfile
import time
from pathlib import Path
from typing import Any

import platform_support
from dns_wire import BUILTIN_IDS, validate_provider_address, validate_provider_name
from traffic_rules import (
    DEFAULT_RESET_TIME_MINS,
    DEFAULT_RESTORE_DELAY_SECS,
    find_matching_claude_host,
    normalize_host,
    validate_timings,
)

NO_PROXY_VALUE = "localhost,127.0.0.1,::1"


def is_pid_alive(pid: int) -> bool:
    """Return True if a process with the given PID currently exists."""
    return platform_support.is_pid_alive(pid)


def get_settings_path() -> Path:
    override = os.environ.get("PHONELANE_SETTINGS")
    if override:
        return Path(override).expanduser()
    return platform_support.default_settings_path()


def get_state_dir() -> Path:
    override = os.environ.get("PHONELANE_STATE_DIR")
    if override:
        return Path(override).expanduser()
    return platform_support.default_state_dir()


# Claude Code took up a blank proxy value after 3 s but not after 1 s (measured with 2.1.353).
RELEASE_SECONDS = 4.0


def atomic_write_bytes(path: Path, data: bytes, mode: int = 0o600) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=".phonelane-", dir=str(path.parent))
    try:
        with os.fdopen(fd, "wb") as handle:
            platform_support.set_private_mode(tmp_name, mode)
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp_name, path)
        platform_support.set_private_mode(path, mode)
    except BaseException:
        if os.path.exists(tmp_name):
            os.unlink(tmp_name)
        raise


def load_json_dict(path: Path) -> dict[str, Any]:
    if not path.exists():
        return {}
    raw = path.read_text(encoding="utf-8")
    if not raw.strip():
        return {}
    parsed = json.loads(raw)
    if not isinstance(parsed, dict):
        raise TypeError(f"Expected JSON object in {path}")
    return parsed


def save_json_dict(path: Path, data: dict[str, Any]) -> None:
    payload = (json.dumps(data, indent=2, sort_keys=True) + "\n").encode("utf-8")
    atomic_write_bytes(path, payload, mode=0o600)


def settings_has_proxy(settings_path: Path, expected_url: str) -> bool:
    try:
        data = load_json_dict(settings_path)
    except (json.JSONDecodeError, OSError, ValueError, TypeError):
        return False
    env = data.get("env")
    return isinstance(env, dict) and env.get("HTTPS_PROXY") == expected_url


def apply_claude_settings(settings_path: Path, proxy_url: str) -> dict[str, Any]:
    try:
        data = load_json_dict(settings_path)
    except json.JSONDecodeError as exc:
        # Same error type, so existing handling still applies; only the wording changes.
        message = f"Claude's settings file is not valid JSON. Fix {settings_path}, then try again"
        raise json.JSONDecodeError(message, exc.doc, exc.pos) from exc
    had_env = "env" in data
    raw_env = data.get("env")
    if raw_env is None:
        env: dict[str, Any] = {}
    elif isinstance(raw_env, dict):
        env = dict(raw_env)
    else:
        raise TypeError("settings.json 'env' must be a JSON object")

    backup = {
        "had_env": had_env,
        "had_https_proxy": bool(env.get("HTTPS_PROXY")),  # a blank left by a restore is not the person's own
        "prev_https_proxy": env.get("HTTPS_PROXY"),
        "had_no_proxy": "NO_PROXY" in env,
        "prev_no_proxy": env.get("NO_PROXY"),
    }
    env["HTTPS_PROXY"] = proxy_url
    env["NO_PROXY"] = NO_PROXY_VALUE
    data["env"] = env
    save_json_dict(settings_path, data)
    return backup


def _restore_env_key(env: dict[str, Any], key: str, had_key: bool, prev_val: Any) -> None:
    if had_key:
        env[key] = prev_val
    else:
        env.pop(key, None)


def _release_open_sessions(settings_path: Path, data: dict[str, Any]) -> dict[str, Any]:
    """Make Claude Code sessions that are already open let go of our proxy.

    They ignore HTTPS_PROXY being removed, so they would keep calling a proxy that is gone.
    They do pick up a blank value, so write that first and give them time to read it.
    """
    env = data.get("env")
    if not isinstance(env, dict) or not env.get("HTTPS_PROXY"):
        return data
    env["HTTPS_PROXY"] = ""
    save_json_dict(settings_path, data)
    time.sleep(float(os.environ.get("PHONELANE_RELEASE_SECONDS", RELEASE_SECONDS)))
    return load_json_dict(settings_path)  # pick up anything changed meanwhile


def restore_claude_settings(settings_path: Path, backup: dict[str, Any]) -> bool:
    """False only if the file may still hold our proxy: the caller must then keep the backup."""
    if not settings_path.exists():
        return True
    try:
        data = load_json_dict(settings_path)
        if not backup.get("had_https_proxy"):
            data = _release_open_sessions(settings_path, data)
    except (json.JSONDecodeError, OSError, ValueError, TypeError):
        return False

    env = data.get("env")
    if env is None:
        return True
    if not isinstance(env, dict):
        return False

    _restore_env_key(
        env, "HTTPS_PROXY", bool(backup.get("had_https_proxy")), backup.get("prev_https_proxy")
    )
    _restore_env_key(
        env, "NO_PROXY", bool(backup.get("had_no_proxy")), backup.get("prev_no_proxy")
    )
    if not backup.get("had_env") and len(env) == 0:
        data.pop("env", None)
    try:
        save_json_dict(settings_path, data)
    except OSError:
        return False
    return True


def apply_mac_autoproxy(pac_url: str, service: str = "Wi-Fi") -> dict[str, Any]:
    return platform_support.apply_autoproxy(pac_url, service=service)


def restore_mac_autoproxy(backup: dict[str, Any] | None) -> None:
    platform_support.restore_autoproxy(backup)


def render_qr_png(swift_script: Path, url: str, out_png: Path) -> bytes | None:
    """Render a QR code PNG via mac/qr.swift on macOS or pure Python on Windows."""
    return platform_support.render_qr_png(swift_script, url, out_png)


def _as_nonneg_int(val: Any, default: int = 0) -> int:
    if isinstance(val, bool):
        return default
    try:
        num = int(val)
    except (ValueError, TypeError, OverflowError):
        return default
    return num if num >= 0 else default


def _sanitize_int_map(raw: Any) -> dict[str, int]:
    if not isinstance(raw, dict):
        return {}
    out: dict[str, int] = {}
    for k, v in raw.items():
        if isinstance(k, str) and k:
            out[k] = _as_nonneg_int(v, 0)
    return out


def _sanitize_custom_hosts(raw: Any) -> list[dict[str, Any]]:
    if not isinstance(raw, list):
        return []
    out: list[dict[str, Any]] = []
    seen: set[str] = set()
    for entry in raw:
        if not isinstance(entry, dict):
            continue
        host = normalize_host(str(entry.get("host", ""))) if isinstance(entry.get("host"), str) else None
        if not host or host in seen or find_matching_claude_host(host) is not None:
            continue
        seen.add(host)
        src = entry.get("source")
        out.append({
            "host": host,
            "enabled": bool(entry.get("enabled", True)),
            "source": src if isinstance(src, str) and src in ("manual", "auto") else "manual",
        })
    return out


def _sanitize_blocked_log(raw: Any) -> list[dict[str, Any]]:
    if not isinstance(raw, list):
        return []
    out: list[dict[str, Any]] = []
    for entry in raw:
        if not isinstance(entry, dict):
            continue
        host, reason = entry.get("host"), entry.get("reason")
        ts = entry.get("ts")
        if isinstance(host, str) and isinstance(reason, str) and isinstance(ts, (int, float)) and not isinstance(ts, bool):
            out.append({"host": host, "reason": reason, "ts": float(ts)})
    return out


def _clean_dns_provider(entry: Any, seen_ids: set[str]) -> dict[str, str] | None:
    if not isinstance(entry, dict):
        return None
    pid, name, addr = entry.get("id"), entry.get("name"), entry.get("address")
    if not (isinstance(pid, str) and pid and pid not in BUILTIN_IDS and pid not in seen_ids):
        return None
    if not (isinstance(name, str) and isinstance(addr, str)):
        return None
    try:
        clean_name = validate_provider_name(name)
        parsed = validate_provider_address(addr)
    except ValueError:
        return None
    seen_ids.add(pid)
    return {"id": pid, "name": clean_name, "address": parsed.canonical}


def _sanitize_dns_providers(raw: Any) -> list[dict[str, str]]:
    if not isinstance(raw, list):
        return []
    out: list[dict[str, str]] = []
    seen_ids: set[str] = set()
    for entry in raw:
        cleaned = _clean_dns_provider(entry, seen_ids)
        if cleaned is not None:
            out.append(cleaned)
    return out


def _sanitize_site_providers(raw: Any) -> dict[str, str]:
    if not isinstance(raw, dict):
        return {}
    out: dict[str, str] = {}
    for k, v in raw.items():
        if not (isinstance(k, str) and isinstance(v, str) and v.strip()):
            continue
        host = normalize_host(k)
        if host:
            out[host] = v.strip()
    return out


def _sanitize_strings(raw: Any) -> list[str]:
    return [v for v in raw if isinstance(v, str) and v] if isinstance(raw, list) else []


def sanitize_state_dict(loaded: dict[str, Any]) -> dict[str, Any]:
    """Coerce or reset any corrupted/wrong-typed fields in a loaded state.json dict."""
    state = dict(loaded)
    for key in ("phone_ip", "cert_fp", "auto_restored_msg", "token"):
        if not isinstance(state.get(key), str):
            state[key] = ""
    for key in ("active", "wanted_on", "last_action_off", "browser_proxy", "dns_enabled"):
        state[key] = bool(state.get(key, False))
    port = _as_nonneg_int(state.get("proxy_port", 8765), 8765)
    state["proxy_port"] = port if 1 <= port <= 65535 else 8765
    raw_ips = state.get("known_ips")
    state["known_ips"] = _sanitize_strings(raw_ips)[:5]
    try:
        delay, reset_min = validate_timings(state.get("restore_delay_s"), state.get("reset_time_min"))
    except (ValueError, OverflowError):
        delay, reset_min = DEFAULT_RESTORE_DELAY_SECS, DEFAULT_RESET_TIME_MINS
    state["restore_delay_s"], state["reset_time_min"] = delay, reset_min
    state["daily_limit_bytes"] = _as_nonneg_int(state.get("daily_limit_bytes", 0), 0)
    state["total_bytes_today"] = _as_nonneg_int(state.get("total_bytes_today", 0), 0)
    for key in ("site_limits", "group_limits", "site_bytes_today"):
        state[key] = _sanitize_int_map(state.get(key))
    raw_disabled = state.get("claude_disabled")
    state["claude_disabled"] = _sanitize_strings(raw_disabled)
    raw_campus = state.get("campus_ok_map")
    state["campus_ok_map"] = {k: bool(v) for k, v in raw_campus.items() if isinstance(k, str)} if isinstance(raw_campus, dict) else {}
    state["custom_hosts"] = _sanitize_custom_hosts(state.get("custom_hosts"))
    state["blocked_log"] = _sanitize_blocked_log(state.get("blocked_log"))
    state["dns_providers"] = _sanitize_dns_providers(state.get("dns_providers"))
    state["site_providers"] = _sanitize_site_providers(state.get("site_providers"))
    for key in ("settings_backup", "mac_backup"):
        if key in state and not isinstance(state.get(key), dict):
            state.pop(key, None)
    return state


def read_pid_info(pid_path: Path) -> dict[str, Any] | None:
    if not pid_path.exists():
        return None
    try:
        return load_json_dict(pid_path)
    except (json.JSONDecodeError, OSError, ValueError, TypeError):
        return None


def write_pid_file(state_dir: Path, port: int, relay_port: int, boot_id: str) -> None:
    save_json_dict(state_dir / "phonelane.pid", {"pid": os.getpid(), "port": port, "relay_port": relay_port, "boot_id": boot_id})


def remove_pid_file(state_dir: Path) -> None:
    pid_path = state_dir / "phonelane.pid"
    info = read_pid_info(pid_path)
    if info is not None and info.get("pid") == os.getpid():
        with contextlib.suppress(OSError):
            pid_path.unlink(missing_ok=True)


def wait_for_pid_exit(pid: int, pid_path: Path, deadline: float, alive_fn: Any = is_pid_alive) -> bool:
    while True:
        if not alive_fn(pid):
            with contextlib.suppress(OSError):
                pid_path.unlink(missing_ok=True)
            return True
        if time.monotonic() >= deadline:
            return False
        time.sleep(0.1)
