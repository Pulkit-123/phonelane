"""Release-readiness stress tests for PhoneLane Mac and Windows computer scripts."""

from __future__ import annotations

import json
import os
import signal
import socket
import subprocess
import sys
import threading
import time
import unittest
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any
from unittest import mock

import phonelane
import platform_support
import watchdog
import web_theme
from event_log import EventLog
from phonelane_test_helpers import PhoneLaneTestCase
from state_store import (
    apply_claude_settings,
    load_json_dict,
    restore_claude_settings,
    save_json_dict,
)
from test_windows import _FakeWinReg

from relay import RelayServer


def _http_req(
    url: str, method: str = "GET", body: bytes | None = None, headers: dict[str, str] | None = None,
) -> tuple[int, dict[str, Any]]:
    req = urllib.request.Request(url, data=body, method=method)
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with opener.open(req, timeout=3) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            return resp.status, json.loads(raw) if raw.startswith("{") else {"raw": raw}
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", errors="replace")
        exc.close()
        return exc.code, json.loads(raw) if raw.startswith("{") else {"raw": raw}


class HostileWebAndSitesTests(PhoneLaneTestCase):
    def _start_server(self) -> tuple[Any, phonelane.PhoneLaneServer, int]:
        ctrl = self._make_ctrl()
        server = phonelane.PhoneLaneServer(("127.0.0.1", 0), ctrl, "127.0.0.1")
        ctrl.port = server.server_port
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return ctrl, server, server.server_port

    def test_builtin_claude_site_refused(self) -> None:
        ctrl, _srv, port = self._start_server()
        hdrs = {"Content-Type": "application/json"}
        for claude_input in ("claude.ai", "https://claude.ai/chat", "api.anthropic.com", "claude.com"):
            code, body = _http_req(f"http://127.0.0.1:{port}/api/hosts/add", "POST", json.dumps({"csrf": ctrl.csrf_token, "host": claude_input}).encode("utf-8"), hdrs)
            self.assertEqual(code, 400)
            self.assertIn("Claude", body["error"])
        self.assertEqual(sum(1 for g in ctrl.get_status_snapshot()["groups"] if g["group"] == "claude"), 1)
        self.assertFalse(ctrl.traffic.record_auto_blocked("claude.ai", "refused", immediate=True))

    def test_hostile_http_requests_and_html_injection_blocked(self) -> None:
        ctrl, _srv, port = self._start_server()
        hdrs = {"Content-Type": "application/json"}
        self.assertEqual(_http_req(f"http://127.0.0.1:{port}/", headers={"Host": f"evil.com:{port}"})[0], 403)
        self.assertEqual(_http_req(f"http://127.0.0.1:{port}/api/on", "POST", b"{}", hdrs)[0], 403)
        big = b'{"csrf":"' + b"x" * 70000 + b'"}'
        self.assertEqual(_http_req(f"http://127.0.0.1:{port}/api/hosts/add", "POST", big, hdrs)[0], 413)

        for odd in (None, 123, ["a.com"], "a" * 3000, "<script>alert(1)</script>"):
            code, _ = _http_req(f"http://127.0.0.1:{port}/api/hosts/add", "POST", json.dumps({"csrf": ctrl.csrf_token, "host": odd}).encode("utf-8"), hdrs)
            self.assertEqual(code, 400, f"Expected 400 for {odd!r}")
        self.assertEqual(ctrl.state["custom_hosts"], [])

        code_lim, _ = _http_req(f"http://127.0.0.1:{port}/api/limits", "POST", json.dumps({"csrf": ctrl.csrf_token, "daily_limit_mb": "1e308"}).encode("utf-8"), hdrs)
        self.assertEqual(code_lim, 400)

        pair_html = web_theme.render_pair_page("192.168.1.2", 8766, "Mac</script><script>alert(1)</script>'")
        self.assertNotIn("</script><script>", pair_html)
        self.assertIn("\\u003c/script\\u003e", pair_html)


def _stop_child(proc: subprocess.Popen[bytes]) -> bytes:
    """Kill and reap a child this test started; returns its stderr."""
    if proc.returncode is not None:
        return b""
    proc.kill()
    return proc.communicate(timeout=10)[1]


def _fake_networksetup(mac_state: dict[str, Any]) -> Any:
    def fake_ns(args: list[str]) -> str:
        if args[0] == "-getautoproxyurl":
            return f"Enabled: {'Yes' if mac_state['enabled'] else 'No'}\nURL: {mac_state['url'] or '(null)'}\n"
        if args[0] == "-setautoproxyurl":
            mac_state["url"] = args[2]
        elif args[0] == "-setautoproxystate":
            mac_state["enabled"] = args[2] == "on"
        return ""

    return fake_ns


