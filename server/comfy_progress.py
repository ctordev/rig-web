"""ComfyUI run progress: the state machine, the mirror-file poll, the WS reader.

``import comfy`` re-exports everything here. The facade owns the reader
scalars the tests and smoke rebind (``_PROGRESS_FILE``, ``_mirror_*``,
``_gap_log_at``, ``_LAST_PROMPT``); the functions below reach them through
a function-level ``import comfy`` so those rebinding stay live.

Lock order: ``_progress_lock`` -> ``_stages_lock``, never the reverse —
``_expire_progress()`` closes the open stage intervals while holding the
progress lock. The journal io lock (``_stage_io_lock``) is taken before
``_stages_lock`` inside ``flush_stages()`` and never the other way round.
"""
import asyncio
import json
import logging
import math
import os
import threading
import time

import comfy_http  # the prompt resolver and the node-class map
import comfy_stages  # the stage intervals this module closes/opens
import config

# Mirror events are stamped by the custom node with time.time(). A bool is
# an int subclass in Python but is not a timestamp, and an epoch from 1970
# or from the far future would poison stage durations (or make them
# negative), so an implausible value falls back to the poll's clock.
_TS_MIN_EPOCH = 1_000_000_000.0       # 2001-09-09: older is not a Comfy run
_TS_MAX_AGE_SEC = 7 * 86400.0         # the mirror ring holds recent events
_TS_FUTURE_SKEW_SEC = 300.0           # tolerate a small clock skew


def _event_ts(value, now: float | None = None) -> float | None:
    """A plausible event timestamp, or None when it must not be used.

    Rejects bool, non-numeric values, NaN/Infinity, gigantic ints and epochs
    outside the recent past / small future-skew window. Callers fall back to
    their own clock, so one corrupt field cannot break the fold.
    """
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    try:
        ts = float(value)
    except (TypeError, ValueError, OverflowError):
        return None
    if not math.isfinite(ts):
        return None
    now = time.time() if now is None else now
    if ts < _TS_MIN_EPOCH or ts < now - _TS_MAX_AGE_SEC:
        return None
    if ts > now + _TS_FUTURE_SKEW_SEC:
        return None
    return ts

# A run that stops producing mirror events must not leave the tab at a frozen
# percent forever. Model loads can be slow, so the timeout is deliberately
# generous; a real terminal event normally closes the state much earlier.
_PROGRESS_STALE_SEC = 300.0

# ---- run progress -----------------------------------------------------------
# The step-level progress comes from the deploy/comfyui-progress-node custom
# node: ComfyUI addresses execution events to the socket of the client that
# submitted the prompt, so a passive /ws reader never sees them — the node
# mirrors them to a JSON file that poll_progress_file() folds into the state
# below on every collector tick. The background /ws reader keeps the link
# state and the broadcast status frames. A lost mirror resets to idle: the
# truth after losing it is "unknown", not a frozen percent.
_PROGRESS: dict = {"state": "idle", "prompt_id": None, "node": None,
                   "value": 0, "max": 0, "pct": None, "updated": 0.0,
                   "status_updated": 0.0, "link": "down"}
_progress_lock = threading.Lock()
_progress_task: "asyncio.Task | None" = None

# Synced with deploy/comfyui-progress-node/__init__.py (_TYPES): the node
# mirrors exactly these event types — change the two together.
_RUN_EVENTS = frozenset({
    "execution_start", "executing", "progress", "progress_state",
    "executed", "execution_success", "execution_error",
    "execution_interrupted",
})

# Synced with deploy/comfyui-progress-node/__init__.py (_TERMINAL): the
# terminal event types that close a run's last stage interval.
_TERMINAL = frozenset({"execution_success", "execution_error",
                       "execution_interrupted"})

_log = logging.getLogger("rig-web.comfy")

# A seq jump between polls means the ring evicted events before rig-web read
# them; warn, but throttled — a stuck mirror would otherwise warn on every
# 2 Hz tick.
_GAP_LOG_SEC = 60.0

# throttled logging of broken mirror events. The fold skips a broken
# event and advances the high-water past it, so the poll never re-reads the
# same file — but the operator must still see that an event was lost.
_bad_event_log_at = 0.0

_mirror_meta_lock = threading.Lock()
_mirror_save_lock = threading.Lock()

_ACTIVE_NODE_STATES = frozenset({"running", "executing", "processing", "active"})


