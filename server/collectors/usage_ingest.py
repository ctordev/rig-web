"""The ledger worker: metrics sampling, energy integration, journaling.

The 5 s tick that samples the engine's finished-request history and the
power collectors, journals requests (dedup, reset guard, rollup deltas),
integrates GPU/CPU energy, prunes old rows and keeps the starter-scan
caches (parallel slots, model aliases) the speed split depends on.
"""
import collections
import json
import logging
import math
import shlex
import shutil
import subprocess
import threading
import time
from pathlib import Path

import config
from starter_args import normalize_args

from . import gpu
from . import strata as strata_col
from . import usage_speeds
from .usage_speeds import _MAX_TIMING
from .usage_store import _UPSERT_AGG_HOUR, _UPSERT_AGG_MODEL, _db, _db_lock
from .usage_store import _hour_start, _hour_start_safe, _set_meta


_TICK_SEC = 5.0        # worker period: metrics + GPU energy
_CPU_EVERY = 2         # turbostat fork is heavy (~1 s): sample every 10 s
_CPU_HOLD_SEC = 30.0   # keep the last known CPU wattage for at most this gap
# integration-span cap: a longer unmeasured gap is discarded rather than
# bridged with whatever wattage the next successful sample brings
_CPU_MAX_GAP_SEC = 8 * _TICK_SEC * _CPU_EVERY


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
# The engine re-offers its whole history (deque) every tick, and the strata
# collector's slot map keeps a finished request's slot until it is evicted:
# without this memory every slot request would stay a candidate on every
# 5 s tick — two SELECT ... WHERE id IN (...) over the engine's whole slot
# list. Ids whose slot is already journaled (inserted, backfilled or simply
# stored) leave the candidate pool; a miss only costs one extra query, never
# a lost slot. Same bounded deque+set pair as _SEEN_IDS.
_SEEN_SLOT_IDS: collections.deque = collections.deque(maxlen=4000)
_SEEN_SLOT: set = set()


_worker_lock = threading.Lock()
_worker_started = False
_worker_thread: threading.Thread | None = None
_worker_stop = threading.Event()
# set when the starter scan recovers after a failure: the speed windows were
# computed with an unknown slot count in the meantime and must be refreshed
_SPEED_DIRTY = False
# turbostat is resolved lazily and re-checked at most once a minute in both
# directions: the package may be installed long after the service started —
# and removed just as quietly later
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


class ParallelMap(dict):
    """{model id: slots} plus the scan status that produced it.

    A plain dict is a valid answer too: ``_speed_row``/``by_model`` read
    ``getattr(pars, "ok", True)``, so a caller-supplied dict (tests, the
    smoke checks) counts as a successful scan. ``ok=False`` means the starter
    scan failed and an empty map says nothing about which models exist.
    """

    def __init__(self, *args, ok: bool = True, **kwargs):
        super().__init__(*args, **kwargs)
        self.ok = bool(ok)


# ok=False marks a failed scan; an empty map with ok=True is a real empty list
_PAR_MAP: dict = {"ts": None, "map": ParallelMap(), "ok": True}


# A power reading is a physical measurement: negative watts and absurd values
# are a broken sensor/parse, not data. The ceiling is deliberately far above
# any real CPU package or GPU board, while keeping float sums far from
# overflow (10 kW per sensor, a handful of sensors per rig).
_MAX_POWER_W = 10_000.0
# Per-write sanity ceilings for the energy table. Worker writes are far below
# them; the limits only stop a malformed direct call from putting Inf or a
# float-overflowing value into the rollups.
_MAX_ENERGY_WH_STEP = 1_000_000.0
_MAX_MEAS_S_STEP = 86_400.0


def _sane_power_w(value) -> float | None:
    """A plausible non-negative power reading, or None.

    nan/inf, negatives and values past _MAX_POWER_W are rejected: they would
    otherwise reach _add_energy and the stats response (JSON allow_nan=False)
    as poison that outlives the tick.
    """
    try:
        watts = float(value)
    except (TypeError, ValueError, OverflowError):
        return None
    if not math.isfinite(watts) or watts < 0.0 or watts > _MAX_POWER_W:
        return None
    return watts


def _energy_part(value, ceiling: float) -> tuple[float, bool]:
    """(value, valid) for one energy-table operand.

    Valid means finite, non-negative and within `ceiling`. An invalid reading
    is no reading (0.0), never a reason to fail a tick.
    """
    try:
        number = float(value)
    except (TypeError, ValueError, OverflowError):
        return 0.0, False
    if not math.isfinite(number) or number < 0.0 or number > ceiling:
        return 0.0, False
    return number, True


