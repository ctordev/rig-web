"""Strata engine collector: /v1/models poll + /v1/telemetry snapshot + /metrics live.

The telemetry snapshot is refreshed by a background thread at 1 Hz (a direct
GET to the engine's own versioned endpoint), so slot/queue/rate data is never
more than ~1 s stale while the SSE hub keeps its 2 Hz cadence. The /metrics
`live` block is polled in the same tick and published as `monitor.live`: it is
the only place the engine reports per-operation progress (prompt_read,
generated, tok_s) for a slot-less (parallel=0) model, whose /v1/telemetry
requests stay in state «admitted» with no counters. Degrades gracefully: if the
engine does not answer -> engine.up=false, monitor=null, no exception escapes.
"""
import json
import math
import threading
import time
import urllib.request
from pathlib import Path

import config
import fakes

_MONITOR_REFRESH_SEC = 1.0   # background refresh period
_MONITOR_STALE_SEC = 4.0     # ignore the cache older than this
_MONITOR_CACHE = {"ts": 0.0, "data": None, "live": None}
# {request id: slot} accumulated from every telemetry sample: the engine drops
# a request from its telemetry the moment it finishes and the /metrics history
# record carries no slot, so the slot a request ran on can only be caught
# while it runs — and short requests live well under the usage ledger's 5 s
# tick. The 1 Hz sample cadence here catches them; the ledger reads the map
# when a finished request's history record lands (usage.slot_map below).
_SLOT_MAP: dict = {}
_SLOT_MAP_LOCK = threading.Lock()
_SLOT_MAP_CAP = 4000      # bound the map: drop the oldest entries past it
# /metrics `live` fields the progress card shows: the operation's phase, its
# prefill and generation counters, and the live speeds
_LIVE_KEYS = (
    "state", "phase", "queued", "running", "prompt_tokens", "prompt_read",
    "prompt_total", "generated", "max_tokens", "elapsed_s", "tok_s",
    "tok_s_mean", "prefill_tok_s_mean", "reused",
)
_worker_lock = threading.Lock()
_worker_started = False
# the hub ticks at 2 Hz: one engine poll per second is plenty
_ENGINE_CACHE_SEC = 1.0
# guards the engine/parallel caches; never held across network or file I/O
_ENGINE_LOCK = threading.Lock()
_ENGINE_CACHE = {"ts": 0.0, "data": None}
# `parallel` the model's starter config declares, keyed by model id:
# /v1/models does not report it for slot-less models and the config JSON
# sits on disk, so it is resolved once per model, not once per collect.
# The entries expire though: a config edited on the rig (a new parallel,
# a rewritten starter) must reach the Strata tab without a service restart —
# the model list rescans every 3 s, this cache must not lag it forever.
_PARALLEL_CACHE: dict = {}
_PARALLEL_CACHE_SEC = 30.0


def _fake():
    # The engine snapshot is derived from the shared fake fixtures
    # (fakes.py), so it cannot drift from the model list any more —
    # the two used to be copies kept in sync by hand.
    t = time.time()
    util = 60.0 + 30.0 * math.sin(t / 7.0)
    cur = fakes.fake_current()
    return {"strata": {
        "engine": {
            "up": True,
            "model_id": cur["id"],
            "state": "loaded",
            "context": cur["context"],
            "parallel": cur["parallel"],
            "port": config.ENGINE_PORT,
        },
        "monitor": {
            # the real telemetry carries it and events._compact projects it
            # into the history; the fake has to as well or the shape diverges
            "sampled_at": t,
            "instance": {"state": "running", "uptime_s": int(t % 3600)},
            "model": {"id": cur["id"], "context": cur["context"],
                      "parallel": cur["parallel"]},
            "work": {
                "slots_requested": 4,
                "slots_effective": 4,
                "queued": int(abs(math.sin(t / 21.0)) * 3),
                "waiting": 0,
                "admission_rejected": 0,
                "slots": [
                    {"slot": i, "state": "busy" if i % 3 == 0 else "idle",
                     "held_tokens": 128 if i % 3 == 0 else 0,
                     "tok_s": round(util * (0.5 + 0.5 * math.sin(t / 3.0 + i)), 1)}
                    for i in range(4)
                ],
            },
            # the engine's /metrics `live` block, the progress card's source
            "live": {
                "state": "generating", "phase": "generating", "queued": 0, "running": 1,
                "prompt_tokens": 1024, "prompt_read": 1024, "prompt_total": 1024,
                "generated": int(t * 40 % 900), "max_tokens": 900,
                "elapsed_s": round(t % 24.0, 1), "tok_s": round(util, 1),
                "tok_s_mean": round(util * 0.95, 1), "prefill_tok_s_mean": 1800.0,
                "reused": 700,
            },
        },
    }}


