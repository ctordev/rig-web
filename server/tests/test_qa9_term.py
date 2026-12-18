#!/usr/bin/env python3
"""The term facade and the client output window on BoundedQueue.

The term.py facade keeps every public name app.py and the tests use and
resolves create_session through its OWN namespace; the session lifecycle
is unchanged (close_all: close + sweep, one failure tolerated,
idempotent); the _Client window drops the oldest data on budget overrun,
truncates oversized pushes, pins control frames and the close sentinel.

stdlib unittest only; no network. Real pty — short live runs
(create/get/kill, output batching, closed sessions); everything else runs
on fakes, without sleep races.
"""
import asyncio
import collections
import json
import os
import tempfile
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
        for name in ("TermSession", "TermError", "TermLimitError",
                     "TermClientLimitError", "TermNotFound",
                     "create_session", "get_session", "list_sessions",
                     "kill_session", "restart_session", "close_all",
                     "run_session"):
            self.assertTrue(hasattr(term, name), f"term.{name} is gone")

    def test_error_hierarchy(self):
        self.assertTrue(issubclass(term.TermLimitError, term.TermError))
        self.assertTrue(issubclass(term.TermNotFound, term.TermError))
        self.assertTrue(issubclass(term.TermError, RuntimeError))

    def test_facade_shares_the_registry_objects(self):
        # the tests and app.py mutate these in place: the facade must
        # expose the VERY objects the registry modules use, not copies
        self.assertIs(term._SESSIONS, term_session._SESSIONS)
        self.assertIs(term._session_lock, term_session._session_lock)
        self.assertIs(term.create_session, term_registry.create_session)
        self.assertIs(term.close_all, term_registry.close_all)

    def test_run_session_creates_the_session_through_the_facade_namespace(self):
        # run_session resolves create_session in term.py's namespace, so
        # patching term.create_session replaces it; creation runs off the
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
        self.close_code = None
        self.fail_sends = fail_sends

    async def accept(self):
        pass

    async def send_text(self, text):
        if self.fail_sends:
            raise RuntimeError("transport gone")
        self.frames.append(("text", text))

    async def send_bytes(self, data):
        if self.fail_sends:
            raise RuntimeError("transport gone")
        self.frames.append(("bytes", data))

    async def close(self, code=1000, reason=None):
        self.close_calls += 1
        self.close_code = code


class ClientWindowTests(unittest.TestCase):
    """The _Client window on BoundedQueue: budget, chunk cap, pinned
    sentinel, dropped flag, frame order."""

    def _client(self):
        """One _Client on the current loop with a fresh fake transport.

        Budget constants are patched by the caller around asyncio.run:
        push() re-reads them on every call.
        """
        ws = _RecordingWS()
        return term_client._Client(ws), ws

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
            # the chunk cap never sets the dropped flag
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
            # 6 chars, 12 bytes in utf-8: any multibyte text works, the
            # glyphs themselves are not the point
            client.push("éééééé")
            self.assertEqual(client._outq.bytes, 12)
            client.push(b"12345")
            self.assertEqual(client._outq.bytes, 17)
            client.request_close(None)
            await client._sender
            self.assertEqual(client._outq.bytes, 0)  # popleft accounting
            self.assertEqual(ws.frames, [("text", "éééééé"),
                                         ("bytes", b"12345")])

        asyncio.run(scenario())

    def test_a_dead_transport_detaches_the_client(self):
        async def scenario():
            ws = _RecordingWS(fail_sends=True)
            client = term_client._Client(ws)
            client.push(b"data")
            client.request_close("bye")
            await client._sender  # the first send fails: the sender stops
            self.assertEqual(ws.frames, [])  # "bye" never reached the socket
            self.assertEqual(ws.close_calls, 1)  # the finally still closes

        asyncio.run(scenario())

    def test_ws_close_is_single_shot(self):
        # stop() and the _send_loop finally may call _close_ws together:
        # the socket gets closed exactly once
        async def scenario():
            client, ws = self._client()
            await client._close_ws()
            await client._close_ws()
            self.assertEqual(ws.close_calls, 1)

        asyncio.run(scenario())

    def test_stop_and_sender_close_the_socket_once(self):
        async def scenario():
            client, ws = self._client()
            client.push(b"data")
            await asyncio.sleep(0)  # the sender has started and waits on _wake
            client.stop()  # the detach path: cancel the sender + close the socket
            try:
                await client._sender
            except asyncio.CancelledError:
                pass
            await asyncio.sleep(0)  # stop()'s close() task finishes even with
            # the sender's finally — no second close happens
            self.assertEqual(ws.close_calls, 1)

        asyncio.run(scenario())

    def test_chunk_cap_never_drops_the_close_sentinel(self):
        async def scenario():
            client, ws = self._client()
            # the sentinel at the head of an overloaded queue: the chunk cap
            # never drops it (in the normal flow you cannot get here — push()
            # returns at once after close — this checks the backup guard)
            client._outq.push(_CLOSE, 0, pinned=True)
            with mock.patch.object(term_client, "_OUT_QUEUE_MAX", 1):
                client.push(b"y")
                self.assertIn(_CLOSE, client._outq.snapshot())
            client.request_close(None)
            await client._sender  # the sender closes on the sentinel
            self.assertEqual(ws.close_calls, 1)

        asyncio.run(scenario())


