"""ComfyUI stage timings: the in-memory log, the open intervals and the
journal-backed per-(model, stage) estimates.

``import comfy`` re-exports everything here. The facade owns the journal
state the tests and smoke rebind (``_STAGE_BASE``, ``_STAGE_LOADED``,
``_STAGE_SAVED``, ``_LAST_MODEL``, ``_LAST_MODEL_SAVED``,
``_last_stage_flush``); the functions below reach it through a function-level
``import comfy`` so those rebinding stay live.
"""
import collections
import threading
import time

import comfy_http  # the node-class/run-model maps and the resolver
import comfy_progress  # _note_stage reads the live progress state

# ---- stage timings ------------------------------------------------------------
# In-memory log of how long each operation of a run lasted. A stage is the
# class of the node the run is on (UNETLoader, CLIPTextEncode, KSampler, …)
# of one model: every folded event re-checks it, a change closes the previous
# interval and opens a new one, a terminal event closes the last one. The log
# lives in process memory; flush_stages() merges it with the journal
# aggregates and persists, so the tab's estimates survive a rig-web restart.
# The aggregates are keyed per model: a different model loads and samples
# differently, and its numbers must not mix with another's.
# No maxlen: flush_stages() swaps this log out and must be able to return
# every record if the journal write fails (a bounded deque would silently
# drop the oldest records on restore).
_STAGE_LOG: "collections.deque" = collections.deque()
_STAGE_OPEN: dict = {}  # prompt id → {"stage": str, "model": str, "start": float}

# rolling-window width of the journal-backed base: the average each stage
# quotes is a window over the last _STAGE_WINDOW runs, not the whole lifetime
# (the base itself lives in the facade, see comfy.py).
_STAGE_WINDOW = 25

_stages_lock = threading.RLock()
_stage_io_lock = threading.Lock()  # serializes load/save without blocking folds

# The stage log is flushed on its own schedule from the mirror poll, not
# only from status(): the ComfyUI tab stops polling status() when it is
# closed, while the runs on the rig go on — without the schedule a rig-web
# restart dropped every unflushed estimate. The flush itself runs on the
# facade's background thread (the poll holds the collector's snapshot
# lock): a busy journal must never stall the tick. The timer starts at
# import, not at 0: a fresh process spends its first seconds on the lazy
# journal load and the tab's status() flush covers the opening window anyway.
_STAGE_FLUSH_SEC = 30.0
# the timer itself lives in the facade (_last_stage_flush): smoke and the
# tests rebind it through ``comfy._last_stage_flush``


def _update_open_model(pid: str, model: str) -> None:
    """Fill a placeholder model on an already-open stage, if one exists."""
    if model in (None, "", "—"):
        return
    with _stages_lock:
        open_ = _STAGE_OPEN.get(pid)
        if open_ and open_.get("model") in (None, "", "—"):
            open_["model"] = model


def _backfill_stages(pid: str, classes: dict, model: str) -> None:
    """Name the node intervals a run recorded before its prompt resolved.

    The resolver is asynchronous (a long node can block ComfyUI's HTTP for
    tens of seconds), and /queue may only answer after the run's early nodes
    already changed. Those intervals are kept by node id; fill their class and
    model now so a slow resolver never costs a stage. Covers the open interval
    and the unflushed log; already-merged journal rows cannot be renamed."""
    with _stages_lock:
        open_ = _STAGE_OPEN.get(pid)
        if open_:
            if not open_.get("stage"):
                open_["stage"] = classes.get(open_.get("node"))
            if model not in (None, "", "—") and open_.get("model") in (None, "", "—"):
                open_["model"] = model
        for entry in _STAGE_LOG:
            if entry.get("prompt_id") != pid:
                continue
            if not entry.get("stage"):
                entry["stage"] = classes.get(entry.get("node"))
            if model not in (None, "", "—") and entry.get("model") in (None, "", "—"):
                entry["model"] = model


def _append_stage_locked(pid: str, open_: dict, end: float) -> None:
    _STAGE_LOG.append({
        "prompt_id": pid,
        "node": open_.get("node"),
        "model": open_.get("model", "—"),
        "stage": open_.get("stage"),
        "start": open_["start"],
        "end": end,
        "dur": max(0.0, end - open_["start"]),
    })


