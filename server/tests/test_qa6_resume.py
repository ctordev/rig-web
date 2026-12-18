#!/usr/bin/env python3
"""Auto-start of the last model at daemon start.

The lastmodel journal (DATA_DIR/last_model.json) is written by start/stop;
the auto-start thread compares the journal with the engine: a model on the
port is adopted and NOT started, a remembered running model is started, a
stopped one is not. Engine and starters are stubs.
"""
import subprocess
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

import config  # noqa: E402
import lastmodel  # noqa: E402
import strata  # noqa: E402


def _engine(model_id="", up=True):
    """A normalized engine answer (as _engine_state_fresh returns)."""
    return {"up": up, "known": True, "reason": "ok" if up else "down",
            "model_id": model_id, "state": "loaded" if up else "down",
            "context": 1, "parallel": 1, "port": 8080}


class JournalTests(unittest.TestCase):
    """The journal itself: writing is atomic, reading does not raise on junk."""

    def setUp(self):
        self._path = lastmodel.path()
        self._path.unlink(missing_ok=True)

    def tearDown(self):
        self._path.unlink(missing_ok=True)

    def test_mark_started_and_read(self):
        lastmodel.mark_started("m1")
        self.assertEqual(lastmodel.read(), {"model": "m1", "running": True})

    def test_mark_stopped_keeps_model(self):
        lastmodel.mark_started("m1")
        lastmodel.mark_stopped("m1")
        self.assertEqual(lastmodel.read(), {"model": "m1", "running": False})

    def test_read_missing_is_none(self):
        self.assertIsNone(lastmodel.read())

    def test_read_garbage_is_none(self):
        self._path.write_text("{not json")
        self.assertIsNone(lastmodel.read())

    def test_read_invalid_utf8_is_none(self):
        self._path.write_bytes(b'{"model": "m1", "running": tr\xff')
        self.assertIsNone(lastmodel.read())

    def test_write_leaves_no_tmp(self):
        lastmodel.mark_started("m1")
        leftovers = [p for p in self._path.parent.glob("last_model.json*")
                     if p != self._path]
        self.assertEqual(leftovers, [])

    def test_empty_model_id_is_ignored(self):
        lastmodel.mark_started("")
        self.assertIsNone(lastmodel.read())


class ResumeDecisionTests(unittest.TestCase):
    """resume_once: the decision from the journal and the engine state."""

    def setUp(self):
        self._path = lastmodel.path()
        self._path.unlink(missing_ok=True)
        self.addCleanup(self._path.unlink, True)
        self.starts = []
        patch = mock.patch.object(
            strata, "start_model",
            lambda mid: (self.starts.append(mid), {"ok": True})[1])
        patch.start()
        self.addCleanup(patch.stop)

    def _engine_is(self, eng):
        patch = mock.patch.object(strata, "_engine_state_fresh", lambda: eng)
        patch.start()
        self.addCleanup(patch.stop)

    def test_foreign_model_on_port_is_adopted_not_started(self):
        # Model B is on the port, the journal remembered A: do not launch,
        # adopt B — that is the one that starts on the next reboot.
        lastmodel.mark_started("A")
        self._engine_is(_engine("B"))
        outcome = strata.resume_once()
        self.assertEqual(self.starts, [])
        self.assertEqual(lastmodel.read(), {"model": "B", "running": True})
        self.assertIn("B", outcome)

    def test_remembered_model_already_on_port_is_not_started(self):
        lastmodel.mark_started("A")
        self._engine_is(_engine("A"))
        strata.resume_once()
        self.assertEqual(self.starts, [])
        self.assertEqual(lastmodel.read(), {"model": "A", "running": True})

    def test_engine_down_resumes_remembered_model(self):
        lastmodel.mark_started("A")
        self._engine_is(_engine("", up=False))
        outcome = strata.resume_once()
        self.assertEqual(self.starts, ["A"])
        self.assertIn("A", outcome)

    def test_engine_up_idle_resumes_remembered_model(self):
        lastmodel.mark_started("A")
        self._engine_is(_engine(""))
        strata.resume_once()
        self.assertEqual(self.starts, ["A"])

    def test_stopped_model_is_not_resumed(self):
        lastmodel.mark_started("A")
        lastmodel.mark_stopped("A")
        self._engine_is(_engine("", up=False))
        strata.resume_once()
        self.assertEqual(self.starts, [])

    def test_no_journal_no_start(self):
        self._engine_is(_engine("", up=False))
        strata.resume_once()
        self.assertEqual(self.starts, [])

    def test_start_failure_keeps_journal_for_retry(self):
        lastmodel.mark_started("A")
        self._engine_is(_engine("", up=False))
        with mock.patch.object(
                strata, "start_model",
                lambda mid: {"ok": False, "code": 404, "error": "unknown model"}):
            outcome = strata.resume_once()
        self.assertIn("unknown model", outcome)
        self.assertEqual(lastmodel.read(), {"model": "A", "running": True})

    def test_unknown_engine_waits_then_skips(self):
        lastmodel.mark_started("A")
        self._engine_is({"up": False, "known": False, "reason": "error",
                         "model_id": "", "state": "down"})
        with mock.patch.object(strata, "_RESUME_WAIT_SEC", 0.05), \
                mock.patch.object(strata, "_RESUME_POLL_SEC", 0.01):
            outcome = strata.resume_once()
        self.assertEqual(self.starts, [])
        self.assertIn("skipped", outcome)

    def test_fake_mode_never_starts_resume_thread(self):
        # fake mode: no thread, no engine calls
        with mock.patch.object(config, "FAKE", True), \
                mock.patch.object(strata.threading, "Thread") as thread_cls:
            strata.start_resume_thread()
        thread_cls.assert_not_called()


