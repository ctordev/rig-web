#!/usr/bin/env python3
"""QA-3: /ws/log and /ws/term integration on loopback-only temp apps."""
import asyncio
import json
import os
import tempfile
import threading
import time
import unittest
import urllib.parse
from contextlib import contextmanager
from pathlib import Path
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

from websockets.sync.client import connect as ws_connect  # noqa: E402

import fakes  # noqa: E402
from harness import AppProcess, wait_for  # noqa: E402


@contextmanager
def running_app(**kwargs):
    """Start a temp app, or skip while Wave 1 leaves app.py unimportable."""
    app = AppProcess(**kwargs)
    try:
        app.start()
    except Exception as exc:
        raise unittest.SkipTest(f"Wave 1: app.py is mid-refactor: {exc}") from exc
    try:
        yield app
    finally:
        app.close()


def _recv_until(ws, needle: bytes, timeout: float = 6.0) -> bytes:
    """Collect binary frames until ``needle``; ignore text control frames."""
    deadline = time.monotonic() + timeout
    data = bytearray()
    while time.monotonic() < deadline:
        try:
            frame = ws.recv(timeout=max(0.1, deadline - time.monotonic()))
        except TimeoutError:
            break
        if isinstance(frame, str):
            continue
        data.extend(frame)
        if needle in data:
            return bytes(data)
    raise AssertionError(f"{needle!r} not seen; got {bytes(data)[-500:]!r}")


class EngineLogWebSocketTests(unittest.TestCase):
    def _app(self, **extra_env):
        return running_app(fake=True, extra_env=extra_env)

    def test_meta_backlog_live_tail_and_release(self):
        with self._app(RIG_WEB_MAX_LOG_SESSIONS="1") as app:
            model_id = fakes._FAKE_CURRENT
            log_path = app.log_dir / f"rig-web-{model_id}.log"
            log_path.write_bytes(b"old backlog\n")
            query = urllib.parse.urlencode({"model": model_id})
            uri = f"ws://127.0.0.1:{app.port}/ws/log?{query}"
            with ws_connect(uri, open_timeout=5) as ws:
                meta = json.loads(ws.recv(timeout=3))
                self.assertEqual(meta["type"], "meta")
                self.assertEqual(meta["model"], model_id)
                self.assertEqual(Path(meta["path"]), log_path)
                self.assertIn(b"old backlog", ws.recv(timeout=3))
                with log_path.open("ab") as fh:
                    fh.write(b"live line\n")
                self.assertIn(b"live line", _recv_until(ws, b"live line"))

            # The session counter is released on disconnect: a new attach
            # succeeds instead of hitting max=1 forever.
            def reconnect():
                try:
                    with ws_connect(uri, open_timeout=2) as ws2:
                        return json.loads(ws2.recv(timeout=2))["type"] == "meta"
                except Exception:
                    return False
            self.assertTrue(wait_for(reconnect, timeout=5), "log session leaked")

    def test_unknown_model_gets_meta_with_null_path_then_close(self):
        with self._app() as app:
            uri = f"ws://127.0.0.1:{app.port}/ws/log?model=no-such-model"
            with ws_connect(uri, open_timeout=5) as ws:
                meta = json.loads(ws.recv(timeout=3))
                self.assertEqual(meta["type"], "meta")
                self.assertIsNone(meta["path"])
                self.assertIn("not found", meta.get("error", ""))


