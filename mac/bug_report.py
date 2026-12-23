"""Anonymised bug reports (Bug Button schema 1). Nothing is sent unless the person presses Send.

Only the fields built here leave the machine: no addresses, site names, laptop names or keys.
"""

from __future__ import annotations

import json
import re
import secrets
import time
import urllib.parse
import urllib.request
from typing import Any

# The relay address, ending in /report. If empty, reports cannot be sent directly.
ENDPOINT = "https://bugbutton-relay.pka-studios.workers.dev/report"
ISSUES_URL = "https://github.com/Pulkit-123/phonelane/issues/new"
MAX_NOTE = 2000
# github.com refused links of about 7000 characters and up when tried on 23 Dec 2026.
MAX_ISSUE_URL = 6000
_CUT = "\n[cut short: use Copy report for the full text]"

_SCRUB = tuple(re.compile(pattern, re.IGNORECASE) for pattern in (
    r"[a-z][a-z0-9+.-]*://\S+",                      # links
    r"[\w.+-]+@[\w-]+(\.[\w-]+)+",                   # email addresses
    r"(/Users/|/home/|[A-Z]:\\Users\\)[^\s:\"']+",   # folders that carry a user name
    r"\b(\d{1,3}\.){3}\d{1,3}(:\d+)?\b",             # IPv4
    r"\b([0-9a-f]{1,4}:){2,}[0-9a-f:]*[0-9a-f]\b|\b[0-9a-f]{0,4}::[0-9a-f:]+",  # IPv6, MAC
    r"\b([a-z0-9-]+\.)+[a-z]{2,}(:\d+)?\b",          # host names
    r"\b[A-Za-z0-9_\-+/=]{20,}",                     # keys and fingerprints
    r"\+?\d[\d \-]{7,}\d",                           # phone numbers
))


def scrub(text: str) -> str:
    out = str(text or "")[:MAX_NOTE]
    for rule in _SCRUB:
        out = rule.sub("[removed]", out)
    return out


def new_id() -> str:
    alphabet = "abcdefghijklmnopqrstuvwxyz0123456789"
    return time.strftime("%Y%m%d-%H%M%S-", time.gmtime()) + "".join(secrets.choice(alphabet) for _ in range(4))


def build(report_id: str, version: str, os_name: str, note: str, status: dict[str, Any]) -> dict[str, Any]:
    """Pick the few facts needed from a status snapshot; everything else is left behind."""
    phone = status.get("phone_status") or {}
    return {
        "schema": 1, "id": report_id, "app": "phonelane", "platform": "python",
        "version": version, "os": os_name, "note": scrub(note),
        "state": {
            "paired": bool(status.get("paired")),
            "routing": bool(status.get("active")),
            "browser_traffic": bool(status.get("browser_proxy")),
            "phone_reachable": bool(phone.get("ok")),
            "phone_refused": str(status.get("refused_reason") or ""),
            "error": scrub(str(phone.get("error") or "")),
        },
    }


def render(report: dict[str, Any]) -> str:
    """The exact text shown on screen, copied, sent and put in the GitHub link."""
    return json.dumps(report, indent=2, ensure_ascii=False)


def _link(body: str) -> str:
    return ISSUES_URL + "?" + urllib.parse.urlencode(
        {"title": "PhoneLane bug report", "body": f"```\n{body}\n```"}, errors="replace")


def issue_url(text: str) -> str:
    """A new-issue page filled with the report shown on screen; a long one is cut to fit the link."""
    url, keep = _link(text), len(text)
    while len(url) > MAX_ISSUE_URL:
        keep -= max(1, (len(url) - MAX_ISSUE_URL) // 9)
        url = _link(text[:keep] + _CUT)
    return url


def send(text: str, endpoint: str | None = None) -> None:
    """Upload the report text shown on screen. Returns only if the relay accepted it; raises otherwise."""
    url = ENDPOINT if endpoint is None else endpoint
    if not url:
        raise RuntimeError("Reports cannot be sent yet. Copy the report and open a GitHub issue instead.")
    boundary = "phonelane" + secrets.token_hex(12)
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="report"\r\n\r\n'
            f"{text}\r\n--{boundary}--\r\n").encode()
    request = urllib.request.Request(url, data=body, method="POST", headers={
        "Content-Type": f"multipart/form-data; boundary={boundary}", "User-Agent": "PhoneLane"})
    try:
        with urllib.request.urlopen(request, timeout=15):
            pass  # urlopen raises for any refusal
    except OSError as exc:
        raise RuntimeError(f"Not sent: {exc}. You can copy it instead.") from exc
