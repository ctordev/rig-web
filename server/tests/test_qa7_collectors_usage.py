#!/usr/bin/env python3
"""QA-7: regressions for the audit fixes in collectors (usage/strata/gpu).

Covers the items the lead verified read-only on the rig (2026-12-15):

  * B8  — a malformed RIG_WEB_CPU_POWER_CMD must cost the CPU energy step,
          not the whole tick (prune/speeds/retention keep running);
  * B9  — the non-partial (model, ts, id) index: the speed-window query must
          lose its TEMP B-TREE sort, the migration must be idempotent;
  * B10 — a driver without enforced.power.limit: one 8-field retry instead of
          null topology after the grace window;
  * B11 — a dead engine poller: a too-old cache reports known=False instead
          of a frozen state, poller exceptions leave a trace;
  * the ledger's own contracts: energy integration gaps/hold windows with an
          injected clock, prune chunks, speed-window cleanup, the reset guard's
          2× retention, the MAX(0, …) clamp, the duration_s span fallback,
          the stage-storage merge keeping ``samples``, the alias negative
          cache, the slot map's recency order and a light writer/reader
          concurrency stress on one db.

Nothing here touches the production engine (8080), the live UI (8090) or the
repository journal: every db is a usage_sandbox temporary, every external
tool is patched.
"""
import logging
import sqlite3
import subprocess
import threading
import time
import unittest
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

from harness import usage_sandbox  # noqa: E402


def _request(rid: str, ts: float, **over) -> dict:
    req = {
        "id": rid, "time": ts, "prompt_tokens": 100, "reused": 10,
        "output_tokens": 20, "prompt_ms": 12.0, "decode_ms": 34.0,
        "duration_s": 0.05, "finish": "stop",
    }
    req.update(over)
    return req


def _insert_request(con, rid: str, ts: float, model: str = "m") -> None:
    con.execute(
        "INSERT INTO requests(id, ts, model, prompt_tokens, reused,"
        " output_tokens, prompt_ms, decode_ms, duration_s, finish, slot)"
        " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
        (rid, ts, model, 1, 0, 1, 0.0, 0.0, 0.0, "stop", None))


# the window query _refresh_speed issues for a model with no slot ever
# journaled (the B9 EXPLAIN target), verbatim from usage._WIN_COLS/_WIN_USABLE
_WINDOW_QUERY = (
    "SELECT ts, output_tokens, decode_ms, prompt_ms, duration_s, finish, slot"
    " FROM requests WHERE model='m' AND (decode_ms>0 OR duration_s>0)"
    " AND finish NOT IN ('cancel','disconnect')"
    " ORDER BY ts DESC, id DESC LIMIT 2000")


def _plan(con, query: str) -> str:
    return " ".join(str(row) for row in
                    con.execute("EXPLAIN QUERY PLAN " + query))


class ModelTsIdIndexMigrationTests(unittest.TestCase):
    """B9: the (model, ts, id) index migration on an old journal."""

    def test_old_journal_migrates_and_plan_loses_the_temp_btree(self):
        with usage_sandbox() as (usage, root):
            db = root / "usage.db"
            now = time.time()
            # an old journal: the current requests shape, but only the
            # (model, ts) index and the partial per-path ones
            con = sqlite3.connect(db)
            con.executescript("""
                CREATE TABLE requests(
                  id TEXT PRIMARY KEY, ts REAL NOT NULL, model TEXT NOT NULL,
                  prompt_tokens INTEGER NOT NULL, reused INTEGER NOT NULL,
                  output_tokens INTEGER NOT NULL, prompt_ms REAL NOT NULL,
                  decode_ms REAL NOT NULL, duration_s REAL NOT NULL DEFAULT 0,
                  finish TEXT NOT NULL, slot INTEGER);
                CREATE INDEX requests_model_ts ON requests(model, ts);
                CREATE INDEX requests_gen_ts
                  ON requests(model, ts, id) WHERE slot IS NULL;
                CREATE INDEX requests_slot_ts
                  ON requests(model, ts, id) WHERE slot IS NOT NULL;
            """)
            con.executemany(
                "INSERT INTO requests VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                [(f"r{i}", now - i, "m", 10, 0, 5, 1.0, 2000.0, 3.0, "stop",
                  None) for i in range(50)])
            con.commit()
            # before the migration the sort is a temp b-tree over every row
            # of the model — the very cost the index removes
            plan_before = _plan(con, _WINDOW_QUERY)
            self.assertIn("TEMP B-TREE", plan_before.upper())
            con.close()
            # the first connect migrates; the second one (a fresh process:
            # the ready flag is process-global) must be idempotent
            with usage._db_lock, usage._db({}) as con:
                plan_after = _plan(con, _WINDOW_QUERY)
            self.assertIn("requests_model_ts_id", plan_after)
            self.assertNotIn("TEMP B-TREE", plan_after.upper())
            usage._SCHEMA_READY = False
            with usage._db_lock, usage._db({}) as con:
                n_idx = con.execute(
                    "SELECT COUNT(*) FROM sqlite_master"
                    " WHERE type='index' AND name='requests_model_ts_id'"
                ).fetchone()[0]
                n_meta = con.execute(
                    "SELECT COUNT(*) FROM meta WHERE key='model_ts_id_v1'"
                ).fetchone()[0]
                n_rows = con.execute("SELECT COUNT(*) FROM requests").fetchone()[0]
            self.assertEqual(n_idx, 1)
            self.assertEqual(n_meta, 1)
            self.assertEqual(n_rows, 50)


