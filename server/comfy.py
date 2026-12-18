"""ComfyUI integration: the image daemon's status, statistics and control.

ComfyUI runs as its own systemd unit (comfyui.service) on its own port; it
fixes its CUDA device at launch and the GUI cannot move it, so switching the
card rewrites the unit's --cuda-device and restarts the unit — the one honest
way to move the daemon. The unit lives on the rig (deployed by hand, not by
rig-web's deploy): every call below degrades to "not installed" instead of
raising, and the UI hides its tab entirely when that is the answer.

The numbers come from the routes documented on docs.comfy.org:

* ``/system_stats`` — OS, RAM, Python/torch versions, the package set
  (frontend, workflow templates, …) and every visible device with its
  total/free VRAM and torch's own allocation;
* ``/queue`` — the live queue; each entry carries the prompt, so the model
  files, sampler knobs and latent size of every running and pending job are
  summarized here (the workflows themselves never leave the rig);
* ``/history`` — the finished runs. History keeps the executor's messages with
  millisecond timestamps, so a run's duration is derived from
  ``execution_start`` → ``execution_success``;
* ``/models``, ``/object_info``, ``/extensions``, ``/embeddings`` — the model
  inventory and the node/extension counts;
* the systemd unit — uptime, restarts, RSS, CPU and threads of the daemon.

The ``/ws`` event bus is NOT the progress source: ComfyUI addresses execution
events (progress, execution_start/success) to the client that submitted the
prompt, so a passive observer sees nothing but the broadcast `status`. The
events come from a file mirror instead — the deploy/comfyui-progress-node
custom node wraps ``PromptServer.send_sync`` and writes each execution event
to a JSON file, which ``poll_progress_file()`` folds into the state below on
every collector tick. The /ws reader stays for the link state and the
broadcast status frames only. The elapsed time of a running prompt is tracked
locally as well — the moment its id first shows up in ``queue_running``.

Structure: this module is the facade and the status poll; the logic lives in
four submodules, re-exported below so ``import comfy`` and every
``comfy.<name>`` consumer keep working:

* ``comfy_unit`` — the systemd unit, the GPU UUID mapping, action/set_devices;
* ``comfy_http`` — the HTTP layer (queue/history/inventory) with its
  stale-while-revalidate caches and the background prompt resolver;
* ``comfy_progress`` — the progress state machine, the mirror-file poll, the
  WS reader (and the lock-order contract);
* ``comfy_stages`` — the stage log, the open intervals and the journal flush.

The facade also owns the single storage of the scalars the tests and smoke
rebind through ``comfy.<name>`` (``UNIT_PATH``, the mirror reader state,
``_LAST_PROMPT``, ``_LAST_MODEL``, the stage journal base,
``_last_stage_flush``): the submodules reach them through the facade at call
time, so a rebinding there stays live everywhere.
"""
import logging
import os
# ``subprocess`` stays on the facade only because the tests patch
# ``comfy.subprocess.run`` (the attribute must exist there); ``threading``
# is used by the background stage flush.
import subprocess  # noqa: F401
import threading
import time
from pathlib import Path

PORT = 8188
UNIT_PATH = Path("/etc/systemd/system/comfyui.service")
BASE = f"http://127.0.0.1:{PORT}"

from comfy_unit import (UNIT, installed, _unit_props, _num, active,  # noqa: E402
                        _uptime_sec, unit_devices, unit_default_device,
                        _GPU_TTL_SEC, _GPU, _gpu_info, _visible_uuids,
                        unit_pinned_hosts, _systemctl, action, set_devices,
                        _backup_unit, _rollback_unit)
from comfy_http import (_NON_MODEL, _MODEL_KEYS, _HISTORY_REFRESH_SEC,  # noqa: E402
                        _INVENTORY_REFRESH_SEC, _KEPT, _lock, _seen,
                        _history, _inventory, _cpu_prev, _refreshing,
                        _QUEUE_RESOLVE_TIMEOUT, _QUEUE_RESOLVE_RETRIES,
                        _QUEUE_RETRY_COOLDOWN_SEC, _NODE_CLASSES_MAX,
                        _http, _gib, _summarize_prompt, _queue_items,
                        _remember, _history_all, _maybe_history,
                        _inventory_all, _maybe_inventory,
                        _NODE_CLASSES, _nodes_lock, _evict_fifo_locked,
                        _put_fifo_locked, _prune_node_classes_locked,
                        _put_node_classes_locked, _put_run_model_locked,
                        _RUN_MODELS_MAX, _RUN_MODELS, _PROMPT_SEEN,
                        _PROMPT_QUEUED, _PROMPT_ATTEMPTS, _PROMPT_RETRY_AFTER,
                        _prompt_queue, _prompt_worker_lock, _prompt_worker,
                        _store_prompt_graph, _history_prompt, _resolve_prompt,
                        _mark_prompt_seen_locked, _start_prompt_worker_locked,
                        _prompt_worker_loop, _ensure_prompt)
