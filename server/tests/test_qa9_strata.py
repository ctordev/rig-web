#!/usr/bin/env python3
"""The strata facade, the single-flight model-list cache, collector/hub separation.

strata.py re-exports the scan/ctl/resume planes — every name app.py, the
collectors and the QA suite used keeps resolving.  The model-list cache is
a single-flight TTLCache; the collector does not import the control plane;
the hub stamps the live load guard; the hub's error timers are separate
Throttled gates.

Stdlib unittest only, no network; thread boundaries are synchronised with
Barrier/Event and an injected clock, never with sleep races.
"""
import json
import logging
import re
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

import collectors  # noqa: E402
from collectors import strata as sc  # noqa: E402
from collectors._util import TTLCache, Throttled  # noqa: E402
import config  # noqa: E402
import events  # noqa: E402
import fakes  # noqa: E402
import strata  # noqa: E402
import strata_ctl  # noqa: E402
import strata_resume  # noqa: E402
import strata_scan  # noqa: E402


class _FakeClock:
    """Injectable monotonic clock: advance() moves time without sleeping."""

    def __init__(self, now: float = 1000.0):
        self.now = float(now)

    def __call__(self) -> float:
        return self.now

    def advance(self, dt: float) -> None:
        self.now += dt


def _engine_down():
    """A known-down engine snapshot: real ECONNREFUSED shape, no network."""
    return {"up": False, "known": True, "reason": "down",
            "model_id": "", "state": "down", "context": 0,
            "parallel": 0, "port": config.ENGINE_PORT}


# ---------------------------------------------------------------------- facade
class FacadeTests(unittest.TestCase):
    """strata.py is the facade: every old name still resolves, and the
    names are the planes' implementations, not copies."""

    # every name the single-file module exposed and the tree still uses:
    # app.py, events.py, model_settings, usage_ingest, the QA suite's mocks
    # and direct private access
    _NAMES = [
        # scan plane
        "_CONFIG_RE", "_CONFIG_RE_QUOTED", "_LIST_CACHE", "_LIST_CACHE_SEC",
        "_dup_warned", "_engine_current", "_family_of", "_known_flag",
        "_model_id_from_starter", "_parse_config", "_public_list",
        "_scan_starters", "_to_int", "find_model", "list_models",
        # control plane
        "_LOAD_TERM_GRACE_SEC", "_OUTPUT_CAP_BYTES", "_STARTER_WRAPPER",
        "_STARTING_TTL_SEC", "_STOP_TIMEOUT_SEC", "_STOPPING_TTL_SEC",
        "_clear_starting", "_clear_starting_locked", "_confirmed_down",
        "_ctl_lock", "_engine_state_fresh", "_escalate_load_procs",
        "_expire_guarded", "_expire_starting", "_expire_stopping",
        "_reap_start_proc", "_run_capped", "_signal_load_procs", "_stage_log",
        "_start_procs", "_starter_exit_code", "_starting", "_stopping",
        "_unknown_engine", "_watch_start", "loading_state", "start_model",
        "stop_model",
        # resume plane
        "_RESUME_POLL_SEC", "_RESUME_WAIT_SEC", "_resume_engine",
        "_resume_worker", "resume_once", "start_resume_thread",
        # shared bindings: the journal, the fixtures, the module objects
        # the tests patch through (strata.subprocess, strata.threading, ...)
        "_log", "_FAKE_CURRENT", "_FAKE_MODELS",
        "os", "subprocess", "threading", "config", "lastmodel", "rigstop",
    ]

    def test_facade_exports_the_old_names(self):
        missing = [n for n in self._NAMES if not hasattr(strata, n)]
        self.assertEqual(missing, [], f"the facade lost names: {missing}")

    def test_facade_names_are_the_plane_implementations(self):
        pairs = [
            (strata.list_models, strata_scan.list_models),
            (strata.find_model, strata_scan.find_model),
            (strata._scan_starters, strata_scan._scan_starters),
            (strata.start_model, strata_ctl.start_model),
            (strata.stop_model, strata_ctl.stop_model),
            (strata.loading_state, strata_ctl.loading_state),
            (strata._engine_state_fresh, strata_ctl._engine_state_fresh),
            (strata._run_capped, strata_ctl._run_capped),
            (strata._watch_start, strata_ctl._watch_start),
            (strata.resume_once, strata_resume.resume_once),
            (strata.start_resume_thread, strata_resume.start_resume_thread),
            (strata._LIST_CACHE, strata_scan._LIST_CACHE),
            (strata._ctl_lock, strata_ctl._ctl_lock),
            (strata._starting, strata_ctl._starting),
            (strata._stopping, strata_ctl._stopping),
            (strata._start_procs, strata_ctl._start_procs),
        ]
        for facade_name, impl in pairs:
            self.assertIs(facade_name, impl)

    def test_shared_registries_are_one_object(self):
        # the tests mutate the registries through the facade (strata._starting
        # [...]); the planes must see the same objects, not copies
        with strata._ctl_lock:
            strata._starting["qa9-shared"] = time.monotonic()
            self.assertIn("qa9-shared", strata_ctl._starting)
            strata._starting.clear()
            self.assertNotIn("qa9-shared", strata_ctl._starting)

    def test_facade_holds_no_logic(self):
        src = Path(strata.__file__).read_text(encoding="utf-8")
        self.assertIsNone(
            re.search(r"^\s*(?:async\s+)?def\s", src, re.M),
            "strata.py is a facade: the planes live in strata_scan/ctl/resume")
        for plane in ("strata_scan", "strata_ctl", "strata_resume"):
            self.assertIn(f"from {plane} import", src)


