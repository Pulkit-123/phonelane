"""Unit tests for Phase 1: ConnectionInspector, network health check, and preset codec."""

from __future__ import annotations

import json
import unittest

from connection_log import ConnectionInspector
from dns_wire import TYPE_A, build_dns_query
from network_health import build_verdict, run_health_check
from preset_codec import export_preset, parse_preset


def _fake_ok_dns_reply(query: bytes) -> bytes:
    # Minimal NOERROR DNS response echoing txid and question count.
    return query[:2] + b"\x81\x80\x00\x01\x00\x00\x00\x00\x00\x00" + query[12:]


class Phase1Tests(unittest.TestCase):
    def test_connection_inspector_ring_buffer_and_clear(self) -> None:
        insp = ConnectionInspector(max_entries=3, clock=lambda: 100.0)
        insp.record("a.example.com", channel="direct", result="ok", matched_rule="direct_unknown")
        insp.record("b.example.com", channel="phone", result="ok", matched_rule="custom_host")
        insp.record("c.example.com", channel="direct", result="blocked", matched_rule="direct_unknown")
        insp.record("d.example.com", channel="phone", result="phone_unavailable", matched_rule="custom_host")
        snap = insp.snapshot(10)
        self.assertEqual([e["host"] for e in snap], ["d.example.com", "c.example.com", "b.example.com"])
        self.assertEqual(snap[0]["result"], "phone_unavailable")
        insp.clear()
        self.assertEqual(insp.snapshot(), [])

    def test_network_health_verdicts_and_runner(self) -> None:
        self.assertIn("Use Mobile data", build_verdict(plain_dns_ok=True, dot_ok=True, doh_ok=True, control_tls_ok=False))
        self.assertIn("Port 853", build_verdict(plain_dns_ok=True, dot_ok=False, doh_ok=True, control_tls_ok=True))
        self.assertIn("bare hostname", build_verdict(plain_dns_ok=True, dot_ok=True, doh_ok=False, control_tls_ok=True))
        self.assertIn("appears blocked", build_verdict(plain_dns_ok=True, dot_ok=False, doh_ok=False, control_tls_ok=True))
        self.assertIn("healthy", build_verdict(plain_dns_ok=True, dot_ok=True, doh_ok=True, control_tls_ok=True))

        def fake_transport(provider, query, _timeout):
            if provider.kind == "dot":
                raise OSError("port 853 blocked")
            return _fake_ok_dns_reply(query)

        report = run_health_check(
            target_host="blocked.example.com",
            transport=fake_transport,
            tls_checker=lambda host, _p, _t: (host != "blocked.example.com", "tls_error" if host == "blocked.example.com" else ""),
            plain_dns_checker=lambda _h, _t: True,
        )
        self.assertIn("Port 853", report["verdict"])
        self.assertEqual(len(report["checks"]), 5)
        self.assertFalse(report["checks"][4]["ok"])

    def test_preset_export_and_validated_import(self) -> None:
        providers = [
            {"id": "cloudflare", "name": "Cloudflare", "address": "https://1.1.1.1/dns-query", "builtin": True},
            {"id": "p_1", "name": "NextDNS", "address": "https://dns.nextdns.io/abc123", "builtin": False},
        ]
        sites = [
            {"host": "example.com", "enabled": True},
            {"host": "bad..host", "enabled": True},
        ]
        exported = export_preset(
            name="Campus",
            providers=providers,
            sites=sites,
            site_providers={"example.com": "p_1"},
        )
        self.assertEqual(exported["version"], 1)
        self.assertEqual(len(exported["providers"]), 1)
        self.assertEqual(len(exported["sites"]), 1)
        self.assertNotIn("token", json.dumps(exported))

        parsed = parse_preset(json.dumps(exported))
        self.assertEqual(parsed["name"], "Campus")
        self.assertEqual(parsed["providers"][0]["name"], "NextDNS")
        self.assertEqual(parsed["sites"][0]["provider_address"], "https://dns.nextdns.io/abc123")
        self.assertEqual(parsed["skipped"], [])

        with self.assertRaises(ValueError):
            parse_preset('{"version":99,"providers":[],"sites":[]}')
        with self.assertRaises(ValueError):
            parse_preset("not json")


if __name__ == "__main__":
    unittest.main()