from comfy_progress import (_RUN_EVENTS, _TERMINAL, _PROGRESS_STALE_SEC,  # noqa: E402
                            _GAP_LOG_SEC, _PROGRESS, _progress_lock,
                            _progress_task, _mirror_meta_lock,
                            _mirror_save_lock, _ACTIVE_NODE_STATES,
                            _active_progress_node, _progress_state_node,
                            _expire_progress, progress_snapshot, _apply_event,
                            _load_mirror_meta, _restore_mirror_high_water,
                            _persist_mirror_state, _clear_run_progress,
                            _mirror_unreadable, poll_progress_file,
                            _ws_disconnected, progress_loop, start_progress)
from comfy_stages import (_STAGE_LOG, _STAGE_OPEN, _stages_lock,  # noqa: E402
                          _stage_io_lock, _STAGE_WINDOW, _STAGE_FLUSH_SEC,
                          _update_open_model, _backfill_stages,
                          _append_stage_locked, _merge_stages_locked,
                          _merge_stages, _close_stage, _close_all_stages,
                          _note_stage, stage_times, _stage_base_from_rows,
                          _maybe_flush_stages, flush_stages,
                          reset_stage_times)

_log = logging.getLogger("rig-web.comfy")

# The live values of _progress_task (comfy_progress) and _prompt_worker
# (comfy_http) are owned by their modules; the re-exports above keep the
# facade namespace drop-in compatible.

# None until the first poll observes the queue — after a rig-web restart
# the previous run state is unknown, and the drain edge in status() fires
# only on an observed running -> empty transition. The unobserved first
# edge is harmless: the history cache is cold at startup (ts=0), so the
# first poll refreshes the history immediately anyway.
_last_running: int | None = None

# throttled stamp of the «daemon device not matched to a host GPU»
# warning (name formats of nvidia-smi and /system_stats may differ).
_unmatched_log_at = 0.0

# the stage flush persists to the journal under _stage_io_lock, which the
# 2 Hz mirror poll may hold (busy_timeout up to ~5 s): status() must not
# wait for it. The flush goes to a thread; concurrent polls coalesce into
# one pending flush — the merge is idempotent, a coalesced duplicate
# loses nothing (the next poll or the 30 s schedule picks the log up).
_stage_flush_lock = threading.Lock()
_stage_flush_pending = False

# ---- progress mirror file ----------------------------------------------------
# Written by the deploy/comfyui-progress-node custom node (ComfyUI sends
# execution events to the prompt's submitter only — see the module docstring).
# Each mirror write is {"writer", "seq", "events": [...]}; writer identifies
# the ComfyUI process lifetime, and seq is its per-process high-water mark.
# Both are persisted in the journal, so a rig-web restart does not replay
# the ring into the stage aggregates.
# The reader itself (comfy_progress.poll_progress_file) and its locks live
# there; the scalars below stay here because the tests and smoke rebind them
# through ``comfy.<name>`` — the facade is their single storage.
_PROGRESS_FILE = os.environ.get("RIGWEB_COMFY_PROGRESS",
                                "/tmp/rigweb-comfy-progress.json")
_mirror_mtime_ns = 0
_mirror_seq = 0
_mirror_writer: str | None = None
_mirror_meta_loaded = False
_mirror_present = False
_mirror_saved: tuple[str | None, int] | None = None
_mirror_saved_path: str | None = None
_mirror_persisted: tuple[str | None, int] | None = None
_gap_log_at = 0.0  # the throttle stamp of the seq-gap warning (comfy_progress)

# the last prompt id seen in any run event: terminal events without one close
# the interval of the run they belong to
_LAST_PROMPT: str | None = None