class BrokenCpuPowerCmdTests(unittest.TestCase):
    """B8: the CPU energy step is isolated — a broken command costs that
    step only, prune and the rest of the tick keep running."""

    def test_tick_survives_and_prune_runs(self):
        with usage_sandbox() as (usage, _root):
            import config
            old_fake, old_cmd = config.FAKE, config.CPU_POWER_CMD
            config.FAKE = False
            # an unbalanced quote: shlex.split raises ValueError OUTSIDE
            # _cpu_power_w's own try (the incident's exact shape)
            config.CPU_POWER_CMD = 'echo "unbalanced'
            self.addCleanup(setattr, config, "FAKE", old_fake)
            self.addCleanup(setattr, config, "CPU_POWER_CMD", old_cmd)

            now = time.time()
            usage._record_requests("m", [
                _request("old-1", now - 100 * 86400),
                _request("new-1", now)])
            records: list = []

            class _Capture(logging.Handler):
                def emit(self, record):
                    records.append(record.getMessage())

            handler = _Capture()
            usage._log.addHandler(handler)
            self.addCleanup(usage._log.removeHandler, handler)
            usage._last_cpu_err_log = -1e9   # log deterministically
            usage._TICK_SEC = 0.05
            usage._CPU_EVERY = 1
            # the tick counter increments BEFORE the prune check, so the
            # first tick is tick=1: make every tick prune, or the test would
            # wait an hour for the first retention run
            usage._PRUNE_EVERY = 1
            stop = threading.Event()
            thread = threading.Thread(target=usage._worker_loop, args=(stop,),
                                      daemon=True, name="qa7-usage-b8")
            thread.start()
            ids = set()
            deadline = time.monotonic() + 5.0
            while time.monotonic() < deadline:
                with usage._db_lock, usage._db({}) as con:
                    ids = {r[0] for r in con.execute("SELECT id FROM requests")}
                if ids == {"new-1"}:
                    break
                time.sleep(0.02)
            stop.set()
            thread.join(5)
            self.assertFalse(thread.is_alive())      # the worker never died
            self.assertEqual(ids, {"new-1"})         # the old row was pruned
            self.assertTrue(
                any("cpu-power step failed" in m for m in records),
                f"the step failure must be logged (throttled): {records}")
            self.assertFalse(
                any("tick failed" in m for m in records),
                "the CPU step failure must not reach the tick's generic handler")
            with usage._db_lock, usage._db({}) as con:
                energy = con.execute("SELECT COUNT(*) FROM energy").fetchone()[0]
            self.assertEqual(energy, 0)              # nothing corrupt added


class _FakeClock:
    """Injected clock for the worker loop: time()/monotonic() share one axis
    the test moves forward between ticks. Every time() read is recorded so a
    tick can be waited for by value (the worker reads `now` once per tick)."""

    def __init__(self, t0: float = 1_000_000.0):
        self.t = t0
        self.reads: list = []
        self._lock = threading.Lock()

    def time(self) -> float:
        with self._lock:
            self.reads.append(self.t)
            return self.t

    def monotonic(self) -> float:
        return self.t

    def localtime(self, ts=None):
        return time.localtime(ts)   # the real stdlib function


def _tick_at(clock: _FakeClock, value: float, timeout: float = 5.0) -> bool:
    """Move the clock to `value`; wait until one full worker tick has run
    with it. The loop is sequential, so one more time() read after the first
    read of `value` proves the tick that read it finished every step."""
    clock.t = value
    deadline = time.monotonic() + timeout
    idx = None
    while time.monotonic() < deadline:
        with clock._lock:
            reads = list(clock.reads)
        if idx is None:
            if reads and reads[-1] >= value:
                idx = len(reads) - 1
        elif len(reads) > idx + 1:
            return True
        time.sleep(0.002)
    return False