def _active_progress_node(nodes: dict) -> str | None:
    """The node a progress_state frame says is executing.

    progress_state carries a state per node, so use its last running entry;
    older payloads without state fall back to the last node whose bar is not
    complete.
    """
    active = None
    unfinished = None
    for node_id, info in nodes.items():
        if not isinstance(info, dict):
            continue
        state = str(info.get("state") or "").lower()
        if state in _ACTIVE_NODE_STATES:
            active = str(node_id)
        try:
            value = int(info.get("value") or 0)
            mx = int(info.get("max") or 0)
        except (TypeError, ValueError, OverflowError):
            continue
        if mx > 0 and value < mx:
            unfinished = str(node_id)
    return active or unfinished


def _progress_state_node(nodes: dict, current) -> str | None:
    """Active node from progress_state, respecting a live `executing` node.

    If the node named by the last `executing` frame is still running in this
    snapshot, keep it (it is authoritative). Otherwise the execution moved on
    and its `executing` frame was lost: fall back to the running entry in the
    progress_state map.
    """
    if current is not None:
        info = nodes.get(current)
        if info is None:
            info = nodes.get(str(current))
        if isinstance(info, dict):
            state = str(info.get("state") or "").lower()
            if state in _ACTIVE_NODE_STATES:
                return str(current)
            if not state:
                try:
                    value = int(info.get("value") or 0)
                    mx = int(info.get("max") or 0)
                except (TypeError, ValueError, OverflowError):
                    value = mx = 0
                if mx <= 0 or value < mx:
                    return str(current)
    return _active_progress_node(nodes)


def _expire_progress(now: float | None = None) -> None:
    """Drop a frozen running state after the staleness timeout.

    Lock order is progress -> stages. ``updated`` stays the timestamp of
    the last real run event; the state becoming idle is what stops the
    timer.
    """
    now = time.time() if now is None else now
    with _progress_lock:
        if _PROGRESS.get("state") != "running":
            return
        updated = _PROGRESS.get("updated") or 0.0
        if updated and now - updated <= _PROGRESS_STALE_SEC:
            return
        _PROGRESS.update(state="idle", prompt_id=None, node=None, value=0,
                         max=0, pct=None)
        # The whole mirror went quiet: every open interval belongs to a run
        # that can no longer advance, not just the one the progress block
        # happened to name last.
        comfy_stages._close_all_stages(now)


def progress_snapshot() -> dict:
    """The run-progress block for the SSE snapshot (see collectors.comfyui).
    Pure in-memory read: the mirror poll and the /ws reader keep it current,
    so the 2 Hz tick pays nothing for it. Carries the class of the node the
    run is on (node_class), so the UI can name the stage (model load,
    sampling, …) instead of a bare node id."""
    _expire_progress()
    with _progress_lock:
        snap = dict(_PROGRESS)
    cls = None
    pid = snap.get("prompt_id")
    if pid and snap.get("node"):
        with comfy_http._nodes_lock:
            m = comfy_http._NODE_CLASSES.get(pid)
            cls = m.get(snap["node"]) if m else None
    snap["node_class"] = cls
    return snap


