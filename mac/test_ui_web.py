"""Unit tests for the restyled PhoneLane web UI, contrast, wording, and flow fixes."""

from __future__ import annotations

import json
import re
import threading
import unittest
import urllib.request
from pathlib import Path

import templates
import web_theme
from phonelane_test_helpers import PhoneLaneTestCase

from phonelane import PhoneLaneServer

_ALLOWED_FONT_SIZES = {14, 16, 20, 28}
_ALLOWED_FONT_WEIGHTS = {"400", "600"}
_ALLOWED_SPACING = {0, 4, 8, 12, 16, 24, 32, 48, 64}


def _srgb_channel(val: int) -> float:
    c = val / 255.0
    return c / 12.92 if c <= 0.04045 else ((c + 0.055) / 1.055) ** 2.4


def _rel_luminance(hex_color: str) -> float:
    h = hex_color.lstrip("#")
    r, g, b = int(h[0:2], 16), int(h[2:4], 16), int(h[4:6], 16)
    return 0.2126 * _srgb_channel(r) + 0.7152 * _srgb_channel(g) + 0.0722 * _srgb_channel(b)


def _contrast_ratio(c1: str, c2: str) -> float:
    l1, l2 = _rel_luminance(c1), _rel_luminance(c2)
    hi, lo = max(l1, l2), min(l1, l2)
    return (hi + 0.05) / (lo + 0.05)


def _extract_theme_vars(block_css: str) -> dict[str, str]:
    return dict(re.findall(r"--([a-z0-9-]+):\s*(#[0-9a-fA-F]{6})", block_css))


