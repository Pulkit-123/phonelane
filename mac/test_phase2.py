"""Unit and integration tests for Phase 2: network profiles and upstream proxy channels."""

from __future__ import annotations

import json
import socket
import threading
import unittest
import urllib.error
import urllib.request

from phonelane import PhoneLaneServer
from phonelane_test_helpers import PhoneLaneTestCase
from profile_store import MAX_PROFILES, ProfileManager
from upstream_store import UpstreamManager, open_upstream_tunnel, validate_upstream


def _start_http_connect_stub() -> tuple[socket.socket, int, list[str]]:
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.bind(("127.0.0.1", 0))
    srv.listen(4)
    seen: list[str] = []

    def serve() -> None:
        try:
            conn, _ = srv.accept()
        except OSError:
            return
        with conn:
            head = conn.recv(1024).decode("iso-8859-1", errors="replace")
            seen.append(head.splitlines()[0] if head else "")
            conn.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
            data = conn.recv(1024)
            if data:
                conn.sendall(b"upstream:" + data)

    threading.Thread(target=serve, daemon=True).start()
    return srv, srv.getsockname()[1], seen


def _start_socks5_stub() -> tuple[socket.socket, int, list[str]]:
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.bind(("127.0.0.1", 0))
    srv.listen(4)
    seen: list[str] = []

    def serve() -> None:
        try:
            conn, _ = srv.accept()
        except OSError:
            return
        with conn:
            greet = conn.recv(4)
            assert greet[:2] == b"\x05\x01"
            conn.sendall(b"\x05\x00")
            req = conn.recv(256)
            assert req[:4] == b"\x05\x01\x00\x03"
            dlen = req[4]
            host = req[5 : 5 + dlen].decode("ascii")
            seen.append(host)
            conn.sendall(b"\x05\x00\x00\x01\x7f\x00\x00\x01\x00\x50")
            data = conn.recv(1024)
            if data:
                conn.sendall(b"socks5:" + data)

    threading.Thread(target=serve, daemon=True).start()
    return srv, srv.getsockname()[1], seen


class Phase2Tests(PhoneLaneTestCase):
    def test_profile_manager_crud_ssid_and_cap(self) -> None:
        lock = threading.Lock()
        state: dict = {}
        ProfileManager.init_state_defaults(state)
        mgr = ProfileManager(lock, state, self.state_dir / "state.json")

        mgr.save_profile("Campus", ssid="ISB-WiFi", dns_enabled=True, site_providers={"a.com": "cloudflare"})
        mgr.save_profile("campus", ssid="ISB-5G", dns_enabled=False)  # case-insensitive overwrite
        self.assertEqual(len(mgr.list_profiles()), 1)
        matched = mgr.match_by_ssid("isb-5g")
        self.assertIsNotNone(matched)
        assert matched is not None
        self.assertEqual(matched["name"], "campus")
        self.assertFalse(matched["dns_enabled"])

        for i in range(MAX_PROFILES - 1):
            mgr.save_profile(f"P{i}")
        with self.assertRaises(ValueError):
            mgr.save_profile("Overflow")

        self.assertTrue(mgr.delete_profile("CAMPUS"))
        self.assertFalse(mgr.delete_profile("missing"))

    def test_upstream_validation_and_matching(self) -> None:
        for bad in (
            ("", "http", "127.0.0.1", 8080),
            ("Warp", "ftp", "127.0.0.1", 8080),
            ("Warp", "socks5", "bad host", 1080),
            ("Warp", "socks5", "127.0.0.1", True),
            ("Warp", "socks5", "127.0.0.1", 70000),
        ):
            with self.assertRaises(ValueError):
                validate_upstream(*bad)

        lock = threading.Lock()
        state: dict = {}
        UpstreamManager.init_state_defaults(state)
        mgr = UpstreamManager(lock, state, self.state_dir / "state.json")
        u1 = mgr.add_upstream("Parent", "http", "127.0.0.1", 8080)
        u2 = mgr.add_upstream("Specific", "socks5", "127.0.0.1", 1080)
        mgr.assign_site("example.com", u1["id"])
        mgr.assign_site("api.example.com", u2["id"])
        resolved = mgr.resolve_for_host("v1.api.example.com")
        self.assertIsNotNone(resolved)
        assert resolved is not None
        self.assertEqual(resolved["name"], "Specific")

        self.assertTrue(mgr.remove_upstream(u2["id"]))
        resolved2 = mgr.resolve_for_host("v1.api.example.com")
        self.assertIsNotNone(resolved2)
        assert resolved2 is not None
        self.assertEqual(resolved2["name"], "Parent")

    def test_http_connect_and_socks5_tunnels(self) -> None:
        hsrv, hport, hseen = _start_http_connect_stub()
        ssrv, sport, sseen = _start_socks5_stub()
        try:
            with open_upstream_tunnel(
                {"scheme": "http", "host": "127.0.0.1", "port": hport},
                "blocked.example",
                443,
                timeout=3.0,
            ) as sock:
                sock.sendall(b"ping")
                self.assertEqual(sock.recv(64), b"upstream:ping")
            self.assertEqual(hseen[0], "CONNECT blocked.example:443 HTTP/1.1")

            with open_upstream_tunnel(
                {"scheme": "socks5", "host": "127.0.0.1", "port": sport},
                "warp.example",
                443,
                timeout=3.0,
            ) as sock:
                sock.sendall(b"hi")
                self.assertEqual(sock.recv(64), b"socks5:hi")
            self.assertEqual(sseen[0], "warp.example")
        finally:
            hsrv.close()
            ssrv.close()

    def test_profile_and_upstream_api_csrf(self) -> None:
        ctrl = self._make_ctrl()
        server = PhoneLaneServer(("127.0.0.1", 0), ctrl, "127.0.0.1")
        port = server.server_port
        ctrl.port = port
        threading.Thread(target=server.serve_forever, daemon=True).start()
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

        def post_json(path: str, payload: dict) -> tuple[int, dict]:
            req = urllib.request.Request(
                f"http://127.0.0.1:{port}{path}",
                data=json.dumps(payload).encode("utf-8"),
                method="POST",
                headers={"Content-Type": "application/json"},
            )
            try:
                with opener.open(req, timeout=3) as resp:
                    return resp.status, json.loads(resp.read().decode("utf-8"))
            except urllib.error.HTTPError as err:
                return err.code, json.loads(err.read().decode("utf-8"))

        try:
            for ep in ("/api/profiles/save", "/api/profiles/apply", "/api/profiles/delete", "/api/upstream/add", "/api/upstream/assign", "/api/upstream/remove"):
                self.assertEqual(post_json(ep, {"csrf": "bad"})[0], 403)

            code, saved = post_json("/api/profiles/save", {"csrf": ctrl.csrf_token, "name": "Home", "ssid": "HomeWiFi"})
            self.assertEqual(code, 200)
            self.assertEqual(saved["profile"]["name"], "Home")

            code, added = post_json("/api/upstream/add", {"csrf": ctrl.csrf_token, "name": "WARP", "scheme": "socks5", "host": "127.0.0.1", "port": 40000})
            self.assertEqual(code, 200)
            uid = added["upstream"]["id"]
            self.assertEqual(post_json("/api/upstream/assign", {"csrf": ctrl.csrf_token, "host": "claude.ai", "id": uid})[0], 200)
            self.assertEqual(post_json("/api/upstream/remove", {"csrf": ctrl.csrf_token, "id": uid})[0], 200)
        finally:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    unittest.main()