class EnergyWorkerTests(unittest.TestCase):
    """The worker's energy integration with an injected clock (audit 6a):
    the gap rules (GPU 4×tick, CPU hold 30 s, CPU max gap 80 s) and the
    degradation without nvidia-smi/turbostat — exercised without waiting
    real seconds."""

    def _run_worker(self, usage, clock, gpu_w, cpu_w):
        usage.time = clock
        usage._TICK_SEC = 0.02
        usage._CPU_EVERY = 1
        usage._PRUNE_EVERY = 10 ** 9   # only the very first tick prunes
        usage._last_cpu_err_log = -1e9
        usage._fake_metrics = lambda now: None   # no synthetic requests
        usage.gpu.collect = lambda: (
            {"gpus": [{"power_w": gpu_w[0]}]} if gpu_w[0] is not None
            else {"gpus": []})
        usage._cpu_power_w = lambda now: cpu_w[0]
        stop = threading.Event()
        thread = threading.Thread(target=usage._worker_loop, args=(stop,),
                                  daemon=True, name="qa7-usage-worker")
        thread.start()
        self.addCleanup(self._shutdown, usage, stop, thread)
        return stop, thread

    @staticmethod
    def _shutdown(usage, stop, thread):
        stop.set()
        thread.join(5)
        usage.time = time   # the real module again

    @staticmethod
    def _energy(usage):
        with usage._db_lock, usage._db({}) as con:
            return con.execute(
                "SELECT COALESCE(SUM(gpu_wh),0), COALESCE(SUM(gpu_meas_s),0),"
                " COALESCE(SUM(cpu_wh),0), COALESCE(SUM(cpu_meas_s),0)"
                " FROM energy").fetchone()

    def test_gpu_integration_and_gap_reset(self):
        with usage_sandbox() as (usage, _root):
            clock = _FakeClock()
            stop, thread = self._run_worker(usage, clock, [100.0], [None])
            t0 = clock.t
            self.assertTrue(_tick_at(clock, t0))       # settle the first tick
            # the GPU gap cap is 4 × _TICK_SEC, read at call time: the
            # patched fast period scales it to 0.08 s (production: 4 × 5 s =
            # the audit's «> 20 s resets the cursor»). Same code path, the
            # gaps below straddle the cap. Expected energy is derived from
            # the clock values with the worker's own arithmetic so the
            # comparison is exact.
            g1 = t0 + 0.04          # inside the cap: integrates
            g2 = t0 + 0.16          # 0.12 s since g1: past the cap, discarded
            g3 = t0 + 0.20          # 0.04 s since g2: integrates again
            one = 100.0 * (g1 - t0) / 3600.0
            self.assertTrue(_tick_at(clock, g1))
            row = self._energy(usage)
            self.assertAlmostEqual(row[0], one, delta=1e-9)
            self.assertAlmostEqual(row[1], g1 - t0, delta=1e-9)
            # a gap past the cap is discarded, the cursor restarts — no
            # fictitious watts over the hole
            self.assertTrue(_tick_at(clock, g2))
            row = self._energy(usage)
            self.assertAlmostEqual(row[0], one, delta=1e-9)
            self.assertAlmostEqual(row[1], g1 - t0, delta=1e-9)
            self.assertTrue(_tick_at(clock, g3))
            row = self._energy(usage)
            self.assertAlmostEqual(row[0], 2 * one, delta=1e-9)
            self.assertAlmostEqual(row[1], 2 * (g1 - t0), delta=1e-9)
            self.assertTrue(thread.is_alive())         # the worker never died
            stop.set()

    def test_cpu_hold_window_and_max_gap(self):
        with usage_sandbox() as (usage, _root):
            clock = _FakeClock()
            stop, thread = self._run_worker(usage, clock, [None], [50.0])
            t0 = clock.t
            self.assertTrue(_tick_at(clock, t0))       # cursor established
            cpu1 = 50.0 * 10 / 3600.0
            self.assertTrue(_tick_at(clock, t0 + 10))  # +10 s of 50 W
            # turbostat starts failing (no passwordless sudo / gone): the
            # hold window bridges from the last REAL sample, at most 30 s
            usage._cpu_power_w = lambda now: None
            self.assertTrue(_tick_at(clock, t0 + 20))  # hold 10 s: bridged
            self.assertTrue(_tick_at(clock, t0 + 35))  # hold 25 s: bridged
            row = self._energy(usage)
            self.assertAlmostEqual(row[2], 3.5 * cpu1, places=6)
            self.assertAlmostEqual(row[3], 35.0, places=6)
            # past the hold (40 s > 30 s): nothing integrates over the hole
            self.assertTrue(_tick_at(clock, t0 + 50))
            row = self._energy(usage)
            self.assertAlmostEqual(row[2], 3.5 * cpu1, places=6)
            self.assertAlmostEqual(row[3], 35.0, places=6)
            # turbostat recovers: the gap (25 s) is under the 80 s cap, so
            # the bounded cursor integrates up to the restart
            usage._cpu_power_w = lambda now: 50.0
            self.assertTrue(_tick_at(clock, t0 + 60))
            row = self._energy(usage)
            self.assertAlmostEqual(row[2], 3.5 * cpu1 + 50.0 * 25 / 3600.0,
                                   places=6)
            self.assertAlmostEqual(row[3], 60.0, places=6)
            self.assertTrue(thread.is_alive())
            stop.set()

    def test_cpu_max_gap_discards_long_outage(self):
        with usage_sandbox() as (usage, _root):
            clock = _FakeClock()
            stop, thread = self._run_worker(usage, clock, [None], [50.0])
            t0 = clock.t
            self.assertTrue(_tick_at(clock, t0))
            # a 90 s outage is past the 80 s cap: discarded, not bridged
            self.assertTrue(_tick_at(clock, t0 + 90))
            row = self._energy(usage)
            self.assertEqual(row[2], 0.0)
            self.assertEqual(row[3], 0.0)
            self.assertTrue(_tick_at(clock, t0 + 100))
            row = self._energy(usage)
            self.assertAlmostEqual(row[2], 50.0 * 10 / 3600.0, places=6)
            stop.set()

    def test_missing_sensors_degrade_without_corrupting_energy(self):
        with usage_sandbox() as (usage, _root):
            import config
            old_fake = config.FAKE
            config.FAKE = False    # the real _cpu_power_w path (no fake watts)
            self.addCleanup(setattr, config, "FAKE", old_fake)
            clock = _FakeClock()
            # no turbostat, no nvidia-smi (the sandbox gpu stub lists nothing)
            usage._find_turbostat = lambda: None
            usage.time = clock
            usage._TICK_SEC = 0.02
            usage._CPU_EVERY = 1
            usage._PRUNE_EVERY = 10 ** 9
            usage._fake_metrics = lambda now: None
            records: list = []

            class _Capture(logging.Handler):
                def emit(self, record):
                    records.append(record.getMessage())

            handler = _Capture()
            usage._log.addHandler(handler)
            self.addCleanup(usage._log.removeHandler, handler)
            stop = threading.Event()
            thread = threading.Thread(target=usage._worker_loop, args=(stop,),
                                      daemon=True, name="qa7-usage-degrade")
            thread.start()
            try:
                self.assertTrue(_tick_at(clock, clock.t))
                self.assertTrue(_tick_at(clock, clock.t + 15))
                self.assertTrue(thread.is_alive())
                self.assertEqual(self._energy(usage), (0.0, 0.0, 0.0, 0.0))
                self.assertFalse(any("tick failed" in m for m in records),
                                 records)
            finally:
                stop.set()
                thread.join(5)


class EngineStaleCacheTests(unittest.TestCase):
    """B11: a dead engine poller must not freeze the UI's engine state — a
    too-old cache reports the state as unknown (known=False), and the
    poller's exceptions leave a trace instead of vanishing."""

    def setUp(self):
        from collectors import strata as sc
        self.sc = sc
        self._old_started = sc._threads_started
        sc._threads_started = True    # keep the real poller threads out
        self._old_cache = dict(sc._ENGINE_CACHE)
        self.addCleanup(self._restore)

    def _restore(self):
        self.sc._ENGINE_CACHE.update(self._old_cache)
        self.sc._threads_started = self._old_started

    def test_stale_cache_reports_unknown_not_frozen_state(self):
        sc = self.sc
        with sc._ENGINE_LOCK:
            sc._ENGINE_CACHE.update(
                ts=time.monotonic() - sc._ENGINE_STALE_SEC - 1.0,
                data=sc._engine_result(up=True, known=True, reason="ok",
                                       model_id="frozen", state="loaded"))
        eng = sc._engine_snapshot()
        self.assertFalse(eng["up"])
        self.assertFalse(eng["known"])
        self.assertEqual(eng["reason"], "stale")
        self.assertNotEqual(eng.get("model_id"), "frozen")

    def test_fresh_cache_is_served(self):
        sc = self.sc
        with sc._ENGINE_LOCK:
            sc._ENGINE_CACHE.update(
                ts=time.monotonic(),
                data=sc._engine_result(up=True, known=True, reason="ok",
                                       model_id="live", state="loaded"))
        eng = sc._engine_snapshot()
        self.assertTrue(eng["up"])
        self.assertEqual(eng["model_id"], "live")

    def test_poller_exception_is_logged_and_loop_survives(self):
        sc = self.sc
        calls: list = []

        def boom():
            calls.append(1)
            raise RuntimeError("injected poller failure")

        records: list = []

        class _Capture(logging.Handler):
            def emit(self, record):
                records.append(record.getMessage())

        logger = logging.getLogger("rig-web.collectors.strata")
        handler = _Capture()
        logger.addHandler(handler)
        old_sec = sc._ENGINE_CACHE_SEC
        old_poll = sc._poll_engine_fresh
        sc._ENGINE_CACHE_SEC = 0.05
        sc._last_engine_err_log = -1e9   # log deterministically
        thread = threading.Thread(target=sc._engine_loop, daemon=True,
                                  name="qa7-engine-loop")
        # boom stays patched for the rest of the process on purpose: the
        # production loop has no stop event, and restoring the real poller
        # would make the abandoned daemon re-write the engine cache after
        # cleanup. boom never returns, so the cache keeps whatever the test
        # left in it; its failures are throttled to one line per 30 s.
        sc._poll_engine_fresh = boom
        try:
            thread.start()
            deadline = time.monotonic() + 5.0
            while time.monotonic() < deadline and len(calls) < 3:
                time.sleep(0.01)
            # the loop keeps running after an exception (it did before —
            # silently); the difference is the trace and the age check
            self.assertGreaterEqual(
                len(calls), 2, "the loop must keep running")
            self.assertTrue(
                any("engine poller failed" in m for m in records),
                f"the exception must be logged (throttled): {records}")
        finally:
            sc._ENGINE_CACHE_SEC = old_sec
            logger.removeHandler(handler)
            self.addCleanup(setattr, sc, "_poll_engine_fresh", old_poll)