# -------------------------------------------------------------- model list cache
class ListScanSingleFlightTests(unittest.TestCase):
    """The model-list cache is single-flight: a wave of misses at expiry
    runs the starter-dir scan once, the waiters share the value."""

    def setUp(self):
        # cold start: empty TTL cache, invalidated legacy dict
        strata_scan._LIST_TTL.clear()
        strata_scan._LIST_CACHE.update(ts=0.0, data=None)
        self.addCleanup(strata_scan._LIST_TTL.clear)
        self.addCleanup(strata_scan._LIST_CACHE.update, ts=0.0, data=None)

    def _counting_factory(self, calls, calls_lock, hold=None):
        """A factory that records every run; with `hold` it keeps the flight
        open until the test releases it (the waiters pile up behind it)."""
        def factory():
            with calls_lock:
                calls.append(1)
            if hold is not None:
                hold.wait(timeout=10)
            return {"current": "", "items": []}
        return factory

    def test_miss_wave_at_expiry_runs_the_scan_once(self):
        """N threads arriving at an expired entry get exactly one scan."""
        workers = 8
        clock = _FakeClock()
        ttl = TTLCache(strata_scan._LIST_CACHE_SEC, clock=clock)
        calls: list = []
        calls_lock = threading.Lock()
        in_factory = threading.Event()
        hold = threading.Event()
        barrier = threading.Barrier(workers)
        results = [None] * workers

        def slow_factory():
            with calls_lock:
                calls.append(1)
            in_factory.set()
            # keep the flight open until the wave is safely inside
            self.assertTrue(hold.wait(timeout=10))
            return {"current": "", "items": []}

        with mock.patch.object(strata_scan, "_LIST_TTL", ttl), \
             mock.patch.object(strata_scan, "_build_model_list", slow_factory):
            # the legacy dict carries a payload: the workers never take
            # the invalidation branch
            strata_scan._LIST_CACHE.update(
                ts=time.monotonic(), data={"current": "", "items": []})
            # the entry expires; the wave must single-flight
            clock.advance(strata_scan._LIST_CACHE_SEC)

            def worker(idx):
                barrier.wait(timeout=10)
                results[idx] = strata.list_models()

            threads = [threading.Thread(target=worker, args=(i,))
                       for i in range(workers)]
            for t in threads:
                t.start()
            self.assertTrue(in_factory.wait(timeout=10),
                            "the scan factory never started")
            hold.set()
            for t in threads:
                t.join(timeout=10)
                self.assertFalse(t.is_alive())

        self.assertEqual(len(calls), 1,
                         "the expiry wave ran the scan more than once")
        for r in results:
            self.assertEqual(r, {"current": "", "items": []})

    def test_cache_hit_serves_without_a_scan(self):
        clock = _FakeClock()
        calls: list = []
        with mock.patch.object(strata_scan, "_LIST_TTL",
                               TTLCache(strata_scan._LIST_CACHE_SEC,
                                        clock=clock)), \
             mock.patch.object(
                 strata_scan, "_build_model_list",
                 self._counting_factory(calls, threading.Lock())):
            strata.list_models()
            strata.list_models()
            strata.list_models()
        self.assertEqual(len(calls), 1, "a live cache entry rescanned")

    def test_expired_entry_rescans_once(self):
        clock = _FakeClock()
        ttl = TTLCache(strata_scan._LIST_CACHE_SEC, clock=clock)
        calls: list = []
        with mock.patch.object(strata_scan, "_LIST_TTL", ttl), \
             mock.patch.object(
                 strata_scan, "_build_model_list",
                 self._counting_factory(calls, threading.Lock())):
            strata.list_models()
            clock.advance(strata_scan._LIST_CACHE_SEC)
            strata.list_models()
        self.assertEqual(len(calls), 2)

    def test_legacy_dict_invalidation_forces_a_rescan(self):
        # the invalidation surface the QA suite pokes: data=None drops the
        # cache even while the TTL entry is still fresh
        clock = _FakeClock()
        calls: list = []
        with mock.patch.object(strata_scan, "_LIST_TTL",
                               TTLCache(strata_scan._LIST_CACHE_SEC,
                                        clock=clock)), \
             mock.patch.object(
                 strata_scan, "_build_model_list",
                 self._counting_factory(calls, threading.Lock())):
            strata.list_models()
            self.assertEqual(len(calls), 1)
            strata_scan._LIST_CACHE.update(ts=0.0, data=None)
            strata.list_models()
            self.assertEqual(len(calls), 2,
                             "the invalidated cache still served the old list")

    def test_callers_get_their_own_copy(self):
        # the cache holds one object: handing it out would let a caller
        # mutate the shared items in place
        clock = _FakeClock()
        payload = {"current": "m", "items": [{"id": "m", "name": "M"}]}
        with mock.patch.object(strata_scan, "_LIST_TTL",
                               TTLCache(strata_scan._LIST_CACHE_SEC,
                                        clock=clock)), \
             mock.patch.object(strata_scan, "_build_model_list",
                               lambda: payload):
            first = strata.list_models()
            first["items"][0]["id"] = "mutated"
            second = strata.list_models()
        self.assertEqual(second["items"][0]["id"], "m")

    def test_list_models_shape_in_fake_mode(self):
        # the test env is fake mode on an empty starter dir: the list comes
        # from the shared fixtures, no network involved
        result = strata.list_models()
        self.assertEqual(set(result), {"current", "items"})
        self.assertEqual(result["current"], fakes._FAKE_CURRENT)
        items = result["items"]
        self.assertEqual(len(items), len(fakes._FAKE_MODELS))
        # streams first: (parallel, context, id) ascending
        keys = [(it["parallel"], it["context"], it["id"]) for it in items]
        self.assertEqual(keys, sorted(keys))
        for it in items:
            self.assertTrue({"id", "name", "family", "starter", "config",
                             "context", "parallel", "running"} <= set(it))
            self.assertEqual(it["running"], it["id"] == fakes._FAKE_CURRENT)
        self.assertEqual([it["id"] for it in items if it["running"]],
                         [fakes._FAKE_CURRENT])


