"""Unit tests for laptop Private DNS per site (wire format, DoH/DoT, routing, settings matrix)."""

from __future__ import annotations

import http.client
import json
import socket
import ssl
import struct
import threading
import unittest
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, HTTPServer
from typing import Any, ClassVar
from unittest import mock

import dns_client
import dns_wire
import templates
import watchdog
from controller import PhoneLaneController
from phonelane import PhoneLaneServer
from phonelane_test_helpers import PhoneLaneTestCase
from state_store import save_json_dict

from relay import RelayServer


def _encode_name(domain: str) -> bytes:
    out = bytearray()
    for lbl in domain.strip(".").split("."):
        b = lbl.encode("ascii")
        out.append(len(b))
        out.extend(b)
    out.append(0)
    return bytes(out)


def _make_dns_reply(
    txid: int,
    domain: str,
    qtype: int,
    answers: list[tuple[int, int, bytes]],
    *,
    flags: int = 0x8180,
    compress: bool = True,
) -> bytes:
    qname = _encode_name(domain)
    header = struct.pack("!HHHHHH", txid, flags, 1, len(answers), 0, 0)
    question = qname + struct.pack("!HH", qtype, 1)
    body = bytearray()
    for rtype, ttl, rdata in answers:
        name_wire = b"\xc0\x0c" if compress else qname
        body.extend(name_wire)
        body.extend(struct.pack("!HHIH", rtype, 1, ttl, len(rdata)))
        body.extend(rdata)
    return header + question + bytes(body)


def _ip4(addr: str) -> bytes:
    return socket.inet_pton(socket.AF_INET, addr)


def _ip6(addr: str) -> bytes:
    return socket.inet_pton(socket.AF_INET6, addr)


def _extract_txid_qtype(query: bytes) -> tuple[int, int]:
    txid = struct.unpack("!H", query[:2])[0]
    pos = 12
    while query[pos] != 0:
        pos += 1 + query[pos]
    qtype = struct.unpack("!H", query[pos + 1 : pos + 3])[0]
    return txid, qtype


class _EchoSocketWrapper:
    """Fake ssl.SSLContext returning the raw loopback socket for DoT framing tests."""

    def wrap_socket(self, sock: socket.socket, server_hostname: str = "") -> socket.socket:
        assert server_hostname
        return sock