class NvidiaFallbackTests(unittest.TestCase):
    """B10: a driver without enforced.power.limit rejects the 9-field query;
    the collector must retry once with 8 fields instead of dropping the cards
    to null topology after the grace window."""

    def setUp(self):
        from collectors import gpu
        self.gpu = gpu
        self._old_path = gpu._SMI["path"]
        self._old_checked = gpu._SMI["checked"]
        gpu._SMI["path"] = "/fake/nvidia-smi"
        gpu._SMI["checked"] = float("inf")   # no re-probe

    def tearDown(self):
        self.gpu._SMI["path"] = self._old_path
        self.gpu._SMI["checked"] = self._old_checked

    @staticmethod
    def _cp(rc: int, stdout: str) -> subprocess.CompletedProcess:
        return subprocess.CompletedProcess(args=[], returncode=rc,
                                           stdout=stdout, stderr="")

    def test_parse_eight_columns(self):
        cards = self.gpu._parse_nvidia(
            "0, Tesla V100-SXM2-32GB, 55, 1024, 32768, 45, 66.2, 300.0",
            columns=8)
        self.assertEqual(len(cards), 1)
        c = cards[0]
        self.assertEqual(c["util_pct"], 55.0)
        self.assertEqual(c["mem_used_mib"], 1024)
        self.assertEqual(c["mem_total_mib"], 32768)
        self.assertEqual(c["temp_c"], 45)
        self.assertEqual(c["power_w"], 66.2)
        # no enforced field: the configured limit is the cap
        self.assertEqual(c["power_limit"], 300.0)

    def test_parse_eight_columns_strictness(self):
        # a half-parsed row is a failed reading, not a card with zeros
        self.assertEqual(
            self.gpu._parse_nvidia("0, V100, 55, abc, 32768, 45, 66.2, 300.0",
                                   columns=8), [])
        # N/A sensors stay valid-but-null in the 8-column variant too
        cards = self.gpu._parse_nvidia(
            "0, V100, [N/A], [N/A], [N/A], [N/A], [N/A], [N/A]", columns=8)
        self.assertEqual(len(cards), 1)
        self.assertIsNone(cards[0]["power_w"])
        self.assertIsNone(cards[0]["power_limit"])

    def test_query_nine_columns_work_no_retry(self):
        calls: list = []

        def fake_run(args, timeout=2, **kw):
            calls.append(list(args))
            return self._cp(
                0, "0, Tesla V100, 50, 1024, 32768, 45, 66.2, 300.0, 150.0\n")

        with mock.patch.object(self.gpu, "run_tool", fake_run):
            cards, why = self.gpu._query_nvidia()
        self.assertEqual(why, "")
        self.assertEqual(len(cards), 1)
        self.assertEqual(cards[0]["power_limit"], 150.0)
        self.assertEqual(len(calls), 1)

    def test_query_retries_without_enforced(self):
        calls: list = []

        def fake_run(args, timeout=2, **kw):
            calls.append(list(args))
            if "enforced.power.limit" in args[1]:
                # the driver rejects the unknown field wholesale
                return self._cp(1, "")
            return self._cp(
                0, "0, Tesla V100, 50, 1024, 32768, 45, 66.2, 300.0\n"
                   "1, Tesla V100, 60, 2048, 32768, 47, 70.1, 300.0\n")

        with mock.patch.object(self.gpu, "run_tool", fake_run):
            cards, why = self.gpu._query_nvidia()
        self.assertEqual(why, "")
        self.assertEqual(len(cards), 2)
        self.assertEqual([c["power_limit"] for c in cards], [300.0, 300.0])
        self.assertEqual(len(calls), 2)   # exactly one retry

    def test_query_both_fail(self):
        def fake_run(args, timeout=2, **kw):
            return self._cp(1, "")

        with mock.patch.object(self.gpu, "run_tool", fake_run):
            cards, why = self.gpu._query_nvidia()
        self.assertIsNone(cards)
        self.assertIn("exit", why)

    def test_query_empty_output_retries(self):
        calls: list = []

        def fake_run(args, timeout=2, **kw):
            calls.append(list(args))
            if "enforced.power.limit" in args[1]:
                return self._cp(0, "\n")   # an empty answer: retry once
            return self._cp(0, "0, V100, 50, 1, 2, 3, 4.0, 300.0\n")

        with mock.patch.object(self.gpu, "run_tool", fake_run):
            cards, why = self.gpu._query_nvidia()
        self.assertEqual(why, "")
        self.assertEqual(len(cards), 1)
        self.assertEqual(len(calls), 2)


