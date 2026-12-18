#!/usr/bin/env python3
"""The harness itself must be trustworthy before it tests the app."""
import io
import json
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import unittest
import urllib.error
import urllib.request
from contextlib import redirect_stderr
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

import config  # noqa: E402
from harness import (AppProcess, FakeEngine, TempStrata, call_asgi,  # noqa: E402
                     http_scope, usage_sandbox, ws_scope)


class FakeEngineTests(unittest.TestCase):
    def test_ok_payloads_are_configurable(self):
        with FakeEngine("ok") as engine:
            engine.set_models([{"id": "m1", "max_context_length": 123,
                                "n_parallel": 3}])
            engine.set_telemetry({"schema_version": 1, "work": {}})
            engine.set_metrics({"live": {"state": "generating", "generated": 7}})
            with urllib.request.urlopen(
                    engine.base + "/v1/models", timeout=2) as resp:
                self.assertEqual(resp.status, 200)
                self.assertEqual(json.loads(resp.read())["data"][0]["id"], "m1")
            with urllib.request.urlopen(
                    engine.base + "/metrics", timeout=2) as resp:
                self.assertEqual(json.loads(resp.read())["live"]["generated"], 7)
            with urllib.request.urlopen(
                    engine.base + "/v1/telemetry", timeout=2) as resp:
                self.assertEqual(json.loads(resp.read())["schema_version"], 1)
            self.assertEqual(len(engine.requests("/v1/telemetry")), 1)

    def test_silent_mode_accepts_then_does_not_answer(self):
        with FakeEngine("silent") as engine:
            started = time.monotonic()
            with self.assertRaises((TimeoutError, socket.timeout,
                                    urllib.error.URLError)):
                urllib.request.urlopen(engine.base + "/v1/models", timeout=0.2)
            self.assertLess(time.monotonic() - started, 1.5)

    def test_garbage_and_5xx_modes(self):
        with FakeEngine("garbage") as engine:
            with urllib.request.urlopen(engine.base + "/v1/models", timeout=2) as resp:
                self.assertEqual(resp.status, 200)
                with self.assertRaises(ValueError):
                    json.loads(resp.read())
        with FakeEngine("5xx") as engine:
            with self.assertRaises(urllib.error.HTTPError) as caught:
                urllib.request.urlopen(engine.base + "/v1/models", timeout=2)
            self.assertEqual(caught.exception.code, 503)


class TempStrataTests(unittest.TestCase):
    def test_fake_starters_only_write_markers(self):
        with TempStrata() as strata:
            item = strata.add_model("alpha", parallel=4, context=8192)
            subprocess.run(["bash", str(item["script"]), "one"], check=True)
            subprocess.run(["bash", str(strata.root / "rig-stop.sh")], check=True)
            self.assertEqual(strata.starts(), ["start:alpha:one"])
            self.assertEqual(strata.stops(), ["stop:"])


class AppProcessTests(unittest.TestCase):
    def test_app_starts_on_free_port_with_temp_journal_and_file_stdout(self):
        app = AppProcess(fake=True)
        try:
            app.start()
        except Exception as exc:
            # no silent skip: a start failure is a test failure — skips used
            # to hide real regressions behind "the module is mid-edit"
            self.fail(f"app failed to start: {exc}")
        try:
            status, body = app.get("/api/state")
            self.assertEqual(status, 200)
            self.assertTrue(body["strata"]["engine"]["up"])
            self.assertTrue(app.log_path.is_file())
            self.assertIn("Uvicorn running on",
                          app.log_path.read_text(errors="replace"))
            # The app's journal must be in its private directory, not the repo.
            self.assertTrue(app.data_dir.is_dir())
            self.assertEqual(app.env["RIG_WEB_DATA_DIR"], str(app.data_dir))
            self.assertNotEqual(app.data_dir,
                                _bootstrap.SERVER_DIR.parent / "data")
        finally:
            app.close()


class AsgiHarnessTests(unittest.TestCase):
    def test_http_scope(self):
        async def app(scope, receive, send):
            await send({"type": "http.response.start", "status": 204,
                        "headers": [(b"x-test", b"yes")]})
            await send({"type": "http.response.body", "body": b""})

        from harness import http_asgi
        status, headers, body = http_asgi(
            app, http_scope("/probe", method="POST",
                            headers={"Origin": "http://localhost"}))
        self.assertEqual((status, headers.get("x-test"), body),
                         (204, "yes", b""))

    def test_websocket_scope(self):
        async def app(scope, receive, send):
            await send({"type": "websocket.close", "code": 1008})

        messages = call_asgi(app, ws_scope(peer=("::ffff:127.0.0.1", 1)))
        self.assertEqual(messages[0], {"type": "websocket.close", "code": 1008})


class UsageSandboxCleanupTests(unittest.TestCase):
    """Supplement: usage_sandbox must survive Errno 39 (Directory not empty)
    on temp-dir removal — a straggling writer must not break the sandbox
    exit or mask the test outcome."""

    def test_transient_err39_is_retried_and_the_dir_gone(self):
        old_data = config.DATA_DIR
        real_cleanup = tempfile.TemporaryDirectory.cleanup
        attempts = {"n": 0}

        def flaky(self):
            attempts["n"] += 1
            if attempts["n"] < 3:
                raise OSError(39, "Directory not empty")
            return real_cleanup(self)

        with mock.patch.object(tempfile.TemporaryDirectory, "cleanup", flaky):
            with usage_sandbox() as (_usage, root):
                pass
        self.assertGreaterEqual(attempts["n"], 3)
        self.assertEqual(config.DATA_DIR, old_data)
        self.assertFalse(root.exists())

    def test_permanent_err39_leaves_the_sandbox_alive_with_a_warning(self):
        old_data = config.DATA_DIR
        stderr = io.StringIO()
        with mock.patch.object(tempfile.TemporaryDirectory, "cleanup",
                               side_effect=OSError(39, "Directory not empty")),\
                redirect_stderr(stderr):
            with usage_sandbox() as (_usage, root):
                pass
        # no exception escaped the sandbox and the config was restored; the
        # directory is warned about instead of being fatal
        self.assertEqual(config.DATA_DIR, old_data)
        self.assertIn(str(root), stderr.getvalue())
        shutil.rmtree(root, ignore_errors=True)


if __name__ == "__main__":
    unittest.main(verbosity=2)
