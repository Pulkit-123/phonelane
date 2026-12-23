import threading
import unittest
import urllib.parse
from http.server import BaseHTTPRequestHandler, HTTPServer
from types import SimpleNamespace
from unittest import mock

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
        self.assertTrue(reply["can_send"])

    def test_send_without_an_address_says_so(self):
        with self.assertRaisesRegex(RuntimeError, "cannot be sent yet"):
            bug_report.send({}, endpoint="")

    def test_issue_link_carries_exactly_the_text_on_screen(self):
        ctrl = SimpleNamespace(get_status_snapshot=lambda: {"paired": False})
        reply = phonelane.PhoneLaneHandler._handle_report_post(
            ctrl, "/api/report/preview", {"note": 'stops & "fails" #1 ?=+ me@example.com'})
        query = urllib.parse.parse_qs(urllib.parse.urlsplit(reply["issue_url"]).query)
        self.assertTrue(reply["issue_url"].startswith(bug_report.ISSUES_URL + "?"))
        self.assertEqual(query["body"], [f"```\n{reply['text']}\n```"])
        self.assertEqual(query["title"], ["PhoneLane bug report"])
        self.assertNotIn("example.com", reply["issue_url"])

    def test_a_long_report_is_cut_to_the_link_limit(self):
        url = bug_report.issue_url("\U0001F600 broken " * 800)
        self.assertLessEqual(len(url), bug_report.MAX_ISSUE_URL)
        self.assertGreater(len(url), bug_report.MAX_ISSUE_URL - 200)
        self.assertIn("cut short", urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)["body"][0])

    def test_send_posts_the_previewed_text_to_a_stub(self):
        bodies = []

        class Stub(BaseHTTPRequestHandler):
            def do_POST(self):
                bodies.append(self.rfile.read(int(self.headers["Content-Length"])).decode())
                self.send_response(201)
                self.end_headers()

            def log_message(self, *_):
                return

        server = HTTPServer(("127.0.0.1", 0), Stub)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        url = f"http://127.0.0.1:{server.server_port}/report"
        with mock.patch.object(bug_report, "ENDPOINT", url), mock.patch.dict("os.environ", {"no_proxy": "127.0.0.1"}):
            phonelane.PhoneLaneHandler._handle_report_post(None, "/api/report/send", {"text": "what I saw"})
        self.assertIn('name="report"\r\n\r\nwhat I saw\r\n--', bodies[0])


if __name__ == "__main__":
    unittest.main()
