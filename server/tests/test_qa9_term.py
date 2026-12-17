#!/usr/bin/env python3
"""QA-9: the term split (G2) and the client window on BoundedQueue (F3).

- the term.py facade keeps every public name app.py and the tests use
  (TermSession, the errors, create/get/list/kill/restart, close_all,
  run_session) and resolves create_session through its OWN namespace — the
  K6 threadpool test in test_qa3 patches term.create_session and depends
  on it;
- the session lifecycle is unchanged: close_all() closes and sweeps every
  registered session, tolerates a single failure and is idempotent (the
  _FakeSession pattern of test_qa7_control.py::CloseAllTests), one real
  create/get/kill cycle runs through the facade;
- the _Client output window keeps its behaviour on BoundedQueue: the byte
  budget drops the oldest data (logged once), oversized pushes are
  truncated before the queue, the chunk cap keeps the frame count down,
  control frames and the close sentinel ride pinned, frame order survives.

Только stdlib unittest; сети нет. Реальный pty — один короткий живой прогон
(create/get/kill), остальное на фейках и без sleep-гонок: отправитель
ждёт свой close-сентинел, фейковый транспорт не зависает.
"""
import asyncio
import json
import os
import threading
import unittest
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

import config  # noqa: E402
import term  # noqa: E402
import term_client  # noqa: E402
import term_registry  # noqa: E402
import term_session  # noqa: E402
from collectors._util import BoundedQueue  # noqa: E402
from fastapi.concurrency import run_in_threadpool  # noqa: E402

_CLOSE = term_client._CLOSE


# ---------------------------------------------------------------- the facade
class FacadeTests(unittest.TestCase):
    """term.py must keep exporting everything app.py and the tests use."""

    def test_facade_exports_the_public_names(self):
        for name in ("TermSession", "TermError", "TermLimitError", "TermNotFound",
                     "create_session", "get_session", "list_sessions",
                     "kill_session", "restart_session", "close_all",
                     "run_session"):
            self.assertTrue(hasattr(term, name), f"term.{name} is gone")

    def test_error_hierarchy(self):
        self.assertTrue(issubclass(term.TermLimitError, term.TermError))
        self.assertTrue(issubclass(term.TermNotFound, term.TermError))
        self.assertTrue(issubclass(term.TermError, RuntimeError))

    def test_facade_shares_the_registry_objects(self):
        # the tests and app.py mutate term._SESSIONS in place and the app
        # patches term.kill_session/restart_session: the facade must expose
        # the VERY objects the registry modules use, not copies
        self.assertIs(term._SESSIONS, term_session._SESSIONS)
        self.assertIs(term._session_lock, term_session._session_lock)
        self.assertIs(term.create_session, term_registry.create_session)
        self.assertIs(term.close_all, term_registry.close_all)

    def test_run_session_creates_the_session_through_the_facade_namespace(self):
        # the K6 contract: run_session resolves create_session in term.py's
        # namespace, so patching term.create_session replaces it (the qa3
        # threadpool test depends on that) — and the creation runs off the
        # event loop, in the threadpool
        main_thread = threading.current_thread()
        seen = []

        class FakeWS:
            def __init__(self):
                self.sent = []
                self.closed = False

            async def accept(self):
                pass

            async def send_text(self, text):
                self.sent.append(text)

            async def send_bytes(self, data):
                pass

            async def close(self, code=1000, reason=None):
                self.closed = True

            async def receive(self):
                return {"type": "websocket.disconnect", "code": 1000}

        def spy_create(loop):
            seen.append(threading.current_thread())
            raise term.TermError("boom")

        ws = FakeWS()
        with mock.patch.object(term, "create_session", spy_create):
            asyncio.run(term.run_session(ws, None))
        self.assertTrue(seen, "create_session was never called")
        for thread in seen:
            self.assertIsNot(thread, main_thread,
                             "create_session ran on the event loop")
        self.assertEqual(len(ws.sent), 1)
        frame = json.loads(ws.sent[0])
        self.assertEqual(frame["type"], "error")
        self.assertIn("boom", frame["error"])
        self.assertTrue(ws.closed)


