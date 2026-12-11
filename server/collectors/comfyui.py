"""ComfyUI run progress on the SSE snapshot.

The progress itself lives in comfy.py's WS reader (step events from
ComfyUI); this collector only reads that in-memory state, so the 2 Hz tick
gains a `comfy` block without a single extra I/O call. The frontend's
ComfyUI tab drives its progress bar and progress chart from the snapshot —
the same 0.5 s cadence as every other chart — instead of a slow status poll.
"""
import comfy


def collect() -> dict:
    return {"comfy": {"progress": comfy.progress_snapshot()}}
