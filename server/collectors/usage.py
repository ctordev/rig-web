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
import shutil
import shlex
import sqlite3
import subprocess
import threading
import time
from contextlib import contextmanager
from pathlib import Path

import config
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
# only the overlap fallback (models with no journaled slot at all) still
# fetches one pool for both paths: 2000 rows are enough to fill two windows
_FETCH_USES = 2 * _WINDOW_USES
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
  updated    REAL NOT NULL DEFAULT 0,
  PRIMARY KEY (model, stage)
);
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
"""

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
_worker_lock = threading.Lock()
_worker_started = False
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
_PAR_LOCK = threading.Lock()
_PAR_MAP: dict = {"ts": None, "map": {}}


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


def _connect(par_map=None) -> sqlite3.Connection:
    """Open the journal and, once per process, run the migrations.

    `par_map` is the starter-declared slots ({model id: parallel}) resolved by
    the caller BEFORE _db_lock: the migration's window rebuild needs it, and
    the scan behind it walks the starter directory (and may poll the engine),
    which has no business happening under the lock. Callers that may be the
    first to open the db pass it; a cold fallback resolves it here."""
    global _SCHEMA_READY
    config.DATA_DIR.mkdir(parents=True, exist_ok=True)
    con = sqlite3.connect(config.USAGE_DB, timeout=5.0)
    # per-connection settings (in-memory, no I/O): every stats poll, the
    # worker and a price PUT open their own connection on one file, so wait
    # for the other writer instead of failing with "database is locked";
    # NORMAL is the WAL-recommended sync level, and the WAL itself is capped
    con.execute("PRAGMA busy_timeout=5000")
    con.execute("PRAGMA synchronous=NORMAL")
    con.execute("PRAGMA journal_size_limit=67108864")   # 64 MiB
    if _SCHEMA_READY:
        return con
    try:
        # WAL is a property of the database file, not of the connection: it
        # survives closes, so it is set once here instead of on every connect
        con.execute("PRAGMA journal_mode=WAL")
        # columns added after a table shipped, applied BEFORE the indexes that
        # name them (the partial window indexes use `slot`): on a fresh db the
        # tables do not exist yet, every ALTER fails harmlessly and
        # executescript below creates them whole; an older journal gains the
        # columns here. Idempotent by failure.
        for stmt in (
            "ALTER TABLE energy ADD COLUMN gpu_meas_s REAL NOT NULL DEFAULT 0",
            "ALTER TABLE energy ADD COLUMN cpu_meas_s REAL NOT NULL DEFAULT 0",
            "ALTER TABLE requests ADD COLUMN slot INTEGER",
            "ALTER TABLE requests ADD COLUMN duration_s REAL NOT NULL DEFAULT 0",
        ):
            try:
                con.execute(stmt)
            except sqlite3.OperationalError:
                pass
        con.executescript(_SCHEMA)   # idempotent CREATE IF NOT EXISTS
        # one-time: the stage table shipped keyed by stage alone; the
        # estimates are per model now — rebuild with (model, stage) as the
        # key, the rows it carries under «—» (the model was not known then)
        if not con.execute("SELECT 1 FROM meta WHERE key='comfy_stage_v2'").fetchone():
            cols = {r[1] for r in con.execute("PRAGMA table_info(comfy_stage_times)")}
            if cols and "model" not in cols:
                con.execute("ALTER TABLE comfy_stage_times"
                            " RENAME TO comfy_stage_times_old")
                con.executescript(_SCHEMA)   # recreates it in the new shape
                con.execute(
                    "INSERT INTO comfy_stage_times(model, stage, runs, total_sec,"
                    " last_sec, updated) SELECT '—', stage, runs, total_sec,"
                    " last_sec, updated FROM comfy_stage_times_old")
                con.execute("DROP TABLE comfy_stage_times_old")
            con.execute("INSERT INTO meta(key, value) VALUES('comfy_stage_v2', '1')"
                        " ON CONFLICT(key) DO UPDATE SET value='1'")
        # one-time: the stage rows carry the moment the stage was first seen,
        # so the UI can list them in the engine's execution order; the idempotent
        # ALTER fails harmlessly on a journal created with the column already
        cols = {r[1] for r in con.execute("PRAGMA table_info(comfy_stage_times)")}
        if cols and "first" not in cols:
            con.execute("ALTER TABLE comfy_stage_times ADD COLUMN first REAL")
        # one-time: the request table's current shape — nothing ever queried
        # the plain ts index (the read path sums agg_hour, the window queries
        # walk (model, ts) or one of the partial per-path indexes), so it only
        # cost write time and pages
        if not con.execute("SELECT 1 FROM meta WHERE key='requests_v3'").fetchone():
            con.execute("DROP INDEX IF EXISTS requests_ts")
            con.execute("INSERT INTO meta(key, value) VALUES('requests_v3', '1') "
                        "ON CONFLICT(key) DO UPDATE SET value='1'")
        # legacy rows carry Wh but no measured seconds — the service sampled the
        # whole hour, so assume full coverage once (after this, Wh and seconds
        # always grow together and the condition never matches again)
        con.execute("UPDATE energy SET gpu_meas_s=3600 WHERE gpu_meas_s=0 AND gpu_wh>0")
        con.execute("UPDATE energy SET cpu_meas_s=3600 WHERE cpu_meas_s=0 AND cpu_wh>0")
        if par_map is None:
            par_map = _parallel_map()   # a cold path: the caller skipped it
        # one-time: seed the hour rollups from the journals that predate them
        if not con.execute("SELECT 1 FROM meta WHERE key='agg_v1'").fetchone():
            _rebuild_agg(con, par_map)
        # one-time: the speed window is rebuilt per execution path (GEN vs slots);
        # older shapes are dropped and recreated from the current schema. v5: spans
        # start after the prompt (admission time, not finish) and cancel/disconnect
        # rows leave the window. v6: per-path recency windows (200 GEN / 20 slots)
        # — a 1000-use pool never let a new load test move the MT figure
        if not con.execute("SELECT 1 FROM meta WHERE key='speed_v6'").fetchone():
            con.execute("DROP TABLE IF EXISTS agg_speed")
            con.executescript(_SCHEMA)
            for (mo,) in con.execute("SELECT DISTINCT model FROM requests"):
                _refresh_speed(con, mo, par_map.get(mo))
            con.execute("INSERT INTO meta(key, value) VALUES('speed_v6', '1') "
                        "ON CONFLICT(key) DO UPDATE SET value='1'")
        # one-time: v7 restores the task's window — the last 1000 uses per model
        # with no per-path cuts (v6 had shrunk them to 200 GEN / 20 slot uses);
        # the stored figures are recomputed, the table shape is unchanged
        if not con.execute("SELECT 1 FROM meta WHERE key='speed_v7'").fetchone():
            for (mo,) in con.execute("SELECT DISTINCT model FROM requests"):
                _refresh_speed(con, mo, par_map.get(mo))
            con.execute("INSERT INTO meta(key, value) VALUES('speed_v7', '1') "
                        "ON CONFLICT(key) DO UPDATE SET value='1'")
        # one-time: v8 makes the window per path — the last 1000 GEN uses AND the
        # last 1000 slot uses of the model, each on its own (v7 kept a single pool
        # of 1000 uses and split the paths inside it); stored figures are
        # recomputed, the table shape is unchanged
        if not con.execute("SELECT 1 FROM meta WHERE key='speed_v8'").fetchone():
            for (mo,) in con.execute("SELECT DISTINCT model FROM requests"):
                _refresh_speed(con, mo, par_map.get(mo))
            con.execute("INSERT INTO meta(key, value) VALUES('speed_v8', '1') "
                        "ON CONFLICT(key) DO UPDATE SET value='1'")
        # one-time: v9 fills each path's window from its OWN indexed query (the
        # v8 window was still cut by one 2000-row fetch of the model, so mixed
        # traffic left the slot window short: 1500 GEN + 500 slot uses gave the
        # slot path 500, not 1000) and recovers the decode span of rows whose
        # engine left decode_ms empty from duration_s instead of dropping them.
        # The table shape is unchanged; the stored figures are recomputed.
        if not con.execute("SELECT 1 FROM meta WHERE key='speed_v9'").fetchone():
            for (mo,) in con.execute("SELECT DISTINCT model FROM requests"):
                _refresh_speed(con, mo, par_map.get(mo))
            con.execute("INSERT INTO meta(key, value) VALUES('speed_v9', '1') "
                        "ON CONFLICT(key) DO UPDATE SET value='1'")
        _SCHEMA_READY = True
    except Exception:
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


_ALIAS_TTL_SEC = 300.0   # configs change rarely; the worker must not walk
_ALIAS_CACHE: dict = {"ts": 0.0, "map": {}}   # the starter dir every 5 s tick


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
    if _ALIAS_CACHE["map"] and now - _ALIAS_CACHE["ts"] < _ALIAS_TTL_SEC:
        return _ALIAS_CACHE["map"]
    out: dict[str, str] = {}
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
            args = data.get("args") or []
            if isinstance(args, str):
                args = args.split()
            if not isinstance(args, (list, tuple)):
                continue
            # the setup configs quote every token separately; a leftover
            # quote hides the flag (same rule as strata._parse_config)
            args = [a.strip("\"'") if isinstance(a, str) else str(a) for a in args]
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
        pass  # an unreadable starter dir leaves the aliases empty: the raw
              # engine spelling then journals as-is, as it always did
    _ALIAS_CACHE.update(ts=now, map=out)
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
    rename still no-op. UPDATE OR REPLACE: agg_model/agg_speed key on the
    model, and if both spellings ever existed the id row is the one kept."""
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
            for table in ("requests", "agg_model", "agg_speed"):
                con.execute(
                    f"UPDATE OR REPLACE {table} SET model=? WHERE model=?",
                    (new, old))


