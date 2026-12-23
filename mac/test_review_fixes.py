import json
import tempfile
import unittest
from pathlib import Path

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


if __name__ == "__main__":
    unittest.main()
