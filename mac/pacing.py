"""How often to check on the phone: often while data flows, rarely when quiet."""
from __future__ import annotations

from typing import Any

BUSY_SECONDS = 30.0
QUIET_SECONDS = 120.0


class PollPacer:
    def __init__(self, ctrl: Any) -> None:
        self.ctrl = ctrl
        self.last_total: int | None = None

    def seconds(self) -> float:
        total = int(self.ctrl.traffic.state.get("total_bytes_today", 0))
        busy = self.last_total is None or total != self.last_total
        self.last_total = total
        return BUSY_SECONDS if busy else QUIET_SECONDS