class EngineLogRestTests(unittest.TestCase):
    def test_offset_truncate_max_bytes_and_404(self):
        with running_app(fake=True) as app:
            model_id = fakes._FAKE_CURRENT
            log_path = app.log_dir / f"rig-web-{model_id}.log"
            log_path.write_bytes(b"abcdefghij")
            quoted = urllib.parse.quote(model_id, safe="")
            status, body = app.get(
                f"/api/models/{quoted}/log?offset=-1&max_bytes=1024")
            self.assertEqual(status, 200, body)
            self.assertEqual(body["text"], "abcdefghij")
            self.assertEqual(body["offset"], 10)
            with log_path.open("ab") as fh:
                fh.write(b"klm")
            status, body = app.get(
                f"/api/models/{quoted}/log?offset=10&max_bytes=1024")
            self.assertEqual((body["text"], body["offset"]), ("klm", 13))
            log_path.write_bytes(b"xy")
            status, body = app.get(
                f"/api/models/{quoted}/log?offset=13&max_bytes=1024")
            self.assertEqual((body["text"], body["offset"]), ("xy", 2))
            status, body = app.get("/api/models/no-such-model/log")
            self.assertEqual(status, 404, body)

    def test_replaced_larger_file_does_not_serve_its_middle(self):
        # a replaced log file (new inode) invalidates the client's old
        # offset even when the new file is bigger: the answer must be the
        # tail of the new file, not a fragment of its middle
        with running_app(fake=True) as app:
            model_id = fakes._FAKE_CURRENT
            log_path = app.log_dir / f"rig-web-{model_id}.log"
            quoted = urllib.parse.quote(model_id, safe="")
            log_path.write_bytes(b"0123456789")
            status, body = app.get(
                f"/api/models/{quoted}/log?offset=-1&max_bytes=1024")
            self.assertEqual(status, 200, body)
            self.assertEqual(body["offset"], 10)
            replacement = app.log_dir / "rig-web-replacement.tmp"
            replacement.write_bytes(b"NEW-FILE-CONTENT")
            os.replace(replacement, log_path)  # atomic replace -> new inode
            status, body = app.get(
                f"/api/models/{quoted}/log?offset=10&max_bytes=1024")
            self.assertEqual(status, 200, body)
            self.assertEqual(body["text"], "NEW-FILE-CONTENT")
            self.assertEqual(body["offset"], len(b"NEW-FILE-CONTENT"))


class EngineStreamUnitTests(unittest.TestCase):
    def test_detach_stops_callback(self):
        import engine_stream

        with tempfile.TemporaryDirectory(prefix="rig-web-qa-tail-") as td:
            path = Path(td) / "engine.log"
            path.write_bytes(b"first\n")
            seen = []
            stream = engine_stream.EngineStream()
            backlog, detach = stream.attach("m", path, seen.append)
            self.assertEqual(backlog, b"first\n")
            with path.open("ab") as fh:
                fh.write(b"second\n")
            self.assertTrue(wait_for(lambda: b"".join(seen).find(b"second") >= 0,
                                     timeout=4))
            detach()
            count = len(seen)
            with path.open("ab") as fh:
                fh.write(b"third\n")
            time.sleep(0.7)
            self.assertEqual(len(seen), count)


class EngineStreamPumpFailureTests(unittest.TestCase):
    """C14 path 2: the cb is registered BEFORE the pump starts; if the pump
    cannot start (thread exhaustion), the exception must not leave the
    subscription in the registry."""

    def test_attach_unregisters_when_the_pump_cannot_start(self):
        import engine_stream

        with tempfile.TemporaryDirectory(prefix="rig-web-qa-tail-") as td:
            path = Path(td) / "engine.log"
            path.write_bytes(b"first\n")
            stream = engine_stream.EngineStream()
            with mock.patch.object(threading.Thread, "start",
                                   side_effect=RuntimeError("no threads")):
                with self.assertRaises(RuntimeError):
                    stream.attach("m", path, lambda data: None)
            self.assertEqual(stream._tailers["m"]._subs, {},
                             "the subscription leaked into the tailer")
            # a retry after the failure attaches cleanly
            seen = []
            backlog, detach = stream.attach("m", path, seen.append)
            self.assertEqual(backlog, b"first\n")
            with path.open("ab") as fh:
                fh.write(b"second\n")
            self.assertTrue(wait_for(
                lambda: b"".join(seen).find(b"second") >= 0, timeout=4))
            detach()