def _energy_pair(wh, seconds) -> tuple[float, float]:
    """(Wh, measured seconds) with the pair invalidated together.

    Energy and its measurement time are one reading: keeping seconds while
    dropping Wh (or the other way round) would make the UI divide zero energy
    by a non-zero duration and report a bogus average power.
    """
    wh, wh_ok = _energy_part(wh, _MAX_ENERGY_WH_STEP)
    seconds, sec_ok = _energy_part(seconds, _MAX_MEAS_S_STEP)
    if not (wh_ok and sec_ok):
        return 0.0, 0.0
    return wh, seconds


def _find_turbostat() -> str | None:
    """turbostat's path, re-checked at most once a minute in both directions.

    The absent branch is re-checked because the package may be installed long
    after the service started; the found branch is re-checked too because the
    package may be removed just as quietly later — a cached path that no
    longer exists would otherwise disable cpu_wh silently until the restart.
    """
    global _turbostat, _turbostat_ts
    now = time.monotonic()
    if now - _turbostat_ts > 60.0:
        # one resolve attempt per minute in BOTH directions: found stays
        # cached for the minute (re-checked so a removal is seen), absent
        # stays cached too (re-checked so an install is seen) — the tick
        # must not shutil.which() on every call while the package is out
        _turbostat_ts = now
        found = shutil.which("turbostat")
        if found != _turbostat:
            _log.info("usage: turbostat %s",
                      f"found at {found}" if found else "gone from PATH")
        _turbostat = found
    return _turbostat


def _add_energy(hour_ts: int, gpu_wh: float = 0.0, cpu_wh: float = 0.0,
                gpu_s: float = 0.0, cpu_s: float = 0.0) -> None:
    # no starter map here: the energy write never reads it, and a cold first
    # connect resolves one lazily only if a migration needs it.
    # Every operand is sanitized: a malformed direct call must not put Inf
    # (or a negative) into the rollups, where SUM could overflow and the
    # allow_nan=False stats response would break for every later reader.
    gpu_wh, gpu_s = _energy_pair(gpu_wh, gpu_s)
    cpu_wh, cpu_s = _energy_pair(cpu_wh, cpu_s)
    with _db_lock, _db() as con:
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
# tick. Same shape as _PAR_MAP: failures cache for _ALIAS_FAIL_TTL_SEC only,
# successes (including an empty list) for the full TTL — an empty successful
# scan must not be rescanned every tick either.
_ALIAS_TTL_SEC = 300.0
_ALIAS_CACHE: dict = {"ts": None, "map": {}, "ok": True}
_ALIAS_FAIL_TTL_SEC = 5.0
# set when the alias scan recovers after a failure: rows journaled under the
# raw engine spelling during the outage must be migrated to the starter-list
# ids (the migration at worker start only ever saw a healthy scan)
_ALIASES_DIRTY = False


