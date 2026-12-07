"""Strata model management: list starters, start/stop, engine state.

Read-only towards /home/ashirin/Strata (starters, configs, rig-stop.sh).
In fake mode start/stop do nothing and answer {"ok": true, "fake": true}.
"""
import json
import os
import re
import subprocess
import time
from pathlib import Path

import config

_CONFIG_RE = re.compile(r"""--config\s+["']?([^\s"']*strata-[^\s"']*\.json)""")

# The events hub ticks at 2 Hz and _conf_for_model() resolves the running
# model through find_model() -> list_models(); a 3 s cache keeps the starter
# directory scan off the hot path (the `models` SSE poll is 5 s anyway).
_LIST_CACHE_SEC = 3.0
_LIST_CACHE = {"ts": 0.0, "data": None}

# Built-in fallback list for fake mode on a machine without the Strata dir.
# Starter names here are placeholders; the real list comes from run-*.sh.
_FAKE_MODELS = [
    {"id": "qwen4-35b-a3b-ud-q4_k_xl-p16-256k",
     "name": "Qwen4-35B-A3B 256K, 16 slots",
     "starter": "run-qwen4-256k-p16.sh", "config": "strata-qwen4-256k-p16.json",
     "context": 262144, "parallel": 16},
    {"id": "qwen4-35b-a3b-ud-q4_k_xl-p8-512k",
     "name": "Qwen4-35B-A3B 512K, 8 slots",
     "starter": "run-qwen4-512k-p8.sh", "config": "strata-qwen4-512k-p8.json",
     "context": 524288, "parallel": 8},
    {"id": "qwen4-35b-a3b-ud-q4_k_xl-p4",
     "name": "Qwen4-35B-A3B 1M, 4 slots",
     "starter": "run-qwen4-1m-p4.sh", "config": "strata-qwen4-1m-p4.json",
     "context": 1048576, "parallel": 4},
    {"id": "hy4-flash-sq-96",
     "name": "Hy4-Flash SQ 96",
     "starter": "run-hy4-flash-sq96.sh", "config": "strata-hy4-flash-sq96.json",
     "context": 98304, "parallel": 1},
    {"id": "hy4-flash-sq-96-128k",
     "name": "Hy4-Flash SQ 128K",
     "starter": "run-hy4-flash-sq96-128k.sh", "config": "strata-hy4-flash-sq96-128k.json",
     "context": 131072, "parallel": 1},
    {"id": "hy4-flash-sq-96-256k",
     "name": "Hy4-Flash SQ 256K",
     "starter": "run-hy4-flash-sq96-256k.sh", "config": "strata-hy4-flash-sq96-256k.json",
     "context": 262144, "parallel": 1},
    {"id": "hy4-flash-sq-96-512k",
     "name": "Hy4-Flash SQ 512K",
     "starter": "run-hy4-flash-sq96-512k.sh", "config": "strata-hy4-flash-sq96-512k.json",
     "context": 524288, "parallel": 1},
    {"id": "swift-1.5-iq3_s",
     "name": "Swift 1.5 IQ3_S",
     "starter": "run-swift-1.5-iq3_s.sh", "config": "strata-swift-1.5-iq3_s.json",
     "context": 262144, "parallel": 1},
    {"id": "qwen3.8-flash-next-unsloth-ud-q4_k_xl",
     "name": "Qwen3.8-Flash-Next UD Q4_K_XL, 4 slots",
     "starter": "run-qwen3.8-flash-next-unsloth.sh",
     "config": "strata-qwen3.8-flash-next-unsloth.json",
     "context": 262144, "parallel": 4},
]


def _model_id_from_starter(starter_name: str) -> str:
    """run-qwen4-256k-p16.sh -> qwen4-256k-p16 (used as model id fallback)."""
    return starter_name[len("run-"):-len(".sh")] if starter_name.startswith("run-") \
        else Path(starter_name).stem


def _family_of(model_id: str) -> str:
    """Model family = first token of the id: qwen4-… -> qwen4, hy4-… -> hy4."""
    return (model_id or "").split("-", 1)[0] or "?"


def _parse_config(path: Path) -> dict:
    """Extract model_name, parallel, --max-context from a strata config JSON."""
    out = {"model_name": "", "parallel": 0, "context": 0}
    try:
        data = json.loads(path.read_text())
    except (OSError, json.JSONDecodeError):
        return out
    if isinstance(data, dict):
        name = data.get("model_name") or data.get("name")
        if not name and isinstance(data.get("model"), dict):
            name = data["model"].get("name")
        out["model_name"] = str(name or "")
        par = data.get("parallel") or data.get("n_parallel") or 0
        args = data.get("args") or []
        if isinstance(args, str):
            args = args.split()
        for i, a in enumerate(args):
            if a == "--parallel" and i + 1 < len(args):
                par = par or _to_int(args[i + 1])
            elif a.startswith("--parallel="):
                par = par or _to_int(a.split("=", 1)[1])
        out["parallel"] = int(par or 0)
        ctx = 0
        for i, a in enumerate(args):
            if a == "--max-context" and i + 1 < len(args):
                ctx = _to_int(args[i + 1])
                break
            if a.startswith("--max-context="):
                ctx = _to_int(a.split("=", 1)[1])
                break
        if not ctx:
            ctx = _to_int(data.get("max_context_length") or data.get("context_length") or 0)
        out["context"] = ctx
    return out


