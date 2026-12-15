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

Lock order (K4): ``_progress_lock`` -> ``_stages_lock``, never the reverse —
``_expire_progress()`` closes the open stage intervals while holding the
progress lock. The journal io lock (``_stage_io_lock``) is taken before
``_stages_lock`` inside ``flush_stages()`` and never the other way round.
"""
import asyncio
import collections
import json
import logging
import math
import os
import queue as _queue
import re
import subprocess
import tempfile
import threading
import time
import urllib.parse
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

# Prompt graphs are resolved off the hot paths (the collector tick and the
# asyncio WS reader): the queue lookup gets its own timeout/retries and a
# daemon worker, so a wedged ComfyUI can never stall an SSE snapshot.
_QUEUE_RESOLVE_TIMEOUT = 10.0
_QUEUE_RESOLVE_RETRIES = 3
_QUEUE_RETRY_COOLDOWN_SEC = 30.0
_NODE_CLASSES_MAX = 64

# A run that stops producing mirror events must not leave the tab at a frozen
# percent forever. Model loads can be slow, so the timeout is deliberately
# generous; a real terminal event normally closes the state much earlier.
_PROGRESS_STALE_SEC = 300.0

_lock = threading.Lock()
# prompt_id -> the moment it first appeared in queue_running. Pending jobs are
# deliberately absent: elapsed time starts when the run starts, not when it
# was queued behind another prompt.
_seen: dict[str, float] = {}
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


# ------------------------------------------------------------------- cards
# nvidia-smi numbers cards in PCI order, but CUDA/torch enumerates them in its
# own order (on a mixed V100 + RTX rig the consumer card lands last), and
# ComfyUI's main.py rewrites CUDA_VISIBLE_DEVICES from a concrete --cuda-device
# as bare indices in that torch order — so an index written to --cuda-device
# does not mean the card the user picked in the UI. The unit therefore keeps
# --cuda-device «all» (ComfyUI then leaves CUDA_VISIBLE_DEVICES alone) and
# pins the chosen cards by UUID through that variable — unambiguous,
# order-independent; with no pin the daemon simply runs every card, out of the
# box. These helpers translate between the host (nvidia-smi) index space the
# UI speaks and the pinned list the unit carries.

_GPU_TTL_SEC = 30.0
_GPU: dict = {"info": {}, "ts": 0.0}


def _gpu_info() -> dict[int, dict]:
    """host (nvidia-smi) index -> {"uuid", "name"}, cached briefly. Empty when
    nvidia-smi is unavailable, which simply disables pinning."""
    now = time.monotonic()
    if _GPU["info"] and now - _GPU["ts"] < _GPU_TTL_SEC:
        return _GPU["info"]
    try:
        out = subprocess.run(
            ["nvidia-smi", "--query-gpu=index,uuid,name", "--format=csv,noheader"],
            capture_output=True, text=True, timeout=5,
        )
    except Exception:  # noqa: BLE001 - a wedged driver must not raise here
        return _GPU["info"]
    found: dict[int, dict] = {}
    if out.returncode == 0:
        for line in out.stdout.splitlines():
            parts = [p.strip() for p in line.split(",", 2)]
            if len(parts) == 3 and parts[0].isdigit():
                found[int(parts[0])] = {"uuid": parts[1], "name": parts[2]}
    if found:
        _GPU["info"] = found
        _GPU["ts"] = now
    return found or _GPU["info"]


def _visible_uuids(text: str) -> list[str]:
    m = re.search(r"^\s*Environment=CUDA_VISIBLE_DEVICES=(\S+)\s*$", text, re.M)
    if not m:
        return []
    return [u.strip() for u in m.group(1).split(",") if u.strip()]


def unit_pinned_hosts() -> tuple[list[int], int | None]:
    """The chosen cards as host (nvidia-smi) indices in the order the daemon
    sees them (cuda:0..n-1), plus the default card's host index. A pinned unit
    answers from CUDA_VISIBLE_DEVICES; a legacy unit without the pin falls back
    to reading --cuda-device as host indices (the old, order-dependent
    behaviour) so nothing regresses before the next re-apply."""
    try:
        text = UNIT_PATH.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return [], None
    uuids = _visible_uuids(text)
    if uuids:
        # A live pin whose UUIDs cannot be mapped (nvidia-smi down and the
        # cache empty) reports as "no cards chosen": devices_cfg is a
        # list[int] the UI matches against host GPU indices, so returning the
        # UUID strings would break the API contract — showing the pin
        # honestly needs a new API field (deferred as a feature).
        rev = {v["uuid"]: h for h, v in _gpu_info().items()}
        hosts = [rev[u] for u in uuids if u in rev]
        # no --default-device is written any more: ComfyUI defaults to cuda:0,
        # i.e. the first card of the pin list
        return hosts, (hosts[0] if hosts else None)
    return unit_devices(), unit_default_device()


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


def _remember(running: list[dict]) -> None:
    """Stamp the running transition (the elapsed-time anchor).

    ``_seen`` is filled only from ``queue_running``. A pending job must not
    start its clock while it waits behind another prompt (COMFY-5). The queue
    summaries themselves are consumed by the same status() call that parses
    them — the old ``_meta`` cache was never read back (dead code).
    """
    now = time.time()
    with _lock:
        for it in running:
            _seen.setdefault(it["id"], now)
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
    for pid, entry in data.items():
        if not isinstance(entry, dict):
            continue
        prompt = entry.get("prompt") or []
        prompt_dict = (prompt[2] if isinstance(prompt, (list, tuple))
                       and len(prompt) > 2 and isinstance(prompt[2], dict) else {})
        meta = _summarize_prompt(prompt_dict)
        status = entry.get("status") or {}
        if not isinstance(status, dict):
            status = {}
        start_ms = end_ms = None
        cached_nodes = 0
        error = ""
        messages = status.get("messages") or []
        for msg in messages if isinstance(messages, list) else []:
            try:
                event, payload = msg[0], (msg[1] or {})
            except (TypeError, IndexError):
                continue
            if not isinstance(payload, dict):
                payload = {}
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
    # The dict order of /history is not a recency order: the newest run is
    # whichever one sorts first, and the headline numbers must come from it
    # (COMFY-5).
    latest = items[0] if items else {}
    return {
        "ts": time.time(),
        "items": items,
        "total": len(items),
        "ok": ok,
        "err": err,
        "avg_ms": round(sum(durations) / len(durations)) if durations else None,
        "sec_per_step": round(sum(per_step) / len(per_step), 2) if per_step else None,
        "last_ms": latest.get("ms"),
        "last_at": latest.get("at"),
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
            with _lock:
                if fresh:
                    _history.update(fresh)
                else:
                    # A dead daemon must not spawn one doomed thread per
                    # status poll: back off for the normal refresh interval
                    # even though there is no fresh data (COMFY-5).
                    _history["ts"] = time.time()
        except Exception:  # noqa: BLE001 - history is best-effort telemetry
            with _lock:
                _history["ts"] = time.time()
        finally:
            with _lock:
                _refreshing["history"] = False

    try:
        threading.Thread(target=work, daemon=True,
                         name="rig-web-comfy-history").start()
    except Exception:  # noqa: BLE001 - thread exhaustion: retry on a later poll
        with _lock:
            _history["ts"] = time.time()
            _refreshing["history"] = False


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
    global _last_running
    if not installed():
        return _not_installed()

    now = time.time()
    props = _unit_props()
    # `ActiveState` comes from the same `systemctl show`; calling active() on
    # an empty value would run the whole subprocess a second time (COMFY-5).
    state = props.get("ActiveState") or ("inactive" if props else "unknown")
    is_active = state == "active"

    stats = _http("/system_stats") if is_active else None
    queue = _http("/queue") if is_active else None
    system = (stats or {}).get("system") or {}

    dev_hosts, dev_default = unit_pinned_hosts()
    # unpinned («all») daemon: its cuda:i indices follow torch's own
    # enumeration order, so match each card to the host index by model name
    # (the same model twice would be ambiguous — rare enough to accept). When
    # pinned, the UI's cfg mapping is exact by construction and stays used.
    gpu_info = _gpu_info() if not dev_hosts else {}
    devices = []
    for d in (stats or {}).get("devices") or []:
        name = str(d.get("name") or "")
        host_idx = None
        if gpu_info:
            host_idx = next((h for h, v in gpu_info.items()
                             if v["name"] and v["name"] in name), None)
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
        "devices_cfg": dev_hosts,
        "default_device": dev_default,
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
                   "status_updated": 0.0, "link": "down"}
_progress_lock = threading.Lock()
_progress_task: "asyncio.Task | None" = None
# the last prompt id seen in any run event: terminal events without one close
# the interval of the run they belong to
_LAST_PROMPT: str | None = None

# Synced with deploy/comfyui-progress-node/__init__.py (_TYPES): the node
# mirrors exactly these event types — change the two together.
_RUN_EVENTS = frozenset({
    "execution_start", "executing", "progress", "progress_state",
    "executed", "execution_success", "execution_error",
    "execution_interrupted",
})


_log = logging.getLogger("rig-web.comfy")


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

    Lock order is progress -> stages (K4). ``updated`` stays the timestamp of
    the last real run event; the state becoming idle is what stops the timer.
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
        _close_all_stages(now)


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
    wall time.

    Broadcast ``status`` frames only refresh ``status_updated``: they say
    nothing about the run and must not move ``updated`` or the stage machine.
    """
    global _LAST_PROMPT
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
                _LAST_PROMPT = pid
            _PROGRESS.update(state="running", prompt_id=pid, node=None,
                             value=0, max=0, pct=None, updated=now)
    elif typ == "executing":
        node = data.get("node")
        with _progress_lock:
            if pid:
                _LAST_PROMPT = pid
            if node is None:
                # ComfyUI's end-of-execution marker. It often arrives right
                # after execution_success, and folding it as a running node
                # left the bar stuck at "генерация: …" (empty node class)
                # for the whole stale window.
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
                _LAST_PROMPT = pid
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
                _LAST_PROMPT = pid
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
                _LAST_PROMPT = pid
            _PROGRESS.update(
                state="running", pct=100,
                node=(str(node) if node is not None else _PROGRESS["node"]),
                prompt_id=pid or _PROGRESS["prompt_id"], updated=now)
    elif typ == "execution_success":
        with _progress_lock:
            if pid:
                _LAST_PROMPT = pid
            _PROGRESS.update(state="idle", prompt_id=None, node=None, value=0,
                             max=0, pct=None, updated=now)
    elif typ == "execution_error":
        # NOTE: unlike "running", the "error" state does not stale-expire —
        # it lives until the next run event. That is kept deliberately: the
        # tab should keep showing the failure instead of silently going back
        # to idle. Whether to clear it on a schedule is a separate decision.
        with _progress_lock:
            if pid:
                _LAST_PROMPT = pid
            _PROGRESS.update(state="error", node=None, pct=None, updated=now)
    elif typ == "execution_interrupted":
        with _progress_lock:
            if pid:
                _LAST_PROMPT = pid
            _PROGRESS.update(state="interrupted", node=None, pct=None,
                             updated=now)

    # stage timings: a terminal event closes the run's last interval, any
    # other event re-checks the class of the node the run moved to; the
    # interval bounds are the events' own timestamps, not the poll's clock
    ts = msg.get("ts")
    if (not isinstance(ts, (int, float))
            or not math.isfinite(float(ts))):
        ts = time.time()
    if typ in _TERMINAL or (typ == "executing" and data.get("node") is None):
        with _progress_lock:
            last_pid = _LAST_PROMPT
        _close_stage(pid or last_pid, ts)
    else:
        _note_stage(ts)


