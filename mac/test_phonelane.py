"""Unit tests for PhoneLane Mac controller, settings store, and HTTP access control."""

from __future__ import annotations

import json
import stat
import threading
import unittest
import urllib.error
import urllib.request
from unittest import mock

from phone_client import compute_pair_hmac
from phonelane_test_helpers import PhoneLaneTestCase
from state_store import (
    apply_claude_settings,
    restore_claude_settings,
    save_json_dict,
)

import phonelane
from phonelane import PhoneLaneController, PhoneLaneServer


def _ok_status(_ip: str, _port: int, _token: str) -> dict[str, object]:
    return {"routingOn": True, "cellularAvailable": True, "wifiAvailable": True, "cellularBytes": 42}


def _fail_status(_ip: str, _port: int, _token: str) -> dict[str, object]:
    raise OSError("phone unreachable")


class PhoneLaneTests(PhoneLaneTestCase):
    initial_settings = None

    def test_settings_apply_and_restore_no_preexisting_env(self) -> None:
        save_json_dict(self.settings_path, {"theme": "dark", "permissions": ["Bash"]})
        backup = apply_claude_settings(self.settings_path, "http://phonelane:tok@10.0.0.2:8765")
        applied = json.loads(self.settings_path.read_text(encoding="utf-8"))
        self.assertEqual(applied["env"]["HTTPS_PROXY"], "http://phonelane:tok@10.0.0.2:8765")
        self.assertIn("localhost", applied["env"]["NO_PROXY"])
        self.assertEqual(stat.S_IMODE(self.settings_path.stat().st_mode), 0o600)

        # Simulate concurrent user edit while PhoneLane is ON.
        applied["model"] = "claude-sonnet"
        save_json_dict(self.settings_path, applied)

        self.assertTrue(restore_claude_settings(self.settings_path, backup))
        restored = json.loads(self.settings_path.read_text(encoding="utf-8"))
        self.assertNotIn("env", restored)
        self.assertEqual(restored["theme"], "dark")
        self.assertEqual(restored["model"], "claude-sonnet")

    def test_settings_apply_and_restore_preexisting_https_proxy(self) -> None:
        save_json_dict(
            self.settings_path,
            {"env": {"HTTPS_PROXY": "http://corp:3128", "OTHER": "keep"}},
        )
        backup = apply_claude_settings(self.settings_path, "http://phonelane:tok@10.0.0.2:8765")
        applied = json.loads(self.settings_path.read_text(encoding="utf-8"))
        self.assertEqual(applied["env"]["HTTPS_PROXY"], "http://phonelane:tok@10.0.0.2:8765")
        self.assertEqual(applied["env"]["OTHER"], "keep")

        restore_claude_settings(self.settings_path, backup)
        restored = json.loads(self.settings_path.read_text(encoding="utf-8"))
        self.assertEqual(restored["env"]["HTTPS_PROXY"], "http://corp:3128")
        self.assertEqual(restored["env"]["OTHER"], "keep")
        self.assertNotIn("NO_PROXY", restored["env"])

    def test_invalid_json_left_untouched(self) -> None:
        broken = "{not valid json"
        self.settings_path.write_text(broken, encoding="utf-8")
        with self.assertRaises(json.JSONDecodeError):
            apply_claude_settings(self.settings_path, "http://phonelane:tok@10.0.0.2:8765")
        self.assertEqual(self.settings_path.read_text(encoding="utf-8"), broken)

    def test_crash_recovery_restores_on_startup(self) -> None:
        save_json_dict(self.settings_path, {"theme": "light"})
        ctrl = PhoneLaneController(
            port=8766,
            settings_path=self.settings_path,
            state_dir=self.state_dir,
            apk_path=self.apk_path,
            status_fetcher=_ok_status,
        )
        ctrl.pair_phone("192.168.1.50", 8765)
        ctrl.turn_on(browser_proxy=False)
        self.assertIn("env", json.loads(self.settings_path.read_text(encoding="utf-8")))

        # Simulate restart after crash.
        recovered = PhoneLaneController(
            port=8766,
            settings_path=self.settings_path,
            state_dir=self.state_dir,
            apk_path=self.apk_path,
            status_fetcher=_ok_status,
        )
        self.assertFalse(recovered.state["active"])
        restored = json.loads(self.settings_path.read_text(encoding="utf-8"))
        self.assertNotIn("env", restored)
        self.assertEqual(restored["theme"], "light")

    def test_watchdog_auto_restores_after_60_seconds(self) -> None:
        save_json_dict(self.settings_path, {})
        ctrl = PhoneLaneController(
            port=8766,
            settings_path=self.settings_path,
            state_dir=self.state_dir,
            apk_path=self.apk_path,
            status_fetcher=_ok_status,
        )
        ctrl.pair_phone("192.168.1.50", 8765)
        ctrl.turn_on(browser_proxy=False)

        ctrl.status_fetcher = _fail_status
        ctrl.watchdog_tick(now=100.0)
        self.assertTrue(ctrl.state["active"])
        ctrl.watchdog_tick(now=150.0)
        self.assertTrue(ctrl.state["active"])
        ctrl.watchdog_tick(now=161.0)
        self.assertFalse(ctrl.state["active"])
        self.assertIn("60 seconds", ctrl.state["auto_restored_msg"])

    def test_repair_while_on_updates_address_and_off_restores_original(self) -> None:
        save_json_dict(self.settings_path, {"env": {"HTTPS_PROXY": "http://old:1"}})
        ctrl = PhoneLaneController(
            port=8766,
            settings_path=self.settings_path,
            state_dir=self.state_dir,
            apk_path=self.apk_path,
            status_fetcher=_ok_status,
        )
        ctrl.pair_phone("192.168.1.50", 8765)
        ctrl.turn_on(browser_proxy=False)
        ctrl.pair_phone("10.0.0.7", 8765)
        text = self.settings_path.read_text(encoding="utf-8")
        self.assertIn("http://127.0.0.1:8767", text)
        self.assertNotIn(ctrl.token, text)
        self.assertEqual(ctrl.state["phone_ip"], "10.0.0.7")
        ctrl.turn_off()
        text = self.settings_path.read_text(encoding="utf-8")
        self.assertIn("http://old:1", text)

    def test_turn_on_refuses_when_phone_unreachable(self) -> None:
        save_json_dict(self.settings_path, {})
        ctrl = PhoneLaneController(
            port=8766,
            settings_path=self.settings_path,
            state_dir=self.state_dir,
            apk_path=self.apk_path,
            status_fetcher=_fail_status,
        )
        ctrl.pair_phone("192.168.1.50", 8765)
        with self.assertRaises(RuntimeError):
            ctrl.turn_on(browser_proxy=False)

    def test_lan_route_access_control_and_host_check(self) -> None:
        save_json_dict(self.settings_path, {})
        ctrl = PhoneLaneController(
            port=0,
            settings_path=self.settings_path,
            state_dir=self.state_dir,
            apk_path=self.apk_path,
            status_fetcher=_ok_status,
        )
        server = PhoneLaneServer(("127.0.0.1", 0), ctrl, "192.168.1.10")
        port = server.server_port
        ctrl.port = port
        t = threading.Thread(target=server.serve_forever, daemon=True)
        t.start()
        try:
            # /p and /phonelane.apk need no secret
            self.assertEqual(self._http_status(f"http://127.0.0.1:{port}/p"), 200)
            self.assertEqual(self._http_status(f"http://127.0.0.1:{port}/phonelane.apk"), 200)
            # / with wrong Host header -> 403 (DNS rebinding protection)
            self.assertEqual(
                self._http_status(f"http://127.0.0.1:{port}/", host_header="evil.com:8766"), 403
            )
            # POST /api/on without CSRF -> 403
            on_url = f"http://127.0.0.1:{port}/api/on"
            self.assertEqual(self._http_status(on_url, method="POST", body=b'{"csrf":"wrong"}'), 403)
            # POST /api/paired with invalid HMAC -> 403
            cert_fp = "a" * 64
            paired_url = f"http://127.0.0.1:{port}/api/paired"
            bad_pair = json.dumps(
                {"proxy_port": 8765, "cert_fp": cert_fp, "hmac": "b" * 64}
            ).encode("utf-8")
            self.assertEqual(self._http_status(paired_url, method="POST", body=bad_pair), 403)
            # POST /api/paired with valid HMAC -> 200
            sig = compute_pair_hmac(ctrl.token, cert_fp, 8765)
            good_pair = json.dumps(
                {"proxy_port": 8765, "cert_fp": cert_fp, "hmac": sig}
            ).encode("utf-8")
            self.assertEqual(self._http_status(paired_url, method="POST", body=good_pair), 200)
            self.assertEqual(ctrl.state["phone_ip"], "127.0.0.1")
            self.assertEqual(ctrl.state["cert_fp"], cert_fp)
        finally:
            server.shutdown()
            server.server_close()
            t.join(timeout=2)

    def test_graceful_quit_skips_qr_generation(self) -> None:
        save_json_dict(self.settings_path, {})
        ctrl = self._make_ctrl()
        server = PhoneLaneServer(("127.0.0.1", 0), ctrl, "127.0.0.1")
        port = server.server_port
        ctrl.port = port
        t = threading.Thread(target=server.serve_forever, daemon=True)
        t.start()
        try:
            with mock.patch.object(
                ctrl, "generate_qr", side_effect=AssertionError("QR generation must be skipped")
            ):
                self.assertTrue(phonelane._request_graceful_quit(port, timeout=1.5))
            self.assertTrue(ctrl.should_quit)
        finally:
            server.shutdown()
            server.server_close()
            t.join(timeout=2)

    @staticmethod
    def _http_status(
        url: str,
        method: str = "GET",
        body: bytes | None = None,
        host_header: str | None = None,
    ) -> int:
        req = urllib.request.Request(url, data=body, method=method)
        if body is not None:
            req.add_header("Content-Type", "application/json")
        if host_header is not None:
            req.add_header("Host", host_header)
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        try:
            with opener.open(req, timeout=3) as resp:
                return resp.status
        except urllib.error.HTTPError as exc:
            code = exc.code
            exc.close()
            return code


if __name__ == "__main__":
    unittest.main()