# ------------------------------------------------------- starter config paths
class ScanConfigPathTests(unittest.TestCase):
    """A starter's relative --config path resolves against the starters
    directory as a whole: a subdirectory is kept; by name the config is
    looked up only when the given path does not resolve ("$D/strata-x.json"
    from a shell variable is not a path at all)."""

    def setUp(self):
        self._old_dir = config.STRATA_DIR
        self._old_cache = dict(strata._LIST_CACHE)
        self.addCleanup(self._restore)
        self.tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa-cfgpath-")
        self.root = Path(self.tmp.name)
        config.STRATA_DIR = self.root

    def _restore(self):
        config.STRATA_DIR = self._old_dir
        strata._LIST_CACHE.update(**self._old_cache)

    def _starter(self, body: str, config_rel: str, cfg: dict):
        cfg_file = self.root / config_rel
        cfg_file.parent.mkdir(parents=True, exist_ok=True)
        cfg_file.write_text(json.dumps(cfg), encoding="utf-8")
        (self.root / "run-x.sh").write_text(
            "#!/bin/sh\nexec serve/server.py " + body + "\n",
            encoding="utf-8")

    def _scan(self):
        strata._LIST_CACHE.update(ts=0.0, data=None)
        return strata.list_models()["items"]

    def test_commented_example_does_not_beat_the_active_config(self):
        # a commented example may point at a real file; the working line wins
        (self.root / "strata-commented.json").write_text(
            json.dumps({"model_name": "commented"}), encoding="utf-8")
        (self.root / "strata-real.json").write_text(
            json.dumps({"model_name": "real"}), encoding="utf-8")
        (self.root / "run-x.sh").write_text(
            "#!/bin/sh\n"
            f"# --config {self.root}/strata-commented.json\n"
            f"exec serve --config {self.root}/strata-real.json\n",
            encoding="utf-8")
        items = self._scan()
        self.assertEqual([it["id"] for it in items], ["real"])

    def test_relative_config_with_subdirectory_is_found(self):
        self._starter('--config ./configs/strata-sub.json',
                      "configs/strata-sub.json",
                      {"model_name": "sub-model",
                       "args": ["--max-ctx", "4096"]})
        items = self._scan()
        self.assertEqual([it["id"] for it in items], ["sub-model"])
        self.assertEqual(items[0]["context"], 4096)
        # the config field is the file name (API contract), not a path
        self.assertEqual(items[0]["config"], "strata-sub.json")

    def test_unresolvable_path_falls_back_to_name(self):
        # a path through a shell variable does not resolve: the config sits
        # next to the starter, resolve by name (behavior unchanged)
        self._starter('--config "$D/strata-sub.json"',
                      "strata-sub.json",
                      {"model_name": "flat-model"})
        items = self._scan()
        self.assertEqual([it["id"] for it in items], ["flat-model"])

    def test_absolute_config_path_still_wins(self):
        sub = self.root / "configs"
        sub.mkdir()
        cfg_file = sub / "strata-abs.json"
        cfg_file.write_text(json.dumps({"model_name": "abs-model"}),
                            encoding="utf-8")
        (self.root / "run-x.sh").write_text(
            "#!/bin/sh\nexec serve/server.py --config "
            + str(cfg_file) + "\n", encoding="utf-8")
        items = self._scan()
        self.assertEqual([it["id"] for it in items], ["abs-model"])