def _apply_event(msg: dict) -> None:
    """Fold one ComfyUI WebSocket message into the progress state, and move
    the run's stage interval with it. Every event of a batch drain is folded
    with its own timestamp: a batch that hides two class transitions (a
    loader finishing between two poll ticks) logs both stages with their
    real durations — a «only the last event» rule would drop every stage
    that fitted inside one tick.

    Broadcast ``status`` frames only refresh ``status_updated``: they say
    nothing about the run and must not move ``updated`` or the stage machine.
    """
    import comfy  # the facade owns _LAST_PROMPT (the tests rebind it there)
    if not isinstance(msg, dict):
        return
    typ = msg.get("type")
    if not isinstance(typ, str):
        return
    now = time.time()
    if typ == "status":
        with _progress_lock:
            _PROGRESS["status_updated"] = now
        return
    if typ not in _RUN_EVENTS:
        return
    data = msg.get("data")
    if data is None:
        data = {}
    if not isinstance(data, dict):
        return  # malformed frame: the caller isolates it from the batch
    pid = data.get("prompt_id")

    if typ == "execution_start":
        with _progress_lock:
            if pid:
                comfy._LAST_PROMPT = pid
            _PROGRESS.update(state="running", prompt_id=pid, node=None,
                             value=0, max=0, pct=None, updated=now)
    elif typ == "executing":
        node = data.get("node")
        with _progress_lock:
            if pid:
                comfy._LAST_PROMPT = pid
            if node is None:
                # ComfyUI's end-of-execution marker. It often arrives right
                # after execution_success; folding it as a running node
                # would leave the bar stuck for the whole stale window.
                _PROGRESS.update(state="idle", prompt_id=None, node=None,
                                 value=0, max=0, pct=None, updated=now)
            else:
                _PROGRESS.update(
                    state="running",
                    node=str(node),
                    prompt_id=pid or _PROGRESS["prompt_id"], updated=now)
    elif typ == "progress":
        try:
            value = int(data.get("value") or 0)
            mx = int(data.get("max") or 0)
        except (TypeError, ValueError, OverflowError):
            return
        node = data.get("node")
        with _progress_lock:
            if pid:
                comfy._LAST_PROMPT = pid
            _PROGRESS.update(
                state="running", value=value, max=mx,
                pct=round(value * 100 / mx) if mx > 0 else None,
                node=(str(node) if node is not None else _PROGRESS["node"]),
                prompt_id=pid or _PROGRESS["prompt_id"], updated=now)
    elif typ == "progress_state":
        # ComfyUI 0.48 replaced the per-step `progress` event with one
        # combined message: every active node's value/max in a dict. The bar
        # shows the sum across nodes (a workflow with two samplers reads as
        # one pipeline); an empty dict is a stall, not a reset. If the
        # `executing` frame was lost, the running entry in this map still
        # tells us which node the run is on.
        nodes = data.get("nodes")
        if not isinstance(nodes, dict) or not nodes:
            return
        try:
            value = sum(int((n or {}).get("value") or 0)
                        for n in nodes.values())
            mx = sum(int((n or {}).get("max") or 0)
                     for n in nodes.values())
        except (TypeError, ValueError, AttributeError, OverflowError):
            return
        with _progress_lock:
            if pid:
                comfy._LAST_PROMPT = pid
            active_node = _progress_state_node(nodes, _PROGRESS["node"])
            _PROGRESS.update(
                state="running", value=value, max=mx,
                pct=round(value * 100 / mx) if mx > 0 else None,
                node=active_node or _PROGRESS["node"],
                prompt_id=pid or _PROGRESS["prompt_id"], updated=now)
    elif typ == "executed":
        # the last nodes are writing files: the steps are done
        node = data.get("node")
        with _progress_lock:
            if pid:
                comfy._LAST_PROMPT = pid
            _PROGRESS.update(
                state="running", pct=100,
                node=(str(node) if node is not None else _PROGRESS["node"]),
                prompt_id=pid or _PROGRESS["prompt_id"], updated=now)
    elif typ == "execution_success":
        with _progress_lock:
            if pid:
                comfy._LAST_PROMPT = pid
            _PROGRESS.update(state="idle", prompt_id=None, node=None, value=0,
                             max=0, pct=None, updated=now)
    elif typ == "execution_error":
        # NOTE: unlike "running", the "error" state does not stale-expire —
        # it lives until the next run event, so the tab keeps showing the
        # failure instead of silently going back to idle.
        with _progress_lock:
            if pid:
                comfy._LAST_PROMPT = pid
            _PROGRESS.update(state="error", node=None, pct=None, updated=now)
    elif typ == "execution_interrupted":
        with _progress_lock:
            if pid:
                comfy._LAST_PROMPT = pid
            _PROGRESS.update(state="interrupted", node=None, pct=None,
                             updated=now)

    # stage timings: a terminal event closes the run's last interval, any
    # other event re-checks the class of the node the run moved to; the
    # interval bounds are the events' own timestamps, not the poll's clock
    ts = _event_ts(msg.get("ts"), now)
    if ts is None:
        # no usable timestamp (bool, NaN, gigantic int, an implausible
        # epoch): use the fold's clock instead of losing the stage
        ts = now
    if typ in _TERMINAL or (typ == "executing" and data.get("node") is None):
        with _progress_lock:
            last_pid = comfy._LAST_PROMPT
        comfy_stages._close_stage(pid or last_pid, ts)
    else:
        comfy_stages._note_stage(ts)