class ComfyFallbackShapeTests(unittest.TestCase):
    """The degraded comfy.progress block must carry every key the live
    snapshot does — `status_updated` was missing, so a fallback snapshot
    differed in shape from a real idle state."""

    def test_fallback_matches_live_shape(self):
        import collectors
        import comfy
        live = comfy.progress_snapshot()
        self.assertEqual(set(collectors._BLOCKS["comfy"]["progress"]),
                         set(live))
        self.assertIn("status_updated", collectors._BLOCKS["comfy"]["progress"])
        # the registry fallbacks share the single source of truth
        self.assertEqual(
            set(collectors.fallbacks()["comfy"]["progress"]), set(live))


class SlotMapOrderTests(unittest.TestCase):
    """The slot map must be least-recently-seen ordered: a request in flight
    for a long time (re-sampled every telemetry tick) used to keep its
    first-seen position and be truncated first — losing exactly the slot
    evidence of the long requests."""

    def setUp(self):
        from collectors import strata as sc
        self.sc = sc
        self._clear()
        self.addCleanup(self._clear)

    def _clear(self):
        with self.sc._SLOT_MAP_LOCK:
            self.sc._SLOT_MAP.clear()

    def test_resampled_request_moves_to_the_newest_end(self):
        sc = self.sc
        sc._note_slots({"work": {"requests": [
            {"id": "k0", "slot": 1}, {"id": "k1", "slot": 2}]}})
        sc._note_slots({"work": {"requests": [{"id": "k0", "slot": 1}]}})
        keys = list(sc._SLOT_MAP)
        self.assertEqual(keys[-1], "k0")
        self.assertEqual(sc._SLOT_MAP["k0"], 1)

    def test_long_lived_request_survives_truncation(self):
        sc = self.sc
        # a request seen first, then re-sampled while 4000+ other ids flow
        # through the map: it must not be the one truncated
        sc._note_slots({"work": {"requests": [{"id": "long", "slot": 7}]}})
        for i in range(sc._SLOT_MAP_CAP + 500):
            batch = [{"id": f"r{i}", "slot": i % 8}]
            if i % 100 == 0:
                batch.append({"id": "long", "slot": 7})   # still in flight
            sc._note_slots({"work": {"requests": batch}})
        with sc._SLOT_MAP_LOCK:
            self.assertLessEqual(len(sc._SLOT_MAP), sc._SLOT_MAP_CAP)
            self.assertIn("long", sc._SLOT_MAP)
            self.assertEqual(sc._SLOT_MAP["long"], 7)


class AnswerRateDerivationTests(unittest.TestCase):
    """The aggregate answer rate is derived from the output counter's delta,
    not from the engine's state-gated live.tok_s: while the most recently
    started request reads its prompt the gated field is null even when other
    slots decode, and the speed chart stands still (2026-12-17 report)."""

    def setUp(self):
        from collectors import strata as sc
        self.sc = sc
        self._old_prev = sc._RATE_PREV
        self.addCleanup(self._restore)

    def _restore(self):
        self.sc._RATE_PREV = self._old_prev

    def _sample(self, counter, sampled_at, instance="eng-1", answer=None,
                window=None):
        return {
            "sampled_at": sampled_at,
            "instance": {"id": instance},
            "rates": {"answer_tok_s": answer, "answer_window_s": window,
                      "prefill_tok_s": 1200.0,
                      "output_tokens_server_counter": counter},
        }

    def test_first_sample_keeps_the_engine_value(self):
        d = self._sample(1000, 100.0, answer=12.0, window=2.0)
        self.sc._note_answer_rate(d)
        self.assertEqual(d["rates"]["answer_tok_s"], 12.0)
        self.assertEqual(d["rates"]["answer_window_s"], 2.0)

    def test_counter_delta_derives_the_aggregate(self):
        self.sc._note_answer_rate(self._sample(1000, 100.0))
        d = self._sample(1120, 101.0)   # 120 tokens in 1 s
        self.sc._note_answer_rate(d)
        self.assertEqual(d["rates"]["answer_tok_s"], 120.0)
        self.assertEqual(d["rates"]["answer_window_s"], 1.0)

    def test_derivation_stands_when_the_gate_nulls_out(self):
        # the whole point of the fix: the engine reports answer_tok_s=null
        # while the last request reads its prompt; the derived rate must
        # stand in its place (and over any stale non-null value)
        self.sc._note_answer_rate(self._sample(1000, 100.0))
        d = self._sample(1150, 101.0, answer=999.0)
        self.sc._note_answer_rate(d)
        self.assertEqual(d["rates"]["answer_tok_s"], 150.0)

    def test_engine_restart_resets_the_baseline(self):
        self.sc._note_answer_rate(self._sample(1000, 100.0))
        d = self._sample(5, 101.0, instance="eng-2", answer=9.0)
        self.sc._note_answer_rate(d)
        self.assertEqual(d["rates"]["answer_tok_s"], 9.0)

    def test_counter_regression_keeps_the_engine_value(self):
        self.sc._note_answer_rate(self._sample(1000, 100.0))
        d = self._sample(900, 101.0, answer=7.0)
        self.sc._note_answer_rate(d)
        self.assertEqual(d["rates"]["answer_tok_s"], 7.0)

    def test_gap_past_the_cap_is_not_a_rate(self):
        self.sc._note_answer_rate(self._sample(1000, 100.0))
        d = self._sample(5000, 200.0, answer=3.0)   # dt=100s > the 30s cap
        self.sc._note_answer_rate(d)
        self.assertEqual(d["rates"]["answer_tok_s"], 3.0)
        # the baseline re-anchors on the new sample: the next one derives
        d2 = self._sample(5040, 201.0)
        self.sc._note_answer_rate(d2)
        self.assertEqual(d2["rates"]["answer_tok_s"], 40.0)

    def test_malformed_sample_does_not_break_the_chain(self):
        # the counter is cumulative: a junk sample in between leaves the
        # delta between the two valid samples around it correct
        self.sc._note_answer_rate(self._sample(1000, 100.0))
        self.sc._note_answer_rate({"rates": "garbage"})
        self.sc._note_answer_rate({"sampled_at": "x"})
        d = self._sample(1100, 101.0)
        self.sc._note_answer_rate(d)
        self.assertEqual(d["rates"]["answer_tok_s"], 100.0)