def _merge_stages_locked(entries=None) -> list:
    """Fold the fresh log entries into the per-(model, stage) window.

    ``n`` counts every run ever seen (the table's «N×»); the estimate
    averages only the window — the last ``_STAGE_WINDOW`` durations, oldest
    first. Full precision inside: rounding here would be fed back into
    _STAGE_BASE on the next flush and accumulate."""
    import comfy  # the facade owns _STAGE_BASE (the tests rebind it there)
    agg: dict = {k: {"n": v["n"], "samples": list(v["samples"]),
                     "last": v["last"], "first": v.get("first")}
                 for k, v in comfy._STAGE_BASE.items()}
    for e in (_STAGE_LOG if entries is None else entries):
        if not e.get("stage"):
            continue
        key = (e["model"], e["stage"])
        a = agg.setdefault(key, {"n": 0, "samples": [], "last": None,
                                 "first": None})
        a["n"] += 1
        a["samples"].append(e["dur"])
        if len(a["samples"]) > _STAGE_WINDOW:
            del a["samples"][:-_STAGE_WINDOW]
        a["last"] = e["dur"]
        # the moment the stage was first seen: the engine's execution order
        a["first"] = (e["start"] if a.get("first") is None
                      else min(a["first"], e["start"]))
    return [{"model": k[0], "stage": k[1], "runs": a["n"],
             "total_sec": sum(a["samples"]),
             "last_sec": a["last"],
             "first": a.get("first"),
             "samples": a["samples"]}
            for k, a in sorted(agg.items())]


def _merge_stages() -> list:
    with _stages_lock:
        return _merge_stages_locked()


def _close_stage(pid, ts: float | None = None) -> None:
    if not pid:
        return
    now = comfy_progress._event_ts(ts)
    if now is None:
        now = time.time()
    with _stages_lock:
        open_ = _STAGE_OPEN.pop(pid, None)
        if not open_:
            return
        _append_stage_locked(pid, open_, now)


def _close_all_stages(ts: float | None = None) -> None:
    now = comfy_progress._event_ts(ts)
    if now is None:
        now = time.time()
    with _stages_lock:
        for pid, open_ in list(_STAGE_OPEN.items()):
            _append_stage_locked(pid, open_, now)
        _STAGE_OPEN.clear()


def _note_stage(ts: float | None = None) -> None:
    """Close/open the run's node intervals as the folded progress moves.

    The class map arrives asynchronously (the resolver fetches the prompt),
    so an interval is keyed by node id and named later: when the resolver
    fills the map, ``_backfill_stages`` names every interval of that prompt
    (and its model), so a slow /queue never costs a stage.

    Called after every run-event fold (mirror poll and /ws reader)."""
    with comfy_progress._progress_lock:
        pid = comfy_progress._PROGRESS.get("prompt_id")
        state = comfy_progress._PROGRESS.get("state")
        node = comfy_progress._PROGRESS.get("node")
    if state != "running" or not pid:
        return  # terminal folds are closed in _apply_event
    comfy_http._ensure_prompt(pid)
    with comfy_http._nodes_lock:
        m = comfy_http._NODE_CLASSES.get(pid)
        model = comfy_http._RUN_MODELS.get(pid) or "—"
    cls = (m or {}).get(node) if node else None
    now = comfy_progress._event_ts(ts)
    if now is None:
        now = time.time()
    with _stages_lock:
        open_ = _STAGE_OPEN.get(pid)
        if node is None:
            # the end-of-execution marker: nothing to name, close the
            # interval the run was in
            if open_:
                _append_stage_locked(pid, open_, now)
                _STAGE_OPEN.pop(pid, None)
            return
        if open_ and open_.get("node") == node:
            # same node: fill in what the resolver has learned since
            if cls and not open_.get("stage"):
                open_["stage"] = cls
            if model not in (None, "", "—") and open_.get("model") in (None, "", "—"):
                open_["model"] = model
            return
        if open_:
            _append_stage_locked(pid, open_, now)
            # drop the replaced interval right away: it is already in the log,
            # and the eviction loop below must not see it again
            _STAGE_OPEN.pop(pid, None)
        # a killed run never sends a terminal event: its open interval would
        # leak, so only the few most recent prompts stay open. An evicted
        # interval is closed at the eviction moment and logged exactly like
        # the stale-timeout path (_close_all_stages).
        while len(_STAGE_OPEN) > 8:
            old_pid, old = next(iter(_STAGE_OPEN.items()))
            _append_stage_locked(old_pid, old, now)
            _STAGE_OPEN.pop(old_pid)
        _STAGE_OPEN[pid] = {"node": node, "stage": cls, "model": model,
                            "start": now}


