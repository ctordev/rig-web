"""Usage & cost ledger: a persistent request journal + energy totals.

The engine keeps the finished requests in a bounded deque (maxlen 500) and
zeroes its counters on every restart; «Статистика» needs more than that.
This module samples, every 5 s:

  * GET /metrics?requests=all — the engine's whole history deque (the
                                default answer exposes only the last 12);
                                deduped by engine request id
  * the strata collector  — samples /v1/telemetry at 1 Hz and accumulates the
                            slot each in-flight request runs on; the ledger
                            reads that map when a finished request lands, so
                            the journal carries the engine's own proof which
                            execution path the request took
  * the gpu collector     — summed GPU power draw (nvidia-smi), integrated to Wh
  * turbostat (sudo -n)   — CPU package power (PkgWatt via MSR; RAPL domains are
                            dead on this EPYC kernel, so turbostat is the only
                            reader), integrated to Wh

into SQLite at data/usage.db (rsync-excluded: the journal survives deploys).
API-equivalent cost is derived on read from the prices stored in the meta
table, so editing a price recomputes the whole history retroactively.

Everything degrades quietly: engine down -> no new requests, GPU/CPU energy
keeps flowing; turbostat unavailable -> cpu_wh stays 0 (the UI shows "—").
A turbostat sample that starts failing at runtime is bridged for at most
30 s and beyond that integrates nothing — stale wattage must not pile up as
fictitious energy over a long outage.

Two details of the journal that the speed window depends on:

  * the request's whole wall time is journaled too (`duration_s`): the setup
    engines leave `decode_ms` null on requests they end by `length` (5 of 34
    uses on the 336k run, 286 of 294 on inkling), and the window recovers
    their decode span from the wall time instead of dropping the rows;
  * raw rows older than 90 days are pruned by the worker in chunks — the hour
    and model rollups are the long history and are never pruned.
"""
import collections
import json
import logging
import math
import os
import shutil
import shlex
import sqlite3
import subprocess
import threading
import time
from contextlib import contextmanager
from pathlib import Path

import config
from starter_args import normalize_args

from . import gpu
from . import strata as strata_col

_TICK_SEC = 5.0        # worker period: metrics + GPU energy
_CPU_EVERY = 2         # turbostat fork is heavy (~1 s): sample every 10 s
_CPU_HOLD_SEC = 30.0   # keep the last known CPU wattage for at most this gap
# integration-span cap: a longer unmeasured gap is discarded rather than
# bridged with whatever wattage the next successful sample brings
_CPU_MAX_GAP_SEC = 8 * _TICK_SEC * _CPU_EVERY
# the speed window is the task's, per path: the last 1000 GEN uses AND the
# last 1000 slot uses of each model, counted independently — two indexed
# queries fetch each path's own window, no shared row budget
_WINDOW_USES = 1000
# a finite but absurd timing (1e308 and friends) is a broken record, not a
# real measurement: keeping it would let a few rows overflow the rollups to
# Infinity and make the JSON response unserialisable
_MAX_TIMING = 1e12
# only the overlap fallback (models with no journaled slot at all) still
# fetches one pool for both paths: 2000 rows are enough to fill two windows
_FETCH_USES = 2 * _WINDOW_USES
# Bound the per-path window scan. A model whose recent history is entirely
# one path must not re-read (and re-sort) the whole journal on every ingest
# tick just to prove the other path is empty; 8 pages is 8k rows per source,
# far past the 1000-use window, and the cap only bites when one path has no
# candidates at all in that span.
_MAX_WINDOW_PAGES = 8
# retention: the raw journal keeps 90 days, pruned by the worker in chunks;
# agg_hour/agg_model are the long history and are never touched
_RETENTION_DAYS = config.RETENTION_DAYS  # RIG_WEB_RETENTION_DAYS
_PRUNE_EVERY = 720              # ticks between prune runs (~1 h at a 5 s tick)
_PRUNE_CHUNK = 5000             # rows per statement: the db lock is released between
_PRUNE_MAX_CHUNKS = 4           # per run; a longer backlog waits for the next hour
# a failing tick must leave a trace but not flood the log: one traceback per
# 10 s, the same throttle events.py uses
_LOG_EVERY = 10.0
_log = logging.getLogger("rig-web.usage")
_last_err_log = 0.0
# the CPU energy step logs on its own throttle: it is isolated from the tick
# (below), so its failures must not share the stamp with the generic handler
_last_cpu_err_log = 0.0
# The worker asks for the engine's whole history deque every tick, so nearly
# every poll re-offers ids that are already in the journal. This bounded
# memory of recent ids lets the no-op INSERTs be skipped before sqlite;
# the journal stays the source of truth — a miss only costs an extra
# INSERT ... ON CONFLICT DO NOTHING, never a lost row.
_SEEN_IDS: collections.deque = collections.deque(maxlen=4000)
_SEEN_SET: set = set()

_SCHEMA = """
CREATE TABLE IF NOT EXISTS requests(
  id            TEXT PRIMARY KEY,   -- engine request id, the dedup key
  ts            REAL NOT NULL,      -- engine-side admission (start) time (epoch s)
  model         TEXT NOT NULL,
  prompt_tokens INTEGER NOT NULL,
  reused        INTEGER NOT NULL,
  output_tokens INTEGER NOT NULL,
  prompt_ms     REAL NOT NULL,
  decode_ms     REAL NOT NULL,      -- 0 when the engine reported none
  -- the engine's whole-request wall time: recovers the decode span of rows
  -- whose engine left decode_ms empty (see _spans). Added after the table
  -- shipped; the ALTER in _connect() fills it in on an older journal.
  duration_s    REAL NOT NULL DEFAULT 0,
  finish        TEXT NOT NULL,
  -- the slot the engine's telemetry showed this request running on; NULL
  -- when it was never seen on one (a GEN-path request, or one too brief to
  -- be sampled): the speed window then falls back to the overlap split
  slot          INTEGER
);
CREATE TABLE IF NOT EXISTS energy(
  hour   INTEGER PRIMARY KEY,       -- local-time hour start (epoch s)
  gpu_wh REAL NOT NULL DEFAULT 0,
  cpu_wh REAL NOT NULL DEFAULT 0,
  -- seconds actually measured inside this hour: average power must divide Wh
  -- by measurement time, not by the wall-clock window the row falls into
  gpu_meas_s REAL NOT NULL DEFAULT 0,
  cpu_meas_s REAL NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT NOT NULL);
-- ComfyUI run stage timings: cumulative per-model per-class aggregates
-- (runs, total seconds, last duration) flushed from comfy.py's in-memory
-- log, so the tab's stage estimates survive a rig-web restart. Keyed by
-- model: a different model loads and samples differently.
CREATE TABLE IF NOT EXISTS comfy_stage_times(
  model      TEXT NOT NULL DEFAULT '—',
  stage      TEXT NOT NULL,
  runs       INTEGER NOT NULL DEFAULT 0,
  total_sec  REAL NOT NULL DEFAULT 0,
  last_sec   REAL,
  first      REAL,
  samples    TEXT,
  updated    REAL NOT NULL DEFAULT 0,
  PRIMARY KEY (model, stage)
);
-- the estimate the tab shows is the mean of ``samples`` (JSON: the ≤25 last
-- durations, oldest first), NOT total_sec/runs. ``runs`` counts every run
-- ever seen; ``total_sec`` is the window sum. Rows predating ``samples``
-- (NULL) hold the old lifetime aggregate and seed the window from their
-- average until fresh runs replace it (comfy._stage_base_from_rows).
-- hour rollups: the read path (get_stats, polled constantly by the UI) sums
-- these ~24-rows-a-day tables instead of re-scanning the raw request journal;
-- the ingest adds only the deltas of newly inserted rows (see _record_requests)
CREATE TABLE IF NOT EXISTS agg_hour(
  hour        INTEGER PRIMARY KEY,   -- local-time hour start (epoch s)
  requests    INTEGER NOT NULL DEFAULT 0,
  prompt      INTEGER NOT NULL DEFAULT 0,
  reused      INTEGER NOT NULL DEFAULT 0,
  output      INTEGER NOT NULL DEFAULT 0,
  prompt_ms   REAL NOT NULL DEFAULT 0,
  decode_ms   REAL NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS agg_model(
  model     TEXT NOT NULL,
  hour      INTEGER NOT NULL,
  requests  INTEGER NOT NULL DEFAULT 0,
  prompt    INTEGER NOT NULL DEFAULT 0,
  reused    INTEGER NOT NULL DEFAULT 0,
  output    INTEGER NOT NULL DEFAULT 0,
  -- prompt time of the model's requests in this hour. Added after the table
  -- shipped: the idempotent ALTER in _connect() adds it to an older journal
  -- and _backfill_agg_model_prompt() fills it from raw where raw survives.
  -- Rows older than retention keep 0, so a per-model reset subtracts 0 for
  -- them instead of erasing another model's long history.
  prompt_ms REAL NOT NULL DEFAULT 0,
  decode_ms REAL NOT NULL DEFAULT 0,
  last_ts   REAL NOT NULL DEFAULT 0,
  PRIMARY KEY(model, hour)
);
-- rolling speed windows per model, one per execution path: the last 1000
-- GEN-path uses AND the last 1000 slot-path uses of THAT model, each window
-- on its own — two indexed queries fetch them (requests_gen_ts/
-- requests_slot_ts); a journaled slot is the engine's own proof of the slot
-- path, and only rows with no slot fall back to the decode-interval overlap
-- split — refreshed by the worker whenever new requests land
CREATE TABLE IF NOT EXISTS agg_speed(
  model          TEXT PRIMARY KEY,
  requests       INTEGER NOT NULL DEFAULT 0,   -- uses inside both windows
  solo_requests  INTEGER NOT NULL DEFAULT 0,   -- GEN window size (<= 1000)
  solo_output    INTEGER NOT NULL DEFAULT 0,
  solo_ms        REAL NOT NULL DEFAULT 0,      -- their decode wall time
  multi_requests INTEGER NOT NULL DEFAULT 0,   -- slot window size (<= 1000)
  multi_output   INTEGER NOT NULL DEFAULT 0,
  multi_union_ms REAL NOT NULL DEFAULT 0       -- union of their decode intervals
);
CREATE INDEX IF NOT EXISTS requests_model_ts ON requests(model, ts);
-- one index walk per execution path, so each window fills to 1000 uses of
-- THAT path no matter how the traffic mixes (a single 2000-row model fetch
-- starved the slot window on GEN-heavy traffic); the partial predicates match
-- the window queries verbatim, and (ts, id) also serves their ORDER BY
CREATE INDEX IF NOT EXISTS requests_gen_ts
  ON requests(model, ts, id) WHERE slot IS NULL;
CREATE INDEX IF NOT EXISTS requests_slot_ts
  ON requests(model, ts, id) WHERE slot IS NOT NULL;
-- by_model groups the window's hours by model: the (model, hour) primary key
-- cannot serve a scan over an hour range, this can
CREATE INDEX IF NOT EXISTS agg_model_hour ON agg_model(hour, model);
-- ids a reset deleted. The engine keeps re-offering its finished-request
-- deque, so the wipe must outlive the process: the guard is persistent and
-- merged by every reset, and ingest skips any id still in it. Rows are only
-- removed by age (retention), never by a reset.
CREATE TABLE IF NOT EXISTS reset_guard(
  id TEXT PRIMARY KEY,
  ts REAL NOT NULL
);
CREATE INDEX IF NOT EXISTS reset_guard_ts ON reset_guard(ts);
"""

# The rollup upserts, shared by the one-time rebuild (_rebuild_agg), the
# per-tick ingest deltas (_record_requests) and the model-name merge
# (_migrate_model_names): one spelling of the same counters, so the three
# cannot drift apart. The rebuild deletes the tables first, so its INSERTs
# never hit the conflict branch — the same statement either way.
_UPSERT_AGG_HOUR = (
    "INSERT INTO agg_hour(hour, requests, prompt, reused, output,"
    " prompt_ms, decode_ms) VALUES(?,?,?,?,?,?,?)"
    " ON CONFLICT(hour) DO UPDATE SET"
    " requests=requests+excluded.requests,"
    " prompt=prompt+excluded.prompt,"
    " reused=reused+excluded.reused,"
    " output=output+excluded.output,"
    " prompt_ms=prompt_ms+excluded.prompt_ms,"
    " decode_ms=decode_ms+excluded.decode_ms")
