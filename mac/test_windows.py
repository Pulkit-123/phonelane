"""Unit tests for Windows 10/11 platform support and pure-Python QR encoder (runs on macOS)."""

from __future__ import annotations

import os
import struct
import subprocess
import threading
import unittest
import zlib
from pathlib import Path
from typing import TYPE_CHECKING, Any
from unittest import mock

if TYPE_CHECKING:
    from types import TracebackType
    from typing import Self

import phone_client
import platform_support
import qr_encode
import templates
import watchdog
import web_theme
from phonelane_test_helpers import PhoneLaneTestCase
from state_store import save_json_dict

import phonelane


class _FakeWinRegKey:
    def __init__(self, store: dict[str, tuple[int, Any]]) -> None:
        self.store = store

    def __enter__(self) -> Self:
        return self

    def __exit__(
        self,
        _exc_type: type[BaseException] | None,
        _exc_val: BaseException | None,
        _exc_tb: TracebackType | None,
    ) -> None:
        return None


class _FakeWinReg:
    HKEY_CURRENT_USER = 0x80000001
    KEY_READ = 0x20019
    KEY_SET_VALUE = 0x0002
    REG_SZ = 1

    def __init__(self, initial: dict[str, tuple[int, Any]] | None = None) -> None:
        self.store: dict[str, tuple[int, Any]] = dict(initial or {})

    def OpenKey(self, root: int, subkey: str, _res: int, _access: int) -> _FakeWinRegKey:
        if root != self.HKEY_CURRENT_USER or "Internet Settings" not in subkey:
            raise FileNotFoundError(subkey)
        return _FakeWinRegKey(self.store)

    def QueryValueEx(self, key: _FakeWinRegKey, name: str) -> tuple[Any, int]:
        if name not in key.store:
            raise FileNotFoundError(name)
        reg_type, val = key.store[name]
        return val, reg_type

    def SetValueEx(self, key: _FakeWinRegKey, name: str, _res: int, reg_type: int, val: Any) -> None:
        key.store[name] = (reg_type, val)

    def DeleteValue(self, key: _FakeWinRegKey, name: str) -> None:
        if name not in key.store:
            raise FileNotFoundError(name)
        del key.store[name]


class _FakeKernel32:
    def __init__(self, exit_code: int = 259, handle: int = 42, last_error: int = 0) -> None:
        self.exit_code = exit_code
        self.handle = handle
        self.last_error = last_error
        self.closed: list[int] = []
        self.terminated: list[tuple[int, int]] = []

    def OpenProcess(self, _access: int, _inherit: bool, _pid: int) -> int:
        return self.handle

    def GetLastError(self) -> int:
        return self.last_error

    def GetExitCodeProcess(self, _handle: int, out_ptr: Any) -> int:
        out_ptr._obj.value = self.exit_code
        return 1

    def TerminateProcess(self, handle: int, code: int) -> int:
        self.terminated.append((handle, code))
        return 1

    def CloseHandle(self, handle: int) -> int:
        self.closed.append(handle)
        return 1


def _read_format_mask(matrix: list[list[bool]]) -> int:
    coords = [
        (8, 0), (8, 1), (8, 2), (8, 3), (8, 4), (8, 5), (8, 7), (8, 8),
        (7, 8), (5, 8), (4, 8), (3, 8), (2, 8), (1, 8), (0, 8),
    ]
    fmt_bits = 0
    for r, c in coords:
        fmt_bits = (fmt_bits << 1) | int(matrix[r][c])
    unmasked_fmt = fmt_bits ^ 0x5412
    assert ((unmasked_fmt >> 13) & 0x3) == 0
    return (unmasked_fmt >> 10) & 0x7


def _read_unmasked_bits(matrix: list[list[bool]]) -> tuple[int, list[int]]:
    size = len(matrix)
    version = (size - 17) // 4
    mask_fn = qr_encode._MASK_FNS[_read_format_mask(matrix)]
    _, is_func = qr_encode._draw_function_patterns(version)
    bits = [
        int(matrix[r][c] ^ mask_fn(r, c)) for r, c in qr_encode._iter_data_coords(is_func)
    ]
    return version, bits