# ---------------------------------------------------------------- collector side
class CollectorSeparationTests(unittest.TestCase):
    """The collector plugin knows nothing of the control plane."""

    def test_collector_source_has_no_strata_import(self):
        src = Path(sc.__file__).read_text(encoding="utf-8")
        # `import strata_scan` (the data plane) is fine; the strata facade
        # and anything naming the guards are not
        self.assertIsNone(
            re.search(r"(?:^|\n)\s*(?:import|from)\s+strata\b", src),
            "collectors/strata.py must not import the strata facade (G4)")
        self.assertNotIn("loading_state", src)
        self.assertNotIn("models_ctl", src)

    def test_collector_module_exposes_no_control_plane(self):
        self.assertFalse(hasattr(sc, "models_ctl"))
        self.assertFalse(hasattr(sc, "strata"))

    def test_collect_engine_block_carries_null_loading(self):
        with mock.patch.object(config, "FAKE", False), \
             mock.patch.object(sc, "_threads_started", True), \
             mock.patch.object(sc, "_engine_snapshot",
                               lambda: _engine_down()):
            snap = sc.collect()
        engine = snap["strata"]["engine"]
        # the key is always present (shape contract), null from the collector
        self.assertIn("loading", engine)
        self.assertIsNone(engine["loading"])
        # engine down: the monitor block stays null too (collect() only
        # fills it for a running engine)
        self.assertIsNone(snap["strata"]["monitor"])

    def test_collect_ignores_the_load_guards(self):
        # a load in flight must not change the collector's output — only
        # the hub stamps it
        with strata._ctl_lock:
            strata._starting.clear()
            strata._starting["m1"] = time.monotonic()
        self.addCleanup(strata_ctl._clear_starting)
        with mock.patch.object(config, "FAKE", False), \
             mock.patch.object(sc, "_threads_started", True), \
             mock.patch.object(sc, "_engine_snapshot",
                               lambda: _engine_down()):
            snap = sc.collect()
        self.assertIsNone(snap["strata"]["engine"]["loading"])


