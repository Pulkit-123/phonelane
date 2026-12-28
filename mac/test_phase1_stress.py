"""Stress and edge-case tests for Phase 1 modules and HTTP endpoints."""

from __future__ import annotations

import json
import threading
import unittest
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor

from connection_log import ConnectionInspector
from dns_wire import DnsError
from network_health import build_verdict, run_health_check
from phonelane import PhoneLaneServer
from phonelane_test_helpers import PhoneLaneTestCase
from preset_codec import MAX_PRESET_BYTES, export_preset, parse_preset


class Phase1StressTests(PhoneLaneTestCase):
    def test_inspector_multithreaded_stress(self) -> None:
        insp = ConnectionInspector(max_entries=50)
        errors: list[Exception] = []

        def writer(tid: int) -> None:
            try:
                for i in range(400):
                    insp.record(
                        f"s{tid}-{i}.example.com",
                        channel="phone" if i % 2 else "direct",
                        result="ok" if i % 5 else "blocked",
                        matched_rule="stress",
                    )
                    if i % 40 == 0:
                        snap = insp.snapshot(25)
                        assert len(snap) <= 25
            except Exception as exc:  # pragma: no cover - captured for assertion
                errors.append(exc)

        def reader() -> None:
            try:
                for i in range(300):
                    snap = insp.snapshot(50)
                    assert len(snap) <= 50
                    if i == 150:
                        insp.clear()
            except Exception as exc:  # pragma: no cover
                errors.append(exc)

        threads = [threading.Thread(target=writer, args=(t,)) for t in range(8)]
        threads.append(threading.Thread(target=reader))
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=10)
        self.assertEqual(errors, [])
        self.assertLessEqual(len(insp.snapshot(100)), 50)

    def test_inspector_ignores_empty_and_normalizes_host(self) -> None:
        insp = ConnectionInspector(max_entries=5)
        insp.record("", channel="direct", result="ok")
        insp.record("   ", channel="direct", result="ok")
        insp.record("  API.Example.COM.  ", channel="phone", result="ok")
        snap = insp.snapshot()
        self.assertEqual(len(snap), 1)
        self.assertEqual(snap[0]["host"], "api.example.com")

    def test_network_health_all_16_truth_table_states(self) -> None:
        for plain in (False, True):
            for dot in (False, True):
                for doh in (False, True):
                    for tls in (False, True):
                        v = build_verdict(
                            plain_dns_ok=plain,
                            dot_ok=dot,
                            doh_ok=doh,
                            control_tls_ok=tls,
                        )
                        self.assertIsInstance(v, str)
                        self.assertGreater(len(v), 10)
                        if not tls:
                            self.assertIn("Use Mobile data", v)

    def test_network_health_hostile_transport_and_target_hosts(self) -> None:
        for mode in ("garbage", "dns_error", "timeout", "bad_txid"):
            def bad_tx(_p, q, _t, m=mode):
                if m == "garbage":
                    return b"\x00\x01"
                if m == "dns_error":
                    raise DnsError("server failure")
                if m == "timeout":
                    raise TimeoutError("timed out")
                return b"\xff\xff\x81\x80\x00\x01\x00\x00\x00\x00\x00\x00" + q[12:]

            report = run_health_check(
                target_host="127.0.0.1",  # IP literal ignored
                transport=bad_tx,
                tls_checker=lambda _h, _p, _t: (True, ""),
                plain_dns_checker=lambda _h, _t: False,
            )
            self.assertFalse(report["ok"])
            self.assertEqual(len(report["checks"]), 4)
            self.assertIn("No DNS path responded", report["verdict"])

    def test_preset_codec_edge_cases_and_limits(self) -> None:
        bad_inputs = [
            "",
            "   ",
            "[]",
            "123",
            '"hello"',
            "{bad json",
            '{"version": true, "providers": [], "sites": []}',
            '{"version": false, "providers": [], "sites": []}',
            '{"version": "1", "providers": [], "sites": []}',
            '{"version": 2, "providers": [], "sites": []}',
            '{"version": 1, "providers": [], "sites": []}' + (" " * MAX_PRESET_BYTES),
        ]
        for raw in bad_inputs:
            with self.subTest(raw=raw[:32]):
                with self.assertRaises(ValueError):
                    parse_preset(raw)

        # Caps, dedup, builtin ignore, invalid entries skipped safely.
        many_providers = [
            {"name": f"Prov {i}", "address": f"https://dns{i}.example.org/dns-query"}
            for i in range(45)
        ] + [
            {"name": "Cloudflare", "address": "https://1.1.1.1/dns-query"},  # builtin skipped
            {"name": "BadHTTP", "address": "http://1.1.1.1/dns-query"},  # http rejected
            {"name": "BadIP", "address": "1.1.1.1"},  # bare IP rejected
            "not-a-dict",
        ]
        many_sites = [
            {"host": f"site{i}.example.com", "use_phone": i % 2 == 0, "provider_address": ""}
            for i in range(250)
        ] + [
            {"host": "site0.example.com", "use_phone": True},  # duplicate
            {"host": "127.0.0.1", "use_phone": True},  # IP rejected
            {"host": "bad.com", "provider_address": "http://nope/dns-query"},  # bad provider ignored
        ]
        parsed = parse_preset(json.dumps({
            "version": 1,
            "name": "X" * 120,
            "providers": many_providers,
            "sites": many_sites,
        }))
        self.assertEqual(len(parsed["name"]), 60)
        self.assertEqual(len(parsed["providers"]), 30)
        self.assertEqual(len(parsed["sites"]), 200)
        self.assertEqual(parsed["skipped"], [])

        # Export never leaks secrets.
        exported = export_preset(
            name="Clean",
            providers=[{"id": "p_1", "name": "Custom", "address": "dns.quad9.net", "builtin": False}],
            sites=[{"host": "ok.example.com", "enabled": True}],
            site_providers={"ok.example.com": "p_1"},
        )
        text = json.dumps(exported)
        for secret_key in ("token", "cert_fp", "phone_ip", "hmac"):
            self.assertNotIn(secret_key, text)

    def test_http_endpoints_csrf_preview_idempotency_and_concurrency(self) -> None:
        ctrl = self._make_ctrl()
        ctrl.state["phone_ip"] = "192.0.2.55"
        ctrl.state["cert_fp"] = "aa" * 32
        ctrl.inspector.record("seed.example.com", channel="direct", result="ok", matched_rule="seed")
        server = PhoneLaneServer(("127.0.0.1", 0), ctrl, "127.0.0.1")
        port = server.server_port
        ctrl.port = port
        t = threading.Thread(target=server.serve_forever, daemon=True)
        t.start()
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

        def get_json(path: str, host: str | None = None) -> tuple[int, dict]:
            headers = {"Host": host} if host else {}
            req = urllib.request.Request(f"http://127.0.0.1:{port}{path}", headers=headers)
            try:
                with opener.open(req, timeout=4) as resp:
                    return resp.status, json.loads(resp.read().decode("utf-8"))
            except urllib.error.HTTPError as err:
                return err.code, json.loads(err.read().decode("utf-8"))

        def post_json(path: str, payload: dict) -> tuple[int, dict]:
            req = urllib.request.Request(
                f"http://127.0.0.1:{port}{path}",
                data=json.dumps(payload).encode("utf-8"),
                method="POST",
                headers={"Content-Type": "application/json"},
            )
            try:
                with opener.open(req, timeout=4) as resp:
                    return resp.status, json.loads(resp.read().decode("utf-8"))
            except urllib.error.HTTPError as err:
                return err.code, json.loads(err.read().decode("utf-8"))

        try:
            # Non-local host header refused on GET /api/inspector and /api/preset/export.
            self.assertEqual(get_json("/api/inspector", host=f"evil.com:{port}")[0], 403)
            self.assertEqual(get_json("/api/preset/export", host=f"evil.com:{port}")[0], 403)

            # Export must not leak phone_ip, cert_fp, or token.
            code, exported = get_json("/api/preset/export")
            self.assertEqual(code, 200)
            exp_text = json.dumps(exported)
            self.assertNotIn("192.0.2.55", exp_text)
            self.assertNotIn("aa" * 32, exp_text)
            self.assertNotIn(ctrl.token, exp_text)

            # CSRF required on all new POST endpoints.
            for endpoint in ("/api/inspector/clear", "/api/health-check", "/api/preset/import"):
                self.assertEqual(post_json(endpoint, {"csrf": "wrong"})[0], 403)

            # Bad JSON returns 400.
            code, err = post_json("/api/preset/import", {"csrf": ctrl.csrf_token, "text": "{bad", "preview": True})
            self.assertEqual(code, 400)
            self.assertIn("error", err)

            preset_text = json.dumps({
                "version": 1,
                "name": "StressPreset",
                "providers": [{"name": "NextDNS", "address": "https://dns.nextdns.io/abc123"}],
                "sites": [{"host": "preset.example.com", "use_phone": False, "provider_address": "https://dns.nextdns.io/abc123"}],
            })
            # Preview does NOT mutate state.
            code, prev = post_json("/api/preset/import", {"csrf": ctrl.csrf_token, "text": preset_text, "preview": True})
            self.assertEqual(code, 200)
            self.assertTrue(prev["preview"])
            self.assertFalse(ctrl.traffic.has_custom_host("preset.example.com")[0])

            # Import twice is idempotent.
            code1, imp1 = post_json("/api/preset/import", {"csrf": ctrl.csrf_token, "text": preset_text, "preview": False})
            code2, imp2 = post_json("/api/preset/import", {"csrf": ctrl.csrf_token, "text": preset_text, "preview": False})
            self.assertEqual((code1, imp1["added_providers"], imp1["added_sites"]), (200, 1, 1))
            self.assertEqual((code2, imp2["added_providers"], imp2["added_sites"]), (200, 0, 0))

            # Concurrent GET/POST burst.
            def hit(i: int) -> int:
                if i % 3 == 0:
                    return get_json("/api/inspector")[0]
                if i % 3 == 1:
                    return get_json("/api/preset/export")[0]
                return post_json("/api/hosts/add", {"csrf": ctrl.csrf_token, "host": f"b{i}.example.com"})[0]

            with ThreadPoolExecutor(max_workers=8) as pool:
                codes = list(pool.map(hit, range(24)))
            self.assertTrue(all(c == 200 for c in codes), f"unexpected codes: {codes}")

            # Clear inspector works.
            self.assertEqual(post_json("/api/inspector/clear", {"csrf": ctrl.csrf_token})[0], 200)
            self.assertEqual(get_json("/api/inspector")[1]["entries"], [])
        finally:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    unittest.main()
