"""Separate watchdog process that restores settings if PhoneLane is force-killed."""

from __future__ import annotations

import argparse
import contextlib
import json
import subprocess
import time
from pathlib import Path

from state_store import (
    is_pid_alive,
    load_json_dict,
    restore_claude_settings,
    restore_mac_autoproxy,
    save_json_dict,
)

RESTORE_RETRY_SECONDS = 30.0  # settings file still unreadable or unwritable: try again this often


def _pid_file_matches(pid_path: Path, expected_pid: int, expected_boot_id: str) -> bool:
    if not pid_path.exists():
        return True
    try:
        info = load_json_dict(pid_path)
    except (json.JSONDecodeError, OSError, ValueError, TypeError):
        return True
    pid = info.get("pid")
    boot_id = str(info.get("boot_id", ""))
    if expected_boot_id and boot_id and boot_id != expected_boot_id:
        return False
    return not (isinstance(pid, int) and pid > 0 and pid != expected_pid)


def _clear_pid_file(pid_path: Path, expected_pid: int) -> None:
    if not pid_path.exists():
        return
    try:
        info = load_json_dict(pid_path)
    except (json.JSONDecodeError, OSError, ValueError, TypeError):
        info = {}
    if info.get("pid") == expected_pid:
        with contextlib.suppress(OSError):
            pid_path.unlink(missing_ok=True)


def recover_if_needed(
    state_dir: Path,
    settings_path: Path,
    expected_pid: int,
    expected_boot_id: str = "",
) -> bool:
    """Restore Claude and macOS proxy settings if the watched PhoneLane left them active."""
    pid_path = state_dir / "phonelane.pid"
    if not _pid_file_matches(pid_path, expected_pid, expected_boot_id):
        return False

    state_path = state_dir / "state.json"
    try:
        state = load_json_dict(state_path)
    except (json.JSONDecodeError, OSError, ValueError, TypeError):
        state = {}

    restored = False
    failed = False
    has_backup = isinstance(state.get("settings_backup"), dict) or isinstance(state.get("mac_backup"), dict)
    if state.get("active") or state.get("dns_enabled") or has_backup:
        settings_backup = state.get("settings_backup")
        if isinstance(settings_backup, dict):
            if restore_claude_settings(settings_path, settings_backup):
                state.pop("settings_backup", None)
                restored = True
            else:
                failed = True
        mac_backup = state.get("mac_backup")
        if isinstance(mac_backup, dict):
            with contextlib.suppress(OSError, subprocess.SubprocessError):
                restore_mac_autoproxy(mac_backup)
                state.pop("mac_backup", None)
                restored = True
        state["active"] = False
        state["dns_enabled"] = False
        if failed:
            state["auto_restored_msg"] = "PhoneLane stopped unexpectedly and could not restore Claude's settings yet. It will keep trying."
        else:
            state["auto_restored_msg"] = "Recovered after an unexpected stop. Settings were restored."
        with contextlib.suppress(OSError):
            save_json_dict(state_path, state)

    _clear_pid_file(pid_path, expected_pid)
    return restored


def watch_parent(
    state_dir: Path,
    settings_path: Path,
    parent_pid: int,
    boot_id: str = "",
    poll_interval: float = 1.0,
) -> bool:
    """Poll until parent_pid exits (or a new instance takes over), then recover if needed."""
    pid_path = state_dir / "phonelane.pid"
    while is_pid_alive(parent_pid):
        if not _pid_file_matches(pid_path, parent_pid, boot_id):
            return False
        time.sleep(poll_interval)
    restored = recover_if_needed(state_dir, settings_path, parent_pid, boot_id)
    while _pid_file_matches(pid_path, parent_pid, boot_id) and _settings_restore_pending(state_dir):
        time.sleep(RESTORE_RETRY_SECONDS)
        recover_if_needed(state_dir, settings_path, parent_pid, boot_id)
    return restored


def _settings_restore_pending(state_dir: Path) -> bool:
    with contextlib.suppress(OSError, json.JSONDecodeError, ValueError, TypeError):
        return isinstance(load_json_dict(state_dir / "state.json").get("settings_backup"), dict)
    return False


def main() -> None:
    parser = argparse.ArgumentParser(description="PhoneLane crash-recovery watchdog")
    parser.add_argument("--pid", type=int, required=True)
    parser.add_argument("--boot-id", default="")
    parser.add_argument("--state-dir", required=True)
    parser.add_argument("--settings", required=True)
    parser.add_argument("--poll-interval", type=float, default=1.0)
    args = parser.parse_args()
    watch_parent(
        state_dir=Path(args.state_dir),
        settings_path=Path(args.settings),
        parent_pid=args.pid,
        boot_id=args.boot_id,
        poll_interval=max(0.05, args.poll_interval),
    )


if __name__ == "__main__":
    main()