def _model_aliases() -> dict[str, str]:
    """engine model spelling -> starter-list id.

    The engine's /metrics spells the model as the --model FILE name —
    `Qwen4-35B-A3B-Ultra.strata` on the setup-built .strata engines —
    while the starter list and /v1/models use the config id
    (`qwen4-35b-a3b-ultra-256k`). The journal must key by the id: the
    Models tab joins its speed chips on it. The aliases come from each
    starter's config args (the --model path's basename and stem), so
    nothing about the engines is hardcoded here.

    One unreadable config is a skipped file, not a failed scan: a bad JSON,
    a non-object config or invalid UTF-8 must not disable the aliases of
    every healthy starter. Only a failure of the starter-list scan itself
    (or a future ``ok=False`` status from it) marks the cache as failed.
    """
    global _ALIASES_DIRTY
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
        result = strata.list_models()
        if not isinstance(result, dict):
            raise TypeError("model list is not an object")
        # strata_scan may grow an explicit scan status; until then a
        # successfully returned list (even an empty one) is a healthy scan
        if result.get("ok") is False:
            ok = False
        items = result.get("items") or []
        if not isinstance(items, list):
            raise TypeError("model list items are not a list")
        for item in items:
            if not isinstance(item, dict):
                continue
            cfg_name = item.get("config")
            model_id = item.get("id")
            if not cfg_name or not model_id:
                continue
            cfg_path = directory / str(cfg_name)
            if not cfg_path.is_file():
                continue
            try:
                data = json.loads(cfg_path.read_text(encoding="utf-8"))
            except (OSError, UnicodeError, ValueError, TypeError):
                continue
            if not isinstance(data, dict):
                continue
            # the same normalizer as strata._parse_config and the settings API:
            # setup configs quote every token separately, and a quoted path
            # may itself contain spaces. Any malformed config is one bad
            # file: skip it, never fail the whole alias scan.
            try:
                args = normalize_args(data.get("args"))
                for i, a in enumerate(args):
                    # two spellings: the ultra config passes the build via
                    # --model, the inkling/qwen4/swift configs via --native;
                    # the value slot may hold the next flag (--vision --kv),
                    # such a non-path must not become an alias
                    if a in ("--model", "--native") and i + 1 < len(args) \
                            and not args[i + 1].startswith("--"):
                        f = Path(args[i + 1])
                        # setdefault: configs may share one model file (the
                        # qwen4 slot/context variants share the trunk GGUF) —
                        # first wins, deterministic regardless of list order
                        out.setdefault(f.name, str(model_id))
                        out.setdefault(f.stem, str(model_id))
                        break
            except Exception:
                continue
    except Exception:
        # an unreadable starter dir leaves the aliases empty: the raw engine
        # spelling then journals as-is, as it always did — and the failure
        # itself is cached briefly instead of rescanning every tick
        ok = False
        out = {}
    if not ok:
        out = {}
    was_ok = _ALIAS_CACHE.get("ok", True)
    _ALIAS_CACHE.update(ts=now, map=out, ok=ok)
    if ok and not was_ok:
        # recovery after a failed scan: rows that landed under the raw engine
        # spelling during the outage need the name migration re-run
        _ALIASES_DIRTY = True
    return out


def _resolve_model(name: str) -> str:
    """The engine's /metrics model spelling -> the starter-list id."""
    return _model_aliases().get(name, name)


