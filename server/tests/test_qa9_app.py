#!/usr/bin/env python3
"""App-zone checks: middleware re-export, throttled model-list fail log,
/api/models speeds, /ws/log offer-queue budget.

Stdlib unittest only, no network, no prod; async cases are driven by events
and bounded polls, never sleep races.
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

import events  # noqa: E402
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


# ------------------------------------------------------ middleware re-export
class MiddlewareMoveTests(unittest.TestCase):
    def test_app_reexports_the_middleware_names(self):
        # the classes and helpers are the middleware module's own objects:
        # a re-export, not a copy — old-style imports keep working
        for name in ("LocalNetOnly", "SecurityHeaders", "SameOriginWrites",
                     "_allowed_nets", "_allowed_hosts", "_host_and_port",
                     "_is_loopback_host", "_normalize_ip",
                     "_static_allowed_hosts"):
            self.assertIs(getattr(app_module, name), getattr(middleware, name),
                          f"app.{name} is not middleware.{name}")

    def test_foreign_http_peer_gets_403_with_security_headers(self):
        # through the real stack: the 403 still carries the security
        # headers, so the stack order is right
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


# ----------------------------------------------------- throttled fail log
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


# ---------------------------------------------------------- models speeds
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
        # the `error` marker is failure-only: a successful body stays clean
        self.assertNotIn("error", body)

    def test_list_failure_fallback_shape(self):
        gate = Throttled(0.0)  # always allows: no dependence on a prior window
        with mock.patch.object(app_module, "_MODEL_LIST_ERR_GATE", gate), \
                mock.patch.object(app_module.models_ctl, "list_models",
                                  _raise(RuntimeError("starter dir gone"))):
            with self.assertLogs("rig-web.app", level="ERROR") as captured:
                resp = app_module.api_models()
        self.assertEqual(resp.status_code, 200)
        # the TASK.md shape (200 + empty list, not a 500) plus the `error`
        # marker with the reason: the UI can tell "the list could not be
        # read" apart from "there are no starters at all"
        body = json.loads(resp.body)
        self.assertEqual(body["current"], "")
        self.assertEqual(body["items"], [])
        self.assertEqual(body["speeds"], [])
        self.assertEqual(body["error"], "starter dir gone")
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
        # a new public name must resolve on the usage facade too
        self.assertIs(facade.get_speeds, usage_stats.get_speeds)
        self.assertIn("get_speeds", dir(facade))

    def test_get_speeds_rows_shape_and_active_flag(self):
        # the real get_speeds against a throwaway journal: the active flag
        # comes from the starter map (the _parallel_map seam proves the
        # facade forwarding)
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
            # a plain assignment fans out to the owner module
            # (mock.patch.object's exit delattr() fails on a _FORWARD-only
            # name)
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


# ------------------------------------------------------- stats/reset body
class StatsResetBodyTests(unittest.TestCase):
    """The reset body must be a JSON object: null/list/str/number are a
    client error (400), never a silent full reset; an empty body stays the
    documented full-reset form for local scripts."""

    def _post(self, raw: bytes):
        calls = []

        def fake_reset(model=None):
            calls.append(model)
            return {"deleted": 0}

        scope = http_scope("/api/stats/reset", "POST",
                           headers={"Content-Type": "application/json"})
        incoming = [{"type": "http.request", "body": raw,
                     "more_body": False}]
        with mock.patch.object(app_module.usage, "reset", fake_reset):
            status, _headers, body = http_asgi(app_module.app, scope,
                                               incoming)
        return status, json.loads(body), calls

    def test_non_object_bodies_are_400_and_never_reach_the_journal(self):
        for raw in (b"null", b"[1, 2]", b'"m1"', b"42", b"true"):
            with self.subTest(body=raw):
                status, body, calls = self._post(raw)
                self.assertEqual(status, 400)
                self.assertFalse(body["ok"])
                self.assertEqual(calls, [])  # no wipe happened

    def test_object_bodies_reach_the_reset(self):
        status, body, calls = self._post(b'{"model": "m1"}')
        self.assertEqual(status, 200)
        self.assertEqual(calls, ["m1"])
        # the empty body stays the full reset (model=None)
        status, body, calls = self._post(b"")
        self.assertEqual(status, 200)
        self.assertEqual(calls, [None])

    def test_non_string_model_is_400(self):
        status, body, calls = self._post(b'{"model": 5}')
        self.assertEqual(status, 400)
        self.assertEqual(calls, [])


# ------------------------------------------------------------- vpn audit
class VpnActionAuditTests(unittest.TestCase):
    """vpn/action answers like every other privileged action: the audit line
    names who asked, the failure keeps the {ok:false, error} 502 shape."""

    def setUp(self):
        # the real branch: fake mode deliberately skips wg-quick
        patcher = mock.patch.object(app_module.config, "FAKE", False)
        patcher.start()
        self.addCleanup(patcher.stop)

    def test_success_is_audited(self):
        state = {"up": True, "iface": "wg0", "configured": True}
        with mock.patch.object(app_module.vpn, "set_up",
                               return_value=state), \
                self.assertLogs("rig-web.app", level="INFO") as captured:
            resp = app_module.api_vpn_action(app_module.VpnAction(up=True))
        self.assertEqual(resp, {"ok": True, "status": state})
        self.assertTrue(any("audit: vpn up from" in line
                            for line in captured.output))

    def test_failure_keeps_the_502_shape(self):
        with mock.patch.object(app_module.vpn, "set_up",
                               _raise(RuntimeError("wg-quick: exit 1"))):
            resp = app_module.api_vpn_action(app_module.VpnAction(up=False))
        self.assertEqual(resp.status_code, 502)
        self.assertEqual(json.loads(resp.body),
                         {"ok": False, "error": "wg-quick: exit 1"})

    def test_fake_action_does_not_call_wg_quick(self):
        with mock.patch.object(app_module.config, "FAKE", True), \
                mock.patch.object(app_module.vpn, "configured", lambda: True), \
                mock.patch.object(app_module.vpn, "set_up") as set_up:
            resp = app_module.api_vpn_action(app_module.VpnAction(up=True))
        self.assertEqual(resp["ok"], True)
        self.assertEqual(resp["fake"], True)
        self.assertTrue(resp["status"]["up"])
        self.assertTrue(resp["status"]["configured"])
        set_up.assert_not_called()

    def test_fake_action_without_config_keeps_the_502(self):
        with mock.patch.object(app_module.config, "FAKE", True), \
                mock.patch.object(app_module.vpn, "configured", lambda: False), \
                mock.patch.object(app_module.vpn, "set_up") as set_up:
            resp = app_module.api_vpn_action(app_module.VpnAction(up=False))
        self.assertEqual(resp.status_code, 502)
        self.assertFalse(json.loads(resp.body)["ok"])
        set_up.assert_not_called()


# ------------------------------------------------------ models event payload
class ModelsPayloadTests(unittest.TestCase):
    """One serializer for the REST body and the SSE models event: speeds
    attached, a journal failure degrades the speeds only, a broken list
    propagates to both consumers."""

    def test_payload_attaches_speeds(self):
        body = {"current": "m1", "items": [{"id": "m1"}]}
        speeds = [{"model": "m1", "tps": 5.0}]
        with mock.patch.object(events.models_ctl, "list_models",
                               lambda: dict(body)), \
                mock.patch.object(usage_stats, "get_speeds", lambda: speeds):
            payload = events.models_payload()
        self.assertEqual(payload, {"current": "m1",
                                   "items": [{"id": "m1"}],
                                   "speeds": speeds})

    def test_speed_failure_degrades_to_empty_list(self):
        with mock.patch.object(events.models_ctl, "list_models",
                               lambda: {"current": "", "items": []}), \
                mock.patch.object(usage_stats, "get_speeds",
                                  _raise(RuntimeError("journal locked"))):
            payload = events.models_payload()
        # the list itself survives: only the speeds degrade
        self.assertEqual(payload, {"current": "", "items": [], "speeds": []})

    def test_list_failure_propagates(self):
        with mock.patch.object(events.models_ctl, "list_models",
                               _raise(RuntimeError("starter dir gone"))):
            with self.assertRaises(RuntimeError):
                events.models_payload()


class ModelsEventGateTests(unittest.TestCase):
    """The SSE models event fires «when the list changes»: speeds move on
    every poll and must not re-fire it. The event body is the full payload
    (list + speeds), and a fresh subscriber is seeded with it."""

    def test_gate_compares_the_list_view_not_the_speeds(self):
        payloads = [
            {"current": "m1", "items": [{"id": "m1"}],
             "speeds": [{"model": "m1", "tps": 1.0}]},  # new list -> event
            {"current": "m1", "items": [{"id": "m1"}],
             "speeds": [{"model": "m1", "tps": 2.0}]},  # speeds only
            {"current": "m1", "items": [{"id": "m1"}],
             "speeds": [{"model": "m1", "tps": 3.0}]},  # speeds only
            {"current": "m1",
             "items": [{"id": "m1"}, {"id": "m2"}],
             "speeds": [{"model": "m1", "tps": 4.0}]},  # list changed
        ]
        idx = {"n": 0}

        def next_payload():
            p = payloads[idx["n"]]
            idx["n"] += 1
            return p

        class _Stop:
            """Set once every payload has been waited on. The poller checks
            the event after each fetch too (a stop during the poll discards
            the payload — correct shutdown behaviour), so the last payload
            must survive a full compare+broadcast cycle before the stop
            lands: the counter advances in wait(), not in the fetch."""

            def __init__(self):
                self.waits = 0

            def is_set(self):
                return self.waits >= len(payloads)

            def wait(self, timeout=None):
                self.waits += 1
                return True

        hub = events.Hub()
        seen = []
        hub._broadcast = lambda event, data: seen.append((event, data))
        with mock.patch.object(events, "models_payload", next_payload):
            hub._run_models(_Stop())
        models = [data for event, data in seen if event == "models"]
        self.assertEqual(len(models), 2)  # first poll + the list change
        self.assertEqual(models[0]["speeds"], [{"model": "m1", "tps": 1.0}])
        # the change event carries the full payload, latest speeds included
        self.assertEqual(models[1]["items"][1]["id"], "m2")
        self.assertEqual(models[1]["speeds"], [{"model": "m1", "tps": 4.0}])

    def test_subscribe_seeds_the_latest_models_payload(self):
        hub = events.Hub()
        payload = {"current": "m1", "items": [{"id": "m1"}],
                   "speeds": [{"model": "m1", "tps": 7.0}]}
        hub._last_models_payload = payload
        q = hub.subscribe()
        frames = []
        while not q.empty():
            frames.append(q.get_nowait())
        self.assertEqual(len(frames), 1)  # no snapshot seed, models only
        self.assertTrue(frames[0].startswith("event: models\n"))
        data = json.loads(frames[0].split("data: ", 1)[1])
        self.assertEqual(data, payload)


# ---------------------------------------------------------- lifespan teardown
class LifespanTeardownTests(unittest.TestCase):
    """Teardown must not block the event loop: hub.stop joins the collector
    threads (up to 2 s) and stop_resume_thread ends the detached auto-start
    pass with a bound — both run in the threadpool, so SSE clients keep
    getting frames during shutdown."""

    def _run_lifespan_on_side_loop(self):
        """Run the lifespan on a dedicated loop thread; return (loop, t, fut).
        The caller drives the assertions while the lifespan is suspended."""
        loops = []
        ready = threading.Event()

        def run_loop():
            lp = asyncio.new_event_loop()
            loops.append(lp)
            ready.set()
            lp.run_forever()
            lp.close()  # stopped above: release it, do not leak the loop

        async def scenario():
            async with app_module.lifespan(app_module.app):
                pass

        t = threading.Thread(target=run_loop, daemon=True,
                             name="rig-web-test-loop")
        t.start()
        self.assertTrue(ready.wait(timeout=5))
        fut = asyncio.run_coroutine_threadsafe(scenario(), loops[0])
        return loops[0], t, fut

    def test_blocking_hub_stop_keeps_the_loop_responsive(self):
        release = threading.Event()
        blocked = threading.Event()

        def slow_stop():
            blocked.set()
            release.wait(timeout=5)

        with mock.patch.object(app_module.hub, "start"), \
                mock.patch.object(app_module.hub, "stop", slow_stop), \
                mock.patch.object(app_module.usage, "start_worker"), \
                mock.patch.object(app_module.usage, "stop_worker"), \
                mock.patch.object(app_module, "_gpus", lambda: None), \
                mock.patch.object(
                    app_module.comfy, "start_progress",
                    lambda: asyncio.get_running_loop().create_future()), \
                mock.patch.object(app_module.models_ctl,
                                  "start_resume_thread"), \
                mock.patch.object(app_module.models_ctl,
                                  "stop_resume_thread"), \
                mock.patch.object(app_module.term, "close_all"):
            loop, t, fut = self._run_lifespan_on_side_loop()
            try:
                self.assertTrue(blocked.wait(timeout=5),
                                "teardown never reached hub.stop")
                # the loop is still alive: hub.stop blocks in the threadpool,
                # not on the loop — a ping scheduled during shutdown must
                # complete (an on-loop stop() would freeze it)
                ping = asyncio.run_coroutine_threadsafe(asyncio.sleep(0), loop)
                ping.result(timeout=2)
                release.set()
                fut.result(timeout=5)
            finally:
                release.set()
                loop.call_soon_threadsafe(loop.stop)
                t.join(timeout=5)

    def test_wedged_resume_thread_cannot_pin_the_teardown(self):
        # the bound lives in the facade now: stop_resume_thread joins the
        # detached thread with a timeout, so a resume pass stuck on the
        # engine poll delays the shutdown by at most that timeout, never
        # forever. The real facade runs here — the end-to-end contract.
        wedged = threading.Event()  # never set before the join gives up
        stuck = threading.Thread(target=wedged.wait, daemon=True,
                                 name="rig-web-resume")
        stuck.start()
        # the real stop_resume_thread signals the global resume event; keep
        # the process state clean for the tests that follow
        self.addCleanup(app_module.models_ctl._resume_stop.clear)
        try:
            with mock.patch.object(app_module.hub, "start"), \
                    mock.patch.object(app_module.usage, "start_worker"), \
                    mock.patch.object(app_module.usage, "stop_worker"), \
                    mock.patch.object(app_module, "_gpus", lambda: None), \
                    mock.patch.object(
                        app_module.comfy, "start_progress",
                        lambda: asyncio.get_running_loop().create_future()), \
                    mock.patch.object(app_module.models_ctl,
                                      "start_resume_thread"), \
                    mock.patch.object(app_module.term, "close_all"):
                loop, t, fut = self._run_lifespan_on_side_loop()
                try:
                    started = time.monotonic()
                    fut.result(timeout=8)
                    # the bounded join gives up after ~2 s instead of
                    # waiting for the wedged thread forever
                    self.assertLess(time.monotonic() - started, 6.0)
                finally:
                    loop.call_soon_threadsafe(loop.stop)
                    t.join(timeout=5)
        finally:
            wedged.set()
            stuck.join(timeout=5)

    def test_teardown_calls_stop_resume_thread_off_loop(self):
        # the facade call replaces the manual name-based join: the teardown
        # must call it once, off the event loop — a blocking call there
        # freezes every SSE client, so the loop stays responsive meanwhile
        release = threading.Event()
        blocked = threading.Event()
        calls = []

        def slow_stop(*args):
            calls.append((threading.current_thread(), args))
            blocked.set()
            release.wait(timeout=5)

        with mock.patch.object(app_module.hub, "start"), \
                mock.patch.object(app_module.hub, "stop"), \
                mock.patch.object(app_module.usage, "start_worker"), \
                mock.patch.object(app_module.usage, "stop_worker"), \
                mock.patch.object(app_module, "_gpus", lambda: None), \
                mock.patch.object(
                    app_module.comfy, "start_progress",
                    lambda: asyncio.get_running_loop().create_future()), \
                mock.patch.object(app_module.models_ctl,
                                  "start_resume_thread"), \
                mock.patch.object(app_module.models_ctl,
                                  "stop_resume_thread", slow_stop), \
                mock.patch.object(app_module.term, "close_all"):
            loop, t, fut = self._run_lifespan_on_side_loop()
            try:
                self.assertTrue(blocked.wait(timeout=5),
                                "teardown never reached stop_resume_thread")
                self.assertEqual(len(calls), 1, calls)
                # the call ran in a threadpool thread, not on the loop, and
                # without arguments — the timeout bound lives in the facade
                self.assertIsNot(calls[0][0], t)
                self.assertEqual(calls[0][1], ())
                # the loop is still alive while the call blocks: a ping
                # scheduled during shutdown must complete
                ping = asyncio.run_coroutine_threadsafe(asyncio.sleep(0), loop)
                ping.result(timeout=2)
                release.set()
                fut.result(timeout=5)
            finally:
                release.set()
                loop.call_soon_threadsafe(loop.stop)
                t.join(timeout=5)


# ------------------------------------------------------- ws log queue budget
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

    The handler runs against fakes whose backlog send parks the pump, so
    the eviction counts are exact and no timing race decides them.
    """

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
            # first (logged), the third the second (silent); the survivor
            # stays queued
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
            # nothing was evicted, so releasing the pump must deliver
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
