import json
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

import socket
import threading
import time

import platform_support
import relay
import state_store
import traffic_rules


class ReviewFixTests(unittest.TestCase):
    def test_bad_settings_file_is_named_plainly(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "settings.json"
            path.write_text('{"env": {},}', encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "not valid JSON"):
                state_store.apply_claude_settings(path, "http://127.0.0.1:1")

    def test_only_real_site_names_can_be_added(self):
        for junk in ("hello", "localhost", "192.168.1.1", "co.in", "com.au"):
            self.assertFalse(traffic_rules.is_site_name(junk), junk)
        for name in ("poki.com", "bbc.co.uk", "t.co", "x.ai"):
            self.assertTrue(traffic_rules.is_site_name(name), name)

    def test_refuses_only_when_the_phone_is_away_and_wifi_is_blocked(self):
        phone = relay.RelayTarget(active=True, phone_ip="10.0.0.2", proxy_port=1, cert_fp="ab", token="t")
        for wifi_ok in (False, True):
            near, far = socket.socketpair()
            with near, far:
                seen = []
                hooks = SimpleNamespace(direct_prober=lambda h, p: (wifi_ok, ""), on_refused=seen.append)
                refused = relay._refuse_if_wifi_blocked(near, ("api.anthropic.com", 443), phone, hooks)
                self.assertEqual(refused, not wifi_ok)
                self.assertEqual(seen, [] if wifi_ok else ["api.anthropic.com"])
                if refused:
                    self.assertIn(b"could not reach your phone", far.recv(1000))

    def test_notification_passes_the_host_as_an_argument_not_as_script(self):
        with mock.patch.object(platform_support.sys, "platform", "darwin"), mock.patch.object(platform_support.subprocess, "Popen") as popen:
            platform_support.notify('x" & (do shell script "id")', is_windows=False)
            args = popen.call_args[0][0]
            self.assertEqual(args[-1], 'x" & (do shell script "id")')
            self.assertNotIn("do shell script", " ".join(args[:-1]))
            popen.reset_mock()
            platform_support.notify("hi", is_windows=True)
            popen.assert_not_called()

    def test_restore_blanks_the_proxy_before_removing_it(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "settings.json"
            path.write_text("{}", encoding="utf-8")
            backup = state_store.apply_claude_settings(path, "http://127.0.0.1:1")
            seen = []
            with mock.patch.object(state_store.time, "sleep", lambda s: seen.append(state_store.load_json_dict(path)["env"]["HTTPS_PROXY"])):
                self.assertTrue(state_store.restore_claude_settings(path, backup))
            self.assertEqual(seen, [""])
            self.assertEqual(state_store.load_json_dict(path), {})


class WatchdogRestoreAndPacingTests(unittest.TestCase):
    def test_failed_settings_restore_is_not_reported_as_restored_and_is_retried(self):
        import watchdog

        with tempfile.TemporaryDirectory() as tmp:
            state_dir = Path(tmp)
            settings = state_dir / "settings.json"
            settings.write_text("{not json", encoding="utf-8")
            state_store.save_json_dict(state_dir / "state.json", {"active": True, "settings_backup": {"had_https_proxy": False}})
            self.assertFalse(watchdog.recover_if_needed(state_dir, settings, 0))
            state = state_store.load_json_dict(state_dir / "state.json")
            self.assertIn("could not restore", state["auto_restored_msg"])
            self.assertNotIn("Settings were restored", state["auto_restored_msg"])
            self.assertTrue(watchdog._settings_restore_pending(state_dir))

    def test_unreachable_phone_is_polled_every_15_seconds(self):
        from pacing import UNREACHABLE_SECONDS, PollPacer

        ctrl = SimpleNamespace(traffic=SimpleNamespace(state={"total_bytes_today": 5}), phone_unreachable=True)
        self.assertEqual(PollPacer(ctrl).seconds(), 15.0)
        self.assertEqual(UNREACHABLE_SECONDS, 15.0)


class TunnelIdleTests(unittest.TestCase):
    def _run_tunnel(self, client_end, upstream_end):
        done = threading.Event()

        def run():
            relay._relay_bidirectional(client_end, upstream_end)
            done.set()

        threading.Thread(target=run, daemon=True).start()
        return done

    def test_silent_tunnel_is_closed_after_idle_limit(self):
        a, client_end = socket.socketpair()
        b, upstream_end = socket.socketpair()
        with mock.patch.object(relay, "TUNNEL_IDLE_SECONDS", 0.3):
            done = self._run_tunnel(client_end, upstream_end)
            self.assertTrue(done.wait(3.0), "tunnel with no data either way was not closed")
        for s in (a, b, client_end, upstream_end):
            s.close()

    def test_tunnel_with_data_moving_one_way_stays_open(self):
        a, client_end = socket.socketpair()
        b, upstream_end = socket.socketpair()
        with mock.patch.object(relay, "TUNNEL_IDLE_SECONDS", 0.3):
            done = self._run_tunnel(client_end, upstream_end)
            for _ in range(8):
                a.sendall(b"x")
                self.assertEqual(b.recv(1), b"x")
                time.sleep(0.1)
            self.assertFalse(done.is_set(), "tunnel closed while data was still flowing")
        for s in (a, b, client_end, upstream_end):
            s.close()
        done.wait(3.0)

    def test_a_failed_site_list_push_is_remembered(self):
        import controller
        outcome = [OSError("Phone /config returned HTTP 413"), None]
        def push(*args):
            result = outcome.pop(0)
            if result:
                raise result
        fake = SimpleNamespace(
            lock=mock.MagicMock(), state={}, config_pusher=push, sites_not_sent=False,
            traffic=SimpleNamespace(ticked_custom_hosts=lambda: ["poki.com"]),
            _phone_conn_fields_locked=lambda: ("10.0.0.2", 1, "ab", "t"))
        controller.PhoneLaneController.push_config_best_effort(fake)
        self.assertTrue(fake.sites_not_sent)
        controller.PhoneLaneController.push_config_best_effort(fake)
        self.assertFalse(fake.sites_not_sent)


if __name__ == "__main__":
    unittest.main()
