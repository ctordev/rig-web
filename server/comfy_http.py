"""ComfyUI HTTP layer: /queue, /history, /inventory and the prompt resolver.

``import comfy`` re-exports everything here. The daemon's URL base
(``BASE``) and the queue-drain edge (``_last_running``) live in the facade;
``_store_prompt_graph`` writes the facade's ``_LAST_MODEL`` through it, so
the rebind stays visible to ``status()`` and the stage journal.
"""
import json
import math
import queue as _queue
import threading
import time
import urllib.parse
import urllib.request

import comfy_stages  # the resolver names the stage intervals it backfills


def _dict(value) -> dict:
    """The value when it is a JSON object, an empty dict otherwise.

    ComfyUI answers are parsed with json.loads, so a valid JSON array/string
    is not an error — but every consumer here expects an object, and one
    unexpected shape must degrade the block, not raise a 500.
    """
    return value if isinstance(value, dict) else {}


def _list(value) -> list:
    """The value when it is a JSON array, an empty list otherwise."""
    return value if isinstance(value, list) else []


def _finite(value) -> float | None:
    """A finite JSON number; bool/strings/NaN/Infinity/garbage -> None."""
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    try:
        number = float(value)
    except (TypeError, ValueError, OverflowError):
        return None
    return number if math.isfinite(number) else None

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


# --------------------------------------------------------------------- http

def _http(path: str, timeout: float = 3.0):
    import comfy  # the facade owns BASE (built from PORT)
    try:
        with urllib.request.urlopen(f"{comfy.BASE}{path}", timeout=timeout) as r:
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
    sampler knobs and the latent size. The full workflow stays on the rig.

    Valid JSON of an unexpected shape (a list, a string, nodes whose inputs
    are not an object) degrades to an empty summary instead of raising."""
    if not isinstance(prompt, dict):
        prompt = {}
    files: list[str] = []
    loras: list[str] = []
    primary = None
    steps = cfg = sampler = seed = width = height = None
    for node in prompt.values():
        if not isinstance(node, dict):
            continue
        inp = node.get("inputs")
        if not isinstance(inp, dict):
            continue
        for key in _MODEL_KEYS:
            val = inp.get(key)
            if not isinstance(val, str) or not val or val in files:
                continue
            files.append(val)
            if key in ("ckpt_name", "unet_name") and primary is None:
                primary = val
            elif key == "lora_name":
                loras.append(val)
        steps_num = _finite(inp.get("steps"))
        if steps is None and steps_num is not None:
            steps = int(steps_num)
        cfg_num = _finite(inp.get("cfg"))
        if cfg is None and cfg_num is not None:
            cfg = round(cfg_num, 2)
        if sampler is None and isinstance(inp.get("sampler_name"), str):
            sampler = inp["sampler_name"]
        seed_num = _finite(inp.get("seed"))
        if seed is None and seed_num is not None:
            seed = int(seed_num)
        width_num = _finite(inp.get("width"))
        if width is None and width_num is not None:
            width = int(width_num)
        height_num = _finite(inp.get("height"))
        if height is None and height_num is not None:
            height = int(height_num)
    return {
        "files": files,
        "primary": primary or (files[0] if files else ""),
        "loras": loras,
        "nodes": len(prompt),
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
            for k, node in prompt.items() if isinstance(node, dict)
        },
    }


def _queue_items(queue: dict | None) -> tuple[list[dict], list[dict]]:
    """Running and pending queue entries as summaries.

    A valid JSON answer of the wrong shape (a list queue, a non-array
    queue_running, non-array entries) yields no rows, not an exception."""
    running: list[dict] = []
    pending: list[dict] = []
    if not isinstance(queue, dict):
        return running, pending
    for key, bucket in (("running", running), ("pending", pending)):
        items = queue.get(f"queue_{key}")
        if not isinstance(items, list):
            continue
        for item in items:
            if not isinstance(item, (list, tuple)) or len(item) < 3:
                continue
            number, pid, prompt = item[0], str(item[1]), item[2]
            meta = _summarize_prompt(prompt if isinstance(prompt, dict) else {})
            meta.update({"id": pid, "number": number})
            bucket.append(meta)
    return running, pending


def _remember(running: list[dict]) -> None:
    """Stamp the running transition (the elapsed-time anchor).

    ``_seen`` is filled only from ``queue_running``: a pending job must not
    start its clock while it waits behind another prompt.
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
        prompt = entry.get("prompt")
        prompt_dict = (prompt[2] if isinstance(prompt, (list, tuple))
                       and len(prompt) > 2 and isinstance(prompt[2], dict)
                       else prompt if isinstance(prompt, dict) else {})
        meta = _summarize_prompt(prompt_dict)
        status = entry.get("status")
        if not isinstance(status, dict):
            status = {}
        start_ms = end_ms = None
        cached_nodes = 0
        error = ""
        messages = status.get("messages")
        for msg in messages if isinstance(messages, list) else []:
            if not isinstance(msg, (list, tuple)) or not msg:
                continue
            event, payload = msg[0], (msg[1] if len(msg) > 1 else {})
            if not isinstance(payload, dict):
                payload = {}
            ts = _finite(payload.get("timestamp"))
            if event == "execution_start":
                if ts is not None:
                    start_ms = ts
            elif event == "execution_cached":
                nodes = payload.get("nodes")
                cached_nodes = len(nodes) if isinstance(nodes, list) else 0
            elif event in ("execution_success", "execution_error", "execution_interrupted"):
                if ts is not None:
                    end_ms = ts
            if event == "execution_error":
                error = str(payload.get("exception_message")
                            or payload.get("exception_type") or "")
        status_str = status.get("status_str")
        if not isinstance(status_str, str) or not status_str:
            status_str = "success" if status.get("completed") else "error"
        if status_str == "success":
            ok += 1
        else:
            err += 1
        dur = None
        sec_per_step = None
        if start_ms is not None and end_ms is not None and end_ms >= start_ms:
            candidate = end_ms - start_ms
            if math.isfinite(candidate):
                dur = candidate
                durations.append(dur)
                if meta["steps"]:
                    step_value = dur / 1000.0 / meta["steps"]
                    if math.isfinite(step_value):
                        sec_per_step = step_value
                        per_step.append(sec_per_step)
        cached.append(cached_nodes)
        outputs = entry.get("outputs")
        out_count = 0
        if isinstance(outputs, dict):
            for out in outputs.values():
                if isinstance(out, dict):
                    for val in out.values():
                        if isinstance(val, list):
                            out_count += len(val)
        at = (end_ms if end_ms is not None else
              start_ms if start_ms is not None else 0) / 1000.0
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
    # whichever one sorts first, and the headline numbers must come from it.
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
                    # even though there is no fresh data.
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
        if not isinstance(key, str) or key in _NON_MODEL:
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
        except Exception:  # noqa: BLE001 - inventory is best-effort telemetry
            # A dead daemon must not spawn one doomed thread per status
            # poll: back off for the refresh interval, as _maybe_history
            # does.
            with _lock:
                _inventory["ts"] = time.time()
        finally:
            with _lock:
                _refreshing["inventory"] = False

    # Thread creation itself can fail (exhaustion) — that must not turn a
    # status poll into a 500 either.
    try:
        threading.Thread(target=work, daemon=True,
                         name="rig-web-comfy-inventory").start()
    except Exception:  # noqa: BLE001 - thread exhaustion: retry on a later poll
        with _lock:
            _inventory["ts"] = time.time()
            _refreshing["inventory"] = False


