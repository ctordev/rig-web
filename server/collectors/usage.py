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
A turbostat sample that starts failing at runtime is bridged with the last
real wattage for at most _CPU_HOLD_SEC (30 s); during a longer outage nothing
is measured, but the integration cursor survives up to _CPU_MAX_GAP_SEC
(80 s), so a sample that recovers within that window integrates the whole
gap at the recovered wattage and a longer one is discarded — stale wattage
must not pile up as fictitious energy over an unbounded outage.

Two details of the journal that the speed window depends on:

  * the request's whole wall time is journaled too (`duration_s`): the setup
    engines leave `decode_ms` null on requests they end by `length` (5 of 34
    uses on the 336k run, 286 of 294 on inkling), and the window recovers
    their decode span from the wall time instead of dropping the rows;
  * raw rows older than 90 days are pruned by the worker in chunks — the hour
    and model rollups are the long history and are never pruned.

The implementation was split out of this file into four sibling modules
(pure refactoring, zero behavior change); this facade keeps the historical
``collectors.usage`` import path and the whole pre-split name set working:

  * usage_store  — the SQLite schema, the migration chain behind _connect(),
                   _db(), the hour-bucket helpers and the meta primitives;
  * usage_speeds — the GEN/slot speed windows: span recovery, overlap
                   splits and the agg_speed refresh;
  * usage_ingest — the 5 s worker loop: metrics sampling, energy
                   integration, retention prune, request journaling and
                   the starter-scan caches;
  * usage_stats  — the public API surface: prices, get_stats(), reset()
                   and the persisted ComfyUI stage times.

