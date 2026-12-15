"""Round 3 unit tests: timers, relay auto-detect (poki.com), host list, data limits, campus return."""

from __future__ import annotations

import hashlib
import json
import socket
import ssl
import stat
import subprocess
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path

from event_log import EventLog
from phone_client import push_phone_config
from phonelane_test_helpers import PhoneLaneTestCase
from relay import RelayServer
from traffic_rules import (
    AUTO_PROBE_COOLDOWN_SECS,
    CAMPUS_PROBE_INTERVAL_SECS,
    normalize_host,
    parse_limit_bytes,
)

from phonelane import PhoneLaneServer


def _make_test_cert(tmpdir: Path, cn: str) -> tuple[Path, Path, str]:
    key_path = tmpdir / f"{cn}.key"
    cert_path = tmpdir / f"{cn}.crt"
    subprocess.run(
        [
            "openssl", "req", "-x509", "-newkey", "ec",
            "-pkeyopt", "ec_paramgen_curve:prime256v1",
            "-keyout", str(key_path), "-out", str(cert_path),
            "-days", "1", "-nodes", "-subj", f"/CN={cn}",
        ],
        check=True,
        capture_output=True,
    )
    der = ssl.PEM_cert_to_DER_cert(cert_path.read_text(encoding="utf-8"))
    return cert_path, key_path, hashlib.sha256(der).hexdigest().lower()


def _handle_fake_tls_request(
    sock: ssl.SSLSocket, req: str, seen_hosts: list[str], fail_connect: bool
) -> None:
    first = req.splitlines()[0] if req else ""
    if first.startswith("CONNECT "):
        seen_hosts.append(first.split(" ")[1])
        if fail_connect:
            sock.sendall(b"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n")
            return
        sock.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
        data = sock.recv(1024)
        if data:
            sock.sendall(b"phone:" + data)
    elif first.startswith("POST /config "):
        body = req.split("\r\n\r\n", 1)[1] if "\r\n\r\n" in req else "{}"
        seen_hosts.append("CONFIG:" + body)
        resp = b'{"ok":true}'
        sock.sendall(f"HTTP/1.1 200 OK\r\nContent-Length: {len(resp)}\r\n\r\n".encode("ascii") + resp)


def _handle_fake_tls_conn(
    ctx: ssl.SSLContext, conn: socket.socket, seen_hosts: list[str], fail_connect: bool
) -> None:
    try:
        with ctx.wrap_socket(conn, server_side=True) as s:
            req = s.recv(4096).decode("iso-8859-1", errors="replace")
            _handle_fake_tls_request(s, req, seen_hosts, fail_connect)
    except OSError:
        return


def _start_fake_tls_phone(
    cert_path: Path, key_path: Path, seen_hosts: list[str], fail_connect: bool = False
) -> tuple[socket.socket, int]:
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(str(cert_path), str(key_path))
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.bind(("127.0.0.1", 0))
    srv.listen(8)

    def serve() -> None:
        while True:
            try:
                c, _ = srv.accept()
            except OSError:
                break
            threading.Thread(
                target=_handle_fake_tls_conn, args=(ctx, c, seen_hosts, fail_connect), daemon=True
            ).start()

    threading.Thread(target=serve, daemon=True).start()
    return srv, srv.getsockname()[1]


def _start_echo_server(prefix: bytes) -> tuple[socket.socket, int]:
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.bind(("127.0.0.1", 0))
    srv.listen(8)

    def serve() -> None:
        while True:
            try:
                c, _ = srv.accept()
            except OSError:
                break
            with c:
                data = c.recv(1024)
                if data:
                    c.sendall(prefix + data)

    threading.Thread(target=serve, daemon=True).start()
    return srv, srv.getsockname()[1]