# ---------------------------------------------------------- stop poll vs lock
class StopPollOutsideLockTests(unittest.TestCase):
    """The fresh engine poll in stop_model must not hold _ctl_lock — the same
    rule as start_model (K4): the 2 Hz SSE tick (loading_state every 500 ms)
    must not hang for the duration of the poll (up to ~1 s urlopen timeout)."""

    def setUp(self):
        self._old = {k: getattr(config, k)
                     for k in ("FAKE", "STRATA_DIR", "STOP_SCRIPT")}
        self.tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa-stoplock-")
        self.root = Path(self.tmp.name)
        _bootstrap.write_marker_stop(self.root)  # the stop script is in place
        config.FAKE = False
        config.STRATA_DIR = self.root
        config.STOP_SCRIPT = "rig-stop.sh"
        with strata._ctl_lock:
            strata._starting.clear()
            strata._stopping.clear()
            strata._start_procs.clear()
        self.addCleanup(self._restore)

    def _restore(self):
        for k, v in self._old.items():
            setattr(config, k, v)
        with strata._ctl_lock:
            strata._starting.clear()
            strata._stopping.clear()
            strata._start_procs.clear()
        self.tmp.cleanup()

    def test_poll_runs_outside_the_control_lock(self):
        entered = threading.Event()
        release = threading.Event()

        def slow_poll():
            entered.set()
            release.wait(timeout=10)
            return {"known": True, "up": True, "reason": "ok",
                    "model_id": "B", "state": "loading", "context": 1,
                    "parallel": 1, "port": config.ENGINE_PORT}

        results: list = []
        # a stop during a load: the _starting["B"] guard does not give a 409
        # but performs the stop (TASK.md contract)
        with strata._ctl_lock:
            strata._starting["B"] = time.monotonic()
        patches = [
            mock.patch.object(strata, "find_model",
                              lambda mid: {"id": mid, "starter": "run-b.sh"}),
            mock.patch.object(strata, "_engine_state_fresh", slow_poll),
            mock.patch.object(strata, "_run_capped",
                              lambda cmd, **kw: (0, b"")),
            mock.patch.object(strata.lastmodel, "mark_stopped",
                              lambda mid: None),
        ]
        for p in patches:
            p.start()
            self.addCleanup(p.stop)
        t = threading.Thread(
            target=lambda: results.append(strata.stop_model("B")))
        t.start()
        try:
            self.assertTrue(entered.wait(timeout=5),
                            "the engine poll never started")
            # while the poll is in flight the lock must be free:
            # loading_state() (the SSE tick) takes it
            acquired = strata._ctl_lock.acquire(timeout=1.0)
            if acquired:
                strata._ctl_lock.release()
            self.assertTrue(acquired,
                            "_ctl_lock is held during the engine poll "
                            "in stop_model")
        finally:
            release.set()
            t.join(timeout=10)
        self.assertEqual(len(results), 1)
        self.assertTrue(results[0].get("ok"), results[0])
        with strata._ctl_lock:
            self.assertNotIn("B", strata._starting)
            self.assertEqual(strata._stopping, {})

    def test_unknown_engine_still_refuses_the_stop(self):
        # TASK.md contract: known=false — 503 and the stop is NOT performed
        # (the poll now runs outside the lock, but that does not cancel the
        # refusal to decide)
        calls: list = []
        with strata._ctl_lock:
            strata._starting["B"] = time.monotonic()
        patches = [
            mock.patch.object(strata, "find_model",
                              lambda mid: {"id": mid, "starter": "run-b.sh"}),
            mock.patch.object(strata, "_engine_state_fresh",
                              lambda: {"up": False, "known": False,
                                       "reason": "timeout", "model_id": ""}),
            mock.patch.object(strata, "_run_capped",
                              lambda cmd, **kw: calls.append(cmd)),
        ]
        for p in patches:
            p.start()
            self.addCleanup(p.stop)
        res = strata.stop_model("B")
        self.assertEqual(res.get("code"), 503, res)
        self.assertEqual(calls, [])  # neither the script nor the native stop
        with strata._ctl_lock:
            self.assertEqual(strata._stopping, {})
            self.assertIn("B", strata._starting)  # the load guard is intact


