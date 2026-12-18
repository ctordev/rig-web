"""ComfyUI run progress on the SSE snapshot.

The progress state lives in comfy.py, fed by the deploy/comfyui-progress-node
custom node's mirror file (ComfyUI sends execution events to the prompt's
submitter only, so a passive /ws observer cannot see them); this collector
polls that file, so the 2 Hz tick gains a `comfy` block without HTTP calls.

Contract: like every collector, collect() returns a FLAT block and the
registry's extractor wraps it (see collectors._comfy); a wrapped shape here
would make every tick fall back to the idle placeholder.
"""
import logging
import threading

import comfy
import config

_log = logging.getLogger("rig-web.comfyui")

# Fake mode is a fully synthetic snapshot: the dev/QA process must not read a
# live mirror file, touch the journal, or open the real ComfyUI WS/HTTP
# endpoints. The shape matches comfy.progress_snapshot() and the collector
# fallback (idle, link down, no node class).
_FAKE_PROGRESS = {
    "state": "idle",
    "prompt_id": None,
    "node": None,
    "value": 0,
    "max": 0,
    "pct": None,
    "updated": 0.0,
    "status_updated": 0.0,
    "link": "down",
    "node_class": None,
}

# poll_progress_file() can block on the journal: the periodic stage flush
# and the mirror high-water write take _db_lock with a busy_timeout up to
# 5 s, and a busy DB used to stall the WHOLE snapshot (every collector runs
# under _SNAPSHOT_LOCK). The fold lives in its own thread: at most one at a
# time, ticks never wait for it; a hung fold freezes only the comfy block
# (the last folded state keeps being served), not every chart at once.
_poll_lock = threading.Lock()
_poll_running = False


def _poll_once() -> None:
    global _poll_running
    try:
        comfy.poll_progress_file()
    except Exception:  # noqa: BLE001 - one bad mirror must not kill the tick
        _log.exception("comfy mirror poll failed")
    finally:
        with _poll_lock:
            _poll_running = False


def _start_poll() -> None:
    """Fold the mirror in the background. If a fold is already running,
    skip the tick: no thread queue builds up, the snapshot serves the last
    folded state."""
    global _poll_running
    with _poll_lock:
        if _poll_running:
            return
        _poll_running = True
    try:
        threading.Thread(target=_poll_once, daemon=True,
                         name="rig-web-comfy-poll").start()
    except Exception:  # noqa: BLE001 - thread exhaustion: the next tick retries
        with _poll_lock:
            _poll_running = False


def collect() -> dict:
    # fake mode must be hermetic: no mirror poll (which could read a real
    # file and reach the journal), no progress-state read fed by a live WS,
    # and no HTTP — just the synthetic idle block
    if config.FAKE:
        return {"progress": dict(_FAKE_PROGRESS)}
    # the mirror file is the progress source (ComfyUI sends execution events
    # to the prompt's submitter only); the poll is one stat() when idle. A
    # malformed mirror must not take down the whole snapshot: keep the last
    # in-memory state and let the collector's normal fallback handle the rest.
    _start_poll()
    return {"progress": comfy.progress_snapshot()}
