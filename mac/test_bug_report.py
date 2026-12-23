import unittest
from types import SimpleNamespace

import bug_report
import phonelane


class BugReportTests(unittest.TestCase):
    def test_scrub_removes_identifying_text_and_keeps_the_description(self):
        text = ("Stops after 1.3.0 update. me@example.com 192.168.1.7:8765 fe80::1 aa:bb:cc:dd:ee:ff "
                "http://x.test/a?k=1 /Users/someone/file claude.ai +91 98765 43210 " + "a1" * 20)
        out = bug_report.scrub(text)
        for secret in ("example.com", "192.168", "fe80", "aa:bb", "x.test", "someone", "claude.ai", "98765", "a1a1"):
            self.assertNotIn(secret, out)
        self.assertIn("Stops after 1.3.0 update.", out)

    def test_report_carries_only_the_listed_fields(self):
        status = {"paired": True, "phone_ip": "10.1.1.2", "events": ["claude.ai"], "active": True,
                  "phone_status": {"ok": False, "error": "timed out to 10.1.1.2", "laptopName": "Secret-Mac"}}
        report = bug_report.build(bug_report.new_id(), "1.3.0", "macOS 15", "broken", status)
        self.assertEqual(set(report), {"schema", "id", "app", "platform", "version", "os", "note", "state"})
        self.assertNotIn("10.1.1.2", str(report))
        self.assertNotIn("Secret-Mac", str(report))
        self.assertNotIn("claude.ai", str(report))
        self.assertRegex(report["id"], r"^\d{8}-\d{6}-[a-z0-9]{4}$")

    def test_the_page_preview_builds_a_report(self):
        ctrl = SimpleNamespace(get_status_snapshot=lambda: {"paired": False})
        reply = phonelane.PhoneLaneHandler._handle_report_post(ctrl, "/api/report/preview", {"note": "broken"})
        self.assertEqual(reply["report"]["note"], "broken")
        self.assertFalse(reply["can_send"])

    def test_send_without_an_address_says_so(self):
        with self.assertRaisesRegex(RuntimeError, "cannot be sent yet"):
            bug_report.send({}, endpoint="")


if __name__ == "__main__":
    unittest.main()
