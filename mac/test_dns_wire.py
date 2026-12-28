"""Tests for DNS wire format and the private DNS client."""

from __future__ import annotations

import http.client
import socket
import ssl
import struct
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from typing import Any
from unittest import mock

import dns_client
import dns_wire
from dns_test_helpers import (
    _EchoSocketWrapper,
    _encode_name,
    _extract_txid_qtype,
    _ip4,
    _ip6,
    _make_dns_reply,
)


class DnsWireTests(unittest.TestCase):
    def test_validate_provider_address_valid_and_refusals(self) -> None:
        for p in dns_wire.BUILTIN_PROVIDERS:
            parsed = dns_wire.validate_provider_address(p["address"])
            self.assertEqual(parsed.kind, p["kind"])
            self.assertEqual(parsed.port, 853 if p["kind"] == "dot" else 443)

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

if __name__ == "__main__":
    unittest.main()