def _load_mirror_meta() -> bool:
    """Load the persisted writer/high-water once, lazily.

    Lazy because collectors imports comfy, which must not import the journal
    at module import time. A failed load leaves the flag false so the next
    tick retries instead of treating the mirror as never seen.
    """
    import comfy  # the facade owns the mirror scalars (tests/smoke rebind them)
    with _mirror_meta_lock:
        if comfy._mirror_meta_loaded:
            if comfy._mirror_saved_path == comfy._PROGRESS_FILE:
                return True
            # The configured mirror path changed at runtime (tests, a new
            # deployment). The old path's high-water says nothing about the
            # new file, so start its reader state from scratch.
            comfy._mirror_writer = None
            comfy._mirror_seq = 0
            comfy._mirror_saved = None
            comfy._mirror_persisted = None
            comfy._mirror_saved_path = comfy._PROGRESS_FILE
            comfy._mirror_mtime_ns = 0
            return True
        try:
            from collectors import usage
            writer = usage.load_meta("comfy_mirror_writer")
            raw_seq = usage.load_meta("comfy_mirror_seq")
        except Exception:
            return False
        try:
            seq = int(raw_seq or 0)
        except (TypeError, ValueError, OverflowError):
            seq = 0
        comfy._mirror_writer = writer if isinstance(writer, str) and writer else None
        comfy._mirror_seq = max(0, seq)
        comfy._mirror_meta_loaded = True
        # Tests and diagnostics sometimes reset the reader fields to simulate
        # a restart. Remember the loaded high-water so such a rewind cannot
        # replay the ring in the same process; a real restart reloads meta.
        comfy._mirror_saved = (comfy._mirror_writer, comfy._mirror_seq)
        comfy._mirror_saved_path = comfy._PROGRESS_FILE
        comfy._mirror_persisted = (comfy._mirror_writer, comfy._mirror_seq)
        return True


def _restore_mirror_high_water() -> None:
    """Undo an accidental in-process rewind of the reader state.

    A new writer is allowed to lower seq (its identity differs), and the
    legacy format keeps its explicit seq-reset behaviour. For the same
    writer, however, the persisted high-water is authoritative.
    """
    import comfy  # the facade owns the mirror scalars (tests/smoke rebind them)
    saved = comfy._mirror_saved
    if saved is None or comfy._mirror_saved_path != comfy._PROGRESS_FILE:
        return
    saved_writer, saved_seq = saved
    if comfy._mirror_writer == saved_writer and comfy._mirror_seq < saved_seq:
        comfy._mirror_seq = saved_seq
    elif comfy._mirror_writer is None and saved_writer is not None:
        comfy._mirror_writer = saved_writer
        comfy._mirror_seq = max(comfy._mirror_seq, saved_seq)


def _persist_mirror_state(writer: str | None, seq: int) -> None:
    """Persist the high-water after a successful fold (best effort).

    Both keys land in ONE transaction: a crash between two separate commits
    would leave the new seq with the old writer (or the reverse), and the
    next process would misread the pair — the writer mismatch would re-read
    the ring (or a stale seq would silence fresh events). Written through
    the journal's own primitives so the pair is atomic on the file.
    """
    import comfy  # the facade owns the mirror scalars (tests/smoke rebind them)
    seq = int(seq)
    with _mirror_save_lock:
        # The in-memory high-water advances even if the journal write fails:
        # it protects this process from replay/rewind. The separate
        # _mirror_persisted marker drives retries of the durable write.
        comfy._mirror_saved = (writer, seq)
        comfy._mirror_saved_path = comfy._PROGRESS_FILE
        if comfy._mirror_persisted == (writer, seq):
            return
        try:
            from collectors import usage
            with usage._db_lock, usage._db() as con:
                usage._set_meta(con, "comfy_mirror_seq", str(seq))
                usage._set_meta(con, "comfy_mirror_writer", writer or "")
        except Exception:
            return
        comfy._mirror_persisted = (writer, seq)


def _clear_run_progress(now: float) -> None:
    """Reset the run state and close any open stage (mirror loss/new writer)."""
    import comfy  # the facade owns _LAST_PROMPT (the tests rebind it there)
    with _progress_lock:
        _PROGRESS.update(state="idle", prompt_id=None, node=None, value=0,
                         max=0, pct=None)
        comfy._LAST_PROMPT = None
    comfy_stages._close_all_stages(now)


