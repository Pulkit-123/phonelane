"""PhoneLane Mac HTTP server, local relay, and process lifecycle entrypoint."""

from __future__ import annotations

import contextlib
import hmac
import json
import os
import platform
import re
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import webbrowser
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

import bug_report
import phone_client
import platform_support
import updater
from controller import DEFAULT_PORT, PhoneLaneController
from dns_store import dispatch_dns_post
from pacing import PollPacer
from phone_client import compute_pair_hmac
from relay import DEFAULT_RELAY_PORT, RelayServer
from request_fields import (
    BodyTooLargeError,
    opt_limit,
    opt_str,
    parse_proxy_port,
    req_str,
)
from state_store import (
    get_state_dir,
    is_pid_alive,
    remove_pid_file,
    wait_for_pid_exit,
    write_pid_file,
)
from state_store import read_pid_info as _read_pid_info
from templates import render_control_page, render_pair_page

LOCAL_CLIENTS = {"127.0.0.1", "::1"}
_HEX64_RE = re.compile(r"^[0-9a-fA-F]{64}$")
_is_pid_alive = is_pid_alive


def detect_lan_ip() -> str:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            sock.connect(("8.8.8.8", 80))
            return sock.getsockname()[0]
    except OSError:
        return "127.0.0.1"


def _is_phonelane_instance(port: int, expected_boot_id: str) -> bool:
    if not port or not expected_boot_id:
        return False
    req = urllib.request.Request(f"http://127.0.0.1:{port}/api/status", method="GET")
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with opener.open(req, timeout=8) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        return isinstance(data, dict) and data.get("boot_id") == expected_boot_id
    except (OSError, urllib.error.URLError, json.JSONDecodeError, ValueError):
        return False


def _request_graceful_quit(port: int, timeout: float = 1.5) -> bool:
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with opener.open(f"http://127.0.0.1:{port}/?no_qr=1", timeout=timeout) as resp:
            page = resp.read().decode("utf-8", errors="replace")
        match = re.search(r"const CSRF = ['\"]([^'\"]+)['\"]", page)
        if not match:
            return False
        payload = json.dumps({"csrf": match.group(1)}).encode("utf-8")
        quit_req = urllib.request.Request(
            f"http://127.0.0.1:{port}/api/quit", data=payload, method="POST",
            headers={"Content-Type": "application/json"},
        )
        with opener.open(quit_req, timeout=timeout) as resp:
            return 200 <= resp.status < 300
    except (OSError, urllib.error.URLError, ValueError):
        return False


def _wait_for_pid_exit(pid: int, pid_path: Path, deadline: float) -> bool:
    return wait_for_pid_exit(pid, pid_path, deadline, alive_fn=_is_pid_alive)


def stop_existing_instance(state_dir: Path, timeout: float = 30.0, *, is_windows: bool | None = None) -> bool:
    pid_path = state_dir / "phonelane.pid"
    info = _read_pid_info(pid_path)
    if info is None:
        return False
    pid, port, boot_id = info.get("pid"), info.get("port"), str(info.get("boot_id", ""))
    if not isinstance(pid, int) or pid <= 0:
        return False
    if not _is_pid_alive(pid):
        with contextlib.suppress(OSError):
            pid_path.unlink(missing_ok=True)
        return False
    if not isinstance(port, int) or not _is_phonelane_instance(port, boot_id):
        return False
    win = platform_support.IS_WINDOWS if is_windows is None else is_windows
    grace_deadline = time.monotonic() + min(timeout, 2.5)
    if win and _request_graceful_quit(port) and _wait_for_pid_exit(pid, pid_path, grace_deadline):
        return True
    if not platform_support.terminate_pid(pid):
        return False
    return _wait_for_pid_exit(pid, pid_path, time.monotonic() + timeout)


def _previous_still_running(state_dir: Path) -> bool:
    info = _read_pid_info(state_dir / "phonelane.pid") or {}
    pid, port, boot_id = info.get("pid"), info.get("port"), str(info.get("boot_id", ""))
    return isinstance(pid, int) and isinstance(port, int) and _is_pid_alive(pid) and _is_phonelane_instance(port, boot_id)


class PhoneLaneServer(ThreadingHTTPServer):
    allow_reuse_address = not platform_support.IS_WINDOWS
    request_queue_size = 128

    def __init__(self, server_address: tuple[str, int], controller: PhoneLaneController, lan_ip: str) -> None:
        self.controller = controller
        self._start_ip = lan_ip
        self.stop_event = threading.Event()
        super().__init__(server_address, PhoneLaneHandler)

    @property
    def lan_ip(self) -> str:
        """The Mac's address right now; it changes when the Mac switches network."""
        detected = detect_lan_ip()
        return self._start_ip if detected == "127.0.0.1" else detected

    def request_shutdown(self) -> None:
        self.stop_event.set()
        threading.Thread(target=self.shutdown, daemon=True).start()


