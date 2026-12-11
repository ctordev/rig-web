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
"""
import asyncio
import collections
import json
import logging
import os
import re
import subprocess
import threading
import time
import urllib.request
from pathlib import Path

PORT = 8188
UNIT = "comfyui"
UNIT_PATH = Path("/etc/systemd/system/comfyui.service")
BASE = f"http://127.0.0.1:{PORT}"

# folder_paths registers non-model trees too; they must not show up in the
# inventory as "models" (custom_nodes would dwarf everything else)
_NON_MODEL = {"custom_nodes", "datasets", "configs", "classifiers"}

# input keys that name a model file inside a prompt's nodes
_MODEL_KEYS = ("ckpt_name", "unet_name", "clip_name", "vae_name", "lora_name",
               "control_net_name", "style_model_name", "clip_vision_name",
               "audio_encoder_name", "upscale_model_name")

_HISTORY_REFRESH_SEC = 30.0
_INVENTORY_REFRESH_SEC = 300.0
_KEPT = 500

_lock = threading.Lock()
_seen: dict[str, float] = {}       # prompt_id -> when it first appeared running
_meta: dict[str, dict] = {}        # prompt_id -> summary parsed from /queue
_history: dict = {"ts": 0.0, "items": [], "total": 0, "ok": 0, "err": 0,
                  "avg_ms": None, "sec_per_step": None, "last_ms": None,
                  "last_at": None, "cached_avg": None}
_inventory: dict = {"ts": 0.0, "folders": [], "files": 0, "nodes": None,
                    "extensions": None, "embeddings": None}
_cpu_prev = {"ts": 0.0, "ns": 0}
_refreshing = {"history": False, "inventory": False}
_last_running = 0


# --------------------------------------------------------------------- unit

def installed() -> bool:
    return UNIT_PATH.is_file()


def _unit_props() -> dict[str, str]:
    """systemctl show as a dict; {} when the unit cannot be queried."""
    props = ("ActiveState", "SubState", "Result", "NRestarts", "MainPID",
             "MemoryCurrent", "CPUUsageNSec", "TasksCurrent",
             "ExecMainStartTimestampMonotonic")
    try:
        r = subprocess.run(["systemctl", "show", UNIT,
                            *[f"--property={p}" for p in props]],
                           capture_output=True, text=True, timeout=5)
    except (OSError, subprocess.TimeoutExpired):
        return {}
    out: dict[str, str] = {}
    for line in (r.stdout or "").splitlines():
        key, _, value = line.partition("=")
        if key:
            out[key] = value
    return out


def _num(value: str | None) -> float | None:
    try:
        return float(value)  # type: ignore[arg-type]
    except (TypeError, ValueError):
        return None


def active() -> bool:
    return _unit_props().get("ActiveState") == "active"


def _uptime_sec(mono_us: str | None) -> float | None:
    """Seconds since the unit entered its active state."""
    mono = _num(mono_us)
    if not mono:
        return None
    try:
        with open("/proc/uptime", "r", encoding="ascii") as fh:
            boot = float(fh.read().split()[0])
    except (OSError, ValueError, IndexError):
        return None
    return max(0.0, boot - mono / 1_000_000)


def unit_devices() -> list[int]:
    """The --cuda-device list the unit launches with ([] when not named or
    «all»: every visible card). ComfyUI accepts a comma-separated list —
    one instance then spreads a pipeline's parts across those cards (the
    node widgets offer gpu:0/gpu:1); parallel QUEUES still need instances."""
    try:
        text = UNIT_PATH.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return []
    m = re.search(r"--cuda-device[ =]([\d,]+)", text)
    if not m:
        return []
    return [int(x) for x in m.group(1).split(",") if x.strip().isdigit()]


def unit_default_device() -> int | None:
    """The --default-device the unit names (None when it does not)."""
    try:
        text = UNIT_PATH.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return None
    m = re.search(r"--default-device[ =](\d+)", text)
    return int(m.group(1)) if m else None


# --------------------------------------------------------------------- http

def _http(path: str, timeout: float = 3.0):
    try:
        with urllib.request.urlopen(f"{BASE}{path}", timeout=timeout) as r:
            return json.loads(r.read().decode())
    except Exception:  # noqa: BLE001 - absent daemon: no metrics, not an error
        return None


def _gib(value) -> float | None:
    try:
        return round(float(value) / 2**30, 1)
    except (TypeError, ValueError):
        return None


# ------------------------------------------------------------------ prompts

def _summarize_prompt(prompt: dict) -> dict:
    """What is worth showing about one queued prompt: its model files, the
    sampler knobs and the latent size. The full workflow stays on the rig."""
    files: list[str] = []
    loras: list[str] = []
    primary = None
    steps = cfg = sampler = seed = width = height = None
    for node in (prompt or {}).values():
        if not isinstance(node, dict):
            continue
        inp = node.get("inputs") or {}
        for key in _MODEL_KEYS:
            val = inp.get(key)
            if not isinstance(val, str) or not val or val in files:
                continue
            files.append(val)
            if key in ("ckpt_name", "unet_name") and primary is None:
                primary = val
            elif key == "lora_name":
                loras.append(val)
        if steps is None and isinstance(inp.get("steps"), (int, float)):
            steps = int(inp["steps"])
        if cfg is None and isinstance(inp.get("cfg"), (int, float)):
            cfg = round(float(inp["cfg"]), 2)
        if sampler is None and isinstance(inp.get("sampler_name"), str):
            sampler = inp["sampler_name"]
        if seed is None and isinstance(inp.get("seed"), (int, float)):
            seed = int(inp["seed"])
        if width is None and isinstance(inp.get("width"), (int, float)):
            width = int(inp["width"])
        if height is None and isinstance(inp.get("height"), (int, float)):
            height = int(inp["height"])
    return {
        "files": files,
        "primary": primary or (files[0] if files else ""),
        "loras": loras,
        "nodes": len(prompt or {}),
        "steps": steps,
        "cfg": cfg,
        "sampler": sampler,
        "seed": seed,
        "width": width,
        "height": height,
        # node id → class_type: the progress stage reads the current node
        # through this map (status() caches it per prompt id)
        "classes": {
            k: str((node.get("class_type") or ""))
            for k, node in (prompt or {}).items() if isinstance(node, dict)
        },
    }


def _queue_items(queue: dict | None) -> tuple[list[dict], list[dict]]:
    """Running and pending queue entries as summaries."""
    running: list[dict] = []
    pending: list[dict] = []
    for key, bucket in (("running", running), ("pending", pending)):
        for item in (queue or {}).get(f"queue_{key}") or []:
            try:
                number, pid, prompt = item[0], str(item[1]), item[2]
            except (TypeError, IndexError, KeyError):
                continue
            meta = _summarize_prompt(prompt if isinstance(prompt, dict) else {})
            meta.update({"id": pid, "number": number})
            bucket.append(meta)
    return running, pending


def _remember(items: list[dict]) -> None:
    """Keep queue summaries (a finished run's history entry names the same
    files) and cap both maps."""
    now = time.time()
    with _lock:
        for it in items:
            _meta[it["id"]] = it
            _seen.setdefault(it["id"], now)
        while len(_meta) > _KEPT:
            _meta.pop(next(iter(_meta)), None)
        while len(_seen) > _KEPT:
            _seen.pop(next(iter(_seen)), None)


# ------------------------------------------------------------------- history

def _history_all() -> dict:
    """Fetch and summarize /history (the daemon's in-memory run journal)."""
    data = _http("/history?max_items=200", timeout=20.0)
    if not isinstance(data, dict):
        return {}
    items: list[dict] = []
    ok = err = 0
    durations: list[float] = []
    per_step: list[float] = []
    cached: list[int] = []
    last_at = last_ms = None
    for pid, entry in data.items():
        if not isinstance(entry, dict):
            continue
        prompt = entry.get("prompt") or []
        prompt_dict = prompt[2] if len(prompt) > 2 and isinstance(prompt[2], dict) else {}
        meta = _summarize_prompt(prompt_dict)
        status = entry.get("status") or {}
        start_ms = end_ms = None
        cached_nodes = 0
        error = ""
        for msg in status.get("messages") or []:
            try:
                event, payload = msg[0], (msg[1] or {})
            except (TypeError, IndexError):
                continue
            ts = payload.get("timestamp")
            if event == "execution_start":
                start_ms = ts or start_ms
            elif event == "execution_cached":
                cached_nodes = len(payload.get("nodes") or [])
            elif event in ("execution_success", "execution_error", "execution_interrupted"):
                end_ms = ts or end_ms
            if event == "execution_error":
                error = str(payload.get("exception_message")
                            or payload.get("exception_type") or "")
        status_str = status.get("status_str") or ("success" if status.get("completed") else "error")
        if status_str == "success":
            ok += 1
        else:
            err += 1
        dur = None
        sec_per_step = None
        if start_ms and end_ms and end_ms >= start_ms:
            dur = end_ms - start_ms
            durations.append(dur)
            last_ms = dur
            if meta["steps"]:
                sec_per_step = dur / 1000.0 / meta["steps"]
                per_step.append(sec_per_step)
        cached.append(cached_nodes)
        outputs = entry.get("outputs") or {}
        out_count = 0
        for out in outputs.values():
            if isinstance(out, dict):
                for val in out.values():
                    if isinstance(val, list):
                        out_count += len(val)
        at = (end_ms or start_ms or 0) / 1000.0
        if at:
            last_at = at
        items.append({
            "id": pid,
            "at": at or None,
            "ms": dur,
            "sec_per_step": round(sec_per_step, 2) if sec_per_step else None,
            "status": status_str,
            "error": error[:200],
            "model": meta["primary"],
            "loras": meta["loras"],
            "files": meta["files"],
            "steps": meta["steps"],
            "size": [meta["width"], meta["height"]]
            if meta["width"] and meta["height"] else None,
            "cached": cached_nodes,
            "outputs": out_count,
        })
    items.sort(key=lambda r: r["at"] or 0, reverse=True)
    return {
        "ts": time.time(),
        "items": items,
        "total": len(items),
        "ok": ok,
        "err": err,
        "avg_ms": round(sum(durations) / len(durations)) if durations else None,
        "sec_per_step": round(sum(per_step) / len(per_step), 2) if per_step else None,
        "last_ms": last_ms,
        "last_at": last_at,
        "cached_avg": round(sum(cached) / len(cached), 1) if cached else None,
    }


def _maybe_history(now: float) -> None:
    """Stale-while-revalidate: a poll never waits on the heavy /history."""
    with _lock:
        stale = now - _history["ts"] > _HISTORY_REFRESH_SEC
        if not stale or _refreshing["history"]:
            return
        _refreshing["history"] = True

    def work() -> None:
        try:
            fresh = _history_all()
            if fresh:
                with _lock:
                    _history.update(fresh)
        finally:
            with _lock:
                _refreshing["history"] = False

    threading.Thread(target=work, daemon=True, name="rig-web-comfy-history").start()


# ----------------------------------------------------------------- inventory

def _inventory_all() -> dict:
    folders: list[dict] = []
    total = 0
    types = _http("/models", timeout=5.0)
    for key in types if isinstance(types, list) else []:
        if key in _NON_MODEL:
            continue
        files = _http(f"/models/{key}", timeout=5.0)
        if not isinstance(files, list) or not files:
            continue
        folders.append({"key": key, "files": len(files)})
        total += len(files)
    folders.sort(key=lambda f: (-f["files"], f["key"]))
    nodes = _http("/object_info", timeout=30.0)
    ext = _http("/extensions", timeout=5.0)
    emb = _http("/embeddings", timeout=5.0)
    return {
        "ts": time.time(),
        "folders": folders,
        "files": total,
        "nodes": len(nodes) if isinstance(nodes, dict) else None,
        "extensions": len(ext) if isinstance(ext, list) else None,
        "embeddings": len(emb) if isinstance(emb, list) else None,
    }


def _maybe_inventory(now: float) -> None:
    with _lock:
        stale = now - _inventory["ts"] > _INVENTORY_REFRESH_SEC
        if not stale or _refreshing["inventory"]:
            return
        _refreshing["inventory"] = True

    def work() -> None:
        try:
            fresh = _inventory_all()
            with _lock:
                _inventory.update(fresh)
        finally:
            with _lock:
                _refreshing["inventory"] = False

    threading.Thread(target=work, daemon=True, name="rig-web-comfy-inventory").start()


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
                     "link": "down", "node_class": None},
        "stage_times": [],
        "current_model": None,
        "packages": [], "argv": [],
        "port": PORT,
    }