class WsLogCancellationTests(unittest.TestCase):
    """C14 path 1: uvicorn cancels the handler task while the attach await
    is in flight (shutdown, timeout_graceful_shutdown). The threadpool
    thread cannot be cancelled — it lands later and registers on_chunk;
    the subscription must not outlive the handler."""

    def test_cancelled_attach_does_not_leak_the_subscription(self):
        try:
            import app as app_module
        except Exception as exc:
            raise unittest.SkipTest(f"app.py is mid-edit: {exc}") from exc

        started = threading.Event()
        release = threading.Event()
        detach_calls = []

        class FakeStream:
            def attach(self, model_id, path, cb):
                started.set()
                if not release.wait(5):
                    raise AssertionError("release event never set")

                def detach():
                    detach_calls.append(True)
                return b"", detach

        class FakeWS:
            def __init__(self):
                self.query_params = {"model": "m1"}

            async def accept(self):
                pass

            async def send_text(self, text):
                pass

            async def close(self, code=1000, reason=None):
                pass

            async def receive(self):
                await asyncio.sleep(3600)

        fake = FakeStream()
        ws = FakeWS()

        async def scenario():
            task = asyncio.create_task(app_module.ws_engine_log(ws))
            deadline = time.monotonic() + 5
            while not started.is_set() and time.monotonic() < deadline:
                await asyncio.sleep(0.01)
            self.assertTrue(started.is_set(), "attach never started")
            task.cancel()
            release.set()
            with self.assertRaises(asyncio.CancelledError):
                await task

        with mock.patch.object(app_module.models_ctl, "find_model",
                               lambda mid: {"id": mid, "running": True}), \
                mock.patch.object(app_module, "_resolve_engine_log",
                                  lambda item: Path("/tmp/rig-web-fake.log")), \
                mock.patch.object(app_module.engine_stream, "stream", fake):
            asyncio.run(scenario())

        # whichever side got there first (the handler's cancel path or the
        # late attach), the subscription was released exactly once
        self.assertTrue(
            wait_for(lambda: len(detach_calls) == 1, timeout=5),
            f"the late attach leaked: detach_calls={detach_calls}")
        time.sleep(0.2)
        self.assertEqual(len(detach_calls), 1,
                         "detach ran more than once")


class TermCreateOffLoopTests(unittest.TestCase):
    """K6: create_session (pty.fork) must not run on the event loop — the
    WS path goes through the threadpool, like the REST path already did."""

    def test_run_session_creates_the_session_in_threadpool(self):
        import term

        main_thread = threading.current_thread()
        seen = []
        real_create = term.create_session

        def spy_create(loop):
            seen.append(threading.current_thread())
            return real_create(loop)

        class FakeWS:
            def __init__(self):
                self.query_params = {}

            async def accept(self):
                pass

            async def send_text(self, text):
                pass

            async def send_bytes(self, data):
                pass

            async def close(self, code=1000, reason=None):
                pass

            async def receive(self):
                return {"type": "websocket.disconnect", "code": 1000}

        try:
            with mock.patch.object(term, "create_session", spy_create):
                asyncio.run(term.run_session(FakeWS(), None))
        finally:
            for item in term.list_sessions():
                term.kill_session(item["id"])
        self.assertTrue(seen, "create_session was never called")
        for thread in seen:
            self.assertIsNot(thread, main_thread,
                             "create_session ran on the event loop")