def _deinterleave_and_verify(cw: list[int], version: int) -> list[list[int]]:
    _, ec_len, g1_n, g1_d, g2_n, g2_d, _, _ = qr_encode._VERSION_SPECS[version]
    lengths = [g1_d] * g1_n + [g2_d] * g2_n
    blocks: list[list[int]] = [[] for _ in lengths]
    pos = 0
    for col_i in range(max(lengths)):
        for blk_i, blk_len in enumerate(lengths):
            if col_i < blk_len:
                blocks[blk_i].append(cw[pos])
                pos += 1
    expected_ecs = [qr_encode._rs_remainder(blk, ec_len) for blk in blocks]
    for ec_i in range(ec_len):
        for blk_i in range(len(blocks)):
            assert cw[pos] == expected_ecs[blk_i][ec_i]
            pos += 1
    return blocks


def _decode_qr_payload(matrix: list[list[bool]]) -> tuple[int, bytes]:
    """Verify QR format bits, RS syndromes, and decode byte-mode payload."""
    version, bits = _read_unmasked_bits(matrix)
    _, ec_len, g1_n, g1_d, g2_n, g2_d, _, _ = qr_encode._VERSION_SPECS[version]
    total_cw = g1_n * (g1_d + ec_len) + g2_n * (g2_d + ec_len)
    cw = [int("".join(str(b) for b in bits[i * 8 : (i + 1) * 8]), 2) for i in range(total_cw)]
    blocks = _deinterleave_and_verify(cw, version)

    stream_bits: list[int] = []
    for blk in blocks:
        for byte in blk:
            qr_encode._append_bits(stream_bits, byte, 8)
    assert int("".join(str(b) for b in stream_bits[:4]), 2) == 4
    cc_bits = 8 if version < 10 else 16
    length = int("".join(str(b) for b in stream_bits[4 : 4 + cc_bits]), 2)
    start = 4 + cc_bits
    payload = bytes(
        int("".join(str(b) for b in stream_bits[start + i * 8 : start + (i + 1) * 8]), 2)
        for i in range(length)
    )
    return version, payload


