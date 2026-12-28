"""Thread-safe ring buffer of recent relay routing decisions for the Connection Inspector."""

from __future__ import annotations

import threading
import time
from collections import deque
from collections.abc import Callable
from typing import Any

MAX_INSPECTOR_ENTRIES = 100


class ConnectionInspector:
    """Records recent CONNECT decisions without storing request bodies or secrets."""

    def __init__(
        self,
        max_entries: int = MAX_INSPECTOR_ENTRIES,
        clock: Callable[[], float] = time.time,
    ) -> None:
        self._lock = threading.Lock()
        self._entries: deque[dict[str, Any]] = deque(maxlen=max(1, max_entries))
        self._clock = clock

    def record(
        self,
        host: str,
        *,
        channel: str,
        result: str,
        matched_rule: str = "",
        dns_provider: str = "",
    ) -> None:
        clean_host = (host or "").strip().lower().rstrip(".")
        if not clean_host:
            return
        entry = {
            "ts": self._clock(),
            "host": clean_host,
            "matched_rule": (matched_rule or "").strip(),
            "dns_provider": (dns_provider or "").strip(),
            "channel": (channel or "direct").strip(),
            "result": (result or "ok").strip(),
        }
        with self._lock:
            self._entries.appendleft(entry)

    def snapshot(self, limit: int = 40) -> list[dict[str, Any]]:
        cap = max(1, min(limit, MAX_INSPECTOR_ENTRIES))
        with self._lock:
            return list(self._entries)[:cap]

    def clear(self) -> None:
        with self._lock:
            self._entries.clear()
