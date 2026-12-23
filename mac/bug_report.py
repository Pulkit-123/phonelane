"""Anonymised bug reports (Bug Button schema 1). Nothing is sent unless the person presses Send.

Only the fields built here leave the machine: no addresses, site names, laptop names or keys.
"""

from __future__ import annotations

import json
import re
import secrets
import time
import urllib.request
from typing import Any

# The relay address, ending in /report. Empty until one is set up: reports then cannot be sent.
ENDPOINT = ""
ISSUES_URL = "https://github.com/Pulkit-123/phonelane/issues/new"
MAX_NOTE = 2000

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


def send(report: dict[str, Any], endpoint: str | None = None) -> None:
    """Upload one report. Returns only if the relay accepted it; raises otherwise."""
    url = ENDPOINT if endpoint is None else endpoint
    if not url:
        raise RuntimeError("Reports cannot be sent yet. Copy the report and open a GitHub issue instead.")
    boundary = "phonelane" + secrets.token_hex(12)
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="report"\r\n\r\n'
            f"{json.dumps(report)}\r\n--{boundary}--\r\n").encode()
    request = urllib.request.Request(url, data=body, method="POST", headers={
        "Content-Type": f"multipart/form-data; boundary={boundary}", "User-Agent": "PhoneLane"})
    with urllib.request.urlopen(request, timeout=15) as response:
        if not 200 <= response.status < 300:
            raise RuntimeError(f"The report was not accepted (HTTP {response.status}).")
