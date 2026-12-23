"""Self-update helpers for PhoneLane (GitHub Releases, stdlib only)."""

from __future__ import annotations

import hashlib
import hmac
import io
import json
import os
import re
import shutil
import ssl
import stat
import subprocess
import tempfile
import urllib.error
import urllib.request
import zipfile
from collections.abc import Callable
from pathlib import Path
from typing import Any

import platform_support

VERSION = "1.3.2"
REPO = "Pulkit-123/phonelane"
LATEST_RELEASE_URL = f"https://api.github.com/repos/{REPO}/releases/latest"
ALLOWED_DOWNLOAD_PREFIX = f"https://github.com/{REPO}/"
MAX_JSON_BYTES = 1 * 1024 * 1024
MAX_ZIP_BYTES = 50 * 1024 * 1024
MAX_UNCOMPRESSED_BYTES = 100 * 1024 * 1024
JSON_TIMEOUT_SECS = 15.0
ZIP_TIMEOUT_SECS = 60.0

_MAC_CA_FILE = "/etc/ssl/cert.pem"
_SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
_PROGRAM_FILES = frozenset({
    "PhoneLane.command", "PhoneLane.bat", "READ ME FIRST.txt",
    "build/phonelane.apk", "mac/qr.swift",
})


class UpdateError(RuntimeError):
    """Raised when checking for or applying an update fails."""


def parse_version(raw: str) -> tuple[int, ...]:
    """Parse a release tag like 'v1.1.0' or '1.1' into a tuple of ints."""
    text = raw.strip()
    if text.startswith(("v", "V")):
        text = text[1:]
    if not text:
        raise ValueError("Empty version string")
    parts = text.split(".")
    if not all(part.isdigit() for part in parts):
        raise ValueError(f"Invalid version string: {raw!r}")
    return tuple(int(part) for part in parts)


def compare_versions(left: str, right: str) -> int:
    """Compare two version strings numerically; return -1, 0, or 1."""
    pa, pb = parse_version(left), parse_version(right)
    size = max(len(pa), len(pb))
    pa_pad = pa + (0,) * (size - len(pa))
    pb_pad = pb + (0,) * (size - len(pb))
    return (pa_pad > pb_pad) - (pa_pad < pb_pad)


def is_newer_version(latest: str, current: str = VERSION) -> bool:
    """Return True if latest is strictly newer than current."""
    return compare_versions(latest, current) > 0


def is_git_checkout(install_dir: Path) -> bool:
    """Return True if install_dir is a git working tree."""
    return (install_dir / ".git").exists()


def expected_asset_name(is_windows: bool | None = None) -> str:
    """Return the release zip asset name for this OS."""
    win = platform_support.IS_WINDOWS if is_windows is None else is_windows
    return "PhoneLane-Windows.zip" if win else "PhoneLane-Mac.zip"


def is_allowed_program_relpath(rel_path: str) -> bool:
    """Return True only for known PhoneLane program files (never state, settings, or keys)."""
    if rel_path in _PROGRAM_FILES:
        return True
    if rel_path.startswith("mac/") and rel_path.count("/") == 1 and rel_path.endswith(".py"):
        stem = rel_path[4:-3]
        return bool(stem) and all(ch.isalnum() or ch == "_" for ch in stem)
    return False


def _tls_context() -> ssl.SSLContext:
    cafile = _MAC_CA_FILE if os.path.exists(_MAC_CA_FILE) else None
    return ssl.create_default_context(cafile=cafile)


def _is_cert_verify_error(exc: BaseException) -> bool:
    if isinstance(exc, ssl.SSLCertVerificationError):
        return True
    if isinstance(exc, urllib.error.URLError) and isinstance(exc.reason, ssl.SSLCertVerificationError):
        return True
    return "CERTIFICATE_VERIFY_FAILED" in str(exc)


def _read_limited(resp: Any, max_bytes: int) -> bytes:
    chunks: list[bytes] = []
    total = 0
    while True:
        chunk = resp.read(65536)
        if not chunk:
            break
        total += len(chunk)
        if total > max_bytes:
            raise UpdateError(f"Download exceeded {max_bytes} byte limit.")
        chunks.append(chunk)
    return b"".join(chunks)


def _fetch_with_curl(
    url: str,
    timeout: float,
    max_bytes: int,
    headers: dict[str, str],
    runner: Callable[..., Any] = subprocess.run,
) -> bytes:
    if not url.startswith("https://"):
        raise UpdateError("Only HTTPS URLs are allowed.")
    cmd = [
        "curl", "--fail", "--silent", "--show-error", "--location",
        "--proto", "=https", "--proto-redir", "=https",
        "--max-time", str(max(1, int(timeout))),
        "--max-filesize", str(max_bytes),
    ]
    for key, val in headers.items():
        cmd.extend(["-H", f"{key}: {val}"])
    cmd.append(url)
    try:
        res = runner(cmd, capture_output=True, timeout=timeout + 2.0, check=False)
    except (OSError, subprocess.SubprocessError) as exc:
        raise UpdateError(f"curl download failed: {exc}") from exc
    if res.returncode != 0:
        err = res.stderr.decode("utf-8", errors="replace").strip() if res.stderr else f"exit {res.returncode}"
        raise UpdateError(f"Download failed via curl: {err}")
    if len(res.stdout) > max_bytes:
        raise UpdateError(f"Download exceeded {max_bytes} byte limit.")
    return bytes(res.stdout)