# ------------------------------------------------------- the session table
class _FakeSession:
    """A session stand-in that unregisters itself under the shared lock."""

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
    """create/close/sweep through the facade: close_all closes and sweeps,
    tolerates a single failure, is idempotent."""

    def setUp(self):
        self._saved = dict(term._SESSIONS)
        term._SESSIONS.clear()
        self.addCleanup(self._restore)

    def _restore(self):
        term._SESSIONS.clear()
        term._SESSIONS.update(self._saved)

    def test_empty_registry_is_safe(self):
        term.close_all()  # does not raise

    def test_close_all_closes_and_sweeps_every_session(self):
        a = _FakeSession(1)
        b = _FakeSession(2)
        term._SESSIONS[1] = a
        term._SESSIONS[2] = b
        term.close_all()
        self.assertEqual((a.close_calls, b.close_calls), (1, 1))
        self.assertEqual((a.sweep_calls, b.sweep_calls), (1, 1))
        self.assertEqual(term._SESSIONS, {})
        # clients get the exit frame (same as kill_session does)
        self.assertEqual(json.loads(a.exit_texts[0]), {"type": "exit"})

    def test_close_all_is_idempotent(self):
        a = _FakeSession(1)
        term._SESSIONS[1] = a
        term.close_all()
        term.close_all()  # the registry is already empty: a no-op
        self.assertEqual(a.close_calls, 1)
        self.assertEqual(a.sweep_calls, 1)

    def test_close_all_single_failure_keeps_the_rest(self):
        bad = _FakeSession(1, fail=True)
        good = _FakeSession(2)
        term._SESSIONS[1] = bad
        term._SESSIONS[2] = good
        term.close_all()  # must not raise
        self.assertEqual(good.close_calls, 1)
        self.assertEqual(good.sweep_calls, 1)
        self.assertEqual(bad.sweep_calls, 0)  # close() raised — sweep skipped
        # the failed session stays in the registry: the next call retries it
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
        self.assertIsNone(term.get_session(5))  # a closed session is invisible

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
        self.assertEqual(term_session._session_starting, 0)  # nothing left reserved


# ------------------------------------------- dead-on-arrival registration
class DeadSessionRegistrationTests(unittest.TestCase):
    """A shell that dies before registration must not produce a success id."""

    def setUp(self):
        self._saved = dict(term._SESSIONS)
        self._saved_starting = term_session._session_starting
        term._SESSIONS.clear()
        term_session._session_starting = 0
        self.addCleanup(self._restore)

    def _restore(self):
        term._SESSIONS.clear()
        term._SESSIONS.update(self._saved)
        term_session._session_starting = self._saved_starting

    class _DeadSession(_FakeSession):
        def __init__(self, sid):
            super().__init__(sid)
            self.closed = True  # died between fork and registration

    class _ExitedSession(_FakeSession):
        def __init__(self, sid):
            super().__init__(sid)
            self._exited = threading.Event()
            self._exited.set()  # reaped, close() not run yet

    def test_create_session_fails_for_a_reaped_shell(self):
        created = []

        def factory(sid, loop):
            session = self._ExitedSession(sid)
            created.append(session)
            return session

        with mock.patch.object(term_registry, "TermSession", factory):
            with self.assertRaises(term.TermError):
                term.create_session(None)
        self.assertEqual(len(created), 1)
        self.assertEqual(created[0].close_calls, 1)
        self.assertEqual(term._SESSIONS, {})
        self.assertEqual(term_session._session_starting, 0)

    def test_create_session_fails_instead_of_returning_a_dead_id(self):
        created = []

        def factory(sid, loop):
            session = self._DeadSession(sid)
            created.append(session)
            return session

        with mock.patch.object(term_registry, "TermSession", factory):
            with self.assertRaises(term.TermError):
                term.create_session(None)
        self.assertEqual(len(created), 1)
        self.assertEqual(created[0].close_calls, 1)
        self.assertEqual(term._SESSIONS, {})
        self.assertEqual(term_session._session_starting, 0)

    def test_restart_fails_instead_of_returning_a_dead_id(self):
        old = _FakeSession(1)
        term._SESSIONS[1] = old
        created = []

        def factory(sid, loop):
            session = self._DeadSession(sid)
            created.append(session)
            return session

        with mock.patch.object(term_registry, "TermSession", factory):
            with self.assertRaises(term.TermError):
                term.restart_session(1, None)
        self.assertEqual(old.close_calls, 1)  # the old session was replaced
        self.assertEqual(len(created), 1)
        self.assertEqual(created[0].close_calls, 1)
        self.assertNotIn(1, term._SESSIONS)
        self.assertEqual(term_session._session_starting, 0)