def status() -> dict:
    """One poll for the tab: the unit, the daemon's own statistics, the queue
    and the recently finished runs."""
    global _last_running
    if not installed():
        return _not_installed()

    now = time.time()
    props = _unit_props()
    state = props.get("ActiveState") or ("active" if active() else "inactive")
    is_active = state == "active"

    stats = _http("/system_stats") if is_active else None
    queue = _http("/queue") if is_active else None
    system = (stats or {}).get("system") or {}

    devices = []
    for d in (stats or {}).get("devices") or []:
        devices.append({
            "name": str(d.get("name") or ""),
            "type": str(d.get("type") or ""),
            "index": d.get("index"),
            "vram_total_gib": _gib(d.get("vram_total")),
            "vram_free_gib": _gib(d.get("vram_free")),
            "torch_total_gib": _gib(d.get("torch_vram_total")),
            "torch_free_gib": _gib(d.get("torch_vram_free")),
        })

    running, pending = _queue_items(queue)
    _remember(running + pending)
    # the queue just drained: a run finished, so make the history refresh
    # immediate instead of waiting out the interval
    if _last_running and not running:
        with _lock:
            _history["ts"] = 0.0
    _last_running = len(running)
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
                _NODE_CLASSES[job["id"]] = classes
            _RUN_MODELS[job["id"]] = job.get("primary") or "—"
        keep.add(job["id"])
    if running and running[0].get("primary"):
        _LAST_MODEL = running[0]["primary"]
    with _nodes_lock:
        pid = _PROGRESS.get("prompt_id")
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
        merged.insert(0, {
            "id": job["id"], "at": job.get("started_at"), "ms": None,
            "sec_per_step": None, "status": "running", "error": "", "model": job["primary"],
            "loras": job["loras"], "files": job["files"], "steps": job["steps"],
            "size": [job["width"], job["height"]] if job["width"] and job["height"] else None,
            "cached": 0, "outputs": 0,
        })
    for job in pending:
        merged.insert(0, {
            "id": job["id"], "at": None, "ms": None,
            "sec_per_step": None, "status": "pending", "error": "", "model": job["primary"],
            "loras": job["loras"], "files": job["files"], "steps": job["steps"],
            "size": [job["width"], job["height"]] if job["width"] and job["height"] else None,
            "cached": 0, "outputs": 0,
        })
    merged.sort(key=lambda r: (r["status"] == "pending", -(r.get("at") or 0)))
    merged = merged[:25]

    packages = system.get("comfy_package_versions") or []
    frontend = next((p for p in packages if "frontend" in str(p.get("name"))), {})
    templates = next((p for p in packages if "templates" in str(p.get("name"))), {})

    remaining = None
    if is_active:
        prompt = _http("/prompt")
        if isinstance(prompt, dict):
            remaining = (prompt.get("exec_info") or {}).get("queue_remaining")

    up = _uptime_sec(props.get("ExecMainStartTimestampMonotonic"))
    rss = _num(props.get("MemoryCurrent"))
    flush_stages()   # persist the stage log before the UI reads it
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
        "devices_cfg": unit_devices(),
        "default_device": unit_default_device(),
        "version": system.get("comfyui_version") or "",
        "python": system.get("python_version") or "",
        "torch": system.get("pytorch_version") or "",
        "os": system.get("os") or "",
        "embedded_python": system.get("embedded_python"),
        "deploy_environment": system.get("deploy_environment") or "",
        "argv": system.get("argv") or [],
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


