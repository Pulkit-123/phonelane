"""Relay stress tests, including the byte pump's TLS half-close and client reset."""

from __future__ import annotations

import hashlib
import socket
import ssl
import struct
import subprocess
import threading
import time
from pathlib import Path
from typing import Any

import phone_client
from phone_client import open_pinned_tls_socket
from phonelane_test_helpers import PhoneLaneTestCase
from relay import RelayServer, RelayTarget, _relay_bidirectional

_TIMEOUT = 5.0


def _make_cert(tmpdir: Path, cn: str = "pump") -> tuple[Path, Path, str]:
    key_path, cert_path = tmpdir / f"{cn}.key", tmpdir / f"{cn}.crt"
    subprocess.run(
        [
            "openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
            "-keyout", str(key_path), "-out", str(cert_path), "-days", "1", "-nodes", "-subj", f"/CN={cn}",
        ],
        check=True, capture_output=True, timeout=20,
    )
    der = ssl.PEM_cert_to_DER_cert(cert_path.read_text(encoding="utf-8"))
    return cert_path, key_path, hashlib.sha256(der).hexdigest().lower()


def _tcp_pair() -> tuple[socket.socket, socket.socket]:
    with socket.create_server(("127.0.0.1", 0)) as srv:
        near = socket.create_connection(srv.getsockname(), timeout=_TIMEOUT)
        far, _ = srv.accept()
    far.settimeout(_TIMEOUT)
    return near, far


class RelayPumpTests(PhoneLaneTestCase):
    def _run_pump(self, client: socket.socket, upstream: socket.socket) -> threading.Thread:
        thread = threading.Thread(target=_relay_bidirectional, args=(client, upstream), daemon=True)
        thread.start()
        self.addCleanup(thread.join, _TIMEOUT)
        for sock in (client, upstream):
            self.addCleanup(sock.close)
        return thread

    def test_tls_half_close_does_not_leak_ciphertext_to_client(self) -> None:
        cert, key, fp = _make_cert(self.root)
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(str(cert), str(key))
        phone = socket.create_server(("127.0.0.1", 0))
        phone.settimeout(_TIMEOUT)
        self.addCleanup(phone.close)

        def serve() -> None:
            conn, _ = phone.accept()
            conn.settimeout(_TIMEOUT)
            with ctx.wrap_socket(conn, server_side=True) as tls:
                tls.sendall(b"head")
                got = b""
                while len(got) < len(b"request"):
                    got += tls.recv(4096)
                # Two late replies, without reading the client's EOF first.
                for part in (b"one:" + got, b";two"):
                    time.sleep(0.2)
                    tls.sendall(part)

        server = threading.Thread(target=serve, daemon=True)
        server.start()
        self.addCleanup(server.join, _TIMEOUT)
        upstream = open_pinned_tls_socket("127.0.0.1", phone.getsockname()[1], fp, timeout=_TIMEOUT)
        # As in the relay, which reads the phone's reply before pumping. Two threads must not
        # meet on a TLS socket that has not been read yet (TLS 1.3 session tickets).
        self.assertEqual(upstream.recv(4), b"head")
        app, client = _tcp_pair()
        self.addCleanup(app.close)
        self._run_pump(client, upstream)

        app.sendall(b"request")
        app.shutdown(socket.SHUT_WR)
        data = b""
        while chunk := app.recv(4096):
            data += chunk
        self.assertEqual(data, b"one:request;two")

    def test_client_reset_ends_tunnel_when_upstream_is_silent(self) -> None:
        app, client = _tcp_pair()
        upstream, far = _tcp_pair()
        self.addCleanup(far.close)
        thread = self._run_pump(client, upstream)
        app.sendall(b"hello")
        self.assertEqual(far.recv(4096), b"hello")
        app.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
        app.close()
        thread.join(3.0)
        alive = thread.is_alive()
        far.close()
        self.assertFalse(alive, "pump still waiting on upstream after the client reset")


