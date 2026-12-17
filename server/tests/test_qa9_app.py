#!/usr/bin/env python3
"""QA-9: the app-zone wave-2 changes (phase 2, wave 2).

G1: the middleware stack moved verbatim to server/middleware.py — app.py
re-exports the same classes and the foreign-peer / cross-site / Host
allowlist behaviour is unchanged through the real ASGI stack.  F5: the
model-list failure log rides Throttled with the 30 s cadence preserved.
D5: /api/models carries the rolling speeds — success shape, list-failure
fallback and journal-unavailable -> [] (degradation, never a 500).  F3:
the /ws/log offer queue is a BoundedQueue — the first drop is logged once
with the eviction count and keep_last guards a lone oversized chunk.
Stdlib unittest only, no network, no prod; the async cases are driven by
events and bounded polls, never sleep races.
"""
import asyncio
import json
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

import middleware  # noqa: E402
from collectors import usage_stats  # noqa: E402
from collectors._util import Throttled  # noqa: E402
from harness import (  # noqa: E402
    call_asgi,
    http_asgi,
    http_scope,
    usage_sandbox,
    ws_scope,
)

import app as app_module  # noqa: E402


class _FakeClock:
    """Injectable monotonic clock: advance() moves time without sleeping."""

    def __init__(self, now: float = 1000.0):
        self.now = float(now)

    def __call__(self) -> float:
        return self.now

    def advance(self, dt: float) -> None:
        self.now += dt


def _raise(exc):
    """A replacement callable that always raises ``exc``."""
    def call(*args, **kwargs):
        raise exc
    return call


# ------------------------------------------------------- G1: middleware move
class MiddlewareMoveTests(unittest.TestCase):
    def test_app_reexports_the_middleware_names(self):
        # the classes and helpers are the middleware module's own objects:
        # a re-export, not a copy — qa3-style imports keep working
        for name in ("LocalNetOnly", "SecurityHeaders", "SameOriginWrites",
                     "_allowed_nets", "_allowed_hosts", "_host_and_port",
                     "_is_loopback_host", "_normalize_ip",
                     "_static_allowed_hosts"):
            self.assertIs(getattr(app_module, name), getattr(middleware, name),
                          f"app.{name} is not middleware.{name}")

    def test_foreign_http_peer_gets_403_with_security_headers(self):
        # through the real stack (SecurityHeaders -> SameOriginWrites ->
        # LocalNetOnly): the 403 still carries the security headers, so the
        # stack order survived the move
        status, headers, body = http_asgi(
            app_module.app,
            http_scope("/api/state", peer=("203.0.113.9", 5555)))
        self.assertEqual(status, 403)
        self.assertIn(b"only local network", body)
        self.assertEqual(headers.get("x-frame-options"), "DENY")
        self.assertEqual(headers.get("content-security-policy"),
                         "frame-ancestors 'none'")

    def test_foreign_websocket_peer_gets_close_1008(self):
        messages = call_asgi(
            app_module.app,
            ws_scope("/ws/log?model=m1", peer=("203.0.113.9", 5555)))
        self.assertEqual(messages[0], {"type": "websocket.close", "code": 1008})

    def test_cross_site_write_is_refused(self):
        status, _headers, body = http_asgi(
            app_module.app,
            http_scope("/api/stats/reset", "POST", host="localhost",
                       headers={"Origin": "http://evil.example"}))
        self.assertEqual(status, 403)
        self.assertIn(b"cross-origin write refused", body)

    def test_foreign_host_read_is_refused(self):
        status, _headers, body = http_asgi(
            app_module.app, http_scope("/api/state", "GET", host="evil.example"))
        self.assertEqual(status, 403)
        self.assertIn(b"host not allowed", body)

    def test_invalid_cidr_fails_fast_via_the_reexport(self):
        with mock.patch.object(app_module.config, "ALLOWED_NETS",
                               "192.168.1.0/24,not-a-cidr"):
            with self.assertRaises(SystemExit) as caught:
                app_module._allowed_nets()
        self.assertIn("RIG_WEB_ALLOWED_NET", str(caught.exception))
        self.assertIn("not-a-cidr", str(caught.exception))