def fetch_https_bytes(
    url: str,
    *,
    timeout: float = JSON_TIMEOUT_SECS,
    max_bytes: int = MAX_JSON_BYTES,
    accept: str = "application/octet-stream",
    curl_runner: Callable[..., Any] = subprocess.run,
) -> bytes:
    """Fetch HTTPS URL with strict TLS verification, falling back to curl if Python lacks CAs."""
    if not url.startswith("https://"):
        raise UpdateError("Only HTTPS URLs are allowed.")
    headers = {"User-Agent": f"PhoneLane/{VERSION}", "Accept": accept}
    req = urllib.request.Request(url, headers=headers)
    opener = urllib.request.build_opener(urllib.request.HTTPSHandler(context=_tls_context()))
    try:
        with opener.open(req, timeout=timeout) as resp:
            if not str(resp.geturl()).startswith("https://"):
                raise UpdateError("Refused non-HTTPS redirect.")
            return _read_limited(resp, max_bytes)
    except urllib.error.HTTPError as exc:
        raise UpdateError(f"GitHub returned HTTP {exc.code}.") from exc
    except (urllib.error.URLError, ssl.SSLError, TimeoutError, OSError) as exc:
        if _is_cert_verify_error(exc):
            return _fetch_with_curl(url, timeout, max_bytes, headers, runner=curl_runner)
        raise UpdateError(f"Network error: {exc}") from exc


def parse_release_info(
    release: dict[str, Any], *, current_version: str = VERSION, is_windows: bool | None = None
) -> dict[str, Any]:
    """Extract and validate release metadata from a GitHub latest-release JSON object."""
    tag_name = str(release.get("tag_name", "")).strip()
    if not tag_name:
        raise UpdateError("Latest release is missing tag_name.")
    try:
        newer = is_newer_version(tag_name, current_version)
    except ValueError as exc:
        raise UpdateError(f"Invalid release tag {tag_name!r}.") from exc

    asset_name = expected_asset_name(is_windows)
    assets = release.get("assets")
    matched = next(
        (a for a in assets if isinstance(a, dict) and a.get("name") == asset_name),
        None,
    ) if isinstance(assets, list) else None

    return {
        "current_version": current_version,
        "latest_version": tag_name.lstrip("vV"),
        "tag_name": tag_name,
        "update_available": newer,
        "asset_name": asset_name,
        "download_url": str(matched.get("browser_download_url", "")) if matched else "",
        "digest": str(matched.get("digest", "")) if matched else "",
        "html_url": str(release.get("html_url", "")),
    }


def check_for_updates(
    *,
    install_dir: Path | None = None,
    fetcher: Callable[..., bytes] | None = None,
    is_windows: bool | None = None,
) -> dict[str, Any]:
    """Fetch latest release metadata from GitHub and compare against VERSION."""
    root = install_dir or Path(__file__).resolve().parent.parent
    raw = (fetcher or fetch_https_bytes)(
        LATEST_RELEASE_URL, timeout=JSON_TIMEOUT_SECS, max_bytes=MAX_JSON_BYTES, accept="application/vnd.github+json"
    )
    try:
        data = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise UpdateError("Invalid JSON from GitHub releases API.") from exc
    if not isinstance(data, dict):
        raise UpdateError("Unexpected response from GitHub releases API.")
    info = parse_release_info(data, current_version=VERSION, is_windows=is_windows)
    info["is_git_checkout"] = is_git_checkout(root)
    return info


def verify_sha256_digest(data: bytes, digest_field: str) -> None:
    """Verify data against a 'sha256:<hex>' digest string, raising UpdateError on mismatch."""
    if not isinstance(digest_field, str) or not digest_field.lower().startswith("sha256:"):
        raise UpdateError("Release asset is missing a sha256 digest.")
    expected = digest_field[7:].strip().lower()
    if not _SHA256_RE.fullmatch(expected):
        raise UpdateError("Release asset has an invalid sha256 digest.")
    actual = hashlib.sha256(data).hexdigest().lower()
    if not hmac.compare_digest(actual, expected):
        raise UpdateError("Downloaded zip failed SHA-256 verification.")


def _safe_zip_parts(info: zipfile.ZipInfo) -> list[str]:
    name = info.filename
    mode = (info.external_attr >> 16) & 0o170000
    if mode == stat.S_IFLNK:
        raise UpdateError(f"Refusing symlink in zip: {name}")
    if "\\" in name or name.startswith("/") or name[1:2] == ":":
        raise UpdateError(f"Refusing unsafe path in zip: {name}")
    parts = [p for p in name.split("/") if p]
    if ".." in parts or "." in parts:
        raise UpdateError(f"Refusing parent traversal in zip: {name}")
    return parts


