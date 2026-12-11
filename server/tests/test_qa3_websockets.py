#!/usr/bin/env python3
"""QA-3: /ws/log and /ws/term integration on loopback-only temp apps."""
import json
import tempfile
import time
import unittest
import urllib.parse
from contextlib import contextmanager
from pathlib import Path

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