# ------------------------------------------------------------------ control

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
                   "link": "down"}
_progress_lock = threading.Lock()
_progress_task: "asyncio.Task | None" = None
# the last prompt id seen in any event: terminal events without one close
# the interval of the run they belong to
_LAST_PROMPT: str | None = None


_log = logging.getLogger("rig-web.comfy")


def _progress_snapshot() -> dict:
    with _progress_lock:
        return dict(_PROGRESS)


def progress_snapshot() -> dict:
    """The run-progress block for the SSE snapshot (see collectors.comfyui).
    Pure in-memory read: the mirror poll and the /ws reader keep it current,
    so the 2 Hz tick pays nothing for it. Carries the class of the node the
    run is on (node_class), so the UI can name the stage (model load,
    sampling, …) instead of a bare node id."""
    with _progress_lock:
        snap = dict(_PROGRESS)
    cls = None
    pid = snap.get("prompt_id")
    if pid and snap.get("node"):
        with _nodes_lock:
            m = _NODE_CLASSES.get(pid)
            cls = m.get(snap["node"]) if m else None
    snap["node_class"] = cls
    return snap


def _apply_event(msg: dict) -> None:
    """Fold one ComfyUI WebSocket message into the progress state, and move
    the run's stage interval with it. Every event of a batch drain is folded
    with its own timestamp: a batch that hides two class transitions (a
    loader finishing between two poll ticks) logs both stages with their
    real durations — the old «only the last event» rule dropped every stage
    that fitted inside one tick, and the table fell far short of the run's
    wall time."""
    global _LAST_PROMPT
    typ = msg.get("type")
    data = msg.get("data") or {}
    now = time.time()
    with _progress_lock:
        _PROGRESS["updated"] = now
        if data.get("prompt_id"):
            _LAST_PROMPT = data["prompt_id"]
        if typ == "execution_start":
            _PROGRESS.update(state="running", prompt_id=data.get("prompt_id"),
                             node=None, value=0, max=0, pct=None, updated=now)
        elif typ == "executing" and data.get("node") is not None:
            _PROGRESS.update(state="running", node=str(data.get("node")),
                             prompt_id=data.get("prompt_id") or _PROGRESS["prompt_id"],
                             updated=now)
        elif typ == "progress":
            try:
                value = int(data.get("value") or 0)
                mx = int(data.get("max") or 0)
            except (TypeError, ValueError):
                return
            _PROGRESS.update(
                state="running", value=value, max=mx,
                pct=round(value * 100 / mx) if mx > 0 else None,
                node=(str(data.get("node")) if data.get("node") is not None
                      else _PROGRESS["node"]),
                prompt_id=data.get("prompt_id") or _PROGRESS["prompt_id"],
                updated=now)
        elif typ == "progress_state":
            # ComfyUI 0.48 replaced the per-step `progress` event with one
            # combined message: every active node's value/max in a dict. The
            # bar shows the sum across nodes (a workflow with two samplers
            # reads as one pipeline); an empty dict is a stall, not a reset.
            nodes = data.get("nodes")
            if not isinstance(nodes, dict) or not nodes:
                return
            try:
                value = sum(int((n or {}).get("value") or 0)
                            for n in nodes.values())
                mx = sum(int((n or {}).get("max") or 0)
                         for n in nodes.values())
            except (TypeError, ValueError, AttributeError):
                return
            _PROGRESS.update(
                state="running", value=value, max=mx,
                pct=round(value * 100 / mx) if mx > 0 else None,
                prompt_id=data.get("prompt_id") or _PROGRESS["prompt_id"],
                updated=now)
        elif typ == "executed":
            # the last nodes are writing files: the steps are done
            _PROGRESS.update(state="running", pct=100, updated=now)
        elif typ == "execution_success":
            _PROGRESS.update(state="idle", prompt_id=None, node=None, value=0,
                             max=0, pct=None, updated=now)
        elif typ == "execution_error":
            _PROGRESS.update(state="error", node=None, pct=None, updated=now)
        elif typ == "execution_interrupted":
            _PROGRESS.update(state="interrupted", node=None, pct=None,
                             updated=now)

    # stage timings: a terminal event closes the run's last interval, any
    # other event re-checks the class of the node the run moved to; the
    # interval bounds are the events' own timestamps, not the poll's clock
    ts = msg.get("ts")
    ts = ts if isinstance(ts, (int, float)) else time.time()
    if typ in _TERMINAL:
        _close_stage(data.get("prompt_id") or _LAST_PROMPT, ts)
    else:
        _note_stage(ts)