# the primary model file of the run rig-web saw last: the stage window
# focuses on it, and it survives in process memory so a ComfyUI history
# reset (the daemon's own restart empties /history) does not blank the
# window between runs
_LAST_MODEL: "str | None" = None

# journal-backed base: the per-stage sample window loaded at startup and
# rewritten by flush_stages(), so the estimates survive a rig-web restart.
# The average each stage quotes is a rolling window over the last
# _STAGE_WINDOW runs, not the whole lifetime — a stale contaminated mean
# (an early mis-timed KSampler, say) washes out as fresh runs append.
_STAGE_BASE: dict = {}   # (model, stage) → {"n", "samples", "last", "first"}
_STAGE_LOADED = False
_STAGE_SAVED: list = []
_LAST_MODEL_SAVED: "str | None" = None  # what the journal already carries

# the flush timer (comfy_stages._maybe_flush_stages reads/writes it through
# the facade): starts at import, see the note there.
_last_stage_flush = time.time()


def _queue_row(job: dict, status: str) -> dict:
    """One row of the «Runs» table for a queued job: a running row carries
    the elapsed-time anchor (``started_at``), a pending row has none yet;
    every other field is identical."""
    return {
        "id": job["id"],
        "at": job.get("started_at") if status == "running" else None,
        "ms": None,
        "sec_per_step": None,
        "status": status,
        "error": "",
        "model": job["primary"],
        "loras": job["loras"],
        "files": job["files"],
        "steps": job["steps"],
        "size": ([job["width"], job["height"]]
                 if job["width"] and job["height"] else None),
        "cached": 0,
        "outputs": 0,
    }


def _flush_stages_work() -> None:
    global _stage_flush_pending
    try:
        flush_stages()
    except Exception:  # noqa: BLE001 - the journal is best-effort telemetry
        _log.exception("comfy: background stage flush failed")
    finally:
        with _stage_flush_lock:
            _stage_flush_pending = False


def _flush_stages_later() -> None:
    """Hand the stage flush to a background thread: status() returns the
    merged in-memory state without paying the journal I/O."""
    global _stage_flush_pending
    # An empty log with the journal base already loaded is a no-op flush:
    # do not create a thread for it on every tab poll. An unloaded base
    # must still load — the first poll after a restart fills stage_times
    # from the journal.
    with _stages_lock:
        if not _STAGE_LOG and _STAGE_LOADED:
            return
    with _stage_flush_lock:
        if _stage_flush_pending:
            return
        _stage_flush_pending = True
    try:
        threading.Thread(target=_flush_stages_work, daemon=True,
                         name="rig-web-comfy-stageflush").start()
    except Exception:  # noqa: BLE001 - thread exhaustion: retry next poll
        with _stage_flush_lock:
            _stage_flush_pending = False


# -------------------------------------------------------------------- status

def _not_installed() -> dict:
    return {
        "installed": False, "active": False, "state": "", "sub_state": "",
        "devices_cfg": [], "default_device": None, "devices": [],
        "queue_running": 0, "queue_pending": 0, "queue_remaining": None,
        "running": [], "pending": [], "runs": [],
        "history": {"total": 0, "ok": 0, "err": 0, "avg_ms": None,
                    "sec_per_step": None, "last_ms": None, "last_at": None,
                    "cached_avg": None},
        "inventory": {"folders": [], "files": 0, "nodes": None,
                      "extensions": None, "embeddings": None},
        "progress": {"state": "idle", "prompt_id": None, "node": None,
                     "value": 0, "max": 0, "pct": None, "updated": 0.0,
                     "status_updated": 0.0, "link": "down",
                     "node_class": None},
        "stage_times": [],
        "current_model": None,
        "packages": [], "argv": [],
        "port": PORT,
    }


