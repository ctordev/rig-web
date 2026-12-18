"""Usage & cost ledger: a persistent request journal + energy totals.

The engine keeps the finished requests in a bounded deque (maxlen 500) and
zeroes its counters on every restart; the Stats tab needs more than that.
A 5 s worker samples the engine's history and the GPU/CPU power collectors
into SQLite at data/usage.db (rsync-excluded: the journal survives deploys);
API-equivalent cost is derived on read from the meta-table prices, so editing
a price recomputes the whole history retroactively.

The implementation lives in four sibling modules:

  * usage_store  — the SQLite schema, the migration chain behind _connect(),
                   _db(), the hour-bucket helpers and the meta primitives;
  * usage_speeds — the GEN/slot speed windows: span recovery, overlap
                   splits and the agg_speed refresh;
  * usage_ingest — the 5 s worker loop: metrics sampling, energy
                   integration, retention prune, request journaling and
                   the starter-scan caches;
  * usage_stats  — the public API surface: prices, get_stats(), reset()
                   and the persisted ComfyUI stage times.

This facade keeps the ``collectors.usage`` import path and the pre-split
name set working: plain re-exports for names callers only read, and the
``_FORWARD`` map for the names tests and smoke checks rebind on the module
(writes fan out to the owning modules live — a patch on the facade is a
patch on the implementation). Facade contract: a new public name must be
re-exported or added to _FORWARD, or consumers of the facade never see it.
"""
import sys
import types

from . import usage_ingest, usage_speeds, usage_stats, usage_store

# name -> the module(s) owning it: the pre-split namespace plus the seams
# tests and smoke checks rebind on the module object.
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
    # injection, worker knobs, failure injection, mutable registries); the
    # write must land where the implementation reads it
    "_SCHEMA_READY": [usage_store],
    "_TICK_SEC": [usage_ingest],
    "_CPU_EVERY": [usage_ingest],
    "_PRUNE_EVERY": [usage_ingest],
    "_last_err_log": [usage_ingest],
    "_last_cpu_err_log": [usage_ingest],
    "_fake_metrics": [usage_ingest],
    "_fake_state": [usage_ingest],
    "_cpu_power_w": [usage_ingest],
    "_find_turbostat": [usage_ingest],
    "_turbostat": [usage_ingest],
    "_turbostat_ts": [usage_ingest],
    "_parallel_map": [usage_ingest],
    "_refresh_speed": [usage_speeds],
    # mutable registries: rebinding one on the facade (a fresh set/dict in a
    # test, a reset of worker state) must reach the owning module — a plain
    # re-export would only shadow it in the facade namespace
    "_ALIAS_CACHE": [usage_ingest],
    "_ALIASES_DIRTY": [usage_ingest],
    "_PAR_LOCK": [usage_ingest],
    "_PAR_MAP": [usage_ingest],
    # usage_stats.reset keeps its own imported reference to this set
    "_RESET_IDS": [usage_ingest, usage_stats],
    "_SEEN_IDS": [usage_ingest],
    "_SEEN_SET": [usage_ingest],
    "_SEEN_SLOT": [usage_ingest],
    "_SEEN_SLOT_IDS": [usage_ingest],
    "_SPEED_DIRTY": [usage_ingest],
    "_worker_lock": [usage_ingest],
    "_worker_started": [usage_ingest],
    "_worker_stop": [usage_ingest],
    "_worker_thread": [usage_ingest],
    # facade contract: a new public name must resolve here too — a name
    # missing from the forwarding dies silently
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
    _ALIAS_FAIL_TTL_SEC,
    _ALIAS_TTL_SEC,
    _CPU_HOLD_SEC,
    _CPU_MAX_GAP_SEC,
    _LOG_EVERY,
    _MAX_ENERGY_WH_STEP,
    _MAX_MEAS_S_STEP,
    _MAX_POWER_W,
    _PAR_FAIL_TTL_SEC,
    _PAR_TTL_SEC,
    _PRUNE_CHUNK,
    _PRUNE_MAX_CHUNKS,
    _RESET_IDS_CAP,
    _RETENTION_DAYS,
    ParallelMap,
    _add_energy,
    _add_rollup_delta,
    _bound_reset_ids,
    _energy_pair,
    _energy_part,
    _fetch_metrics,
    _forget_seen,
    _log,
    _mark_seen,
    _mark_slot_seen,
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
    _sane_power_w,
    _worker_loop,
    start_worker,
    stop_worker,
)
from .usage_stats import (
    DEFAULT_PRICES,
    _PRICE_LIMITS,
    _WINDOWS,
    _as_finite_float,
    _by_model_row,
    _default_prices,
    _finite_num,
    _finite_or_zero,
    _local_day_bounds,
    _local_day_start,
    _migrate_prices,
    _model_active,
    _next_local_day_start,
    _read_prices,
    _safe_ratio,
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