def _start_tls_phone(cert_path: Path, key_path: Path, mode: str = "echo") -> tuple[socket.socket, int]:
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(str(cert_path), str(key_path))
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.bind(("127.0.0.1", 0))
    srv.listen(64)

    def handle(conn: socket.socket) -> None:
        conn.settimeout(5.0)
        try:
            with ctx.wrap_socket(conn, server_side=True) as s:
                s.recv(4096)
                if mode == "drop_mid":
                    s.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\npart1")
                    return
                s.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
                if mode == "hang_after_200":
                    time.sleep(0.5)
                    return
                while data := s.recv(4096):
                    s.sendall(b"phone:" + data)
        except OSError:
            return

    def serve() -> None:
        while True:
            try:
                c, _ = srv.accept()
            except OSError:
                break
            threading.Thread(target=handle, args=(c,), daemon=True).start()

    threading.Thread(target=serve, daemon=True).start()
    return srv, srv.getsockname()[1]


def _start_echo_server(prefix: bytes = b"direct:") -> tuple[socket.socket, int]:
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.bind(("127.0.0.1", 0))
    srv.listen(64)

    def handle(conn: socket.socket) -> None:
        conn.settimeout(5.0)
        with conn:
            data = conn.recv(4096)
            if data:
                conn.sendall(prefix + data)

    def serve() -> None:
        while True:
            try:
                c, _ = srv.accept()
            except OSError:
                break
            threading.Thread(target=handle, args=(c,), daemon=True).start()

    threading.Thread(target=serve, daemon=True).start()
    return srv, srv.getsockname()[1]


def _run_concurrent_client(
    idx: int, rport: int, echo_port: int, lock: threading.Lock, errors: list[str], results: list[bytes],
) -> None:
    is_phone = idx % 2 == 0
    target = "api.anthropic.com:443" if is_phone else f"direct{idx}.example:{echo_port}"
    expected = f"{'phone' if is_phone else 'direct'}:msg-{idx}".encode("ascii")
    try:
        with socket.create_connection(("127.0.0.1", rport), timeout=5.0) as cli:
            cli.sendall(f"CONNECT {target} HTTP/1.1\r\nHost: {target}\r\n\r\n".encode("ascii"))
            head = cli.recv(1024)
            if b"200 Connection Established" not in head:
                raise AssertionError(f"bad head: {head!r}")
            cli.sendall(f"msg-{idx}".encode("ascii"))
            cli.shutdown(socket.SHUT_WR)
            got = b""
            while chunk := cli.recv(1024):
                got += chunk
        with lock:
            if got != expected:
                errors.append(f"{idx}: {got!r} != {expected!r}")
            results.append(got)
    except (OSError, AssertionError) as exc:
        with lock:
            errors.append(f"{idx}: {exc}")


