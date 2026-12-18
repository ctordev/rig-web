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

import comfy

_log = logging.getLogger("rig-web.comfyui")


def collect() -> dict:
    # the mirror file is the progress source (ComfyUI sends execution events
    # to the prompt's submitter only); the poll is one stat() when idle. A
    # malformed mirror must not take down the whole snapshot: keep the last
    # in-memory state and let the collector's normal fallback handle the rest.
    try:
        comfy.poll_progress_file()
    except Exception:  # noqa: BLE001 - one bad mirror must not kill the tick
        _log.exception("comfy mirror poll failed")
    return {"progress": comfy.progress_snapshot()}
