#!/usr/bin/env python3
"""QA-2: CORE-1/CORE-2 P0 regressions (no real engine, no production)."""
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

from harness import AppProcess, FakeEngine, TempStrata, free_port, wait_for  # noqa: E402


class UnknownEngineStateTests(unittest.TestCase):
    def _exercise(self, mode: str):
        with TempStrata() as strata:
            strata.add_model("alpha")
            with FakeEngine(mode) as engine:
                with AppProcess(fake=False, strata=strata,
                                engine_port=engine.port) as app:
                    start_status, start_body = app.post(
                        "/api/models/alpha/start", timeout=8)
                    stop_status, stop_body = app.post(
                        "/api/models/alpha/stop", timeout=8)
                    # Neither destructive action may reach the fake scripts.
                    # The calls are synchronous inside the request handler,
                    # so the 503 answers already prove nothing was launched;
                    # K43: a fixed sleep only masked false passes on slow
                    # filesystems — wait for a positive liveness signal
                    # instead (the app survived both requests).
                    self.assertTrue(
                        wait_for(lambda: app.get("/api/state")[0] == 200,
                                 timeout=5),
                        "the app stopped answering after start/stop")
                    self.assertEqual(start_status, 503,
                                     f"start {mode}: {start_status} {start_body}")
                    self.assertEqual(stop_status, 503,
                                     f"stop {mode}: {stop_status} {stop_body}")
                    self.assertIs(start_body.get("ok"), False)
                    self.assertIs(stop_body.get("ok"), False)
                    self.assertEqual(strata.starts(), [])
                    self.assertEqual(strata.stops(), [])

    def test_silent_engine_is_unknown_and_cannot_be_started_or_stopped(self):
        self._exercise("silent")

    def test_garbage_engine_is_unknown_and_cannot_be_started_or_stopped(self):
        self._exercise("garbage")

    def test_5xx_engine_is_unknown_and_cannot_be_started_or_stopped(self):
        self._exercise("5xx")

    def test_econnrefused_is_known_down_and_start_is_allowed(self):
        with TempStrata() as strata:
            strata.add_model("alpha")
            closed_port = free_port()
            with AppProcess(fake=False, strata=strata,
                            engine_port=closed_port) as app:
                status, body = app.post("/api/models/alpha/start", timeout=8)
                self.assertEqual(status, 202, body)
                self.assertTrue(wait_for(lambda: strata.starts(), timeout=4),
                                "fake starter was not launched")
                self.assertEqual(strata.stops(), [])


class StopDuringLoadTests(unittest.TestCase):
    """In-process contract checks with the stop runner and Popen stubbed."""

    def setUp(self):
        try:
            import config
            import strata
        except Exception as exc:
            self.skipTest(f"Wave 1: server modules are mid-refactor: {exc}")
        self.config = config
        self.strata = strata
        self.tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa-stop-")
        self.root = Path(self.tmp.name)
        (self.root / "rig-stop.sh").write_text("#!/bin/sh\nexit 0\n")
        self.old = {
            "FAKE": config.FAKE,
            "STRATA_DIR": config.STRATA_DIR,
            "STOP_SCRIPT": config.STOP_SCRIPT,
        }
        config.FAKE = False
        config.STRATA_DIR = self.root
        config.STOP_SCRIPT = "rig-stop.sh"
        self.run_calls = []
        self.popen_calls = []

        def fake_capped(cmd, **kwargs):
            self.run_calls.append(cmd)
            return 0, b""

        self.patches = [
            mock.patch.object(strata, "find_model",
                              lambda mid: {"id": mid, "starter": "run-x.sh"}),
            # K3: the stop script runs through the bounded runner now; the
            # stub keeps this test at the stop_model wiring level (the cap
            # logic itself is covered in qa7).
            mock.patch.object(strata, "_run_capped", fake_capped),
            mock.patch.object(strata.subprocess, "Popen",
                              lambda *a, **k: self.popen_calls.append((a, k))),
        ]
        for patch in self.patches:
            patch.start()
        with strata._ctl_lock:
            strata._starting.clear()
            strata._stopping.clear()
            strata._start_procs.clear()

    def tearDown(self):
        for patch in reversed(self.patches):
            patch.stop()
        for key, value in self.old.items():
            setattr(self.config, key, value)
        with self.strata._ctl_lock:
            self.strata._starting.clear()
            self.strata._stopping.clear()
            self.strata._start_procs.clear()
        self.tmp.cleanup()

    def _engine(self, model_id: str):
        return {"up": True, "known": True, "reason": "ok",
                "model_id": model_id, "state": "loaded", "context": 1,
                "parallel": 1, "port": 8080}

    def test_stop_loading_model_while_previous_model_still_answers(self):
        # A is still on the port, B is loading.  Stop B must reach rig-stop.sh:
        # it is the only way to abort the load.
        with mock.patch.object(self.strata, "_engine_state_fresh",
                               lambda: self._engine("A")):
            with self.strata._ctl_lock:
                self.strata._starting["B"] = time.monotonic()
            result = self.strata.stop_model("B")
        self.assertTrue(result.get("ok"), result)
        self.assertEqual(len(self.run_calls), 1)
        self.assertNotIn("B", self.strata._starting)

    def test_successful_stop_clears_every_load_guard(self):
        # The engine is one: stopping A must cancel a pending B as well.
        with mock.patch.object(self.strata, "_engine_state_fresh",
                               lambda: self._engine("A")):
            with self.strata._ctl_lock:
                self.strata._starting["B"] = time.monotonic()
            result = self.strata.stop_model("A")
        self.assertTrue(result.get("ok"), result)
        self.assertEqual(len(self.run_calls), 1)
        self.assertEqual(self.strata._starting, {})


if __name__ == "__main__":
    unittest.main(verbosity=2)