# ----------------------------------------------------------------- hub side
class HubLoadingStampTests(unittest.TestCase):
    """The hub stamps the live load guard onto every snapshot it builds."""

    def setUp(self):
        with strata._ctl_lock:
            strata._starting.clear()
        self.addCleanup(strata_ctl._clear_starting)

    def _snap(self):
        return {"strata": {"engine": {"up": False, "known": True,
                                      "model_id": "", "state": "down"}}}

    def test_stamp_puts_the_live_guard_on_the_engine_block(self):
        with strata._ctl_lock:
            strata._starting["m1"] = time.monotonic()
        snap = self._snap()
        events._stamp_loading(snap)
        loading = snap["strata"]["engine"]["loading"]
        self.assertIsNotNone(loading)
        self.assertEqual(loading["model_id"], "m1")
        # since is wall-clock epoch, like loading_state() itself
        self.assertAlmostEqual(loading["since"], time.time(), delta=5.0)

    def test_engine_down_without_a_guard_is_none(self):
        snap = self._snap()
        events._stamp_loading(snap)
        self.assertIsNone(snap["strata"]["engine"]["loading"])

    def test_stamp_overwrites_the_collector_null(self):
        # the collector's block carries null; with a load in flight the hub
        # must replace it — the two sides compose into the UI contract
        with mock.patch.object(config, "FAKE", False), \
             mock.patch.object(sc, "_threads_started", True), \
             mock.patch.object(sc, "_engine_snapshot", lambda: _engine_down()):
            # collect() already carries the full snapshot shape: its "strata"
            # block is what the hub stamps onto
            snap = sc.collect()
        self.assertIsNone(snap["strata"]["engine"]["loading"])
        with strata._ctl_lock:
            strata._starting["m1"] = time.monotonic()
        events._stamp_loading(snap)
        self.assertEqual(snap["strata"]["engine"]["loading"]["model_id"],
                         "m1")

    def test_stamp_tolerates_missing_blocks(self):
        # a degraded snapshot keeps its contract shape; the stamp must not
        # crash on a missing strata/engine block
        events._stamp_loading({})
        events._stamp_loading({"strata": {}})
        events._stamp_loading({"strata": {"engine": None}})