class PruneRetentionTests(unittest.TestCase):
    """Prune: chunked deletes, the speed-window cleanup for models whose raw
    rows are gone, and the reset guard's 2× retention."""

    def test_prune_deletes_old_rows_in_chunks(self):
        with usage_sandbox() as (usage, _root):
            now = time.time()
            old_cut = now - 100 * 86400
            with usage._db_lock, usage._db({}) as con:
                con.executemany(
                    "INSERT INTO requests(id, ts, model, prompt_tokens, reused,"
                    " output_tokens, prompt_ms, decode_ms, duration_s, finish,"
                    " slot) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    [(f"old{i}", old_cut + i, "m", 1, 0, 1, 0.0, 0.0, 0.0,
                      "stop", None) for i in range(6000)]
                    + [("new1", now, "m", 1, 0, 1, 0.0, 0.0, 0.0, "stop",
                        None)])
            deleted = usage._prune_old_rows({})
            self.assertEqual(deleted, 6000)   # 5000 + 1000, the guard holds
            with usage._db_lock, usage._db({}) as con:
                left = con.execute("SELECT COUNT(*) FROM requests").fetchone()[0]
            self.assertEqual(left, 1)

    def test_prune_clears_speed_windows_of_pruned_models(self):
        with usage_sandbox() as (usage, _root):
            now = time.time()
            usage._record_requests("ghost", [
                _request("g1", now - 100 * 86400)])
            usage._record_requests("live", [_request("l1", now)])
            with usage._db_lock, usage._db({}) as con:
                before = {r[0] for r in
                          con.execute("SELECT model FROM agg_speed")}
            self.assertEqual(before, {"ghost", "live"})
            usage._prune_old_rows({})
            with usage._db_lock, usage._db({}) as con:
                after = {r[0] for r in
                         con.execute("SELECT model FROM agg_speed")}
            self.assertEqual(after, {"live"})
            # the stale window must not hang in /api/stats either
            stats = usage.get_stats("all")
            self.assertEqual({s["model"] for s in stats["speeds"]}, {"live"})

    def test_reset_guard_outlives_raw_retention(self):
        with usage_sandbox() as (usage, _root):
            now = time.time()
            # older than the raw retention but younger than 2× it: the engine
            # could still re-offer these ids from its deque after a restart
            guard_old = now - (usage._RETENTION_DAYS + 1) * 86400
            guard_vold = now - (2 * usage._RETENTION_DAYS + 1) * 86400
            usage._RESET_IDS.update({"g1", "g2"})
            with usage._db_lock, usage._db({}) as con:
                con.executemany("INSERT INTO reset_guard(id, ts) VALUES(?,?)",
                                [("g1", guard_old), ("g2", guard_vold)])
            usage._prune_old_rows({})
            with usage._db_lock, usage._db({}) as con:
                left = {r[0] for r in
                        con.execute("SELECT id FROM reset_guard")}
            self.assertEqual(left, {"g1"})
            self.assertIn("g1", usage._RESET_IDS)
            self.assertNotIn("g2", usage._RESET_IDS)


class ResetClampTests(unittest.TestCase):
    """The per-model reset subtracts the model's agg_model sums from
    agg_hour; a divergent rollup must not push the hour negative."""

    def test_per_model_reset_clamps_divergent_rollups(self):
        with usage_sandbox() as (usage, _root):
            now = time.time()
            usage._record_requests("A", [_request("a1", now - 5)])
            h = usage._hour_start(now - 5)
            with usage._db_lock, usage._db({}) as con:
                # divergence: the hour says less than the model breakdown
                con.execute(
                    "UPDATE agg_hour SET requests=2, prompt=200, reused=0,"
                    " output=0, prompt_ms=0, decode_ms=0 WHERE hour=?", (h,))
                con.execute(
                    "INSERT OR REPLACE INTO agg_model(model, hour, requests,"
                    " prompt, reused, output, prompt_ms, decode_ms, last_ts)"
                    " VALUES('A', ?, 5, 500, 0, 0, 0, 0, ?)", (h, now))
                con.execute(
                    "INSERT OR REPLACE INTO agg_model(model, hour, requests,"
                    " prompt, reused, output, prompt_ms, decode_ms, last_ts)"
                    " VALUES('B', ?, 1, 100, 0, 0, 0, 0, ?)", (h, now))
            result = usage.reset("A")
            self.assertTrue(result.get("ok"), result)
            with usage._db_lock, usage._db({}) as con:
                rows = con.execute(
                    "SELECT hour, requests, prompt FROM agg_hour").fetchall()
                b = con.execute(
                    "SELECT requests FROM agg_model WHERE model='B'").fetchone()
                a = con.execute(
                    "SELECT 1 FROM agg_model WHERE model='A'").fetchone()
            self.assertTrue(all(r >= 0 and p >= 0 for _h, r, p in rows), rows)
            self.assertIsNone(a)
            self.assertEqual(b, (1,))   # another model's history survives


class DurationFallbackTests(unittest.TestCase):
    """The speed window recovers the decode span of rows whose engine left
    decode_ms empty from duration_s instead of dropping them."""

    def test_spans_recover_decode_from_duration(self):
        with usage_sandbox() as (usage, _root):
            rows = [
                # decode_ms 0: the span is [ts + prompt_ms, ts + duration_s]
                (100.0, 50, 0.0, 1000.0, 30.0, "stop", None),
                # neither timing: the row cannot be placed in time
                (100.0, 50, 0.0, 0.0, 0.0, "stop", None),
            ]
            self.assertEqual(usage._spans(rows), [(101.0, 130.0, 50, None)])

    def test_speed_window_includes_duration_fallback_rows(self):
        with usage_sandbox() as (usage, _root):
            now = time.time()
            usage._record_requests("m-dur", [
                _request("d1", now - 60, prompt_ms=1000.0, decode_ms=0.0,
                         duration_s=10.0, output_tokens=90)])
            stats = usage.get_stats("day")
            sp = next(s for s in stats["speeds"] if s["model"] == "m-dur")
            self.assertEqual(sp["requests"], 1)
            self.assertEqual(sp["solo_requests"], 1)
            # 90 tokens over the recovered 9 s decode span
            self.assertAlmostEqual(sp["tps_stream"], 10.0, places=1)