def _to_int(x):
    try:
        return int(float(x))
    except (TypeError, ValueError):
        return 0


def _scan_starters() -> list[dict]:
    """Walk run-*.sh in STRATA_DIR, parse --config and the config itself."""
    items = []
    directory = Path(config.STRATA_DIR)
    if not directory.is_dir():
        return items
    for starter in sorted(directory.glob("run-*.sh")):
        try:
            text = starter.read_text(errors="replace")
        except OSError:
            continue
        m = _CONFIG_RE.search(text)
        cfg_path = None
        if m:
            raw = m.group(1)
            candidate = Path(raw)
            if not (candidate.is_absolute() and candidate.is_file()):
                # The starter paths usually go through a shell variable ("$D/strata-x.json"):
                # the config sits next to the starter, so resolve by basename.
                candidate = directory / candidate.name
            cfg_path = candidate
        cfg_name = cfg_path.name if cfg_path else ""
        cfg = _parse_config(cfg_path) if cfg_path and cfg_path.is_file() else {}
        model_id = cfg.get("model_name") or _model_id_from_starter(starter.name)
        items.append({
            "id": model_id,
            "name": cfg.get("model_name") or model_id,
            "family": _family_of(model_id),
            "starter": starter.name,
            "config": cfg_name,
            "context": cfg.get("context", 0),
            "parallel": cfg.get("parallel", 0),
        })
    return items


def _engine_current() -> str:
    """Model id currently served by the engine, '' if down/unknown."""
    if config.FAKE:
        return ""
    try:
        from collectors.strata import _poll_engine
        eng = _poll_engine()
        return eng["model_id"] if eng["up"] else ""
    except Exception:
        return ""


def list_models() -> dict:
    """GET /api/models payload (cached for a few seconds)."""
    now = time.monotonic()
    if _LIST_CACHE["data"] is not None and now - _LIST_CACHE["ts"] < _LIST_CACHE_SEC:
        return _LIST_CACHE["data"]
    items = _scan_starters()
    if config.FAKE and not items:
        items = [dict(m) for m in _FAKE_MODELS]
    current = _engine_current()
    for it in items:
        it["running"] = bool(current) and it["id"] == current
        it.setdefault("family", _family_of(it["id"]))
    # grouped listing: family first, then the biggest context within a family
    items.sort(key=lambda it: (it.get("family", ""), -it.get("context", 0), it["id"]))
    result = {"current": current, "items": items}
    _LIST_CACHE.update(ts=now, data=result)
    return result


def find_model(model_id: str) -> dict | None:
    for it in list_models()["items"]:
        if it["id"] == model_id:
            return it
    return None


def start_model(model_id: str) -> dict:
    """Start a model starter in the background. Returns {"ok": ...} or raises."""
    item = find_model(model_id)
    if item is None:
        return {"ok": False, "code": 404, "error": "unknown model"}
    if config.FAKE:
        return {"ok": True, "fake": True}
    if item["running"]:
        return {"ok": False, "code": 409, "error": "already running"}
    starter = Path(config.STRATA_DIR) / item["starter"]
    if not starter.is_file():
        return {"ok": False, "code": 404, "error": f"starter not found: {starter}"}
    # stdout/stderr go to the log file; the UI streams that file to the client
    # as terminal output (engine_stream -> /ws/log -> xterm). FORCE_COLOR keeps
    # the terminal look (colours) even though stdout is not a tty. nohup plus
    # setsid plus the unit's KillMode=process make the engine survive every
    # rig-web restart — the UI must NEVER stop the running model (a pty here
    # was tried and rejected: closing its master at restart SIGHUPs the engine).
    log_path = config.LOG_DIR / f"rig-web-{model_id}.log"
    log = open(log_path, "ab")
    env = dict(os.environ, FORCE_COLOR="1", COLORTERM="truecolor")
    try:
        subprocess.Popen(
            ["setsid", "nohup", "bash", str(starter)],
            stdout=log, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
            start_new_session=True, cwd=str(starter.parent), env=env,
        )
    finally:
        log.close()
    return {"ok": True}


def stop_model(model_id: str) -> dict:
    """Stop the engine via rig-stop.sh."""
    item = find_model(model_id)
    if item is None:
        return {"ok": False, "code": 404, "error": "unknown model"}
    if config.FAKE:
        return {"ok": True, "fake": True}
    if not item["running"]:
        return {"ok": False, "code": 409, "error": "not running"}
    stop_script = Path(config.STRATA_DIR) / "rig-stop.sh"
    if not stop_script.is_file():
        return {"ok": False, "code": 500, "error": f"stop script missing: {stop_script}"}
    try:
        out = subprocess.run(["bash", str(stop_script)], capture_output=True,
                             text=True, timeout=30)
    except subprocess.TimeoutExpired:
        return {"ok": False, "code": 500, "error": "rig-stop.sh timed out"}
    if out.returncode != 0:
        return {"ok": False, "code": 500, "error": out.stderr.strip() or "rig-stop.sh failed"}
    return {"ok": True}
