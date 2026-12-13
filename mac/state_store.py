"""Atomic state, Claude settings, and OS network proxy management."""

from __future__ import annotations

import json
import os
import tempfile
from pathlib import Path
from typing import Any

import platform_support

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


def atomic_write_bytes(path: Path, data: bytes, mode: int = 0o600) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=".phonelane-", dir=str(path.parent))
    try:
        platform_support.set_private_mode(tmp_name, mode)
        with os.fdopen(fd, "wb") as handle:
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
    data = load_json_dict(settings_path)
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
        "had_https_proxy": "HTTPS_PROXY" in env,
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


def restore_claude_settings(settings_path: Path, backup: dict[str, Any]) -> bool:
    if not settings_path.exists():
        return False
    try:
        data = load_json_dict(settings_path)
    except (json.JSONDecodeError, ValueError, TypeError):
        return False

    env = data.get("env")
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
    save_json_dict(settings_path, data)
    return True


def apply_mac_autoproxy(pac_url: str, service: str = "Wi-Fi") -> dict[str, Any]:
    return platform_support.apply_autoproxy(pac_url, service=service)


def restore_mac_autoproxy(backup: dict[str, Any] | None) -> None:
    platform_support.restore_autoproxy(backup)


def render_qr_png(swift_script: Path, url: str, out_png: Path) -> bytes | None:
    """Render a QR code PNG via mac/qr.swift on macOS or pure Python on Windows."""
    return platform_support.render_qr_png(swift_script, url, out_png)