class Round3Tests(PhoneLaneTestCase):

    def test_site_list_is_not_resent_when_phone_already_has_it(self) -> None:
        ctrl = self._make_ctrl([100.0])
        pushed: list[list[str]] = []
        ctrl.config_pusher = lambda _ip, _port, _tok, _fp, _reset, hosts: pushed.append(list(hosts)) or {"ok": True}
        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)
        ctrl.state["wanted_on"] = True
        ctrl._handle_found_phone("192.168.1.50", 8765, 100.0, False, {"customHostCount": 0})
        self.assertEqual(pushed, [])

    def test_site_list_is_resent_on_every_check(self) -> None:
        ctrl = self._make_ctrl([100.0])
        pushed: list[list[str]] = []
        ctrl.config_pusher = lambda _ip, _port, _tok, _fp, _reset, hosts: pushed.append(list(hosts)) or {"ok": True}
        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)
        ctrl.state["wanted_on"] = True
        ctrl._handle_found_phone("192.168.1.50", 8765, 100.0, False)
        before = len(pushed)
        ctrl._handle_found_phone("192.168.1.50", 8765, 105.0, False)
        self.assertEqual(len(pushed), before + 1)

    def test_timings_validation_save_and_push_to_phone(self) -> None:
        clock = [100.0]
        ctrl = self._make_ctrl(clock)
        pushed: list[tuple[int, list[str]]] = []
        ctrl.config_pusher = lambda _ip, _port, _tok, _fp, reset_sec, hosts: (
            pushed.append((reset_sec, list(hosts))) or {"ok": True}
        )
        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)

        with self.assertRaises(ValueError):
            ctrl.update_timings(2, 10)  # too small
        with self.assertRaises(ValueError):
            ctrl.update_timings(120, 1)  # restore > reset

        ctrl.update_timings(15, 2)
        self.assertEqual(ctrl.state["restore_delay_s"], 15)
        self.assertEqual(ctrl.state["reset_time_min"], 2)
        self.assertEqual(pushed[-1], (120, []))
        self.assertEqual(stat.S_IMODE(ctrl.state_path.stat().st_mode), 0o600)

        # Verify custom timings control watchdog restore & exit
        ctrl.turn_on(browser_proxy=False)
        ctrl.status_fetcher = lambda *_a: (_ for _ in ()).throw(OSError("down"))
        clock[0] = 116.0
        ctrl.watchdog_tick()
        self.assertFalse(ctrl.state["active"])
        clock[0] = 221.0
        ctrl.watchdog_tick()
        self.assertTrue(ctrl.should_quit)

    def test_push_phone_config_over_pinned_tls(self) -> None:
        cert, key, fp = _make_test_cert(self.root, "phoneCfg")
        seen: list[str] = []
        srv, port = _start_fake_tls_phone(cert, key, seen)
        try:
            res = push_phone_config("127.0.0.1", port, "tok", fp, 300, ["poki.com"])
            self.assertTrue(res["ok"])
            self.assertTrue(any('"resetTimeoutSec": 300' in s and '"poki.com"' in s for s in seen))
        finally:
            srv.close()

    def test_pac_routes_all_when_browser_on(self) -> None:
        ctrl = self._make_ctrl()
        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)
        ctrl.turn_on(browser_proxy=False)
        self.assertIn('return "DIRECT"', ctrl.build_pac())
        self.assertNotIn("PROXY 127.0.0.1:8767", ctrl.build_pac())

        ctrl.turn_on(browser_proxy=True)
        pac = ctrl.build_pac()
        self.assertIn("PROXY 127.0.0.1:8767; DIRECT", pac)
        self.assertIn("localhost", pac)

    def test_manual_add_url_subdomains_toggle_remove_and_mode_600(self) -> None:
        ctrl = self._make_ctrl()
        self.assertEqual(normalize_host("https://poki.com/en/g/subway?x=1"), "poki.com")
        added = ctrl.traffic.add_manual_host("https://poki.com/en/g/subway?x=1")
        self.assertEqual(added, "poki.com")
        self.assertEqual(stat.S_IMODE(ctrl.state_path.stat().st_mode), 0o600)
        raw_state = ctrl.state_path.read_text(encoding="utf-8")
        self.assertNotIn("subway", raw_state)

        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)
        ctrl.turn_on(browser_proxy=True)
        self.assertTrue(ctrl.traffic.decide_route("games.poki.com").use_phone)

        ctrl.traffic.toggle_host("poki.com", False)
        dec = ctrl.traffic.decide_route("games.poki.com")
        self.assertFalse(dec.use_phone)
        self.assertEqual(dec.reason, "unticked")

        ctrl.traffic.remove_host("poki.com")
        self.assertEqual(ctrl.traffic.decide_route("poki.com").reason, "direct_unknown")

    def _connect_via_relay(self, rport: int, target: str, payload: bytes | None = None) -> bytes:
        with socket.create_connection(("127.0.0.1", rport), timeout=3.0) as cli:
            cli.sendall(f"CONNECT {target} HTTP/1.1\r\nHost: {target}\r\n\r\n".encode("ascii"))
            head = cli.recv(1024)
            if payload is not None:
                cli.sendall(payload)
                return head + cli.recv(1024)
            return head

    def test_relay_autodetect_poki_connect_blocked_and_tls_probe(self) -> None:
        cert, key, fp = _make_test_cert(self.root, "phoneRelay")
        seen_phone: list[str] = []
        phone_srv, phone_port = _start_fake_tls_phone(cert, key, seen_phone)
        echo_srv, echo_port = _start_echo_server(b"direct:")
        clock = [1000.0]
        ctrl = self._make_ctrl(clock)
        ctrl.pair_phone("127.0.0.1", phone_port, cert_fp=fp)
        ctrl.turn_on(browser_proxy=True)

        hooks = ctrl.get_relay_policy_hooks(sync_probe=True)
        hooks.direct_connector = lambda hp, to: (
            (_ for _ in ()).throw(ConnectionRefusedError("campus blocked"))
            if hp[0] == "poki.com"
            else socket.create_connection(("127.0.0.1", echo_port), timeout=to)
        )
        hooks.direct_prober = lambda h, _p: (False, "tls_error") if h == "tlsblocked.poki.org" else (True, "")

        relay = RelayServer(("127.0.0.1", 0), ctrl.get_relay_target, hooks)
        rport = relay.server_address[1]
        threading.Thread(target=relay.serve_forever, daemon=True).start()
        try:
            resp = self._connect_via_relay(rport, f"unblocked.example:{echo_port}", b"hi")
            self.assertIn(b"200 Connection Established", resp)
            self.assertIn(b"direct:hi", resp)
            self.assertEqual(ctrl.state["custom_hosts"], [])

            resp2 = self._connect_via_relay(rport, "poki.com:443", b"play")
            self.assertIn(b"phone:play", resp2)
            self.assertTrue(any(h["host"] == "poki.com" and h["enabled"] for h in ctrl.state["custom_hosts"]))
            self.assertTrue(any(e["host"] == "poki.com" for e in ctrl.state["blocked_log"]))

            resp3 = self._connect_via_relay(rport, "tlsblocked.poki.org:443")
            self.assertIn(b"200 Connection Established", resp3)
            self.assertTrue(any(h["host"] == "tlsblocked.poki.org" for h in ctrl.state["custom_hosts"]))
            self.assertFalse(ctrl.traffic.should_probe_unknown("unblocked.example"))
            clock[0] += AUTO_PROBE_COOLDOWN_SECS + 1.0
            self.assertTrue(ctrl.traffic.should_probe_unknown("unblocked.example"))

            ctrl.traffic.clear_log()
            self.assertEqual(ctrl.state["blocked_log"], [])
        finally:
            relay.shutdown()
            relay.server_close()
            phone_srv.close()
            echo_srv.close()

    def test_host_failing_both_ways_or_phone_unreachable_not_added(self) -> None:
        cert, key, fp = _make_test_cert(self.root, "phoneFailBoth")
        phone_srv, phone_port = _start_fake_tls_phone(cert, key, [], fail_connect=True)
        ctrl = self._make_ctrl()
        ctrl.pair_phone("127.0.0.1", phone_port, cert_fp=fp)
        ctrl.turn_on(browser_proxy=True)

        hooks = ctrl.get_relay_policy_hooks(sync_probe=True)
        hooks.direct_connector = lambda *_a: (_ for _ in ()).throw(TimeoutError("blocked"))
        relay = RelayServer(("127.0.0.1", 0), ctrl.get_relay_target, hooks)
        threading.Thread(target=relay.serve_forever, daemon=True).start()
        try:
            with socket.create_connection(("127.0.0.1", relay.server_address[1]), timeout=3.0) as cli:
                cli.sendall(b"CONNECT deadboth.example:443 HTTP/1.1\r\nHost: x\r\n\r\n")
                self.assertIn(b"502", cli.recv(1024))
            self.assertEqual(ctrl.state["custom_hosts"], [])

            # When inactive (Mac offline / phone off), add nothing
            ctrl.turn_off()
            with socket.create_connection(("127.0.0.1", relay.server_address[1]), timeout=3.0) as cli:
                cli.sendall(b"CONNECT poki.com:443 HTTP/1.1\r\nHost: x\r\n\r\n")
                self.assertIn(b"502", cli.recv(1024))
            self.assertEqual(ctrl.state["custom_hosts"], [])
        finally:
            relay.shutdown()
            relay.server_close()
            phone_srv.close()

    def test_data_limits_and_claude_exemption(self) -> None:
        ctrl = self._make_ctrl()
        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)
        ctrl.turn_on(browser_proxy=True)
        ctrl.traffic.add_manual_host("poki.com")
        ctrl.traffic.update_limits(daily_limit_bytes=100)

        ctrl.traffic.record_bytes("poki.com", 100)
        self.assertFalse(ctrl.traffic.decide_route("poki.com").use_phone)
        self.assertEqual(ctrl.traffic.decide_route("poki.com").reason, "limit_reached")
        # Claude is exempt from daily total limit unless user sets a per-site limit
        self.assertTrue(ctrl.traffic.decide_route("api.anthropic.com").use_phone)

        ctrl.traffic.update_limits(site_host="anthropic.com", site_limit_bytes=50)
        ctrl.traffic.record_bytes("anthropic.com", 50)
        dec = ctrl.traffic.decide_route("api.anthropic.com")
        self.assertFalse(dec.use_phone)
        self.assertEqual(dec.reason, "site_limit")
        status = ctrl.get_status_snapshot()
        self.assertTrue(status["daily_limit_reached"])

    def test_return_to_campus_hysteresis_and_network_change(self) -> None:
        clock = [1000.0]
        ctrl = self._make_ctrl(clock)
        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)
        ctrl.turn_on(browser_proxy=False)  # Claude hosts probed even with browser routing off
        ctrl.traffic.add_manual_host("poki.com")

        direct_ok = {"val": True}
        ctrl.direct_prober = lambda _h, _p: (direct_ok["val"], "" if direct_ok["val"] else "tls_error")
        net_ip = ["10.0.0.2"]
        ctrl.lan_ip_getter = lambda: net_ip[0]

        # 1st probe at start -> streak 1, still via phone
        ctrl.watchdog_tick()
        self.assertTrue(ctrl.traffic.decide_route("api.anthropic.com").use_phone)
        self.assertTrue(ctrl.traffic.decide_route("poki.com").use_phone)

        # 2nd probe after interval -> streak 2 -> campus access is back!
        clock[0] += CAMPUS_PROBE_INTERVAL_SECS + 1.0
        ctrl.watchdog_tick()
        self.assertFalse(ctrl.traffic.decide_route("api.anthropic.com").use_phone)
        self.assertEqual(ctrl.traffic.decide_route("api.anthropic.com").reason, "campus_back")
        self.assertFalse(ctrl.traffic.decide_route("poki.com").use_phone)

        # Network change triggers immediate probe; 1 failure returns immediately to phone
        direct_ok["val"] = False
        net_ip[0] = "172.20.10.2"
        ctrl.watchdog_tick()
        self.assertTrue(ctrl.traffic.decide_route("api.anthropic.com").use_phone)
        self.assertTrue(ctrl.traffic.decide_route("poki.com").use_phone)

    def test_local_http_endpoints_require_csrf(self) -> None:
        ctrl = self._make_ctrl()
        server = PhoneLaneServer(("127.0.0.1", 0), ctrl, "192.168.1.10")
        port = server.server_port
        ctrl.port = port
        t = threading.Thread(target=server.serve_forever, daemon=True)
        t.start()
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        try:
            req = urllib.request.Request(
                f"http://127.0.0.1:{port}/api/hosts/add",
                data=json.dumps({"csrf": "bad", "host": "poki.com"}).encode("utf-8"),
                method="POST",
                headers={"Content-Type": "application/json"},
            )
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                opener.open(req, timeout=3)
            self.assertEqual(ctx.exception.code, 403)
            ctx.exception.close()

            req_ok = urllib.request.Request(
                f"http://127.0.0.1:{port}/api/hosts/add",
                data=json.dumps({"csrf": ctrl.csrf_token, "host": "https://poki.com/en"}).encode("utf-8"),
                method="POST",
                headers={"Content-Type": "application/json"},
            )
            with opener.open(req_ok, timeout=3) as resp:
                self.assertEqual(resp.status, 200)
            self.assertEqual(ctrl.state["custom_hosts"][0]["host"], "poki.com")
        finally:
            server.shutdown()
            server.server_close()
            t.join(timeout=2)

    def test_relay_routes_only_claude_and_ticked_hosts_to_phone(self) -> None:
        cert, key, fp = _make_test_cert(self.root, "phoneSort")
        seen_phone: list[str] = []
        phone_srv, phone_port = _start_fake_tls_phone(cert, key, seen_phone)
        echo_srv, echo_port = _start_echo_server(b"direct:")
        ctrl = self._make_ctrl()
        ctrl.pair_phone("127.0.0.1", phone_port, cert_fp=fp)
        ctrl.turn_on(browser_proxy=True)
        ctrl.traffic.add_manual_host("poki.com")
        ctrl.traffic.add_manual_host("unticked.example")
        ctrl.traffic.toggle_host("unticked.example", False)

        hooks = ctrl.get_relay_policy_hooks(sync_probe=True)
        hooks.direct_connector = (
            lambda _hp, to: socket.create_connection(("127.0.0.1", echo_port), timeout=to)
        )
        hooks.direct_prober = lambda _h, _p: (True, "")
        relay = RelayServer(("127.0.0.1", 0), ctrl.get_relay_target, hooks)
        rport = relay.server_address[1]
        threading.Thread(target=relay.serve_forever, daemon=True).start()
        try:
            self.assertIn(b"phone:c", self._connect_via_relay(rport, "api.anthropic.com:443", b"c"))
            self.assertIn(b"phone:p", self._connect_via_relay(rport, "games.poki.com:443", b"p"))
            self.assertIn(b"direct:u", self._connect_via_relay(rport, f"unticked.example:{echo_port}", b"u"))
            self.assertIn(b"direct:n", self._connect_via_relay(rport, f"unblocked.example:{echo_port}", b"n"))
            connects = [s for s in seen_phone if not s.startswith("CONFIG:")]
            self.assertEqual(connects, ["api.anthropic.com:443", "games.poki.com:443"])
        finally:
            relay.shutdown()
            relay.server_close()
            phone_srv.close()
            echo_srv.close()

    def test_event_log_mode_600_trimming_no_secrets_and_status_tail(self) -> None:
        clock = [1000.0]
        ctrl = self._make_ctrl(clock)
        ctrl.pair_phone("192.168.1.50", 8765, cert_fp="a" * 64)
        ctrl.turn_on(browser_proxy=True)
        ctrl.traffic.record_auto_blocked("https://poki.com/en/g/subway?x=1", "refused")
        ctrl.pair_phone("172.20.10.1", 8765, cert_fp="a" * 64)
        ctrl.status_fetcher = lambda *_a: (_ for _ in ()).throw(OSError("down"))
        clock[0] = 1065.0
        ctrl.watchdog_tick()
        ctrl.turn_off()
        ctrl.request_quit()

        log_path = self.state_dir / "events.log"
        self.assertEqual(stat.S_IMODE(log_path.stat().st_mode), 0o600)
        text = log_path.read_text(encoding="utf-8")
        expected = (
            "phone found", "on", "campus blocked", "address change",
            "phone lost", "settings restored", "off", "exit",
        )
        for kind in expected:
            self.assertIn(kind, text)
        self.assertNotIn(ctrl.token, text)
        self.assertNotIn(ctrl.csrf_token, text)
        self.assertNotIn("/en/g/subway", text)

        trimmed = EventLog(self.state_dir / "trimmed.log", max_entries=5)
        for i in range(12):
            trimmed.record("on", f"item-{i}")
        self.assertEqual(len(trimmed.tail(20)), 5)
        self.assertEqual(trimmed.tail(20)[0]["detail"], "item-7")
        self.assertLessEqual(len(ctrl.get_status_snapshot()["events"]), 20)

    def test_plain_http_failing_direct_while_phone_inactive_not_added(self) -> None:
        ctrl = self._make_ctrl()
        hooks = ctrl.get_relay_policy_hooks(sync_probe=True)
        hooks.direct_connector = lambda *_a: (_ for _ in ()).throw(ConnectionRefusedError("blocked"))
        relay = RelayServer(("127.0.0.1", 0), ctrl.get_relay_target, hooks)
        threading.Thread(target=relay.serve_forever, daemon=True).start()
        try:
            with socket.create_connection(("127.0.0.1", relay.server_address[1]), timeout=3.0) as cli:
                cli.sendall(b"GET http://poki.com/ HTTP/1.1\r\nHost: poki.com\r\n\r\n")
                self.assertIn(b"502", cli.recv(1024))
            self.assertEqual(ctrl.state["custom_hosts"], [])
            self.assertEqual(ctrl.state["blocked_log"], [])
        finally:
            relay.shutdown()
            relay.server_close()

    def test_parse_limit_bytes_rejects_non_finite(self) -> None:
        for bad in ("inf", "-inf", "nan", float("inf"), float("nan")):
            with self.assertRaises(ValueError):
                parse_limit_bytes(mb_val=bad)


if __name__ == "__main__":
    unittest.main()