def stage_times() -> list:
    """Per-model per-class timing estimates for the UI, in the order the
    engine runs them (the moment each stage was first seen); rows without a
    first-seen moment (legacy journal rows) follow, alphabetically.
    ``avg_sec`` is the mean of the rolling window (≤ ``_STAGE_WINDOW``
    durations), ``runs`` the total number of times the stage was measured."""
    rows = _merge_stages()
    rows.sort(key=lambda x: (x.get("first") is None,
                             x.get("first") or 0.0, x["stage"]))
    out = []
    for r in rows:
        samples = r.get("samples") or []
        avg = (sum(samples) / len(samples)) if samples else 0.0
        out.append({"model": r["model"], "stage": r["stage"],
                    "runs": r["runs"], "avg_sec": round(avg, 1),
                    "last_sec": (round(r["last_sec"], 1)
                                 if r["last_sec"] is not None else None)})
    return out


def _stage_base_from_rows(rows: list) -> dict:
    """Rebuild the in-memory window base from journal rows.

    A row written before the window existed carries no per-run samples —
    only its lifetime average. Seed its window with that single average so
    the stage keeps a sensible number, and let fresh runs append and wash it
    out; a row with an average of 0 keeps an empty window (nothing to show
    until the next measurement)."""
    out: dict = {}
    for r in rows:
        samples = r.get("samples")
        if samples is None:
            avg = (r["total_sec"] / r["runs"]) if r.get("runs") else 0.0
            samples = [avg] if avg > 0 else []
        out[(r["model"], r["stage"])] = {
            "n": r.get("runs") or 0,
            "samples": list(samples)[:_STAGE_WINDOW],
            "last": r["last_sec"],
            "first": r.get("first"),
        }
    return out


def _maybe_flush_stages(now: float | None = None) -> None:
    """Flush the stage log on the mirror-poll schedule.

    Called from ``poll_progress_file()`` — the collector's 2 Hz tick runs for
    the whole app lifetime, unlike ``status()`` which only runs while the
    ComfyUI tab polls it. Without this schedule, unflushed stage estimates
    of runs that finished with the tab closed would die with a rig-web
    restart. The flush goes to the same background thread status() uses:
    the tick runs under the collector's snapshot lock, and a busy journal
    (``_stage_io_lock`` with its multi-second busy_timeout) must not stall
    the whole snapshot — CPU/GPU/disk/network included. The merge with the
    journal base is idempotent, so a flush with nothing new is a cheap
    no-op; the timer only moves when there is something to flush.
    """
    import comfy  # the facade owns _last_stage_flush (the tests rebind it)
    now = time.time() if now is None else now
    with _stages_lock:
        if not _STAGE_LOG:
            return
        if now - comfy._last_stage_flush < _STAGE_FLUSH_SEC:
            return
        comfy._last_stage_flush = now
    # Background, facade-coalesced: the tick never waits on the journal; a
    # coalesced request loses nothing — the running flush picks the log up,
    # the next window catches the rest.
    comfy._flush_stages_later()