def _migrate_model_names() -> None:
    """Rename journal rows written under an engine file spelling to the
    starter-list id, so the existing history — the setup engines' benchmark
    runs — joins in the Models tab too. Idempotent: once renamed, the old
    spelling has no rows left to match. requests.id remains the dedup key, so
    engine ids re-offered after the rename still no-op.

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
                usage_speeds._refresh_speed(con, new, pars.get(new))
            elif not new_sp and con.execute(
                    "SELECT 1 FROM requests WHERE model=? LIMIT 1",
                    (new,)).fetchone():
                usage_speeds._refresh_speed(con, new, pars.get(new))


def _migrate_dirty_names() -> None:
    """Re-run the model-name migration after the alias scan recovered.

    While the starter dir was unreadable the resolver could not map the
    engine's spelling, so rows journaled during the outage kept the raw name
    and split the model in two. The scan recovery marks _ALIASES_DIRTY (the
    _SPEED_DIRTY pattern) and the worker re-runs the migration on its next
    tick. Cheap no-op while the flag is clear; the flag is restored if the
    migration fails, so the next tick retries."""
    global _ALIASES_DIRTY
    if not _ALIASES_DIRTY:
        return
    _ALIASES_DIRTY = False
    try:
        _migrate_model_names()
    except Exception:
        _ALIASES_DIRTY = True
        raise


def _parallel_map() -> ParallelMap:
    """{model id: the slots its starter config declares}, TTL-cached.

    One starter-list scan per process (the list itself is cached for seconds
    inside strata.list_models()), never a lookup per window refresh: the
    scan walks run-*.sh and list_models() asks the engine for `current`, so
    it is resolved BEFORE _db_lock everywhere it is needed — the migrations
    take this map ready-made, and so does _record_requests().

    A failed scan (unreadable starter dir / engine poll) is not the same as a
    successfully empty starter list: failures are cached for
    _PAR_FAIL_TTL_SEC only, and the first success after one marks the speed
    windows dirty so the split is recomputed with real slot counts.

    The returned dict carries ``ok``: False after a failed scan, True for a
    successful one (including a successful empty catalogue). Callers that
    only need the mapping keep the old dict contract; the stats active flag
    uses ``.ok`` to tell an empty catalogue from an unknown one.
    """
    global _SPEED_DIRTY
    now = time.monotonic()
    with _PAR_LOCK:
        if _PAR_MAP["ts"] is not None:
            ttl = _PAR_TTL_SEC if _PAR_MAP.get("ok", True) else _PAR_FAIL_TTL_SEC
            if now - _PAR_MAP["ts"] < ttl:
                cached = _PAR_MAP["map"]
                ok = bool(_PAR_MAP.get("ok", True))
                if isinstance(cached, ParallelMap):
                    # the cache's ok is authoritative: a caller may have
                    # replaced the map/status pair independently
                    cached.ok = ok
                    return cached
                # a caller replaced the cache with a plain dict: give it the
                # scan status the cache recorded
                return ParallelMap(cached, ok=ok)
    out = ParallelMap(ok=True)
    ok = True
    try:
        import strata

        result = strata.list_models()
        if not isinstance(result, dict):
            raise TypeError("model list is not an object")
        # strata_scan may grow an explicit scan status; until then a
        # successfully returned list (even an empty one) is a healthy scan
        if result.get("ok") is False:
            ok = False
        items = result.get("items") or []
        if not isinstance(items, list):
            raise TypeError("model list items are not a list")
        for it in items:
            if not isinstance(it, dict):
                continue
            try:
                out[str(it.get("id"))] = int(it.get("parallel") or 0)
            except (TypeError, ValueError, OverflowError):
                continue   # a config with "parallel": "auto"/Infinity and the like
    except Exception:
        # an unreadable starter dir / engine poll: unknown slots for now; the
        # overlap split stays, and recovery marks the windows dirty
        ok = False
        out = ParallelMap(ok=False)
    if not ok:
        out = ParallelMap(ok=False)
    else:
        out.ok = True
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
            usage_speeds._refresh_all_speeds(con, pars)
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
        usage_speeds._refresh_all_speeds(con, par_map)


# a reset must outlive the poll that follows it: the engine keeps a deque of
# finished requests (maxlen 500) and re-offers every id in it, so rows a reset
# deleted would come straight back on the next tick. The guard is persistent
# (reset_guard table) and every reset MERGES its ids into it — two resets in a
# row must not resurrect the first one's rows. It is cleaned only by age
# (retention), never by a reset. The cap is only a bound on the fast-path
# memory: the guard table itself carries every id a reset deleted.
_RESET_IDS_CAP = 10000
_RESET_IDS: set = set()


def _bound_reset_ids() -> None:
    """Trim the fast-path memory of reset ids down to _RESET_IDS_CAP.

    Without the cap the set would grow with every id a reset ever deleted
    and never shrink (prune drops only aged-out rows). Eviction is safe:
    the source of truth is the persistent reset_guard, this set is only the
    fast path; an evicted id the engine offers again becomes a candidate
    once more and is re-remembered from the guard table by the same query.
    Victims are arbitrary: a set has no order, and the eviction order
    matters nowhere.
    """
    if len(_RESET_IDS) <= _RESET_IDS_CAP:
        return
    victims = list(_RESET_IDS)[:len(_RESET_IDS) - _RESET_IDS_CAP]
    for rid in victims:
        _RESET_IDS.discard(rid)


def _remember_reset_ids(con, model: str | None) -> set:
    """Persist the ids a reset is about to delete; merge, never replace.

    Runs BEFORE the DELETE: the rows are still there to be read. `model is not
    None` selects that model's rows (the empty string is the unnamed model);
    None guards the whole journal. The predicate matches the DELETE verbatim:
    a long request still sitting in the engine's deque can carry an admission
    time older than 10 000 newer rows of the same model, and a top-N cap would
    let exactly that id come back after a restart.

    The persistent guard is written with one INSERT ... SELECT, so a large
    journal is never materialised into a Python set just to be written back.
    The returned subset is only the in-memory fast path: it is capped (the
    guard table remains the source of truth) and the caller applies it after
    the transaction commits, so a rollback leaves no id blocked in memory.
    """
    now = time.time()
    if model is None:
        # WHERE 1: an INSERT ... SELECT without a WHERE clause makes the
        # following ON CONFLICT ambiguous to SQLite's parser
        con.execute(
            "INSERT INTO reset_guard(id, ts)"
            " SELECT id, ? FROM requests WHERE 1"
            " ON CONFLICT(id) DO UPDATE SET ts=excluded.ts", (now,))
        subset_sql = "SELECT id FROM requests WHERE 1 LIMIT ?"
        subset_args: tuple = (_RESET_IDS_CAP,)
    else:
        con.execute(
            "INSERT INTO reset_guard(id, ts)"
            " SELECT id, ? FROM requests WHERE model=?"
            " ON CONFLICT(id) DO UPDATE SET ts=excluded.ts", (now, model))
        subset_sql = "SELECT id FROM requests WHERE model=? LIMIT ?"
        subset_args = (model, _RESET_IDS_CAP)
    return {rid for (rid,) in con.execute(subset_sql, subset_args)}


def _forget_seen() -> None:
    """Drop the in-memory dedup memory.

    A reset empties the journal under it; _RESET_IDS above is what keeps the
    wipe in force, this only stops the set from claiming rows the journal no
    longer has."""
    _SEEN_IDS.clear()
    _SEEN_SET.clear()
    # the slot memory goes with it: the journal is empty, no slot is
    # confirmed anymore
    _SEEN_SLOT_IDS.clear()
    _SEEN_SLOT.clear()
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


def _mark_slot_seen(rid: str) -> None:
    """Mark a request's slot as journaled — the id leaves the candidate
    pool of the next tick (bounded deque+set pair, eviction as in
    _mark_seen).

    Idempotent: a repeated mark must not append the id again, or the deque
    and the set would drift apart (an eviction could drop an id still
    present in the deque)."""
    if rid in _SEEN_SLOT:
        return
    if len(_SEEN_SLOT_IDS) == _SEEN_SLOT_IDS.maxlen:
        _SEEN_SLOT.discard(_SEEN_SLOT_IDS[0])
    _SEEN_SLOT_IDS.append(rid)
    _SEEN_SLOT.add(rid)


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
        # already-seen rows without a new slot need no SQL at all; only
        # candidates reach the guard/requests queries (new ids, or a slot
        # not journaled yet — _SEEN_SLOT)
        candidates = [row for row in rows
                      if row[0] not in _RESET_IDS
                      and (row[0] not in _SEEN_SET
                           or (row[10] is not None
                               and row[0] not in _SEEN_SLOT))]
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
        _bound_reset_ids()
        hour_d: dict = {}
        model_d: dict = {}
        touched: set = set()
        # ids whose slot is journaled by the end of the transaction
        # (inserted, backfilled or already stored): they get the
        # _mark_slot_seen mark only after the commit
        slot_confirmed: list = []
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
                if row[10] is not None and ex is not None:
                    if ex[1] is None:
                        con.execute(upsert, row)
                        touched.add(ex[0])
                    # the slot is journaled — just backfilled or always
                    # stored: remember it so the id does not become a
                    # candidate again next tick
                    slot_confirmed.append(rid)
                continue
            if rid in existing:
                # journaled before this process (or earlier in this batch):
                # fill a late slot, never count the row again
                ex_mo, ex_slot = existing[rid]
                if row[10] is not None and ex_slot is None:
                    con.execute(upsert, row)
                    touched.add(ex_mo)
                if row[10] is not None:
                    # the slot is journaled: backfilled now or always stored
                    slot_confirmed.append(rid)
                conflict_ids.append(rid)
                continue
            con.execute(upsert, row)
            existing[rid] = (row[2], row[10])
            if row[10] is not None:
                # the insert itself carries the slot
                slot_confirmed.append(rid)
            landed_ids.append(rid)
            _rid, ts, mo, p, ru, out, pms, dms, _dur, _fin, _slot = row
            _add_rollup_delta(hour_d, model_d, ts, mo, p, ru, out, pms, dms)
        con.executemany(_UPSERT_AGG_HOUR,
                        [(h, *v) for h, v in hour_d.items()])
        con.executemany(_UPSERT_AGG_MODEL,
                        [(mo, h, *v) for (mo, h), v in model_d.items()])
        # the rolling speed windows follow the new requests and any late slot
        for mo in {k[0] for k in model_d} | touched:
            usage_speeds._refresh_speed(con, mo, pars.get(mo))
        result = (sum(a[0] for a in hour_d.values()), list(model_d.keys()))
    # commit succeeded: only now may the in-memory dedup claim these ids
    for rid in landed_ids:
        _mark_seen(rid)
    for rid in conflict_ids:
        _mark_seen(rid)
    for rid in slot_confirmed:
        _mark_slot_seen(rid)
    return result


# ------------------------------------------------------------------ sampling
def _fetch_metrics():
    """The engine's finished-request history.

    `?requests=all` asks for the engine's whole history deque (maxlen 500,
    server.py `self.history`); the default answer exposes only the last 12,
    which a 5 s tick's completions can overflow — losing records for good.
    With the full deque, losing a record needs 500+ completions inside one
    5 s tick, far beyond what a 16-slot engine produced. Re-fetching records
    already journaled is harmless: the insert is an upsert keyed by the
    engine's request id (a re-fetched row only backfills its slot proof via
    COALESCE)."""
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
    read package power through a different tool or without sudo. Contract
    for a replacement: the LAST non-empty line of stdout carries the reading
    as a single number. The parser reads that line and nothing else — a
    «last number anywhere in stdout» could pick up a numeric header, a
    trailing average or another column instead of the data row.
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
        line = ""
        for raw in reversed(out.stdout.splitlines()):
            line = raw.strip()
            if line:
                break
        tokens = line.split()
        if len(tokens) != 1:
            return None   # a shape this parser does not know: no guesswork
        value = _sane_power_w(tokens[0])
        # nan/inf/negative/absurd are formally «a single number», but not a
        # reading: landing in _add_energy and the energy table they would
        # poison the aggregates until retention expires, and get_stats()
        # sums them — JSONResponse (allow_nan=False) would then break the
        # /api/stats answer. Same rule as the GPU path below: no plausible
        # reading — no reading.
        return value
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
    # is 2× the raw retention on purpose: if the guard ids were removed at the
    # very moment the raw rows went, a rig-web restart (empty in-memory
    # _RESET_IDS) would let the engine's deque re-offer those ids straight
    # back into the journal. The table stays small (one row per deleted id),
    # so the extra lifetime costs nothing worth protecting.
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
            # a card's sensor may be broken (negative, absurd, inf): that
            # card is no reading, and it must not poison the cards that did
            # answer. Only a tick with no plausible reading at all is skipped.
            measured = []
            for card in gpus:
                if not isinstance(card, dict):
                    continue
                watts = _sane_power_w(card.get("power_w"))
                if watts is not None:
                    measured.append(watts)
            if measured:
                power = sum(measured)
                if last_gpu is not None and 0 < now - last_gpu < 4 * _TICK_SEC:
                    # attribute the whole interval to the hour it started in:
                    # a span crossing an hour boundary must not land in the
                    # later bucket
                    _add_energy(_hour_start(last_gpu),
                                gpu_wh=power * (now - last_gpu) / 3600.0,
                                gpu_s=now - last_gpu)
                last_gpu = now
            # 3. CPU energy — every second tick. Two clocks: the hold window
            #    is measured from the last REAL sample (a held value must not
            #    extend its own validity), and the cursor advances only when
            #    energy was actually added, so a longer outage integrates
            #    nothing instead of last_cpu*Δt forever.
            #
            # The step is isolated on purpose: a malformed
            # RIG_WEB_CPU_POWER_CMD makes shlex.split raise ValueError
            # OUTSIDE _cpu_power_w's own try; letting that escape to the
            # tick's generic handler would skip the prune and the dirty-speed
            # refresh at the end of the tick. Only the CPU energy step is
            # skipped; the cursor restarts once the command is fixed.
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
            # ... and re-run the name migration for rows that landed under
            # the raw engine spelling while the alias scan was failing
            _migrate_dirty_names()
        except Exception:
            # never let one bad tick kill the ledger thread — but never
            # swallow it either: a bare `pass` would leave a silent hole in
            # the journal. One traceback per _LOG_EVERY seconds, the
            # events.py throttle.
            err_now = time.monotonic()
            if err_now - _last_err_log > _LOG_EVERY:
                _last_err_log = err_now
                _log.exception("usage ledger tick failed")
        stop.wait(max(0.05, _TICK_SEC - (time.monotonic() - t0)))


def start_worker() -> None:
    """Start the ledger thread once; a stopped worker can be started again.

    A stop whose join timed out leaves the old thread alive: it keeps the
    started flag set, so this never spawns a twin beside it (two workers
    would integrate the same watts twice). A dead thread left over from such
    a stop is reaped here instead."""
    global _worker_started, _worker_thread, _worker_stop
    with _worker_lock:
        if _worker_started:
            if _worker_thread is not None and _worker_thread.is_alive():
                return
            # the old worker is gone: reap its state and start fresh
            _worker_thread = None
            _worker_started = False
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
    A timed-out join leaves the worker alive and the started flag set: the
    next start_worker() then declines to spawn a second worker until the old
    one is really gone (double energy integration otherwise).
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
        # the flag may be cleared only once the thread is really finished
        if _worker_thread is thread and not thread.is_alive():
            _worker_thread = None
            _worker_started = False
