"""The journal's storage core: schema, migrations, connections, meta.

Split out of collectors/usage.py (pure refactoring, zero behavior change):
the SQLite schema and the one-time migration chain behind _connect(), the
_db() context manager, the hour-bucket helpers and the meta-table
primitives shared by the ingest, speeds and stats modules.
"""
import math
import os
import sqlite3
import threading
import time
from contextlib import contextmanager

import config

from .usage_speeds import _MAX_TIMING, _refresh_all_speeds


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


_db_lock = threading.Lock()
# the first connect runs the schema/migrations; _SCHEMA_READY is published
# only after their explicit commit. A separate lock keeps a second connection
# from running the same DDL concurrently (the stage/meta helpers used to
# bypass _db_lock entirely).
_schema_lock = threading.Lock()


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

    `par_map` is the starter-declared slots ({model id: parallel}) the
    migration's one-time rebuilds need. Resolving it walks the starter
    directory and may poll the engine, which has no business happening under
    the lock: the callers that need the map resolve it BEFORE _db_lock.
    Callers that never read it pass None; the cold path below then resolves
    one lazily, only when a one-time rebuild actually needs it."""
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
        # the migration's ingest-side helpers (the starter scan behind
        # _parallel_map() and the one-time rollup rebuild) live in
        # usage_ingest, which imports this module for _db()/_db_lock: the
        # import is resolved here at call time so the import graph stays
        # acyclic (the scan/rebuild code itself is unchanged)
        from . import usage_ingest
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
            # the whole hour, so assume full coverage once. Meta-keyed like the
            # neighbouring migrations: after this Wh and seconds always grow
            # together, and re-running the full energy scan on every process
            # start is noise, not work
            if not con.execute("SELECT 1 FROM meta WHERE key='energy_meas_v1'").fetchone():
                con.execute("UPDATE energy SET gpu_meas_s=3600 WHERE gpu_meas_s=0 AND gpu_wh>0")
                con.execute("UPDATE energy SET cpu_meas_s=3600 WHERE cpu_meas_s=0 AND cpu_wh>0")
                _set_meta(con, "energy_meas_v1", "1")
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
            # -- stage 2: the hour/model rollups, seeded from the journals
            # that predate them. The speed windows are rebuilt in stage 3 (or
            # by the speed chain), so the rebuild itself does not refresh them.
            need_agg = not con.execute(
                "SELECT 1 FROM meta WHERE key='agg_v1'").fetchone()
            # -- stage 3: the speed windows. One-time speed migrations v6..v9:
            # each step used to recompute the windows from scratch; on a
            # fresh/upgrading journal the whole chain is one recompute now: v6
            # is the only step that changes the table shape, v7..v9 only
            # recompute with the current code.
            missing_speed = [v for v in (6, 7, 8, 9)
                             if not con.execute(
                                 "SELECT 1 FROM meta WHERE key=?",
                                 (f"speed_v{v}",)).fetchone()]
            if par_map is None and (need_agg or missing_speed):
                # a cold connect with no caller-resolved map: the starter scan
                # behind _parallel_map() walks run-*.sh and may poll the
                # engine, so it runs here only when a one-time rebuild
                # actually needs it — callers that never migrate pass None
                # and pay nothing for it
                par_map = usage_ingest._parallel_map()
            rebuilt_agg = False
            if need_agg:
                usage_ingest._rebuild_agg(con, par_map, refresh_speed=False)
                rebuilt_agg = True
            _backfill_agg_model_prompt(con)
            con.commit()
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