class DnsWireTests(unittest.TestCase):
    def test_validate_provider_address_valid_and_refusals(self) -> None:
        for p in dns_wire.BUILTIN_PROVIDERS:
            parsed = dns_wire.validate_provider_address(p["address"])
            self.assertEqual(parsed.kind, "doh")
            self.assertEqual(parsed.port, 443)

        doh_custom = dns_wire.validate_provider_address("https://dns.example.com:8443/dns-query?k=1")
        self.assertEqual((doh_custom.kind, doh_custom.host, doh_custom.port), ("doh", "dns.example.com", 8443))
        self.assertEqual(doh_custom.path, "/dns-query?k=1")

        doh_v6 = dns_wire.validate_provider_address("https://[2606:4700:4700::1111]/dns-query")
        self.assertEqual(doh_v6.host, "2606:4700:4700::1111")
        self.assertEqual(doh_v6.canonical, "https://[2606:4700:4700::1111]/dns-query")

        dot_host = dns_wire.validate_provider_address("dns.quad9.net")
        self.assertEqual((dot_host.kind, dot_host.host, dot_host.port), ("dot", "dns.quad9.net", 853))
        dot_ip = dns_wire.validate_provider_address("1.1.1.1")
        self.assertEqual((dot_ip.kind, dot_ip.host, dot_ip.port), ("dot", "1.1.1.1", 853))
        dot_v6 = dns_wire.validate_provider_address("[::1]")
        self.assertEqual((dot_v6.kind, dot_v6.host, dot_v6.port), ("dot", "::1", 853))

        bad_inputs = [
            "",
            "   ",
            "1.1.1.1/dns-query",
            "dns.example.com/path",
            "http://1.1.1.1/dns-query",
            "tls://dns.quad9.net",
            "not a host!!",
            "dns.quad9.net:853",
            "https://user:pass@1.1.1.1/dns-query",
            "https:///dns-query",
            "https://1.1.1.1/dns-query#frag",
            "localhost",
        ]
        for bad in bad_inputs:
            with self.assertRaises(ValueError, msg=f"Should refuse {bad!r}") as ctx:
                dns_wire.validate_provider_address(bad)
            msg = str(ctx.exception)
            self.assertIn("https://1.1.1.1/dns-query", msg)
            self.assertIn("dns.quad9.net", msg)

    def test_validate_provider_name(self) -> None:
        self.assertEqual(dns_wire.validate_provider_name("  My DNS  "), "My DNS")
        for bad in ("", "   ", "a" * 61):
            with self.assertRaises(ValueError):
                dns_wire.validate_provider_name(bad)

    def test_build_query_and_parse_compressed_and_cname(self) -> None:
        q = dns_wire.build_dns_query("example.com", dns_wire.TYPE_A, txid=0x1234)
        self.assertEqual(struct.unpack("!HHHHHH", q[:12]), (0x1234, 0x0100, 1, 0, 0, 0))
        with self.assertRaises(ValueError):
            dns_wire.build_dns_query("example.com", 16, txid=1)

        cname_rdata = _encode_name("target.example.net")
        pkt = _make_dns_reply(
            0x1234,
            "example.com",
            dns_wire.TYPE_A,
            [(5, 600, cname_rdata), (dns_wire.TYPE_A, 120, _ip4("93.184.216.34")), (dns_wire.TYPE_A, 45, _ip4("93.184.216.35"))],
            compress=True,
        )
        addrs, ttl = dns_wire.parse_dns_response(pkt, 0x1234, dns_wire.TYPE_A)
        self.assertEqual(addrs, ["93.184.216.34", "93.184.216.35"])
        self.assertEqual(ttl, 45)

        pkt6 = _make_dns_reply(0x55, "example.com", dns_wire.TYPE_AAAA, [(dns_wire.TYPE_AAAA, 90, _ip6("2606:2800:220:1::1"))])
        addrs6, ttl6 = dns_wire.parse_dns_response(pkt6, 0x55, dns_wire.TYPE_AAAA)
        self.assertEqual(addrs6, ["2606:2800:220:1::1"])
        self.assertEqual(ttl6, 90)

        nx = _make_dns_reply(7, "nope.example", dns_wire.TYPE_A, [], flags=0x8183)
        self.assertEqual(dns_wire.parse_dns_response(nx, 7, dns_wire.TYPE_A), ([], None))

        # Nested pointer: answer 2 points to answer 1's pointer, which points to offset 12.
        qname = _encode_name("a.example")
        hdr = struct.pack("!HHHHHH", 9, 0x8180, 1, 2, 0, 0)
        qsec = qname + struct.pack("!HH", dns_wire.TYPE_A, 1)
        ans1_offset = len(hdr) + len(qsec)
        ans1 = b"\xc0\x0c" + struct.pack("!HHIH", 1, 1, 60, 4) + _ip4("1.2.3.4")
        ans2 = bytes([0xC0, ans1_offset]) + struct.pack("!HHIH", 1, 1, 60, 4) + _ip4("1.2.3.5")
        addrs_n, _ = dns_wire.parse_dns_response(hdr + qsec + ans1 + ans2, 9, dns_wire.TYPE_A)
        self.assertEqual(addrs_n, ["1.2.3.4", "1.2.3.5"])

    def test_parse_malformed_replies(self) -> None:
        valid = _make_dns_reply(1, "example.com", dns_wire.TYPE_A, [(1, 60, _ip4("1.2.3.4"))])
        bad_cases = [
            b"",
            valid[:11],
            _make_dns_reply(2, "example.com", dns_wire.TYPE_A, []),  # txid mismatch
            _make_dns_reply(1, "example.com", dns_wire.TYPE_A, [], flags=0x0100),  # QR=0
            _make_dns_reply(1, "example.com", dns_wire.TYPE_A, [], flags=0x8380),  # TC=1
            _make_dns_reply(1, "example.com", dns_wire.TYPE_A, [], flags=0x8182),  # SERVFAIL
            _make_dns_reply(1, "example.com", dns_wire.TYPE_A, [], flags=0x8185),  # REFUSED
            valid[:-1],  # truncated rdata
            _make_dns_reply(1, "example.com", dns_wire.TYPE_A, [(1, 60, b"\x01\x02\x03")]),  # short A
            _make_dns_reply(1, "example.com", dns_wire.TYPE_AAAA, [(28, 60, b"\x00" * 8)]),  # short AAAA
            # Compression pointer loop back to itself (offset 12 -> offset 12).
            struct.pack("!HHHHHH", 1, 0x8180, 1, 0, 0, 0) + b"\xc0\x0c\x00\x01\x00\x01",
            # Out-of-bounds compression pointer.
            struct.pack("!HHHHHH", 1, 0x8180, 1, 0, 0, 0) + b"\xc0\xff\x00\x01\x00\x01",
            # Invalid label type (0x40).
            struct.pack("!HHHHHH", 1, 0x8180, 1, 0, 0, 0) + b"\x40\x00\x00\x01\x00\x01",
        ]
        for pkt in bad_cases:
            with self.assertRaises(dns_wire.DnsError):
                dns_wire.parse_dns_response(pkt, 1, dns_wire.TYPE_A)

    def test_clamp_ttl_and_most_specific_provider(self) -> None:
        self.assertEqual(dns_wire.clamp_ttl(5), 30)
        self.assertEqual(dns_wire.clamp_ttl(300), 300)
        self.assertEqual(dns_wire.clamp_ttl(99999), 3600)
        providers = {p["id"]: p for p in dns_wire.BUILTIN_PROVIDERS}
        site_map = {"example.com": "cloudflare", "api.example.com": "google", "gone.org": "deleted"}
        self.assertEqual(dns_wire.find_site_provider("sub.example.com", site_map, providers)["id"], "cloudflare")
        self.assertEqual(dns_wire.find_site_provider("v2.api.example.com", site_map, providers)["id"], "google")
        if "gone.org" in site_map:
            with self.assertRaises(dns_wire.DnsError):
                dns_wire.find_site_provider("gone.org", site_map, providers)
        else:
            self.assertIsNone(dns_wire.find_site_provider("gone.org", site_map, providers))
        self.assertIsNone(dns_wire.find_site_provider("other.org", site_map, providers))