_UPSERT_AGG_MODEL = (
    "INSERT INTO agg_model(model, hour, requests, prompt, reused,"
    " output, prompt_ms, decode_ms, last_ts) VALUES(?,?,?,?,?,?,?,?,?)"
    " ON CONFLICT(model, hour) DO UPDATE SET"
    " requests=requests+excluded.requests,"
    " prompt=prompt+excluded.prompt,"
    " reused=reused+excluded.reused,"
    " output=output+excluded.output,"
    " prompt_ms=prompt_ms+excluded.prompt_ms,"
    " decode_ms=decode_ms+excluded.decode_ms,"
    " last_ts=MAX(last_ts, excluded.last_ts)")

# $ per 1M tokens + money conversions — editable via the UI, applied
# retroactively on read. Reused (cache-hit) tokens carry their own price:
# hosted APIs bill cached input separately, so «кэш ×» became an explicit
# $/M field; older stored settings carried a cached_factor multiplier and are
# migrated on read.
DEFAULT_PRICES = {
    "label": "deepseek-v3",
    "price_in_usd": 0.27,
    "price_cached_usd": 0.07,
    "price_out_usd": 1.10,
    "usd_rub": 90.0,
    "tariff_rub_kwh": 6.0,   # ₽ per kWh
}
_PRICE_LIMITS = {
    "price_in_usd": (0.0, 1000.0),
    "price_cached_usd": (0.0, 1000.0),
    "price_out_usd": (0.0, 1000.0),
    "usd_rub": (1.0, 10000.0),
    "tariff_rub_kwh": (0.0, 1000.0),
}

_db_lock = threading.Lock()
# the first connect runs the schema/migrations; _SCHEMA_READY is published
# only after their explicit commit. A separate lock keeps a second connection
# from running the same DDL concurrently (the stage/meta helpers used to
# bypass _db_lock entirely).
_schema_lock = threading.Lock()
_worker_lock = threading.Lock()
_worker_started = False
_worker_thread: threading.Thread | None = None
_worker_stop = threading.Event()
# set when the starter scan recovers after a failure: the speed windows were
# computed with an unknown slot count in the meantime and must be refreshed
_SPEED_DIRTY = False
# turbostat is resolved lazily and, while absent, re-checked at most once a
# minute: the package may be installed long after the service started
_turbostat: str | None = None
_turbostat_ts = 0.0
# `parallel` the model's starter declares, keyed by model id: the lookup walks
# the run-*.sh directory and list_models() may poll the engine (/v1/models for
# `current`), so it must never run under _db_lock. One TTL-cached map per
# process (the same shape collectors/strata.py keeps in _PARALLEL_CACHE), so
# a config edited on the rig reaches the speed split without a restart.
_PAR_TTL_SEC = 60.0
# a failed scan is not an empty starter list: cache it only briefly so a
# transient error does not pin the speed split to «unknown slots» for a minute
_PAR_FAIL_TTL_SEC = 5.0
_PAR_LOCK = threading.Lock()
# ok=False marks a failed scan; an empty map with ok=True is a real empty list
_PAR_MAP: dict = {"ts": None, "map": {}, "ok": True}


def _find_turbostat() -> str | None:
    global _turbostat, _turbostat_ts
    if _turbostat is None and time.monotonic() - _turbostat_ts > 60.0:
        _turbostat_ts = time.monotonic()
        _turbostat = shutil.which("turbostat")
    return _turbostat

# window name -> (span seconds or None for "all", bucket seconds)
_WINDOWS = {
    "day": (24 * 3600, 3600),
    "week": (7 * 86400, 86400),
    "month": (30 * 86400, 86400),
    "all": (None, 86400),
}


# ------------------------------------------------------------------ storage
# the schema and the one-time migrations run once per process, not per
# connection: _db() opens a connection for every stats poll and every
# energy/request write, and each connect used to re-run ~16 DDL statements,
# two ALTERs that always fail, and two full scans of the energy table
_SCHEMA_READY = False
# The database the ready schema belongs to. One process can point
# config.USAGE_DB at another file (the smoke ledger check does), and a global
# boolean made the second database skip its schema entirely — the first query
# then died with "no such table". The key also carries the file identity, so a
# deleted/recreated journal at the same path is migrated again.
_SCHEMA_READY_KEY = None