class UiWebTests(PhoneLaneTestCase):
    def test_theme_contrast_ratios_meet_wcag(self) -> None:
        light_match = re.search(r':root\[data-theme="light"\]\s*\{([^}]+)\}', web_theme.THEME_CSS)
        sepia_match = re.search(r':root\[data-theme="sepia"\]\s*\{([^}]+)\}', web_theme.THEME_CSS)
        assert light_match and sepia_match
        themes = {
            "light": _extract_theme_vars(light_match.group(1)),
            "sepia": _extract_theme_vars(sepia_match.group(1)),
            "dark": _extract_theme_vars(web_theme._DARK_VARS),
        }
        text_pairs = [
            ("text", "bg"), ("text", "surface"), ("text", "surface-sub"),
            ("muted", "bg"), ("muted", "surface"), ("muted", "surface-sub"),
            ("accent-fg", "accent"), ("accent", "surface"), ("accent", "surface-sub"),
            ("btn-on-text", "btn-on-bg"), ("btn-sec-text", "btn-sec-bg"),
            ("btn-off-text", "btn-off-bg"), ("notice-text", "notice-bg"),
            ("state-ok-text", "state-ok-bg"), ("state-err-text", "state-err-bg"),
            ("err", "surface"),
        ]
        for name, v in themes.items():
            for fg, bg in text_pairs:
                cr = _contrast_ratio(v[fg], v[bg])
                self.assertGreaterEqual(cr, 4.5, f"{name}: {fg} ({v[fg]}) on {bg} ({v[bg]}) = {cr:.2f}")
            for bg in ("surface", "surface-sub", "input-bg"):
                cr = _contrast_ratio(v["control-border"], v[bg])
                self.assertGreaterEqual(cr, 3.0, f"{name}: control-border on {bg} = {cr:.2f}")

    def test_design_tokens_and_forbidden_wording(self) -> None:
        control_html = templates.render_control_page("http://192.168.1.10:8766/p#k=tok", True, "csrf-1")
        pair_html = templates.render_pair_page("192.168.1.10", 8766, "My-MacBook")

        for label, doc in (("control", control_html), ("pair", pair_html)):
            style_blocks = "\n".join(re.findall(r"<style>(.*?)</style>", doc, re.DOTALL))
            for size in re.findall(r"font-size:\s*(\d+)px", style_blocks):
                self.assertIn(int(size), _ALLOWED_FONT_SIZES, f"{label}: bad font-size {size}px")
            for weight in re.findall(r"font-weight:\s*(\d+)", style_blocks):
                self.assertIn(weight, _ALLOWED_FONT_WEIGHTS, f"{label}: bad font-weight {weight}")
            for prop, vals in re.findall(r"\b(margin|padding|gap)(?:-[a-z]+)?:\s*([^;}{]+)", style_blocks):
                for px in re.findall(r"(-?\d+)px", vals):
                    self.assertIn(int(px), _ALLOWED_SPACING, f"{label}: bad {prop} {px}px")
            self.assertNotIn("text-transform: uppercase", style_blocks)
            self.assertNotIn("alert(", doc)
            self.assertNotIn("·", doc)
            self.assertNotIn("Turn ON", doc)
            self.assertNotIn("Turn OFF", doc)
            self.assertNotIn("Pixel", doc)
            self.assertNotIn(".command", doc)
            self.assertNotIn(".bat", doc)

        self.assertIn(">Auto<", control_html)
        self.assertNotIn(">System<", control_html)
        self.assertIn("Nothing turned on yet", control_html)
        self.assertIn("Add a site above to send it over mobile data", control_html)
        self.assertIn("already in the list", control_html)
        self.assertIn('id="undoBar"', control_html)
        self.assertIn('id="undoRemoveBtn"', control_html)
        self.assertIn("1024", control_html)
        self.assertIn("toFixed(2)", control_html)
        self.assertIn("@media (max-width: 767px)", control_html)
        self.assertIn("input-group", control_html)
        self.assertIn("site-details", control_html)
        self.assertNotIn("<table>", control_html)

    def test_pair_page_heading_details_and_step_swap(self) -> None:
        doc = templates.render_pair_page("192.168.1.10", 8766, "Alice-Laptop")
        self.assertIn("<h1>This laptop</h1>", doc)
        details_idx = doc.index("<details")
        name_idx = doc.index("Alice-Laptop (192.168.1.10:8766)")
        self.assertGreater(name_idx, details_idx)
        self.assertIn('id="downloadBtn" class="btn primary"', doc)
        self.assertIn('id="openAppBtn" class="btn secondary"', doc)
        self.assertIn("markStepTwoPrimary()", doc)
        self.assertIn("Install PhoneLane once", doc)

    def test_control_page_unpaired_paired_labels_and_stopped_messages(self) -> None:
        unpaired = templates.render_control_page("http://127.0.0.1:8766/p#k=x", True, "c", paired=False)
        self.assertLess(unpaired.index('id="pairDetails"'), unpaired.index('id="sitesCard"'))
        self.assertIn('id="pairDetails" class="card" open', unpaired)
        self.assertIn('id="toggleBtn" class="on" type="button" disabled', unpaired)
        self.assertIn("Pair a phone first", unpaired)

        paired = templates.render_control_page("http://127.0.0.1:8766/p#k=x", True, "c", paired=True)
        self.assertLess(paired.index('id="sitesCard"'), paired.index('id="pairDetails"'))
        self.assertIn('id="toggleBtn" class="on" type="button">Start</button>', paired)

        # Every static <input> has a matching <label for="...">
        static_html = paired.split("<script>", 1)[0]
        for input_id in re.findall(r'<input[^>]*\bid="([^"]+)"', static_html):
            self.assertIn(f'for="{input_id}"', static_html, f"Missing label for #{input_id}")

        mac_doc = templates.render_control_page("http://127.0.0.1:8766/p#k=x", True, "c", is_windows=False)
        win_doc = templates.render_control_page("http://127.0.0.1:8766/p#k=x", True, "c", is_windows=True)
        for doc in (mac_doc, win_doc):
            self.assertIn("Open PhoneLane again from its folder", doc)
            self.assertNotIn("PhoneLane.command", doc)
            self.assertNotIn("PhoneLane.bat", doc)

    def test_duplicate_host_reports_already_in_list(self) -> None:
        ctrl = self._make_ctrl()
        server = PhoneLaneServer(("127.0.0.1", 0), ctrl, "127.0.0.1")
        port = server.server_port
        ctrl.port = port
        t = threading.Thread(target=server.serve_forever, daemon=True)
        t.start()
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        try:
            def add(host: str) -> dict[str, object]:
                req = urllib.request.Request(
                    f"http://127.0.0.1:{port}/api/hosts/add",
                    data=json.dumps({"csrf": ctrl.csrf_token, "host": host}).encode("utf-8"),
                    method="POST",
                    headers={"Content-Type": "application/json"},
                )
                with opener.open(req, timeout=3) as resp:
                    return json.loads(resp.read().decode("utf-8"))

            self.assertEqual(ctrl.traffic.has_custom_host("poki.com"), (False, False))
            first = add("poki.com")
            self.assertFalse(first["already_in_list"])
            self.assertEqual(ctrl.traffic.has_custom_host("poki.com"), (True, True))

            dup = add("https://poki.com/en")
            self.assertTrue(dup["already_in_list"])
            self.assertTrue(dup["was_enabled"])

            ctrl.traffic.toggle_host("poki.com", False)
            self.assertEqual(ctrl.traffic.has_custom_host("poki.com"), (True, False))
            re_enabled = add("poki.com")
            self.assertTrue(re_enabled["already_in_list"])
            self.assertFalse(re_enabled["was_enabled"])
            self.assertEqual(ctrl.traffic.has_custom_host("poki.com"), (True, True))
        finally:
            server.shutdown()
            server.server_close()
            t.join(timeout=2)

    def test_readme_uses_shared_names(self) -> None:
        readme = (Path(__file__).resolve().parent.parent / "README.md").read_text(encoding="utf-8")
        self.assertNotIn("Turn ON", readme)
        self.assertNotIn("Turn OFF", readme)
        self.assertNotIn("Send Claude over mobile data", readme)
        self.assertNotIn("(System, Light, Sepia, Dark)", readme)
        self.assertIn("(Auto, Light, Sepia, Dark)", readme)
        self.assertIn("Route laptop sites over mobile data", readme)
        self.assertIn("Send browser traffic through PhoneLane too", readme)
        self.assertIn("mobile and Wi-Fi usage", readme)


if __name__ == "__main__":
    unittest.main()