# ---- progress mirror file ----------------------------------------------------
# Written by the deploy/comfyui-progress-node custom node (ComfyUI sends
# execution events to the prompt's submitter only — see the module docstring).
# Each mirror write is {"seq", "type", "data", "ts"}; seq guards against
# re-folding a file the mtime check lets through twice.
_PROGRESS_FILE = os.environ.get("RIGWEB_COMFY_PROGRESS",
                                "/tmp/rigweb-comfy-progress.json")
_mirror_mtime_ns = 0
_mirror_seq = 0

# prompt id → {node id: class_type}, refreshed by status() from the queue's
# prompt graphs: the progress stage (the class of the node the run is on)
# resolves through it; pruned to the ids still in flight
_NODE_CLASSES: dict = {}
_nodes_lock = threading.Lock()

# ---- stage timings ------------------------------------------------------------
# In-memory log of how long each operation of a run lasted. A stage is the
# class of the node the run is on (UNETLoader, CLIPTextEncode, KSampler, …)
# of one model: every folded event re-checks it, a change closes the previous
# interval and opens a new one, a terminal event closes the last one. The log
# lives in process memory; flush_stages() merges it with the journal
# aggregates and persists, so the tab's estimates survive a rig-web restart.
# The aggregates are keyed per model: a different model loads and samples
# differently, and its numbers must not mix with another's.
_STAGE_LOG: "collections.deque" = collections.deque(maxlen=400)
_STAGE_OPEN: dict = {}  # prompt id → {"stage": str, "model": str, "start": float}
_TERMINAL = frozenset({"execution_success", "execution_error",
                       "execution_interrupted"})

