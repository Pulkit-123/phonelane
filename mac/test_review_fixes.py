import json
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace

import socket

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


if __name__ == "__main__":
    unittest.main()
