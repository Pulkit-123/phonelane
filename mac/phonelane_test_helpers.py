"""Shared unittest base class and controller factory for PhoneLane Mac tests."""

from __future__ import annotations

import os
import signal
import tempfile
import unittest
from collections.abc import Callable
from pathlib import Path
from typing import Any, ClassVar
from unittest import mock

from controller import PhoneLaneController
from state_store import save_json_dict


_TEST_LIMIT_SECS = 60


def _time_out(_signum: int, _frame: object) -> None:
    raise TimeoutError(f"test exceeded {_TEST_LIMIT_SECS}s")


def default_ok_status(_ip: str, _port: int, _token: str) -> dict[str, object]:
    return {"routingOn": True, "cellularAvailable": True, "wifiAvailable": True, "cellularBytes": 0}


class PhoneLaneTestCase(unittest.TestCase):
    """Base TestCase setting up isolated temp paths, env vars, and controller stubs."""

    initial_settings: ClassVar[dict[str, Any] | None] = {}
    default_status_fetcher: Callable[..., dict[str, Any]] = staticmethod(default_ok_status)

    def setUp(self) -> None:
        # A hung test fails instead of hanging the run, and its cleanups still run (no SIGALRM on Windows).
        if hasattr(signal, "SIGALRM"):
            self.addCleanup(signal.signal, signal.SIGALRM, signal.signal(signal.SIGALRM, _time_out))
            self.addCleanup(signal.alarm, 0)
            signal.alarm(_TEST_LIMIT_SECS)
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.settings_path = self.root / "settings.json"
        self.state_dir = self.root / "state"
        self.apk_path = self.root / "phonelane.apk"
        self.apk_path.write_bytes(b"APK_BYTES")
        env_patch = mock.patch.dict(
            os.environ,
            {
                "PHONELANE_NO_NETWORKSETUP": "1",
                "PHONELANE_SETTINGS": str(self.settings_path),
                "PHONELANE_STATE_DIR": str(self.state_dir),
            },
        )
        env_patch.start()
        self.addCleanup(env_patch.stop)
        if self.initial_settings is not None:
            save_json_dict(self.settings_path, dict(self.initial_settings))

    def _make_ctrl(
        self,
        clock_box: list[float] | None = None,
        on_exit: list[bool] | None = None,
        *,
        status_fetcher: Callable[..., dict[str, Any]] | None = None,
        stub_direct: bool = True,
    ) -> PhoneLaneController:
        ctrl = PhoneLaneController(
            port=8766,
            relay_port=8767,
            settings_path=self.settings_path,
            state_dir=self.state_dir,
            apk_path=self.apk_path,
            status_fetcher=status_fetcher or self.default_status_fetcher,
        )
        if clock_box is not None:
            ctrl.clock = lambda: clock_box[0]
        if on_exit is not None:
            ctrl.on_auto_exit = lambda: on_exit.append(True)
        ctrl.gateway_finder = lambda: None
        ctrl.bonjour_finder = list
        ctrl.unauth_prober = lambda _ip, _port: True
        if stub_direct:
            ctrl.direct_prober = lambda _h, _p: (False, "tls_error")
            ctrl.config_pusher = lambda *_args: {"ok": True}
        return ctrl
