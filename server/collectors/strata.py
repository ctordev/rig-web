"""Strata engine collector: /v1/models poll + monitor.sh snapshot (cached 5 s).

Degrades gracefully: if the engine does not answer -> engine.up=false,
monitor=null, no exception escapes.
"""
import json
import math
import os
import subprocess
import time
import urllib.request

import config

_MONITOR_CACHE_SEC = 5.0
_MONITOR_CACHE = {"ts": 0.0, "data": None, "conf": None}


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
        },
        "monitor": {
            "instance": {"state": "running", "uptime_s": int(t % 3600)},
            "model": {"id": "qwen4-35b-a3b-ud-q4_k_xl-p16-256k",
                      "context": 262144, "parallel": 16},
            "work": {
                "slots": [
                    {"idx": i, "state": "busy" if i % 3 == 0 else "idle",
                     "tok_s": round(util * (0.5 + 0.5 * math.sin(t / 3.0 + i)), 1),
                     "queued": 0}
                    for i in range(4)
                ],
                "queue_len": int(abs(math.sin(t / 21.0)) * 3),
                "admission": "open",
            },
        },
    }}


def _poll_engine():
    """GET /v1/models with a short timeout. Returns engine dict or None."""
    try:
        req = urllib.request.Request(config.STRATA_API, method="GET")
        with urllib.request.urlopen(req, timeout=1.0) as resp:
            payload = json.loads(resp.read().decode("utf-8"))
        models = payload.get("data") or []
        if not models:
            return {"up": True, "model_id": "", "state": "unknown",
                    "context": 0, "parallel": 0}
        m = models[0]
        return {
            "up": True,
            "model_id": m.get("id", ""),
            "state": m.get("state", "loaded"),
            "context": m.get("max_context_length") or m.get("context") or 0,
            "parallel": m.get("n_parallel") or m.get("parallel") or 0,
        }
    except Exception:
        return {"up": False, "model_id": "", "state": "down",
                "context": 0, "parallel": 0}


def _conf_for_model(model_id):
    """Find strata-*.json config of the running model in STRATA_DIR (read-only)."""
    if not model_id or not os.path.isdir(str(config.STRATA_DIR)):
        return None
    for entry in os.listdir(config.STRATA_DIR):
        if not entry.startswith("run-") or not entry.endswith(".sh"):
            continue
        try:
            with open(config.STRATA_DIR / entry) as f:
                text = f.read()
        except OSError:
            continue
        if model_id in text or entry.replace("run-", "").replace(".sh", "") == model_id:
            for marker in ("strata-",):
                idx = text.find(marker)
                while idx != -1:
                    end = text.find(".json", idx)
                    if end == -1:
                        break
                    name = text[idx:end + 5]
                    path = config.STRATA_DIR / name
                    if path.exists():
                        return str(path)
                    idx = text.find(marker, idx + 1)
    return None


def _monitor_snapshot(conf):
    """Run `<MONITOR> --once --json` with CONF=<conf>, cached for 5 s."""
    now = time.monotonic()
    if (_MONITOR_CACHE["data"] is not None and _MONITOR_CACHE["conf"] == conf
            and now - _MONITOR_CACHE["ts"] < _MONITOR_CACHE_SEC):
        return _MONITOR_CACHE["data"]
    if not os.path.exists(config.MONITOR):
        return None
    env = dict(os.environ)
    if conf:
        env["CONF"] = conf
    try:
        out = subprocess.run([config.MONITOR, "--once", "--json"],
                             capture_output=True, text=True, timeout=4, env=env)
        if out.returncode != 0:
            data = None
        else:
            data = json.loads(out.stdout)
    except Exception:
        data = None
    _MONITOR_CACHE.update(ts=now, data=data, conf=conf)
    return data


def collect() -> dict:
    if config.FAKE:
        return _fake()
    engine = _poll_engine()
    monitor = None
    if engine["up"]:
        conf = _conf_for_model(engine["model_id"])
        monitor = _monitor_snapshot(conf)
    return {"strata": {"engine": engine, "monitor": monitor}}
