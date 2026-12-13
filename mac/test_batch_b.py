"""Part B unit tests for items 6-8: crash watchdog, relay 127.0.0.1/auth, and clean web layout."""

from __future__ import annotations

import json
import os
import signal
import socket
import subprocess
import sys
import threading
import unittest
from pathlib import Path
from typing import ClassVar

from phonelane_test_helpers import PhoneLaneTestCase
from relay import RelayServer, _build_plain_request
from state_store import save_json_dict
from templates import render_control_page
from test_round3 import _make_test_cert, _start_echo_server, _start_fake_tls_phone
from watchdog import recover_if_needed

from phonelane import write_pid_file


class BatchBTests(PhoneLaneTestCase):
    initial_settings: ClassVar = {"env": {"HTTPS_PROXY": "http://corp:3128"}}

    def test_item6_watchdog_recover_if_needed_and_boot_id_guard(self) -> None:
        ctrl = self._make_ctrl()
        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)
        ctrl.turn_on(browser_proxy=False)
        write_pid_file(self.state_dir, 8766, 8767, "boot-new")

        # Newer boot_id in phonelane.pid -> old watchdog must not clobber active session
        self.assertFalse(recover_if_needed(self.state_dir, self.settings_path, os.getpid(), "boot-old"))
        applied = json.loads(self.settings_path.read_text(encoding="utf-8"))
        self.assertEqual(applied["env"]["HTTPS_PROXY"], "http://127.0.0.1:8767")

        # Matching boot_id -> restores original settings, clears active, removes pid file
        self.assertTrue(recover_if_needed(self.state_dir, self.settings_path, os.getpid(), "boot-new"))
        restored = json.loads(self.settings_path.read_text(encoding="utf-8"))
        self.assertEqual(restored["env"]["HTTPS_PROXY"], "http://corp:3128")
        state = json.loads((self.state_dir / "state.json").read_text(encoding="utf-8"))
        self.assertFalse(state["active"])
        self.assertTrue(state["wanted_on"])
        self.assertFalse((self.state_dir / "phonelane.pid").exists())

    def test_item6_watchdog_subprocess_restores_on_sigkill(self) -> None:
        ctrl = self._make_ctrl()
        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)
        ctrl.turn_on(browser_proxy=False)

        dummy = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(30)"])
        self.addCleanup(lambda: dummy.poll() is None and dummy.kill())
        save_json_dict(
            self.state_dir / "phonelane.pid",
            {"pid": dummy.pid, "port": 8766, "relay_port": 8767, "boot_id": "boot-kill"},
        )

        watchdog_script = Path(__file__).resolve().parent / "watchdog.py"
        wd = subprocess.Popen(
            [
                sys.executable,
                str(watchdog_script),
                "--pid",
                str(dummy.pid),
                "--boot-id",
                "boot-kill",
                "--state-dir",
                str(self.state_dir),
                "--settings",
                str(self.settings_path),
                "--poll-interval",
                "0.05",
            ]
        )
        self.addCleanup(lambda: wd.poll() is None and wd.kill())

        os.kill(dummy.pid, signal.SIGKILL)
        dummy.wait(timeout=3)
        self.assertEqual(wd.wait(timeout=5), 0)

        restored = json.loads(self.settings_path.read_text(encoding="utf-8"))
        self.assertEqual(restored["env"]["HTTPS_PROXY"], "http://corp:3128")
        state = json.loads((self.state_dir / "state.json").read_text(encoding="utf-8"))
        self.assertFalse(state["active"])
        self.assertFalse((self.state_dir / "phonelane.pid").exists())

    def test_item7_relay_binds_loopback_strips_auth_and_keeps_claude_working(self) -> None:
        direct_req = _build_plain_request(
            "GET",
            "/v1/models",
            "HTTP/1.1",
            ["Host: example.com", "Proxy-Authorization: Basic secret", "User-Agent: test"],
            None,
        )
        self.assertNotIn(b"Proxy-Authorization", direct_req)
        self.assertIn(b"User-Agent: test", direct_req)

        cert, key, fp = _make_test_cert(self.root, "phoneAuth")
        seen: list[str] = []
        phone_srv, phone_port = _start_fake_tls_phone(cert, key, seen)
        echo_srv, echo_port = _start_echo_server(b"direct:")
        ctrl = self._make_ctrl()
        ctrl.pair_phone("127.0.0.1", phone_port, cert_fp=fp)
        ctrl.turn_on(browser_proxy=True)

        applied = json.loads(self.settings_path.read_text(encoding="utf-8"))
        self.assertEqual(applied["env"]["HTTPS_PROXY"], "http://127.0.0.1:8767")
        self.assertIn("PROXY 127.0.0.1:8767; DIRECT", ctrl.build_pac())

        hooks = ctrl.get_relay_policy_hooks(sync_probe=True)
        hooks.direct_connector = (
            lambda _hp, to: socket.create_connection(("127.0.0.1", echo_port), timeout=to)
        )
        relay = RelayServer(("127.0.0.1", 0), ctrl.get_relay_target, hooks)
        self.assertEqual(relay.server_address[0], "127.0.0.1")
        threading.Thread(target=relay.serve_forever, daemon=True).start()
        try:
            with socket.create_connection(("127.0.0.1", relay.server_address[1]), timeout=3.0) as cli:
                req_claude = b"CONNECT api.anthropic.com:443 HTTP/1.1\r\nHost: api.anthropic.com:443\r\n\r\n"
                cli.sendall(req_claude)
                self.assertIn(b"200 Connection Established", cli.recv(1024))
                cli.sendall(b"ping")
                self.assertEqual(cli.recv(1024), b"phone:ping")
            with socket.create_connection(("127.0.0.1", relay.server_address[1]), timeout=3.0) as cli:
                req_direct = f"CONNECT unblocked.example:{echo_port} HTTP/1.1\r\nHost: x\r\n\r\n"
                cli.sendall(req_direct.encode("ascii"))
                self.assertIn(b"200 Connection Established", cli.recv(1024))
                cli.sendall(b"ping")
                self.assertEqual(cli.recv(1024), b"direct:ping")
        finally:
            relay.shutdown()
            relay.server_close()
            phone_srv.close()
            echo_srv.close()

    def test_item8_web_page_shows_state_button_sites_first_and_tucks_secondary(self) -> None:
        html_doc = render_control_page("http://192.168.1.10:8766/p#k=tok", True, "csrf-1")
        idx_state = html_doc.index('id="plainGuide"')
        idx_btn = html_doc.index('id="toggleBtn"')
        idx_sites = html_doc.index('id="hostsBody"')
        idx_qr = html_doc.index("<summary>Pairing QR &amp; Controls</summary>")
        idx_timings = html_doc.index("<summary>Timings &amp; Daily Limit</summary>")
        idx_logs = html_doc.index("<summary>Logs</summary>")

        self.assertLess(idx_state, idx_btn)
        self.assertLess(idx_btn, idx_sites)
        self.assertLess(idx_sites, idx_qr)
        self.assertLess(idx_qr, idx_timings)
        self.assertLess(idx_timings, idx_logs)


if __name__ == "__main__":
    unittest.main()