def _mirror_unreadable(now: float, *, missing: bool = False) -> None:
    """Drop stale run state after the mirror disappears or cannot be parsed."""
    import comfy  # the facade owns the mirror scalars (tests/smoke rebind them)
    with _progress_lock:
        active = (_PROGRESS.get("state") != "idle"
                  or any(_PROGRESS.get(k) for k in
                         ("prompt_id", "node", "value", "max", "pct")))
    with comfy_stages._stages_lock:
        has_open = bool(comfy_stages._STAGE_OPEN)
    if comfy._mirror_present or active or has_open:
        _clear_run_progress(now)
    comfy._mirror_present = False
    if missing:
        # The same inode/mtime may reappear (tmpfs, a restored file): force
        # the next stat to read it.
        comfy._mirror_mtime_ns = 0


def poll_progress_file() -> None:
    """Fold newly mirrored events into the progress state.

    Called from the collector on every 2 Hz tick: one stat() when nothing
    changed, a read + fold when the node wrote. The fold is the same state
    machine the /ws reader uses, so both sources agree on the semantics.

    The writer id and per-writer seq are persisted in meta after successful
    folds, so restarting rig-web does not replay the ring into the stage
    aggregates. A malformed event is isolated: the rest of the batch still
    folds and the high-water only advances past events that were processed.
    An event that throws while folding is skipped with the high-water moved
    past it: stopping at the gap would freeze the fold forever — the mtime
    guard would re-read the same file every tick, stumble on the same event
    and log it without throttling. Structurally broken events (a non-dict,
    an ev_seq outside the file's range) follow the same rule: skipped,
    logged throttled, the high-water moved to the file's seq — a permanently
    broken ring must not make the poll re-read the same file every tick.
    """
    global _bad_event_log_at
    import comfy  # the facade owns the mirror scalars (tests/smoke rebind them)
    now = time.time()
    _expire_progress(now)
    # The stage log has its own flush schedule here: the tab's status() poll
    # stops when the ComfyUI tab is closed, and the estimates of runs that
    # finished in the meantime must not die with a rig-web restart.
    comfy_stages._maybe_flush_stages(now)
    if not _load_mirror_meta():
        # The durable high-water is unknown (SQLite busy/unavailable). Folding
        # now would start from seq 0 and replay the whole ring into the stage
        # aggregates; wait for the next tick instead.
        return
    _restore_mirror_high_water()
    try:
        st = os.stat(comfy._PROGRESS_FILE)
    except OSError:
        # The node disappeared (ComfyUI stopped/uninstalled): a frozen
        # running state would be a lie.
        _mirror_unreadable(now, missing=True)
        return
    if st.st_mtime_ns <= comfy._mirror_mtime_ns:
        # A previous fold may have advanced the high-water in memory but
        # failed to write it (SQLite busy): retry the durable write even
        # though the mirror itself has not changed.
        if (comfy._mirror_meta_loaded
                and comfy._mirror_persisted != (comfy._mirror_writer, comfy._mirror_seq)
                and (comfy._mirror_writer is not None or comfy._mirror_seq)):
            _persist_mirror_state(comfy._mirror_writer, comfy._mirror_seq)
        return
    try:
        with open(comfy._PROGRESS_FILE, encoding="utf-8") as f:
            msg = json.load(f)
    except (OSError, ValueError):
        # A half-written/corrupt mirror: drop the stale run state, leave the
        # mtime untouched so the next tick retries the same file.
        _mirror_unreadable(now)
        return
    if not isinstance(msg, dict):
        _mirror_unreadable(now)
        return
    seq = msg.get("seq")
    if not isinstance(seq, int) or isinstance(seq, bool) or seq < 0:
        _mirror_unreadable(now)
        return

    raw_writer = msg.get("writer")
    writer = raw_writer if isinstance(raw_writer, str) and raw_writer else None
    writer_changed = False
    # The high-water this poll starts from: a seq jump is only a loss for the
    # same writer (a writer change resets seq by design, not by loss).
    prev_seq = comfy._mirror_seq
    if writer is not None:
        if comfy._mirror_writer is not None and writer != comfy._mirror_writer:
            # A new ComfyUI process: its seq starts from zero and the old
            # process's in-flight run cannot survive it.
            _clear_run_progress(now)
            comfy._mirror_seq = 0
            writer_changed = True
        elif comfy._mirror_writer is None:
            # First writer-aware file after legacy data (or a fresh journal):
            # the old numeric high-water belongs to another writer.
            comfy._mirror_seq = 0
            writer_changed = True
        comfy._mirror_writer = writer
    else:
        # Legacy format without a writer id: accept it, but never let it
        # inherit a high-water mark from an identified writer.
        if comfy._mirror_writer is not None:
            _clear_run_progress(now)
            comfy._mirror_writer = None
            comfy._mirror_seq = 0
            writer_changed = True
        elif seq < comfy._mirror_seq:
            # Old node behaviour: a lower seq means the writer restarted.
            comfy._mirror_seq = 0

    # The file carries the ring of recent events (the old single-event format
    # is still accepted): drain fresh ones oldest first. Every event folds
    # with its own timestamp so a batch with two class transitions logs both.
    events = msg.get("events")
    if not isinstance(events, list) or not events:
        events = [msg]
    malformed = False
    fresh: list[dict] = []
    seen_seq: set = set()
    for ev in events:
        if not isinstance(ev, dict):
            malformed = True
            continue
        ev_seq = ev.get("seq")
        if (not isinstance(ev_seq, int) or isinstance(ev_seq, bool)
                or ev_seq < 0 or ev_seq > seq):
            malformed = True
            continue
        if ev_seq <= comfy._mirror_seq or ev_seq in seen_seq:
            continue
        seen_seq.add(ev_seq)
        fresh.append(ev)
    fresh.sort(key=lambda ev: ev["seq"])
    # A seq jump with the same writer means the ring evicted events before
    # the poll read them (a burst longer than the ring, or the node stalled
    # past a tick): those events are gone for good, so say so. Throttled — a
    # stuck mirror would otherwise warn on every 2 Hz tick. A writer change
    # resets seq by design (the old process's high-water belongs to it), so
    # it is not a loss and must not warn.
    if (fresh and not writer_changed
            and fresh[0]["seq"] > prev_seq + 1
            and now - comfy._gap_log_at >= _GAP_LOG_SEC):
        comfy._gap_log_at = now
        _log.warning(
            "comfy: mirror seq gap: events %d..%d evicted from the ring "
            "before the poll read them (next seen: seq=%d)",
            prev_seq + 1, fresh[0]["seq"] - 1, fresh[0]["seq"])

    applied = False
    batch_ok = not malformed
    for ev in fresh:
        if ev["seq"] <= comfy._mirror_seq:
            continue
        try:
            _apply_event(ev)
        except Exception:  # noqa: BLE001 - one bad event must not lose the batch
            # skip the broken event and move the high-water past it —
            # stopping here would freeze the fold forever (the mtime guard
            # would re-read the same file every 2 Hz tick, trip over the
            # same event and log it without throttling). One event is lost;
            # the rest of the ring still folds.
            if now - _bad_event_log_at >= _GAP_LOG_SEC:
                _bad_event_log_at = now
                _log.exception("comfy: failed to fold mirror event seq=%s; "
                               "skipped", ev["seq"])
            comfy._mirror_seq = ev["seq"]
            applied = True
            continue
        comfy._mirror_seq = ev["seq"]
        applied = True
    # Structural garbage (a non-dict event, an ev_seq outside the file's
    # seq range) is skipped like a throwing event: the foldable ones are
    # folded above and the high-water still moves to the file's seq. The
    # garbage can never become foldable, so retrying it would re-read and
    # re-parse the same file every 2 Hz tick forever — one event is lost,
    # the poll keeps moving.
    if malformed:
        if now - _bad_event_log_at >= _GAP_LOG_SEC:
            _bad_event_log_at = now
            _log.warning(
                "comfy: mirror ring carries structurally broken event(s); "
                "skipped, high-water moved to seq=%d", seq)
        if seq > comfy._mirror_seq:
            comfy._mirror_seq = seq
            applied = True
    if batch_ok and seq > comfy._mirror_seq:
        comfy._mirror_seq = seq
    if (applied or (batch_ok and writer_changed)
            or (batch_ok and comfy._mirror_persisted != (comfy._mirror_writer, comfy._mirror_seq)
                and (comfy._mirror_writer is not None or comfy._mirror_seq))):
        _persist_mirror_state(comfy._mirror_writer, comfy._mirror_seq)
    # Remember the mtime in every case: every foldable event is folded or
    # skipped past, and structural garbage never becomes foldable — an
    # already-processed file must not make every tick re-read it.
    comfy._mirror_mtime_ns = st.st_mtime_ns
    comfy._mirror_present = True