class RelayStressTests(PhoneLaneTestCase):
    def _start_relay(self, provider: Any, hooks: Any = None) -> tuple[RelayServer, int]:
        relay = RelayServer(("127.0.0.1", 0), provider, hooks)
        threading.Thread(target=relay.serve_forever, daemon=True).start()
        self.addCleanup(relay.server_close)
        self.addCleanup(relay.shutdown)
        return relay, relay.server_address[1]

    def test_many_concurrent_relay_connections(self) -> None:
        cert, key, fp = _make_cert(self.root, "phoneConcurrent")
        phone_srv, phone_port = _start_tls_phone(cert, key, mode="echo")
        self.addCleanup(phone_srv.close)
        echo_srv, echo_port = _start_echo_server(b"direct:")
        self.addCleanup(echo_srv.close)
        ctrl = self._make_ctrl()
        ctrl.pair_phone("127.0.0.1", phone_port, cert_fp=fp)
        ctrl.turn_on(browser_proxy=True)
        hooks = ctrl.get_relay_policy_hooks(sync_probe=True)
        hooks.direct_connector = lambda _hp, to: socket.create_connection(("127.0.0.1", echo_port), timeout=to)
        hooks.direct_prober = lambda _h, _p: (True, "")
        _, rport = self._start_relay(ctrl.get_relay_target, hooks)
        errors: list[str] = []
        results: list[bytes] = []
        lock = threading.Lock()
        threads = [threading.Thread(target=_run_concurrent_client, args=(i, rport, echo_port, lock, errors, results), daemon=True) for i in range(40)]
        self.addCleanup(lambda: [t.join(timeout=6) for t in threads if t.is_alive()])
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=10)
        self.assertFalse(any(t.is_alive() for t in threads), "client still running")
        self.assertEqual(errors, [])
        self.assertEqual(len(results), 40)
        self.assertGreater(ctrl.state["total_bytes_today"], 0)

    def test_phone_disappears_and_client_resets_mid_transfer(self) -> None:
        cert, key, fp = _make_cert(self.root, "phoneMidDrop")
        phone_srv, phone_port = _start_tls_phone(cert, key, mode="drop_mid")
        self.addCleanup(phone_srv.close)
        ctrl = self._make_ctrl()
        ctrl.pair_phone("127.0.0.1", phone_port, cert_fp=fp)
        ctrl.turn_on(browser_proxy=True)
        _, rport = self._start_relay(ctrl.get_relay_target, ctrl.get_relay_policy_hooks(sync_probe=True))
        start = time.monotonic()
        with socket.create_connection(("127.0.0.1", rport), timeout=3.0) as cli:
            cli.sendall(b"CONNECT api.anthropic.com:443 HTTP/1.1\r\nHost: api.anthropic.com:443\r\n\r\n")
            data = b""
            while chunk := cli.recv(1024):
                data += chunk
        self.assertLess(time.monotonic() - start, 2.0)
        self.assertIn(b"200 Connection Established", data)
        self.assertIn(b"part1", data)

    def test_client_abort_mid_transfer_does_not_hang_relay(self) -> None:
        cert, key, fp = _make_cert(self.root, "phoneHang")
        phone_srv, phone_port = _start_tls_phone(cert, key, mode="hang_after_200")
        self.addCleanup(phone_srv.close)
        ctrl = self._make_ctrl()
        ctrl.pair_phone("127.0.0.1", phone_port, cert_fp=fp)
        ctrl.turn_on(browser_proxy=True)
        relay, rport = self._start_relay(ctrl.get_relay_target, ctrl.get_relay_policy_hooks(sync_probe=True))
        with socket.create_connection(("127.0.0.1", rport), timeout=3.0) as cli:
            cli.sendall(b"CONNECT api.anthropic.com:443 HTTP/1.1\r\nHost: api.anthropic.com:443\r\n\r\n")
            self.assertIn(b"200 Connection Established", cli.recv(1024))
            cli.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
        t0 = time.monotonic()
        relay.shutdown()
        self.assertLess(time.monotonic() - t0, 2.0)

    def test_garbage_and_slow_peers_do_not_crash_or_hang(self) -> None:
        _, rport = self._start_relay(lambda: RelayTarget(active=False, phone_ip="", proxy_port=8765, cert_fp="", token="tok"))
        bad_payloads = [
            b"\x00\xff\xfeGARBAGE\r\n\r\n", b"CONNECT :443 HTTP/1.1\r\n\r\n",
            b"CONNECT badhost:0 HTTP/1.1\r\n\r\n", b"CONNECT badhost:70000 HTTP/1.1\r\n\r\n",
            b"GET http://[::1/ HTTP/1.1\r\n\r\n", b"GET http://example.com:99999/ HTTP/1.1\r\n\r\n",
            b"GET http://example.com:abc/ HTTP/1.1\r\n\r\n",
            b"GET http://example.com/ HTTP/1.1\r\nX-Big: " + (b"a" * 70000) + b"\r\n\r\n",
        ]
        for payload in bad_payloads:
            with socket.create_connection(("127.0.0.1", rport), timeout=2.0) as cli:
                try:
                    cli.sendall(payload)
                    resp = cli.recv(1024)
                except (ConnectionResetError, BrokenPipeError):
                    resp = b""
                self.assertTrue(resp == b"" or b"400" in resp, f"Unexpected {resp!r} for {payload[:32]!r}")

        cli_s, srv_s = socket.socketpair()
        srv_s.settimeout(0.15)
        def trickle() -> None:
            with cli_s:
                for _ in range(6):
                    try:
                        cli_s.sendall(b"X")
                    except OSError:
                        break
                    time.sleep(0.05)
        threading.Thread(target=trickle, daemon=True).start()
        with srv_s, self.assertRaises(TimeoutError):
            phone_client.read_http_head(srv_s)

    def test_garbage_phone_http_body_limits_rejected(self) -> None:
        cli_s, srv_s = socket.socketpair()
        def send_bad() -> None:
            with cli_s:
                cli_s.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 999999999\r\n\r\n{}")
        threading.Thread(target=send_bad, daemon=True).start()
        with srv_s:
            _, headers, prefix = phone_client.read_http_head(srv_s)
            with self.assertRaises(OSError):
                phone_client._read_http_body(srv_s, headers, prefix)
