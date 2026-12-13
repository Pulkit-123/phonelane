"""Round 2 unit tests: bug fixes, TLS pinning, local relay, HMAC pairing, sleep/10m exit, single instance."""

from __future__ import annotations

import base64
import hashlib
import json
import socket
import ssl
import subprocess
import threading
import unittest
import urllib.request
from pathlib import Path
from unittest import mock

from phone_client import compute_pair_hmac, open_pinned_tls_socket, probe_phone_unauth
from phonelane_test_helpers import PhoneLaneTestCase
from relay import RelayServer, RelayTarget
from state_store import save_json_dict

from phonelane import (
    PhoneLaneServer,
    stop_existing_instance,
    write_pid_file,
)


def _ok_status(_ip: str, _port: int, _token: str) -> dict[str, object]:
    return {
        "routingOn": True,
        "cellularAvailable": True,
        "wifiAvailable": True,
        "cellularBytes": 7,
        "cellularConnections": 1,
    }


def _fail_status(_ip: str, _port: int, _token: str) -> dict[str, object]:
    raise OSError("unreachable")


def _make_test_cert(tmpdir: Path, cn: str) -> tuple[Path, Path, str]:
    key_path = tmpdir / f"{cn}.key"
    cert_path = tmpdir / f"{cn}.crt"
    subprocess.run(
        [
            "openssl",
            "req",
            "-x509",
            "-newkey",
            "ec",
            "-pkeyopt",
            "ec_paramgen_curve:prime256v1",
            "-keyout",
            str(key_path),
            "-out",
            str(cert_path),
            "-days",
            "1",
            "-nodes",
            "-subj",
            f"/CN={cn}",
        ],
        check=True,
        capture_output=True,
    )
    der = ssl.PEM_cert_to_DER_cert(cert_path.read_text(encoding="utf-8"))
    fp = hashlib.sha256(der).hexdigest().lower()
    return cert_path, key_path, fp


def _handle_fake_phone_conn(
    srv_ctx: ssl.SSLContext, conn: socket.socket, received_reqs: list[bytes], reply_prefix: bytes
) -> None:
    try:
        with srv_ctx.wrap_socket(conn, server_side=True) as s:
            req = s.recv(4096)
            if not req:
                return
            received_reqs.append(req)
            if req.startswith(b"CONNECT "):
                s.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
                data = s.recv(1024)
                if data:
                    s.sendall(reply_prefix + data)
    except OSError:
        return


def _start_fake_tls_phone(
    cert_path: Path, key_path: Path, received_reqs: list[bytes], reply_prefix: bytes = b"phone:"
) -> tuple[socket.socket, int]:
    srv_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    srv_ctx.load_cert_chain(str(cert_path), str(key_path))
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.bind(("127.0.0.1", 0))
    srv.listen(5)

    def serve() -> None:
        while True:
            try:
                conn, _ = srv.accept()
            except OSError:
                break
            threading.Thread(
                target=_handle_fake_phone_conn,
                args=(srv_ctx, conn, received_reqs, reply_prefix),
                daemon=True,
            ).start()

    threading.Thread(target=serve, daemon=True).start()
    return srv, srv.getsockname()[1]


def _start_echo_server(prefix: bytes) -> tuple[socket.socket, int]:
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.bind(("127.0.0.1", 0))
    srv.listen(4)

    def serve() -> None:
        while True:
            try:
                conn, _ = srv.accept()
            except OSError:
                break
            with conn:
                data = conn.recv(1024)
                conn.sendall(prefix + data)

    threading.Thread(target=serve, daemon=True).start()
    return srv, srv.getsockname()[1]