def _parallel_map() -> dict[str, int]:
    """{model id: the slots its starter config declares}, TTL-cached.

    One starter-list scan per process (the list itself is cached for seconds
    inside strata.list_models()), never a lookup per window refresh: the
    scan walks run-*.sh and list_models() asks the engine for `current`, so
    it is resolved BEFORE _db_lock everywhere it is needed — the migrations
    take this map ready-made, and so does _record_requests()."""
    now = time.monotonic()
    with _PAR_LOCK:
        if _PAR_MAP["ts"] is not None and now - _PAR_MAP["ts"] < _PAR_TTL_SEC:
            return _PAR_MAP["map"]
    out: dict[str, int] = {}
    try:
        import strata

        for it in strata.list_models().get("items") or []:
            try:
                out[str(it.get("id"))] = int(it.get("parallel") or 0)
            except (TypeError, ValueError):
                continue   # a config with "parallel": "auto" and the like
    except Exception:
        pass   # an unreadable starter dir: unknown slots, the overlap split stays
    with _PAR_LOCK:
        _PAR_MAP.update(ts=now, map=out)
    return out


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
    for ts, tok, dec, pms, dur, _fin, slot in rows:
        start = ts + (pms or 0.0) / 1000.0
        if dec and dec > 0:
            end = start + dec / 1000.0
        elif dur and dur > 0:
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
    slot and for models journaled before the slot column existed."""
    spans = sorted(spans, key=lambda m: (m[0], m[1]))
    solo: list = []
    multi: list = []
    comps: list = []  # [start, end, [(start, end, output, slot), …]]
    for m in spans:
        if comps and m[0] <= comps[-1][1]:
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
        # both paths are journaled: one indexed query per path, its own bound
        multi_pool = _spans(con.execute(
            f"SELECT {_WIN_COLS} FROM requests WHERE model=? AND slot IS NOT NULL"
            f" AND {_WIN_USABLE} ORDER BY ts DESC, id DESC LIMIT ?",
            (model, _WINDOW_USES)).fetchall())
        unsampled = _spans(con.execute(
            f"SELECT {_WIN_COLS} FROM requests WHERE model=? AND slot IS NULL"
            f" AND {_WIN_USABLE} ORDER BY ts DESC, id DESC LIMIT ?",
            (model, _WINDOW_USES)).fetchall())
        solo_pool, overlap = _split_overlaps(unsampled)
        multi_pool = sorted(multi_pool + overlap, key=lambda m: (m[0], m[1]))
    else:
        rows = con.execute(
            f"SELECT {_WIN_COLS} FROM requests WHERE model=? AND {_WIN_USABLE}"
            " ORDER BY ts DESC, id DESC LIMIT ?",
            (model, _FETCH_USES)).fetchall()
        solo_pool, multi_pool = _split_overlaps(_spans(rows))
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
    # once — merge the uses into connected runs and sum their lengths
    episodes: list = []  # [start, end] of the connected runs
    for s, e, _o, _sl in multi_pool:
        if episodes and s <= episodes[-1][1]:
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


def _rebuild_agg(con, par_map=None) -> None:
    """Recompute the hour rollups from the raw journal. Runs on the one-time
    migration and after a reset only — neither the read path nor the 5 s
    ingest ever needs it.

    `par_map` ({model id: declared slots}) is resolved by the caller, before
    the db lock: the window refresh needs it and the starter scan behind it
    must not run while the journal is locked."""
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
        h = _hour_start(ts)
        a = hours.setdefault(h, [0, 0, 0, 0, 0.0, 0.0])
        a[0] += 1
        a[1] += p
        a[2] += ru
        a[3] += out
        a[4] += pms
        a[5] += dms
        m = models.setdefault((mo, h), [0, 0, 0, 0, 0.0, 0.0])
        m[0] += 1
        m[1] += p
        m[2] += ru
        m[3] += out
        m[4] += dms
        m[5] = max(m[5], ts)
    con.executemany(
        "INSERT INTO agg_hour(hour, requests, prompt, reused, output,"
        " prompt_ms, decode_ms) VALUES(?,?,?,?,?,?,?)",
        [(h, *v) for h, v in hours.items()])
    con.executemany(
        "INSERT INTO agg_model(model, hour, requests, prompt, reused, output,"
        " decode_ms, last_ts) VALUES(?,?,?,?,?,?,?,?)",
        [(mo, h, *v) for (mo, h), v in models.items()])
    con.execute("INSERT INTO meta(key, value) VALUES('agg_v1', '1') "
                "ON CONFLICT(key) DO UPDATE SET value='1'")
    for (mo,) in con.execute("SELECT DISTINCT model FROM requests"):
        _refresh_speed(con, mo, par_map.get(mo))


# a reset must outlive the poll that follows it: the engine keeps a deque of
# finished requests (maxlen 500) and re-offers every id in it, so rows a reset
# deleted came straight back on the next tick — the in-memory seen-set masked
# them only until its own ring rotated them out. The ids the reset deleted are
# remembered for the process lifetime and the worker skips them; the newest
# _RESET_IDS_CAP are kept, a wide margin over the ~500 the engine can still
# re-offer. This guard dies with the process: making it durable would need the
# ids in the db, and a service restart long after a reset usually means the
# engine was restarted too — its deque then holds the new session's requests,
# not the wiped ones.
_RESET_IDS_CAP = 10000
_RESET_IDS: set = set()


def _remember_reset_ids(con, model: str | None) -> None:
    """Keep the ids a reset is about to delete out of the journal.

    Runs BEFORE the DELETE: the rows are still there to be read. Each reset
    replaces the guard with its own newest ids — the older batch has left the
    engine's deque by then."""
    sql = "SELECT id FROM requests"
    args: tuple = ()
    if model:
        sql += " WHERE model=?"
        args = (model,)
    ids = {rid for (rid,) in con.execute(
        sql + " ORDER BY ts DESC LIMIT ?", (*args, _RESET_IDS_CAP))}
    _RESET_IDS.clear()
    _RESET_IDS.update(ids)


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
    """Remember a journaled id in the bounded memory (the deque evicts the set)."""
    if len(_SEEN_IDS) == _SEEN_IDS.maxlen:
        _SEEN_SET.discard(_SEEN_IDS[0])
    _SEEN_IDS.append(rid)
    _SEEN_SET.add(rid)


