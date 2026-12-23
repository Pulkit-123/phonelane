"""Platform-specific OS abstractions for macOS and Windows 10/11 (stdlib only)."""

from __future__ import annotations

import contextlib
import ctypes
import importlib
import os
import signal
import subprocess
import sys
import threading
from collections.abc import Callable
from pathlib import Path
from typing import Any

from qr_encode import render_qr_png_bytes

IS_WINDOWS = sys.platform == "win32"

_WIN_INET_SETTINGS_KEY = r"Software\Microsoft\Windows\CurrentVersion\Internet Settings"
_WIN_PROCESS_QUERY_LIMITED_INFO = 0x1000
_WIN_PROCESS_TERMINATE = 0x0001
_WIN_STILL_ACTIVE = 259
_WIN_ERROR_ACCESS_DENIED = 5
_WIN_INTERNET_OPTION_REFRESH = 37
_WIN_INTERNET_OPTION_SETTINGS_CHANGED = 39
_WIN_DETACHED_PROCESS = 0x00000008
_WIN_CREATE_NEW_PROCESS_GROUP = 0x00000200
_WIN_CREATE_NO_WINDOW = 0x08000000
_WIN_CONSOLE_CLOSE_EVENTS = frozenset({2, 5, 6})  # CLOSE, LOGOFF, SHUTDOWN

_CONSOLE_HANDLERS: list[Any] = []