# ---- progress mirror file ----------------------------------------------------
# Written by the deploy/comfyui-progress-node custom node (ComfyUI sends
# execution events to the prompt's submitter only — see the module docstring).
# Each mirror write is {"writer", "seq", "events": [...]}; writer identifies
# the ComfyUI process lifetime, and seq is its per-process high-water mark.
# Both are persisted in the journal, so a rig-web restart does not replay the
# ring into the stage aggregates (COMFY-1).
_PROGRESS_FILE = os.environ.get("RIGWEB_COMFY_PROGRESS",
                                "/tmp/rigweb-comfy-progress.json")
_mirror_mtime_ns = 0
_mirror_seq = 0
_mirror_writer: str | None = None
_mirror_meta_loaded = False
_mirror_present = False
_mirror_meta_lock = threading.Lock()
_mirror_save_lock = threading.Lock()
_mirror_saved: tuple[str | None, int] | None = None
_mirror_saved_path: str | None = None
_mirror_persisted: tuple[str | None, int] | None = None

# A seq jump between polls means the ring evicted events before rig-web read
# them; warn, but throttled — a stuck mirror would otherwise warn on every
# 2 Hz tick.
_GAP_LOG_SEC = 60.0
_gap_log_at = 0.0

# prompt id → {node id: class_type}, refreshed by status() and the background
# prompt resolver: the progress stage resolves through it. Both maps are
# capped FIFO; status() additionally prunes ids that left the queue.
_NODE_CLASSES: dict = {}
_nodes_lock = threading.Lock()


