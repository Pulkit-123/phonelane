"""Part A unit tests for items 2-5: campus-ok persistence, smart detection, defaults, and grouping."""

from __future__ import annotations

import json
import socket
import threading
import unittest
import urllib.request

from phonelane_test_helpers import PhoneLaneTestCase
from relay import RelayServer
from test_round3 import _make_test_cert, _start_fake_tls_phone
from traffic_rules import (
    AUTO_DETECT_MIN_SPAN_SECS,
    CAMPUS_CONFIRM_INTERVAL_SECS,
    MAX_AUTO_HOSTS_PER_HOUR,
    host_group_name,
    is_ip_address,
)

from phonelane import PhoneLaneServer


class BatchATests(PhoneLaneTestCase):

    def test_item2_campus_ok_persisted_across_restart_and_fast_confirm(self) -> None:
        clock = [1000.0]
        ctrl = self._make_ctrl(clock)
        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)
        ctrl.turn_on(browser_proxy=False)
        ctrl.direct_prober = lambda h, _p: (
            h in ("claude.ai", "claude.com"),
            "" if h in ("claude.ai", "claude.com") else "tls_error",
        )

        # 1st probe at start -> streak 1; 2nd probe after 15s confirm interval -> campus_ok=True
        ctrl.watchdog_tick()
        self.assertTrue(ctrl.traffic.decide_route("claude.ai").use_phone)
        clock[0] += CAMPUS_CONFIRM_INTERVAL_SECS + 1.0
        ctrl.watchdog_tick()
        self.assertFalse(ctrl.traffic.decide_route("claude.ai").use_phone)
        self.assertTrue(ctrl.traffic.decide_route("api.anthropic.com").use_phone)

        # Restart: campus_ok_map loads from state.json immediately without waiting
        restarted = self._make_ctrl(clock)
        restarted.turn_on(browser_proxy=False)
        self.assertFalse(restarted.traffic.decide_route("claude.ai").use_phone)
        self.assertEqual(restarted.traffic.decide_route("claude.ai").reason, "campus_back")
        self.assertTrue(restarted.traffic.decide_route("api.anthropic.com").use_phone)

    def test_item3_repeated_failures_control_host_ip_ratelimit_and_auto_remove(self) -> None:
        clock = [1000.0]
        ctrl = self._make_ctrl(clock)
        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)
        ctrl.turn_on(browser_proxy=True)

        # Bare IP addresses are never probed or added
        self.assertTrue(is_ip_address("1.2.3.4"))
        self.assertTrue(is_ip_address("[2001:db8::1]"))
        self.assertFalse(ctrl.traffic.should_probe_unknown("1.2.3.4"))
        ctrl.traffic.record_auto_blocked("1.2.3.4", "refused", direct_prober=lambda _h, _p: (True, ""))
        self.assertEqual(ctrl.state["custom_hosts"], [])

        # Control host failing (Mac offline) -> adds nothing
        ctrl.traffic.record_auto_blocked("poki.com", "refused", direct_prober=lambda _h, _p: (False, "dns"))
        clock[0] += AUTO_DETECT_MIN_SPAN_SECS + 1.0
        ctrl.traffic.record_auto_blocked("poki.com", "refused", direct_prober=lambda _h, _p: (False, "dns"))
        self.assertEqual(ctrl.state["custom_hosts"], [])

        # Repeated failures within 1s count as 1 episode -> not added yet
        def ok_ctrl(_h: str, _p: int) -> tuple[bool, str]:
            return (True, "")

        ctrl.traffic.record_auto_blocked("poki.com", "refused", direct_prober=ok_ctrl)
        clock[0] += 1.0
        ctrl.traffic.record_auto_blocked("poki.com", "refused", direct_prober=ok_ctrl)
        self.assertEqual(ctrl.state["custom_hosts"], [])

        # Failure after >= 15s adds poki.com (unticked by default!)
        clock[0] += AUTO_DETECT_MIN_SPAN_SECS + 1.0
        ctrl.traffic.record_auto_blocked("poki.com", "refused", direct_prober=ok_ctrl)
        self.assertEqual(len(ctrl.state["custom_hosts"]), 1)
        self.assertFalse(ctrl.state["custom_hosts"][0]["enabled"])

        # Hourly rate limit caps auto-added hosts
        for i in range(MAX_AUTO_HOSTS_PER_HOUR + 2):
            host = f"site{i}.example"
            ctrl.traffic.record_auto_blocked(host, "refused", direct_prober=ok_ctrl)
            clock[0] += AUTO_DETECT_MIN_SPAN_SECS + 1.0
            ctrl.traffic.record_auto_blocked(host, "refused", direct_prober=ok_ctrl)
        self.assertEqual(len(ctrl.state["custom_hosts"]), MAX_AUTO_HOSTS_PER_HOUR)

        # Auto-added host is removed when it works directly again (2 successes)
        ctrl.traffic.add_manual_host("manual.example")
        ctrl.traffic.probe_campus_hosts_if_needed(("10.0.0.2", None), ok_ctrl, force=True)
        ctrl.traffic.probe_campus_hosts_if_needed(("10.0.0.2", None), ok_ctrl, force=True)
        remaining = [h["host"] for h in ctrl.state["custom_hosts"]]
        self.assertNotIn("poki.com", remaining)
        self.assertIn("manual.example", remaining)

    def test_item4_unticked_default_group_join_and_claude_untick(self) -> None:
        clock = [1000.0]
        cert, key, fp = _make_test_cert(self.root, "phoneUntick")
        phone_srv, phone_port = _start_fake_tls_phone(cert, key, [])
        ctrl = self._make_ctrl(clock)
        ctrl.pair_phone("127.0.0.1", phone_port, cert_fp=fp)
        ctrl.turn_on(browser_proxy=True)

        hooks = ctrl.get_relay_policy_hooks(sync_probe=False)
        hooks.direct_connector = lambda *_a: (_ for _ in ()).throw(ConnectionRefusedError("blocked"))
        hooks.direct_prober = lambda _h, _p: (True, "")
        relay = RelayServer(("127.0.0.1", 0), ctrl.get_relay_target, hooks)
        rport = relay.server_address[1]
        threading.Thread(target=relay.serve_forever, daemon=True).start()
        try:
            # Two failures >= 15s apart add poki.com as UNTICKED -> returns 502, no mobile data used
            for step in (0.0, AUTO_DETECT_MIN_SPAN_SECS + 1.0):
                clock[0] += step
                with socket.create_connection(("127.0.0.1", rport), timeout=3.0) as cli:
                    cli.sendall(b"CONNECT poki.com:443 HTTP/1.1\r\nHost: poki.com:443\r\n\r\n")
                    self.assertIn(b"502", cli.recv(1024))
            self.assertFalse(ctrl.state["custom_hosts"][0]["enabled"])
            self.assertEqual(ctrl.state["total_bytes_today"], 0)

            # Tick group "poki"; a new host joining "poki" later starts ticked automatically
            ctrl.traffic.toggle_group("poki", True)
            ctrl.traffic.record_auto_blocked("a.poki-cdn.com", "refused", direct_prober=hooks.direct_prober)
            clock[0] += AUTO_DETECT_MIN_SPAN_SECS + 1.0
            ctrl.traffic.record_auto_blocked("a.poki-cdn.com", "refused", direct_prober=hooks.direct_prober)
            self.assertTrue(ctrl.traffic.decide_route("a.poki-cdn.com").use_phone)
        finally:
            relay.shutdown()
            relay.server_close()
            phone_srv.close()

        # Claude hosts start ticked, can be unticked, and page shows warning
        self.assertTrue(ctrl.traffic.decide_route("api.anthropic.com").use_phone)
        ctrl.traffic.toggle_host("anthropic.com", False)
        dec = ctrl.traffic.decide_route("api.anthropic.com")
        self.assertFalse(dec.use_phone)
        self.assertEqual(dec.reason, "unticked")

    def test_item5_grouping_totals_limits_and_page_warning(self) -> None:
        self.assertEqual(host_group_name("poki.com"), "poki")
        self.assertEqual(host_group_name("a.poki-cdn.com"), "poki")
        self.assertEqual(host_group_name("t.poki.io"), "poki")
        self.assertEqual(host_group_name("api.anthropic.com"), "claude")
        self.assertNotEqual(host_group_name("foo.github.io"), host_group_name("bar.github.io"))
        self.assertNotEqual(host_group_name("poki.com"), host_group_name("other.com"))

        ctrl = self._make_ctrl()
        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)
        ctrl.turn_on(browser_proxy=True)
        ctrl.traffic.add_manual_host("poki.com")
        ctrl.traffic.add_manual_host("a.poki-cdn.com")
        ctrl.traffic.add_manual_host("t.poki.io")

        ctrl.traffic.record_bytes("poki.com", 40)
        ctrl.traffic.record_bytes("a.poki-cdn.com", 60)
        ctrl.traffic.update_limits(group="poki", group_limit_bytes=100)

        status = ctrl.get_status_snapshot()
        poki_grp = next(g for g in status["groups"] if g["group"] == "poki")
        self.assertEqual(poki_grp["bytes_today"], 100)
        self.assertTrue(poki_grp["limit_reached"])
        self.assertFalse(ctrl.traffic.decide_route("t.poki.io").use_phone)

        # Single host untick via API & page warning check
        server = PhoneLaneServer(("127.0.0.1", 0), ctrl, "192.168.1.10")
        port = server.server_port
        ctrl.port = port
        t = threading.Thread(target=server.serve_forever, daemon=True)
        t.start()
        try:
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
            with opener.open(f"http://127.0.0.1:{port}/", timeout=3) as resp:
                html_doc = resp.read().decode("utf-8")
            self.assertIn("Unticking Claude may stop it working", html_doc)

            req = urllib.request.Request(
                f"http://127.0.0.1:{port}/api/groups/toggle",
                data=json.dumps({"csrf": ctrl.csrf_token, "group": "poki", "enabled": False}).encode("utf-8"),
                method="POST",
                headers={"Content-Type": "application/json"},
            )
            with opener.open(req, timeout=3) as resp:
                self.assertEqual(resp.status, 200)
            self.assertFalse(ctrl.traffic.decide_route("t.poki.io").use_phone)
        finally:
            server.shutdown()
            server.server_close()
            t.join(timeout=2)


if __name__ == "__main__":
    unittest.main()