class StageStorageSamplesTests(unittest.TestCase):
    """An interrupted stage migration (both *_old and the live table with
    samples) must not lose the rolling windows of the last durations."""

    def test_interrupted_stage_migration_keeps_samples(self):
        with usage_sandbox() as (usage, root):
            db = root / "usage.db"
            con = sqlite3.connect(db)
            con.executescript("""
                CREATE TABLE comfy_stage_times_old(
                  stage TEXT NOT NULL, runs INTEGER NOT NULL DEFAULT 0,
                  total_sec REAL NOT NULL DEFAULT 0, last_sec REAL,
                  updated REAL NOT NULL DEFAULT 0,
                  PRIMARY KEY (stage));
                INSERT INTO comfy_stage_times_old
                  VALUES('sampling', 3, 30.0, 12.0, 100.0);
                CREATE TABLE comfy_stage_times(
                  model TEXT NOT NULL DEFAULT '—', stage TEXT NOT NULL,
                  runs INTEGER NOT NULL DEFAULT 0,
                  total_sec REAL NOT NULL DEFAULT 0, last_sec REAL,
                  first REAL, samples TEXT,
                  updated REAL NOT NULL DEFAULT 0,
                  PRIMARY KEY (model, stage));
                INSERT INTO comfy_stage_times
                  VALUES('m1', 'loading', 2, 10.0, 6.0, 90.0,
                         '[4.0, 6.0]', 110.0);
            """)
            con.commit()
            con.close()
            with usage._db_lock, usage._db({}) as con:
                old_gone = con.execute(
                    "SELECT 1 FROM sqlite_master"
                    " WHERE name='comfy_stage_times_old'").fetchone()
            self.assertIsNone(old_gone)
            rows = usage.load_comfy_stage_times()
            by_key = {(r["model"], r["stage"]): r for r in rows}
            self.assertIn(("m1", "loading"), by_key)
            # the live row's samples survived the merge
            self.assertEqual(by_key[("m1", "loading")]["samples"], [4.0, 6.0])
            # the old-shape row merged in with NULL samples
            self.assertIn(("—", "sampling"), by_key)
            self.assertIsNone(by_key[("—", "sampling")]["samples"])


class ModelAliasesNegativeCacheTests(unittest.TestCase):
    """A failed (or empty) alias scan must be cached briefly, not rescanned
    on every 5 s tick: the old truthiness check never hit on an empty map."""

    def test_failed_scan_is_cached_briefly(self):
        with usage_sandbox() as (usage, _root):
            calls: list = []

            def boom():
                calls.append(1)
                raise OSError("unreadable starter dir")

            with mock.patch("strata.list_models", side_effect=boom):
                usage._model_aliases()
                usage._model_aliases()
                self.assertEqual(len(calls), 1)   # the failure is cached
                # expire the short fail TTL: the next call rescans
                usage._ALIAS_CACHE["ts"] -= usage._ALIAS_FAIL_TTL_SEC + 1.0
                usage._model_aliases()
                self.assertEqual(len(calls), 2)
            self.assertFalse(usage._ALIAS_CACHE.get("ok", True))

    def test_successful_empty_scan_is_cached_too(self):
        with usage_sandbox() as (usage, _root):
            calls: list = []

            def empty():
                calls.append(1)
                return {"items": []}

            with mock.patch("strata.list_models", side_effect=empty):
                usage._model_aliases()
                usage._model_aliases()
            self.assertEqual(len(calls), 1)
            self.assertTrue(usage._ALIAS_CACHE.get("ok", True))


class ConcurrencyTests(unittest.TestCase):
    """The worker path and the API readers on one db in several threads: no
    deadlock, no lost rows (a light stress on a temporary journal)."""

    def test_writers_and_readers_share_one_db(self):
        with usage_sandbox() as (usage, _root):
            errors: list = []
            stop = threading.Event()

            def writer(tag: str):
                try:
                    for i in range(30):
                        now = time.time()
                        usage._record_requests(
                            f"m-{tag}",
                            [_request(f"{tag}-{i}-{j}", now - j)
                             for j in range(5)])
                except Exception as exc:  # noqa: BLE001
                    errors.append(exc)

            def reader():
                try:
                    while not stop.is_set():
                        usage.get_stats("week")
                        usage.get_prices()
                except Exception as exc:  # noqa: BLE001
                    errors.append(exc)

            threads = [threading.Thread(target=writer, args=(t,))
                       for t in "ab"]
            threads += [threading.Thread(target=reader) for _ in range(2)]
            for t in threads:
                t.start()
            for t in threads[:2]:
                t.join(30)
            stop.set()
            for t in threads:
                t.join(10)
            self.assertEqual(errors, [])
            self.assertFalse(any(t.is_alive() for t in threads))
            stats = usage.get_stats("week")
            self.assertEqual(stats["totals"]["requests"], 2 * 30 * 5)
            with usage._db_lock, usage._db({}) as con:
                n = con.execute("SELECT COUNT(*) FROM requests").fetchone()[0]
            self.assertEqual(n, 2 * 30 * 5)


class ResetGuardCoverageTests(unittest.TestCase):
    """The reset guard must cover every id the DELETE touches: the old top-N
    cap ordered by admission time let a long request that was still in the
    engine's deque come back after a restart (the in-memory fast path is
    empty then)."""

    def test_guard_covers_all_deleted_ids_not_only_the_newest(self):
        with usage_sandbox() as (usage, _root):
            now = time.time()
            n = 10002   # more than the old 10 000-id cap
            with usage._db_lock, usage._db({}) as con:
                con.executemany(
                    "INSERT INTO requests(id, ts, model, prompt_tokens,"
                    " reused, output_tokens, prompt_ms, decode_ms,"
                    " duration_s, finish, slot) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    [(f"r{i}", now - (n - i), "m", 1, 0, 1, 0.0, 0.0,
                      0.0, "stop", None) for i in range(n)])
            result = usage.reset("m")
            self.assertTrue(result.get("ok"), result)
            self.assertEqual(result["deleted"]["requests"], n)

            # a fresh process: the in-memory fast path is empty, only the
            # persistent guard remains
            for name in ("_SEEN_IDS", "_SEEN_SET", "_RESET_IDS"):
                obj = getattr(usage, name, None)
                if hasattr(obj, "clear"):
                    obj.clear()
            # the engine's deque re-offers the OLDEST id: its admission time
            # is older than any top-N window the guard used to cover
            usage._record_requests("m", [_request("r0", now - n)])
            with usage._db_lock, usage._db({}) as con:
                self.assertEqual(con.execute(
                    "SELECT COUNT(*) FROM requests").fetchone()[0], 0)


