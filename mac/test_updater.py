"""Offline unit tests for PhoneLane self-updater and update HTTP endpoints."""

from __future__ import annotations

import hashlib
import io
import json
import ssl
import stat
import threading
import unittest
import urllib.error
import urllib.request
import zipfile
from pathlib import Path
from typing import Any
from unittest import mock

import updater
from phonelane_test_helpers import PhoneLaneTestCase

from phonelane import PhoneLaneServer


def _build_zip(entries: list[tuple[str, bytes, int]]) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for name, content, mode in entries:
            info = zipfile.ZipInfo(name)
            info.external_attr = (mode & 0xFFFF) << 16
            zf.writestr(info, content)
    return buf.getvalue()


def _make_fake_fetch(rel: bytes, zip_bytes: bytes) -> Any:
    def fake_fetch(req_url: str, **_kw: Any) -> bytes:
        return rel if req_url == updater.LATEST_RELEASE_URL else zip_bytes
    return fake_fetch


def _release_payload(tag: str, asset_name: str, url: str, digest: str) -> bytes:
    return json.dumps({
        "tag_name": tag,
        "html_url": f"https://github.com/Pulkit-123/phonelane/releases/tag/{tag}",
        "assets": [
            {"name": asset_name, "browser_download_url": url, "digest": digest},
        ],
    }).encode("utf-8")