# ------------------------------------------------------- the client window
class _RecordingWS:
    """A WebSocket stand-in that records the frame order (never suspends:
    the sender task runs deterministically, no sleeps are needed)."""

    def __init__(self, fail_sends=False):
        self.frames = []  # ("text", str) / ("bytes", bytes), in order
        self.close_calls = 0
        self.fail_sends = fail_sends

    async def send_text(self, text):
        if self.fail_sends:
            raise RuntimeError("transport gone")
        self.frames.append(("text", text))

    async def send_bytes(self, data):
        if self.fail_sends:
            raise RuntimeError("transport gone")
        self.frames.append(("bytes", data))

    async def close(self):
        self.close_calls += 1


class ClientWindowTests(unittest.TestCase):
    """The _Client window on BoundedQueue: budget, chunk cap, pinned
    sentinel, dropped flag, frame order."""

    def _client(self):
        """One _Client on the current loop with a fresh fake transport.

        Budget constants are patched by the caller around asyncio.run: the
        queue is built from _OUT_MAX_BYTES in __init__ and push() re-reads
        them on every call."""
        ws = _RecordingWS()
        return term_client._Client(ws, asyncio.get_running_loop()), ws

    def test_frame_order_survives_the_queue(self):
        async def scenario():
            client, ws = self._client()
            self.assertIsInstance(client._outq, BoundedQueue)
            client.push(b"one")
            client.push("ctl")
            client.push(b"three")
            client.request_close("bye")
            await client._sender
            self.assertEqual(ws.frames, [("bytes", b"one"), ("text", "ctl"),
                                         ("bytes", b"three"), ("text", "bye")])
            self.assertEqual(ws.close_calls, 1)
            self.assertFalse(client.dropped)

        asyncio.run(scenario())

    def test_byte_budget_drops_oldest_and_logs_once(self):
        async def scenario():
            client, ws = self._client()
            client.push(b"a" * 60)
            self.assertEqual(client._outq.bytes, 60)
            with self.assertLogs("rig-web.term", level="WARNING") as logs:
                client.push(b"b" * 60)  # 120 > 100: the oldest data drops
                self.assertTrue(client.dropped)
                client.push(b"c" * 60)  # drops again: no second warning
            self.assertEqual(len(logs.records), 1)
            self.assertIn("dropping oldest output", logs.records[0].getMessage())
            self.assertEqual(client._outq.snapshot(), [b"c" * 60])
            self.assertEqual(client._outq.bytes, 60)
            client.request_close(None)
            await client._sender
            self.assertEqual(ws.frames, [("bytes", b"c" * 60)])
            self.assertEqual(ws.close_calls, 1)

        with mock.patch.object(term_client, "_OUT_MAX_BYTES", 100):
            asyncio.run(scenario())

    def test_oversized_push_is_truncated_before_the_queue(self):
        # the BoundedQueue caller contract: truncate to the fresh tail
        # BEFORE the push, or the item would evict itself
        async def scenario():
            payload = b"0123456789" * 25  # 250 bytes against a 100 budget
            client, ws = self._client()
            client.push(payload)
            tail = payload[-100:]
            self.assertEqual(client._outq.snapshot(), [tail])
            self.assertEqual(client._outq.bytes, 100)
            client.request_close(None)
            await client._sender
            self.assertEqual(ws.frames, [("bytes", tail)])

        with mock.patch.object(term_client, "_OUT_MAX_BYTES", 100):
            asyncio.run(scenario())

    def test_pinned_frames_survive_byte_eviction(self):
        # control frames ride pinned: the budget evicts the DATA, never
        # the pinned frame in front of it
        async def scenario():
            client, ws = self._client()
            client.push("ctl")        # pinned str
            client.push(b"d" * 40)    # 43 <= 50
            client.push(b"e" * 40)    # 83 > 50: the middle data drops
            self.assertEqual(client._outq.snapshot(), ["ctl", b"e" * 40])
            self.assertTrue(client.dropped)
            client.request_close(None)
            await client._sender
            self.assertEqual(ws.frames, [("text", "ctl"), ("bytes", b"e" * 40)])
            self.assertEqual(ws.close_calls, 1)

        with mock.patch.object(term_client, "_OUT_MAX_BYTES", 50):
            asyncio.run(scenario())

    def test_chunk_cap_keeps_the_newest_frames(self):
        async def scenario():
            client, ws = self._client()
            for i in range(10):
                client.push(bytes([i]))
                self.assertLessEqual(len(client._outq), 3)
            # the chunk cap never sets the dropped flag (as before)
            self.assertFalse(client.dropped)
            self.assertEqual(client._outq.snapshot(),
                             [bytes([7]), bytes([8]), bytes([9])])
            client.request_close("bye")
            await client._sender
            self.assertEqual(ws.frames, [("bytes", bytes([7])),
                                         ("bytes", bytes([8])),
                                         ("bytes", bytes([9])),
                                         ("text", "bye")])
            self.assertEqual(ws.close_calls, 1)

        with mock.patch.object(term_client, "_OUT_QUEUE_MAX", 3):
            asyncio.run(scenario())

    def test_close_sentinel_is_last_and_late_pushes_are_ignored(self):
        async def scenario():
            client, ws = self._client()
            client.push(b"data")
            client.request_close("bye")
            client.push(b"ignored")  # the queue is locked after the close
            self.assertEqual(client._outq.snapshot(), [b"data", "bye", _CLOSE])
            await client._sender
            self.assertEqual(ws.frames, [("bytes", b"data"), ("text", "bye")])
            self.assertEqual(ws.close_calls, 1)

        asyncio.run(scenario())

    def test_pinned_control_text_rides_over_the_byte_budget(self):
        # the close sequence is pinned end to end: even a control text
        # larger than the whole budget evicts data, never the sentinel
        async def scenario():
            client, ws = self._client()
            client.push(b"d" * 40)
            client.request_close("x" * 60)  # the text alone exceeds the budget
            self.assertEqual(client._outq.snapshot(), ["x" * 60, _CLOSE])
            await client._sender
            self.assertEqual(ws.frames, [("text", "x" * 60)])
            self.assertEqual(ws.close_calls, 1)

        with mock.patch.object(term_client, "_OUT_MAX_BYTES", 50):
            asyncio.run(scenario())

    def test_keepalive_rides_the_same_queue(self):
        async def scenario():
            client, ws = self._client()
            client.push(b"x")
            self.assertTrue(await client.keepalive())
            client.request_close(None)
            self.assertFalse(await client.keepalive())  # the close is queued
            self.assertEqual(ws.frames, [])  # the sender has not run yet
            await client._sender
            self.assertEqual(ws.frames, [("bytes", b"x"), ("bytes", b"")])
            self.assertEqual(ws.close_calls, 1)

        asyncio.run(scenario())

    def test_queued_bytes_account_for_utf8_text(self):
        async def scenario():
            client, ws = self._client()
            client.push("привет")  # 6 chars, 12 bytes in utf-8
            self.assertEqual(client._outq.bytes, 12)
            client.push(b"12345")
            self.assertEqual(client._outq.bytes, 17)
            client.request_close(None)
            await client._sender
            self.assertEqual(client._outq.bytes, 0)  # popleft accounting
            self.assertEqual(ws.frames, [("text", "привет"),
                                         ("bytes", b"12345")])

        asyncio.run(scenario())

    def test_a_dead_transport_detaches_the_client(self):
        async def scenario():
            ws = _RecordingWS(fail_sends=True)
            client = term_client._Client(ws, asyncio.get_running_loop())
            client.push(b"data")
            client.request_close("bye")
            await client._sender  # the first send fails: the sender stops
            self.assertEqual(ws.frames, [])  # "bye" never reached the socket
            self.assertEqual(ws.close_calls, 1)  # the finally still closes

        asyncio.run(scenario())