def _poll_engine():
    """GET /v1/models with a short timeout, cached for 1 s. Engine dict or down-state.

    Returns a copy on both the hit and the miss: the cached object is shared
    by every caller, so no consumer may patch it in place."""
    now = time.monotonic()
    with _ENGINE_LOCK:
        data = _ENGINE_CACHE["data"]
        if data is not None and now - _ENGINE_CACHE["ts"] < _ENGINE_CACHE_SEC:
            return dict(data)
    result = _poll_engine_fresh()   # the poll itself runs outside the lock
    with _ENGINE_LOCK:
        _ENGINE_CACHE.update(ts=now, data=result)
    return dict(result)


def _poll_engine_fresh():
    try:
        req = urllib.request.Request(config.STRATA_API, method="GET")
        with urllib.request.urlopen(req, timeout=1.0) as resp:
            payload = json.loads(resp.read().decode("utf-8"))
        models = payload.get("data") or []
        if not models:
            return {"up": True, "model_id": "", "state": "unknown",
                    "context": 0, "parallel": 0, "port": config.ENGINE_PORT}
        m = models[0]
        status = m.get("status")
        state = (status.get("value") if isinstance(status, dict) else None) or m.get("state") or "loaded"
        return {
            "up": True,
            "model_id": m.get("id", ""),
            "state": state,
            "context": m.get("max_context_length") or m.get("context_length") or m.get("context") or 0,
            "parallel": m.get("n_parallel") or m.get("parallel") or 0,
            # the port this very poll succeeded on — where the engine's
            # built-in web app (and its Monitor tab) is served
            "port": config.ENGINE_PORT,
        }
    except Exception:
        return {"up": False, "model_id": "", "state": "down",
                "context": 0, "parallel": 0, "port": config.ENGINE_PORT}


def _conf_for_model(model_id):
    """Config path of the running model, via the parsed starter list (read-only).

    The starter text often names the model only inside the config (and the path goes
    through a shell variable), so the search goes through strata._scan_starters, which
    resolves model_name/config properly."""
    if not model_id:
        return None
    try:
        import strata as ctl
        item = ctl.find_model(model_id)
        if item and item.get("config"):
            p = Path(config.STRATA_DIR) / item["config"]
            if p.is_file():
                return str(p)
    except Exception:
        pass
    return None


def _config_field(conf, key):
    """A top-level field of the config JSON (0 when missing/unreadable)."""
    if not conf:
        return 0
    try:
        return int(json.loads(Path(conf).read_text()).get(key) or 0)
    except Exception:
        return 0


def _declared_parallel(model_id: str) -> int:
    """Slots the model's starter config declares (0 when unknown).

    /v1/models reports no `parallel` for slot-less models, so collect() fills
    it in from the config JSON. The lookup walks the starter list and reads
    the file — cached per model id (ids come from the engine's own list, a
    handful), it runs once per model per TTL window instead of once per
    second, yet a config edit on the rig surfaces within _PARALLEL_CACHE_SEC."""
    if not model_id:
        return 0
    now = time.monotonic()
    with _ENGINE_LOCK:
        hit = _PARALLEL_CACHE.get(model_id)
        if hit is not None and now - hit[0] < _PARALLEL_CACHE_SEC:
            return hit[1]
    par = _config_field(_conf_for_model(model_id), "parallel")
    with _ENGINE_LOCK:
        _PARALLEL_CACHE[model_id] = (now, par)
    return par


def _fetch_telemetry():
    """GET /v1/telemetry — the engine's versioned telemetry endpoint (schema 1).

    The same sanitized snapshot monitor.sh wraps (monitor.sh prefers this
    endpoint itself); a direct GET skips the shell+python startup (~0.16 s)
    per sample. None on any failure or schema mismatch — the view degrades
    to «монитор недоступен».
    """
    try:
        req = urllib.request.Request(config.STRATA_TELEMETRY, method="GET")
        with urllib.request.urlopen(req, timeout=1.5) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        if not isinstance(data, dict) or data.get("schema_version") != 1:
            return None
        return data
    except Exception:
        return None