# prompt id → the run's primary model file. status() caches it from the
# queue; _ensure_prompt() fetches it straight from the queue when the events
# name a prompt the status poll has not caught up with yet (the poll lags
# the run by up to two seconds and stops while the tab is not open — without
# the fetch the first stages of a run would go unlabelled)
_RUN_MODELS: dict = {}
_PROMPT_SEEN: set = set()  # pids whose queue lookup already ran (failures too)

# the primary model file of the run rig-web saw last: the stage window
# focuses on it, and it survives in process memory so a ComfyUI history
# reset (the daemon's own restart empties /history) does not blank the
# window between runs
_LAST_MODEL: "str | None" = None

# journal-backed base: the cumulative aggregates loaded at startup and
# rewritten by flush_stages(), so the estimates survive a rig-web restart
_STAGE_BASE: dict = {}   # (model, stage) → {"n", "total", "last"}
_STAGE_LOADED = False
_STAGE_SAVED: list = []
_LAST_MODEL_SAVED: "str | None" = None  # what the journal already carries
_stages_lock = threading.Lock()


def _ensure_prompt(pid) -> None:
    """Cache the node → class map and the model of a prompt the events name.

    One GET per pid, straight from the daemon's queue; failures are
    remembered so a dead daemon cannot trigger a retry storm."""
    global _LAST_MODEL
    if pid in _PROMPT_SEEN:
        return
    _PROMPT_SEEN.add(pid)
    if len(_PROMPT_SEEN) > 64:
        _PROMPT_SEEN.clear()
    queue = _http("/queue") or {}
    for item in (queue.get("queue_running") or []) + (queue.get("queue_pending") or []):
        try:
            if str(item[1]) != pid:
                continue
            meta = _summarize_prompt(item[2] if isinstance(item[2], dict) else {})
        except (TypeError, IndexError, KeyError):
            continue
        with _nodes_lock:
            _NODE_CLASSES[pid] = meta.pop("classes", None) or {}
            _RUN_MODELS[pid] = meta.get("primary") or "—"
            while len(_RUN_MODELS) > 32:
                _RUN_MODELS.pop(next(iter(_RUN_MODELS)))
        if meta.get("primary"):
            _LAST_MODEL = meta["primary"]
        return