def _evict_fifo_locked(store: dict, cap: int, keep=()) -> None:
    """Trim ``store`` to ``cap`` entries, oldest first.

    ``keep`` names ids that should survive eviction when possible; the cap
    itself is hard — ``keep`` can exceed it (a huge queue), so the fallback
    is plain FIFO. The caller holds ``_nodes_lock``.
    """
    protected = set(keep)
    while len(store) > cap:
        for old in list(store):
            if old not in protected:
                del store[old]
                break
        else:
            store.pop(next(iter(store)), None)


def _put_fifo_locked(store: dict, pid: str, value, cap: int, keep=()) -> None:
    """Insert/refresh one prompt's entry and enforce the FIFO cap.

    ``keep`` names ids that should survive eviction when possible (the
    active prompts); the entry just refreshed always does. The caller holds
    ``_nodes_lock``.
    """
    if pid in store:
        del store[pid]
    store[pid] = value
    _evict_fifo_locked(store, cap, set(keep) | {pid})


def _prune_node_classes_locked(keep=()) -> None:
    _evict_fifo_locked(_NODE_CLASSES, _NODE_CLASSES_MAX, keep)


def _put_node_classes_locked(pid: str, classes: dict, keep=()) -> None:
    _put_fifo_locked(_NODE_CLASSES, pid, classes, _NODE_CLASSES_MAX, keep)


def _put_run_model_locked(pid: str, model: str, keep=()) -> None:
    _put_fifo_locked(_RUN_MODELS, pid, model, _RUN_MODELS_MAX, keep)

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
# Synced with deploy/comfyui-progress-node/__init__.py (_TERMINAL): the
# terminal event types that close a run's last stage interval.
_TERMINAL = frozenset({"execution_success", "execution_error",
                       "execution_interrupted"})

# prompt id → the run's primary model file. status() caches it from the
# queue; _ensure_prompt() fetches it straight from the queue when the events
# name a prompt the status poll has not caught up with yet (the poll lags
# the run by up to two seconds and stops while the tab is not open — without
# the fetch the first stages of a run would go unlabelled). A plain FIFO of
# the most recent prompts: a long queue must not grow the maps without bound
# (the class map keeps the same shape).
_RUN_MODELS_MAX = 32
_RUN_MODELS: dict = {}

# Background prompt resolver. The collector and the asyncio WS reader only
# enqueue a pid; the daemon worker performs /queue (and the /history fallback)
# with its own timeout and bounded retries. `_PROMPT_SEEN` means *successfully*
# resolved, never "we tried once".
_PROMPT_SEEN: set = set()
_PROMPT_QUEUED: set = set()
_PROMPT_ATTEMPTS: dict = {}
_PROMPT_RETRY_AFTER: dict = {}
_prompt_queue: "_queue.Queue" = _queue.Queue()
_prompt_worker_lock = threading.Lock()
_prompt_worker: "threading.Thread | None" = None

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
_STAGE_WINDOW = 25
_STAGE_BASE: dict = {}   # (model, stage) → {"n", "samples", "last", "first"}
_STAGE_LOADED = False
_STAGE_SAVED: list = []
_LAST_MODEL_SAVED: "str | None" = None  # what the journal already carries
_stages_lock = threading.RLock()
_stage_io_lock = threading.Lock()  # serializes load/save without blocking folds

# The stage log is flushed on its own schedule from the mirror poll, not only
# from status(): the ComfyUI tab stops polling status() when it is closed,
# while the runs on the rig go on — without the schedule a rig-web restart
# dropped every unflushed estimate (COMFY-6). The timer starts at import, not
# at 0: a fresh process spends its first seconds on the lazy journal load and
# the tab's status() flush covers the opening window anyway.
_STAGE_FLUSH_SEC = 30.0
_last_stage_flush = time.time()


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