class PhoneLaneHandler(BaseHTTPRequestHandler):
    server: PhoneLaneServer
    def log_message(self, *_: Any) -> None:
        return

    def _send_bytes(self, status: int, content_type: str, body: bytes, disposition: str = "") -> None:
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        if disposition:
            self.send_header("Content-Disposition", disposition)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _send_json(self, status: int, payload: dict[str, Any]) -> None:
        self._send_bytes(status, "application/json; charset=utf-8", json.dumps(payload).encode("utf-8"))

    def _read_json_body(self) -> dict[str, Any]:
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError as exc:
            raise ValueError("Invalid Content-Length") from exc
        if length < 0:
            raise ValueError("Invalid Content-Length")
        if length == 0:
            return {}
        if length > 65536:
            raise BodyTooLargeError("Request body too large")
        data = json.loads(self.rfile.read(length).decode("utf-8"))
        return data if isinstance(data, dict) else {}

    def _read_json_or_respond(self) -> dict[str, Any] | None:
        try:
            return self._read_json_body()
        except BodyTooLargeError as exc:
            self._send_json(HTTPStatus.REQUEST_ENTITY_TOO_LARGE, {"error": str(exc)})
            return None
        except (json.JSONDecodeError, UnicodeDecodeError, ValueError):
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "Invalid JSON"})
            return None

    def _is_local_allowed(self) -> bool:
        if self.client_address[0] not in LOCAL_CLIENTS:
            return False
        host = self.headers.get("Host", "")
        port = self.server.server_port
        return host in (f"127.0.0.1:{port}", f"localhost:{port}")

    def do_GET(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        if path == "/p":
            name = phone_client.get_laptop_name()
            html_doc = render_pair_page(self.server.lan_ip, self.server.server_port, name)
            self._send_bytes(HTTPStatus.OK, "text/html; charset=utf-8", html_doc.encode("utf-8"))
            return
        if path == "/phonelane.apk":
            self._handle_apk_download()
            return
        if not self._is_local_allowed():
            self._send_json(HTTPStatus.FORBIDDEN, {"error": "Localhost only"})
            return
        skip_qr = urllib.parse.parse_qs(parsed.query).get("no_qr") == ["1"]
        self._handle_local_get(path, skip_qr=skip_qr)

    def _handle_apk_download(self) -> None:
        apk_path = self.server.controller.apk_path
        if not apk_path.exists():
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "APK not built yet"})
            return
        try:
            data = apk_path.read_bytes()
        except OSError as exc:
            self._send_json(HTTPStatus.INTERNAL_SERVER_ERROR, {"error": str(exc)})
            return
        self._send_bytes(HTTPStatus.OK, "application/vnd.android.package-archive", data, 'attachment; filename="phonelane.apk"')

    def _handle_local_get(self, path: str, *, skip_qr: bool = False) -> None:
        ctrl = self.server.controller
        if path == "/":
            if not skip_qr:
                ctrl.generate_qr(self.server.lan_ip)
            pair_url = f"http://{self.server.lan_ip}:{self.server.server_port}/p#k={ctrl.token}"
            paired = bool(ctrl.state.get("phone_ip"))
            html_doc = render_control_page(pair_url, ctrl.qr_png_bytes is not None, ctrl.csrf_token, paired=paired)
            self._send_bytes(HTTPStatus.OK, "text/html; charset=utf-8", html_doc.encode("utf-8"))
        elif path == "/qr.png":
            ctrl.generate_qr(self.server.lan_ip)
            if ctrl.qr_png_bytes is None:
                self._send_json(HTTPStatus.NOT_FOUND, {"error": "QR unavailable"})
                return
            self._send_bytes(HTTPStatus.OK, "image/png", ctrl.qr_png_bytes)
        elif path == "/proxy.pac":
            pac = ctrl.build_pac().encode("utf-8")
            self._send_bytes(HTTPStatus.OK, "application/x-ns-proxy-autoconfig", pac)
        elif path == "/api/status":
            snapshot = ctrl.get_status_snapshot()
            self._send_json(HTTPStatus.OK, {**snapshot, "lan_ip": self.server.lan_ip})
        elif path == "/api/inspector":
            self._send_json(HTTPStatus.OK, {"ok": True, "entries": ctrl.inspector.snapshot(40)})
        elif path == "/api/preset/export":
            self._send_json(HTTPStatus.OK, ctrl.export_preset())
        elif path == "/api/profiles":
            self._send_json(HTTPStatus.OK, {"ok": True, "profiles": ctrl.profiles.list_profiles()})
        elif path == "/api/upstreams":
            self._send_json(HTTPStatus.OK, {"ok": True, **ctrl.upstreams.status_fields()})
        else:
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found"})

    def do_POST(self) -> None:
        path = urllib.parse.urlparse(self.path).path
        if path == "/api/paired":
            self._handle_paired_post()
            return
        if not self._is_local_allowed():
            self._send_json(HTTPStatus.FORBIDDEN, {"error": "Localhost only"})
            return
        self._handle_local_post(path)

    def _handle_paired_post(self) -> None:
        body = self._read_json_or_respond()
        if body is None:
            return
        proxy_port = parse_proxy_port(body.get("proxy_port", 8765))
        if proxy_port is None:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "Invalid proxy_port"})
            return
        cert_fp = str(body.get("cert_fp", "")).strip().lower()
        provided_hmac = str(body.get("hmac", "")).strip().lower()
        if not _HEX64_RE.match(cert_fp) or not _HEX64_RE.match(provided_hmac):
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "Missing or invalid cert_fp/hmac"})
            return
        ctrl = self.server.controller
        if not hmac.compare_digest(compute_pair_hmac(ctrl.token, cert_fp, proxy_port), provided_hmac):
            self._send_json(HTTPStatus.FORBIDDEN, {"error": "Invalid pairing signature"})
            return
        phone_ip = self.client_address[0]
        ctrl.pair_phone(phone_ip, proxy_port, cert_fp=cert_fp)
        threading.Thread(target=ctrl.watchdog_tick, daemon=True).start()
        self._send_json(HTTPStatus.OK, {"ok": True, "phone_ip": phone_ip, "proxy_port": proxy_port})

    def _handle_local_post(self, path: str) -> None:
        body = self._read_json_or_respond()
        if body is None:
            return
        csrf = str(body.get("csrf", ""))
        ctrl = self.server.controller
        if not hmac.compare_digest(ctrl.csrf_token, csrf):
            self._send_json(HTTPStatus.FORBIDDEN, {"error": "Invalid CSRF token"})
            return
        try:
            res = self._dispatch_local_post(ctrl, path, body)
            if res is None:
                self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found"})
                return
            self._send_json(HTTPStatus.OK, res)
        except (RuntimeError, ValueError, TypeError) as exc:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": str(exc)})
        except OSError as exc:
            self._send_json(HTTPStatus.INTERNAL_SERVER_ERROR, {"error": str(exc)})

    def _dispatch_local_post(self, ctrl: PhoneLaneController, path: str, body: dict[str, Any]) -> dict[str, Any] | None:
        if path.startswith("/api/dns/"):
            return dispatch_dns_post(ctrl, path, body)
        if path in ("/api/report/preview", "/api/report/send"):
            return self._handle_report_post(ctrl, path, body)
        if path == "/api/on":
            changed = ctrl.turn_on(bool(body.get("browser_proxy", False)))
            return {"ok": True, "settings_changed": changed}
        if path == "/api/off":
            ctrl.turn_off()
            return {"ok": True}
        if path == "/api/test":
            return ctrl.run_test()
        if path in ("/api/quit", "/api/restart"):
            ctrl.request_quit() if path == "/api/quit" else ctrl.request_restart()
            self.server.request_shutdown()
            return {"ok": True}
        if path == "/api/update/check":
            return ctrl.check_for_updates()
        if path == "/api/update/apply":
            res = ctrl.apply_update()
            if res.get("updated"):
                ctrl.request_restart()
                self.server.request_shutdown()
            return res
        return self._dispatch_traffic_post(ctrl, path, body)

    def _dispatch_traffic_post(self, ctrl: PhoneLaneController, path: str, body: dict[str, Any]) -> dict[str, Any] | None:
        if path == "/api/settings":
            ctrl.update_timings(body.get("restore_delay_s"), body.get("reset_time_min"))
            return {"ok": True}
        if path == "/api/hosts/add":
            raw_host = req_str(body, "host")
            exists, was_enabled = ctrl.traffic.has_custom_host(raw_host)
            host = ctrl.traffic.add_manual_host(raw_host)
            return {"ok": True, "host": host, "already_in_list": exists, "was_enabled": was_enabled}
        if path == "/api/hosts/toggle":
            ctrl.traffic.toggle_host(req_str(body, "host"), bool(body.get("enabled", True)))
            return {"ok": True}
        if path == "/api/hosts/remove":
            ctrl.remove_host_with_dns(req_str(body, "host"))
            return {"ok": True}
        if path == "/api/groups/toggle":
            ctrl.traffic.toggle_group(req_str(body, "group"), bool(body.get("enabled", True)))
            return {"ok": True}
        if path == "/api/groups/remove":
            ctrl.remove_group_with_dns(req_str(body, "group"))
            return {"ok": True}
        if path == "/api/limits":
            return self._handle_limits_post(ctrl, body)
        if path == "/api/log/clear":
            ctrl.traffic.clear_log()
            return {"ok": True}
        if path == "/api/inspector/clear":
            ctrl.inspector.clear()
            return {"ok": True}
        if path == "/api/health-check":
            return ctrl.run_health_check(opt_str(body, "host"))
        if path == "/api/preset/import":
            return ctrl.import_preset(req_str(body, "text"), preview_only=bool(body.get("preview", True)))
        if path == "/api/profiles/save":
            dns_fields = ctrl.dns.status_fields()
            rec = ctrl.profiles.save_profile(
                req_str(body, "name"),
                ssid=opt_str(body, "ssid"),
                dns_enabled=bool(dns_fields.get("dns_enabled", False)),
                mobile_enabled=bool(ctrl.state.get("active", False)),
                browser_proxy=bool(ctrl.state.get("browser_proxy", False)),
                site_providers=dict(dns_fields.get("site_providers", {})),
            )
            return {"ok": True, "profile": rec}
        if path == "/api/profiles/apply":
            return ctrl.apply_profile(req_str(body, "name"))
        if path == "/api/profiles/delete":
            return {"ok": True, "deleted": ctrl.profiles.delete_profile(req_str(body, "name"))}
        if path == "/api/upstream/add":
            rec = ctrl.upstreams.add_upstream(
                req_str(body, "name"),
                req_str(body, "scheme"),
                req_str(body, "host"),
                body.get("port"),
            )
            return {"ok": True, "upstream": rec}
        if path == "/api/upstream/remove":
            return {"ok": True, "removed": ctrl.upstreams.remove_upstream(req_str(body, "id"))}
        if path == "/api/upstream/assign":
            ctrl.upstreams.assign_site(req_str(body, "host"), opt_str(body, "id"))
            return {"ok": True}
        return None

    @staticmethod
    def _handle_report_post(ctrl: PhoneLaneController, path: str, body: dict[str, Any]) -> dict[str, Any]:
        if path == "/api/report/send":
            # Send what the person previewed, not a fresh snapshot that may have changed since.
            bug_report.send(req_str(body, "text"))
            return {"ok": True}
        report_id = opt_str(body, "id") or bug_report.new_id()
        report = bug_report.build(report_id, updater.VERSION, f"{platform.system()} {platform.release()}",
                                  req_str(body, "note"), ctrl.get_status_snapshot())
        text = bug_report.render(report)
        return {"ok": True, "report": report, "text": text, "issue_url": bug_report.issue_url(text),
                "can_send": bool(bug_report.ENDPOINT)}

    @staticmethod
    def _handle_limits_post(ctrl: PhoneLaneController, body: dict[str, Any]) -> dict[str, Any]:
        site_host = opt_str(body, "site_host")
        group = opt_str(body, "group")
        ctrl.traffic.update_limits(
            daily_limit_bytes=opt_limit(body, "daily_limit_mb", "daily_limit_bytes"),
            site_host=site_host,
            site_limit_bytes=opt_limit(body, "site_limit_mb", "site_limit_bytes", site_host is not None),
            group=group,
            group_limit_bytes=opt_limit(body, "group_limit_mb", "group_limit_bytes", group is not None),
        )
        return {"ok": True}