def _merge_stages() -> list:
    """Merged per-model per-stage rows: journal aggregates + the in-memory
    log since this process started."""
    agg: dict = {k: dict(v) for k, v in _STAGE_BASE.items()}
    for e in _STAGE_LOG:
        key = (e["model"], e["stage"])
        a = agg.setdefault(key, {"n": 0, "total": 0.0, "last": None,
                                 "first": None})
        a["n"] += 1
        a["total"] += e["dur"]
        a["last"] = e["dur"]
        # the moment the stage was first seen: the engine's execution order
        a["first"] = e["start"] if a.get("first") is None else min(a["first"], e["start"])
    return [{"model": k[0], "stage": k[1], "runs": a["n"],
             "total_sec": round(a["total"], 1),
             "last_sec": round(a["last"], 1) if a["last"] is not None
             else None,
             "first": a.get("first")}
            for k, a in agg.items()]


def _close_stage(pid, ts: float | None = None) -> None:
    if not pid:
        return
    open_ = _STAGE_OPEN.pop(pid, None)
    if not open_:
        return
    now = ts if ts is not None else time.time()
    _STAGE_LOG.append({"prompt_id": pid, "model": open_.get("model", "—"),
                       "stage": open_["stage"],
                       "start": open_["start"], "end": now,
                       "dur": max(0.0, now - open_["start"])})