def _store_prompt_graph(pid: str, prompt: dict, queue_pids=None) -> bool:
    """Cache the class map/model of one resolved prompt (resolver thread)."""
    global _LAST_MODEL
    meta = _summarize_prompt(prompt if isinstance(prompt, dict) else {})
    classes = meta.pop("classes", None) or {}
    model = meta.get("primary") or "—"
    with _nodes_lock:
        _put_node_classes_locked(pid, classes, keep=queue_pids or ())
        _put_run_model_locked(pid, model, keep=queue_pids or ())
    _update_open_model(pid, model)
    _backfill_stages(pid, classes, model)
    if meta.get("primary"):
        _LAST_MODEL = meta["primary"]
    return True


def _history_prompt(entry) -> dict | None:
    """The prompt graph out of a /history entry, if it carries one."""
    if not isinstance(entry, dict):
        return None
    prompt = entry.get("prompt")
    if isinstance(prompt, dict):
        return prompt
    if isinstance(prompt, (list, tuple)) and len(prompt) > 2:
        return prompt[2] if isinstance(prompt[2], dict) else None
    return None


def _resolve_prompt(pid: str) -> bool:
    """Fetch one prompt graph from /queue, falling back to /history.

    Runs only on the daemon resolver thread: both HTTP calls may block for
    their own timeout without touching a collector tick or the event loop.
    """
    queue = _http("/queue", timeout=_QUEUE_RESOLVE_TIMEOUT)
    queue_ok = isinstance(queue, dict)
    queue_pids: set = set()
    found_prompt = None
    if queue_ok:
        items = ((queue.get("queue_running") or [])
                 + (queue.get("queue_pending") or []))
        for item in items:
            try:
                item_pid = str(item[1])
            except (TypeError, IndexError, KeyError):
                continue
            queue_pids.add(item_pid)
            if item_pid == pid:
                prompt = item[2] if len(item) > 2 else None
                if isinstance(prompt, dict):
                    found_prompt = prompt
        # The queue answered, so ids absent from it are safe to prune even
        # if this particular prompt already left (history fallback below).
        with _nodes_lock:
            for old in [p for p in _NODE_CLASSES
                        if p not in queue_pids and p != pid]:
                del _NODE_CLASSES[old]
        if found_prompt is not None:
            return _store_prompt_graph(pid, found_prompt, queue_pids)

    # The prompt may have finished between the event and this lookup; the
    # daemon keeps its graph in /history for a while.
    quoted = urllib.parse.quote(pid, safe="")
    entry = None
    one = _http(f"/history/{quoted}", timeout=_QUEUE_RESOLVE_TIMEOUT)
    if isinstance(one, dict):
        if isinstance(one.get(pid), dict):
            entry = one[pid]
        elif "prompt" in one:
            entry = one
    if entry is None:
        history = _http("/history", timeout=_QUEUE_RESOLVE_TIMEOUT)
        if isinstance(history, dict) and isinstance(history.get(pid), dict):
            entry = history[pid]
    if entry is None:
        history = _http("/history?max_items=200",
                        timeout=_QUEUE_RESOLVE_TIMEOUT)
        if isinstance(history, dict) and isinstance(history.get(pid), dict):
            entry = history[pid]
    prompt = _history_prompt(entry)
    if prompt is None:
        return False
    return _store_prompt_graph(pid, prompt, queue_pids if queue_ok else ())


def _mark_prompt_seen_locked(pid: str) -> None:
    _PROMPT_SEEN.add(pid)
    while len(_PROMPT_SEEN) > 64:
        old = next((p for p in _PROMPT_SEEN if p != pid), None)
        if old is None:
            break
        _PROMPT_SEEN.discard(old)


def _start_prompt_worker_locked() -> bool:
    global _prompt_worker
    if _prompt_worker is not None and _prompt_worker.is_alive():
        return True
    try:
        _prompt_worker = threading.Thread(
            target=_prompt_worker_loop, daemon=True,
            name="rig-web-comfy-prompt")
        _prompt_worker.start()
        return True
    except Exception:  # noqa: BLE001 - thread exhaustion: retry on next event
        _prompt_worker = None
        return False


def _prompt_worker_loop() -> None:
    while True:
        pid = _prompt_queue.get()
        try:
            try:
                ok = _resolve_prompt(pid)
            except Exception:  # noqa: BLE001 - resolver must never die
                ok = False
            retry_delay = 0.0
            with _prompt_worker_lock:
                if ok:
                    _PROMPT_QUEUED.discard(pid)
                    _PROMPT_ATTEMPTS.pop(pid, None)
                    _PROMPT_RETRY_AFTER.pop(pid, None)
                    _mark_prompt_seen_locked(pid)
                else:
                    attempt = _PROMPT_ATTEMPTS.get(pid, 0) + 1
                    if attempt < _QUEUE_RESOLVE_RETRIES:
                        _PROMPT_ATTEMPTS[pid] = attempt
                        retry_delay = 0.25 * attempt
                    else:
                        _PROMPT_ATTEMPTS.pop(pid, None)
                        _PROMPT_QUEUED.discard(pid)
                        _PROMPT_RETRY_AFTER[pid] = (
                            time.monotonic() + _QUEUE_RETRY_COOLDOWN_SEC)
            if retry_delay:
                # Keep the pid in _PROMPT_QUEUED so a new event cannot enqueue
                # a duplicate while this worker backs off.
                time.sleep(retry_delay)
                _prompt_queue.put(pid)
        finally:
            _prompt_queue.task_done()