def _record_requests(model: str, reqs: list, slots: dict | None = None) -> tuple[int, list]:
    """Journal every finished request; ids dedup across polls.

    The insert is `ON CONFLICT(id) DO NOTHING`, not `INSERT OR IGNORE`: only
    the dedup key may be an expected conflict, any other constraint error has
    to surface (a NOT NULL or datatype slip used to vanish silently and leave
    a hole in the journal).

    `slots` maps a request id to the slot the engine's telemetry showed it
    running on — the journal's proof it took the slot path. Rows that
    actually landed are added to the hour rollups as deltas in the same
    transaction, so reads sum the rollups instead of the journal.
    Rows with no usable admission time (ts <= 0) are dropped: an epoch-0 row
    would become the journal's first_ts and drag window=all back to 1970.
    Returns (landed rows, the [(model, hour), …] the rollups grew by)."""
    if not reqs:
        return 0, []
    slots = slots or {}
    rows = []
    for r in reqs:
        try:
            rid = str(r["id"])
            ts = float(r.get("time") or 0.0)
            if ts <= 0:
                continue
            slot = slots.get(rid)
            rows.append((
                rid,
                ts,
                model or "",
                max(0, int(r.get("prompt_tokens") or 0)),
                max(0, int(r.get("reused") or 0)),
                max(0, int(r.get("output_tokens") or 0)),
                max(0.0, float(r.get("prompt_ms") or 0.0)),
                max(0.0, float(r.get("decode_ms") or 0.0)),
                max(0.0, float(r.get("duration_s") or 0.0)),
                str(r.get("finish") or ""),
                int(slot) if isinstance(slot, int) and slot >= 0 else None,
            ))
        except (KeyError, TypeError, ValueError):
            continue
    if not rows:
        return 0, []
    # starter metadata walks the run-*.sh directory and may poll the engine
    # (1 s timeout): resolve it before the db lock so a hung engine cannot
    # stall every stats read
    pars = _parallel_map()
    par = pars.get(model)
    with _db_lock, _db(pars) as con:
        hour_d: dict = {}
        model_d: dict = {}
        for row in rows:
            # the engine re-delivers its whole deque every poll; ids already
            # in the journal are skipped before sqlite touches them
            if row[0] in _SEEN_SET:
                continue
            if row[0] in _RESET_IDS:
                # a reset wiped this id: the engine's deque still re-offers
                # it, the wipe must stay in force
                continue
            if con.execute(
                    "INSERT INTO requests(id, ts, model, prompt_tokens, reused,"
                    " output_tokens, prompt_ms, decode_ms, duration_s, finish, slot)"
                    " VALUES(?,?,?,?,?,?,?,?,?,?,?)"
                    " ON CONFLICT(id) DO NOTHING",
                    row).rowcount != 1:
                # already journaled — the in-memory set does not survive a
                # restart; remember it anyway so the next ticks stop
                # re-offering it to sqlite
                _mark_seen(row[0])
                continue
            _mark_seen(row[0])
            _rid, ts, mo, p, ru, out, pms, dms, _dur, _fin, _slot = row
            h = _hour_start(ts)
            a = hour_d.setdefault(h, [0, 0, 0, 0, 0.0, 0.0])
            a[0] += 1
            a[1] += p
            a[2] += ru
            a[3] += out
            a[4] += pms
            a[5] += dms
            m = model_d.setdefault((mo, h), [0, 0, 0, 0, 0.0, 0.0])
            m[0] += 1
            m[1] += p
            m[2] += ru
            m[3] += out
            m[4] += dms
            m[5] = max(m[5], ts)
        con.executemany(
            "INSERT INTO agg_hour(hour, requests, prompt, reused, output,"
            " prompt_ms, decode_ms) VALUES(?,?,?,?,?,?,?) "
            "ON CONFLICT(hour) DO UPDATE SET requests=requests+excluded.requests,"
            " prompt=prompt+excluded.prompt, reused=reused+excluded.reused,"
            " output=output+excluded.output,"
            " prompt_ms=prompt_ms+excluded.prompt_ms,"
            " decode_ms=decode_ms+excluded.decode_ms",
            [(h, *v) for h, v in hour_d.items()])
        con.executemany(
            "INSERT INTO agg_model(model, hour, requests, prompt, reused,"
            " output, decode_ms, last_ts) VALUES(?,?,?,?,?,?,?,?) "
            "ON CONFLICT(model, hour) DO UPDATE SET"
            " requests=requests+excluded.requests, prompt=prompt+excluded.prompt,"
            " reused=reused+excluded.reused, output=output+excluded.output,"
            " decode_ms=decode_ms+excluded.decode_ms,"
            " last_ts=MAX(last_ts, excluded.last_ts)",
            [(mo, h, *v) for (mo, h), v in model_d.items()])
        # the rolling speed windows follow the new requests right away
        for mo in {k[0] for k in model_d}:
            _refresh_speed(con, mo, par)
        return sum(a[0] for a in hour_d.values()), list(model_d.keys())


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
    (model, ts)), so the subquery scans; once an hour that is cheap."""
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
    return deleted


def _worker_loop():
    global _last_err_log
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
    while True:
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
                    _add_energy(_hour_start(now), gpu_wh=power * (now - last_gpu) / 3600.0,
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
            if tick % _CPU_EVERY == 0:
                w = _cpu_power_w(now)
                real = w is not None
                if not real and last_cpu_w is not None and last_meas is not None \
                        and now - last_meas <= _CPU_HOLD_SEC:
                    w = last_cpu_w   # bridge a single hiccup, bounded by the hold
                if w is not None and last_cpu is not None \
                        and 0 < now - last_cpu < _CPU_MAX_GAP_SEC:
                    _add_energy(_hour_start(now), cpu_wh=w * (now - last_cpu) / 3600.0,
                                cpu_s=now - last_cpu)
                    last_cpu = now              # energy added: the cursor moves
                elif last_cpu is None or now - last_cpu >= _CPU_MAX_GAP_SEC:
                    last_cpu = now              # unmeasured gap: discard, restart
                if real:
                    last_meas = now
                    last_cpu_w = w
            tick += 1
            # 4. retention: the raw journal keeps _RETENTION_DAYS days; the
            #    aggregates above are the long history and are never pruned
            if tick % _PRUNE_EVERY == 0:
                _prune_old_rows(_parallel_map())
        except Exception:
            # never let one bad tick kill the ledger thread — but never
            # swallow it either: a bare `pass` here cost a silent hole in the
            # journal (a whole tick's requests gone with no trace at all).
            # One traceback per _LOG_EVERY seconds, the events.py throttle.
            err_now = time.monotonic()
            if err_now - _last_err_log > _LOG_EVERY:
                _last_err_log = err_now
                _log.exception("usage ledger tick failed")
        time.sleep(max(0.05, _TICK_SEC - (time.monotonic() - t0)))


def start_worker() -> None:
    global _worker_started
    if not _worker_started:
        with _worker_lock:
            if not _worker_started:
                _worker_started = True
                threading.Thread(target=_worker_loop, daemon=True,
                                 name="rig-web-usage").start()


# -------------------------------------------------------------------- prices
def _migrate_prices(prices: dict) -> dict:
    """cached_factor (legacy) -> explicit price_cached_usd; the multiplier key
    disappears so the UI and the stored JSON have exactly one cached price.
    Without a stored factor nothing is invented: the default fills in later."""
    factor = prices.pop("cached_factor", None)
    if "price_cached_usd" not in prices and factor is not None:
        prices["price_cached_usd"] = round(float(factor)
                                           * prices.get("price_in_usd", DEFAULT_PRICES["price_in_usd"]), 6)
    return prices


def _default_prices() -> dict:
    """DEFAULT_PRICES with the RIG_WEB_USD_RUB / RIG_WEB_TARIFF_RUB_KWH seeds
    applied — a fresh install on another currency or tariff starts from the
    machine's numbers. Stored prices (the meta row) still win over both, and
    a malformed env value dies with the variable named, like every config."""
    prices = dict(DEFAULT_PRICES)
    # config validated both variables at import time; a malformed value that
    # still slips through keeps the default instead of raising SystemExit per
    # request — SystemExit is not an Exception and would kill the handler
    # thread instead of degrading
    if config.USD_RUB:
        try:
            prices["usd_rub"] = float(config.USD_RUB)
        except ValueError:
            pass
    if config.TARIFF_RUB_KWH:
        try:
            prices["tariff_rub_kwh"] = float(config.TARIFF_RUB_KWH)
        except ValueError:
            pass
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
        for key, (lo, hi) in _PRICE_LIMITS.items():
            if key in patch and patch[key] is not None:
                prices[key] = min(hi, max(lo, float(patch[key])))
        # legacy API shape: a cached_factor PUT rewrites the explicit cached price
        if patch.get("cached_factor") is not None:
            factor = min(1.0, max(0.0, float(patch["cached_factor"])))
            prices["price_cached_usd"] = round(prices["price_in_usd"] * factor, 6)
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
            if not 0 < f < t:
                # explicit check: an assert would vanish under `python -O`
                raise ValueError("custom window needs 0 < from < to")
            # the end is clamped to now, not past it: a range reaching into
            # the future must not draw the upcoming hour's empty bucket
            custom = (max(f, t - 366 * 86400), min(t, now))
        except (TypeError, ValueError):
            window = "week"   # garbage parameters -> the default window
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
    """Wipe the journal; the price settings stay.

    Without a model: everything (requests + energy). With one: only that
    model's request rows — energy is a whole-rig measurement and cannot be
    attributed to a model, so it stays untouched. The hour rollups are
    rebuilt from what is left (resets are rare; reads never rebuild).

    The wipe holds against the engine's own history: it keeps a deque of
    finished requests and re-offers every id in it, so a reset that only
    deleted rows came back on the next poll. The deleted ids are remembered
    for the process lifetime (_remember_reset_ids) and _record_requests skips
    them; the in-memory seen-set and the telemetry slot map are dropped with
    the rows."""
    pars = _parallel_map()   # a cold first connect migrates: resolve before the lock
    with _db_lock, _db(pars) as con:
        if model:
            _remember_reset_ids(con, model)
            rq = con.execute("DELETE FROM requests WHERE model=?",
                             (model,)).rowcount
            _rebuild_agg(con, pars)
            out = {"ok": True, "model": model,
                   "deleted": {"requests": rq or 0, "energy_rows": 0}}
        else:
            rq = con.execute("SELECT COUNT(*) FROM requests").fetchone()[0]
            en = con.execute("SELECT COUNT(*) FROM energy").fetchone()[0]
            _remember_reset_ids(con, None)
            con.execute("DELETE FROM requests")
            con.execute("DELETE FROM energy")
            _rebuild_agg(con, pars)
            out = {"ok": True, "model": None,
                   "deleted": {"requests": rq, "energy_rows": en}}
    _forget_seen()
    return out


def save_comfy_stage_times(rows: list) -> None:
    """Upsert the cumulative per-model per-stage timings of ComfyUI runs.

    comfy.py keeps the per-run log in memory and flushes the merged
    aggregates here, so the estimates the ComfyUI tab quotes survive a
    rig-web restart; an empty list is a no-op."""
    if not rows:
        return
    with _db() as con:
        con.executemany(
            "INSERT INTO comfy_stage_times(model, stage, runs, total_sec,"
            " last_sec, first, updated) VALUES(?,?,?,?,?,?,?)"
            " ON CONFLICT(model, stage) DO UPDATE SET runs=excluded.runs,"
            " total_sec=excluded.total_sec, last_sec=excluded.last_sec,"
            " first=excluded.first, updated=excluded.updated",
            [(r.get("model") or "—", r["stage"], int(r.get("runs") or 0),
              float(r.get("total_sec") or 0.0), r.get("last_sec"),
              r.get("first"), time.time()) for r in rows])


def load_comfy_stage_times() -> list:
    """The persisted stage aggregates; empty when the journal has none."""
    try:
        with _db() as con:
            rows = con.execute(
                "SELECT model, stage, runs, total_sec, last_sec, first"
                " FROM comfy_stage_times").fetchall()
    except sqlite3.Error:
        return []
    return [{"model": r[0], "stage": r[1], "runs": int(r[2] or 0),
             "total_sec": float(r[3] or 0.0), "last_sec": r[4],
             "first": r[5]}
            for r in rows]


def load_meta(key: str) -> str | None:
    """A string from the meta table; None when absent or the journal is
    unreadable (the caller treats that as "no value")."""
    try:
        with _db() as con:
            row = con.execute("SELECT value FROM meta WHERE key=?",
                              (key,)).fetchone()
    except sqlite3.Error:
        return None
    return row[0] if row else None


def save_meta(key: str, value: str) -> None:
    """Upsert a string into the meta table."""
    with _db() as con:
        con.execute("INSERT INTO meta(key, value) VALUES(?,?)"
                    " ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                    (key, value))