def _ws_disconnected() -> None:
    """Mark the status socket down; the run state itself survives.

    The mirror file is the progress source, and a WS disconnect says
    nothing about the run: resetting here would show a false «idle» in the
    middle of a live run — during a long model load the mirror does not
    change, so the mtime guard would not re-fold it and the tab would keep
    showing the lie. The run state is reset only where it is provably dead:
    mirror loss / unreadable file (_mirror_unreadable), a writer change or
    daemon restart (poll_progress_file), or the staleness timeout
    (_expire_progress).
    """
    with _progress_lock:
        _PROGRESS["link"] = "down"


# The WS branch folds whatever ComfyUI broadcasts; today that is only
# `status` frames (execution events go to the submitter's socket), so a
# double fold cannot happen. If broadcast execution events ever arrive, a
# frame carrying a seq must not be folded twice: frames at or below the last
# seq folded from this socket are skipped. Frames without a seq cannot be
# deduplicated — they pass through.
_ws_last_seq = 0


def _ws_frame_dup(msg: dict) -> bool:
    """True when a WS frame's seq was already folded."""
    global _ws_last_seq
    seq = msg.get("seq")
    if not isinstance(seq, int) or isinstance(seq, bool):
        return False
    if seq <= _ws_last_seq:
        return True
    _ws_last_seq = seq
    return False


