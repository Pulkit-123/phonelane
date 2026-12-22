"""Timestamped, mode-600 event log stored in the PhoneLane state directory."""

from __future__ import annotations

import datetime
import threading
import time
from collections.abc import Callable
from pathlib import Path

from state_store import atomic_write_bytes

MAX_EVENT_LOG_ENTRIES = 200
EVENT_PAGE_LIMIT = 20


def _clean_field(text: str) -> str:
    return " ".join(text.replace("|", "/").splitlines()).strip()


def format_event_line(ts: float, event: str, detail: str = "") -> str:
    """Format a single timestamped event log line without secrets or URL paths."""
    stamp = datetime.datetime.fromtimestamp(ts).strftime("%Y-%m-%d %H:%M:%S")
    clean_event = _clean_field(event)
    clean_detail = _clean_field(detail)
    if clean_detail:
        return f"{stamp} | {clean_event} | {clean_detail}"
    return f"{stamp} | {clean_event}"


def parse_event_line(line: str) -> dict[str, str]:
    """Parse a formatted event log line into ts, event, and detail fields."""
    parts = [p.strip() for p in line.split("|", 2)]
    ts = parts[0] if len(parts) > 0 else ""
    event = parts[1] if len(parts) > 1 else ""
    detail = parts[2] if len(parts) > 2 else ""
    return {"ts": ts, "event": event, "detail": detail}


class EventLog:
    """Thread-safe, trimmed, mode-600 event log file."""

    def __init__(
        self,
        path: Path,
        clock: Callable[[], float] = time.time,
        max_entries: int = MAX_EVENT_LOG_ENTRIES,
    ) -> None:
        self.path = path
        self.clock = clock
        self.max_entries = max(1, max_entries)
        self._lock = threading.Lock()

    def _read_lines_locked(self) -> list[str]:
        if not self.path.exists():
            return []
        try:
            raw = self.path.read_bytes().decode("utf-8", errors="replace")
        except OSError:
            return []
        return [ln for ln in raw.splitlines() if ln.strip()]

    def record(self, event: str, detail: str = "") -> None:
        """Append an event and trim the log to max_entries with mode 600."""
        line = format_event_line(self.clock(), event, detail)
        with self._lock:
            lines = self._read_lines_locked()
            lines.append(line)
            trimmed = lines[-self.max_entries :]
            payload = ("\n".join(trimmed) + "\n").encode("utf-8")
            try:
                atomic_write_bytes(self.path, payload, mode=0o600)
            except OSError:
                return

    def tail(self, limit: int = EVENT_PAGE_LIMIT) -> list[dict[str, str]]:
        """Return the last `limit` parsed events."""
        if limit <= 0:
            return []
        with self._lock:
            lines = self._read_lines_locked()
        return [parse_event_line(ln) for ln in lines[-limit:]]