class CorruptionDiskPortAndExitTests(PhoneLaneTestCase):
    def test_corrupted_state_settings_events_and_pid_files(self) -> None:
        for raw in (b'{"phone_ip": "1.2.3.', b"\xff\xfe\x00\x81", b"[1, 2, 3]"):
            (self.state_dir).mkdir(parents=True, exist_ok=True)
            (self.state_dir / "state.json").write_bytes(raw)
            (self.state_dir / "phonelane.pid").write_bytes(raw)
            ctrl = self._make_ctrl()
            self.assertFalse(ctrl.state["active"])
            self.assertFalse(phonelane.stop_existing_instance(self.state_dir, timeout=0.2))

        # Wrong-typed fields in valid JSON state.json
        save_json_dict(self.state_dir / "state.json", {
            "proxy_port": "bad", "custom_hosts": "nope", "known_ips": 99,
            "site_limits": [], "group_limits": "x", "blocked_log": "bad",
            "claude_disabled": None, "total_bytes_today": "nan", "site_bytes_today": [],
            "custom_hosts_extra": 1,
        })
        (self.state_dir / "events.log").write_bytes(b"2026-01-01 00:00:00 | on | \xff\xfe\n")
        ctrl2 = self._make_ctrl()
        snap = ctrl2.get_status_snapshot()
        self.assertEqual(snap["proxy_port"], 8765)
        self.assertEqual(snap["hosts"], [])
        self.assertTrue(len(snap["events"]) >= 1)
        EventLog(self.state_dir / "events.log").record("off")

        # Corrupted settings.json untouched on apply and non-fatal on restore
        self.settings_path.write_text("{half-written", encoding="utf-8")
        with self.assertRaises(json.JSONDecodeError):
            apply_claude_settings(self.settings_path, "http://127.0.0.1:8767")
        self.assertEqual(self.settings_path.read_text(encoding="utf-8"), "{half-written")
        self.assertFalse(restore_claude_settings(self.settings_path, {"had_env": False}))

    def test_disk_errors_roll_back_on_and_never_block_restore(self) -> None:
        save_json_dict(self.settings_path, {"env": {"HTTPS_PROXY": "http://corp:3128"}})
        fake_reg = _FakeWinReg({"AutoConfigURL": (1, "http://corp.local/wpad.dat")})
        with (
            mock.patch.dict(os.environ, {"PHONELANE_NO_NETWORKSETUP": "0"}),
            mock.patch.object(platform_support, "apply_autoproxy", side_effect=lambda u, **_kw: platform_support.apply_win_autoproxy(u, winreg_mod=fake_reg, notifier=lambda: None)),
            mock.patch.object(platform_support, "restore_autoproxy", side_effect=lambda b: platform_support.restore_win_autoproxy(b, winreg_mod=fake_reg, notifier=lambda: None)),
        ):
            ctrl = self._make_ctrl()
            ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)

            # Only state.json fails, so settings.json and the OS proxy are applied and must be undone.
            def fail_state_file(path: Path, data: dict[str, Any]) -> None:
                if path.name == "state.json":
                    raise OSError("disk full")
                save_json_dict(path, data)

            before = dict(ctrl.state)
            with mock.patch("state_store.save_json_dict", side_effect=fail_state_file), self.assertRaisesRegex(OSError, "disk full"):
                ctrl.turn_on(browser_proxy=True)
            self.assertEqual(ctrl.state, before)
            self.assertEqual(load_json_dict(self.settings_path)["env"]["HTTPS_PROXY"], "http://corp:3128")
            self.assertEqual(fake_reg.store["AutoConfigURL"], (1, "http://corp.local/wpad.dat"))

            ctrl.turn_on(browser_proxy=True)
            with mock.patch("state_store.atomic_write_bytes", side_effect=OSError("disk full")):
                ctrl.traffic.record_bytes("anthropic.com", 512)
                ctrl.event_log.record("on", "test")
                ctrl.shutdown_restore()
            self.assertEqual(fake_reg.store["AutoConfigURL"], (1, "http://corp.local/wpad.dat"))

            not_a_dir = self.root / "not_a_dir"
            not_a_dir.write_bytes(b"x")
            self.assertIsNone(platform_support.render_qr_png(Path("/nonexistent/qr.swift"), "http://x", not_a_dir / "qr.png", is_windows=True))

    def test_failed_restore_keeps_backup_and_refuses_to_quit(self) -> None:
        save_json_dict(self.settings_path, {"env": {"HTTPS_PROXY": "http://corp:3128"}})
        clock = [1000.0]
        exits: list[bool] = []
        ctrl = self._make_ctrl(clock, exits)
        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)
        ctrl.turn_on(False)

        def fail_settings_file(path: Path, data: dict[str, Any]) -> None:
            if path == self.settings_path:
                raise OSError("read-only")
            save_json_dict(path, data)

        def lose_phone() -> None:
            ctrl.turn_on(False)
            ctrl.status_fetcher = mock.Mock(side_effect=OSError("lost"))
            clock[0] += 7000.0
            ctrl.watchdog_tick()

        with mock.patch("state_store.save_json_dict", side_effect=fail_settings_file):
            for exit_fn in (ctrl.turn_off, ctrl.request_quit, ctrl.request_restart):
                with self.assertRaisesRegex(RuntimeError, "Could not restore"):
                    exit_fn()
            self.assertFalse(ctrl.shutdown_restore())
            self.assertFalse(watchdog.recover_if_needed(self.state_dir, self.settings_path, 99999, ctrl.boot_id))
        self.assertFalse(ctrl.should_quit or ctrl.should_restart)
        self.assertIn("settings_backup", load_json_dict(ctrl.state_path))

        # Turning on again must not replace the backup with our own proxy address.
        ctrl.turn_on(False)
        ctrl.request_quit()
        self.assertTrue(ctrl.should_quit)
        self.assertEqual(load_json_dict(self.settings_path)["env"]["HTTPS_PROXY"], "http://corp:3128")

        # Auto-exit after losing the phone also waits for a successful restore.
        ctrl.should_quit = False
        ctrl.status_fetcher = self.default_status_fetcher
        with mock.patch("state_store.restore_claude_settings", return_value=False):
            lose_phone()
        self.assertEqual((ctrl.should_quit, exits), (False, []))

    def test_unreadable_state_file_is_not_overwritten(self) -> None:
        self.state_dir.mkdir(parents=True)
        state_path = self.state_dir / "state.json"
        state_path.write_text('{"settings_backup": {"had_env": false}}', encoding="utf-8")
        with mock.patch("state_store.load_json_dict", side_effect=PermissionError("denied")), self.assertRaises(PermissionError):
            self._make_ctrl()
        self.assertIn("settings_backup", state_path.read_text(encoding="utf-8"))

    def test_port_already_in_use_and_windows_reuse_flag(self) -> None:
        self.assertEqual(phonelane.PhoneLaneServer.allow_reuse_address, not platform_support.IS_WINDOWS)
        self.assertEqual(RelayServer.allow_reuse_address, not platform_support.IS_WINDOWS)
        ctrl = self._make_ctrl()
        blocker_lo = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        blocker_all = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        blocker_lo.bind(("127.0.0.1", 0))
        blocker_lo.listen(1)
        blocker_all.bind(("0.0.0.0", 0))
        blocker_all.listen(1)
        try:
            with self.assertRaises(SystemExit) as ctx1:
                phonelane._bind_servers(ctrl, 0, blocker_lo.getsockname()[1], "127.0.0.1")
            self.assertEqual(ctx1.exception.code, 1)
            with self.assertRaises(SystemExit) as ctx2:
                phonelane._bind_servers(ctrl, blocker_all.getsockname()[1], 0, "127.0.0.1")
            self.assertEqual(ctx2.exception.code, 1)
        finally:
            blocker_lo.close()
            blocker_all.close()

    def test_all_exit_paths_restore_mac_and_claude_settings(self) -> None:
        save_json_dict(self.settings_path, {"env": {"HTTPS_PROXY": "http://corp:3128"}, "theme": "dark"})
        mac_state = {"url": "http://campus.pac", "enabled": False}

        fake_ns = _fake_networksetup(mac_state)

        clock = [1000.0]
        with (
            mock.patch.dict(os.environ, {"PHONELANE_NO_NETWORKSETUP": "0"}),
            mock.patch.object(platform_support, "IS_WINDOWS", False),
            mock.patch.object(platform_support, "_run_networksetup", side_effect=fake_ns),
        ):
            ctrl = self._make_ctrl(clock)
            ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)

            for exit_fn in (
                ctrl.turn_off,
                ctrl.request_quit,
                ctrl.request_restart,
                ctrl.shutdown_restore,
                lambda: (
                    setattr(ctrl, "status_fetcher", lambda *_a: (_ for _ in ()).throw(OSError("lost"))),
                    clock.__setitem__(0, clock[0] + 700.0),
                    ctrl.watchdog_tick(),
                ),
            ):
                ctrl.should_quit = ctrl.should_restart = False
                ctrl.status_fetcher = self.default_status_fetcher
                ctrl.turn_on(browser_proxy=True)
                self.assertEqual(mac_state["enabled"], True)
                self.assertIn("127.0.0.1", load_json_dict(self.settings_path)["env"]["HTTPS_PROXY"])
                exit_fn()
                self.assertFalse(ctrl.state["active"])
                self.assertEqual(mac_state, {"url": "http://campus.pac", "enabled": False})
                self.assertEqual(load_json_dict(self.settings_path)["env"]["HTTPS_PROXY"], "http://corp:3128")

    def test_watchdog_and_partial_proxy_failure_restore_settings(self) -> None:
        save_json_dict(self.settings_path, {"env": {"HTTPS_PROXY": "http://corp:3128"}, "theme": "dark"})
        mac_state = {"url": "http://campus.pac", "enabled": False}
        fake_ns = _fake_networksetup(mac_state)
        clock = [1000.0]
        with (
            mock.patch.dict(os.environ, {"PHONELANE_NO_NETWORKSETUP": "0"}),
            mock.patch.object(platform_support, "IS_WINDOWS", False),
            mock.patch.object(platform_support, "_run_networksetup", side_effect=fake_ns),
        ):
            ctrl = self._make_ctrl(clock)
            ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)

            # Watchdog crash recovery when active=False but backups remain
            ctrl.should_quit = False
            ctrl.status_fetcher = self.default_status_fetcher
            ctrl.turn_on(browser_proxy=True)
            ctrl.state["active"] = False
            save_json_dict(ctrl.state_path, ctrl.state)
            self.assertTrue(watchdog.recover_if_needed(self.state_dir, self.settings_path, 99999, ctrl.boot_id))
            self.assertEqual(mac_state, {"url": "http://campus.pac", "enabled": False})
            self.assertEqual(load_json_dict(self.settings_path)["env"]["HTTPS_PROXY"], "http://corp:3128")

            # Partial failure in apply_autoproxy (-setautoproxystate fails) rolls back previous URL
            def fail_state(args: list[str]) -> str:
                if args[0] == "-setautoproxystate" and args[2] == "on":
                    raise OSError("networksetup failed")
                return fake_ns(args)

            ctrl2 = self._make_ctrl(clock)
            with (
                mock.patch.object(platform_support, "_run_networksetup", side_effect=fail_state),
                self.assertRaises(OSError),
            ):
                ctrl2.turn_on(browser_proxy=True)
            self.assertEqual(mac_state, {"url": "http://campus.pac", "enabled": False})
            self.assertEqual(load_json_dict(self.settings_path)["env"]["HTTPS_PROXY"], "http://corp:3128")

    def test_repeated_subprocess_start_stop_clean_exit(self) -> None:
        script = Path(__file__).resolve().parent / "phonelane.py"
        env = {
            **os.environ,
            "PHONELANE_NO_NETWORKSETUP": "1",
            "PHONELANE_NO_BROWSER": "1",
            "PHONELANE_SETTINGS": str(self.settings_path),
            "PHONELANE_STATE_DIR": str(self.state_dir),
            "PHONELANE_PORT": "0",
            "PHONELANE_RELAY_PORT": "0",
        }
        for _ in range(3):
            proc = subprocess.Popen([sys.executable, str(script)], env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
            self.addCleanup(_stop_child, proc)
            deadline = time.monotonic() + 10.0
            pid_path = self.state_dir / "phonelane.pid"
            while not pid_path.exists() and proc.poll() is None and time.monotonic() < deadline:
                time.sleep(0.05)
            if not pid_path.exists():
                self.fail(f"PID file not created; stderr={_stop_child(proc)!r}")
            proc.send_signal(signal.SIGTERM)
            _, err = proc.communicate(timeout=10)
            self.assertEqual(proc.returncode, 0, f"stderr={err!r}")
            self.assertFalse(pid_path.exists())
            self.assertNotIn("env", load_json_dict(self.settings_path))


if __name__ == "__main__":
    unittest.main()
