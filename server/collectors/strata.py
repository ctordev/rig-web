"""Strata engine collector: /v1/models poll + monitor.sh snapshot.

The monitor snapshot is refreshed by a background thread at 1 Hz (the script
itself takes ~0.16 s), so slot/queue/rate data is never more than ~1 s stale
while the SSE hub keeps its 2 Hz cadence. Degrades gracefully: if the engine
does not answer -> engine.up=false, monitor=null, no exception escapes.
"""
import json
import math
import os
import subprocess
import threading
import time
import urllib.request
from pathlib import Path

import config

_MONITOR_REFRESH_SEC = 1.0   # background refresh period
_MONITOR_STALE_SEC = 4.0     # ignore the cache older than this
_MONITOR_CACHE = {"ts": 0.0, "data": None, "conf": None}
_worker_lock = threading.Lock()
_worker_started = False
# the hub ticks at 2 Hz: one engine poll per second is plenty
_ENGINE_CACHE_SEC = 1.0
_ENGINE_CACHE = {"ts": 0.0, "data": None}


def _fake():
    t = time.time()
    util = 60.0 + 30.0 * math.sin(t / 7.0)
    return {"strata": {
        "engine": {
            "up": True,
            "model_id": "qwen4-35b-a3b-ud-q4_k_xl-p16-256k",
            "state": "loaded",
            "context": 262144,
            "parallel": 16,
            "port": 8080,
        },
        "monitor": {
            "instance": {"state": "running", "uptime_s": int(t % 3600)},
            "model": {"id": "qwen4-35b-a3b-ud-q4_k_xl-p16-256k",
                      "context": 262144, "parallel": 16},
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
        },
    }}


def _poll_engine():
    """GET /v1/models with a short timeout, cached for 1 s. Engine dict or down-state."""
    now = time.monotonic()
    if _ENGINE_CACHE["data"] is not None and now - _ENGINE_CACHE["ts"] < _ENGINE_CACHE_SEC:
        return dict(_ENGINE_CACHE["data"])   # a copy: collect() may fill in `parallel`
    result = _poll_engine_fresh()
    _ENGINE_CACHE.update(ts=now, data=result)
    return result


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


def _run_monitor(conf):
    """One `<MONITOR> --once --json` run (~0.16 s); None on any failure."""
    if not os.path.exists(config.MONITOR):
        return None
    env = dict(os.environ)
    if conf:
        env["CONF"] = conf
    try:
        out = subprocess.run([config.MONITOR, "--once", "--json"],
                             capture_output=True, text=True, timeout=4, env=env)
        if out.returncode != 0:
            return None
        return json.loads(out.stdout)
    except Exception:
        return None


def _worker_loop():
    """Refresh the monitor snapshot every second, off the hub thread."""
    while True:
        t0 = time.monotonic()
        try:
            engine = _poll_engine()
            conf = _conf_for_model(engine["model_id"]) if engine["up"] else None
            data = _run_monitor(conf) if engine["up"] else None
            _MONITOR_CACHE.update(ts=time.monotonic(), data=data, conf=conf)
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


def _monitor_snapshot(conf):
    """Latest cached snapshot; the worker thread fills it at 1 Hz.

    Cold start fetches once synchronously so the first paint is not empty.
    """
    _ensure_worker()
    cache = _MONITOR_CACHE
    if cache["ts"] == 0.0:
        _MONITOR_CACHE.update(ts=time.monotonic(), data=_run_monitor(conf), conf=conf)
        cache = _MONITOR_CACHE
    if (cache["data"] is None or cache["conf"] != conf
            or time.monotonic() - cache["ts"] > _MONITOR_STALE_SEC):
        return None
    return cache["data"]


def collect() -> dict:
    if config.FAKE:
        return _fake()
    engine = _poll_engine()
    monitor = None
    if engine["up"]:
        conf = _conf_for_model(engine["model_id"])
        if not engine["parallel"]:
            engine["parallel"] = _config_field(conf, "parallel")   # /v1/models does not report it
        monitor = _monitor_snapshot(conf)
        if isinstance(monitor, dict) and "snapshot" in monitor:
            monitor = monitor.get("snapshot")   # monitor.sh wraps: {schema_version, ok, snapshot}
    return {"strata": {"engine": engine, "monitor": monitor}}