class Round2Tests(PhoneLaneTestCase):
    default_status_fetcher = staticmethod(_ok_status)

    def test_bugfix_midflight_watchdog_does_not_reapply_after_off_or_quit(self) -> None:
        save_json_dict(self.settings_path, {"env": {"HTTPS_PROXY": "http://orig:1"}})
        ctrl = self._make_ctrl()
        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)

        def racing_fetch(ip: str, port: int, tok: str) -> dict[str, object]:
            ctrl.turn_off()
            return _ok_status(ip, port, tok)

        ctrl.status_fetcher = racing_fetch
        ctrl.watchdog_tick(now=100.0)
        self.assertFalse(ctrl.state["active"])
        self.assertFalse(ctrl.state["wanted_on"])
        restored = json.loads(self.settings_path.read_text(encoding="utf-8"))
        self.assertEqual(restored["env"]["HTTPS_PROXY"], "http://orig:1")

    def test_bugfix_turn_on_while_active_preserves_original_backup(self) -> None:
        save_json_dict(self.settings_path, {"env": {"HTTPS_PROXY": "http://corp:3128"}})
        ctrl = self._make_ctrl()
        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)
        ctrl.turn_on(browser_proxy=False)
        ctrl.turn_on(browser_proxy=False)
        ctrl.turn_off()
        restored = json.loads(self.settings_path.read_text(encoding="utf-8"))
        self.assertEqual(restored["env"]["HTTPS_PROXY"], "http://corp:3128")

    def test_first_pairing_uses_fragment_hmac_and_auto_switches_on(self) -> None:
        ctrl = self._make_ctrl()
        server = PhoneLaneServer(("127.0.0.1", 0), ctrl, "192.168.1.10")
        port = server.server_port
        ctrl.port = port
        t = threading.Thread(target=server.serve_forever, daemon=True)
        t.start()
        try:
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
            with opener.open(f"http://127.0.0.1:{port}/", timeout=3) as resp:
                control_html = resp.read().decode("utf-8")
            self.assertIn(f"/p#k={ctrl.token}", control_html)

            with opener.open(f"http://127.0.0.1:{port}/p", timeout=3) as resp:
                pair_html = resp.read().decode("utf-8")
            self.assertNotIn(ctrl.token, pair_html)
            self.assertIn("location.hash", pair_html)

            fp = "c" * 64
            sig = compute_pair_hmac(ctrl.token, fp, 8765)
            req = urllib.request.Request(
                f"http://127.0.0.1:{port}/api/paired",
                data=json.dumps({"proxy_port": 8765, "cert_fp": fp, "hmac": sig}).encode("utf-8"),
                method="POST",
                headers={"Content-Type": "application/json"},
            )
            with opener.open(req, timeout=3) as resp:
                self.assertEqual(resp.status, 200)
            # Wait briefly for background auto-on tick
            for _ in range(20):
                if ctrl.state.get("active"):
                    break
                threading.Event().wait(0.05)
            self.assertTrue(ctrl.state["active"])
        finally:
            server.shutdown()
            server.server_close()
            t.join(timeout=2)

    def test_startup_auto_on_unless_last_action_was_off(self) -> None:
        ctrl = self._make_ctrl()
        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="d" * 64)
        ctrl.turn_on(browser_proxy=False)
        ctrl.shutdown_restore()

        restarted = self._make_ctrl()
        self.assertTrue(restarted.state["wanted_on"])
        restarted.watchdog_tick(now=100.0)
        self.assertTrue(restarted.state["active"])

        restarted.turn_off()
        after_off = self._make_ctrl()
        self.assertFalse(after_off.state["wanted_on"])
        after_off.watchdog_tick(now=200.0)
        self.assertFalse(after_off.state["active"])

    def test_ten_minute_unreachable_exit_and_sleep_wake_exit(self) -> None:
        clock = [1000.0]
        exited: list[bool] = []
        ctrl = self._make_ctrl(clock_box=clock, on_exit=exited)
        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="e" * 64)
        ctrl.turn_on(browser_proxy=False)

        ctrl.status_fetcher = _fail_status
        clock[0] = 1065.0
        ctrl.watchdog_tick()
        self.assertFalse(ctrl.state["active"])
        self.assertTrue(ctrl.state["wanted_on"])
        self.assertFalse(ctrl.should_quit)

        clock[0] = 1100.0
        ctrl.watchdog_tick()
        clock[0] = 1601.0
        ctrl.watchdog_tick()
        self.assertTrue(ctrl.should_quit)
        self.assertTrue(exited)
        self.assertIn("10 minutes", ctrl.state["auto_restored_msg"])

        # Sleep/wake >= 10 minutes between ticks counts as 10 minutes without phone
        clock2 = [2000.0]
        exited2: list[bool] = []
        ctrl2 = self._make_ctrl(clock_box=clock2, on_exit=exited2)
        ctrl2.pair_phone("192.168.1.50", 8765, cert_fp="e" * 64)
        ctrl2.turn_on(browser_proxy=False)
        ctrl2.watchdog_tick()
        clock2[0] = 2605.0
        ctrl2.watchdog_tick()
        self.assertTrue(ctrl2.should_quit)
        self.assertTrue(exited2)

    def test_second_instance_stops_old_phonelane_and_ignores_unrelated(self) -> None:
        write_pid_file(self.state_dir, 8766, 8767, "boot-1")
        with (
            mock.patch("phonelane._is_pid_alive", side_effect=[True, False]),
            mock.patch("phonelane._is_phonelane_instance", return_value=True),
            mock.patch("os.kill") as mock_kill,
        ):
            self.assertTrue(stop_existing_instance(self.state_dir, timeout=0.5))
            mock_kill.assert_called_once()

        # Unrelated process holding port must NEVER be killed
        write_pid_file(self.state_dir, 8766, 8767, "boot-2")
        with (
            mock.patch("phonelane._is_pid_alive", return_value=True),
            mock.patch("phonelane._is_phonelane_instance", return_value=False),
            mock.patch("os.kill") as mock_kill,
        ):
            self.assertFalse(stop_existing_instance(self.state_dir, timeout=0.5))
            mock_kill.assert_not_called()

    def test_tls_pinning_refusal_of_wrong_certificate(self) -> None:
        cert_a, key_a, fp_a = _make_test_cert(self.root, "phoneA")
        _, _, fp_b = _make_test_cert(self.root, "phoneB")

        srv_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        srv_ctx.load_cert_chain(str(cert_a), str(key_a))

        tls_sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        tls_sock.bind(("127.0.0.1", 0))
        tls_sock.listen(5)
        tls_port = tls_sock.getsockname()[1]

        def serve_tls() -> None:
            while True:
                try:
                    conn, _ = tls_sock.accept()
                except OSError:
                    break
                try:
                    with srv_ctx.wrap_socket(conn, server_side=True) as s:
                        s.recv(1024)
                        s.sendall(b"HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n")
                except OSError:
                    continue

        threading.Thread(target=serve_tls, daemon=True).start()
        try:
            with open_pinned_tls_socket("127.0.0.1", tls_port, fp_a, timeout=2.0):
                pass
            self.assertTrue(probe_phone_unauth("127.0.0.1", tls_port, fp_a, timeout=2.0))
            with self.assertRaises(ssl.SSLError):
                open_pinned_tls_socket("127.0.0.1", tls_port, fp_b, timeout=2.0)
            self.assertFalse(probe_phone_unauth("127.0.0.1", tls_port, fp_b, timeout=2.0))
        finally:
            tls_sock.close()

    def test_relay_fallback_when_phone_unreachable(self) -> None:
        echo_srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        echo_srv.bind(("127.0.0.1", 0))
        echo_srv.listen(2)
        echo_port = echo_srv.getsockname()[1]

        def serve_echo() -> None:
            while True:
                try:
                    c, _ = echo_srv.accept()
                except OSError:
                    break
                with c:
                    data = c.recv(1024)
                    c.sendall(b"direct:" + data)

        threading.Thread(target=serve_echo, daemon=True).start()
        relay = RelayServer(
            ("127.0.0.1", 0),
            lambda: RelayTarget(
                active=True,
                phone_ip="127.0.0.1",
                proxy_port=1,
                cert_fp="a" * 64,
                token="tok",
            ),
        )
        relay_port = relay.server_address[1]
        threading.Thread(target=relay.serve_forever, daemon=True).start()
        try:
            with socket.create_connection(("127.0.0.1", relay_port), timeout=3.0) as cli:
                cli.sendall(f"CONNECT 127.0.0.1:{echo_port} HTTP/1.1\r\nHost: x\r\n\r\n".encode("ascii"))
                head = cli.recv(1024)
                self.assertIn(b"200 Connection Established", head)
                cli.sendall(b"hi")
                self.assertEqual(cli.recv(1024), b"direct:hi")
        finally:
            relay.shutdown()
            relay.server_close()
            echo_srv.close()

    def test_relay_does_not_fallback_after_200_sent(self) -> None:
        cert_a, key_a, fp_a = _make_test_cert(self.root, "phoneMidFail")
        received_reqs: list[bytes] = []
        phone_srv, phone_port = _start_fake_tls_phone(cert_a, key_a, received_reqs)

        direct_srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        direct_srv.bind(("127.0.0.1", 0))
        direct_srv.listen(2)
        direct_port = direct_srv.getsockname()[1]
        direct_conns: list[bool] = []

        def accept_direct() -> None:
            while True:
                try:
                    c, _ = direct_srv.accept()
                except OSError:
                    break
                direct_conns.append(True)
                c.close()

        threading.Thread(target=accept_direct, daemon=True).start()
        relay = RelayServer(
            ("127.0.0.1", 0),
            lambda: RelayTarget(
                active=True,
                phone_ip="127.0.0.1",
                proxy_port=phone_port,
                cert_fp=fp_a,
                token="tok",
            ),
        )
        threading.Thread(target=relay.serve_forever, daemon=True).start()
        try:
            with (
                mock.patch("relay._relay_bidirectional", side_effect=OSError("mid-tunnel drop")),
                socket.create_connection(
                    ("127.0.0.1", relay.server_address[1]), timeout=3.0
                ) as cli,
            ):
                cli.sendall(
                    f"CONNECT 127.0.0.1:{direct_port} HTTP/1.1\r\nHost: x\r\n\r\n".encode("ascii")
                )
                self.assertEqual(cli.recv(1024), b"HTTP/1.1 200 Connection Established\r\n\r\n")
                self.assertEqual(cli.recv(1024), b"")
            self.assertEqual(direct_conns, [])
        finally:
            relay.shutdown()
            relay.server_close()
            phone_srv.close()
            direct_srv.close()

    def test_relay_sends_auth_over_pinned_tls_and_never_on_wrong_fp(self) -> None:
        cert_a, key_a, fp_a = _make_test_cert(self.root, "phoneGood")
        _, _, fp_wrong = _make_test_cert(self.root, "phoneWrong")
        received_reqs: list[bytes] = []
        phone_srv, phone_port = _start_fake_tls_phone(cert_a, key_a, received_reqs)
        echo_srv, echo_port = _start_echo_server(b"direct:")
        target_box = [
            RelayTarget(
                active=True,
                phone_ip="127.0.0.1",
                proxy_port=phone_port,
                cert_fp=fp_a,
                token="secret-tok",
            )
        ]
        relay = RelayServer(("127.0.0.1", 0), lambda: target_box[0])
        relay_port = relay.server_address[1]
        threading.Thread(target=relay.serve_forever, daemon=True).start()
        try:
            with socket.create_connection(("127.0.0.1", relay_port), timeout=3.0) as cli:
                cli.sendall(
                    f"CONNECT 127.0.0.1:{echo_port} HTTP/1.1\r\nHost: x\r\n\r\n".encode("ascii")
                )
                self.assertIn(b"200 Connection Established", cli.recv(1024))
                cli.sendall(b"hi")
                self.assertEqual(cli.recv(1024), b"phone:hi")
            expected_b64 = (
                base64.b64encode(b"phonelane:secret-tok").decode("ascii").encode("ascii")
            )
            self.assertEqual(len(received_reqs), 1)
            self.assertIn(b"Proxy-Authorization: Basic " + expected_b64, received_reqs[0])

            received_reqs.clear()
            target_box[0] = RelayTarget(
                active=True,
                phone_ip="127.0.0.1",
                proxy_port=phone_port,
                cert_fp=fp_wrong,
                token="secret-tok",
            )
            with socket.create_connection(("127.0.0.1", relay_port), timeout=3.0) as cli:
                cli.sendall(
                    f"CONNECT 127.0.0.1:{echo_port} HTTP/1.1\r\nHost: x\r\n\r\n".encode("ascii")
                )
                self.assertIn(b"200 Connection Established", cli.recv(1024))
                cli.sendall(b"hi")
                self.assertEqual(cli.recv(1024), b"direct:hi")
            self.assertEqual(received_reqs, [])
        finally:
            relay.shutdown()
            relay.server_close()
            phone_srv.close()
            echo_srv.close()


if __name__ == "__main__":
    unittest.main()
