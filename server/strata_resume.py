"""Strata auto-start: the last model resumed at daemon boot.

One pass at daemon start compares the lastmodel journal with the engine's
state and starts the remembered model when the port is free. strata_ctl
owns start/stop, strata_scan the model list; strata.py is the facade.
Facade lookups: the engine poll, start_model and the wait constants resolve
through the strata facade at call time (see the `import strata` notes).
"""
import logging
import threading
import time

import config
import lastmodel

# Thread name and the shutdown event of the auto-start pass: the thread is
# detached (strata.threading), so a daemon shutdown cannot join it by handle —
# it signals the event and joins by name (stop_resume_thread).
_RESUME_THREAD_NAME = "rig-web-resume"
_resume_stop = threading.Event()

# Auto-start journal (rig-web namespace): the outcome of one pass at daemon
# start — a journalctl line showing what happened on the rig.
_log = logging.getLogger("rig-web.strata")

# ------------------------------------------------------------------- auto-start
# Daemon start (rig boot, deploy, crash): the engine either already serves a
# model (starters launch it via setsid/nohup, it survives rig-web restarts)
# or the port is free. The lastmodel journal says what was running when the
# machine went down; the decision never launches into a live model:
#
# - a model is already on the port (ours or foreign) — do not launch, adopt
#   it into the journal: exactly that one will start on the next reboot;
# - no journal or the model was stopped — start nothing;
# - the journal says "running" — launch that model with its starter.
#
# Known boundary: a deploy during a model load can launch the starter twice —
# the load guards live in the daemon's memory and die with it. A deploy during
# a load is forbidden just like any parallel start: do not do it.

# Budget for the engine to become readable (an authentic up/down). On the rig
# the engine starts only via a starter, so an ordinary cold start is an
# instant "known down" and the budget is not spent; it exists for rare
# timeouts / engine restarts at the moment the daemon starts.
_RESUME_WAIT_SEC = 60.0
_RESUME_POLL_SEC = 2.0


def _resume_engine():
    """Poll the engine until the first readable answer or the deadline."""
    # the strata facade: resolve through it at call time so tests can patch
    # the constants and the poll (see the module docstring)
    import strata

    deadline = time.monotonic() + strata._RESUME_WAIT_SEC
    while True:
        eng = strata._engine_state_fresh()
        if eng.get("known") or time.monotonic() >= deadline:
            return eng
        # waiting on the event, not sleeping: a shutdown ends the wait at once
        # instead of burning the whole budget in a detached thread
        if _resume_stop.wait(strata._RESUME_POLL_SEC):
            return eng


def resume_once():
    """One auto-start pass at daemon start. Returns an outcome string for the
    journal (journalctl); never raises."""
    # the strata facade: resolve strata.start_model through it at call time
    import strata

    eng = _resume_engine()
    if not eng.get("known"):
        return "engine state unknown, auto-start skipped"
    current = (eng.get("model_id") or "") if eng.get("up") else ""
    if current:
        # A model is already on the port: launch nothing into it, but adopt
        # it into the journal — that is the one that starts on next reboot.
        lastmodel.mark_started(current)
        return (f"port already serves {current}: auto-start skipped, "
                f"model kept for the next boot")
    state = lastmodel.read()
    if not state or not state["running"]:
        return "nothing to auto-start"
    if _resume_stop.is_set():
        # a shutdown landed while the engine was unreadable: launching a
        # starter now would outlive the daemon that started it
        return "auto-start skipped: shutdown"
    result = strata.start_model(state["model"])
    if result.get("ok"):
        return f"auto-started model {state['model']}"
    return (f"auto-start of {state['model']} failed: "
            f"{result.get('error') or result}")


def _resume_worker():
    try:
        outcome = resume_once()
    except Exception:
        _log.exception("model auto-start crashed")
        return
    _log.info("auto-start: %s", outcome)


def _resume_threads() -> list:
    """Live auto-start threads (the registry may hold more than one after an
    in-process restart; the name is the only handle the detached design has)."""
    import strata
    return [t for t in strata.threading.enumerate()
            if t.name == _RESUME_THREAD_NAME and t.is_alive()]


def start_resume_thread():
    """Background auto-start at daemon start (called from lifespan).

    In fake mode there is neither a real engine nor real starters: no thread
    is created and nothing is written to the journal. A pass already running
    is not duplicated, and a thread-creation failure is logged instead of
    taking the whole web UI down.
    """
    if config.FAKE:
        return
    # the strata facade: strata.threading is what the tests replace
    import strata

    if _resume_threads():
        return
    # a previous pass may have left the event set (an in-process restart):
    # a stale event would skip this pass's wait and its start
    _resume_stop.clear()
    try:
        strata.threading.Thread(target=_resume_worker, daemon=True,
                                name=_RESUME_THREAD_NAME).start()
    except Exception:  # noqa: BLE001 - a failed auto-start must not kill the UI
        _log.exception("model auto-start thread failed to start")


def stop_resume_thread(timeout: float = 2.0) -> None:
    """End the auto-start wait and join the thread (lifespan teardown).

    The thread is detached, so the caller cannot hold its handle: set the
    event (the wait in _resume_engine returns at once and no starter is
    launched during shutdown) and join by name with a bound, so a stuck pass
    delays the shutdown by at most ``timeout`` seconds instead of the whole
    engine budget.
    """
    _resume_stop.set()
    # the strata facade: resolve threading through it at call time, like the
    # rest of the resume plane (tests replace strata.threading)
    import strata

    # join every matching pass (an in-process restart may have left more than
    # one) within one shared deadline, not just the first
    deadline = time.monotonic() + max(0.0, float(timeout))
    for thread in strata.threading.enumerate():
        if thread.name == _RESUME_THREAD_NAME and thread.is_alive():
            thread.join(max(0.0, deadline - time.monotonic()))