def _start_watchdog(ctrl: PhoneLaneController, stop_event: threading.Event) -> threading.Thread:
    def tick() -> None:
        try:
            ctrl.watchdog_tick()
        except Exception as exc:  # noqa: BLE001 - one bad tick (e.g. unreadable settings.json) must not end reconnecting
            print(f"PhoneLane check failed, will try again: {exc}", file=sys.stderr)

    def loop() -> None:
        tick()
        pacer = PollPacer(ctrl)
        while not stop_event.wait(pacer.seconds()):  # gentle on the phone's battery
            tick()

    t = threading.Thread(target=loop, daemon=True, name="phonelane-watchdog")
    t.start()
    return t


def _bind_servers(ctrl: PhoneLaneController, port: int, relay_port: int, lan_ip: str) -> tuple[PhoneLaneServer, RelayServer]:
    try:
        relay_server = RelayServer(("127.0.0.1", relay_port), ctrl.get_relay_target, ctrl.get_relay_policy_hooks())
    except OSError as exc:
        print(f"PhoneLane could not start: local port {relay_port} is already in use ({exc}). Close the app using it or set PHONELANE_RELAY_PORT.", file=sys.stderr)
        sys.exit(1)
    try:
        server = PhoneLaneServer(("0.0.0.0", port), ctrl, lan_ip)
    except OSError as exc:
        relay_server.server_close()
        print(f"PhoneLane could not start: port {port} is already in use ({exc}). Close the app using it or set PHONELANE_PORT.", file=sys.stderr)
        sys.exit(1)
    return server, relay_server