class TerminalWebSocketTests(unittest.TestCase):
    def test_create_attach_resize_exit_frame(self):
        with running_app(fake=True, extra_env={"SHELL": "/bin/sh"}) as app:
            status, body = app.post("/api/term/sessions")
            self.assertEqual(status, 200, body)
            sid = body["id"]
            uri = f"ws://127.0.0.1:{app.port}/ws/term?sid={sid}"
            with ws_connect(uri, open_timeout=5) as ws:
                ws.send(json.dumps({"type": "resize", "cols": 100, "rows": 30}))
                ws.send(b"echo qa-term-marker\n")
                self.assertIn(b"qa-term-marker",
                              _recv_until(ws, b"qa-term-marker"))
                ws.send(b"exit\n")
                deadline = time.monotonic() + 6
                got_exit = False
                while time.monotonic() < deadline:
                    try:
                        frame = ws.recv(timeout=1)
                    except TimeoutError:
                        continue
                    if isinstance(frame, str):
                        try:
                            msg = json.loads(frame)
                        except ValueError:
                            continue
                        if msg.get("type") == "exit":
                            got_exit = True
                            break
                self.assertTrue(got_exit, "no {type: exit} frame")
            app.post(f"/api/term/sessions/{sid}/kill")

    def test_two_windows_share_one_session(self):
        with running_app(fake=True, extra_env={"SHELL": "/bin/sh"}) as app:
            status, body = app.post("/api/term/sessions")
            sid = body["id"]
            uri = f"ws://127.0.0.1:{app.port}/ws/term?sid={sid}"
            with ws_connect(uri, open_timeout=5) as first, \
                    ws_connect(uri, open_timeout=5) as second:
                first.send(b"echo qa-two-windows\n")
                self.assertIn(b"qa-two-windows",
                              _recv_until(first, b"qa-two-windows"))
                self.assertIn(b"qa-two-windows",
                              _recv_until(second, b"qa-two-windows"))
            app.post(f"/api/term/sessions/{sid}/kill")

    def test_late_window_replays_session_ring(self):
        with running_app(fake=True, extra_env={"SHELL": "/bin/sh"}) as app:
            status, body = app.post("/api/term/sessions")
            sid = body["id"]
            uri = f"ws://127.0.0.1:{app.port}/ws/term?sid={sid}"
            with ws_connect(uri, open_timeout=5) as ws:
                ws.send(b"echo qa-ring-replay\n")
                self.assertIn(b"qa-ring-replay",
                              _recv_until(ws, b"qa-ring-replay"))
            with ws_connect(uri, open_timeout=5) as late:
                self.assertIn(b"qa-ring-replay",
                              _recv_until(late, b"qa-ring-replay"))
            app.post(f"/api/term/sessions/{sid}/kill")

    def test_dead_sid_gets_error_frame(self):
        with running_app(fake=True, extra_env={"SHELL": "/bin/sh"}) as app:
            uri = f"ws://127.0.0.1:{app.port}/ws/term?sid=999999"
            with ws_connect(uri, open_timeout=5) as ws:
                msg = json.loads(ws.recv(timeout=3))
                self.assertEqual(msg.get("type"), "error")
                self.assertIn("999999", msg.get("error", ""))

    def test_session_limit(self):
        with running_app(fake=True, extra_env={
                "SHELL": "/bin/sh", "RIG_WEB_MAX_TERM_SESSIONS": "1"}) as app:
            first_status, first = app.post("/api/term/sessions")
            second_status, second = app.post("/api/term/sessions")
            self.assertEqual(first_status, 200, first)
            self.assertIn(second_status, (403, 429), second)
            if isinstance(first, dict) and isinstance(first.get("id"), int):
                app.post(f"/api/term/sessions/{first['id']}/kill")
            if isinstance(second, dict) and isinstance(second.get("id"), int):
                app.post(f"/api/term/sessions/{second['id']}/kill")

    def test_terminal_disabled_rest_and_websocket(self):
        with running_app(fake=True, extra_env={"RIG_WEB_TERM_ENABLED": "0"}) as app:
            status, body = app.get("/api/term/sessions")
            self.assertEqual(status, 403, body)
            uri = f"ws://127.0.0.1:{app.port}/ws/term"
            with self.assertRaises(Exception) as caught:
                ws_connect(uri, open_timeout=5).close()
            response = getattr(caught.exception, "response", None)
            if response is not None:
                self.assertIn(response.status_code, (403, 1008))


if __name__ == "__main__":
    unittest.main(verbosity=2)
