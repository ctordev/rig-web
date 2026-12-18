"""Auto-start thread lifecycle: no duplicates, no startup crash."""
import types
import unittest
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

import config  # noqa: E402
import strata_resume  # noqa: E402


class _FakeThread:
    def __init__(self, target=None, args=(), kwargs=None, daemon=None, name=None):
        self.target = target
        self.name = name
        self.daemon = daemon
        self.started = False

    def start(self):
        self.started = True

    def is_alive(self):
        return self.started

    def join(self, timeout=None):
        self.started = False


class ResumeThreadTests(unittest.TestCase):
    def test_second_start_does_not_duplicate_a_live_pass(self):
        threads = []
        fake = types.SimpleNamespace(
            Thread=lambda **kw: threads.append(_FakeThread(**kw)) or threads[-1],
            enumerate=lambda: list(threads),
        )
        with mock.patch.object(config, "FAKE", False), \
             mock.patch.object(strata_resume, "_resume_threads",
                               lambda: [t for t in threads if t.is_alive()]), \
             mock.patch("strata.threading", fake), \
             mock.patch.object(strata_resume, "_resume_stop") as stop:
            stop.clear.return_value = None
            strata_resume.start_resume_thread()
            strata_resume.start_resume_thread()
            self.assertEqual(len(threads), 1)
            self.assertTrue(threads[0].started)
            strata_resume.stop_resume_thread(timeout=0.1)
            self.assertFalse(threads[0].started)

    def test_thread_start_failure_is_logged_not_raised(self):
        class Boom(_FakeThread):
            def start(self):
                raise RuntimeError("no threads")

        fake = types.SimpleNamespace(
            Thread=lambda **kw: Boom(**kw),
            enumerate=lambda: [],
        )
        with mock.patch.object(config, "FAKE", False), \
             mock.patch("strata.threading", fake), \
             mock.patch.object(strata_resume, "_resume_stop") as stop, \
             self.assertLogs("rig-web.strata", level="ERROR") as logs:
            stop.clear.return_value = None
            strata_resume.start_resume_thread()
        self.assertIn("failed to start", "\n".join(logs.output))


if __name__ == "__main__":
    unittest.main()
