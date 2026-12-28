"""Unit tests for laptop Private DNS per site (wire format, DoH/DoT, routing, settings matrix)."""

from __future__ import annotations

import json
import socket
import threading
import unittest
import urllib.error
import urllib.request
from typing import Any, ClassVar
from unittest import mock

import dns_client
import dns_wire
import templates
import watchdog
from controller import PhoneLaneController
from dns_test_helpers import _extract_txid_qtype, _ip4, _make_dns_reply
from phonelane import PhoneLaneServer
from phonelane_test_helpers import PhoneLaneTestCase
from relay import RelayServer
from state_store import save_json_dict


class PrivateDnsControllerTests(PhoneLaneTestCase):
    initial_settings: ClassVar = {"env": {"HTTPS_PROXY": "http://corp:3128"}}

    def _start_echo_upstream(self) -> tuple[int, list[bytes]]:
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.bind(("127.0.0.1", 0))
        srv.listen(8)
        port = srv.getsockname()[1]
        received: list[bytes] = []

        def loop() -> None:
            while True:
                try:
                    conn, _ = srv.accept()
                except OSError:
                    return
                with conn:
                    data = conn.recv(4096)
                    received.append(data)
                    conn.sendall(b"UPSTREAM_OK")

        threading.Thread(target=loop, daemon=True).start()
        self.addCleanup(srv.close)
        return port, received

    def test_settings_apply_restore_matrix_and_watchdog(self) -> None:
        ctrl = self._make_ctrl()
        # Private DNS works with no phone paired.
        self.assertTrue(ctrl.turn_dns_on(browser_proxy=False))
        self.assertIn("127.0.0.1:8767", self.settings_path.read_text(encoding="utf-8"))
        self.assertIn("DIRECT", ctrl.build_pac())

        # Turning browser_proxy on while only Private DNS is on activates PAC.
        self.assertFalse(ctrl.turn_dns_on(browser_proxy=True))
        self.assertIn("PROXY 127.0.0.1:8767", ctrl.build_pac())

        # Pairing + turning Mobile data on preserves original backup & reports settings_changed=False.
        ctrl.pair_phone("192.168.1.50", 8765)
        self.assertFalse(ctrl.turn_on(browser_proxy=True))
        self.assertEqual(ctrl.state["settings_backup"]["prev_https_proxy"], "http://corp:3128")

        # Turning Mobile data off leaves settings applied because Private DNS is still on.
        ctrl.turn_off()
        self.assertIn("127.0.0.1:8767", self.settings_path.read_text(encoding="utf-8"))
        self.assertIn("PROXY 127.0.0.1:8767", ctrl.build_pac())

        # Re-enable Mobile data, then turn Private DNS off: settings stay applied for Mobile data.
        ctrl.turn_on(browser_proxy=True)
        ctrl.turn_dns_off()
        self.assertIn("127.0.0.1:8767", self.settings_path.read_text(encoding="utf-8"))

        # Turning last switch off restores original proxy and PAC.
        ctrl.turn_off()
        restored = json.loads(self.settings_path.read_text(encoding="utf-8"))
        self.assertEqual(restored["env"]["HTTPS_PROXY"], "http://corp:3128")
        self.assertIn("DIRECT", ctrl.build_pac())

        # Phone unreachable 60s restore and 10m auto-stop must NOT turn Private DNS off or quit.
        ctrl.turn_dns_on(browser_proxy=True)
        ctrl.turn_on(browser_proxy=True)
        ctrl.status_fetcher = lambda *_a: (_ for _ in ()).throw(OSError("away"))
        ctrl.watchdog_tick(now=1000.0)
        ctrl.watchdog_tick(now=1065.0)
        self.assertFalse(ctrl.state["active"])
        self.assertTrue(ctrl.dns.is_enabled())
        self.assertIn("127.0.0.1:8767", self.settings_path.read_text(encoding="utf-8"))
        ctrl.watchdog_tick(now=1700.0)
        self.assertFalse(ctrl.state["wanted_on"])
        self.assertFalse(ctrl.should_quit)
        self.assertTrue(ctrl.dns.is_enabled())
        self.assertIn("127.0.0.1:8767", self.settings_path.read_text(encoding="utf-8"))

        # Crash watchdog restores settings and clears dns_enabled.
        self.assertTrue(watchdog.recover_if_needed(self.state_dir, self.settings_path, 99999, ctrl.boot_id))
        self.assertEqual(json.loads(self.settings_path.read_text(encoding="utf-8"))["env"]["HTTPS_PROXY"], "http://corp:3128")

        # Quit also restores settings when only Private DNS is on.
        ctrl2 = PhoneLaneController(port=8766, settings_path=self.settings_path, state_dir=self.state_dir, apk_path=self.apk_path)
        ctrl2.turn_dns_on(browser_proxy=False)
        ctrl2.request_quit()
        self.assertFalse(ctrl2.dns.is_enabled())
        self.assertEqual(json.loads(self.settings_path.read_text(encoding="utf-8"))["env"]["HTTPS_PROXY"], "http://corp:3128")

    def test_old_state_loads_and_provider_undo_flow(self) -> None:
        save_json_dict(self.state_dir / "state.json", {"phone_ip": "10.0.0.2", "custom_hosts": [{"host": "example.com", "enabled": True}]})
        ctrl = self._make_ctrl()
        self.assertFalse(ctrl.dns.is_enabled())
        self.assertEqual(ctrl.dns.status_fields()["site_providers"], {})

        with self.assertRaises(ValueError):
            ctrl.dns.remove_provider("cloudflare")

        added = ctrl.dns.add_provider("Custom", "dns.example.net")
        ctrl.dns.set_site_provider("example.com", added["id"])
        self.assertEqual(ctrl.dns.status_fields()["site_providers"]["example.com"], added["id"])

        removed = ctrl.dns.remove_provider(added["id"])
        self.assertEqual(removed["affected_hosts"], ["example.com"])
        self.assertEqual(ctrl.dns.status_fields()["site_providers"], {})

        ctrl.dns.restore_provider(added["id"], "Custom", "dns.example.net", removed["affected_hosts"])
        self.assertEqual(ctrl.dns.status_fields()["site_providers"]["example.com"], added["id"])

    def _start_dns_relay(self) -> tuple[Any, Any, list[str], list[tuple[str, int]]]:
        """Relay with one Cloudflare site and a fake DNS; returns (ctrl, send_connect, mode, connected)."""
        up_port, _ = self._start_echo_upstream()
        ctrl = self._make_ctrl()
        ctrl.traffic.add_manual_host("blocked.example")
        ctrl.dns.set_site_provider("blocked.example", "cloudflare")
        ctrl.turn_dns_on(browser_proxy=False)

        mode = ["ok"]
        connected: list[tuple[str, int]] = []

        def fake_transport(_prov: dns_wire.ParsedProvider, q: bytes, _to: float) -> bytes:
            txid, qtype = _extract_txid_qtype(q)
            if mode[0] == "fail":
                raise dns_wire.DnsError("timeout")
            if mode[0] == "empty":
                return _make_dns_reply(txid, "sub.blocked.example", qtype, [], flags=0x8183)
            return _make_dns_reply(txid, "sub.blocked.example", qtype, [(1, 60, _ip4("127.0.0.1"))])

        ctrl.dns.resolver = dns_client.PrivateDnsResolver(transport=fake_transport)
        hooks = ctrl.get_relay_policy_hooks(sync_probe=True)

        def fake_connect(hp: tuple[str, int], timeout: float) -> socket.socket:
            connected.append(hp)
            if hp[0] == "127.0.0.1":
                return socket.create_connection(("127.0.0.1", up_port), timeout=timeout)
            raise AssertionError(f"Must never fall back to system DNS for {hp}")

        hooks.direct_connector = fake_connect
        relay = RelayServer(("127.0.0.1", 0), ctrl.get_relay_target, hooks)
        rport = relay.server_address[1]
        threading.Thread(target=relay.serve_forever, daemon=True).start()
        self.addCleanup(relay.server_close)
        self.addCleanup(relay.shutdown)

        def send_connect(target: str) -> bytes:
            with socket.create_connection(("127.0.0.1", rport), timeout=3.0) as s:
                s.sendall(f"CONNECT {target} HTTP/1.1\r\nHost: {target}\r\n\r\n".encode())
                return s.recv(4096)

        return ctrl, send_connect, mode, connected

    def test_relay_routing_order_and_no_system_dns_fallback(self) -> None:
        ctrl, send_connect, mode, connected = self._start_dns_relay()

        # Subdomain inherits rule and connects via resolved IP literal only.
        self.assertIn(b"200 Connection Established", send_connect("sub.blocked.example:443"))
        self.assertEqual(connected[-1], ("127.0.0.1", 443))

        # Provider failure returns 502 naming Cloudflare and never calls system DNS.
        mode[0] = "fail"
        ctrl.dns.clear_cache()
        connected.clear()
        resp = send_connect("sub.blocked.example:443")
        self.assertIn(b"502", resp)
        self.assertIn(b"Cloudflare", resp)
        self.assertEqual(connected, [])

        # Empty answer also fails closed with 502 naming provider.
        mode[0] = "empty"
        resp2 = send_connect("sub.blocked.example:443")
        self.assertIn(b"502", resp2)
        self.assertIn(b"Cloudflare", resp2)
        self.assertEqual(connected, [])

    def test_daily_limit_still_applies_when_provider_fails(self) -> None:
        ctrl, send_connect, mode, _connected = self._start_dns_relay()

        # Daily limit reached still blocks phone fallback when provider fails.
        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)
        ctrl.state["active"] = True
        ctrl.traffic.campus_ok_map["blocked.example"] = True
        ctrl.traffic.update_limits(daily_limit_bytes=1)
        ctrl.state["total_bytes_today"] = 5
        mode[0] = "fail"
        resp3 = send_connect("sub.blocked.example:443")
        self.assertIn(b"502", resp3)
        self.assertIn(b"Cloudflare", resp3)

    def test_wifi_back_probe_uses_private_dns(self) -> None:
        ctrl = self._make_ctrl()
        ctrl.traffic.add_manual_host("campus.example")
        ctrl.dns.set_site_provider("campus.example", "quad9")
        ctrl.turn_dns_on(browser_proxy=False)
        resolved_hosts: list[str] = []

        def fake_transport(_prov: dns_wire.ParsedProvider, q: bytes, _to: float) -> bytes:
            txid, qtype = _extract_txid_qtype(q)
            resolved_hosts.append("campus.example")
            return _make_dns_reply(txid, "campus.example", qtype, [(1, 60, _ip4("203.0.113.4"))])

        ctrl.dns.resolver = dns_client.PrivateDnsResolver(transport=fake_transport)
        ctrl.dns.tls_prober = lambda h, p, ips, _to: (h == "campus.example" and ips == ["203.0.113.4"], "")
        ctrl.traffic.probe_campus_hosts_if_needed(("10.0.0.1", "10.0.0.254"), ctrl._probe_direct, force=True)
        ctrl.traffic.probe_campus_hosts_if_needed(("10.0.0.1", "10.0.0.254"), ctrl._probe_direct, force=True)
        self.assertTrue(ctrl.traffic.campus_ok_map["campus.example"])
        self.assertTrue(resolved_hosts)

    def test_http_routes_enforce_csrf_and_render_ui_copy(self) -> None:
        ctrl = self._make_ctrl()
        server = PhoneLaneServer(("127.0.0.1", 0), ctrl, "127.0.0.1")
        port = server.server_port
        ctrl.port = port
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

        for route in ("/api/dns/on", "/api/dns/off", "/api/dns/providers/add", "/api/dns/providers/remove", "/api/dns/site", "/api/dns/test"):
            req = urllib.request.Request(
                f"http://127.0.0.1:{port}{route}",
                data=b'{"csrf":"bad"}',
                method="POST",
                headers={"Content-Type": "application/json"},
            )
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                opener.open(req, timeout=3)
            self.assertEqual(ctx.exception.code, 403)
            ctx.exception.close()

        unpaired_html = templates.render_control_page("http://127.0.0.1:8766/p#k=x", True, "c", paired=False)
        self.assertIn("Private DNS: off", unpaired_html)
        self.assertIn("Mobile data: off", unpaired_html)
        self.assertIn("Your sites", unpaired_html)
        self.assertIn("no-phone", unpaired_html)
        self.assertIn("Built-in providers cannot be removed. The provider you pick learns the names you look up with it.", unpaired_html)
        self.assertNotIn("unblocked", unpaired_html.lower())