# ------------------------------------------------- F5: throttled fail log
class ModelListThrottleTests(unittest.TestCase):
    def test_cadence_constant_preserved(self):
        self.assertEqual(app_module._MODEL_LIST_ERR_SEC, 30.0)
        self.assertEqual(app_module._MODEL_LIST_ERR_GATE.interval, 30.0)

    def test_first_failure_logs_then_the_window_suppresses(self):
        clock = _FakeClock()
        gate = Throttled(app_module._MODEL_LIST_ERR_SEC, clock=clock)
        with mock.patch.object(app_module, "_MODEL_LIST_ERR_GATE", gate):
            with self.assertLogs("rig-web.app", level="ERROR") as captured:
                app_module._log_model_list_failure(RuntimeError("boom"))
                app_module._log_model_list_failure(RuntimeError("boom"))
            self.assertEqual(len(captured.records), 1,
                             "the second failure must be suppressed")
            self.assertIn("model list failed", captured.output[0])
            # the cadence is measured from the ALLOWED call: a blocked one
            # does not move the stamp
            clock.advance(app_module._MODEL_LIST_ERR_SEC)
            with self.assertLogs("rig-web.app", level="ERROR") as captured:
                app_module._log_model_list_failure(RuntimeError("boom"))
            self.assertEqual(len(captured.records), 1)


