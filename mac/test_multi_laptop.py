"""Unit tests for multi-laptop pairing name, config sync, and phone refusal reasons."""

from __future__ import annotations

import json
import socket
import threading
import unittest
from collections.abc import Callable
from unittest import mock

import phone_client
import templates
from phonelane_test_helpers import PhoneLaneTestCase


def _run_socketpair_server(handler: Callable[[socket.socket], None]) -> socket.socket:
    client_sock, server_sock = socket.socketpair()

    def serve() -> None:
        with server_sock:
            handler(server_sock)

    threading.Thread(target=serve, daemon=True).start()
    return client_sock


class MultiLaptopTests(PhoneLaneTestCase):
    def test_pair_page_includes_optional_laptop_name(self) -> None:
        html_with_name = templates.render_pair_page("192.168.1.10", 8766, "Alice-MacBook")
        self.assertIn("Alice-MacBook", html_with_name)
        self.assertIn("&name=", html_with_name)

        html_without_name = templates.render_pair_page("192.168.1.10", 8766)
        self.assertIn("192.168.1.10:8766", html_without_name)
        self.assertIn("phonelane://pair?", html_without_name)

    def test_fetch_phone_status_401_raises_auth_error(self) -> None:
        def reply_401(sock: socket.socket) -> None:
            sock.recv(2048)
            body = b"Laptop removed or invalid token\n"
            sock.sendall(
                f"HTTP/1.1 401 Unauthorized\r\nContent-Length: {len(body)}\r\n\r\n".encode("ascii")
                + body
            )

        client_sock = _run_socketpair_server(reply_401)
        with (
            mock.patch("phone_client.open_pinned_tls_socket", return_value=client_sock),
            self.assertRaises(phone_client.PhoneAuthError),
        ):
            phone_client.fetch_phone_status("127.0.0.1", 8765, "revoked-tok", cert_fp="a" * 64)

    def test_push_phone_config_sends_laptop_name(self) -> None:
        received: list[str] = []

        def reply_200(sock: socket.socket) -> None:
            received.append(sock.recv(4096).decode("utf-8", errors="replace"))
            resp = b'{"ok":true}'
            sock.sendall(
                f"HTTP/1.1 200 OK\r\nContent-Length: {len(resp)}\r\n\r\n".encode("ascii") + resp
            )

        client_sock = _run_socketpair_server(reply_200)
        with (
            mock.patch("phone_client.open_pinned_tls_socket", return_value=client_sock),
            mock.patch("phone_client.get_laptop_name", return_value="FriendLaptop"),
        ):
            res = phone_client.push_phone_config(
                "127.0.0.1", 8765, "tok", "a" * 64, 300, ["poki.com"]
            )
        self.assertTrue(res["ok"])
        self.assertTrue(received)
        body = json.loads(received[0].split("\r\n\r\n", 1)[1])
        self.assertEqual(body["laptopName"], "FriendLaptop")

    def test_controller_reports_removed_and_limit_refusal_reasons(self) -> None:
        ctrl = self._make_ctrl()
        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)

        def removed_fetch(_ip: str, _port: int, _tok: str) -> dict[str, object]:
            raise phone_client.PhoneAuthError("Phone refused this laptop")

        ctrl.status_fetcher = removed_fetch
        snap_removed = ctrl.get_status_snapshot()
        self.assertEqual(snap_removed["refused_reason"], "removed")
        self.assertFalse(snap_removed["phone_status"]["ok"])
        with self.assertRaises(RuntimeError) as ctx:
            ctrl.turn_on(browser_proxy=False)
        self.assertIn("removed on phone", str(ctx.exception))

        ctrl.status_fetcher = lambda _ip, _port, _tok: {
            "routingOn": True,
            "cellularAvailable": True,
            "wifiAvailable": True,
            "limitReached": True,
            "laptopBytesToday": 524_288_000,
            "laptopLimitBytes": 524_288_000,
        }
        snap_limit = ctrl.get_status_snapshot()
        self.assertEqual(snap_limit["refused_reason"], "limit")
        self.assertEqual(snap_limit["laptop_bytes_today"], 524_288_000)

        with mock.patch("phone_client.get_laptop_name", return_value="BobBook"):
            self.assertEqual(phone_client.get_laptop_name(), "BobBook")

        html_doc = templates.render_control_page("http://127.0.0.1:8766/p#k=x", False, "csrf")
        self.assertIn("removed on the phone", html_doc)
        self.assertIn("daily mobile data limit", html_doc)


if __name__ == "__main__":
    unittest.main()