# --------------------------------------------------- per-session client limit
class AttachLimitTests(unittest.TestCase):
    """The number of WS clients per session is capped
    (RIG_WEB_MAX_TERM_CLIENTS): the check runs BEFORE _Client is created,
    the refusal is TermClientLimitError (error frame and code 1013 from
    run_session), with neither a queue nor a sender task started."""

    def _bare_session(self) -> term_session.TermSession:
        """A session without fork: attach touches only registry fields."""
        session = term_session.TermSession.__new__(term_session.TermSession)
        session.sid = 42
        session.closed = False
        session._ring = collections.deque()
        session._clients = []
        session._clients_lock = threading.Lock()
        return session

    def test_limit_refuses_before_creating_a_client(self):
        async def scenario():
            session = self._bare_session()
            with mock.patch.object(term_session, "_MAX_TERM_CLIENTS", 1):
                client = session.attach(_RecordingWS())
                self.assertEqual(len(session._clients), 1)
                refused = _RecordingWS()
                with mock.patch.object(term_session, "_Client") as ctor:
                    with self.assertRaises(term_session.TermClientLimitError):
                        session.attach(refused)
                    # the refusal creates neither a queue nor a sender task
                    ctor.assert_not_called()
                self.assertEqual(len(session._clients), 1)
                self.assertFalse(refused.close_calls)  # attach does not touch the socket
            session.detach(client)

        asyncio.run(scenario())

    def test_run_session_refuses_with_error_frame_and_1013(self):
        async def scenario():
            session = self._bare_session()
            term._SESSIONS[42] = session
            self.addCleanup(term._SESSIONS.pop, 42, None)
            with mock.patch.object(term_session, "_MAX_TERM_CLIENTS", 1):
                holder = session.attach(_RecordingWS())  # the only slot is taken
                ws = _RecordingWS()
                await term.run_session(ws, 42)
                self.assertEqual(len(ws.frames), 1)
                self.assertEqual(ws.frames[0][0], "text")
                frame = json.loads(ws.frames[0][1])
                self.assertEqual(frame["type"], "error")
                self.assertEqual(frame["code"], 429)
                self.assertIn("terminal windows", frame["error"])
                self.assertEqual(ws.close_code, 1013)
            session.detach(holder)

        asyncio.run(scenario())


# ------------------------------------------------------------ output batching
def _quiet_shell() -> str:
    """Path to a "shell" script that prints nothing and never exits on its
    own: a live pty session without prompt noise in the output ring."""
    fd, path = tempfile.mkstemp(prefix="rig-web-quiet-shell-")
    with os.fdopen(fd, "w") as fh:
        fh.write("#!/bin/sh\nexec sleep 30\n")
    os.chmod(path, 0o755)
    return path


class OutputBatchingTests(unittest.TestCase):
    """The reader thread hands pty output to the loop in bounded batches: at
    most one callback queued on the loop, dispatch by volume or by time."""

    def setUp(self):
        self._saved = dict(term._SESSIONS)
        term._SESSIONS.clear()
        self.addCleanup(self._restore)
        self._shell = _quiet_shell()
        self.addCleanup(os.unlink, self._shell)

    def _restore(self):
        term.close_all()  # clean up live sessions if the test bailed out
        term._SESSIONS.clear()
        term._SESSIONS.update(self._saved)

    def test_many_chunks_come_as_one_batch(self):
        async def scenario():
            loop = asyncio.get_running_loop()
            with mock.patch.dict(os.environ, {"SHELL": self._shell}):
                sid = await run_in_threadpool(term.create_session, loop)
            session = term.get_session(sid)
            with mock.patch.object(term_session, "_DISPATCH_BATCH_BYTES", 100):
                for _ in range(50):
                    session._queue_output(b"x")
                # still on the loop thread: no callback has run yet
                self.assertEqual(len(session._ring), 0)
                self.assertEqual(session._out_buf_bytes, 50)
                self.assertTrue(session._out_sched)
                await asyncio.sleep(0)  # yield to the loop: the batch goes to _dispatch
                # 50 chunks — ONE ring entry, not fifty
                self.assertEqual(session._ring_bytes, 50)
                self.assertEqual(len(session._ring), 1)
                self.assertEqual(session._ring[0], b"x" * 50)
                self.assertFalse(session._out_sched)

        asyncio.run(scenario())

    def test_batch_keeps_order_and_reaches_clients(self):
        async def scenario():
            loop = asyncio.get_running_loop()
            with mock.patch.dict(os.environ, {"SHELL": self._shell}):
                sid = await run_in_threadpool(term.create_session, loop)
            session = term.get_session(sid)
            ws = _RecordingWS()
            client = session.attach(ws)
            with mock.patch.object(term_session, "_DISPATCH_BATCH_BYTES", 1000):
                session._queue_output(b"abc")
                session._queue_output(b"def")
                await asyncio.sleep(0)
            # the batch reached the client as one block, chunk order preserved
            # (the sender may have already drained the queue — both paths count)
            queued = client._outq.snapshot()
            sent = [data for kind, data in ws.frames if kind == "bytes"]
            self.assertEqual(queued + sent, [b"abcdef"])
            session.detach(client)

        asyncio.run(scenario())