class WindowsSupportTests(PhoneLaneTestCase):
    def test_qr_encoder_known_patterns_and_roundtrip(self) -> None:
        for text, expected_ver in (
            ("abc", 1),
            ("http://192.168.1.42:8766/p#k=" + "a" * 32, 4),
            ("http://192.168.1.42:8766/p#k=" + "b" * 100, 8),
        ):
            matrix = qr_encode.encode_qr_matrix(text)
            size = len(matrix)
            self.assertEqual(size, 4 * expected_ver + 17)
            # Top-left 7x7 finder outer ring and inner 3x3 dark square.
            self.assertTrue(all(matrix[0][c] for c in range(7)))
            self.assertTrue(all(matrix[r][0] for r in range(7)))
            self.assertFalse(any(matrix[1][c] for c in range(1, 6)))
            self.assertTrue(all(matrix[r][c] for r in range(2, 5) for c in range(2, 5)))
            # Timing patterns on row 6 and col 6.
            for i in range(8, size - 8):
                self.assertEqual(matrix[6][i], i % 2 == 0)
                self.assertEqual(matrix[i][6], i % 2 == 0)
            # Dark module.
            self.assertTrue(matrix[size - 8][8])
            # Full ECC + payload round-trip.
            ver, decoded = _decode_qr_payload(matrix)
            self.assertEqual(ver, expected_ver)
            self.assertEqual(decoded.decode("utf-8"), text)

    def test_qr_png_bytes_and_windows_render(self) -> None:
        url = "http://192.168.1.10:8766/p#k=testtoken123"
        png = platform_support.render_qr_png(
            Path("/nonexistent/qr.swift"), url, self.state_dir / "qr.png", is_windows=True
        )
        assert png is not None
        self.assertTrue(png.startswith(b"\x89PNG\r\n\x1a\n"))
        self.assertIn(b"IHDR", png)
        self.assertIn(b"IDAT", png)
        self.assertTrue(png.endswith(b"IEND\xaeB`\x82"))
        width, height = struct.unpack(">II", png[16:24])
        self.assertEqual(width, height)
        self.assertGreater(width, 200)
        idat_len = struct.unpack(">I", png[33:37])[0]
        raw = zlib.decompress(png[41 : 41 + idat_len])
        self.assertEqual(len(raw), height * (1 + width))

    def test_windows_registry_autoproxy_apply_restore_and_notify(self) -> None:
        fake_reg = _FakeWinReg()
        notified: list[str] = []
        with mock.patch.dict(os.environ, {"PHONELANE_NO_NETWORKSETUP": "0"}):
            backup = platform_support.apply_win_autoproxy(
                "http://127.0.0.1:8766/proxy.pac",
                winreg_mod=fake_reg,
                notifier=lambda: notified.append("notify"),
            )
            self.assertEqual(fake_reg.store["AutoConfigURL"], (1, "http://127.0.0.1:8766/proxy.pac"))
            self.assertEqual(len(notified), 1)

            platform_support.restore_win_autoproxy(
                backup, winreg_mod=fake_reg, notifier=lambda: notified.append("notify")
            )
            self.assertNotIn("AutoConfigURL", fake_reg.store)
            self.assertEqual(len(notified), 2)

            # With pre-existing AutoConfigURL.
            fake_reg.store["AutoConfigURL"] = (1, "http://corp.local/wpad.dat")
            backup2 = platform_support.apply_win_autoproxy(
                "http://127.0.0.1:8766/proxy.pac",
                winreg_mod=fake_reg,
                notifier=lambda: notified.append("notify"),
            )
            self.assertEqual(fake_reg.store["AutoConfigURL"], (1, "http://127.0.0.1:8766/proxy.pac"))
            platform_support.restore_win_autoproxy(
                backup2, winreg_mod=fake_reg, notifier=lambda: notified.append("notify")
            )
            self.assertEqual(fake_reg.store["AutoConfigURL"], (1, "http://corp.local/wpad.dat"))

    def test_windows_exit_paths_restore_autoproxy(self) -> None:
        restored: list[dict[str, Any]] = []
        fake_backup = {
            "skipped": False,
            "platform": "windows",
            "had_value": False,
            "prev_url": "",
        }
        with (
            mock.patch.object(platform_support, "apply_autoproxy", return_value=fake_backup),
            mock.patch.object(platform_support, "restore_autoproxy", side_effect=restored.append),
        ):
            ctrl = self._make_ctrl()
            ctrl.pair_phone("192.168.1.50", 8765)
            ctrl.turn_on(browser_proxy=True)
            ctrl.shutdown_restore()
            self.assertEqual(len(restored), 1)

            ctrl.turn_on(browser_proxy=True)
            ctrl.request_restart()
            self.assertEqual(len(restored), 2)

            ctrl.turn_on(browser_proxy=True)
            ctrl.request_quit()
            self.assertEqual(len(restored), 3)

            # Force-killed process recovered by watchdog.py.
            save_json_dict(self.settings_path, {"theme": "dark"})
            ctrl.pair_phone("192.168.1.50", 8765)
            ctrl.turn_on(browser_proxy=True)
            recovered = watchdog.recover_if_needed(
                self.state_dir, self.settings_path, 99999, ctrl.boot_id
            )
            self.assertTrue(recovered)
            self.assertEqual(len(restored), 4)

    def test_windows_pid_liveness_terminate_detached_and_restart(self) -> None:
        with mock.patch("os.kill", side_effect=AssertionError("os.kill must not run on Windows")):
            alive_k32 = _FakeKernel32(exit_code=259, handle=10)
            self.assertTrue(platform_support.is_pid_alive(1234, is_windows=True, kernel32=alive_k32))
            self.assertEqual(alive_k32.closed, [10])

            dead_k32 = _FakeKernel32(exit_code=0, handle=11)
            self.assertFalse(platform_support.is_pid_alive(1234, is_windows=True, kernel32=dead_k32))

            denied_k32 = _FakeKernel32(handle=0, last_error=5)
            self.assertTrue(platform_support.is_pid_alive(1234, is_windows=True, kernel32=denied_k32))

            term_k32 = _FakeKernel32(handle=12)
            self.assertTrue(platform_support.terminate_pid(1234, is_windows=True, kernel32=term_k32))
            self.assertEqual(term_k32.terminated, [(12, 1)])

        kwargs = platform_support.detached_popen_kwargs(is_windows=True)
        self.assertNotIn("start_new_session", kwargs)
        self.assertTrue(kwargs["close_fds"])
        self.assertEqual(kwargs["creationflags"], 0x00000008 | 0x00000200)

        calls: list[list[str]] = []
        platform_support.restart_process(
            ["mac/phonelane.py"], is_windows=True, runner=lambda cmd, **_kw: calls.append(cmd)
        )
        self.assertEqual(len(calls), 1)
        self.assertTrue(calls[0][1].endswith("phonelane.py"))

    def test_windows_paths_gateway_and_bonjour_skip(self) -> None:
        env = {"USERPROFILE": "/tmp/winuser", "APPDATA": "/tmp/winappdata"}
        with (
            mock.patch.object(platform_support, "IS_WINDOWS", True),
            mock.patch.dict(os.environ, env),
        ):
            self.assertEqual(
                platform_support.default_settings_path(),
                Path("/tmp/winuser/.claude/settings.json"),
            )
            self.assertEqual(
                platform_support.default_state_dir(), Path("/tmp/winappdata/PhoneLane")
            )
            self.assertEqual(phone_client.discover_bonjour_phones(), [])

        sample_route = (
            "IPv4 Route Table\n"
            "===========================================================================\n"
            "Active Routes:\n"
            "Network Destination        Netmask          Gateway       Interface  Metric\n"
            "          0.0.0.0          0.0.0.0      192.168.1.1    192.168.1.10     55\n"
            "          0.0.0.0          0.0.0.0     192.168.43.1   192.168.43.20     25\n"
        )
        fake_res = mock.Mock(stdout=sample_route)
        gw = platform_support.get_default_gateway(
            is_windows=True, runner=lambda *_a, **_kw: fake_res
        )
        self.assertEqual(gw, "192.168.43.1")

    def test_phonelane_bat_launcher_present(self) -> None:
        bat = Path(__file__).resolve().parent.parent / "PhoneLane.bat"
        text = bat.read_text(encoding="utf-8")
        self.assertIn("py -3", text)
        self.assertIn("(3, 10)", text)
        self.assertIn("https://www.python.org/downloads/", text)
        self.assertIn("pause", text)

    def test_windows_restart_spawns_detached_popen(self) -> None:
        spawned: list[tuple[list[str], dict[str, Any]]] = []
        platform_support.restart_process(
            ["mac/phonelane.py"],
            is_windows=True,
            spawner=lambda cmd, **kw: spawned.append((cmd, kw)),
        )
        self.assertEqual(len(spawned), 1)
        cmd, kw = spawned[0]
        self.assertTrue(cmd[1].endswith("phonelane.py"))
        self.assertEqual(kw["stdin"], subprocess.DEVNULL)
        self.assertEqual(kw["stdout"], subprocess.DEVNULL)
        self.assertEqual(kw["stderr"], subprocess.DEVNULL)
        self.assertTrue(kw["close_fds"])
        self.assertEqual(kw["creationflags"], 0x00000008 | 0x00000200)

    def test_stop_existing_instance_graceful_quit_restores_pac(self) -> None:
        fake_reg = _FakeWinReg({"AutoConfigURL": (1, "http://corp.local/wpad.dat")})
        with (
            mock.patch.dict(os.environ, {"PHONELANE_NO_NETWORKSETUP": "0"}),
            mock.patch.object(
                platform_support,
                "apply_autoproxy",
                side_effect=lambda u, **_kw: platform_support.apply_win_autoproxy(
                    u, winreg_mod=fake_reg, notifier=lambda: None
                ),
            ),
            mock.patch.object(
                platform_support,
                "restore_autoproxy",
                side_effect=lambda b: platform_support.restore_win_autoproxy(
                    b, winreg_mod=fake_reg, notifier=lambda: None
                ),
            ),
        ):
            ctrl = self._make_ctrl()
            ctrl.pair_phone("192.168.1.50", 8765)
            ctrl.turn_on(browser_proxy=True)
            self.assertIn("proxy.pac", fake_reg.store["AutoConfigURL"][1])

            server = phonelane.PhoneLaneServer(("127.0.0.1", 0), ctrl, "127.0.0.1")
            port = server.server_port
            ctrl.port = port
            t = threading.Thread(target=server.serve_forever, daemon=True)
            t.start()
            try:
                phonelane.write_pid_file(self.state_dir, port, 8767, ctrl.boot_id)
                with (
                    mock.patch.object(
                        phonelane, "_is_pid_alive", side_effect=lambda _pid: not ctrl.should_quit
                    ),
                    mock.patch.object(
                        platform_support,
                        "terminate_pid",
                        side_effect=AssertionError("hard terminate_pid should not run"),
                    ),
                ):
                    stopped = phonelane.stop_existing_instance(
                        self.state_dir, timeout=2.0, is_windows=True
                    )
                self.assertTrue(stopped)
                self.assertTrue(ctrl.should_quit)
                self.assertEqual(fake_reg.store["AutoConfigURL"], (1, "http://corp.local/wpad.dat"))
                self.assertFalse((self.state_dir / "phonelane.pid").exists())
            finally:
                server.shutdown()
                server.server_close()
                t.join(timeout=2)

    def test_startup_restores_stale_pac_backup_before_reapply(self) -> None:
        fake_reg = _FakeWinReg({"AutoConfigURL": (1, "http://127.0.0.1:8766/proxy.pac")})
        save_json_dict(
            self.state_dir / "state.json",
            {
                "active": False,
                "phone_ip": "192.168.1.50",
                "cert_fp": "a" * 64,
                "mac_backup": {
                    "skipped": False,
                    "platform": "windows",
                    "had_value": True,
                    "prev_url": "http://corp.local/wpad.dat",
                },
            },
        )
        with (
            mock.patch.dict(os.environ, {"PHONELANE_NO_NETWORKSETUP": "0"}),
            mock.patch.object(
                platform_support,
                "restore_autoproxy",
                side_effect=lambda b: platform_support.restore_win_autoproxy(
                    b, winreg_mod=fake_reg, notifier=lambda: None
                ),
            ),
        ):
            ctrl = self._make_ctrl()
            self.assertEqual(fake_reg.store["AutoConfigURL"], (1, "http://corp.local/wpad.dat"))
            self.assertNotIn("mac_backup", ctrl.state)

    def test_qr_over_capacity_shows_clear_message_with_link(self) -> None:
        long_url = "http://192.168.1.42:8766/p#k=" + ("x" * 240)
        png = platform_support.render_qr_png(
            Path("/nonexistent/qr.swift"), long_url, self.state_dir / "qr.png", is_windows=True
        )
        self.assertIsNone(png)
        html_doc = templates.render_control_page(long_url, False, "csrf-tok")
        self.assertNotIn('src="/qr.png"', html_doc)
        self.assertIn("QR code unavailable", html_doc)
        self.assertIn(long_url, html_doc)

    def test_toggle_off_button_has_visible_border_and_bg_in_all_themes(self) -> None:
        self.assertIn("#toggleBtn.off, .off", web_theme.CONTROL_STYLE)
        self.assertIn("border: 1px solid var(--btn-off-border)", web_theme.CONTROL_STYLE)
        self.assertNotIn("--btn-off-bg: #ffffff", web_theme.THEME_CSS)
        self.assertNotIn("--btn-off-bg: #fbf6ea", web_theme.THEME_CSS)


if __name__ == "__main__":
    unittest.main()
