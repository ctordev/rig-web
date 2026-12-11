"""ComfyUI run progress on the SSE snapshot.

The progress itself lives in comfy.py's WS reader (step events from
ComfyUI); this collector only reads that in-memory state, so the 2 Hz tick
gains a `comfy` block without a single extra I/O call. The frontend's
ComfyUI tab drives its progress bar and progress chart from the snapshot —
the same 0.5 s cadence as every other chart — instead of a slow status poll.

Contract: like every collector, collect() returns a FLAT block and the
registry's extractor wraps it (see collectors._comfy). Returning the
already-wrapped shape here once made every tick fall back to the idle
placeholder — the KeyError was invisible because the fallback looks exactly
like a real idle state.
"""
import comfy


def collect() -> dict:
    return {"progress": comfy.progress_snapshot()}