Two kinds of names are resolved here. Most are plain re-exports (the
``from .usage_* import`` blocks below): functions, locks and state that
callers read or call but never rebind. The ``_FORWARD`` map holds the names
that tests and smoke checks DO rebind on the module (``usage.time = clock``,
``usage._parallel_map = ...``, ``usage._SCHEMA_READY = False``, …); those
are deliberately kept OUT of this namespace, so a read or a write on the
facade goes to the owning module live — a patch on the facade is a patch on
the implementation, exactly as it was before the split.
"""
import sys
import types

from . import usage_ingest, usage_speeds, usage_stats, usage_store

# name -> the module(s) owning it. Mirrors the pre-split namespace (the
# stdlib and collector imports the old single file carried, for dir() and
# read parity) plus the injection seams the QA tests and smoke patch on
# the module object.
_FORWARD = {
    # namespace mirrors (read-only from outside)
    "collections": [usage_ingest],
    "config": [usage_store, usage_ingest, usage_stats],
    "contextmanager": [usage_store],
    "gpu": [usage_ingest],
    "json": [usage_ingest, usage_stats],
    "logging": [usage_ingest],
    "math": [usage_store, usage_ingest, usage_speeds, usage_stats],
    "normalize_args": [usage_ingest],
    "os": [usage_store],
    "Path": [usage_ingest],
    "shlex": [usage_ingest],
    "shutil": [usage_ingest],
    "sqlite3": [usage_store],
    "strata_col": [usage_ingest],
    "subprocess": [usage_ingest],
    "threading": [usage_store, usage_ingest],
    "time": [usage_store, usage_ingest, usage_stats],
    # rebinding seams: external code assigns these on the facade (clock
    # injection, worker knobs, failure injection); the write must land
    # where the implementation reads it
    "_SCHEMA_READY": [usage_store],
    "_TICK_SEC": [usage_ingest],
    "_CPU_EVERY": [usage_ingest],
    "_PRUNE_EVERY": [usage_ingest],
    "_last_cpu_err_log": [usage_ingest],
    "_fake_metrics": [usage_ingest],
    "_cpu_power_w": [usage_ingest],
    "_find_turbostat": [usage_ingest],
    "_parallel_map": [usage_ingest],
    "_refresh_speed": [usage_speeds],
    # D5: /api/models carries the rolling speeds — a new public name must
    # resolve on the facade too (K26: a name missing from the forwarding
    # dies silently)
    "get_speeds": [usage_stats],
}


class _FacadeModule(types.ModuleType):
    """Routes the _FORWARD names to their owner modules, live.

    Reads fall through to the first owner; writes fan out to every owner
    (``time`` is mirrored into all modules that use the clock). Names
    outside the map behave like a plain module namespace."""

    def __getattr__(self, name):
        owners = _FORWARD.get(name)
        if owners is not None:
            return getattr(owners[0], name)
        raise AttributeError(
            f"module {self.__name__!r} has no attribute {name!r}")

    def __setattr__(self, name, value):
        owners = _FORWARD.get(name)
        if owners is not None:
            for owner in owners:
                setattr(owner, name, value)
            return
        super().__setattr__(name, value)

    def __dir__(self):
        return sorted(set(super().__dir__()) | set(_FORWARD))


# the class swap happens while this file executes: every attribute access
# on the module afterwards — including the harness's
# `usage._SCHEMA_READY = False` and the tests' `usage.time = clock` — goes
# through _FacadeModule
sys.modules[__name__].__class__ = _FacadeModule

# plain re-exports — everything the pre-split module exposed that no caller
# rebinds. These lists are the facade's contract; keep them in sync when a
# module grows or sheds a name.
from .usage_store import (
    _SCHEMA,
    _SCHEMA_READY_KEY,
    _UPSERT_AGG_HOUR,
    _UPSERT_AGG_MODEL,
    _backfill_agg_model_prompt,
    _connect,
    _db,
    _db_lock,
    _hour_start,
    _hour_start_safe,
    _migrate_stage_storage,
    _schema_lock,
    _set_meta,
    _stage_rows,
    _table_cols,
)
from .usage_speeds import (
    _FETCH_USES,
    _MAX_TIMING,
    _MAX_WINDOW_PAGES,
    _WINDOW_USES,
    _WIN_COLS,
    _WIN_USABLE,
    _fetch_window_rows,
    _refresh_all_speeds,
    _spans,
    _split_overlaps,
    _split_with_anchors,
)
from .usage_ingest import (
    _ALIAS_CACHE,
    _ALIAS_FAIL_TTL_SEC,
    _ALIAS_TTL_SEC,
    _ALIASES_DIRTY,
    _CPU_HOLD_SEC,
    _CPU_MAX_GAP_SEC,
    _LOG_EVERY,
    _PAR_FAIL_TTL_SEC,
    _PAR_LOCK,
    _PAR_MAP,
    _PAR_TTL_SEC,
    _PRUNE_CHUNK,
    _PRUNE_MAX_CHUNKS,
    _RESET_IDS,
    _RESET_IDS_CAP,
    _RETENTION_DAYS,
    _SEEN_IDS,
    _SEEN_SET,
    _SPEED_DIRTY,
    _add_energy,
    _add_rollup_delta,
    _fake_state,
    _fetch_metrics,
    _forget_seen,
    _last_err_log,
    _log,
    _mark_seen,
    _migrate_dirty_names,
    _migrate_model_names,
    _model_aliases,
    _parallel_of,
    _prune_old_rows,
    _rebuild_agg,
    _record_requests,
    _refresh_dirty_speeds,
    _remember_reset_ids,
    _resolve_model,
    _turbostat,
    _turbostat_ts,
    _worker_lock,
    _worker_loop,
    _worker_started,
    _worker_stop,
    _worker_thread,
    start_worker,
    stop_worker,
)
from .usage_stats import (
    DEFAULT_PRICES,
    _PRICE_LIMITS,
    _WINDOWS,
    _as_finite_float,
    _default_prices,
    _migrate_prices,
    _read_prices,
    _usd_for,
    delete_comfy_stage_times,
    get_prices,
    get_stats,
    load_comfy_stage_times,
    load_meta,
    reset,
    save_comfy_stage_times,
    save_meta,
    set_prices,
)