def status() -> dict:
    """One poll for the tab: the unit, the daemon's own statistics, the queue
    and the recently finished runs."""
    global _last_running, _unmatched_log_at
    if not installed():
        return _not_installed()

    now = time.time()
    props = _unit_props()
    # `ActiveState` comes from the same `systemctl show`; calling active()
    # on an empty value would run the whole subprocess a second time.
    state = props.get("ActiveState") or ("inactive" if props else "unknown")
    is_active = state == "active"

    stats = _http("/system_stats") if is_active else None
    queue = _http("/queue") if is_active else None
    # Valid JSON of an unexpected shape (a list, a string, a nested value
    # of the wrong type) must degrade the payload, not turn the tab's poll
    # into a 500.
    if not isinstance(stats, dict):
        stats = {}
    if not isinstance(queue, dict):
        queue = None
    system = stats.get("system")
    if not isinstance(system, dict):
        system = {}

    dev_hosts, dev_default = unit_pinned_hosts()
    # unpinned («all») daemon: its cuda:i indices follow torch's own
    # enumeration order, so match each card to the host index — by UUID when
    # /system_stats carries one (nvidia-smi always does; exact, independent
    # of name formats), by model name otherwise (the same model twice would
    # be ambiguous — rare enough to accept). Name formats differ between the
    # two sources (prefixes, truncations), so a device that matches nothing
    # is logged throttled instead of failing silently: the UI would fall
    # back to the daemon index without any sign. When pinned, the UI's cfg
    # mapping is exact by construction and stays used.
    gpu_info = _gpu_info() if not dev_hosts else {}
    devices = []
    unmatched: list[str] = []
    raw_devices = stats.get("devices")
    if not isinstance(raw_devices, list):
        raw_devices = []
    for d in raw_devices:
        if not isinstance(d, dict):
            continue
        name = str(d.get("name") or "")
        host_idx = None
        if gpu_info:
            uuid = str(d.get("uuid") or d.get("gpu_uuid") or "")
            if uuid:
                host_idx = next((h for h, v in gpu_info.items()
                                 if v["uuid"] == uuid), None)
            if host_idx is None:
                # Both directions of the substring: the two sources spell
                # the model differently («NVIDIA GeForce RTX 3090» from
                # nvidia-smi vs the daemon's «GeForce RTX 3090»), and a
                # one-direction check would send the card to the unmatched
                # fallback although the two names do agree.
                host_idx = next((h for h, v in gpu_info.items()
                                 if v["name"] and name
                                 and (v["name"] in name or name in v["name"])),
                                None)
            if host_idx is None:
                unmatched.append(name or f"index {d.get('index')}")
        devices.append({
            "name": name,
            "type": str(d.get("type") or ""),
            "index": d.get("index"),
            "host_idx": host_idx,
            "vram_total_gib": _gib(d.get("vram_total")),
            "vram_free_gib": _gib(d.get("vram_free")),
            "torch_total_gib": _gib(d.get("torch_vram_total")),
            "torch_free_gib": _gib(d.get("torch_vram_free")),
        })
    if unmatched and now - _unmatched_log_at >= _GAP_LOG_SEC:
        # make the silent fallback visible in the journal — the UI shows
        # the daemon indices for these cards until the name formats agree.
        _unmatched_log_at = now
        _log.warning(
            "comfy: %d daemon device(s) not matched to host GPUs (%s): the "
            "VRAM/temperature charts fall back to the daemon indices",
            len(unmatched), ", ".join(unmatched[:4]))

    running, pending = _queue_items(queue)
    _remember(running)
    # The queue just drained: a run finished, so make the history refresh
    # immediate instead of waiting out the interval. The read-modify-write of
    # _last_running goes under _lock: two concurrent status polls could
    # interleave and miss the drain edge, leaving the history stale a whole
    # refresh interval after the run ended.
    with _lock:
        was_running = _last_running
        _last_running = len(running)
        if was_running and not running:
            _history["ts"] = 0.0
    _maybe_history(now)
    _maybe_inventory(now)

    # cpu: systemd exposes a cumulative counter; the poll computes a rate
    cpu_ns = _num(props.get("CPUUsageNSec"))
    cpu_pct = None
    with _lock:
        prev_ts, prev_ns = _cpu_prev["ts"], _cpu_prev["ns"]
        if cpu_ns is not None and prev_ts and cpu_ns >= prev_ns:
            dt = now - prev_ts
            if dt > 0.2:
                cpu_pct = round((cpu_ns - prev_ns) / 1e9 / dt * 100.0, 1)
        if cpu_ns is not None:
            _cpu_prev.update({"ts": now, "ns": cpu_ns})
        history = dict(_history)
        inventory = dict(_inventory)
        seen = dict(_seen)

    # node → class maps and models for the in-flight jobs: the progress
    # stage resolves the current node and its model through them
    # (progress_snapshot); the maps stay server-side, the jobs themselves go
    # to the UI without them
    global _LAST_MODEL
    keep = set()
    for job in running + pending:
        classes = job.pop("classes", None)
        with _nodes_lock:
            if classes:
                _put_node_classes_locked(job["id"], classes, keep=keep)
            _put_run_model_locked(job["id"], job.get("primary") or "—",
                                  keep=keep)
        _update_open_model(job["id"], job.get("primary") or "—")
        keep.add(job["id"])
    if running and running[0].get("primary"):
        _LAST_MODEL = running[0]["primary"]
    with _progress_lock:
        pid = _PROGRESS.get("prompt_id")
    with _nodes_lock:
        for old in [p for p in _NODE_CLASSES if p not in keep and p != pid]:
            del _NODE_CLASSES[old]
        for old in [p for p in _RUN_MODELS if p not in keep and p != pid]:
            del _RUN_MODELS[old]

    for job in running:
        started = seen.get(job["id"])
        job["started_at"] = started
        job["elapsed_sec"] = round(now - started) if started else None

    # history plus the runs still in flight: the table always shows the queue
    merged = list(history["items"])
    for job in running:
        merged.insert(0, _queue_row(job, "running"))
    for job in pending:
        merged.insert(0, _queue_row(job, "pending"))
    merged.sort(key=lambda r: (r["status"] == "pending", -(r.get("at") or 0)))
    merged = merged[:25]

    packages = system.get("comfy_package_versions")
    if not isinstance(packages, list):
        packages = []
    packages = [p for p in packages if isinstance(p, dict)]
    argv = system.get("argv")
    if not isinstance(argv, list):
        argv = []
    frontend = next((p for p in packages if "frontend" in str(p.get("name"))), {})
    templates = next((p for p in packages if "templates" in str(p.get("name"))), {})

    remaining = None
    if is_active:
        prompt = _http("/prompt")
        if isinstance(prompt, dict):
            exec_info = prompt.get("exec_info")
            if isinstance(exec_info, dict):
                remaining = exec_info.get("queue_remaining")

    up = _uptime_sec(props.get("ExecMainStartTimestampMonotonic"))
    rss = _num(props.get("MemoryCurrent"))
    # persist the stage log in the background — a busy journal must not
    # stall the tab's status poll; the response below carries the merged
    # in-memory state either way.
    _flush_stages_later()
    return {
        "installed": True,
        "active": is_active,
        "state": state,
        "sub_state": props.get("SubState") or "",
        "since": (now - up) if up is not None else None,
        "uptime_sec": round(up) if up is not None else None,
        "restarts": int(_num(props.get("NRestarts")) or 0),
        "pid": int(_num(props.get("MainPID")) or 0) or None,
        "rss_mib": round(rss / 2**20, 1) if rss else None,
        "cpu_pct": cpu_pct,
        "threads": int(_num(props.get("TasksCurrent")) or 0) or None,
        "unit_result": props.get("Result") or "",
        "devices_cfg": dev_hosts,
        "default_device": dev_default,
        "version": system.get("comfyui_version") or "",
        "python": system.get("python_version") or "",
        "torch": system.get("pytorch_version") or "",
        "os": system.get("os") or "",
        "embedded_python": system.get("embedded_python"),
        "deploy_environment": system.get("deploy_environment") or "",
        "argv": argv,
        "frontend": {"installed": frontend.get("installed") or "",
                     "required": frontend.get("required")
                     or system.get("required_frontend_version") or ""},
        "templates": {"installed": templates.get("installed")
                      or system.get("installed_templates_version") or "",
                      "required": templates.get("required")
                      or system.get("required_templates_version") or ""},
        "packages": packages,
        "ram_total_gib": _gib(system.get("ram_total")),
        "ram_free_gib": _gib(system.get("ram_free")),
        "devices": devices,
        "queue_running": len(running),
        "queue_pending": len(pending),
        "queue_remaining": remaining,
        "running": running,
        "pending": pending,
        "runs": merged,
        "history": {k: history.get(k) for k in
                    ("total", "ok", "err", "avg_ms", "sec_per_step", "last_ms",
                     "last_at", "cached_avg")},
        "inventory": {k: inventory.get(k) for k in
                      ("folders", "files", "nodes", "extensions", "embeddings")},
        "progress": progress_snapshot(),
        "stage_times": stage_times(),
        # the model the stage window focuses on (see _LAST_MODEL)
        "current_model": _LAST_MODEL,
        "port": PORT,
    }