# ------------------------------------------------------- prompt graph cache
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


def _store_prompt_graph(pid: str, prompt: dict, queue_pids=None) -> bool:
    """Cache the class map/model of one resolved prompt (resolver thread)."""
    import comfy  # the facade owns _LAST_MODEL (the tests rebind it there)
    meta = _summarize_prompt(prompt if isinstance(prompt, dict) else {})
    classes = meta.pop("classes", None) or {}
    model = meta.get("primary") or "—"
    with _nodes_lock:
        _put_node_classes_locked(pid, classes, keep=queue_pids or ())
        _put_run_model_locked(pid, model, keep=queue_pids or ())
    comfy_stages._update_open_model(pid, model)
    comfy_stages._backfill_stages(pid, classes, model)
    if meta.get("primary"):
        comfy._LAST_MODEL = meta["primary"]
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
        running = queue.get("queue_running")
        pending = queue.get("queue_pending")
        items = ((running if isinstance(running, list) else [])
                 + (pending if isinstance(pending, list) else []))
        for item in items:
            if not isinstance(item, (list, tuple)) or len(item) < 2:
                continue
            item_pid = str(item[1])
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
        # One fallback fetch, the bounded one (the same window the status
        # poll reads): the unbounded /history would pull the daemon's
        # whole history for the same chance of a hit.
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
        # A cooldown that elapsed serves no purpose: drop it, or the dict
        # grows with every failed prompt for the whole process lifetime
        # (the worker adds one entry per failed resolve).
        for old in [p for p, until in _PROMPT_RETRY_AFTER.items()
                    if until <= now]:
            del _PROMPT_RETRY_AFTER[old]
        if pid in _PROMPT_SEEN or pid in _PROMPT_QUEUED:
            return
        if _PROMPT_RETRY_AFTER.get(pid, 0.0) > now:
            return
        if not _start_prompt_worker_locked():
            return
        _PROMPT_QUEUED.add(pid)
        _prompt_queue.put(pid)