def _fetch_live():
    """GET /metrics — the engine's `live` block: its own per-operation counters.

    Strata's monitor reads this endpoint, and for good reason: a model with no
    declared parallel slots runs on the singleton GEN path, which /v1/telemetry
    reports as one state («admitted») with no counters at all, while /metrics
    `live` carries the real progress — prompt_read/prompt_total while the prompt
    is read, generated/max_tokens and tok_s while it answers. Trimmed to the
    fields the UI shows; None on any failure.
    """
    try:
        req = urllib.request.Request(config.STRATA_METRICS, method="GET")
        with urllib.request.urlopen(req, timeout=1.5) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        live = data.get("live")
        if not isinstance(live, dict):
            return None
        out = {k: live.get(k) for k in _LIVE_KEYS if k in live}
        if not out:
            return None
        out["ts"] = data.get("time")
        return out
    except Exception:
        return None


def _note_slots(data):
    """Fold one telemetry snapshot's in-flight requests into the slot map."""
    try:
        fresh = {}
        for r in ((data.get("work") or {}).get("requests") or []):
            rid, sl = r.get("id"), r.get("slot")
            if rid is None or not isinstance(sl, (int, float)) or sl < 0:
                continue
            fresh[str(rid)] = int(sl)
        if not fresh:
            return
        with _SLOT_MAP_LOCK:
            _SLOT_MAP.update(fresh)
            if len(_SLOT_MAP) > _SLOT_MAP_CAP:   # drop the oldest entries
                for k in list(_SLOT_MAP)[: _SLOT_MAP_CAP // 4]:
                    del _SLOT_MAP[k]
    except Exception:
        pass


def slot_map() -> dict:
    """{request id: slot} seen in any telemetry sample so far (a copy).

    The journal's proof which execution path a request took: a request in
    this map ran on the slot path; one that never shows up either ran the
    lone GEN path or was too brief to be sampled — the usage ledger then
    falls back to the decode-interval overlap split."""
    with _SLOT_MAP_LOCK:
        return dict(_SLOT_MAP)


def _worker_loop():
    """Refresh the monitor snapshot every second, off the hub thread."""
    while True:
        t0 = time.monotonic()
        try:
            engine = _poll_engine()
            up = engine["up"]
            data = _fetch_telemetry() if up else None
            if data is not None:
                _note_slots(data)
            live = _fetch_live() if up else None
            _MONITOR_CACHE.update(ts=time.monotonic(), data=data, live=live)
        except Exception:
            pass
        time.sleep(max(0.05, _MONITOR_REFRESH_SEC - (time.monotonic() - t0)))


def _ensure_worker():
    global _worker_started
    if not _worker_started:
        with _worker_lock:
            if not _worker_started:
                _worker_started = True
                threading.Thread(target=_worker_loop, daemon=True,
                                 name="rig-web-monitor").start()


def _monitor_snapshot():
    """Latest cached snapshot; the worker thread fills it at 1 Hz.

    The /metrics `live` block rides along under `monitor.live` — the engine's
    own progress counters, which the telemetry snapshot does not carry for a
    slot-less (parallel=0) request. Cold start fetches once synchronously so
    the first paint is not empty.
    """
    _ensure_worker()
    cache = _MONITOR_CACHE
    if cache["ts"] == 0.0:
        _MONITOR_CACHE.update(ts=time.monotonic(), data=_fetch_telemetry(), live=_fetch_live())
        cache = _MONITOR_CACHE
    if cache["data"] is None or time.monotonic() - cache["ts"] > _MONITOR_STALE_SEC:
        return None
    if cache["live"] is None:
        return cache["data"]
    return {**cache["data"], "live": cache["live"]}


def collect() -> dict:
    if config.FAKE:
        return _fake()
    engine = _poll_engine()
    monitor = None
    if engine["up"]:
        if not engine["parallel"]:
            engine["parallel"] = _declared_parallel(engine["model_id"])
        monitor = _monitor_snapshot()
    return {"strata": {"engine": engine, "monitor": monitor}}