class UpdaterUnitTests(PhoneLaneTestCase):

    def test_version_compare_numeric(self) -> None:
        self.assertEqual(updater.compare_versions("v1.0.0", "1.0.0"), 0)
        self.assertEqual(updater.compare_versions("1.1", "v1.1.0"), 0)
        self.assertTrue(updater.is_newer_version("v1.1.0", "1.0.0"))
        self.assertTrue(updater.is_newer_version("v1.10.0", "v1.2.0"))
        self.assertFalse(updater.is_newer_version("v1.0.9", "v1.1.0"))
        self.assertFalse(updater.is_newer_version("v1.1.0", "1.1.0"))
        with self.assertRaises(ValueError):
            updater.parse_version("v1.1.0-bad")
        with self.assertRaises(ValueError):
            updater.parse_version("")

    def test_check_for_updates_and_curl_fallback(self) -> None:
        asset = updater.expected_asset_name(is_windows=False)
        url = f"https://github.com/Pulkit-123/phonelane/releases/download/v1.2.0/{asset}"
        payload = _release_payload("v1.2.0", asset, url, "sha256:" + "a" * 64)

        info = updater.check_for_updates(
            install_dir=self.root,
            fetcher=lambda _u, **_kw: payload,
            is_windows=False,
        )
        self.assertTrue(info["update_available"])
        self.assertEqual(info["latest_version"], "1.2.0")
        self.assertEqual(info["current_version"], updater.VERSION)
        self.assertFalse(info["is_git_checkout"])

        # Simulate Python lacking CA certificates -> falls back to system curl
        ssl_err = urllib.error.URLError(ssl.SSLCertVerificationError("CERTIFICATE_VERIFY_FAILED"))
        fake_proc = mock.Mock(returncode=0, stdout=payload, stderr=b"")
        with mock.patch("urllib.request.build_opener") as mock_opener:
            mock_opener.return_value.open.side_effect = ssl_err
            got = updater.fetch_https_bytes(
                updater.LATEST_RELEASE_URL,
                curl_runner=lambda *_a, **_kw: fake_proc,
            )
        self.assertEqual(got, payload)

        with self.assertRaises(updater.UpdateError):
            updater.fetch_https_bytes("http://example.com/file.zip")

    def test_apply_update_rejects_digest_mismatch_and_missing(self) -> None:
        asset = updater.expected_asset_name(is_windows=False)
        url = f"https://github.com/Pulkit-123/phonelane/releases/download/v1.2.0/{asset}"
        zip_bytes = _build_zip([("PhoneLane/mac/updater.py", b"VERSION = '1.2.0'\n", 0o100644)])

        for bad_digest in ("", "md5:1234", "sha256:" + "0" * 64):
            rel = _release_payload("v1.2.0", asset, url, bad_digest)
            with self.assertRaises(updater.UpdateError):
                updater.apply_update(
                    install_dir=self.root, fetcher=_make_fake_fetch(rel, zip_bytes), is_windows=False
                )

    def test_apply_update_rejects_bad_zip_entries(self) -> None:
        asset = updater.expected_asset_name(is_windows=False)
        url = f"https://github.com/Pulkit-123/phonelane/releases/download/v1.2.0/{asset}"
        bad_cases = [
            ("/etc/passwd", b"x", 0o100644),
            ("PhoneLane/../evil.py", b"x", 0o100644),
            ("PhoneLane/mac/link.py", b"target", stat.S_IFLNK | 0o777),
            ("PhoneLane/build/debug.keystore", b"key", 0o100644),
            ("PhoneLane/state.json", b"{}", 0o100644),
            ("OtherRoot/mac/updater.py", b"x", 0o100644),
        ]
        for entry in bad_cases:
            zip_bytes = _build_zip([entry])
            digest = "sha256:" + hashlib.sha256(zip_bytes).hexdigest()
            rel = _release_payload("v1.2.0", asset, url, digest)
            with self.assertRaises(updater.UpdateError, msg=f"Should reject {entry[0]}"):
                updater.apply_update(
                    install_dir=self.root, fetcher=_make_fake_fetch(rel, zip_bytes), is_windows=False
                )

    def test_apply_update_rollback_on_error(self) -> None:
        install = self.root / "install"
        (install / "mac").mkdir(parents=True)
        (install / "build").mkdir(parents=True)
        (install / "mac" / "updater.py").write_bytes(b"OLD_UPDATER")
        (install / "build" / "phonelane.apk").write_bytes(b"OLD_APK")
        (install / "build" / "debug.keystore").write_bytes(b"KEEP_KEY")

        asset = updater.expected_asset_name(is_windows=False)
        url = f"https://github.com/Pulkit-123/phonelane/releases/download/v1.2.0/{asset}"
        zip_bytes = _build_zip([
            ("PhoneLane/mac/updater.py", b"NEW_UPDATER", 0o100644),
            ("PhoneLane/build/phonelane.apk", b"NEW_APK", 0o100644),
            ("PhoneLane/PhoneLane.command", b"NEW_CMD", 0o100755),
        ])
        digest = "sha256:" + hashlib.sha256(zip_bytes).hexdigest()
        rel = _release_payload("v1.2.0", asset, url, digest)
        def fake_fetch(req_url: str, **_kw: Any) -> bytes:
            return rel if req_url == updater.LATEST_RELEASE_URL else zip_bytes

        real_replace = Path.replace
        def failing_mover(src: Path, dst: Path) -> None:
            if dst.name == "phonelane.apk" and ".phonelane-stage-" in str(src):
                raise OSError("simulated disk error")
            real_replace(src, dst)

        with self.assertRaises(updater.UpdateError):
            updater.apply_update(
                install_dir=install, fetcher=fake_fetch, is_windows=False, file_mover=failing_mover
            )
        self.assertEqual((install / "mac" / "updater.py").read_bytes(), b"OLD_UPDATER")
        self.assertEqual((install / "build" / "phonelane.apk").read_bytes(), b"OLD_APK")
        self.assertFalse((install / "PhoneLane.command").exists())
        self.assertEqual((install / "build" / "debug.keystore").read_bytes(), b"KEEP_KEY")

    def test_apply_update_refuses_git_checkout(self) -> None:
        install = self.root / "repo"
        (install / ".git").mkdir(parents=True)
        with self.assertRaises(updater.UpdateError) as ctx:
            updater.apply_update(install_dir=install)
        self.assertIn("git pull", str(ctx.exception))

    def test_update_endpoints_require_local_host_and_csrf(self) -> None:
        ctrl = self._make_ctrl()
        ctrl.port = 0
        server = PhoneLaneServer(("127.0.0.1", 0), ctrl, "192.168.1.10")
        port = server.server_port
        ctrl.port = port
        t = threading.Thread(target=server.serve_forever, daemon=True)
        t.start()
        try:
            for endpoint in ("/api/update/check", "/api/update/apply"):
                url = f"http://127.0.0.1:{port}{endpoint}"
                # Wrong Host header (DNS rebinding / LAN) -> 403
                self.assertEqual(
                    self._post_json(url, {"csrf": ctrl.csrf_token}, host=f"evil.com:{port}")[0], 403
                )
                # Wrong CSRF -> 403
                self.assertEqual(self._post_json(url, {"csrf": "wrong"})[0], 403)

            with mock.patch.object(
                ctrl, "check_for_updates",
                return_value={"current_version": "1.1.0", "latest_version": "1.2.0", "update_available": True},
            ):
                code, body = self._post_json(f"http://127.0.0.1:{port}/api/update/check", {"csrf": ctrl.csrf_token})
                self.assertEqual(code, 200)
                self.assertTrue(body["update_available"])

            with mock.patch.object(ctrl, "apply_update", side_effect=updater.UpdateError("bad zip")):
                code, body = self._post_json(f"http://127.0.0.1:{port}/api/update/apply", {"csrf": ctrl.csrf_token})
                self.assertEqual(code, 400)
                self.assertIn("bad zip", body["error"])
                self.assertFalse(ctrl.should_restart)

            with mock.patch.object(ctrl, "apply_update", return_value={"updated": True, "version": "1.2.0"}):
                code, body = self._post_json(f"http://127.0.0.1:{port}/api/update/apply", {"csrf": ctrl.csrf_token})
                self.assertEqual(code, 200)
                self.assertTrue(body["updated"])
                self.assertTrue(ctrl.should_restart)
        finally:
            server.shutdown()
            server.server_close()
            t.join(timeout=2)

    @staticmethod
    def _post_json(url: str, payload: dict[str, Any], host: str | None = None) -> tuple[int, dict[str, Any]]:
        req = urllib.request.Request(
            url, data=json.dumps(payload).encode("utf-8"), method="POST",
            headers={"Content-Type": "application/json"},
        )
        if host is not None:
            req.add_header("Host", host)
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        try:
            with opener.open(req, timeout=3) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as exc:
            data = json.loads(exc.read().decode("utf-8"))
            exc.close()
            return exc.code, data


if __name__ == "__main__":
    unittest.main()