def _set_meta(con, key: str, value: str) -> None:
    con.execute("INSERT INTO meta(key, value) VALUES(?,?)"
                " ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                (key, value))


def _table_cols(con, table: str) -> set:
    return {r[1] for r in con.execute(f"PRAGMA table_info({table})")}


def _stage_rows(con, table: str) -> list:
    """Read a stage table of either shipped shape as (model, stage, …) rows.

    The row shape follows the replacement table's columns (model, stage,
    runs, total_sec, last_sec, first, samples, updated): a shape predating a
    column reads NULL for it, so a merge never drops data the live table had.
    """
    cols = _table_cols(con, table)
    if not cols:
        return []
    model = "COALESCE(model, '—')" if "model" in cols else "'—'"
    first = "first" if "first" in cols else "NULL"
    samples = "samples" if "samples" in cols else "NULL"
    return con.execute(
        f"SELECT {model}, stage, runs, total_sec, last_sec, {first},"
        f" {samples}, updated"
        f" FROM {table}").fetchall()


def _migrate_stage_storage(con) -> None:
    """Bring comfy_stage_times to the per-model shape, recovering a leftover
    comfy_stage_times_old from an interrupted migration.

    The old code renamed the table, copied it and dropped it in one go; a crash
    between the rename and the copy left the data in ``*_old`` while the next
    start saw the meta key (or the new shape) and never looked there. Now both
    tables are read and merged, old rows first so a newer row in the live table
    wins the same (model, stage) key.

    The merge carries every column of the replacement table, ``samples``
    included: an interrupted migration used to find the live table already on
    the samples shape, rebuild it WITHOUT the column and drop it — the rolling
    windows of the last ≤25 durations went with it.

    The replacement is built in a temp table and swapped in with plain SQL (no
    executescript, which would commit the drops): a failure before the final
    rename rolls back to the original tables."""
    con.execute("DROP TABLE IF EXISTS comfy_stage_times_new")
    old_exists = con.execute(
        "SELECT 1 FROM sqlite_master WHERE type='table'"
        " AND name='comfy_stage_times_old'").fetchone()
    cols = _table_cols(con, "comfy_stage_times")
    old_shape = bool(cols) and "model" not in cols
    if not old_exists and not old_shape:
        if not con.execute("SELECT 1 FROM meta WHERE key='comfy_stage_v2'").fetchone():
            _set_meta(con, "comfy_stage_v2", "1")
        return
    rows = []
    if old_exists:
        rows.extend(_stage_rows(con, "comfy_stage_times_old"))
    if cols:
        rows.extend(_stage_rows(con, "comfy_stage_times"))
    con.execute(
        "CREATE TABLE comfy_stage_times_new("
        " model TEXT NOT NULL DEFAULT '—',"
        " stage TEXT NOT NULL,"
        " runs INTEGER NOT NULL DEFAULT 0,"
        " total_sec REAL NOT NULL DEFAULT 0,"
        " last_sec REAL,"
        " first REAL,"
        " samples TEXT,"
        " updated REAL NOT NULL DEFAULT 0,"
        " PRIMARY KEY (model, stage))")
    if rows:
        con.executemany(
            "INSERT OR REPLACE INTO comfy_stage_times_new(model, stage, runs,"
            " total_sec, last_sec, first, samples, updated)"
            " VALUES(?,?,?,?,?,?,?,?)",
            rows)
    if old_exists:
        con.execute("DROP TABLE comfy_stage_times_old")
    if cols:
        con.execute("DROP TABLE comfy_stage_times")
    con.execute("ALTER TABLE comfy_stage_times_new"
                " RENAME TO comfy_stage_times")
    _set_meta(con, "comfy_stage_v2", "1")


def _backfill_agg_model_prompt(con) -> None:
    """Fill agg_model.prompt_ms from raw where raw still has the hour.

    Old rollups predate the column and keep 0: a per-model reset then subtracts
    0 for those rows (conservative — another model's long history is not
    erased), leaving the old prompt time in agg_hour as a documented residual.
    """
    if con.execute("SELECT 1 FROM meta WHERE key='agg_model_prompt_v1'").fetchone():
        return
    sums: dict = {}
    for mo, ts, pms in con.execute(
            "SELECT model, ts, prompt_ms FROM requests"):
        try:
            ts = float(ts)
            pms = float(pms or 0.0)
            if not math.isfinite(ts) or not math.isfinite(pms):
                continue
            if abs(pms) > _MAX_TIMING:
                continue
            hour = _hour_start_safe(ts)
            if hour is None:
                continue
        except (TypeError, ValueError, OverflowError, OSError):
            continue
        sums[(mo, hour)] = sums.get((mo, hour), 0.0) + pms
    con.executemany(
        "UPDATE agg_model SET prompt_ms=? WHERE model=? AND hour=?"
        " AND prompt_ms=0",
        [(pms, mo, hour) for (mo, hour), pms in sums.items()])
    _set_meta(con, "agg_model_prompt_v1", "1")


def _connect(par_map=None) -> sqlite3.Connection:
    """Open the journal and, once per process, run the migrations.

    `par_map` is the starter-declared slots ({model id: parallel}) resolved by
    the caller BEFORE _db_lock: the migration's window rebuild needs it, and
    the scan behind it walks the starter directory (and may poll the engine),
    which has no business happening under the lock. Every production caller
    resolves it before the locks; the cold fallback below is a safety net for
    direct _db() users (tests) only."""
    global _SCHEMA_READY, _SCHEMA_READY_KEY
    config.DATA_DIR.mkdir(parents=True, exist_ok=True)
    con = sqlite3.connect(config.USAGE_DB, timeout=5.0)
    # per-connection settings (in-memory, no I/O): every stats poll, the
    # worker and a price PUT open their own connection on one file, so wait
    # for the other writer instead of failing with "database is locked";
    # NORMAL is the WAL-recommended sync level, and the WAL itself is capped
    con.execute("PRAGMA busy_timeout=5000")
    con.execute("PRAGMA synchronous=NORMAL")
    con.execute("PRAGMA journal_size_limit=67108864")   # 64 MiB
    try:
        st = os.stat(config.USAGE_DB)
        db_key = (str(config.USAGE_DB), st.st_dev, st.st_ino)
    except OSError:
        db_key = (str(config.USAGE_DB), None, None)
    if _SCHEMA_READY and _SCHEMA_READY_KEY == db_key:
        return con
    # Two first-connects must not run the DDL/RENAME chain at the same time.
    # The fast path above stays lock-free; the authoritative check is inside.
    with _schema_lock:
        if _SCHEMA_READY and _SCHEMA_READY_KEY == db_key:
            return con
        try:
            # WAL is a property of the database file, not of the connection: it
            # survives closes, so it is set once here instead of on every connect
            con.execute("PRAGMA journal_mode=WAL")
            # columns added after a table shipped, applied BEFORE the indexes
            # that name them (the partial window indexes use `slot`): on a fresh
            # db the tables do not exist yet, every ALTER fails harmlessly and
            # executescript below creates them whole; an older journal gains the
            # columns here. Idempotent by failure.
            for stmt in (
                "ALTER TABLE energy ADD COLUMN gpu_meas_s REAL NOT NULL DEFAULT 0",
                "ALTER TABLE energy ADD COLUMN cpu_meas_s REAL NOT NULL DEFAULT 0",
                "ALTER TABLE requests ADD COLUMN slot INTEGER",
                "ALTER TABLE requests ADD COLUMN duration_s REAL NOT NULL DEFAULT 0",
                "ALTER TABLE agg_model ADD COLUMN prompt_ms REAL NOT NULL DEFAULT 0",
            ):
                try:
                    con.execute(stmt)
                except sqlite3.OperationalError:
                    pass
            con.executescript(_SCHEMA)   # idempotent CREATE IF NOT EXISTS
            _migrate_stage_storage(con)
            # one-time: the stage rows carry the moment the stage was first seen,
            # so the UI can list them in the engine's execution order; the
            # idempotent ALTER fails harmlessly on a journal created with the
            # column already
            cols = {r[1] for r in con.execute("PRAGMA table_info(comfy_stage_times)")}
            if cols and "first" not in cols:
                con.execute("ALTER TABLE comfy_stage_times ADD COLUMN first REAL")
            # one-time: the stage rows also carry the rolling window of the
            # last ≤25 durations (JSON array) the estimates average over;
            # legacy rows without it are seeded from their stored average, so
            # old contaminated means wash out as new runs append
            if cols and "samples" not in cols:
                con.execute("ALTER TABLE comfy_stage_times ADD COLUMN samples TEXT")
            # one-time: the request table's current shape — nothing ever queried
            # the plain ts index (the read path sums agg_hour, the window queries
            # walk (model, ts) or one of the partial per-path indexes), so it only
            # cost write time and pages
            if not con.execute("SELECT 1 FROM meta WHERE key='requests_v3'").fetchone():
                con.execute("DROP INDEX IF EXISTS requests_ts")
                _set_meta(con, "requests_v3", "1")
            # one-time: the non-partial (model, ts, id) index. The speed-window
            # query over a model's whole history (no slot predicate:
            # WHERE model=? AND <usable> ORDER BY ts DESC, id DESC) ran under
            # _db_lock on EVERY ingest tick and sorted all of the model's rows:
            # EXPLAIN QUERY PLAN on the rig showed «SEARCH requests USING
            # INDEX requests_model_ts + USE TEMP B-TREE FOR LAST TERM OF ORDER
            # BY» — the (model, ts) index carries no id tie-break, and the
            # partial per-path indexes cannot serve the query (their predicates
            # exclude rows). (model, ts, id) serves the ORDER BY from the index
            # itself; the queries are unchanged, the id tie-break semantics with
            # them. The prune subquery still scans (its bare-ts range is covered
            # by requests_model_ts) — once an hour, deliberately left alone.
            if not con.execute("SELECT 1 FROM meta WHERE key='model_ts_id_v1'").fetchone():
                con.execute("CREATE INDEX IF NOT EXISTS requests_model_ts_id"
                            " ON requests(model, ts, id)")
                _set_meta(con, "model_ts_id_v1", "1")
            # legacy rows carry Wh but no measured seconds — the service sampled
            # the whole hour, so assume full coverage once (after this, Wh and
            # seconds always grow together and the condition never matches again)
            con.execute("UPDATE energy SET gpu_meas_s=3600 WHERE gpu_meas_s=0 AND gpu_wh>0")
            con.execute("UPDATE energy SET cpu_meas_s=3600 WHERE cpu_meas_s=0 AND cpu_wh>0")
            # -- stage 1 durable: schema objects and the legacy data fixes above.
            # The migration runs as explicit stages, each committed on its own:
            # executescript() commits the pending transaction implicitly (it
            # used to do that twice — here and hidden inside the speed_v6
            # branch below), so a mid-chain failure rolled back an arbitrary
            # tail and left the meta keys and the data in a half-state whose
            # only recovery was "hope the whole chain is idempotent". It is —
            # every statement above is CREATE IF NOT EXISTS / ALTER-by-failure
            # / meta-keyed — so the durable points are made deliberate here:
            # a crash re-runs the chain on the next connect and the stages
            # below pick up exactly where the meta keys say.
            con.commit()
            if par_map is None:
                # a cold path (the caller skipped pars — direct _db() users;
                # the production callers all resolve it BEFORE the locks, see
                # the module docstring of _connect): the starter scan behind
                # _parallel_map() walks run-*.sh and may poll the engine, so
                # it must not run under _db_lock/_schema_lock for long
                par_map = _parallel_map()
            # -- stage 2: the hour/model rollups, seeded from the journals
            # that predate them. The speed windows are rebuilt in stage 3 (or
            # by the speed chain), so the rebuild itself does not refresh them.
            rebuilt_agg = False
            if not con.execute("SELECT 1 FROM meta WHERE key='agg_v1'").fetchone():
                _rebuild_agg(con, par_map, refresh_speed=False)
                rebuilt_agg = True
            _backfill_agg_model_prompt(con)
            con.commit()
            # -- stage 3: the speed windows. One-time speed migrations v6..v9:
            # each step used to recompute the windows from scratch; on a
            # fresh/upgrading journal the whole chain is one recompute now: v6
            # is the only step that changes the table shape, v7..v9 only
            # recompute with the current code.
            missing_speed = [v for v in (6, 7, 8, 9)
                             if not con.execute(
                                 "SELECT 1 FROM meta WHERE key=?",
                                 (f"speed_v{v}",)).fetchone()]
            if missing_speed:
                if 6 in missing_speed:
                    con.execute("DROP TABLE IF EXISTS agg_speed")
                    # recreate what the drop removed: stage 2 is committed
                    # above, so the implicit commit of executescript() only
                    # ever carries this stage's own pending statements
                    con.executescript(_SCHEMA)
                _refresh_all_speeds(con, par_map)
                for v in missing_speed:
                    _set_meta(con, f"speed_v{v}", "1")
            elif rebuilt_agg:
                # the rollups were rebuilt but the speed metas were already
                # current: refresh once so the windows match the raw journal
                _refresh_all_speeds(con, par_map)
            # publish only after the migrations are durable: a rollback must
            # leave _SCHEMA_READY false so the next connect retries
            con.commit()
            _SCHEMA_READY_KEY = db_key
            _SCHEMA_READY = True
        except Exception:
            try:
                con.rollback()
            except Exception:
                pass
            con.close()
            raise
    return con


@contextmanager
def _db(par_map=None):
    """Commit-on-success connection that is always closed (the worker runs on
    a 5 s period: a leaked handle per tick would exhaust the process).

    `par_map` is forwarded to the first (migrating) connect: resolve it before
    _db_lock, see _connect()."""
    con = _connect(par_map)
    try:
        with con:
            yield con
    finally:
        con.close()


def _hour_start(ts: float) -> int:
    """Epoch seconds of the local-time hour containing ts (gmtoff per sample,
    so DST transitions bucket cleanly)."""
    off = time.localtime(ts).tm_gmtoff
    return int(ts - ((ts + off) % 3600))


def _hour_start_safe(ts) -> int | None:
    """_hour_start for a value that may be malformed/out of platform range."""
    try:
        ts = float(ts)
        if not math.isfinite(ts) or ts <= 0:
            return None
        return _hour_start(ts)
    except (TypeError, ValueError, OverflowError, OSError):
        return None


def _add_energy(hour_ts: int, gpu_wh: float = 0.0, cpu_wh: float = 0.0,
                gpu_s: float = 0.0, cpu_s: float = 0.0) -> None:
    pars = _parallel_map()   # a cold first connect may need it: resolve before the lock
    with _db_lock, _db(pars) as con:
        con.execute(
            "INSERT INTO energy(hour, gpu_wh, cpu_wh, gpu_meas_s, cpu_meas_s) "
            "VALUES(?,?,?,?,?) "
            "ON CONFLICT(hour) DO UPDATE SET "
            "gpu_wh = gpu_wh + excluded.gpu_wh, cpu_wh = cpu_wh + excluded.cpu_wh, "
            "gpu_meas_s = gpu_meas_s + excluded.gpu_meas_s, "
            "cpu_meas_s = cpu_meas_s + excluded.cpu_meas_s",
            (hour_ts, gpu_wh, cpu_wh, gpu_s, cpu_s),
        )


# configs change rarely; the worker must not walk the starter dir every 5 s
# tick. A failed scan (unreadable starter dir / engine poll) is not an empty
# alias list, and an empty successful one must not be rescanned every tick
# either: the old truthiness cache check (`if _ALIAS_CACHE["map"] and …`)
# never hit on an empty map, so an unreadable starter directory made every
# tick rescan and re-poll the engine through list_models(). Same shape as
# _PAR_MAP: failures cache for _ALIAS_FAIL_TTL_SEC only, successes
# (including an empty list) for the full TTL.
_ALIAS_TTL_SEC = 300.0
_ALIAS_CACHE: dict = {"ts": None, "map": {}, "ok": True}
_ALIAS_FAIL_TTL_SEC = 5.0


def _model_aliases() -> dict[str, str]:
    """engine model spelling -> starter-list id.

    The engine's /metrics spells the model as the --model FILE name —
    `Qwen4-35B-A3B-Ultra.strata` on the setup-built .strata engines —
    while the starter list and /v1/models use the config id
    (`qwen4-35b-a3b-ultra-256k`). The journal must key by the id: the
    Models tab joins its speed chips on it, and _parallel_of() finds the
    starter by it. The aliases come from each starter's config args (the
    --model path's basename and stem), so nothing about the engines is
    hardcoded here."""
    now = time.monotonic()
    if _ALIAS_CACHE["ts"] is not None:
        ttl = (_ALIAS_TTL_SEC if _ALIAS_CACHE.get("ok", True)
               else _ALIAS_FAIL_TTL_SEC)
        if now - _ALIAS_CACHE["ts"] < ttl:
            return _ALIAS_CACHE["map"]
    out: dict[str, str] = {}
    ok = True
    try:
        import strata

        directory = Path(config.STRATA_DIR)
        for item in strata.list_models().get("items") or []:
            cfg_path = directory / item.get("config", "")
            if not item.get("config") or not cfg_path.is_file():
                continue
            try:
                data = json.loads(cfg_path.read_text())
            except (OSError, json.JSONDecodeError):
                continue
            # the same normalizer as strata._parse_config and the settings API:
            # setup configs quote every token separately, and a quoted path
            # may itself contain spaces
            args = normalize_args(data.get("args"))
            for i, a in enumerate(args):
                # two spellings: the ultra config passes the build via
                # --model, the inkling/qwen4/swift configs via --native;
                # the value slot may hold the next flag (--vision --kv),
                # such a non-path must not become an alias
                if a in ("--model", "--native") and i + 1 < len(args) \
                        and not args[i + 1].startswith("--"):
                    f = Path(args[i + 1])
                    # setdefault: configs may share one model file (the qwen4
                    # slot/context variants share the trunk GGUF) — first
                    # wins, deterministic regardless of the list order
                    out.setdefault(f.name, item["id"])   # Qwen4-35B-A3B-Ultra.strata
                    out.setdefault(f.stem, item["id"])    # Qwen4-35B-A3B-Ultra
                    break
    except Exception:
        # an unreadable starter dir leaves the aliases empty: the raw engine
        # spelling then journals as-is, as it always did — and the failure
        # itself is cached briefly instead of rescanning every tick
        ok = False
    _ALIAS_CACHE.update(ts=now, map=out, ok=ok)
    return out


def _resolve_model(name: str) -> str:
    """The engine's /metrics model spelling -> the starter-list id."""
    return _model_aliases().get(name, name)


def _migrate_model_names() -> None:
    """Rename journal rows written under an engine file spelling (before the
    alias resolver existed) to the starter-list id, so the existing history
    — the setup engines' benchmark runs — joins in the Models tab too.
    Idempotent: once renamed, the old spelling has no rows left to match.
    requests.id remains the dedup key, so engine ids re-offered after the
    rename still no-op.

    agg_model/agg_speed are keyed by model, so a plain UPDATE OR REPLACE would
    replace the destination row and lose its counters when both spellings
    existed. They are merged instead: per-hour counters add up, speed windows
    are summed and the destination recomputed from raw right away (the sum of
    two windows can exceed the 1000-use budget of each path)."""
    pars = _parallel_map()   # the first connect may migrate: resolve before the lock
    for old, new in _model_aliases().items():
        if old == new:
            continue
        with _db_lock, _db(pars) as con:
            hit = con.execute(
                "SELECT 1 FROM requests WHERE model=? UNION ALL "
                "SELECT 1 FROM agg_model WHERE model=? UNION ALL "
                "SELECT 1 FROM agg_speed WHERE model=? LIMIT 1",
                (old, old, old)).fetchone()
            if not hit:
                continue
            # requests.id is the dedup key and stays unchanged: a plain UPDATE keeps
            # the row (and any slot learned for it) intact
            con.execute("UPDATE requests SET model=? WHERE model=?",
                        (new, old))
            rows = con.execute(
                "SELECT hour, requests, prompt, reused, output, prompt_ms,"
                " decode_ms, last_ts FROM agg_model WHERE model=?",
                (old,)).fetchall()
            if rows:
                con.executemany(_UPSERT_AGG_MODEL,
                                [(new, h, rq, p, ru, out, pms, dms, last)
                                 for h, rq, p, ru, out, pms, dms, last in rows])
                con.execute("DELETE FROM agg_model WHERE model=?", (old,))
            old_sp = con.execute(
                "SELECT requests, solo_requests, solo_output, solo_ms,"
                " multi_requests, multi_output, multi_union_ms"
                " FROM agg_speed WHERE model=?", (old,)).fetchone()
            new_sp = con.execute(
                "SELECT requests, solo_requests, solo_output, solo_ms,"
                " multi_requests, multi_output, multi_union_ms"
                " FROM agg_speed WHERE model=?", (new,)).fetchone()
            if old_sp:
                con.execute("DELETE FROM agg_speed WHERE model=?", (old,))
                if new_sp:
                    merged = tuple((a or 0) + (b or 0)
                                   for a, b in zip(old_sp, new_sp))
                    con.execute(
                        "UPDATE agg_speed SET requests=?, solo_requests=?,"
                        " solo_output=?, solo_ms=?, multi_requests=?,"
                        " multi_output=?, multi_union_ms=? WHERE model=?",
                        (*merged, new))
                else:
                    con.execute(
                        "INSERT INTO agg_speed(model, requests, solo_requests,"
                        " solo_output, solo_ms, multi_requests, multi_output,"
                        " multi_union_ms) VALUES(?,?,?,?,?,?,?,?)",
                        (new, *old_sp))
                # The merge sums two windows: the result can hold more than
                # the 1000-use budget of each path, so the destination's
                # window is recomputed from raw right away instead of riding
                # a wrong aggregate until the next ingest touches the model.
                _refresh_speed(con, new, pars.get(new))
            elif not new_sp and con.execute(
                    "SELECT 1 FROM requests WHERE model=? LIMIT 1",
                    (new,)).fetchone():
                _refresh_speed(con, new, pars.get(new))


def _parallel_map() -> dict[str, int]:
    """{model id: the slots its starter config declares}, TTL-cached.

    One starter-list scan per process (the list itself is cached for seconds
    inside strata.list_models()), never a lookup per window refresh: the
    scan walks run-*.sh and list_models() asks the engine for `current`, so
    it is resolved BEFORE _db_lock everywhere it is needed — the migrations
    take this map ready-made, and so does _record_requests().

    A failed scan (unreadable starter dir / engine poll) is not the same as a
    successfully empty starter list: failures are cached for
    _PAR_FAIL_TTL_SEC only, and the first success after one marks the speed
    windows dirty so the split is recomputed with real slot counts."""
    global _SPEED_DIRTY
    now = time.monotonic()
    with _PAR_LOCK:
        if _PAR_MAP["ts"] is not None:
            ttl = _PAR_TTL_SEC if _PAR_MAP.get("ok", True) else _PAR_FAIL_TTL_SEC
            if now - _PAR_MAP["ts"] < ttl:
                return _PAR_MAP["map"]
    out: dict[str, int] = {}
    ok = True
    try:
        import strata

        for it in strata.list_models().get("items") or []:
            try:
                out[str(it.get("id"))] = int(it.get("parallel") or 0)
            except (TypeError, ValueError):
                continue   # a config with "parallel": "auto" and the like
    except Exception:
        # an unreadable starter dir / engine poll: unknown slots for now; the
        # overlap split stays, and recovery marks the windows dirty
        ok = False
        out = {}
    with _PAR_LOCK:
        was_ok = _PAR_MAP.get("ok", True)
        _PAR_MAP.update(ts=now, map=out, ok=ok)
        if ok and not was_ok:
            _SPEED_DIRTY = True
    return out


def _refresh_dirty_speeds() -> None:
    """Recompute every model's speed window after the starter scan recovered.

    Cheap no-op while the flag is clear. The flag is cleared before the work
    (so a concurrent recovery during the refresh is not lost) and restored if
    the refresh fails, so the next tick retries."""
    global _SPEED_DIRTY
    with _PAR_LOCK:
        if not _SPEED_DIRTY:
            return
        _SPEED_DIRTY = False
    pars = _parallel_map()
    try:
        with _db_lock, _db(pars) as con:
            _refresh_all_speeds(con, pars)
    except Exception:
        with _PAR_LOCK:
            _SPEED_DIRTY = True
        raise


def _parallel_of(model: str) -> int | None:
    """Parallel slots the model's starter declares, or None when the starter
    list does not know the model.
    Solo engines (0/1 slot) cannot decode two requests at once, so any
    interval overlap in their journal is a decode_ms artifact, not a batch;
    an unknown model keeps the overlap split. Never call this under _db_lock."""
    try:
        return _parallel_map().get(model)
    except Exception:
        return None


# the request columns both window queries need
_WIN_COLS = "ts, output_tokens, decode_ms, prompt_ms, duration_s, finish, slot"
# a row is placeable in time only with one of the two decode timings; a
# cancelled/disconnected request never reached the end — the engine stops
# counting when the client goes away and its phase timings are placeholders
# (prompt_ms measured in hours, spans landing in the future), so it stays out
# of the window while its tokens remain in the ledger
_WIN_USABLE = "(decode_ms>0 OR duration_s>0) AND finish NOT IN ('cancel','disconnect')"


def _spans(rows) -> list:
    """(start, end, output, slot) of each row's decode interval.

    The engine's `time` is the admission instant and the phases run in order:
    the prompt is read in [ts, ts + prompt_ms], then the tokens stream — that
    second interval is the span. `decode_ms` makes it exact. Some engines
    leave `decode_ms` null (or 0) on requests they end by `length`: 5 of the
    336k run's 34 uses, 286 of inkling's 294. Only `duration_s` (the whole
    request's wall time) and `prompt_ms` remain there, so the span is
    recovered as [ts + prompt_ms, ts + duration_s]. Verified on the rig's
    /metrics?requests=all: `duration_s` equals (prompt_ms + decode_ms)/1000 on
    every row that carries both (27.9 s == 1.448 + 26.450 s and so on), i.e.
    the same interval to the 0.1 s `duration_s` is rounded to. A row with
    neither number cannot be placed in time and stays out of the window; its
    tokens are still in the ledger."""
    out = []
    for row in rows:
        try:
            ts, tok, dec, pms, dur, _fin, slot = row
            ts = float(ts)
            dec = float(dec or 0.0)
            pms = float(pms or 0.0)
            dur = float(dur or 0.0)
            tok_f = float(tok or 0)
            if not all(math.isfinite(v) for v in (ts, dec, pms, dur, tok_f)):
                continue
            if any(abs(v) > _MAX_TIMING for v in (dec, pms, dur)):
                continue
        except (TypeError, ValueError, OverflowError):
            continue
        start = ts + pms / 1000.0
        if dec > 0:
            end = start + dec / 1000.0
        elif dur > 0:
            end = ts + dur
        else:
            continue
        if end > start:
            out.append((start, end, tok or 0, slot))
    return out


def _split_overlaps(spans: list) -> tuple[list, list]:
    """(GEN pool, slot pool) by decoding-interval overlap.

    Merging the intervals into components: a singleton component decoded
    alone (GEN path), a component of 2+ overlapping uses is the slot path.
    A journaled slot is stronger proof than the time split and wins
    regardless (a slot-path request need not overlap another's interval
    exactly). This is the fallback for rows the telemetry never caught on a
    slot and for models journaled before the slot column existed.

    Touching intervals (one starts exactly when the other ends) do not
    overlap: the comparison is strict."""
    spans = sorted(spans, key=lambda m: (m[0], m[1]))
    solo: list = []
    multi: list = []
    comps: list = []  # [start, end, [(start, end, output, slot), …]]
    for m in spans:
        if comps and m[0] < comps[-1][1]:
            comps[-1][1] = max(comps[-1][1], m[1])
            comps[-1][2].append(m)
        else:
            comps.append([m[0], m[1], [m]])
    for _cs, _ce, members in comps:
        for m in members:
            if m[3] is not None or len(members) > 1:
                multi.append(m)
            else:
                solo.append(m)
    return solo, multi


def _split_with_anchors(unsampled: list, anchors: list) -> tuple[list, list]:
    """Split unsampled rows using journaled slot intervals as anchors.

    Slot rows are proof of the slot path and are always in the multi pool.
    Components are built from both sets, but only unsampled rows are assigned
    here: an unsampled row that overlaps a slot interval (or another
    unsampled row) belongs to the slot path; a lone unsampled component with
    no anchor stays on GEN. Touching is strict, as in _split_overlaps."""
    tagged = ([(s, e, o, sl, True) for s, e, o, sl in anchors]
              + [(s, e, o, sl, False) for s, e, o, sl in unsampled])
    tagged.sort(key=lambda m: (m[0], m[1]))
    comps: list = []  # [start, end, [tagged row, …]]
    for m in tagged:
        if comps and m[0] < comps[-1][1]:
            comps[-1][1] = max(comps[-1][1], m[1])
            comps[-1][2].append(m)
        else:
            comps.append([m[0], m[1], [m]])
    solo: list = []
    multi: list = list(anchors)
    for _cs, _ce, members in comps:
        has_anchor = any(m[4] for m in members)
        uns = [(m[0], m[1], m[2], m[3]) for m in members if not m[4]]
        if has_anchor or len(uns) > 1:
            multi.extend(uns)
        else:
            solo.extend(uns)
    return solo, multi


def _fetch_window_rows(con, model: str, slot_cond: str,
                       limit: int, offset: int) -> list:
    return con.execute(
        f"SELECT {_WIN_COLS} FROM requests WHERE model=? AND {slot_cond}"
        f" AND {_WIN_USABLE} ORDER BY ts DESC, id DESC LIMIT ? OFFSET ?",
        (model, limit, offset)).fetchall()


def _refresh_speed(con, model: str, par: int | None) -> None:
    """Recompute one model's rolling speed windows, split by execution path.

    `par` is the parallel slots the model's starter declares, resolved by
    the caller: the lookup walks the starter directory and may poll the
    engine, which has no business happening under the db lock.

    The engine decodes a lone request on the GEN path and batches overlapping
    ones through slots — two different routes with different per-stream
    speeds, so one blended number lies about both. Which route a request took
    is in the journal: the worker records the slot the engine's telemetry
    showed the request running on, and a request seen on a slot went through
    the slot path even when its decode interval happens not to overlap
    another's.

    The window is the task's, per path: the last 1000 GEN uses AND the last
    1000 slot uses of this model, each counted on its own. Two indexed
    queries fetch them (requests_gen_ts / requests_slot_ts), so the window is
    1000 uses of THAT path whatever the traffic mix is — one 2000-row fetch
    of the model used to starve the slot window on GEN-heavy traffic (1500
    GEN + 500 slot uses left the slot path with 500 of the 1000 it deserves).
    Rows with no journaled slot keep the time split inside the GEN pool: an
    unsampled slot-path request still overlaps another, a lone one did go
    through GEN. Models with no slot journaled at all (history from before
    the column, telemetry that never caught a request) keep the plain
    component split over their newest rows.

    A starter that declares 0/1 slots cannot decode two requests at once, so
    for it the whole window is one GEN path (multi stays empty) — its
    telemetry still reports slot 0, which is no proof of a second path.

    Aggregates:
      solo  = the GEN uses: output / their decode wall time;
      multi = the slot uses: output / the union of their intervals (the
              engine's total throughput, overlapping streams counted once
              in the denominator)."""
    if par is not None and par <= 1:
        rows = con.execute(
            f"SELECT {_WIN_COLS} FROM requests WHERE model=? AND {_WIN_USABLE}"
            " ORDER BY ts DESC, id DESC LIMIT ?",
            (model, _WINDOW_USES)).fetchall()
        solo_pool = sorted(_spans(rows), key=lambda m: (m[0], m[1]))
        multi_pool = []
    elif con.execute("SELECT 1 FROM requests WHERE model=? AND slot IS NOT NULL"
                     " LIMIT 1", (model,)).fetchone():
        # both paths are journaled. Slot intervals are anchors: an unsampled
        # request overlapping one took the slot path too, even when it does
        # not overlap another unsampled request. Each path has its own 1000-use
        # window, so keep reading pages until both are full or the rows run
        # out — one 1000-row page of unsampled traffic can be entirely
        # overlapping and leave the GEN window empty while older solo rows
        # exist.
        slot_rows: list = []
        unsampled_rows: list = []
        slot_off = unsampled_off = 0
        slot_more = unsampled_more = True
        slot_pages = unsampled_pages = 0
        while True:
            if slot_more:
                page = _fetch_window_rows(
                    con, model, "slot IS NOT NULL", _WINDOW_USES, slot_off)
                slot_off += len(page)
                slot_rows.extend(page)
                slot_pages += 1
                slot_more = len(page) == _WINDOW_USES \
                    and slot_pages < _MAX_WINDOW_PAGES
            if unsampled_more:
                page = _fetch_window_rows(
                    con, model, "slot IS NULL", _WINDOW_USES, unsampled_off)
                unsampled_off += len(page)
                unsampled_rows.extend(page)
                unsampled_pages += 1
                unsampled_more = len(page) == _WINDOW_USES \
                    and unsampled_pages < _MAX_WINDOW_PAGES
            solo_pool, multi_pool = _split_with_anchors(
                _spans(unsampled_rows), _spans(slot_rows))
            if len(solo_pool) >= _WINDOW_USES \
                    and len(multi_pool) >= _WINDOW_USES:
                break
            if not unsampled_more and not solo_pool \
                    and len(multi_pool) >= _WINDOW_USES:
                # the unsampled source is exhausted and every row in it is
                # already on the slot path: older slot rows cannot create a
                # GEN candidate
                break
            if not slot_more and not unsampled_more:
                break
        solo_pool = sorted(solo_pool, key=lambda m: (m[0], m[1]))
        multi_pool = sorted(multi_pool, key=lambda m: (m[0], m[1]))
    else:
        # no slot was ever journaled for this model: one pool feeds both
        # paths. Read it in pages too — a newest page can be all overlapping
        # (or all solo) while the other path's rows sit just behind it.
        rows = con.execute(
            f"SELECT {_WIN_COLS} FROM requests WHERE model=? AND {_WIN_USABLE}"
            " ORDER BY ts DESC, id DESC LIMIT ?",
            (model, _FETCH_USES)).fetchall()
        all_rows = list(rows)
        offset = len(rows)
        pages = 1
        while True:
            solo_pool, multi_pool = _split_overlaps(_spans(all_rows))
            if len(solo_pool) >= _WINDOW_USES \
                    and len(multi_pool) >= _WINDOW_USES:
                break
            if len(rows) < _FETCH_USES or pages >= _MAX_WINDOW_PAGES:
                break
            rows = con.execute(
                f"SELECT {_WIN_COLS} FROM requests WHERE model=?"
                f" AND {_WIN_USABLE} ORDER BY ts DESC, id DESC LIMIT ? OFFSET ?",
                (model, _FETCH_USES, offset)).fetchall()
            offset += len(rows)
            pages += 1
            all_rows.extend(rows)
    # each path keeps its own window: the newest _WINDOW_USES uses of THAT
    # path — the pools arrive in decode-start order from the sort above, so
    # the tail is the recent end — then the two aggregates
    solo_pool = solo_pool[-_WINDOW_USES:]
    multi_pool = multi_pool[-_WINDOW_USES:]
    if not solo_pool and not multi_pool:
        con.execute("DELETE FROM agg_speed WHERE model=?", (model,))
        return
    solo_n = len(solo_pool)
    solo_out = sum(o for _s, _e, o, _sl in solo_pool)
    solo_ms = sum(e - s for s, e, _o, _sl in solo_pool)
    # the slot path: the union of the decode intervals, overlaps counted
    # once — merge the uses into connected runs and sum their lengths. A run
    # that starts exactly where the previous one ends is a new run (strict <).
    episodes: list = []  # [start, end] of the connected runs
    for s, e, _o, _sl in multi_pool:
        if episodes and s < episodes[-1][1]:
            episodes[-1][1] = max(episodes[-1][1], e)
        else:
            episodes.append([s, e])
    multi_n = len(multi_pool)
    multi_out = sum(o for _s, _e, o, _sl in multi_pool)
    multi_ms = sum(e - s for s, e in episodes)
    # `requests` is the windows' real size: the uses inside both of them
    con.execute(
        "INSERT INTO agg_speed(model, requests, solo_requests, solo_output,"
        " solo_ms, multi_requests, multi_output, multi_union_ms)"
        " VALUES(?,?,?,?,?,?,?,?)"
        " ON CONFLICT(model) DO UPDATE SET"
        " requests=excluded.requests, solo_requests=excluded.solo_requests,"
        " solo_output=excluded.solo_output, solo_ms=excluded.solo_ms,"
        " multi_requests=excluded.multi_requests,"
        " multi_output=excluded.multi_output, multi_union_ms=excluded.multi_union_ms",
        (model, solo_n + multi_n, solo_n, solo_out, solo_ms * 1000,
         multi_n, multi_out, multi_ms * 1000))


def _refresh_all_speeds(con, pars: dict) -> None:
    """Recompute every model's speed windows from the raw journal.

    `pars` (the starter-declared slot counts) is resolved by the caller: the
    lookup walks the run-*.sh directory and may poll the engine, which has no
    business happening under the db lock. The four call sites (the migration's
    speed chain, its rebuilt-agg branch, _refresh_dirty_speeds and
    _rebuild_agg's refresh) all did this loop inline; one helper keeps them
    from drifting apart."""
    for (mo,) in con.execute("SELECT DISTINCT model FROM requests"):
        _refresh_speed(con, mo, pars.get(mo))


def _add_rollup_delta(hours: dict, models: dict, ts: float, model: str,
                      p: int, ru: int, out: int, pms: float,
                      dms: float) -> None:
    """Fold one request into the (hour, model) rollup deltas.

    The one-time full rebuild (_rebuild_agg) and the per-tick ingest
    (_record_requests) accumulate the same counters per local-time hour and
    per (model, hour); keeping the accumulation in one place stops the two
    from drifting apart (an hour row without its model twin, a last_ts that
    stops tracking, …). `hours` values are [requests, prompt, reused,
    output, prompt_ms, decode_ms]; `models` adds last_ts as the 7th."""
    h = _hour_start(ts)
    a = hours.setdefault(h, [0, 0, 0, 0, 0.0, 0.0])
    a[0] += 1
    a[1] += p
    a[2] += ru
    a[3] += out
    a[4] += pms
    a[5] += dms
    m = models.setdefault((model, h), [0, 0, 0, 0, 0.0, 0.0, 0.0])
    m[0] += 1
    m[1] += p
    m[2] += ru
    m[3] += out
    m[4] += pms
    m[5] += dms
    m[6] = max(m[6], ts)


def _rebuild_agg(con, par_map=None, refresh_speed: bool = True) -> None:
    """Recompute the hour rollups from the raw journal. Runs on the one-time
    migration only — neither the read path nor the 5 s ingest ever needs it.

    `par_map` ({model id: declared slots}) is resolved by the caller, before
    the db lock: the window refresh needs it and the starter scan behind it
    must not run while the journal is locked. `refresh_speed=False` lets the
    caller fold the rebuild into the one-time speed migration instead of
    recomputing the windows twice."""
    if par_map is None:
        par_map = _parallel_map()
    con.execute("DELETE FROM agg_hour")
    con.execute("DELETE FROM agg_model")
    con.execute("DELETE FROM agg_speed")
    hours: dict = {}
    models: dict = {}
    for ts, mo, p, ru, out, pms, dms in con.execute(
            "SELECT ts, model, prompt_tokens, reused, output_tokens,"
            " prompt_ms, decode_ms FROM requests"):
        if _hour_start_safe(ts) is None:
            continue
        try:
            p = int(p or 0)
            ru = int(ru or 0)
            out = int(out or 0)
            pms = float(pms or 0.0)
            dms = float(dms or 0.0)
            if not all(math.isfinite(v) for v in (p, ru, out, pms, dms)):
                continue
            if abs(pms) > _MAX_TIMING or abs(dms) > _MAX_TIMING:
                continue
        except (TypeError, ValueError, OverflowError):
            continue
        _add_rollup_delta(hours, models, ts, mo, p, ru, out, pms, dms)
    # the tables were just emptied, so the upserts never take their conflict
    # branch — the same statements the per-tick ingest uses (one spelling of
    # the counters, see the constants)
    con.executemany(_UPSERT_AGG_HOUR,
                    [(h, *v) for h, v in hours.items()])
    con.executemany(_UPSERT_AGG_MODEL,
                    [(mo, h, *v) for (mo, h), v in models.items()])
    _set_meta(con, "agg_v1", "1")
    if refresh_speed:
        _refresh_all_speeds(con, par_map)


# a reset must outlive the poll that follows it: the engine keeps a deque of
# finished requests (maxlen 500) and re-offers every id in it, so rows a reset
# deleted came straight back on the next tick. The guard is persistent
# (reset_guard table) and every reset MERGES its ids into it — two resets in a
# row must not resurrect the first one's rows. It is cleaned only by age
# (retention), never by a reset.
_RESET_IDS_CAP = 10000
_RESET_IDS: set = set()


def _remember_reset_ids(con, model: str | None) -> set:
    """Persist the ids a reset is about to delete; merge, never replace.

    Runs BEFORE the DELETE: the rows are still there to be read. `model is not
    None` selects that model's rows (the empty string is the unnamed model);
    None guards the whole journal. Returns the ids so the caller can update
    the in-memory fast path only after the transaction commits."""
    sql = "SELECT id FROM requests"
    args: tuple = ()
    if model is not None:
        sql += " WHERE model=?"
        args = (model,)
    ids = {rid for (rid,) in con.execute(
        sql + " ORDER BY ts DESC LIMIT ?", (*args, _RESET_IDS_CAP))}
    now = time.time()
    con.executemany(
        "INSERT INTO reset_guard(id, ts) VALUES(?,?)"
        " ON CONFLICT(id) DO UPDATE SET ts=excluded.ts",
        [(rid, now) for rid in ids])
    return ids


def _forget_seen() -> None:
    """Drop the in-memory dedup memory.

    A reset empties the journal under it; _RESET_IDS above is what keeps the
    wipe in force, this only stops the set from claiming rows the journal no
    longer has."""
    _SEEN_IDS.clear()
    _SEEN_SET.clear()
    # the slot map belongs to the strata collector (1 Hz telemetry); clear it
    # too so a request seen before the reset cannot re-enter with a stale path.
    # Best effort: its lock and dict are that module's private state (an
    # import-time guard keeps a rename there from breaking the reset).
    slot_map = getattr(strata_col, "_SLOT_MAP", None)
    slot_lock = getattr(strata_col, "_SLOT_MAP_LOCK", None)
    try:
        if isinstance(slot_map, dict):
            if slot_lock is not None:
                with slot_lock:
                    slot_map.clear()
            else:
                slot_map.clear()
    except Exception:
        pass   # a foreign lock/absent map: the reset itself already committed


def _mark_seen(rid: str) -> None:
    """Remember a journaled id in the bounded memory (the deque evicts the set).

    Idempotent: a slot update must not append the same id again, or the deque
    and set would drift apart (an eviction could drop an id still present in
    the deque)."""
    if rid in _SEEN_SET:
        return
    if len(_SEEN_IDS) == _SEEN_IDS.maxlen:
        _SEEN_SET.discard(_SEEN_IDS[0])
    _SEEN_IDS.append(rid)
    _SEEN_SET.add(rid)


def _record_requests(model: str, reqs: list, slots: dict | None = None) -> tuple[int, list]:
    """Journal every finished request; ids dedup across polls.

    The insert is an upsert on the dedup key: a slot that arrives after the
    row was journaled fills the NULL slot (COALESCE keeps a slot already
    known). Any other constraint error still surfaces instead of silently
    leaving a hole.

    `slots` maps a request id to the slot the engine's telemetry showed it
    running on — the journal's proof it took the slot path. Rows that
    actually landed are added to the hour rollups as deltas in the same
    transaction, so reads sum the rollups instead of the journal.
    Rows with no usable admission time (non-finite or ts <= 0) or non-finite
    token/timing fields are dropped individually: one broken record must not
    sink the whole batch, and an epoch-0 row would drag window=all back to
    1970.

    In-memory dedup is updated only after the transaction commits: a rollback
    must leave the ids re-offerable, otherwise the next tick would skip rows
    the journal never stored.

    Returns (landed rows, the [(model, hour), …] the rollups grew by)."""
    if not reqs:
        return 0, []
    slots = slots or {}
    rows = []
    for r in reqs:
        try:
            rid = str(r["id"])
            ts = float(r.get("time") or 0.0)
            if not math.isfinite(ts) or ts <= 0:
                continue
            if _hour_start_safe(ts) is None:
                continue

            def _tok(name: str) -> int:
                v = float(r.get(name) or 0)
                # SQLite integers are signed 64-bit; a finite but huge
                # float would become a Python bigint and fail at execute
                if not math.isfinite(v) or v >= 2 ** 63:
                    raise ValueError(name)
                return max(0, int(v))

            def _timing(name: str) -> float:
                v = float(r.get(name) or 0.0)
                if not math.isfinite(v) or abs(v) > _MAX_TIMING:
                    raise ValueError(name)
                return max(0.0, v)

            slot = slots.get(rid)
            rows.append((
                rid,
                ts,
                model or "",
                _tok("prompt_tokens"),
                _tok("reused"),
                _tok("output_tokens"),
                _timing("prompt_ms"),
                _timing("decode_ms"),
                _timing("duration_s"),
                str(r.get("finish") or ""),
                int(slot) if isinstance(slot, int) and 0 <= slot < 2 ** 63 else None,
            ))
        except (AttributeError, KeyError, TypeError, ValueError, OverflowError,
                OSError):
            continue
    if not rows:
        return 0, []
    # starter metadata walks the run-*.sh directory and may poll the engine
    # (1 s timeout): resolve it before the db lock so a hung engine cannot
    # stall every stats read
    pars = _parallel_map()
    landed_ids: list = []
    conflict_ids: list = []
    with _db_lock, _db(pars) as con:
        # The persistent guard is the source of truth (it survives restarts);
        # the in-memory set is a fast path for ids reset in this process.
        guard_ids: set = set()
        existing: dict = {}
        # rows already seen with no new slot need no SQL at all; only
        # candidates (new ids, or a late slot) hit the guard/requests lookups
        candidates = [row for row in rows
                      if row[0] not in _RESET_IDS
                      and (row[0] not in _SEEN_SET or row[10] is not None)]
        ids = [row[0] for row in candidates]
        for i in range(0, len(ids), 500):
            chunk = ids[i:i + 500]
            marks = ",".join("?" for _ in chunk)
            guard_ids.update(
                rid for (rid,) in con.execute(
                    f"SELECT id FROM reset_guard WHERE id IN ({marks})", chunk))
            for rid, mo, sl in con.execute(
                    f"SELECT id, model, slot FROM requests"
                    f" WHERE id IN ({marks})", chunk):
                existing[rid] = (mo, sl)
        _RESET_IDS.update(guard_ids)
        hour_d: dict = {}
        model_d: dict = {}
        touched: set = set()
        upsert = (
            "INSERT INTO requests(id, ts, model, prompt_tokens, reused,"
            " output_tokens, prompt_ms, decode_ms, duration_s, finish, slot)"
            " VALUES(?,?,?,?,?,?,?,?,?,?,?)"
            " ON CONFLICT(id) DO UPDATE SET"
            " slot=COALESCE(requests.slot, excluded.slot)")
        for row in rows:
            rid = row[0]
            if rid in guard_ids or rid in _RESET_IDS:
                # a reset wiped this id: the engine's deque still re-offers
                # it, the wipe must stay in force
                continue
            if rid in _SEEN_SET:
                # already journaled; the only new fact worth a write is a
                # slot that arrived after the insert (and only while the
                # stored slot is still NULL)
                ex = existing.get(rid)
                if row[10] is not None and ex is not None and ex[1] is None:
                    con.execute(upsert, row)
                    touched.add(ex[0])
                continue
            if rid in existing:
                # journaled before this process (or earlier in this batch):
                # fill a late slot, never count the row again
                ex_mo, ex_slot = existing[rid]
                if row[10] is not None and ex_slot is None:
                    con.execute(upsert, row)
                    touched.add(ex_mo)
                conflict_ids.append(rid)
                continue
            con.execute(upsert, row)
            existing[rid] = (row[2], row[10])
            landed_ids.append(rid)
            _rid, ts, mo, p, ru, out, pms, dms, _dur, _fin, _slot = row
            _add_rollup_delta(hour_d, model_d, ts, mo, p, ru, out, pms, dms)
        con.executemany(_UPSERT_AGG_HOUR,
                        [(h, *v) for h, v in hour_d.items()])
        con.executemany(_UPSERT_AGG_MODEL,
                        [(mo, h, *v) for (mo, h), v in model_d.items()])
        # the rolling speed windows follow the new requests and any late slot
        for mo in {k[0] for k in model_d} | touched:
            _refresh_speed(con, mo, pars.get(mo))
        result = (sum(a[0] for a in hour_d.values()), list(model_d.keys()))
    # commit succeeded: only now may the in-memory dedup claim these ids
    for rid in landed_ids:
        _mark_seen(rid)
    for rid in conflict_ids:
        _mark_seen(rid)
    return result


# ------------------------------------------------------------------ sampling
def _fetch_metrics():
    """The engine's finished-request history.

    `?requests=all` asks for the engine's whole history deque (maxlen 500,
    server.py `self.history`); the default answer exposes only the last 12.
    The worker ticks every 5 s and the journal's busiest measured 5 s window
    held 11 completions — one record under the default ring's cap, so a
    slightly heavier burst would rotate unfinished records out of sight for
    good. With the full deque, losing a record needs 500+ completions inside
    one 5 s tick (100 req/s sustained) — far beyond what a 16-slot engine
    produced. Re-fetching records already journaled is harmless: the insert
    is INSERT OR IGNORE keyed by the engine's request id."""
    import urllib.request
    try:
        req = urllib.request.Request(config.STRATA_METRICS + "?requests=all",
                                     method="GET")
        with urllib.request.urlopen(req, timeout=2.0) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        return data if isinstance(data, dict) else None
    except Exception:
        return None


def _cpu_power_w(now: float):
    """CPU package watts via turbostat (reads the AMD energy MSR as root).

    RIG_WEB_CPU_POWER_CMD replaces the whole command: another machine may
    read package power through a different tool or without sudo.
    """
    if config.FAKE:
        return 60.0 + 40.0 * (0.5 + 0.5 * math.sin(now / 17.0))
    if config.CPU_POWER_CMD:
        argv = shlex.split(config.CPU_POWER_CMD)
    else:
        ts = _find_turbostat()
        if not ts:
            return None
        argv = ["sudo", "-n", ts, "-q", "-n", "1", "-i", "1", "-s", "PkgWatt"]
    try:
        out = subprocess.run(argv, capture_output=True, text=True, timeout=5.0)
        if out.returncode != 0:
            return None
        vals = []
        for token in out.stdout.split():
            try:
                vals.append(float(token))
            except ValueError:
                pass
        return vals[-1] if vals else None
    except Exception:
        return None


_fake_state = {"req_no": 0, "prompt": 9000.0, "out": 0.0}


def _fake_metrics(now: float):
    """Synthetic finished requests every ~3 ticks so fake mode has history."""
    _fake_state["req_no"] += 1
    n = _fake_state["req_no"]
    if n % 3 != 0:
        return {"engine": {"model": "qwen4-35b-a3b-ud-q4_k_xl-p16-256k"}, "requests": []}
    prompt = _fake_state["prompt"] + 400.0
    reused = prompt * (0.80 + 0.15 * (0.5 + 0.5 * math.sin(now / 41.0)))
    out = 150.0 + 900.0 * abs(math.sin(now / 23.0))
    _fake_state["prompt"], _fake_state["out"] = prompt, out
    return {
        "engine": {"model": "qwen4-35b-a3b-ud-q4_k_xl-p16-256k"},
        "requests": [{
            "id": f"fake-{int(now)}-{n}",
            "time": now,
            "finish": "stop",
            "prompt_tokens": int(prompt),
            "reused": int(reused),
            "output_tokens": int(out),
            "prompt_ms": (prompt - reused) / 900.0 * 1000.0,
            "decode_ms": out / 70.0 * 1000.0,
        }],
    }


def _prune_old_rows(par_map=None) -> int:
    """Delete raw request rows older than the retention window, in chunks.

    The hour and model rollups are the long history (they are what the reads
    sum) and stay untouched: window=all keeps reporting the whole lifetime
    while the raw table stops growing. Chunked so the db lock is released
    between statements; a backlog larger than _PRUNE_MAX_CHUNKS waits for the
    next hour instead of stalling a stats read behind one long delete. No
    index covers a bare ts range (requests_ts was dropped — the windows walk
    (model, ts)), so the subquery scans; once an hour that is cheap.

    A model whose raw rows all went with the retention also loses its speed
    window: agg_speed is the windows' only source for /api/stats, and without
    this cleanup a stale window would hang in the response forever for a
    model the journal no longer knows anything about (_refresh_speed deletes
    such a row on its next recompute; prune does it here so the window cannot
    outlive its last raw row)."""
    cut = time.time() - _RETENTION_DAYS * 86400
    deleted = 0
    for _ in range(_PRUNE_MAX_CHUNKS):
        with _db_lock, _db(par_map) as con:
            n = con.execute(
                "DELETE FROM requests WHERE rowid IN"
                " (SELECT rowid FROM requests WHERE ts<? LIMIT ?)",
                (cut, _PRUNE_CHUNK)).rowcount
        deleted += n
        if n < _PRUNE_CHUNK:
            break
    # the speed windows follow the raw journal's models (see above), and the
    # reset guard is cleaned only by age, never by a reset. The guard's cut
    # is 2× the raw retention on purpose: an engine idle longer than the
    # retention with a short deque used to have its guard ids removed at the
    # very moment its raw rows went — and a rig-web restart (empty in-memory
    # _RESET_IDS) then let the engine's deque re-offer those ids straight
    # back into the journal. The table stays small (one row per deleted id,
    # bounded by _RESET_IDS_CAP per reset), so the extra lifetime costs
    # nothing worth protecting.
    guard_cut = time.time() - 2 * _RETENTION_DAYS * 86400
    with _db_lock, _db(par_map) as con:
        con.execute(
            "DELETE FROM agg_speed WHERE model NOT IN"
            " (SELECT DISTINCT model FROM requests)")
        stale = [rid for (rid,) in con.execute(
            "SELECT id FROM reset_guard WHERE ts<?", (guard_cut,))]
        con.execute("DELETE FROM reset_guard WHERE ts<?", (guard_cut,))
    for rid in stale:
        _RESET_IDS.discard(rid)
    return deleted


def _worker_loop(stop_event=None):
    global _last_err_log, _last_cpu_err_log
    stop = stop_event if stop_event is not None else _worker_stop
    # once per start: engine spellings -> starter ids. A broken journal must
    # not kill the worker before the loop starts (start_worker() would not
    # restart it): the stats API keeps answering from the old db, and the
    # failure lands in the log instead of taking the thread down silently
    try:
        _migrate_model_names()
    except Exception:
        _log.exception("usage: model-name migration failed")
    last_gpu: float | None = None
    last_cpu: float | None = None     # integration cursor: energy is added up to here
    last_meas: float | None = None    # ts of the last real turbostat sample
    last_cpu_w: float | None = None
    tick = 0
    while not stop.is_set():
        t0 = time.monotonic()
        now = time.time()
        try:
            # 1. finished requests (engine session only; ids dedup). The slot
            #    map comes from the strata collector's 1 Hz telemetry samples:
            #    it accumulates every request seen in flight, so a request
            #    that finished between two ledger ticks still carries its slot
            data = _fake_metrics(now) if config.FAKE else _fetch_metrics()
            if data:
                # /metrics of the .strata setup engines reports the --model
                # file name; the journal keys by the starter-list id
                _record_requests(_resolve_model(str((data.get("engine") or {}).get("model") or "")),
                                 data.get("requests") or [], strata_col.slot_map())
            # 2. GPU energy — every tick, whatever the engine state. A card
            #    that answered nothing is a failed reading, not zero watts —
            #    the same rule as an empty card list: only cards with a real
            #    power_w count (a card without a power sensor, e.g. an AMD
            #    one with no power-hwmon, reads None and must not integrate
            #    as 0 W), and when no card answered, the tick is skipped
            #    entirely: last_gpu stays put and measured_sec does not grow,
            #    so the average power is never dragged towards zero
            gpus = gpu.collect()["gpus"]
            measured = [g for g in gpus if g.get("power_w") is not None]
            if measured:
                power = sum(g["power_w"] for g in measured)
                if last_gpu is not None and 0 < now - last_gpu < 4 * _TICK_SEC:
                    # attribute the whole interval to the hour it started in:
                    # the old code put a span crossing an hour boundary into
                    # the later bucket, systematically shifting energy
                    _add_energy(_hour_start(last_gpu),
                                gpu_wh=power * (now - last_gpu) / 3600.0,
                                gpu_s=now - last_gpu)
                last_gpu = now
            # 3. CPU energy — every second tick. Two clocks: the hold window is
            #    measured from the last REAL sample (a held value must not
            #    extend its own validity — updating the origin on skipped
            #    ticks made the 30 s hold never expire and a runtime
            #    turbostat/sudo failure integrate stale watts indefinitely),
            #    and the cursor advances only when energy was actually added,
            #    so a longer outage integrates nothing instead of last_cpu*Δt
            #    forever
            #
            # The step is isolated on purpose: a malformed RIG_WEB_CPU_POWER_CMD
            # makes shlex.split raise ValueError OUTSIDE _cpu_power_w's own
            # try, and the exception used to escape to the tick's generic
            # handler — every tick died here, skipping the prune and the
            # dirty-speed refresh at the end of the tick, so retention silently
            # stopped while the log stayed quiet (the 10 s throttle hides a
            # per-tick failure). Only the CPU energy step is skipped now; the
            # cursor simply restarts once the command is fixed.
            if tick % _CPU_EVERY == 0:
                try:
                    w = _cpu_power_w(now)
                    real = w is not None
                    if not real and last_cpu_w is not None and last_meas is not None \
                            and now - last_meas <= _CPU_HOLD_SEC:
                        w = last_cpu_w   # bridge a single hiccup, bounded by the hold
                    if w is not None and last_cpu is not None \
                            and 0 < now - last_cpu < _CPU_MAX_GAP_SEC:
                        # same hour attribution as GPU: the hour the interval
                        # started in, not the hour it happened to end in
                        _add_energy(_hour_start(last_cpu),
                                    cpu_wh=w * (now - last_cpu) / 3600.0,
                                    cpu_s=now - last_cpu)
                        last_cpu = now              # energy added: the cursor moves
                    elif last_cpu is None or now - last_cpu >= _CPU_MAX_GAP_SEC:
                        last_cpu = now              # unmeasured gap: discard, restart
                    if real:
                        last_meas = now
                        last_cpu_w = w
                except Exception:
                    err_now = time.monotonic()
                    if err_now - _last_cpu_err_log > _LOG_EVERY:
                        _last_cpu_err_log = err_now
                        _log.exception(
                            "usage ledger cpu-power step failed; the tick "
                            "continues (prune/speeds run)")
            tick += 1
            # 4. retention: the raw journal keeps _RETENTION_DAYS days; the
            #    aggregates above are the long history and are never pruned
            if tick % _PRUNE_EVERY == 0:
                _prune_old_rows(_parallel_map())
            # the starter scan recovered: recompute windows that were split
            # with unknown slot counts during the outage
            _refresh_dirty_speeds()
        except Exception:
            # never let one bad tick kill the ledger thread — but never
            # swallow it either: a bare `pass` here cost a silent hole in the
            # journal (a whole tick's requests gone with no trace at all).
            # One traceback per _LOG_EVERY seconds, the events.py throttle.
            err_now = time.monotonic()
            if err_now - _last_err_log > _LOG_EVERY:
                _last_err_log = err_now
                _log.exception("usage ledger tick failed")
        stop.wait(max(0.05, _TICK_SEC - (time.monotonic() - t0)))


def start_worker() -> None:
    """Start the ledger thread once; a stopped worker can be started again."""
    global _worker_started, _worker_thread, _worker_stop
    if _worker_started:
        return
    with _worker_lock:
        if _worker_started:
            return
        _worker_stop = threading.Event()
        _worker_thread = threading.Thread(
            target=_worker_loop, daemon=True, name="rig-web-usage")
        _worker_started = True
        try:
            _worker_thread.start()
        except Exception:
            _worker_started = False
            _worker_thread = None
            raise


def stop_worker(timeout: float = 2.0) -> None:
    """Signal the ledger thread and wait briefly for it to finish.

    Called by the app lifespan. The worker waits on the Event, so a normal
    stop is immediate; the join timeout only bounds a tick stuck in sqlite.
    """
    global _worker_started, _worker_thread
    with _worker_lock:
        thread = _worker_thread
        if thread is None:
            _worker_started = False
            return
        _worker_stop.set()
    if thread is not threading.current_thread():
        thread.join(timeout)
    with _worker_lock:
        if _worker_thread is thread:
            _worker_thread = None
            _worker_started = False


# -------------------------------------------------------------------- prices
def _as_finite_float(value) -> float | None:
    try:
        f = float(value)
    except (TypeError, ValueError, OverflowError):
        return None
    return f if math.isfinite(f) else None


def _migrate_prices(prices: dict) -> dict:
    """cached_factor (legacy) -> explicit price_cached_usd; the multiplier key
    disappears so the UI and the stored JSON have exactly one cached price.
    Without a stored factor nothing is invented: the default fills in later.

    A legacy factor is a multiplier, so it is clamped to 0..1 and the derived
    price to its configured limits. An explicit price_cached_usd always wins
    over the factor (the API accepts both during the transition)."""
    factor = prices.pop("cached_factor", None)
    for key, (lo, hi) in _PRICE_LIMITS.items():
        if key in prices:
            value = _as_finite_float(prices[key])
            if value is None:
                prices.pop(key, None)
            else:
                prices[key] = min(hi, max(lo, value))
    if prices.get("price_cached_usd") is None and factor is not None:
        factor = _as_finite_float(factor)
        if factor is not None:
            factor = min(1.0, max(0.0, factor))
            base = _as_finite_float(prices.get("price_in_usd"))
            if base is None:
                base = DEFAULT_PRICES["price_in_usd"]
            lo_in, hi_in = _PRICE_LIMITS["price_in_usd"]
            base = min(hi_in, max(lo_in, base))
            lo, hi = _PRICE_LIMITS["price_cached_usd"]
            prices["price_cached_usd"] = min(hi, max(lo, base * factor))
    return prices


def _default_prices() -> dict:
    """DEFAULT_PRICES with the RIG_WEB_USD_RUB / RIG_WEB_TARIFF_RUB_KWH seeds
    applied — a fresh install on another currency or tariff starts from the
    machine's numbers. Stored prices (the meta row) still win over both. A
    malformed (or negative) env value is config.py's problem, not this
    function's: the import warns with the variable and the value named and
    hands over None, which falls through to the default below."""
    prices = dict(DEFAULT_PRICES)
    # config validates both variables at import time (None = unset or invalid,
    # already warned about there); the `if` + _as_finite_float pair stays as a
    # second line of defence so a value that slips through keeps the default
    # instead of raising SystemExit per request — SystemExit is not an
    # Exception and would kill the handler thread instead of degrading
    if config.USD_RUB:
        value = _as_finite_float(config.USD_RUB)
        if value is not None:
            prices["usd_rub"] = value
    if config.TARIFF_RUB_KWH:
        value = _as_finite_float(config.TARIFF_RUB_KWH)
        if value is not None:
            prices["tariff_rub_kwh"] = value
    return prices


def _read_prices(con) -> dict:
    """Stored prices over the defaults; raises nothing a caller must handle
    beyond sqlite/json errors (get_prices turns those into the defaults)."""
    prices = _default_prices()
    row = con.execute("SELECT value FROM meta WHERE key='prices'").fetchone()
    if row:
        stored = json.loads(row[0])
        if isinstance(stored, dict):
            # migrate the stored dict first: a legacy cached_factor must
            # win over the default cached price, not be shadowed by it
            prices.update(_migrate_prices(stored))
    return prices


def get_prices() -> dict:
    pars = _parallel_map()   # a cold first connect migrates: resolve before the lock
    try:
        with _db_lock, _db(pars) as con:
            return _read_prices(con)
    except Exception:
        return _default_prices()


def set_prices(patch: dict) -> dict:
    # read-modify-write under one lock: two overlapping PUTs must not lose
    # each other's fields (single-admin LAN, but it costs nothing)
    pars = _parallel_map()   # a cold first connect migrates: resolve before the lock
    with _db_lock, _db(pars) as con:
        try:
            prices = _read_prices(con)
        except Exception:
            prices = _default_prices()  # unreadable settings: start over
        explicit_cached = False
        for key, (lo, hi) in _PRICE_LIMITS.items():
            if key in patch and patch[key] is not None:
                value = _as_finite_float(patch[key])
                if value is not None:
                    prices[key] = min(hi, max(lo, value))
                    if key == "price_cached_usd":
                        explicit_cached = True
        # legacy API shape: a cached_factor PUT rewrites the explicit cached
        # price only when the caller did not send an explicit one
        if patch.get("cached_factor") is not None and not explicit_cached:
            factor = _as_finite_float(patch["cached_factor"])
            if factor is not None:
                factor = min(1.0, max(0.0, factor))
                # full precision in storage; the UI rounds on output
                prices["price_cached_usd"] = prices["price_in_usd"] * factor
        if "label" in patch and patch["label"] is not None:
            prices["label"] = str(patch["label"])[:48]
        con.execute("INSERT INTO meta(key, value) VALUES('prices', ?) "
                    "ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                    (json.dumps(prices, allow_nan=False),))
        return prices


# --------------------------------------------------------------------- stats
def _usd_for(prompt_sum: float, reused_sum: float, out_sum: float, p: dict) -> float:
    """Fresh prompt at the full input price, reused tokens at the cached price."""
    fresh = max(prompt_sum - reused_sum, 0.0)
    return (fresh * p["price_in_usd"] + reused_sum * p["price_cached_usd"]
            + out_sum * p["price_out_usd"]) / 1e6


def _saved_usd_for(reused_sum: float, p: dict) -> float:
    """What the cache hits saved: reused tokens billed at the cached price
    instead of the fresh one."""
    return reused_sum * max(p["price_in_usd"] - p["price_cached_usd"], 0.0) / 1e6


def get_stats(window: str = "week", from_ts=None, to_ts=None) -> dict:
    prices = get_prices()
    now = time.time()

    # custom range: explicit [from, to) in epoch seconds; the bucket follows
    # the span (hours up to 2 days, days beyond), the range is capped so the
    # response never exceeds the ~366 daily buckets
    custom = None
    if window == "custom":
        try:
            f, t = float(from_ts), float(to_ts)
            if not math.isfinite(f) or not math.isfinite(t):
                raise ValueError("custom window needs finite bounds")
            if f <= 0 or t <= 0:
                raise ValueError("custom window needs positive bounds")
            # clamp both ends to now first, then cap the span: doing it in the
            # old order let a far-future `to` push `from` past `to` (and
            # time.localtime() then overflowed on 1e308)
            t = min(t, now)
            f = min(f, now)
            f = max(f, t - 366 * 86400)
            if not f < t:
                raise ValueError("custom window needs from < to after clamp")
            custom = (f, t)
        except (TypeError, ValueError, OverflowError):
            window = "week"   # garbage parameters -> the default window
            custom = None
    if window not in _WINDOWS and window != "custom":
        window = "week"

    pars = _parallel_map()   # a cold first connect migrates: resolve before the lock
    with _db_lock, _db(pars) as con:
        # the read path sums the hour rollups, never the raw journal: ~24 rows
        # a day no matter how many requests piled up, and the window aligns to
        # the same hour boundaries the buckets use
        first_ts = con.execute(
            "SELECT MIN(t) FROM (SELECT MIN(hour) t FROM agg_hour UNION ALL "
            "SELECT MIN(hour) t FROM energy)").fetchone()[0]
        first_ts = _as_finite_float(first_ts)
        if first_ts is not None:
            # a malformed legacy timestamp must not overflow localtime();
            # a future first row is not a meaningful start either
            first_ts = min(first_ts, now) if first_ts > 0 else None
        if window == "custom":
            frm, stop_ts = custom
            bucket = 3600 if stop_ts - frm <= 48 * 3600 else 86400
        else:
            span, bucket = _WINDOWS[window]
            frm = first_ts if span is None and first_ts else (now - span if span else now - 30 * 86400)
            frm = min(frm, now)
            stop_ts = None
        # local-time alignment: buckets start at local midnight / full hours
        off = time.localtime(frm).tm_gmtoff
        start = frm - ((frm + off) % bucket)
        if stop_ts is not None:
            # the bucket holding the last requested second, exclusive end
            stop = (stop_ts - 1) - ((stop_ts - 1 + time.localtime(stop_ts).tm_gmtoff) % bucket) + bucket
        else:
            stop = now - ((now + time.localtime(now).tm_gmtoff) % bucket) + bucket
        sums = con.execute(
            "SELECT COALESCE(SUM(requests),0), COALESCE(SUM(prompt),0),"
            " COALESCE(SUM(reused),0), COALESCE(SUM(output),0),"
            " COALESCE(SUM(prompt_ms),0), COALESCE(SUM(decode_ms),0)"
            " FROM agg_hour WHERE hour>=? AND hour<?", (start, stop)).fetchone()
        tok = {
            "requests": sums[0], "prompt_tokens": sums[1], "reused": sums[2],
            "output_tokens": sums[3], "prompt_ms": sums[4], "decode_ms": sums[5],
        }
        e_sums = con.execute(
            "SELECT COALESCE(SUM(gpu_wh),0), COALESCE(SUM(cpu_wh),0),"
            " COALESCE(SUM(gpu_meas_s),0), COALESCE(SUM(cpu_meas_s),0) FROM energy"
            " WHERE hour>=? AND hour<?", (start, stop)).fetchone()
        rows = con.execute(
            "SELECT CAST((hour - ?) / ? AS INT) b, requests, prompt, reused,"
            " output FROM agg_hour WHERE hour>=? AND hour<?",
            (start, bucket, start, stop)).fetchall()
        erows = con.execute(
            "SELECT CAST((hour - ?) / ? AS INT) b, SUM(gpu_wh), SUM(cpu_wh),"
            " SUM(gpu_meas_s), SUM(cpu_meas_s)"
            " FROM energy WHERE hour>=? AND hour<? GROUP BY b",
            (start, bucket, start, stop)).fetchall()
        models = con.execute(
            "SELECT model, SUM(requests), SUM(prompt), SUM(reused),"
            " SUM(output), SUM(decode_ms), MAX(last_ts) FROM agg_model"
            " WHERE hour>=? AND hour<? GROUP BY model"
            " ORDER BY SUM(prompt)+SUM(output) DESC LIMIT 12",
            (start, stop)).fetchall()
        # rolling speed windows are window-independent: the last 1000 uses
        # of each path (GEN vs slots), each on its own
        speeds = con.execute(
            "SELECT model, requests, solo_requests, solo_output, solo_ms,"
            " multi_requests, multi_output, multi_union_ms FROM agg_speed"
        ).fetchall()

    # r rows are (bucket index, count, prompt, reused, output): drop the join
    # key from the value so the loop below reads count/prompt/reused/output
    # from r[0..3] — keeping it there silently shifted every field by one
    by_b = {r[0]: r[1:] for r in rows}
    eby_b = {r[0]: r for r in erows}
    buckets = []
    # the response caps at 400 buckets; a window spanning more (window=all
    # over an old journal) keeps the NEWEST 400 — totals above still cover
    # the whole range, and it was the fresh end the old cap was cutting off
    n_all = max(1, int((stop - start) // bucket))
    first_b = n_all - 400 if n_all > 400 else 0
    for i in range(first_b, n_all):
        b = start + i * bucket
        r = by_b.get(i)
        e = eby_b.get(i)
        prompt = r[1] if r else 0
        reused = min(r[2], prompt) if r else 0
        out = r[3] if r else 0
        buckets.append({
            "t": b,
            "requests": r[0] if r else 0,
            "prompt": prompt,
            "fresh": max(prompt - reused, 0),
            "reused": reused,
            "output": out,
            "gpu_wh": round(e[1], 2) if e else 0.0,
            "cpu_wh": round(e[2], 2) if e else 0.0,
            "measured_sec": round(max(e[3] or 0, e[4] or 0), 1) if e else 0.0,
            "api_cost_usd": round(_usd_for(prompt, reused, out, prices), 6),
            "saved_usd": round(_saved_usd_for(reused, prices), 6),
        })

    reused_total = min(tok["reused"], tok["prompt_tokens"])
    api_usd = _usd_for(tok["prompt_tokens"], reused_total, tok["output_tokens"], prices)
    energy_wh = {"gpu": round(e_sums[0], 1), "cpu": round(e_sums[1], 1)}
    # seconds the collectors actually measured in the range — GPU ticks every
    # 5 s and CPU every second tick, so the larger is the covered time; the UI
    # divides Wh by it for «average power» (the window itself can be far longer)
    measured_sec = round(max(e_sums[2], e_sums[3]), 1)
    return {
        "window": window,
        "bucket_sec": bucket,
        "from": frm,
        "to": stop,
        "first_ts": first_ts,
        "totals": {
            **tok,
            "reused": reused_total,
            "fresh": max(tok["prompt_tokens"] - reused_total, 0),
            "api_cost_usd": round(api_usd, 6),
            "api_cost_rub": round(api_usd * prices["usd_rub"], 4),
            "cache_saved_usd": round(_saved_usd_for(reused_total, prices), 6),
            "energy_wh": energy_wh,
            "measured_sec": measured_sec,
            "energy_rub": round((e_sums[0] + e_sums[1]) / 1000.0 * prices["tariff_rub_kwh"], 4),
        },
        "buckets": buckets,
        "speeds": [
            {
                "model": s[0],
                "model_raw": s[0] or "",
                "requests": s[1],
                "solo_requests": s[2],
                # GEN path: requests that decoded without overlapping another
                "tps_stream": round(s[3] / (s[4] / 1000), 1) if s[4] > 0 else 0.0,
                "multi_requests": s[5],
                # slot path: total throughput of the overlapping runs
                "tps": round(s[6] / (s[7] / 1000), 1) if s[7] > 0 else 0.0,
                # the journal outlives the config: a model whose starter is
                # gone from the rig is marked inactive (pars is resolved
                # above; an empty map means an unreadable starter dir, and
                # then nobody is blamed)
                # same exemption as by_model: an unnamed journal row ("") is
                # not accused of a missing starter
                "active": ((not s[0] or s[0] in pars) if pars else True),
            }
            for s in speeds
        ],
        "by_model": [
            {
                "model": mrow[0] or "—",
                "model_raw": mrow[0] or "",
                "requests": mrow[1], "prompt": mrow[2], "reused": min(mrow[3], mrow[2]),
                "fresh": max(mrow[2] - min(mrow[3], mrow[2]), 0),
                "output": mrow[4], "decode_ms": mrow[5], "last_ts": mrow[6],
                "api_cost_usd": round(_usd_for(mrow[2], min(mrow[3], mrow[2]), mrow[4], prices), 6),
                "saved_usd": round(_saved_usd_for(min(mrow[3], mrow[2]), prices), 6),
                # false when the model has no starter on the rig anymore; an
                # unnamed journal row ("—") is not accused of anything
                "active": ((not mrow[0] or mrow[0] in pars) if pars else True),
            }
            for mrow in models
        ],
        "prices": prices,
    }


def reset(model: str | None = None) -> dict:
    """Wipe the journal; the price settings and ComfyUI stage times stay.

    `model is None` is the full reset: requests, energy and all rollups are
    cleared. `model` is a raw journal value, so the empty string clears only
    the unnamed rows; it is NOT the display placeholder "—".

    A per-model reset subtracts that model's hourly rollup from agg_hour and
    deletes its agg_model/agg_speed/requests rows. It must not rebuild the
    other models from raw: raw is pruned after retention while agg_hour and
    agg_model are the long history. Energy is a whole-rig measurement and
    stays untouched.

    The wipe holds against the engine's own history: it keeps a deque of
    finished requests and re-offers every id in it, so the deleted ids are
    merged into the persistent reset_guard (never replaced) and
    _record_requests skips them, across restarts too. The in-memory seen-set
    and the telemetry slot map are dropped with the rows."""
    pars = _parallel_map()   # a cold first connect migrates: resolve before the lock
    with _db_lock, _db(pars) as con:
        if model is not None:
            guarded_ids = _remember_reset_ids(con, model)
            # subtract this model's contribution from the long hour rollups;
            # agg_model is the per-model breakdown that makes it exact
            rows = con.execute(
                "SELECT hour, requests, prompt, reused, output, prompt_ms,"
                " decode_ms FROM agg_model WHERE model=?", (model,)).fetchall()
            for hour, rq, p, ru, out, pms, dms in rows:
                # MAX(0, …): the subtraction is exact while the rollups agree,
                # but a hypothetical divergence (an agg_hour row older than
                # the agg_model breakdown, a hand-edited db) would otherwise
                # push the hour's counters negative and every read downstream
                # would carry the bogus number
                con.execute(
                    "UPDATE agg_hour SET requests=MAX(0, requests-?),"
                    " prompt=MAX(0, prompt-?), reused=MAX(0, reused-?),"
                    " output=MAX(0, output-?), prompt_ms=MAX(0, prompt_ms-?),"
                    " decode_ms=MAX(0, decode_ms-?) WHERE hour=?",
                    (rq, p, ru, out, pms, dms, hour))
            # drop only rows that are now empty; another model's history in
            # the same hour keeps the row alive
            con.execute(
                "DELETE FROM agg_hour WHERE requests<=0 AND prompt<=0"
                " AND reused<=0 AND output<=0 AND prompt_ms<=0.000001"
                " AND decode_ms<=0.000001")
            rq = con.execute("DELETE FROM requests WHERE model=?",
                             (model,)).rowcount
            con.execute("DELETE FROM agg_model WHERE model=?", (model,))
            con.execute("DELETE FROM agg_speed WHERE model=?", (model,))
            out = {"ok": True, "model": model,
                   "deleted": {"requests": rq or 0, "energy_rows": 0}}
        else:
            rq = con.execute("SELECT COUNT(*) FROM requests").fetchone()[0]
            en = con.execute("SELECT COUNT(*) FROM energy").fetchone()[0]
            guarded_ids = _remember_reset_ids(con, None)
            con.execute("DELETE FROM requests")
            con.execute("DELETE FROM energy")
            con.execute("DELETE FROM agg_hour")
            con.execute("DELETE FROM agg_model")
            con.execute("DELETE FROM agg_speed")
            out = {"ok": True, "model": None,
                   "deleted": {"requests": rq, "energy_rows": en}}
    # the guard rows are durable now; only then update the fast path (a
    # rollback must not leave ids blocked in memory)
    _RESET_IDS.update(guarded_ids)
    _forget_seen()
    return out


def save_comfy_stage_times(rows: list) -> None:
    """Upsert the per-model per-stage timing windows of ComfyUI runs.

    comfy.py keeps the per-run log in memory and flushes the merged windows
    here (``samples``: JSON of the ≤25 last durations, the rest derived from
    them), so the estimates the ComfyUI tab quotes survive a rig-web
    restart; an empty list is a no-op."""
    if not rows:
        return
    # pars resolved before the lock: this helper may be the first to open the
    # db, and the cold migration's window rebuild must not run the starter
    # scan (a directory walk + a possible engine poll) under _db_lock
    pars = _parallel_map()
    with _db_lock, _db(pars) as con:
        con.executemany(
            "INSERT INTO comfy_stage_times(model, stage, runs, total_sec,"
            " last_sec, first, samples, updated) VALUES(?,?,?,?,?,?,?,?)"
            " ON CONFLICT(model, stage) DO UPDATE SET runs=excluded.runs,"
            " total_sec=excluded.total_sec, last_sec=excluded.last_sec,"
            " first=excluded.first, samples=excluded.samples,"
            " updated=excluded.updated",
            [(r.get("model") or "—", r["stage"], int(r.get("runs") or 0),
              float(r.get("total_sec") or 0.0), r.get("last_sec"),
              r.get("first"),
              json.dumps(r["samples"]) if r.get("samples") is not None
              else None,
              time.time()) for r in rows])


def delete_comfy_stage_times(model: str | None = None) -> int:
    """Drop the persisted stage rows — one model, or every model when None;
    returns how many rows went. A SQLite failure raises (the caller keeps
    its in-memory state untouched, so nothing is lost on a failed reset)."""
    pars = _parallel_map()   # a cold first connect migrates: resolve before the lock
    with _db_lock, _db(pars) as con:
        if model is None:
            return con.execute("DELETE FROM comfy_stage_times").rowcount
        return con.execute(
            "DELETE FROM comfy_stage_times WHERE model=?",
            (model,)).rowcount


def load_comfy_stage_times() -> list:
    """The persisted stage aggregates; empty when the journal has none.

    A SQLite failure raises: the caller must distinguish «no stages yet» from
    «could not read», otherwise its next flush would overwrite the stored
    history with a session-only base."""
    pars = _parallel_map()   # a cold first connect migrates: resolve before the lock
    with _db_lock, _db(pars) as con:
        rows = con.execute(
            "SELECT model, stage, runs, total_sec, last_sec, first, samples"
            " FROM comfy_stage_times").fetchall()
    out = []
    for r in rows:
        raw = r[6]
        samples = None
        if isinstance(raw, str):
            try:
                parsed = json.loads(raw)
                if isinstance(parsed, list):
                    samples = [float(x) for x in parsed]
            except (ValueError, TypeError):
                samples = None
        out.append({"model": r[0], "stage": r[1], "runs": int(r[2] or 0),
                    "total_sec": float(r[3] or 0.0), "last_sec": r[4],
                    "first": r[5], "samples": samples})
    return out


def load_meta(key: str) -> str | None:
    """A string from the meta table; None only when the key is absent.

    A SQLite failure raises: «no value yet» and «journal unavailable» must
    not look the same to the caller (comfy.py keeps its stage base unloaded
    and retries instead of overwriting history with a session-only base)."""
    pars = _parallel_map()   # a cold first connect migrates: resolve before the lock
    with _db_lock, _db(pars) as con:
        row = con.execute("SELECT value FROM meta WHERE key=?",
                          (key,)).fetchone()
    return row[0] if row else None


def save_meta(key: str, value: str) -> None:
    """Upsert a string into the meta table.

    A SQLite failure raises (the caller decides whether to retry); there is
    no «absent» case to confuse it with."""
    pars = _parallel_map()   # a cold first connect migrates: resolve before the lock
    with _db_lock, _db(pars) as con:
        con.execute("INSERT INTO meta(key, value) VALUES(?,?)"
                    " ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                    (key, value))
