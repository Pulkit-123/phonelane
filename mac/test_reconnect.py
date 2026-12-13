"""Unit tests for PhoneLane automatic reconnect, address discovery, quit, and restart."""

from __future__ import annotations

import json
import threading
import unittest
import urllib.error
import urllib.request

from phonelane_test_helpers import PhoneLaneTestCase
from state_store import save_json_dict

from phonelane import PhoneLaneController, PhoneLaneServer


def _ok_status(_ip: str, _port: int, _token: str) -> dict[str, object]:
    return {
        "routingOn": True,
        "cellularAvailable": True,
        "wifiAvailable": True,
        "cellularBytes": 42,
        "normalConnections": 0,
    }


def _http_call(
    url: str,
    method: str = "GET",
    body: bytes | None = None,
    host_header: str | None = None,
) -> tuple[int, str]:
    req = urllib.request.Request(url, data=body, method=method)
    if body is not None:
        req.add_header("Content-Type", "application/json")
    if host_header is not None:
        req.add_header("Host", host_header)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with opener.open(req, timeout=3) as resp:
            return resp.status, resp.read().decode("utf-8")
    except urllib.error.HTTPError as exc:
        code = exc.code
        body_text = exc.read().decode("utf-8")
        exc.close()
        return code, body_text


class ReconnectAndLifecycleTests(PhoneLaneTestCase):
    default_status_fetcher = staticmethod(_ok_status)

    def _make_controller(self) -> PhoneLaneController:
        return self._make_ctrl(stub_direct=False)

    def test_refind_after_address_change_preserves_original_backup(self) -> None:
        save_json_dict(self.settings_path, {"env": {"HTTPS_PROXY": "http://corp:3128"}})
        ctrl = self._make_controller()
        ctrl.pair_phone("192.168.1.50", 8765)
        ctrl.turn_on(browser_proxy=False)

        # Phone moves to hotspot gateway 172.20.10.1; old IP fails.
        def fetch(ip: str, _port: int, _token: str) -> dict[str, object]:
            if ip == "172.20.10.1":
                return _ok_status(ip, 8765, _token)
            raise OSError("unreachable")

        ctrl.status_fetcher = fetch
        ctrl.gateway_finder = lambda: "172.20.10.1"
        ctrl.watchdog_tick(now=100.0)

        self.assertTrue(ctrl.state["active"])
        self.assertEqual(ctrl.state["phone_ip"], "172.20.10.1")
        applied = json.loads(self.settings_path.read_text(encoding="utf-8"))
        self.assertEqual(applied["env"]["HTTPS_PROXY"], "http://127.0.0.1:8767")

        # Off must still restore the original corporate proxy, not 192.168.1.50.
        ctrl.turn_off()
        self.assertFalse(ctrl.state["wanted_on"])
        restored = json.loads(self.settings_path.read_text(encoding="utf-8"))
        self.assertEqual(restored["env"]["HTTPS_PROXY"], "http://corp:3128")

    def test_unauth_401_check_blocks_token_send_to_non_phonelane_host(self) -> None:
        save_json_dict(self.settings_path, {})
        ctrl = self._make_controller()
        ctrl.pair_phone("192.168.1.50", 8765)
        ctrl.turn_on(browser_proxy=False)

        token_calls: list[str] = []

        def fetch(ip: str, _port: int, _token: str) -> dict[str, object]:
            token_calls.append(ip)
            if ip == "10.20.30.40":
                return _ok_status(ip, 8765, _token)
            raise OSError("unreachable")

        ctrl.status_fetcher = fetch
        ctrl.gateway_finder = lambda: "192.168.1.1"
        ctrl.bonjour_finder = lambda: [("10.20.30.40", 8765)]
        ctrl.unauth_prober = lambda ip, _port: ip == "10.20.30.40"

        ctrl.watchdog_tick(now=100.0)
        self.assertNotIn("192.168.1.1", token_calls)
        self.assertEqual(ctrl.state["phone_ip"], "10.20.30.40")

    def test_restore_after_60s_then_automatic_switch_on(self) -> None:
        save_json_dict(self.settings_path, {"theme": "dark"})
        ctrl = self._make_controller()
        ctrl.pair_phone("192.168.1.50", 8765)
        ctrl.turn_on(browser_proxy=False)

        # Phone disappears for > 60 seconds.
        ctrl.status_fetcher = lambda _ip, _port, _tok: (_ for _ in ()).throw(OSError("gone"))
        ctrl.watchdog_tick(now=100.0)
        ctrl.watchdog_tick(now=161.0)

        self.assertFalse(ctrl.state["active"])
        self.assertTrue(ctrl.state["wanted_on"])
        self.assertIn("Waiting for phone", ctrl.state["auto_restored_msg"])
        restored = json.loads(self.settings_path.read_text(encoding="utf-8"))
        self.assertNotIn("env", restored)

        # Phone returns via Bonjour at a new IP: automatically switches back ON.
        ctrl.bonjour_finder = lambda: [("10.0.0.99", 8765)]
        ctrl.status_fetcher = lambda ip, port, tok: (
            _ok_status(ip, port, tok) if ip == "10.0.0.99" else (_ for _ in ()).throw(OSError("no"))
        )
        ctrl.watchdog_tick(now=170.0)

        self.assertTrue(ctrl.state["active"])
        self.assertTrue(ctrl.state["wanted_on"])
        self.assertEqual(ctrl.state["phone_ip"], "10.0.0.99")
        self.assertEqual(ctrl.state["auto_restored_msg"], "")
        applied = json.loads(self.settings_path.read_text(encoding="utf-8"))
        self.assertEqual(applied["env"]["HTTPS_PROXY"], "http://127.0.0.1:8767")

    def test_off_clears_wanted_on_and_restores_original(self) -> None:
        save_json_dict(self.settings_path, {"env": {"HTTPS_PROXY": "http://orig:8080"}})
        ctrl = self._make_controller()
        ctrl.pair_phone("192.168.1.50", 8765)
        ctrl.turn_on(browser_proxy=False)
        self.assertTrue(ctrl.state["wanted_on"])

        ctrl.turn_off()
        self.assertFalse(ctrl.state["active"])
        self.assertFalse(ctrl.state["wanted_on"])
        restored = json.loads(self.settings_path.read_text(encoding="utf-8"))
        self.assertEqual(restored["env"]["HTTPS_PROXY"], "http://orig:8080")

        # Subsequent ticks do not re-enable when wanted_on is False.
        ctrl.watchdog_tick(now=200.0)
        self.assertFalse(ctrl.state["active"])

    def test_restart_and_startup_resume_wanted_on(self) -> None:
        save_json_dict(self.settings_path, {"theme": "light"})
        ctrl = self._make_controller()
        ctrl.pair_phone("192.168.1.50", 8765)
        ctrl.turn_on(browser_proxy=False)

        # Simulate restart: restores settings, keeps wanted_on=True.
        ctrl.request_restart()
        self.assertTrue(ctrl.should_restart)
        self.assertFalse(ctrl.state["active"])
        self.assertTrue(ctrl.state["wanted_on"])
        self.assertNotIn("env", json.loads(self.settings_path.read_text(encoding="utf-8")))

        # New process starts and runs initial watchdog_tick -> comes back ON.
        restarted = self._make_controller()
        self.assertTrue(restarted.state["wanted_on"])
        restarted.watchdog_tick(now=300.0)
        self.assertTrue(restarted.state["active"])
        applied = json.loads(self.settings_path.read_text(encoding="utf-8"))
        self.assertEqual(applied["env"]["HTTPS_PROXY"], "http://127.0.0.1:8767")

    def test_quit_endpoint_requires_local_and_csrf(self) -> None:
        save_json_dict(self.settings_path, {})
        ctrl = self._make_controller()
        ctrl.pair_phone("192.168.1.50", 8765)
        ctrl.turn_on(browser_proxy=False)

        server = PhoneLaneServer(("127.0.0.1", 0), ctrl, "192.168.1.10")
        port = server.server_port
        ctrl.port = port
        t = threading.Thread(target=server.serve_forever, daemon=True)
        t.start()
        try:
            # Wrong Host header -> 403
            code, _ = _http_call(
                f"http://127.0.0.1:{port}/api/quit",
                method="POST",
                body=json.dumps({"csrf": ctrl.csrf_token}).encode("utf-8"),
                host_header=f"evil.com:{port}",
            )
            self.assertEqual(code, 403)
            self.assertFalse(ctrl.should_quit)

            # Wrong CSRF -> 403
            code, _ = _http_call(
                f"http://127.0.0.1:{port}/api/quit",
                method="POST",
                body=json.dumps({"csrf": "bad"}).encode("utf-8"),
            )
            self.assertEqual(code, 403)
            self.assertFalse(ctrl.should_quit)

            # Valid local + CSRF -> 200, restores settings, clears wanted_on, shuts down.
            code, _ = _http_call(
                f"http://127.0.0.1:{port}/api/quit",
                method="POST",
                body=json.dumps({"csrf": ctrl.csrf_token}).encode("utf-8"),
            )
            self.assertEqual(code, 200)
            self.assertTrue(ctrl.should_quit)
            self.assertFalse(ctrl.state["active"])
            self.assertFalse(ctrl.state["wanted_on"])
            self.assertNotIn("env", json.loads(self.settings_path.read_text(encoding="utf-8")))
        finally:
            server.shutdown()
            server.server_close()
            t.join(timeout=2)


if __name__ == "__main__":
    unittest.main()