def _ensure_prompt(pid) -> None:
    """Schedule a prompt graph resolve; never perform HTTP on the caller.

    Called from the collector tick and the asyncio WS reader. Successful
    resolves go to ``_PROMPT_SEEN``; failures get bounded retries and then a
    cooldown, so a dead daemon cannot cause a request storm.
    """
    if not pid:
        return
    pid = str(pid)
    with _nodes_lock:
        known = pid in _NODE_CLASSES
        _prune_node_classes_locked(keep=(pid,))
    if known:
        with _prompt_worker_lock:
            _mark_prompt_seen_locked(pid)
        return
    now = time.monotonic()
    with _prompt_worker_lock:
        if pid in _PROMPT_SEEN or pid in _PROMPT_QUEUED:
            return
        if _PROMPT_RETRY_AFTER.get(pid, 0.0) > now:
            return
        if not _start_prompt_worker_locked():
            return
        _PROMPT_QUEUED.add(pid)
        _prompt_queue.put(pid)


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
    _STAGE_BASE on the next flush and accumulate (COMFY-2/C7)."""
    agg: dict = {k: {"n": v["n"], "samples": list(v["samples"]),
                     "last": v["last"], "first": v.get("first")}
                 for k, v in _STAGE_BASE.items()}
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
    now = ts if ts is not None else time.time()
    with _stages_lock:
        open_ = _STAGE_OPEN.pop(pid, None)
        if not open_:
            return
        _append_stage_locked(pid, open_, now)


def _close_all_stages(ts: float | None = None) -> None:
    now = time.time() if ts is None else ts
    with _stages_lock:
        for pid, open_ in list(_STAGE_OPEN.items()):
            _append_stage_locked(pid, open_, now)
        _STAGE_OPEN.clear()


def _note_stage(ts: float | None = None) -> None:
    """Close/open the run's node intervals as the folded progress moves.

    The class map arrives asynchronously (the resolver fetches the prompt),
    so an interval is keyed by node id and named later: when the resolver
    fills the map, ``_backfill_stages`` names every interval of that prompt
    (and its model), so a slow /queue never costs a stage — a long diffusion
    node used to lose the row the user was waiting for.

    Called after every run-event fold (mirror poll and /ws reader)."""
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
    cls = (m or {}).get(node) if node else None
    now = ts if ts is not None else time.time()
    if not isinstance(now, (int, float)) or not math.isfinite(float(now)):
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
        # the stale-timeout path (_close_all_stages): a bare pop used to
        # swallow a measured stage without a trace.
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
    """Flush the stage log on the mirror-poll schedule (COMFY-6).

    Called from ``poll_progress_file()`` — the collector's 2 Hz tick runs for
    the whole app lifetime, unlike ``status()`` which only runs while the
    ComfyUI tab polls it. Without this schedule, unflushed stage estimates of
    runs that finished with the tab closed died with a rig-web restart. The
    merge with the journal base is idempotent, so a flush with nothing new is
    a cheap no-op; the timer only moves when there is something to flush.
    """
    global _last_stage_flush
    now = time.time() if now is None else now
    with _stages_lock:
        if not _STAGE_LOG:
            return
        if now - _last_stage_flush < _STAGE_FLUSH_SEC:
            return
        _last_stage_flush = now
    try:
        flush_stages()
    except Exception:  # noqa: BLE001 - the 2 Hz tick must not die on a flush
        _log.exception("comfy: scheduled stage flush failed")


def flush_stages() -> None:
    """Persist the merged aggregates to the journal and reset the in-memory
    log (the rows then live in the journal base, so the next process starts
    from them). Called from status(): writes only when the merge changed.

    The log is swapped out under ``_stages_lock`` and restored on a failed
    write, so a concurrent event cannot be lost between merge and clear. The
    journal write itself happens outside the state lock; ``_stage_io_lock``
    serializes flushes.
    """
    global _STAGE_LOADED, _STAGE_BASE, _STAGE_SAVED, _LAST_MODEL, _LAST_MODEL_SAVED
    with _stage_io_lock:
        with _stages_lock:
            loaded = _STAGE_LOADED
        if not loaded:
            try:
                # lazy: collectors imports comfy (the comfyui plugin), and
                # comfy is imported from collectors/__init__
                from collectors import usage
                base_rows = usage.load_comfy_stage_times()
            except Exception:
                # K3: a failed load is not an empty history. Leave the flag
                # false and, crucially, do not overwrite the journal with a
                # session-only aggregate.
                return
            try:
                last = usage.load_meta("comfy_last_model")
            except Exception:
                last = None
            with _stages_lock:
                _STAGE_BASE = _stage_base_from_rows(base_rows)
                _STAGE_LOADED = True
                if last:
                    _LAST_MODEL = last
                    _LAST_MODEL_SAVED = last

        with _stages_lock:
            if not _STAGE_LOADED:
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
            old_base = _STAGE_BASE
            rows = _merge_stages_locked(resolved)
            # Publish the tentative base so readers see this batch while the
            # journal write is in flight; roll it back on failure.
            _STAGE_BASE = _stage_base_from_rows(rows)
            changed = rows != _STAGE_SAVED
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
                    _STAGE_BASE = old_base
                    # Restore the swapped batch ahead of anything appended
                    # while the write was in flight.
                    current = list(_STAGE_LOG)
                    _STAGE_LOG.clear()
                    _STAGE_LOG.extend(batch)
                    _STAGE_LOG.extend(current)
                return
            with _stages_lock:
                _STAGE_SAVED = rows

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
        if _LAST_MODEL and _LAST_MODEL != _LAST_MODEL_SAVED:
            try:
                from collectors import usage
                usage.save_meta("comfy_last_model", _LAST_MODEL)
                _LAST_MODEL_SAVED = _LAST_MODEL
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
    global _STAGE_BASE, _STAGE_SAVED
    from collectors import usage
    with _stage_io_lock:
        try:
            removed = usage.delete_comfy_stage_times(model)
        except Exception:  # noqa: BLE001 - journal down: state stays intact
            return -1
        with _stages_lock:
            if model is None:
                _STAGE_BASE = {}
                _STAGE_LOG.clear()
                _STAGE_SAVED = []
            else:
                _STAGE_BASE = {k: v for k, v in _STAGE_BASE.items()
                               if k[0] != model}
                rest = [e for e in _STAGE_LOG if e.get("model") != model]
                _STAGE_LOG.clear()
                _STAGE_LOG.extend(rest)
                _STAGE_SAVED = [r for r in _STAGE_SAVED
                                if r.get("model") != model]
    return removed


def _load_mirror_meta() -> bool:
    """Load the persisted writer/high-water once, lazily.

    Lazy because collectors imports comfy, which must not import the journal
    at module import time. A failed load leaves the flag false so the next
    tick retries instead of treating the mirror as never seen.
    """
    global _mirror_meta_loaded, _mirror_writer, _mirror_seq, _mirror_saved
    global _mirror_saved_path, _mirror_persisted, _mirror_mtime_ns
    with _mirror_meta_lock:
        if _mirror_meta_loaded:
            if _mirror_saved_path == _PROGRESS_FILE:
                return True
            # The configured mirror path changed at runtime (tests, a new
            # deployment). The old path's high-water says nothing about the
            # new file, so start its reader state from scratch.
            _mirror_writer = None
            _mirror_seq = 0
            _mirror_saved = None
            _mirror_persisted = None
            _mirror_saved_path = _PROGRESS_FILE
            _mirror_mtime_ns = 0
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
        _mirror_writer = writer if isinstance(writer, str) and writer else None
        _mirror_seq = max(0, seq)
        _mirror_meta_loaded = True
        # Tests and diagnostics sometimes reset the reader fields to simulate
        # a restart. Remember the loaded high-water so such a rewind cannot
        # replay the ring in the same process; a real restart reloads meta.
        _mirror_saved = (_mirror_writer, _mirror_seq)
        _mirror_saved_path = _PROGRESS_FILE
        _mirror_persisted = (_mirror_writer, _mirror_seq)
        return True


def _restore_mirror_high_water() -> None:
    """Undo an accidental in-process rewind of the reader state.

    A new writer is allowed to lower seq (its identity differs), and the
    legacy format keeps its explicit seq-reset behaviour. For the same
    writer, however, the persisted high-water is authoritative.
    """
    global _mirror_writer, _mirror_seq
    saved = _mirror_saved
    if saved is None or _mirror_saved_path != _PROGRESS_FILE:
        return
    saved_writer, saved_seq = saved
    if _mirror_writer == saved_writer and _mirror_seq < saved_seq:
        _mirror_seq = saved_seq
    elif _mirror_writer is None and saved_writer is not None:
        _mirror_writer = saved_writer
        _mirror_seq = max(_mirror_seq, saved_seq)


def _persist_mirror_state(writer: str | None, seq: int) -> None:
    """Persist the high-water after a successful fold (best effort).

    The sequence is written first: if the writer key is lost in a crash, the
    next process sees the *old* writer with a new seq and the writer mismatch
    on the file makes it re-read the ring rather than skip it. For the same
    writer the seq is already durable, which is the case that matters for
    replay protection.
    """
    global _mirror_saved, _mirror_saved_path, _mirror_persisted
    seq = int(seq)
    with _mirror_save_lock:
        # The in-memory high-water advances even if the journal write fails:
        # it protects this process from replay/rewind. The separate
        # _mirror_persisted marker drives retries of the durable write.
        _mirror_saved = (writer, seq)
        _mirror_saved_path = _PROGRESS_FILE
        if _mirror_persisted == (writer, seq):
            return
        try:
            from collectors import usage
            usage.save_meta("comfy_mirror_seq", str(seq))
            usage.save_meta("comfy_mirror_writer", writer or "")
        except Exception:
            return
        _mirror_persisted = (writer, seq)


def _clear_run_progress(now: float) -> None:
    """Reset the run state and close any open stage (mirror loss/new writer)."""
    global _LAST_PROMPT
    with _progress_lock:
        _PROGRESS.update(state="idle", prompt_id=None, node=None, value=0,
                         max=0, pct=None)
        _LAST_PROMPT = None
    _close_all_stages(now)


def _mirror_unreadable(now: float, *, missing: bool = False) -> None:
    """Drop stale run state after the mirror disappears or cannot be parsed."""
    global _mirror_present, _mirror_mtime_ns
    with _progress_lock:
        active = (_PROGRESS.get("state") != "idle"
                  or any(_PROGRESS.get(k) for k in
                         ("prompt_id", "node", "value", "max", "pct")))
    with _stages_lock:
        has_open = bool(_STAGE_OPEN)
    if _mirror_present or active or has_open:
        _clear_run_progress(now)
    _mirror_present = False
    if missing:
        # The same inode/mtime may reappear (tmpfs, a restored file): force
        # the next stat to read it.
        _mirror_mtime_ns = 0


def poll_progress_file() -> None:
    """Fold newly mirrored events into the progress state.

    Called from the collector on every 2 Hz tick: one stat() when nothing
    changed, a read + fold when the node wrote. The fold is the same state
    machine the /ws reader uses, so both sources agree on the semantics.

    The writer id and per-writer seq are persisted in meta after successful
    folds, so restarting rig-web does not replay the ring into the stage
    aggregates. A malformed event is isolated: the rest of the batch still
    folds and the high-water only advances past events that were processed.
    """
    global _mirror_mtime_ns, _mirror_seq, _mirror_writer, _mirror_present
    global _gap_log_at
    now = time.time()
    _expire_progress(now)
    # The stage log has its own flush schedule here: the tab's status() poll
    # stops when the ComfyUI tab is closed, and the estimates of runs that
    # finished in the meantime must not die with a rig-web restart
    # (COMFY-6).
    _maybe_flush_stages(now)
    if not _load_mirror_meta():
        # The durable high-water is unknown (SQLite busy/unavailable). Folding
        # now would start from seq 0 and replay the whole ring into the stage
        # aggregates; wait for the next tick instead.
        return
    _restore_mirror_high_water()
    try:
        st = os.stat(_PROGRESS_FILE)
    except OSError:
        # The node disappeared (ComfyUI stopped/uninstalled): a frozen
        # running state would be a lie.
        _mirror_unreadable(now, missing=True)
        return
    if st.st_mtime_ns <= _mirror_mtime_ns:
        # A previous fold may have advanced the high-water in memory but
        # failed to write it (SQLite busy): retry the durable write even
        # though the mirror itself has not changed.
        if (_mirror_meta_loaded
                and _mirror_persisted != (_mirror_writer, _mirror_seq)
                and (_mirror_writer is not None or _mirror_seq)):
            _persist_mirror_state(_mirror_writer, _mirror_seq)
        return
    try:
        with open(_PROGRESS_FILE, encoding="utf-8") as f:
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
    prev_seq = _mirror_seq
    if writer is not None:
        if _mirror_writer is not None and writer != _mirror_writer:
            # A new ComfyUI process: its seq starts from zero and the old
            # process's in-flight run cannot survive it.
            _clear_run_progress(now)
            _mirror_seq = 0
            writer_changed = True
        elif _mirror_writer is None:
            # First writer-aware file after legacy data (or a fresh journal):
            # the old numeric high-water belongs to another writer.
            _mirror_seq = 0
            writer_changed = True
        _mirror_writer = writer
    else:
        # Legacy format without a writer id: accept it, but never let it
        # inherit a high-water mark from an identified writer.
        if _mirror_writer is not None:
            _clear_run_progress(now)
            _mirror_writer = None
            _mirror_seq = 0
            writer_changed = True
        elif seq < _mirror_seq:
            # Old node behaviour: a lower seq means the writer restarted.
            _mirror_seq = 0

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
        if ev_seq <= _mirror_seq or ev_seq in seen_seq:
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
            and now - _gap_log_at >= _GAP_LOG_SEC):
        _gap_log_at = now
        _log.warning(
            "comfy: mirror seq gap: events %d..%d evicted from the ring "
            "before the poll read them (next seen: seq=%d)",
            prev_seq + 1, fresh[0]["seq"] - 1, fresh[0]["seq"])

    applied = False
    batch_ok = not malformed
    for ev in fresh:
        if ev["seq"] <= _mirror_seq:
            continue
        try:
            _apply_event(ev)
        except Exception:  # noqa: BLE001 - one bad event must not lose the batch
            _log.exception("comfy: failed to fold mirror event seq=%s", ev["seq"])
            batch_ok = False
            # Stop at the gap. Applying a later seq would advance the
            # high-water past the failed event and skip it forever on the
            # next read; leaving the mtime untouched retries from here.
            break
        _mirror_seq = ev["seq"]
        applied = True
    if batch_ok and seq > _mirror_seq:
        _mirror_seq = seq
    if (applied or (batch_ok and writer_changed)
            or (batch_ok and _mirror_persisted != (_mirror_writer, _mirror_seq)
                and (_mirror_writer is not None or _mirror_seq))):
        _persist_mirror_state(_mirror_writer, _mirror_seq)
    if batch_ok:
        _mirror_mtime_ns = st.st_mtime_ns
        _mirror_present = True
    elif not fresh and (not malformed or seq <= _mirror_seq):
        # Nothing applicable left: remember the mtime so an already-folded
        # ring does not make every tick re-read the file. A malformed event
        # above the high-water keeps the old mtime so it is retried.
        _mirror_mtime_ns = st.st_mtime_ns
        _mirror_present = True


def _ws_disconnected() -> None:
    """Clear the run fields when the status socket goes away.

    The mirror remains the progress source, so the next mirrored event can
    start a fresh interval; meanwhile the UI must not show an idle link with
    the dead run's prompt id, value and max (COMFY-4).
    """
    global _LAST_PROMPT
    now = time.time()
    with _progress_lock:
        _PROGRESS.update(state="idle", prompt_id=None, node=None, value=0,
                         max=0, pct=None, link="down")
        _LAST_PROMPT = None
    _close_all_stages(now)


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


def _backup_unit(bak: Path) -> bool:
    """Copy the unit to its ``.rigweb-bak`` backup before set_devices rewrites
    it (B3).

    The rewrite goes through a privileged cp; without the previous text saved
    next to the file, a failed daemon-reload/restart would leave the daemon
    running a configuration nobody can restore by hand. Best effort: a failed
    backup only costs the rollback, never the change itself.
    """
    try:
        r = subprocess.run(["sudo", "-n", "cp", "--", str(UNIT_PATH), str(bak)],
                           capture_output=True, text=True, timeout=10)
    except (OSError, subprocess.TimeoutExpired):
        _log.warning("comfy: unit backup failed: cannot run sudo cp")
        return False
    if r.returncode != 0:
        _log.warning("comfy: unit backup failed: %s",
                     (r.stderr or r.stdout or "cp failed").strip()[:200])
        return False
    return True


def _rollback_unit(bak: Path, backed_up: bool) -> str:
    """Restore the unit from the backup and reload systemd (B3).

    Returns a human-readable status for the caller's error message: the
    operator must be able to tell a restored unit from a half-written one.
    The daemon-reload after the restore is best effort — the file restore
    itself already happened, and a failing systemd here must not mask the
    original failure.
    """
    if not backed_up or not bak.is_file():
        return "бэкапа юнита нет, откат невозможен"
    try:
        r = subprocess.run(["sudo", "-n", "cp", "--", str(bak), str(UNIT_PATH)],
                           capture_output=True, text=True, timeout=10)
        if r.returncode != 0:
            return ("откат не удался: "
                    + (r.stderr or r.stdout or "cp failed").strip()[:200])
    except (OSError, subprocess.TimeoutExpired) as exc:
        return f"откат не удался: {exc}"
    try:
        _systemctl("daemon-reload")
    except Exception:  # noqa: BLE001 - the restore itself already happened
        pass
    return "юнит восстановлен из бэкапа, ComfyUI работает на старой конфигурации карт"


def set_devices(devices: list[int], default: int | None = None) -> None:
    """Pin the chosen cards (host indices) by UUID in the unit and restart.

    --cuda-device stays «all» (ComfyUI's main.py rewrites CUDA_VISIBLE_DEVICES
    from a concrete --cuda-device as bare indices in torch's own enumeration
    order, which defeats any external pin), so the UUID pin in
    Environment=CUDA_VISIBLE_DEVICES is the single source of truth: torch sees
    exactly those cards as cuda:0..n-1 regardless of its enumeration order,
    and the default is the first pinned card. An empty selection removes the
    pin — the unit then runs every card, out of the box. Removing a pin that
    was never set is a no-op on the file: the regex simply matches nothing and
    the unit still converges to «all cards» (the restart happens either way,
    so the change stays idempotent)."""
    text = UNIT_PATH.read_text(encoding="utf-8")
    # B3: the --cuda-device addition must land on the ExecStart line that
    # runs main.py only: a bare "main.py" search also matches a comment above
    # it and would corrupt the unit. No such line — nothing to extend, say so.
    exec_re = re.compile(r"^\s*ExecStart=.*main\.py.*$", re.M)
    if re.search(r"--cuda-device[ =]\S+", text):
        text = re.sub(r"--cuda-device[ =]\S+", "--cuda-device all", text)
    elif exec_re.search(text):
        text = exec_re.sub(r"\g<0> --cuda-device all", text, count=1)
    else:
        raise RuntimeError("unit has no main.py ExecStart to extend")
    text = re.sub(r"\s*--default-device[ =]\d+", "", text)
    env_re = re.compile(r"^\s*Environment=CUDA_VISIBLE_DEVICES=[^\n]*\n?", re.M)
    if devices:
        umap = _gpu_info()
        missing = [int(d) for d in devices if int(d) not in umap]
        if missing:
            raise RuntimeError(f"нет UUID для карт {missing}; пропинговать нельзя")
        # ComfyUI defaults to cuda:0, i.e. the first visible card, so the
        # default is ordered first in the pin list.
        order = ([default] + [d for d in devices if d != default]) \
            if default is not None and default in devices else list(devices)
        line = "Environment=CUDA_VISIBLE_DEVICES=" + \
            ",".join(umap[int(d)]["uuid"] for d in order) + "\n"
        if env_re.search(text):
            text = env_re.sub(line, text, count=1)
        else:
            text = re.sub(r"(^ExecStart=[^\n]*\n)", rf"\1{line}",
                          text, count=1, flags=re.M)
    else:
        text = env_re.sub("", text, count=1)
    # B3: keep the previous unit text next to the file before overwriting it,
    # so a failed daemon-reload/restart below can roll back instead of leaving
    # the daemon on a configuration nobody can restore by hand.
    bak = UNIT_PATH.parent / (UNIT_PATH.name + ".rigweb-bak")
    backed_up = _backup_unit(bak)
    # mkstemp gives an unpredictable 0600 path, so the privileged copy cannot
    # be redirected through a pre-created symlink (COMFY-5/C17).
    fd, tmp = tempfile.mkstemp(prefix="rigweb-comfyui-", suffix=".service")
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            fh.write(text)
        r = subprocess.run(["sudo", "-n", "cp", "--", tmp, str(UNIT_PATH)],
                           capture_output=True, text=True, timeout=10)
    finally:
        try:
            os.unlink(tmp)
        except OSError:
            pass
    if r.returncode != 0:
        raise RuntimeError((r.stderr or "cannot write the unit").strip()[:300])
    # B3: daemon-reload used to be fire-and-forget; a failed one would restart
    # the daemon on a half-loaded configuration with the old unit text already
    # gone. Check it and roll the file back when it fails.
    try:
        r = _systemctl("daemon-reload")
        detail = "" if r.returncode == 0 else \
            (r.stderr or r.stdout or "daemon-reload failed").strip()[:300]
    except Exception as exc:  # noqa: BLE001 - a sudo/systemd error is a reload failure
        detail = f"daemon-reload failed: {exc}"
    if detail:
        raise RuntimeError(
            f"comfyui: {detail}; {_rollback_unit(bak, backed_up)}")
    try:
        action("restart")
    except Exception as exc:  # noqa: BLE001 - any restart failure rolls back
        raise RuntimeError(
            f"comfyui: restart failed ({exc}); "
            f"{_rollback_unit(bak, backed_up)}") from exc