def _spawn_crash_watchdog(ctrl: PhoneLaneController) -> subprocess.Popen[bytes] | None:
    watchdog_script = Path(__file__).resolve().parent / "watchdog.py"
    if not watchdog_script.exists():
        return None
    cmd = [
        sys.executable, str(watchdog_script), "--pid", str(os.getpid()),
        "--boot-id", ctrl.boot_id, "--state-dir", str(ctrl.state_dir), "--settings", str(ctrl.settings_path),
    ]
    try:
        return subprocess.Popen(cmd, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, **platform_support.detached_popen_kwargs())
    except OSError:
        return None


def _stop_crash_watchdog(proc: subprocess.Popen[bytes] | None) -> None:
    if proc is None or proc.poll() is not None:
        return
    proc.terminate()
    try:
        proc.wait(timeout=1.0)
    except subprocess.TimeoutExpired:
        proc.kill()


def main() -> None:
    port = int(os.environ.get("PHONELANE_PORT", str(DEFAULT_PORT)))
    relay_port = int(os.environ.get("PHONELANE_RELAY_PORT", str(DEFAULT_RELAY_PORT)))
    lan_ip = detect_lan_ip()
    stop_existing_instance(get_state_dir())
    if _previous_still_running(get_state_dir()):
        print("PhoneLane is already running and did not stop. Open its control page, click Quit, then start it again.")
        return
    ctrl = PhoneLaneController(port=port, relay_port=relay_port)
    ctrl.generate_qr(lan_ip)

    server, relay_server = _bind_servers(ctrl, port, relay_port, lan_ip)
    ctrl.port = server.server_port
    ctrl.relay_port = relay_server.server_address[1]
    ctrl.lan_ip_getter = lambda: server.lan_ip
    stop_event = server.stop_event
    ctrl.on_auto_exit = server.request_shutdown
    cleanup_done = threading.Event()

    def handle_signal() -> None:
        stop_event.set()
        threading.Thread(target=server.shutdown, daemon=True).start()

    platform_support.install_shutdown_handlers(handle_signal, cleanup_done=cleanup_done)
    write_pid_file(ctrl.state_dir, server.server_port, relay_server.server_address[1], ctrl.boot_id)
    watchdog_proc = _spawn_crash_watchdog(ctrl)
    threading.Thread(target=relay_server.serve_forever, daemon=True, name="phonelane-relay").start()
    _start_watchdog(ctrl, stop_event)

    url = f"http://127.0.0.1:{server.server_port}/"
    print(f"PhoneLane is running at {url} (local relay 127.0.0.1:{ctrl.relay_port}). Leave this window open and click Quit on the control page when finished.")
    if os.environ.get("PHONELANE_NO_BROWSER") != "1":
        webbrowser.open(url)
    try:
        server.serve_forever()
    finally:
        stop_event.set()
        relay_server.shutdown()
        relay_server.server_close()
        # Also after Quit: a switch may have been started while the server was closing.
        restored = ctrl.shutdown_restore()
        server.server_close()
        remove_pid_file(ctrl.state_dir)
        if restored:
            _stop_crash_watchdog(watchdog_proc)
        else:  # the watchdog outlives us and tries once more; so does the next start
            print("PhoneLane stopped, but could not restore Claude Code's settings.json. Unlock that file, then open PhoneLane again to retry.")
        cleanup_done.set()

    if ctrl.should_restart:
        os.environ["PHONELANE_NO_BROWSER"] = "1"
        platform_support.restart_process(sys.argv)


if __name__ == "__main__":
    main()