def _note_stage(ts: float | None = None) -> None:
    """Close/open stage intervals as the folded progress moves to a new node
    class. Called after every event fold (mirror poll and /ws reader)."""
    with _progress_lock:
        pid = _PROGRESS.get("prompt_id")
        state = _PROGRESS.get("state")
        node = _PROGRESS.get("node")
    if state != "running" or not pid:
        return  # terminal folds are closed in _apply_event
    _ensure_prompt(pid)
    with _nodes_lock:
        m = _NODE_CLASSES.get(pid)
        model = _RUN_MODELS.get(pid) or "—"
    stage = (m or {}).get(node) if node else None
    if stage is None:
        return  # class not known yet: the open interval stays open
    open_ = _STAGE_OPEN.get(pid)
    if open_ and open_["stage"] == stage:
        return
    now = ts if ts is not None else time.time()
    if open_:
        _STAGE_LOG.append({"prompt_id": pid, "model": open_.get("model", "—"),
                           "stage": open_["stage"],
                           "start": open_["start"], "end": now,
                           "dur": max(0.0, now - open_["start"])})
    # a killed run never sends a terminal event: its open interval would
    # leak, so only the few most recent prompts stay open
    while len(_STAGE_OPEN) > 8:
        _STAGE_OPEN.pop(next(iter(_STAGE_OPEN)))
    _STAGE_OPEN[pid] = {"stage": stage, "model": model, "start": now}


def stage_times() -> list:
    """Per-model per-class timing estimates for the UI, in the order the
    engine runs them (the moment each stage was first seen); rows without a
    first-seen moment (legacy journal rows) follow, alphabetically."""
    rows = _merge_stages()
    rows.sort(key=lambda x: (x.get("first") is None,
                             x.get("first") or 0.0, x["stage"]))
    return [{"model": r["model"], "stage": r["stage"], "runs": r["runs"],
             "avg_sec": round(r["total_sec"] / max(1, r["runs"]), 1),
             "last_sec": r["last_sec"]} for r in rows]


def flush_stages() -> None:
    """Persist the merged aggregates to the journal and reset the in-memory
    log (the rows then live in the journal base, so the next process starts
    from them). Called from status(): writes only when the merge changed."""
    global _STAGE_LOADED, _STAGE_BASE, _STAGE_SAVED, _LAST_MODEL, _LAST_MODEL_SAVED
    with _stages_lock:
        if not _STAGE_LOADED:
            _STAGE_LOADED = True
            try:
                # lazy: collectors imports comfy (the comfyui plugin), and
                # comfy is imported from collectors/__init__
                from collectors import usage
                _STAGE_BASE = {(r["model"], r["stage"]): {"n": r["runs"],
                                                          "total": r["total_sec"],
                                                          "last": r["last_sec"],
                                                          "first": r.get("first")}
                               for r in usage.load_comfy_stage_times()}
                # the focused model survives a rig-web restart: pick it up
                # from the journal until a run arrives and overwrites it
                last = usage.load_meta("comfy_last_model")
                if last:
                    _LAST_MODEL = last
                    _LAST_MODEL_SAVED = last
            except Exception:
                pass  # no journal yet: the estimates start from zero
        rows = _merge_stages()
        if rows != _STAGE_SAVED:
            try:
                from collectors import usage
                usage.save_comfy_stage_times(rows)
            except Exception:
                pass  # journal gone: keep the in-memory log, retry next flush
            else:
                _STAGE_BASE = {(r["model"], r["stage"]): {"n": r["runs"],
                                                          "total": r["total_sec"],
                                                          "last": r["last_sec"],
                                                          "first": r.get("first")}
                               for r in rows}
                _STAGE_LOG.clear()
                _STAGE_SAVED = rows
        # the stage window focuses on the model seen last; persist it so a
        # restart does not blank the window between runs
        if _LAST_MODEL and _LAST_MODEL != _LAST_MODEL_SAVED:
            try:
                from collectors import usage
                usage.save_meta("comfy_last_model", _LAST_MODEL)
                _LAST_MODEL_SAVED = _LAST_MODEL
            except Exception:
                pass