# ------------------------------------------------------ D5: models speeds
class ModelsSpeedsTests(unittest.TestCase):
    _ITEMS = [{"id": "m1", "running": True}]

    def _list_models(self):
        return {"current": "m1", "items": [dict(it) for it in self._ITEMS]}

    def test_success_carries_speeds(self):
        speeds = [{"model": "m1", "model_raw": "m1", "requests": 3,
                   "solo_requests": 1, "tps_stream": 10.0,
                   "multi_requests": 2, "tps": 20.0, "active": True}]
        with mock.patch.object(app_module.models_ctl, "list_models",
                               self._list_models), \
                mock.patch.object(usage_stats, "get_speeds", lambda: speeds):
            resp = app_module.api_models()
        self.assertEqual(resp.status_code, 200)
        body = json.loads(resp.body)
        self.assertEqual(body["current"], "m1")
        self.assertEqual(body["items"], self._ITEMS)
        self.assertEqual(body["speeds"], speeds)

    def test_list_failure_fallback_shape(self):
        gate = Throttled(0.0)  # always allows: no dependence on a prior window
        with mock.patch.object(app_module, "_MODEL_LIST_ERR_GATE", gate), \
                mock.patch.object(app_module.models_ctl, "list_models",
                                  _raise(RuntimeError("starter dir gone"))):
            with self.assertLogs("rig-web.app", level="ERROR") as captured:
                resp = app_module.api_models()
        self.assertEqual(resp.status_code, 200)
        self.assertEqual(json.loads(resp.body),
                         {"current": "", "items": [], "speeds": []})
        self.assertTrue(any("model list failed" in line
                            for line in captured.output))

    def test_journal_unavailable_degrades_to_empty_speeds(self):
        with mock.patch.object(app_module.models_ctl, "list_models",
                               self._list_models), \
                mock.patch.object(usage_stats, "get_speeds",
                                  _raise(RuntimeError("journal locked"))):
            resp = app_module.api_models()
        self.assertEqual(resp.status_code, 200)
        body = json.loads(resp.body)
        # the list itself survives: only the speeds degrade
        self.assertEqual(body["items"], self._ITEMS)
        self.assertEqual(body["speeds"], [])

    def test_facade_resolves_get_speeds(self):
        from collectors import usage as facade
        # K26: a new public name must resolve on the usage facade too
        self.assertIs(facade.get_speeds, usage_stats.get_speeds)
        self.assertIn("get_speeds", dir(facade))

    def test_get_speeds_rows_shape_and_active_flag(self):
        # the real get_speeds against a throwaway journal: the row shape is
        # the /api/stats speeds element, the active flag comes from the
        # starter map (the _parallel_map seam proves the facade forwarding)
        with usage_sandbox() as (usage, root):
            self.assertTrue(hasattr(usage, "get_speeds"))
            usage.get_prices()  # the first connect creates the schema
            with usage._db() as con:
                con.execute(
                    "INSERT INTO agg_speed(model, requests, solo_requests,"
                    " solo_output, solo_ms, multi_requests, multi_output,"
                    " multi_union_ms) VALUES(?,?,?,?,?,?,?,?)",
                    ("known-model", 1000, 400, 832, 10000.0, 600, 979, 10000.0))
                con.execute(
                    "INSERT INTO agg_speed(model, requests, solo_requests,"
                    " solo_output, solo_ms, multi_requests, multi_output,"
                    " multi_union_ms) VALUES(?,?,?,?,?,?,?,?)",
                    ("gone-model", 5, 5, 100, 2000.0, 0, 0, 0.0))
                con.execute(
                    "INSERT INTO agg_speed(model, requests, solo_requests,"
                    " solo_output, solo_ms, multi_requests, multi_output,"
                    " multi_union_ms) VALUES(?,?,?,?,?,?,?,?)",
                    ("", 2, 2, 40, 1000.0, 0, 0, 0.0))
            # the facade's documented rebinding seam: a plain assignment
            # fans out to the owner module (mock.patch.object cannot be used
            # here — its exit delattr() fails on a _FORWARD-only name)
            old_parallel_map = usage._parallel_map
            usage._parallel_map = lambda: {"known-model": 16}
            try:
                rows = usage.get_speeds()
            finally:
                usage._parallel_map = old_parallel_map
            by_model = {r["model"]: r for r in rows}
            self.assertEqual(set(by_model), {"known-model", "gone-model", ""})
            known = by_model["known-model"]
            self.assertEqual(known["model_raw"], "known-model")
            self.assertEqual(known["requests"], 1000)
            self.assertEqual(known["solo_requests"], 400)
            self.assertEqual(known["tps_stream"], 83.2)
            self.assertEqual(known["multi_requests"], 600)
            self.assertEqual(known["tps"], 97.9)
            self.assertTrue(known["active"])
            # the journal outlives the config: a model without a starter is
            # inactive; an unnamed row is never accused
            self.assertFalse(by_model["gone-model"]["active"])
            self.assertTrue(by_model[""]["active"])
            self.assertEqual(by_model[""]["tps_stream"], 40.0)


# --------------------------------------------------- F3: ws log queue budget
class _FakeStream:
    """attach() records the callback and returns a backlog frame; the
    backlog parks the pump so the test controls when the queue drains."""

    BACKLOG = b"BACKLOG"

    def __init__(self):
        self.attach_started = threading.Event()
        self.cbs = []
        self.detach_calls = []

    def attach(self, model_id, path, cb):
        self.cbs.append(cb)
        self.attach_started.set()

        def detach():
            self.detach_calls.append(True)
        return self.BACKLOG, detach


class _FakeWS:
    """Collects the frames; the backlog send parks the pump on an event."""

    def __init__(self):
        self.query_params = {"model": "m1"}
        self.texts = []
        self.frames = []
        self.send_release = asyncio.Event()

    async def accept(self):
        pass

    async def send_text(self, text):
        self.texts.append(text)

    async def send_bytes(self, data):
        self.frames.append(data)
        if data == _FakeStream.BACKLOG:
            await self.send_release.wait()

    async def close(self, code=1000, reason=None):
        pass

    async def receive(self):
        await asyncio.Event().wait()  # the client never disconnects