def flush_stages() -> None:
    """Persist the merged aggregates to the journal and reset the in-memory
    log (the rows then live in the journal base, so the next process starts
    from them). Called from status(): writes only when the merge changed.

    The log is swapped out under ``_stages_lock`` and restored on a failed
    write, so a concurrent event cannot be lost between merge and clear. The
    journal write itself happens outside the state lock; ``_stage_io_lock``
    serializes flushes.
    """
    import comfy  # the facade owns the journal state (the tests rebind it)
    with _stage_io_lock:
        with _stages_lock:
            loaded = comfy._STAGE_LOADED
        if not loaded:
            try:
                # lazy: collectors imports comfy (the comfyui plugin), and
                # comfy is imported from collectors/__init__
                from collectors import usage
                base_rows = usage.load_comfy_stage_times()
            except Exception:
                # a failed load is not an empty history: leave the flag
                # false and, crucially, do not overwrite the journal with a
                # session-only aggregate.
                return
            try:
                last = usage.load_meta("comfy_last_model")
            except Exception:
                last = None
            with _stages_lock:
                comfy._STAGE_BASE = _stage_base_from_rows(base_rows)
                comfy._STAGE_LOADED = True
                # The journal already carries these rows: remember them as
                # the saved state in the merged form the next flush
                # computes, so a flush with nothing new is a true no-op
                # instead of a full journal rewrite after every restart.
                comfy._STAGE_SAVED = _merge_stages_locked([])
                if last:
                    comfy._LAST_MODEL = last
                    comfy._LAST_MODEL_SAVED = last

        with _stages_lock:
            if not comfy._STAGE_LOADED:
                return
            batch = list(_STAGE_LOG)
            _STAGE_LOG.clear()
            # an interval whose class the resolver has not named yet must
            # not reach the journal: the merge would drop its node id and
            # the stage would stay blank forever. Keep it (bounded) until
            # the prompt resolves and _backfill_stages names it.
            pending = [e for e in batch if not e.get("stage")]
            resolved = [e for e in batch if e.get("stage")]
            if len(pending) > 200:
                pending = pending[-200:]
            old_base = comfy._STAGE_BASE
            rows = _merge_stages_locked(resolved)
            # Publish the tentative base so readers see this batch while the
            # journal write is in flight; roll it back on failure.
            comfy._STAGE_BASE = _stage_base_from_rows(rows)
            changed = rows != comfy._STAGE_SAVED
        if not changed:
            # The persisted rows already include this batch (e.g. an empty
            # log): the tentative base is the correct final one.
            pass
        else:
            try:
                from collectors import usage
                usage.save_comfy_stage_times(rows)
            except Exception:
                with _stages_lock:
                    comfy._STAGE_BASE = old_base
                    # Restore the swapped batch ahead of anything appended
                    # while the write was in flight.
                    current = list(_STAGE_LOG)
                    _STAGE_LOG.clear()
                    _STAGE_LOG.extend(batch)
                    _STAGE_LOG.extend(current)
                return
            with _stages_lock:
                comfy._STAGE_SAVED = rows

        if pending:
            with _stages_lock:
                # keep the unresolved intervals at the head of the log, in
                # their original order, ahead of anything appended since
                current = list(_STAGE_LOG)
                _STAGE_LOG.clear()
                _STAGE_LOG.extend(pending)
                _STAGE_LOG.extend(current)

        # the stage window focuses on the model seen last; persist it so a
        # restart does not blank the window between runs
        if comfy._LAST_MODEL and comfy._LAST_MODEL != comfy._LAST_MODEL_SAVED:
            try:
                from collectors import usage
                usage.save_meta("comfy_last_model", comfy._LAST_MODEL)
                comfy._LAST_MODEL_SAVED = comfy._LAST_MODEL
            except Exception:
                pass


def reset_stage_times(model: str | None = None) -> int:
    """Wipe the stage measurements — one model, or every model when None:
    the journal rows, the loaded window base and the unflushed in-memory
    log. The next runs re-measure the stages from zero; an open interval of
    a live run is left alone, so a stage in flight still closes into the
    now-empty log.

    A journal failure aborts before any in-memory state moves (nothing can
    be lost); the flush lock is held so no concurrent flush can write the
    about-to-be-wiped rows back between the delete and the memory reset.
    Returns the number of journal rows deleted."""
    import comfy  # the facade owns the journal state (the tests rebind it)
    from collectors import usage
    with _stage_io_lock:
        try:
            removed = usage.delete_comfy_stage_times(model)
        except Exception:  # noqa: BLE001 - journal down: state stays intact
            return -1
        with _stages_lock:
            if model is None:
                comfy._STAGE_BASE = {}
                _STAGE_LOG.clear()
                comfy._STAGE_SAVED = []
            else:
                comfy._STAGE_BASE = {k: v for k, v in comfy._STAGE_BASE.items()
                                   if k[0] != model}
                rest = [e for e in _STAGE_LOG if e.get("model") != model]
                _STAGE_LOG.clear()
                _STAGE_LOG.extend(rest)
                comfy._STAGE_SAVED = [r for r in comfy._STAGE_SAVED
                                    if r.get("model") != model]
    return removed