def notify(message: str, *, is_windows: bool | None = None) -> None:
    """Show a macOS notification. Best effort; Windows has none yet (the control page carries the message)."""
    if (IS_WINDOWS if is_windows is None else is_windows) or sys.platform != "darwin":
        return
    # The text is passed as an argument, never built into the script: it contains a host name from the network.
    script = ["-e", "on run argv", "-e", 'display notification (item 1 of argv) with title "PhoneLane"', "-e", "end run"]
    with contextlib.suppress(OSError):
        subprocess.Popen(["osascript", *script, message], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def default_settings_path() -> Path:
    if IS_WINDOWS:
        base = os.environ.get("USERPROFILE")
        home = Path(base) if base else Path.home()
        return home / ".claude" / "settings.json"
    return Path.home() / ".claude" / "settings.json"


def default_state_dir() -> Path:
    if IS_WINDOWS:
        appdata = os.environ.get("APPDATA")
        base = Path(appdata) if appdata else (Path.home() / "AppData" / "Roaming")
        return base / "PhoneLane"
    return Path.home() / ".config" / "phonelane"


def set_private_mode(path: Path | str, mode: int = 0o600) -> None:
    """Apply POSIX file permissions on Unix; no-op on Windows."""
    if not IS_WINDOWS:
        os.chmod(path, mode)


def is_pid_alive(
    pid: int,
    *,
    is_windows: bool | None = None,
    kernel32: Any = None,
) -> bool:
    """Return True if a process with the given PID currently exists."""
    if pid <= 0:
        return False
    win = IS_WINDOWS if is_windows is None else is_windows
    if not win:
        try:
            os.kill(pid, 0)
            return True
        except OSError:
            return False

    # On Windows, os.kill(pid, 0) terminates the target process; query via Win32 API instead.
    k32 = kernel32 if kernel32 is not None else ctypes.windll.kernel32
    handle = k32.OpenProcess(_WIN_PROCESS_QUERY_LIMITED_INFO, False, pid)
    if not handle:
        return int(k32.GetLastError()) == _WIN_ERROR_ACCESS_DENIED
    try:
        exit_code = ctypes.c_uint32(0)
        if not k32.GetExitCodeProcess(handle, ctypes.byref(exit_code)):
            return False
        return int(exit_code.value) == _WIN_STILL_ACTIVE
    finally:
        k32.CloseHandle(handle)


def terminate_pid(
    pid: int,
    *,
    is_windows: bool | None = None,
    kernel32: Any = None,
) -> bool:
    """Request termination of another process safely on POSIX or Windows."""
    if pid <= 0:
        return False
    win = IS_WINDOWS if is_windows is None else is_windows
    if not win:
        try:
            os.kill(pid, signal.SIGTERM)
            return True
        except OSError:
            return False

    k32 = kernel32 if kernel32 is not None else ctypes.windll.kernel32
    handle = k32.OpenProcess(_WIN_PROCESS_TERMINATE, False, pid)
    if not handle:
        return False
    try:
        return bool(k32.TerminateProcess(handle, 1))
    finally:
        k32.CloseHandle(handle)


def detached_popen_kwargs(*, is_windows: bool | None = None) -> dict[str, Any]:
    """Return subprocess.Popen kwargs to detach a watchdog from the parent console/session."""
    win = IS_WINDOWS if is_windows is None else is_windows
    if win:
        flags = getattr(subprocess, "DETACHED_PROCESS", _WIN_DETACHED_PROCESS) | getattr(
            subprocess, "CREATE_NEW_PROCESS_GROUP", _WIN_CREATE_NEW_PROCESS_GROUP
        )
        return {"creationflags": flags, "close_fds": True}
    return {"start_new_session": True}


def restart_process(
    argv: list[str],
    *,
    is_windows: bool | None = None,
    spawner: Callable[..., Any] = subprocess.Popen,
    runner: Callable[..., Any] | None = None,
) -> None:
    """Restart the current Python process without os.execv's Windows pitfalls."""
    win = IS_WINDOWS if is_windows is None else is_windows
    if win:
        cmd = [sys.executable, *argv]
        kwargs = {
            "stdin": subprocess.DEVNULL,
            "stdout": subprocess.DEVNULL,
            "stderr": subprocess.DEVNULL,
            **detached_popen_kwargs(is_windows=True),
        }
        if runner is not None:
            runner(cmd, **kwargs)
            return
        spawner(cmd, **kwargs)
        return
    os.execv(sys.executable, [sys.executable, *argv])


def install_shutdown_handlers(
    on_shutdown: Callable[[], None],
    cleanup_done: threading.Event | None = None,
) -> None:
    """Register signal handlers (and Win32 console close/Ctrl-Break handler on Windows)."""

    def _sig_handler(_signum: int, _frame: Any) -> None:
        on_shutdown()

    for name in ("SIGINT", "SIGTERM", "SIGHUP", "SIGBREAK"):
        sig = getattr(signal, name, None)
        if sig is not None:
            signal.signal(sig, _sig_handler)

    if IS_WINDOWS:
        _install_win_console_handler(on_shutdown, cleanup_done)


def _install_win_console_handler(
    on_shutdown: Callable[[], None],
    cleanup_done: threading.Event | None,
) -> None:
    windll = getattr(ctypes, "windll", None)
    win_func = getattr(ctypes, "WINFUNCTYPE", None)
    if windll is None or win_func is None:
        return
    handler_type = win_func(ctypes.c_int, ctypes.c_uint32)

    def _console_ctrl(ctrl_type: int) -> int:
        on_shutdown()
        if ctrl_type in _WIN_CONSOLE_CLOSE_EVENTS and cleanup_done is not None:
            cleanup_done.wait(timeout=3.0)
        return 1

    cb = handler_type(_console_ctrl)
    if windll.kernel32.SetConsoleCtrlHandler(cb, True):
        _CONSOLE_HANDLERS.append(cb)


def _run_networksetup(args: list[str]) -> str:
    res = subprocess.run(
        ["networksetup", *args],
        check=True,
        capture_output=True,
        text=True,
    )
    return res.stdout


def _parse_autoproxy_output(output: str) -> tuple[str, bool]:
    url = ""
    enabled = False
    for line in output.splitlines():
        if line.startswith("URL:"):
            raw = line.split(":", 1)[1].strip()
            url = "" if raw == "(null)" else raw
        elif line.startswith("Enabled:"):
            enabled = line.split(":", 1)[1].strip().lower() == "yes"
    return url, enabled


def _notify_win_internet_settings(wininet: Any = None) -> None:
    inet = wininet
    if inet is None:
        windll = getattr(ctypes, "windll", None)
        inet = getattr(windll, "wininet", None) if windll is not None else None
    if inet is None:
        return
    inet.InternetSetOptionW(None, _WIN_INTERNET_OPTION_SETTINGS_CHANGED, None, 0)
    inet.InternetSetOptionW(None, _WIN_INTERNET_OPTION_REFRESH, None, 0)


def apply_win_autoproxy(
    pac_url: str,
    *,
    winreg_mod: Any = None,
    notifier: Callable[[], None] | None = None,
) -> dict[str, Any]:
    """Set HKCU Internet Settings AutoConfigURL on Windows and back up previous value."""
    if os.environ.get("PHONELANE_NO_NETWORKSETUP") == "1":
        return {"skipped": True}
    reg = winreg_mod if winreg_mod is not None else importlib.import_module("winreg")
    access = reg.KEY_READ | reg.KEY_SET_VALUE
    with reg.OpenKey(reg.HKEY_CURRENT_USER, _WIN_INET_SETTINGS_KEY, 0, access) as key:
        try:
            prev_val, _ = reg.QueryValueEx(key, "AutoConfigURL")
            had_value = True
            prev_url = str(prev_val)
        except FileNotFoundError:
            had_value = False
            prev_url = ""
        reg.SetValueEx(key, "AutoConfigURL", 0, reg.REG_SZ, pac_url)
    (notifier or _notify_win_internet_settings)()
    return {
        "skipped": False,
        "platform": "windows",
        "had_value": had_value,
        "prev_url": prev_url,
    }


def restore_win_autoproxy(
    backup: dict[str, Any] | None,
    *,
    winreg_mod: Any = None,
    notifier: Callable[[], None] | None = None,
) -> None:
    """Restore HKCU Internet Settings AutoConfigURL on Windows from backup."""
    if not backup or backup.get("skipped"):
        return
    if os.environ.get("PHONELANE_NO_NETWORKSETUP") == "1":
        return
    reg = winreg_mod if winreg_mod is not None else importlib.import_module("winreg")
    with reg.OpenKey(reg.HKEY_CURRENT_USER, _WIN_INET_SETTINGS_KEY, 0, reg.KEY_SET_VALUE) as key:
        if backup.get("had_value"):
            reg.SetValueEx(key, "AutoConfigURL", 0, reg.REG_SZ, str(backup.get("prev_url", "")))
        else:
            with contextlib.suppress(FileNotFoundError):
                reg.DeleteValue(key, "AutoConfigURL")
    (notifier or _notify_win_internet_settings)()


def apply_autoproxy(pac_url: str, service: str = "Wi-Fi") -> dict[str, Any]:
    """Apply browser PAC URL on the current OS and return a restore backup dict."""
    if os.environ.get("PHONELANE_NO_NETWORKSETUP") == "1":
        return {"skipped": True}
    if IS_WINDOWS:
        return apply_win_autoproxy(pac_url)
    out = _run_networksetup(["-getautoproxyurl", service])
    prev_url, prev_enabled = _parse_autoproxy_output(out)
    _run_networksetup(["-setautoproxyurl", service, pac_url])
    try:
        _run_networksetup(["-setautoproxystate", service, "on"])
    except BaseException:
        with contextlib.suppress(OSError, subprocess.SubprocessError):
            if prev_url:
                _run_networksetup(["-setautoproxyurl", service, prev_url])
            _run_networksetup(["-setautoproxystate", service, "on" if prev_enabled else "off"])
        raise
    return {
        "skipped": False,
        "platform": "darwin",
        "service": service,
        "prev_url": prev_url,
        "prev_enabled": prev_enabled,
    }


def restore_autoproxy(backup: dict[str, Any] | None) -> None:
    """Restore browser PAC URL on the current OS from a backup dict."""
    if not backup or backup.get("skipped"):
        return
    if os.environ.get("PHONELANE_NO_NETWORKSETUP") == "1":
        return
    if backup.get("platform") == "windows" or (IS_WINDOWS and "platform" not in backup):
        restore_win_autoproxy(backup)
        return
    service = str(backup.get("service", "Wi-Fi"))
    prev_url = str(backup.get("prev_url", ""))
    prev_enabled = bool(backup.get("prev_enabled", False))
    if prev_url:
        _run_networksetup(["-setautoproxyurl", service, prev_url])
    state_arg = "on" if prev_enabled else "off"
    _run_networksetup(["-setautoproxystate", service, state_arg])


def render_qr_png(
    swift_script: Path,
    url: str,
    out_png: Path,
    *,
    is_windows: bool | None = None,
) -> bytes | None:
    """Render a QR code PNG via pure Python, falling back to mac/qr.swift if over capacity."""
    win = IS_WINDOWS if is_windows is None else is_windows
    try:
        out_png.parent.mkdir(parents=True, exist_ok=True)
        data = render_qr_png_bytes(url)
        out_png.write_bytes(data)
        set_private_mode(out_png, 0o600)
        return data
    except ValueError:
        pass
    except OSError:
        return None
    if not win and swift_script.exists():
        with contextlib.suppress(OSError, subprocess.SubprocessError):
            subprocess.run(
                ["swift", str(swift_script), url, str(out_png)],
                check=True,
                capture_output=True,
                timeout=15,
            )
            set_private_mode(out_png, 0o600)
            return out_png.read_bytes()
    return None


def parse_windows_route_gateway(output: str) -> str | None:
    """Parse `route print -4 0.0.0.0` output and return the lowest-metric IPv4 gateway."""
    candidates: list[tuple[int, str]] = []
    for line in output.splitlines():
        parts = line.split()
        if len(parts) < 4 or parts[0] != "0.0.0.0" or parts[1] != "0.0.0.0":
            continue
        gw = parts[2].strip()
        if not gw or gw == "0.0.0.0" or gw.lower() == "on-link":
            continue
        metric = int(parts[4]) if len(parts) >= 5 and parts[4].isdigit() else 999999
        candidates.append((metric, gw))
    if not candidates:
        return None
    candidates.sort(key=lambda item: item[0])
    return candidates[0][1]


def get_default_gateway(
    timeout: float = 2.0,
    *,
    is_windows: bool | None = None,
    runner: Callable[..., Any] = subprocess.run,
) -> str | None:
    """Return the current IPv4 default gateway (e.g. phone hotspot), or None."""
    win = IS_WINDOWS if is_windows is None else is_windows
    if win:
        try:
            res = runner(
                ["route", "print", "-4", "0.0.0.0"],
                capture_output=True,
                text=True,
                timeout=timeout,
                check=False,
                creationflags=_WIN_CREATE_NO_WINDOW,
            )
        except (OSError, subprocess.SubprocessError):
            return None
        return parse_windows_route_gateway(res.stdout)

    try:
        res = runner(
            ["route", "-n", "get", "default"],
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    for line in res.stdout.splitlines():
        stripped = line.strip()
        if stripped.startswith("gateway:"):
            gw = stripped.split(":", 1)[1].strip()
            if gw:
                return gw
    return None
