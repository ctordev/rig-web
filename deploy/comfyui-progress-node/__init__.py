"""rig-web progress mirror: a ComfyUI custom node.

ComfyUI addresses execution events (progress, executing, executed,
execution_start/success/error/interrupted) to the socket of the client that
submitted the prompt — a passive observer on /ws sees nothing but the
broadcast `status`. rig-web cannot watch the GUI's socket, so this node wraps
`PromptServer.send_sync` and mirrors those events to a small JSON file that
rig-web polls (server/comfy.py: poll_progress_file).

The file carries a RING of the recent events, not just the latest one: a
single-slot file loses events to the next burst. The ring lets the poll drain
everything that arrived since the last tick. Each write is a complete
snapshot ``{"writer", "seq", "events"}`` and is replaced atomically
(mkstemp in the destination directory + os.replace), mode 0600.

The mirror is write-only and best-effort: a failure here never breaks the
daemon. The hot path only appends to the in-memory ring; a daemon writer
thread debounces disk writes, and the original `send_sync` is always called
with its original arguments.

File location: the RIGWEB_COMFY_PROGRESS environment variable, default
/tmp/rigweb-comfy-progress.json — both sides must agree (rig-web reads the
same variable). Ring size: RIGWEB_COMFY_PROGRESS_RING (default 500).

One writer per mirror file: two ComfyUI instances sharing the same
RIGWEB_COMFY_PROGRESS path would overwrite each other's snapshots, and
rig-web resets its reader state on every writer change — the two instances
would keep killing each other's progress and stage tracking. Run one daemon
per mirror path, or give each daemon its own path.

Installed by deploy/deploy.sh into <ComfyUI>/custom_nodes/rigweb_progress/.
Restart comfyui.service after (re)installing.
"""
import json
import math
import os
import sys
import tempfile
import threading
import time
import uuid
from collections import deque

from server import PromptServer

# The loader skips a custom-node module without NODE_CLASS_MAPPINGS or
# comfy_entrypoint ("Skip … due to the lack of …"), and a skipped module is
# never imported — the patch below would never run. An empty V1 mapping is
# accepted (hasattr + not None) and registers no node: this module is a
# pure side-effect patcher, not a node pack.
NODE_CLASS_MAPPINGS: dict = {}
NODE_DISPLAY_NAME_MAPPINGS: dict = {}

MIRROR = os.environ.get("RIGWEB_COMFY_PROGRESS", "/tmp/rigweb-comfy-progress.json")


def _ring_cap() -> int:
    try:
        return max(1, int(os.environ.get("RIGWEB_COMFY_PROGRESS_RING", "500")))
    except (TypeError, ValueError):
        return 500


# the events a run's progress is made of; everything else (binary previews,
# status frames, …) is left alone — rig-web gets `status` from the /ws
# broadcast already. Synced with server/comfy_progress.py (_RUN_EVENTS): rig-web folds
# exactly the types mirrored here — change the two together.
_TYPES = frozenset({
    "execution_start", "executing", "progress", "progress_state", "executed",
    "execution_success", "execution_error", "execution_interrupted",
})
# Synced with server/comfy_progress.py (_TERMINAL).
_TERMINAL = frozenset({
    "execution_success", "execution_error", "execution_interrupted",
})
# Events that carry stage boundaries/active-node information. On overflow an
# ordinary progress frame is dropped before one of these, and a new ordinary
# frame is dropped rather than evicting a terminal event.
_IMPORTANT = _TERMINAL | frozenset({
    "execution_start", "executing", "executed", "progress_state",
})

_RING = deque()
_RING_CAP = _ring_cap()

# writer = "<pid>-<start_epoch>-<token>": one value for this ComfyUI process
# lifetime. The random token is what makes the id unique: pids are reused, and
# a restart within the same second would otherwise produce the very same
# writer — rig-web would read the new process's seq against the old process's
# high-water and silence every fresh event (progress and stages would die).
_STARTED_AT = int(time.time())
_WRITER = f"{os.getpid()}-{_STARTED_AT}-{uuid.uuid4().hex[:8]}"
WRITER = _WRITER  # public alias for diagnostics

_seq = 0
_write_generation = 0
_STATE_LOCK = threading.Lock()
_WRITE_LOCK = threading.RLock()
_WAKE = threading.Condition(_STATE_LOCK)
_dirty = False
_writer_thread = None

# Mirror-write failures: counted and logged throttled (see _note_write_error).
_write_errors = 0
_last_error_log = 0.0
_ERROR_LOG_SEC = 60.0

# Re-importing the module (tests, a reload) must not chain wrappers: the new
# module becomes the only mirror, and the original ComfyUI method is still
# called exactly once.
_previous_send_sync = PromptServer.send_sync
if getattr(_previous_send_sync, "_rigweb_progress_wrapper", False):
    _original_send_sync = getattr(_previous_send_sync,
                                  "_rigweb_original", _previous_send_sync)
else:
    _original_send_sync = _previous_send_sync


def _safe_scalar(value):
    """A small JSON-safe value; never pass through arbitrary payloads."""
    if value is None or isinstance(value, (bool, str)):
        return value
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        return value if math.isfinite(value) else None
    return str(value)[:512]


def _clean_data(data: dict) -> dict:
    """Whitelist the progress fields; drop outputs/tracebacks/inputs.

    Custom nodes can put tokens, file paths and whole images into event
    payloads. The mirror only needs the run id, node id and progress bars.
    """
    out: dict = {}
    for key in ("prompt_id", "node", "value", "max"):
        if key in data:
            out[key] = _safe_scalar(data[key])
    nodes = data.get("nodes")
    if isinstance(nodes, dict):
        clean_nodes = {}
        for node_id, info in nodes.items():
            if not isinstance(info, dict):
                continue
            clean = {}
            for key in ("value", "max", "state"):
                if key in info:
                    clean[key] = _safe_scalar(info[key])
            clean_nodes[str(node_id)] = clean
        if clean_nodes:
            out["nodes"] = clean_nodes
    return out