# ------------------------------------------------------- the session table
class _FakeSession:
    """The CloseAllTests pattern from test_qa7_control.py: a session
    stand-in that unregisters itself under the shared lock."""

    def __init__(self, sid: int, fail: bool = False):
        self.sid = sid
        self.fail = fail
        self.closed = False
        self.close_calls = 0
        self.sweep_calls = 0
        self.exit_texts: list = []

    def close(self, exit_text=None):
        self.close_calls += 1
        self.exit_texts.append(exit_text)
        if self.fail:
            raise RuntimeError("boom")
        self.closed = True
        with term._session_lock:
            term._SESSIONS.pop(self.sid, None)

    def _sweep_session_jobs(self):
        self.sweep_calls += 1


class RegistryLifecycleTests(unittest.TestCase):
    """create/close/sweep through the facade must behave exactly as before
    the split (the qa7_control CloseAllTests semantics, re-covered here)."""

    def setUp(self):
        self._saved = dict(term._SESSIONS)
        term._SESSIONS.clear()
        self.addCleanup(self._restore)

    def _restore(self):
        term._SESSIONS.clear()
        term._SESSIONS.update(self._saved)

    def test_empty_registry_is_safe(self):
        term.close_all()  # не падает

    def test_close_all_closes_and_sweeps_every_session(self):
        a = _FakeSession(1)
        b = _FakeSession(2)
        term._SESSIONS[1] = a
        term._SESSIONS[2] = b
        term.close_all()
        self.assertEqual((a.close_calls, b.close_calls), (1, 1))
        self.assertEqual((a.sweep_calls, b.sweep_calls), (1, 1))
        self.assertEqual(term._SESSIONS, {})
        # клиентам уходит exit-фрейм (те же действия, что и у kill_session)
        self.assertEqual(json.loads(a.exit_texts[0]), {"type": "exit"})

    def test_close_all_is_idempotent(self):
        a = _FakeSession(1)
        term._SESSIONS[1] = a
        term.close_all()
        term.close_all()  # реестр уже пуст: повтор — no-op
        self.assertEqual(a.close_calls, 1)
        self.assertEqual(a.sweep_calls, 1)

    def test_close_all_single_failure_keeps_the_rest(self):
        bad = _FakeSession(1, fail=True)
        good = _FakeSession(2)
        term._SESSIONS[1] = bad
        term._SESSIONS[2] = good
        term.close_all()  # не должно бросить
        self.assertEqual(good.close_calls, 1)
        self.assertEqual(good.sweep_calls, 1)
        self.assertEqual(bad.sweep_calls, 0)  # close() упал — sweep пропущен
        # неудачная сессия остаётся в реестре: следующий вызов повторит
        term.close_all()
        self.assertEqual(bad.close_calls, 2)

    def test_list_and_get_sessions(self):
        s = _FakeSession(5)
        term._SESSIONS[5] = s
        self.assertEqual(term.list_sessions(), [{"id": 5, "alive": True}])
        self.assertIs(term.get_session(5), s)
        self.assertIsNone(term.get_session(999))
        s.closed = True
        self.assertEqual(term.list_sessions(), [{"id": 5, "alive": False}])
        self.assertIsNone(term.get_session(5))  # закрытая сессия не видна

    def test_kill_session_closes_and_forgets(self):
        s = _FakeSession(7)
        term._SESSIONS[7] = s
        self.assertTrue(term.kill_session(7))
        self.assertEqual(s.close_calls, 1)
        self.assertEqual(json.loads(s.exit_texts[0]), {"type": "exit"})
        self.assertNotIn(7, term._SESSIONS)
        self.assertFalse(term.kill_session(7))  # already gone

    def test_create_session_respects_the_limit_without_forking(self):
        # the reservation check runs before TermSession is built: at the
        # limit create_session raises TermLimitError and starts nothing
        term._SESSIONS[1] = _FakeSession(1)
        with mock.patch.object(config, "MAX_TERM_SESSIONS", 1):
            with self.assertRaises(term.TermLimitError):
                term.create_session(None)
        self.assertEqual(list(term._SESSIONS), [1])
        self.assertEqual(term_session._session_starting, 0)  # ничего не зависло