# --------------------------------------------------------------- error gates
class HubErrorGateTests(unittest.TestCase):
    """Three separate error gates: one per failure source, same 10 s cadence."""

    def setUp(self):
        # the hub's stamp path reads the load guards: keep them empty
        with strata._ctl_lock:
            strata._starting.clear()
        self.addCleanup(strata_ctl._clear_starting)

    def _capture_hub_log(self):
        """Collect the rig-web.hub records; `seen` fires on the first one."""
        records: list = []
        seen = threading.Event()

        class _Handler(logging.Handler):
            def emit(self, record):
                records.append(record.getMessage())
                seen.set()

        handler = _Handler()
        logger = logging.getLogger("rig-web.hub")
        logger.addHandler(handler)
        self.addCleanup(logger.removeHandler, handler)
        return records, seen

    def _run_loop(self, target, *args):
        """Run target(stop) in a daemon thread; returns (thread, stop).

        The test stops the loop itself; the cleanups are the safety net.
        """
        stop = threading.Event()
        thread = threading.Thread(target=target, args=(stop, *args),
                                  daemon=True)
        thread.start()
        self.addCleanup(lambda: thread.join(timeout=10))
        self.addCleanup(stop.set)
        return thread, stop

    def test_module_gates_are_separate_and_cadenced(self):
        gates = (events._snap_err_gate, events._models_err_gate,
                 events._hist_err_gate)
        self.assertEqual(len({id(g) for g in gates}), 3,
                         "the gates must be separate instances")
        for gate in gates:
            self.assertEqual(gate.interval, 10.0,
                             "the cadence the timestamps had was 10 s")

    def test_gates_keep_separate_cadences(self):
        clock = _FakeClock()
        with mock.patch.object(events, "_snap_err_gate",
                               Throttled(10.0, clock=clock)), \
             mock.patch.object(events, "_models_err_gate",
                               Throttled(10.0, clock=clock)), \
             mock.patch.object(events, "_hist_err_gate",
                               Throttled(10.0, clock=clock)):
            # three sources failing in the same instant: each gets its own
            # window — one error must not consume another source's cadence
            self.assertTrue(events._snap_err_gate.allow())
            self.assertTrue(events._models_err_gate.allow())
            self.assertTrue(events._hist_err_gate.allow())
            # and none of them reopens within the interval
            self.assertFalse(events._snap_err_gate.allow())
            self.assertFalse(events._models_err_gate.allow())
            self.assertFalse(events._hist_err_gate.allow())
            clock.advance(10.0)
            self.assertTrue(events._snap_err_gate.allow())
            self.assertTrue(events._models_err_gate.allow())
            self.assertTrue(events._hist_err_gate.allow())

    def test_run_models_logs_through_its_own_gate(self):
        records, seen = self._capture_hub_log()

        def boom():
            raise OSError("model list down")

        hub = events.Hub()
        with mock.patch.object(events, "_models_err_gate", Throttled(10.0)), \
             mock.patch.object(events.models_ctl, "list_models", boom):
            thread, stop = self._run_loop(hub._run_models)
            self.assertTrue(seen.wait(timeout=10),
                            "the model-list poll error was not logged")
            stop.set()
            thread.join(timeout=10)
        self.assertFalse(thread.is_alive())
        self.assertIn("model list poll failed", records)

    def test_run_logs_snapshot_failure_through_its_gate(self):
        records, seen = self._capture_hub_log()

        def boom():
            raise RuntimeError("collector broke")

        hub = events.Hub()
        with mock.patch.object(events, "_snap_err_gate", Throttled(10.0)), \
             mock.patch.object(collectors, "collect_snapshot", boom):
            thread, stop = self._run_loop(hub._run)
            self.assertTrue(seen.wait(timeout=10),
                            "the snapshot error was not logged")
            stop.set()
            thread.join(timeout=10)
        self.assertFalse(thread.is_alive())
        self.assertIn("snapshot collection failed", records)

    def test_history_projection_failure_has_its_own_gate(self):
        records, seen = self._capture_hub_log()
        snap = {"strata": {"engine": {"up": False, "known": True,
                                      "model_id": ""}, "monitor": None}}
        hub = events.Hub()
        with mock.patch.object(events, "_hist_err_gate", Throttled(10.0)), \
             mock.patch.object(collectors, "collect_snapshot",
                               lambda: dict(snap)), \
             mock.patch.object(events, "_compact",
                               mock.Mock(side_effect=ValueError("junk"))):
            thread, stop = self._run_loop(hub._run)
            self.assertTrue(seen.wait(timeout=10),
                            "the history projection error was not logged")
            stop.set()
            thread.join(timeout=10)
        self.assertFalse(thread.is_alive())
        self.assertIn("history projection failed", records)
        # the snapshot itself succeeded: its gate never fired (one source's
        # failure does not emit another's errors)
        self.assertNotIn("snapshot collection failed", records)