class DnsClientTests(unittest.TestCase):
    def test_default_tls_context_verifies_certs(self) -> None:
        ctx = dns_client.default_tls_context()
        self.assertTrue(ctx.check_hostname)
        self.assertEqual(ctx.verify_mode, ssl.CERT_REQUIRED)
        self.assertEqual(ctx.minimum_version, ssl.TLSVersion.TLSv1_2)

    def test_query_doh_against_local_http_server(self) -> None:
        seen: list[tuple[str, bytes]] = []
        status_box = [200]

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self) -> None:
                body = self.rfile.read(int(self.headers["Content-Length"]))
                seen.append((self.headers.get("Content-Type", ""), body))
                txid, qtype = _extract_txid_qtype(body)
                reply = _make_dns_reply(txid, "example.com", qtype, [(1, 60, _ip4("203.0.113.5"))])
                self.send_response(status_box[0])
                self.send_header("Content-Type", "application/dns-message")
                self.send_header("Content-Length", str(len(reply)))
                self.end_headers()
                self.wfile.write(reply)

            def log_message(self, *_: Any) -> None:
                return

        srv = HTTPServer(("127.0.0.1", 0), Handler)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        self.addCleanup(srv.server_close)
        self.addCleanup(srv.shutdown)
        prov = dns_wire.ParsedProvider("doh", "127.0.0.1", srv.server_port, "/dns-query", "https://127.0.0.1/dns-query")
        query = dns_wire.build_dns_query("example.com", dns_wire.TYPE_A, txid=42)

        def fake_https(host: str, port: int, timeout: float = 5.0, context: Any = None) -> http.client.HTTPConnection:
            assert context is not None and context.verify_mode == ssl.CERT_REQUIRED
            return http.client.HTTPConnection(host, port, timeout=timeout)

        with mock.patch("http.client.HTTPSConnection", side_effect=fake_https):
            raw = dns_client.query_doh(prov, query, timeout=3.0)
        self.assertEqual(seen[0], ("application/dns-message", query))
        self.assertEqual(dns_wire.parse_dns_response(raw, 42, dns_wire.TYPE_A), (["203.0.113.5"], 60))

        status_box[0] = 502
        with mock.patch("http.client.HTTPSConnection", side_effect=fake_https), self.assertRaises(dns_wire.DnsError):
            dns_client.query_doh(prov, query, timeout=3.0)

    def test_query_dot_framing_and_truncation(self) -> None:
        reply_mode = ["ok"]

        def serve_one(srv: socket.socket) -> None:
            while True:
                try:
                    conn, _ = srv.accept()
                except OSError:
                    return
                with conn:
                    hdr = conn.recv(2)
                    if len(hdr) < 2:
                        continue
                    qlen = struct.unpack("!H", hdr)[0]
                    q = conn.recv(qlen)
                    txid, qtype = _extract_txid_qtype(q)
                    reply = _make_dns_reply(txid, "example.com", qtype, [(1, 60, _ip4("203.0.113.9"))])
                    if reply_mode[0] == "ok":
                        conn.sendall(struct.pack("!H", len(reply)) + reply)
                    elif reply_mode[0] == "short_len":
                        conn.sendall(struct.pack("!H", 4) + b"abcd")
                    else:
                        conn.sendall(struct.pack("!H", len(reply)) + reply[:5])

        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.bind(("127.0.0.1", 0))
        srv.listen(4)
        port = srv.getsockname()[1]
        t = threading.Thread(target=serve_one, args=(srv,), daemon=True)
        t.start()
        self.addCleanup(srv.close)
        prov = dns_wire.ParsedProvider("dot", "127.0.0.1", port, "", "127.0.0.1")
        query = dns_wire.build_dns_query("example.com", dns_wire.TYPE_A, txid=99)

        raw = dns_client.query_dot(prov, query, timeout=3.0, ssl_context=_EchoSocketWrapper())  # type: ignore[arg-type]  # test double stands in for the real type
        self.assertEqual(dns_wire.parse_dns_response(raw, 99, dns_wire.TYPE_A), (["203.0.113.9"], 60))

        for mode in ("short_len", "truncated"):
            reply_mode[0] = mode
            with self.assertRaises(dns_wire.DnsError):
                dns_client.query_dot(prov, query, timeout=3.0, ssl_context=_EchoSocketWrapper())  # type: ignore[arg-type]  # test double stands in for the real type

    def test_resolver_cache_and_partial_family_failure(self) -> None:
        now = [100.0]
        calls: list[int] = []
        mode = ["both_ok"]

        def transport(_prov: dns_wire.ParsedProvider, q: bytes, _to: float) -> bytes:
            txid, qtype = _extract_txid_qtype(q)
            calls.append(qtype)
            if mode[0] == "fail_all":
                raise dns_wire.DnsError("down")
            if mode[0] == "fail_aaaa_empty_a":
                if qtype == dns_wire.TYPE_AAAA:
                    raise dns_wire.DnsError("servfail")
                return _make_dns_reply(txid, "example.com", qtype, [])
            if mode[0] == "fail_aaaa_ok_a":
                if qtype == dns_wire.TYPE_AAAA:
                    raise dns_wire.DnsError("servfail")
                return _make_dns_reply(txid, "example.com", qtype, [(1, 5, _ip4("203.0.113.1"))])
            if qtype == dns_wire.TYPE_A:
                return _make_dns_reply(txid, "example.com", qtype, [(1, 5, _ip4("203.0.113.1"))])
            return _make_dns_reply(txid, "example.com", qtype, [(28, 9999, _ip6("2001:db8::1"))])

        resolver = dns_client.PrivateDnsResolver(transport=transport, clock=lambda: now[0])
        prov = dns_wire.validate_provider_address("https://1.1.1.1/dns-query")
        ips = resolver.resolve("example.com", prov)
        self.assertEqual(ips, ["203.0.113.1", "2001:db8::1"])
        self.assertEqual(len(calls), 2)

        # Clamped min TTL is 30 s, so at +29 s it hits cache; at +31 s it refreshes.
        now[0] = 129.0
        self.assertEqual(resolver.resolve("example.com", prov), ips)
        self.assertEqual(len(calls), 2)
        now[0] = 131.0
        resolver.resolve("example.com", prov)
        self.assertEqual(len(calls), 4)

        resolver.clear_cache()
        mode[0] = "fail_aaaa_ok_a"
        self.assertEqual(resolver.resolve("example.com", prov), ["203.0.113.1"])

        resolver.clear_cache()
        mode[0] = "fail_aaaa_empty_a"
        with self.assertRaises(dns_wire.DnsError):
            resolver.resolve("example.com", prov)

        mode[0] = "fail_all"
        with self.assertRaises(dns_wire.DnsError):
            resolver.resolve("example.com", prov)

    def test_test_site_dns_messages(self) -> None:
        prov = dns_wire.validate_provider_address("https://1.1.1.1/dns-query")
        mode = ["ok"]

        def transport(_prov: dns_wire.ParsedProvider, q: bytes, _to: float) -> bytes:
            txid, qtype = _extract_txid_qtype(q)
            if mode[0] == "error":
                raise dns_wire.DnsError("unreachable")
            if mode[0] == "empty":
                return _make_dns_reply(txid, "example.com", qtype, [], flags=0x8183)
            return _make_dns_reply(txid, "example.com", qtype, [(1, 60, _ip4("203.0.113.7"))])

        resolver = dns_client.PrivateDnsResolver(transport=transport)
        ok_res = dns_client.test_site_dns("example.com", "Cloudflare", prov, resolver, paired=True, tls_prober=lambda *_: (True, ""))
        self.assertTrue(ok_res["ok"])
        self.assertEqual(ok_res["message"], "Looked up and connected. Try the site.")
        self.assertNotIn("unblocked", ok_res["message"].lower())

        blk_paired = dns_client.test_site_dns("example.com", "Cloudflare", prov, resolver, paired=True, tls_prober=lambda *_: (False, "tls_error"))
        self.assertEqual(blk_paired["message"], "Looked up, but the network still blocks it. Use the phone.")

        blk_unpaired = dns_client.test_site_dns("example.com", "Cloudflare", prov, resolver, paired=False, tls_prober=lambda *_: (False, "tls_error"))
        self.assertEqual(blk_unpaired["message"], "Looked up, but the network still blocks it. Private DNS alone cannot fix this one.")

        mode[0] = "error"
        err_res = dns_client.test_site_dns("example.com", "Cloudflare", prov, resolver)
        self.assertEqual(err_res["message"], "Could not reach Cloudflare. Try another.")

        mode[0] = "empty"
        empty_res = dns_client.test_site_dns("example.com", "Cloudflare", prov, resolver)
        self.assertEqual(empty_res["message"], "Cloudflare has no address for this site.")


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

    def test_relay_routing_order_and_no_system_dns_fallback(self) -> None:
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