class WsLogBudgetTests(unittest.TestCase):
    """The /ws/log offer queue is a BoundedQueue: the first drop is logged
    once with the eviction count, keep_last guards a lone oversized chunk.

    The handler runs against fakes: attach returns a backlog frame whose
    send parks the pump on an event, so every offered chunk is accounted
    for while the pump cannot consume — the eviction counts are exact and
    no timing race decides them."""

    BUDGET = 64

    async def _drive(self, chunks, after=None):
        """Start the real handler, offer every chunk, assert nothing was
        consumed yet, run ``after`` (for the release phase), then cancel the
        handler and check the subscription was released exactly once."""
        fake = _FakeStream()
        ws = _FakeWS()
        with mock.patch.object(app_module.models_ctl, "find_model",
                               lambda mid: {"id": mid, "running": True}), \
                mock.patch.object(app_module, "_resolve_engine_log",
                                  lambda item: Path("/tmp/rig-web-fake.log")), \
                mock.patch.object(app_module.engine_stream, "stream", fake), \
                mock.patch.object(app_module, "_LOG_WS_BUDGET_BYTES",
                                  self.BUDGET):
            task = asyncio.create_task(app_module.ws_engine_log(ws))
            deadline = time.monotonic() + 5
            while not fake.attach_started.is_set() \
                    and time.monotonic() < deadline:
                await asyncio.sleep(0.01)
            self.assertTrue(fake.attach_started.is_set(), "attach never started")
            # a few loop turns: the handler resumes past the attach await
            # and the pump parks on the gated backlog send
            for _ in range(20):
                await asyncio.sleep(0)
            # the tailer's chunks: each schedules offer() on the loop
            for data in chunks:
                fake.cbs[0](data)
            for _ in range(20):
                await asyncio.sleep(0)
            self.assertEqual(ws.frames, [_FakeStream.BACKLOG],
                             "the pump consumed while it was parked")
            try:
                if after is not None:
                    await after(ws, fake)
            finally:
                task.cancel()
                with self.assertRaises(asyncio.CancelledError):
                    await task
            # the handler released the subscription exactly once
            self.assertEqual(fake.detach_calls, [True])
        return ws, fake

    def test_first_drop_is_logged_once_with_the_count(self):
        async def scenario():
            # 40 + 40 + 40 over a 64 B budget: the second push evicts the
            # first (logged), the third evicts the second (silent — the
            # drop is logged once); the survivor stays queued, unsent
            await self._drive((b"a" * 40, b"b" * 40, b"c" * 40))

        with self.assertLogs("rig-web.app", level="WARNING") as captured:
            asyncio.run(scenario())
        self.assertEqual(len(captured.records), 1,
                         "only the FIRST drop is logged")
        self.assertIn("dropped 1", captured.output[0])

    def test_one_push_can_report_several_evictions(self):
        async def scenario():
            # 30 + 30 fit; the 70 B push evicts BOTH (count 2) and the lone
            # oversized remainder is protected by keep_last
            await self._drive((b"a" * 30, b"b" * 30, b"c" * 70))

        with self.assertLogs("rig-web.app", level="WARNING") as captured:
            asyncio.run(scenario())
        self.assertEqual(len(captured.records), 1)
        self.assertIn("dropped 2", captured.output[0])

    def test_keep_last_guards_a_lone_oversized_chunk(self):
        chunk = b"X" * 100  # over the 64 B budget on its own

        async def release(ws, fake):
            # the old qsize() > 1 guard kept a lone chunk: keep_last does the
            # same — nothing was evicted, so releasing the pump must deliver
            # exactly the guarded chunk
            ws.send_release.set()
            deadline = time.monotonic() + 5
            while len(ws.frames) < 2 and time.monotonic() < deadline:
                await asyncio.sleep(0.01)
            self.assertEqual(ws.frames, [_FakeStream.BACKLOG, chunk])

        async def scenario():
            await self._drive((chunk,), after=release)

        with self.assertNoLogs("rig-web.app", level="WARNING"):
            asyncio.run(scenario())


if __name__ == "__main__":
    unittest.main(verbosity=2)