class StopWorkerTimeoutTests(unittest.TestCase):
    """A stop whose join timed out leaves the worker alive: the started flag
    must stay set so the next start never spawns a twin (two workers would
    integrate the same watts twice)."""

    def test_timed_out_stop_keeps_a_single_worker(self):
        with usage_sandbox() as (usage, _root):
            ing = usage.usage_ingest   # the live owner behind the facade
            old_loop = ing._worker_loop
            gate = threading.Event()
            ing._worker_loop = lambda *a, **k: gate.wait()
            self.addCleanup(setattr, ing, "_worker_loop", old_loop)

            # a worker that ignores the stop event (a stuck tick): the join
            # in stop_worker times out and the thread stays alive
            stuck_gate = threading.Event()
            stuck = threading.Thread(target=stuck_gate.wait, daemon=True,
                                     name="qa7-stuck-worker")
            stuck.start()
            ing._worker_started = True
            ing._worker_thread = stuck

            usage.stop_worker(timeout=0.1)
            self.assertTrue(ing._worker_started)
            self.assertIs(ing._worker_thread, stuck)

            # a start while the old worker is alive must not create a twin
            usage.start_worker()
            self.assertIs(ing._worker_thread, stuck)

            # the stuck worker finally exits: it is reaped and the next start
            # spawns a fresh worker
            stuck_gate.set()
            stuck.join(5)
            usage.start_worker()
            fresh = ing._worker_thread
            self.assertIsNot(fresh, stuck)
            self.assertTrue(fresh.is_alive())

            gate.set()
            fresh.join(5)
            self.assertFalse(fresh.is_alive())


class AliasRecoveryMigrationTests(unittest.TestCase):
    """Rows journaled under the raw engine spelling while the alias scan was
    failing must be migrated when the scan recovers — the one-time migration
    at worker start only ever saw a healthy scan."""

    def test_recovery_reruns_the_name_migration(self):
        import json as _json
        import tempfile
        from pathlib import Path
        starter = tempfile.TemporaryDirectory(prefix="rig-web-qa-aliases-")
        self.addCleanup(starter.cleanup)
        with usage_sandbox(strata_dir=starter.name) as (usage, _root):
            ing = usage.usage_ingest
            (Path(starter.name) / "strata-test.json").write_text(
                _json.dumps({"args": ["serve", "--native",
                                      "/models/Qwen4-Test.strata"]}))
            now = time.time()

            def boom():
                raise OSError("unreadable starter dir")

            # the outage: the scan fails, the row journals under the raw
            # engine spelling (the resolver cannot map it)
            with mock.patch("strata.list_models", side_effect=boom):
                usage._model_aliases()
                self.assertFalse(usage._ALIAS_CACHE.get("ok", True))
                usage._record_requests("Qwen4-Test.strata",
                                       [_request("raw-1", now - 5)])
            # recovery: the scan succeeds again — the dirty flag is set …
            items = {"items": [{"id": "test-model",
                                "config": "strata-test.json",
                                "parallel": 4}]}
            with mock.patch("strata.list_models", return_value=items):
                usage._ALIAS_CACHE["ts"] -= usage._ALIAS_FAIL_TTL_SEC + 1.0
                usage._model_aliases()
                self.assertTrue(ing._ALIASES_DIRTY)
                # … and the worker's re-run migrates the outage rows
                usage._migrate_dirty_names()
            self.assertFalse(ing._ALIASES_DIRTY)
            with usage._db_lock, usage._db({}) as con:
                models = {r[0] for r in con.execute(
                    "SELECT DISTINCT model FROM requests")}
            self.assertEqual(models, {"test-model"})
            # a no-op while the flag is clear
            usage._migrate_dirty_names()


class TurbostatRecheckTests(unittest.TestCase):
    """The found turbostat path is re-checked too: removing the package must
    not disable cpu_wh silently until the next restart."""

    def test_found_path_is_rechecked_after_the_minute(self):
        with usage_sandbox() as (usage, _root):
            ing = usage.usage_ingest
            old_path, old_ts = ing._turbostat, ing._turbostat_ts
            self.addCleanup(setattr, ing, "_turbostat", old_path)
            self.addCleanup(setattr, ing, "_turbostat_ts", old_ts)
            ing._turbostat = None
            ing._turbostat_ts = 0.0
            with mock.patch("shutil.which",
                            return_value="/usr/bin/turbostat") as which:
                self.assertEqual(ing._find_turbostat(), "/usr/bin/turbostat")
                # cached while the minute has not passed
                self.assertEqual(ing._find_turbostat(), "/usr/bin/turbostat")
                self.assertEqual(which.call_count, 1)
                # the minute passed: re-check even though a path is cached —
                # and a removed package is detected
                ing._turbostat_ts -= 61.0
                with mock.patch("shutil.which", return_value=None):
                    self.assertIsNone(ing._find_turbostat())


class CpuPowerParsingTests(unittest.TestCase):
    """The reading is the LAST non-empty line of stdout as a single number:
    a numeric header, a trailing average or a second column must not win
    over the data row (the old vals[-1] picked up whatever came last)."""

    def test_last_nonempty_line_single_number_is_the_reading(self):
        import config
        old_fake, old_cmd = config.FAKE, config.CPU_POWER_CMD
        config.FAKE = False
        self.addCleanup(setattr, config, "FAKE", old_fake)
        self.addCleanup(setattr, config, "CPU_POWER_CMD", old_cmd)
        with usage_sandbox() as (usage, _root):
            def w(cmd: str):
                config.CPU_POWER_CMD = cmd
                return usage._cpu_power_w(time.time())

            self.assertEqual(w(r"printf '61.25\n'"), 61.25)
            self.assertEqual(w(r"printf '42 43\n61.25\n'"), 61.25)
            self.assertIsNone(w(r"printf '61.25\navg 55.0\n'"))
            self.assertIsNone(w(r"printf '61.25 30.0\n'"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