def poll_progress_file() -> None:
    """Fold newly mirrored events into the progress state.

    Called from the collector on every 2 Hz tick: one stat() when nothing
    changed, a read + fold when the node wrote. The fold is the same state
    machine the /ws reader uses, so both sources agree on the semantics.
    """
    global _mirror_mtime_ns, _mirror_seq
    try:
        st = os.stat(_PROGRESS_FILE)
    except OSError:
        return  # no mirror yet (node not installed / daemon never ran)
    if st.st_mtime_ns <= _mirror_mtime_ns:
        return
    _mirror_mtime_ns = st.st_mtime_ns
    try:
        with open(_PROGRESS_FILE, encoding="utf-8") as f:
            msg = json.load(f)
    except (OSError, ValueError):
        return  # a half-written or corrupt mirror: next tick retries
    if not isinstance(msg, dict):
        return
    seq = msg.get("seq")
    if not isinstance(seq, int):
        return
    if seq < _mirror_seq:
        # the writer process restarted (ComfyUI unit restart) and its counter
        # began again: a high-water mark from the old process would otherwise
        # ignore every event of the new run — the tab sat at «простой» through
        # a live generation
        _mirror_seq = 0
    if seq <= _mirror_seq:
        return
    # the file carries the ring of the recent events (the old single-event
    # format is still accepted until the node is restarted onto it): drain
    # the fresh ones, oldest first. Every event is folded — and moves the
    # stage log — with its own timestamp: a batch hiding two class
    # transitions (a loader finishing between two poll ticks) logs both
    # stages with their real durations, and a cold start replays a run's
    # past stages with the times they really happened
    events = msg.get("events")
    if not isinstance(events, list) or not events:
        events = [msg]
    fresh = [ev for ev in events
             if isinstance(ev, dict) and isinstance(ev.get("seq"), int)
             and ev["seq"] > _mirror_seq]
    if not fresh:
        return
    _mirror_seq = seq
    for ev in fresh:
        _apply_event(ev)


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
    try:
        import websockets
    except ImportError:  # pragma: no cover - a bare uvicorn install
        return
    url = f"ws://127.0.0.1:{PORT}/ws?clientId=rigweb-status"
    while True:
        try:
            async with websockets.connect(url, open_timeout=3,
                                          max_size=2 ** 22) as ws:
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
                        _apply_event(msg)
        except asyncio.CancelledError:
            with _progress_lock:
                _PROGRESS["link"] = "down"
            raise
        except Exception:  # noqa: BLE001 - daemon down/restarting: retry
            with _progress_lock:
                _PROGRESS.update(state="idle", node=None, pct=None, link="down")
            await asyncio.sleep(3.0)


def start_progress() -> "asyncio.Task":
    """The lifespan's entry: one reader task for the whole process."""
    global _progress_task
    if _progress_task is None or _progress_task.done():
        _progress_task = asyncio.get_running_loop().create_task(progress_loop())
    return _progress_task


def _systemctl(*args: str, timeout: int = 30) -> subprocess.CompletedProcess:
    return subprocess.run(["sudo", "-n", "systemctl", *args],
                          capture_output=True, text=True, timeout=timeout)


def action(what: str) -> str:
    """start / stop / restart the unit; returns its state afterwards."""
    r = _systemctl(what, UNIT)
    if r.returncode != 0:
        raise RuntimeError((r.stderr or r.stdout or "systemctl failed").strip()[:300])
    return "active" if active() else "inactive"


def set_devices(devices: list[int], default: int | None = None) -> None:
    """Rewrite --cuda-device (a comma-separated list) in the unit and
    restart it onto those cards. --default-device is written too when a
    default among them is chosen, removed otherwise."""
    spec = ",".join(str(int(d)) for d in devices)
    text = UNIT_PATH.read_text(encoding="utf-8")
    if re.search(r"--cuda-device[ =][\d,]+", text):
        text = re.sub(r"--cuda-device[ =][\d,]+", f"--cuda-device {spec}", text)
    elif "main.py" in text:
        text = re.sub(r"(main\.py[^\n]*)", rf"\1 --cuda-device {spec}", text, count=1)
    else:
        raise RuntimeError("unit has no main.py ExecStart to extend")
    text = re.sub(r"\s*--default-device[ =]\d+", "", text)
    if default is not None:
        text = re.sub(r"(main\.py[^\n]*)", rf"\1 --default-device {int(default)}", text, count=1)
    tmp = Path("/tmp/comfyui.service.rigweb")
    tmp.write_text(text, encoding="utf-8")
    r = subprocess.run(["sudo", "-n", "cp", str(tmp), str(UNIT_PATH)],
                       capture_output=True, text=True, timeout=10)
    if r.returncode != 0:
        raise RuntimeError((r.stderr or "cannot write the unit").strip()[:300])
    _systemctl("daemon-reload")
    action("restart")