# ------------------------------------------- registration of a closed session
class ClosedSessionRegistrationTests(unittest.TestCase):
    """Registration and close must not leave a dead entry: a session that
    died before registration never enters the registry, and a repeat
    close() (and close_all()) still removes the entry from it."""

    def setUp(self):
        self._saved = dict(term._SESSIONS)
        term._SESSIONS.clear()
        self.addCleanup(self._restore)
        self._shell = _quiet_shell()
        self.addCleanup(os.unlink, self._shell)

    def _restore(self):
        term.close_all()  # clean up live sessions if the test bailed out
        term._SESSIONS.clear()
        term._SESSIONS.update(self._saved)

    def test_repeat_close_still_unregisters(self):
        async def scenario():
            loop = asyncio.get_running_loop()
            with mock.patch.dict(os.environ, {"SHELL": self._shell}):
                sid = await run_in_threadpool(term.create_session, loop)
            session = term.get_session(sid)
            session.close()
            self.assertNotIn(sid, term._SESSIONS)
            # a stale entry (a closed session made it into the registry): the
            # repeat close() must remove it, not exit on the early flag
            term._SESSIONS[sid] = session
            session.close()
            self.assertNotIn(sid, term._SESSIONS)

        asyncio.run(scenario())

    def test_finish_reservation_skips_a_closed_session(self):
        async def scenario():
            loop = asyncio.get_running_loop()
            with mock.patch.dict(os.environ, {"SHELL": self._shell}):
                sid = await run_in_threadpool(term.create_session, loop)
            session = term.get_session(sid)
            session.close()
            self.assertNotIn(sid, term._SESSIONS)
            # race: _finish_session_reservation runs only AFTER close()
            term_session._finish_session_reservation(sid, session)
            self.assertNotIn(sid, term._SESSIONS)
            self.assertEqual(term_session._session_starting, 0)

        asyncio.run(scenario())

    def test_close_all_clears_a_stale_closed_entry(self):
        async def scenario():
            loop = asyncio.get_running_loop()
            with mock.patch.dict(os.environ, {"SHELL": self._shell}):
                sid = await run_in_threadpool(term.create_session, loop)
            session = term.get_session(sid)
            session.close()
            term._SESSIONS[sid] = session  # a stale entry
            term.close_all()  # teardown must remove it, not skip it
            self.assertNotIn(sid, term._SESSIONS)
            self.assertEqual(term.list_sessions(), [])

        asyncio.run(scenario())


class RealSessionTests(unittest.TestCase):
    """One real create/get/kill cycle through the facade."""

    def setUp(self):
        self._saved = dict(term._SESSIONS)
        term._SESSIONS.clear()
        self.addCleanup(self._restore)

    def _restore(self):
        term.close_all()  # clean up live sessions if the test bailed out
        term._SESSIONS.clear()
        term._SESSIONS.update(self._saved)

    def test_create_get_kill_cycle(self):
        async def scenario():
            loop = asyncio.get_running_loop()
            # pty.fork + threads are blocking work: as in production, from
            # the threadpool (SHELL=/bin/sh — no profile scripts)
            with mock.patch.dict(os.environ, {"SHELL": "/bin/sh"}):
                sid = await run_in_threadpool(term.create_session, loop)
                session = term.get_session(sid)
                self.assertIsInstance(session, term.TermSession)
                self.assertEqual(term.list_sessions(),
                                 [{"id": sid, "alive": True}])
                await run_in_threadpool(term.kill_session, sid)
                # close() is synchronous: the flag and the unregistration
                # happen without races
                self.assertIsNone(term.get_session(sid))
                self.assertNotIn(sid, term._SESSIONS)
                self.assertTrue(session.closed)

        asyncio.run(scenario())


if __name__ == "__main__":
    unittest.main()