class StartStopJournalTests(unittest.TestCase):
    """start/stop write the journal: Popen/run are stubbed."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa-journal-")
        self.root = Path(self.tmp.name)
        (self.root / "rig-stop.sh").write_text("#!/bin/sh\nexit 0\n")
        # start_model checks the starter exists on disk (Popen is stubbed)
        (self.root / "run-x.sh").write_text("#!/bin/sh\nexit 0\n")
        self._path = lastmodel.path()
        self._path.unlink(missing_ok=True)
        self.old = {
            "FAKE": config.FAKE,
            "STRATA_DIR": config.STRATA_DIR,
            "STOP_SCRIPT": config.STOP_SCRIPT,
        }
        config.FAKE = False
        config.STRATA_DIR = self.root
        config.STOP_SCRIPT = "rig-stop.sh"
        self.patches = [
            mock.patch.object(strata, "find_model",
                              lambda mid: {"id": mid, "starter": "run-x.sh"}),
            mock.patch.object(strata.subprocess, "run",
                              lambda cmd, **k: subprocess.CompletedProcess(
                                  cmd, 0, "", "")),
            mock.patch.object(strata.subprocess, "Popen",
                              lambda *a, **k: None),
        ]
        for patch in self.patches:
            patch.start()
        with strata._ctl_lock:
            strata._starting.clear()
            strata._stopping.clear()

    def tearDown(self):
        for patch in reversed(self.patches):
            patch.stop()
        for key, value in self.old.items():
            setattr(config, key, value)
        with strata._ctl_lock:
            strata._starting.clear()
            strata._stopping.clear()
        self._path.unlink(missing_ok=True)
        self.tmp.cleanup()

    def test_start_marks_journal_running(self):
        with mock.patch.object(strata, "_engine_state_fresh",
                               lambda: _engine("", up=False)):
            result = strata.start_model("B")
        self.assertTrue(result.get("ok"), result)
        self.assertEqual(lastmodel.read(), {"model": "B", "running": True})

    def test_stop_marks_journal_stopped(self):
        with mock.patch.object(strata, "_engine_state_fresh",
                               lambda: _engine("A")):
            result = strata.stop_model("A")
        self.assertTrue(result.get("ok"), result)
        self.assertEqual(lastmodel.read(), {"model": "A", "running": False})

    def test_refused_stop_keeps_journal(self):
        # A refusal (engine unknown) leaves the journal untouched.
        with mock.patch.object(strata, "_engine_state_fresh",
                               lambda: {"up": False, "known": False,
                                        "reason": "error"}):
            result = strata.stop_model("A")
        self.assertFalse(result.get("ok"))
        self.assertIsNone(lastmodel.read())


class ResumeStopTests(unittest.TestCase):
    """stop_resume_thread: a shutdown ends the wait instead of burning the
    engine budget in a detached thread, and never launches a starter then."""

    def setUp(self):
        self.addCleanup(strata._resume_stop.clear)
        self._path = lastmodel.path()
        self._path.unlink(missing_ok=True)
        self.addCleanup(self._path.unlink, True)
        self.starts = []
        patch = mock.patch.object(
            strata, "start_model",
            lambda mid: (self.starts.append(mid), {"ok": True})[1])
        patch.start()
        self.addCleanup(patch.stop)

    def _unknown_engine(self):
        return mock.patch.object(strata, "_engine_state_fresh",
                                 lambda: {"up": False, "known": False,
                                          "reason": "error", "model_id": ""})

    def test_stop_event_skips_the_start(self):
        lastmodel.mark_started("A")
        strata._resume_stop.set()
        # a known engine and a remembered model: the only thing that stops the
        # start now is the shutdown event
        with mock.patch.object(strata, "_engine_state_fresh",
                               lambda: _engine("", up=False)):
            outcome = strata.resume_once()
        self.assertEqual(self.starts, [])
        self.assertIn("shutdown", outcome)

    def test_the_wait_returns_at_once_on_stop(self):
        # an unreadable engine would burn _RESUME_WAIT_SEC; the event ends it
        with self._unknown_engine(), \
                mock.patch.object(strata, "_RESUME_WAIT_SEC", 30.0), \
                mock.patch.object(strata, "_RESUME_POLL_SEC", 0.01):
            strata._resume_stop.set()
            started = time.monotonic()
            strata._resume_engine()
            self.assertLess(time.monotonic() - started, 1.0)

    def test_stop_resume_thread_joins_the_worker(self):
        lastmodel.mark_started("A")
        with mock.patch.object(config, "FAKE", False), \
                self._unknown_engine(), \
                mock.patch.object(strata, "_RESUME_WAIT_SEC", 30.0), \
                mock.patch.object(strata, "_RESUME_POLL_SEC", 0.01):
            strata.start_resume_thread()
            deadline = time.monotonic() + 2.0
            while time.monotonic() < deadline and not self._workers():
                time.sleep(0.01)
            self.assertTrue(self._workers(), "the auto-start thread never appeared")
            strata.stop_resume_thread(timeout=2.0)
            self.assertFalse(self._workers(), "the auto-start thread outlived the join")
        self.assertEqual(self.starts, [])

    @staticmethod
    def _workers():
        return [t for t in threading.enumerate()
                if t.name == strata._RESUME_THREAD_NAME and t.is_alive()]


if __name__ == "__main__":
    unittest.main(verbosity=2)