class ReviewFixTests(PhoneLaneTestCase):
    def test_unsendable_doh_address_is_refused(self) -> None:
        for bad in ("https://h.example/dns-qu\u00e9ry", "https://h.example/a\x00b"):
            with self.assertRaises(ValueError):
                dns_wire.validate_provider_address(bad)

    def test_auto_exit_does_not_quit_if_private_dns_starts_meanwhile(self) -> None:
        ctrl = self._make_ctrl()
        real = ctrl._restore_settings

        def racing(*args: Any, **kwargs: Any) -> bool:
            ctrl.turn_dns_on(browser_proxy=False)
            return real(*args, **kwargs)

        with mock.patch.object(ctrl, "_restore_settings", racing):
            ctrl._exit_after_timeout("PhoneLane stopped. Settings were restored.")
        self.assertFalse(ctrl.should_quit)

    def test_phone_lost_message_does_not_claim_restore_while_dns_on(self) -> None:
        ctrl = self._make_ctrl()
        ctrl.pair_phone("192.168.1.50", 8765)
        ctrl.turn_dns_on(browser_proxy=False)
        ctrl.turn_on(browser_proxy=False)
        ctrl.status_fetcher = lambda *_a: (_ for _ in ()).throw(OSError("away"))
        ctrl.watchdog_tick(now=ctrl.last_ok_time + 65)
        self.assertIn("Private DNS stayed on", ctrl.state["auto_restored_msg"])
        self.assertNotIn("restored", ctrl.state["auto_restored_msg"])


class DanglingProviderTests(unittest.TestCase):
    def test_missing_provider_never_means_network_dns(self) -> None:
        with self.assertRaises(dns_wire.DnsError):
            dns_wire.find_site_provider("a.blocked.example", {"blocked.example": "p_gone"}, {})
        self.assertIsNone(dns_wire.find_site_provider("other.example", {"blocked.example": "p_gone"}, {}))


if __name__ == "__main__":
    unittest.main()