def _append_ring_locked(event: dict) -> None:
    """Append with terminal/stage protection when the ring is full."""
    typ = event.get("type")
    if len(_RING) < _RING_CAP:
        _RING.append(event)
        return

    def drop_oldest(pred) -> bool:
        for idx, old in enumerate(_RING):
            if pred(old):
                del _RING[idx]
                return True
        return False

    # Prefer dropping ordinary step progress. If the ring is all important
    # events, a new ordinary event is dropped instead of evicting a stage or
    # terminal event.
    if drop_oldest(lambda old: old.get("type") not in _IMPORTANT):
        _RING.append(event)
        return
    if typ not in _IMPORTANT:
        return
    # The new event is important: evict an older non-terminal stage event
    # first; only an all-terminal ring falls back to FIFO.
    if not drop_oldest(lambda old: old.get("type") not in _TERMINAL):
        _RING.popleft()
    _RING.append(event)


def _snapshot_locked() -> dict:
    return {"writer": _WRITER, "seq": _seq, "events": list(_RING)}


def _note_write_error() -> None:
    """Count a mirror-write failure; log it at most every _ERROR_LOG_SEC.

    A silently dead mirror (unwritable /tmp, full disk) would freeze the
    progress tab forever, so the failure must reach the ComfyUI log — but
    this runs inside _write_snapshot's isolation, whose whole point is that
    no failure escapes into ComfyUI, so the diagnostics must not raise
    either.
    """
    global _write_errors, _last_error_log
    try:
        _write_errors += 1
        now = time.time()
        if now - _last_error_log >= _ERROR_LOG_SEC:
            _last_error_log = now
            sys.stderr.write(
                f"rigweb_progress: mirror write failed "
                f"({_write_errors} so far): {MIRROR}\n")
            sys.stderr.flush()
    except Exception:  # noqa: BLE001 - diagnostics must never raise
        pass


def _write_snapshot(snapshot: dict) -> None:
    """Atomic, 0600 mirror write. The caller serializes with _WRITE_LOCK."""
    tmp = None
    fd = None
    with _WRITE_LOCK:
        try:
            directory = os.path.dirname(MIRROR) or "."
            fd, tmp = tempfile.mkstemp(prefix=".rigweb-progress-",
                                       suffix=".tmp", dir=directory)
            os.fchmod(fd, 0o600)
            with os.fdopen(fd, "w", encoding="utf-8") as fh:
                fd = None
                json.dump(snapshot, fh, ensure_ascii=False,
                          separators=(",", ":"))
            os.replace(tmp, MIRROR)
            tmp = None
        except Exception:
            # the mirror must never break the daemon — but a dead mirror
            # must not be silent either: count it and log throttled.
            _note_write_error()
        finally:
            if fd is not None:
                try:
                    os.close(fd)
                except OSError:
                    pass
            if tmp is not None:
                try:
                    os.unlink(tmp)
                except OSError:
                    pass


def _write_snapshot_if_current(snapshot: dict, generation: int) -> None:
    """Write a debounced snapshot unless a synchronous flush superseded it."""
    with _WRITE_LOCK:
        with _WAKE:
            if generation != _write_generation:
                return
        _write_snapshot(snapshot)


def _writer_loop() -> None:
    global _dirty
    while True:
        with _WAKE:
            while not _dirty:
                _WAKE.wait()
            # Debounce a burst into one atomic snapshot; the ring already
            # holds every event, so coalescing writes loses nothing.
            generation = _write_generation
            _WAKE.wait(timeout=0.02)
            if generation != _write_generation:
                # A synchronous flush took over while we debounced.
                continue
            _dirty = False
            snapshot = _snapshot_locked()
        _write_snapshot_if_current(snapshot, generation)


def _ensure_writer_locked() -> None:
    global _writer_thread
    if _writer_thread is not None and _writer_thread.is_alive():
        return
    try:
        _writer_thread = threading.Thread(
            target=_writer_loop, daemon=True, name="rigweb-progress-mirror")
        _writer_thread.start()
    except Exception:
        _writer_thread = None


def _flush_mirror() -> None:
    """Synchronous flush helper for diagnostics/tests (not the hot path).

    Bumping the generation makes any debounced writer that already took a
    snapshot skip its now-stale write, so when this returns the file is the
    latest one and no background write can overwrite it.
    """
    global _dirty, _write_generation
    with _WAKE:
        _write_generation += 1
        _dirty = False
        snapshot = _snapshot_locked()
    _write_snapshot(snapshot)


def _send_sync(self, event, data, *args, **kwargs):
    try:
        if isinstance(event, str) and event in _TYPES and isinstance(data, dict):
            clean = _clean_data(data)
            ts = time.time()
            with _WAKE:
                global _seq, _dirty
                _seq += 1
                _append_ring_locked({
                    "seq": _seq, "type": event, "data": clean, "ts": ts,
                })
                _dirty = True
                _ensure_writer_locked()
                _WAKE.notify()
    except Exception:
        pass  # the mirror must never break the daemon
    # Transparent passthrough: ComfyUI's signature has evolved (sid, …), so
    # forward every extra positional/keyword argument untouched.
    return _original_send_sync(self, event, data, *args, **kwargs)


_send_sync._rigweb_progress_wrapper = True
_send_sync._rigweb_original = _original_send_sync
PromptServer.send_sync = _send_sync