class RealSessionTests(unittest.TestCase):
    """One real create/get/kill cycle through the facade: the split must
    not change the session lifecycle (qa3 covers the full WS path on top)."""

    def setUp(self):
        self._saved = dict(term._SESSIONS)
        term._SESSIONS.clear()
        self.addCleanup(self._restore)

    def _restore(self):
        term.close_all()  # подчистить живые сессии, если тест оборвался
        term._SESSIONS.clear()
        term._SESSIONS.update(self._saved)

    def test_create_get_kill_cycle(self):
        async def scenario():
            loop = asyncio.get_running_loop()
            # pty.fork + threads — блокирующая работа: как в проде, из
            # threadpool (SHELL=/bin/sh, как в qa3 — без профильных скриптов)
            with mock.patch.dict(os.environ, {"SHELL": "/bin/sh"}):
                sid = await run_in_threadpool(term.create_session, loop)
                session = term.get_session(sid)
                self.assertIsInstance(session, term.TermSession)
                self.assertEqual(term.list_sessions(),
                                 [{"id": sid, "alive": True}])
                await run_in_threadpool(term.kill_session, sid)
                # close() синхронный: флаг и съём с учёта — без гонок
                self.assertIsNone(term.get_session(sid))
                self.assertNotIn(sid, term._SESSIONS)
                self.assertTrue(session.closed)

        asyncio.run(scenario())


if __name__ == "__main__":
    unittest.main()