class MissingStrataDirTests(unittest.TestCase):
    """Real mode: a missing starter dir is a scan failure; fake mode keeps
    the fixture fallback, and an existing empty dir is a valid empty list."""

    def setUp(self):
        self._old_dir = config.STRATA_DIR
        self._old_fake = config.FAKE
        self._old_cache = dict(strata._LIST_CACHE)
        self.tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa-missing-")
        self.addCleanup(self.tmp.cleanup)
        self.addCleanup(self._restore)
        self.missing = Path(self.tmp.name) / "does-not-exist"

    def _restore(self):
        config.STRATA_DIR = self._old_dir
        config.FAKE = self._old_fake
        strata._LIST_CACHE.update(**self._old_cache)

    def test_real_missing_dir_raises(self):
        config.FAKE = False
        config.STRATA_DIR = self.missing
        with self.assertRaises(FileNotFoundError) as caught:
            strata_scan._scan_starters()
        self.assertIn(str(self.missing), str(caught.exception))

    def test_fake_missing_dir_is_an_empty_scan(self):
        config.FAKE = True
        config.STRATA_DIR = self.missing
        self.assertEqual(strata_scan._scan_starters(), [])

    def test_real_existing_empty_dir_is_an_empty_scan(self):
        config.FAKE = False
        config.STRATA_DIR = Path(self.tmp.name)
        self.assertEqual(strata_scan._scan_starters(), [])

    def test_fake_missing_dir_still_gets_the_fixtures(self):
        config.FAKE = True
        config.STRATA_DIR = self.missing
        strata._LIST_CACHE.update(ts=0.0, data=None)
        result = strata.list_models()
        self.assertEqual(result["current"], fakes._FAKE_CURRENT)
        self.assertEqual(len(result["items"]), len(fakes._FAKE_MODELS))


class BrokenConfigEncodingTests(unittest.TestCase):
    """One invalid-UTF-8 config must not empty the whole model list."""

    def setUp(self):
        self._old_dir = config.STRATA_DIR
        self._old_fake = config.FAKE
        self._old_cache = dict(strata._LIST_CACHE)
        self.tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa-badcfg-")
        self.addCleanup(self.tmp.cleanup)
        self.addCleanup(self._restore)
        self.root = Path(self.tmp.name)

    def _restore(self):
        config.STRATA_DIR = self._old_dir
        config.FAKE = self._old_fake
        strata._LIST_CACHE.update(**self._old_cache)

    def test_parse_config_invalid_utf8_yields_zero_knobs(self):
        path = self.root / "strata-bad.json"
        path.write_bytes(b'{"model_name": "bad", "\xff}')  # noqa: E501
        self.assertEqual(strata_scan._parse_config(path),
                         {"model_name": "", "parallel": 0,
                          "context": 0, "prefill": 0})

    def test_one_bad_config_does_not_drop_the_good_entries(self):
        (self.root / "strata-good.json").write_text(json.dumps({
            "model_name": "good", "args": ["--max-context", "4096"],
        }), encoding="utf-8")
        (self.root / "strata-bad.json").write_bytes(b'\xff\xfe\x00broken')
        for name in ("run-good.sh", "run-bad.sh"):
            cfg = self.root / ("strata-good.json" if "good" in name
                               else "strata-bad.json")
            (self.root / name).write_text(
                f"#!/bin/sh\n# --config {cfg}\nexit 0\n", encoding="utf-8")
        config.FAKE = False
        config.STRATA_DIR = self.root
        strata._LIST_CACHE.update(ts=0.0, data=None)
        items = {it["id"]: it for it in strata.list_models()["items"]}
        self.assertIn("good", items)
        self.assertIn("bad", items)  # the broken config falls back to the id
        self.assertEqual(items["good"]["context"], 4096)
        self.assertEqual(items["bad"]["context"], 0)


if __name__ == "__main__":
    unittest.main(verbosity=2)