def _ws_reset_seq_window() -> None:
    """Forget the dedup high-water. Called on every new connection: the
    writer's seq restarts with the daemon it belongs to, and the old window
    would drop every frame of the restarted stream until rig-web itself
    restarts."""
    global _ws_last_seq
    _ws_last_seq = 0


async def progress_loop() -> None:
    """Keep a ComfyUI WebSocket open for the app's lifetime.

    The link state and the broadcast `status` frames only: ComfyUI addresses
    execution events to the prompt's submitter, the step progress comes from
    the mirror file (poll_progress_file).

    Started from the app lifespan. Every failure is retried in a few seconds:
    a stopped daemon is normal (the status poll reports that), and a daemon
    restart resumes the stream without touching rig-web. The websockets
    package comes with uvicorn[standard]; if it is missing the loop logs once
    and stops — progress simply stays idle, nothing else breaks."""
    import comfy  # the facade owns PORT
    try:
        import websockets
    except ImportError:  # pragma: no cover - a bare uvicorn install
        return
    url = f"ws://127.0.0.1:{comfy.PORT}/ws?clientId=rigweb-status"
    while True:
        try:
            async with websockets.connect(url, open_timeout=3,
                                          max_size=2 ** 22) as ws:
                # A fresh connection carries a fresh writer: ComfyUI's seq
                # counter restarts with the daemon, and the old window
                # would drop the restarted stream's frames as duplicates.
                _ws_reset_seq_window()
                with _progress_lock:
                    _PROGRESS["link"] = "up"
                _log.info("comfy: progress stream up")
                async for raw in ws:
                    if isinstance(raw, (bytes, bytearray)):
                        continue
                    try:
                        msg = json.loads(raw)
                    except ValueError:
                        continue
                    if isinstance(msg, dict):
                        if _ws_frame_dup(msg):
                            continue
                        try:
                            _apply_event(msg)
                        except Exception:  # noqa: BLE001 - isolate a bad frame
                            _log.exception("comfy: bad WS frame")
            # A clean close is still a disconnect: clear the link before the
            # reconnect loop starts again.
            raise ConnectionError("comfy progress stream closed")
        except asyncio.CancelledError:
            _ws_disconnected()
            raise
        except Exception:  # noqa: BLE001 - daemon down/restarting: retry
            _ws_disconnected()
            await asyncio.sleep(3.0)


async def _fake_progress_idle() -> None:
    """Fake mode's reader task: no socket, no state, just wait for cancel.

    The lifespan cancels and gathers this exactly like the real reader, so
    fake runs never connect to a ComfyUI that may be installed on the host.
    """
    await asyncio.Event().wait()


def start_progress() -> "asyncio.Task":
    """The lifespan's entry: one reader task for the whole process.

    Fake mode gets an idle task instead of progress_loop(): direct users of
    progress_loop (tests, diagnostics) keep the real reader semantics, while
    the app never opens a real WS to 127.0.0.1:8188 in fake mode."""
    global _progress_task
    if _progress_task is None or _progress_task.done():
        loop = asyncio.get_running_loop()
        _progress_task = loop.create_task(
            _fake_progress_idle() if config.FAKE else progress_loop())
    return _progress_task