def _validate_zip_entry(info: zipfile.ZipInfo) -> str | None:
    name = info.filename
    parts = _safe_zip_parts(info)
    if info.is_dir():
        return None
    if len(parts) < 2 or parts[0] != "PhoneLane":
        raise UpdateError(f"Unexpected root entry in zip: {name}")
    rel_path = "/".join(parts[1:])
    if not is_allowed_program_relpath(rel_path):
        raise UpdateError(f"Refusing unexpected file in zip: {rel_path}")
    return rel_path


def extract_validated_zip(zip_bytes: bytes, stage_dir: Path) -> list[str]:
    """Validate and extract known PhoneLane program files into stage_dir."""
    try:
        zf = zipfile.ZipFile(io.BytesIO(zip_bytes))
    except zipfile.BadZipFile as exc:
        raise UpdateError("Downloaded file is not a valid zip archive.") from exc

    rel_paths: list[str] = []
    total_size = 0
    with zf:
        for info in zf.infolist():
            rel = _validate_zip_entry(info)
            if rel is None:
                continue
            total_size += info.file_size
            if total_size > MAX_UNCOMPRESSED_BYTES:
                raise UpdateError("Extracted archive exceeds size limit.")
            dest = stage_dir / rel
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(zf.read(info.filename))
            if rel == "PhoneLane.command" and not platform_support.IS_WINDOWS:
                os.chmod(dest, 0o755)
            rel_paths.append(rel)
    if not rel_paths:
        raise UpdateError("Release zip contained no program files.")
    return rel_paths


def _rollback_swapped(swapped: list[tuple[Path, Path | None]], file_mover: Callable[[Path, Path], None]) -> None:
    for dest, bak in reversed(swapped):
        dest.unlink(missing_ok=True)
        if bak is not None and bak.exists():
            file_mover(bak, dest)


def swap_staged_files(
    install_dir: Path,
    stage_dir: Path,
    rel_paths: list[str],
    *,
    file_mover: Callable[[Path, Path], None] = os.replace,
) -> None:
    """Atomically back up existing files and move staged files into place, rolling back on error."""
    backup_dir = Path(tempfile.mkdtemp(prefix=".phonelane-backup-", dir=str(install_dir)))
    swapped: list[tuple[Path, Path | None]] = []
    try:
        for rel in rel_paths:
            dest = install_dir / rel
            dest.parent.mkdir(parents=True, exist_ok=True)
            bak: Path | None = None
            if dest.exists():
                bak = backup_dir / rel
                bak.parent.mkdir(parents=True, exist_ok=True)
                file_mover(dest, bak)
            swapped.append((dest, bak))
            file_mover(stage_dir / rel, dest)
    except BaseException:
        # If putting the old files back also fails, the backup stays: it is the only copy.
        _rollback_swapped(swapped, file_mover)
        shutil.rmtree(backup_dir, ignore_errors=True)
        raise
    shutil.rmtree(backup_dir, ignore_errors=True)


def apply_update(
    *,
    install_dir: Path | None = None,
    fetcher: Callable[..., bytes] | None = None,
    is_windows: bool | None = None,
    file_mover: Callable[[Path, Path], None] = os.replace,
) -> dict[str, Any]:
    """Download, verify, and atomically apply the latest PhoneLane release."""
    root = install_dir or Path(__file__).resolve().parent.parent
    if is_git_checkout(root):
        raise UpdateError("This install is a git checkout. Use git pull to update.")

    info = check_for_updates(install_dir=root, fetcher=fetcher, is_windows=is_windows)
    if not info["update_available"]:
        return {"updated": False, "version": info["current_version"], "message": "Already up to date."}

    download_url = info["download_url"]
    if not download_url.startswith(ALLOWED_DOWNLOAD_PREFIX):
        raise UpdateError("Release asset URL is missing or points outside the PhoneLane repository.")
    if not info["digest"]:
        raise UpdateError("Release asset is missing a sha256 digest.")

    zip_bytes = (fetcher or fetch_https_bytes)(download_url, timeout=ZIP_TIMEOUT_SECS, max_bytes=MAX_ZIP_BYTES)
    verify_sha256_digest(zip_bytes, info["digest"])

    stage_dir = Path(tempfile.mkdtemp(prefix=".phonelane-stage-", dir=str(root)))
    try:
        rel_paths = extract_validated_zip(zip_bytes, stage_dir)
        swap_staged_files(root, stage_dir, rel_paths, file_mover=file_mover)
    except OSError as exc:
        raise UpdateError(f"Could not replace the program files: {exc}") from exc
    finally:
        shutil.rmtree(stage_dir, ignore_errors=True)

    return {"updated": True, "version": info["latest_version"], "files": rel_paths}
