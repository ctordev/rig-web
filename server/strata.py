"""Strata model management: list starters, start/stop, engine state.

Read-only towards /home/ashirin/Strata (starters, configs, rig-stop.sh).
In fake mode start/stop do nothing and answer {"ok": true, "fake": true}.
"""
import json
import os
import re
import subprocess
import threading
import time
from pathlib import Path

import config

# Every spelling that occurs in the starters: `--config path` and `--config=path`
# (the = form used to be missed, silently yielding context/parallel = 0), plus
# the setup-generated form that quotes every exec argument on its own —
# `--config "path"` and `"--config" "path"` (the fully quoted flag kept the
# config from being found at all, so inkling/ultra showed context/parallel 0).
_CONFIG_RE = re.compile(r"""--config["']?\s*=?["']?\s*([^\s"']*strata-[^\s"']*\.json)""")

# The events hub ticks at 2 Hz and _conf_for_model() resolves the running
# model through find_model() -> list_models(); a 3 s cache keeps the starter
# directory scan off the hot path (the `models` SSE poll is 5 s anyway).
_LIST_CACHE_SEC = 3.0
_LIST_CACHE = {"ts": 0.0, "data": None}

# ---------------------------------------------------- start/stop serialization
# The engine is visible only through /v1/models, which does not know about
# a model for its whole load (40-120 s) and sits behind caches (1 s engine,
# 3 s list). Without mutual exclusion: a second start in that window ran a
# second starter whose rig-stop.sh killed the first load right after the
# API had answered 202; a stop in the window was refused with 409 although
# rig-stop.sh is the ONLY way to abort a load; and a start a few seconds
# after readiness killed the freshly loaded model on a stale "down". One
# lock guards the registry below plus an uncached engine check, making the
# decide-and-launch step atomic against every other start/stop call.
_ctl_lock = threading.Lock()
# model_id -> monotonic ts of the accepted start request; cleared by the
# watcher when the load resolves, by stop_model, or by the TTL below
_starting: dict[str, float] = {}
# A load takes 40-120 s; the TTL only bounds an entry whose starter died
# silently — stop_model clears the entry explicitly, it is not a timer.
_STARTING_TTL_SEC = 300.0
# model_id -> monotonic ts of the rig-stop.sh run in flight. The guard is
# installed under the lock BEFORE the script starts and dropped in finally:
# with the lock released for the run, a failing rig-stop.sh used to leave
# neither a load guard nor a running script guard, so a parallel start could
# launch a starter into a half-killed engine.
_stopping: dict[str, float] = {}
# rig-stop.sh kills the engine and waits for it to go; 90 s is the script's
# budget, the TTL only bounds an entry whose process died without its finally
# (service killed mid-stop), it is not a timer.
_STOP_TIMEOUT_SEC = 90.0
_STOPPING_TTL_SEC = 120.0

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

# Fake mode must agree with the collector (collectors/strata.py::_fake
# reports engine.up=true with exactly this model, kept in sync by hand):
# the model list marks it running too — otherwise the dashboard and the
# model list contradict each other.
_FAKE_CURRENT = "qwen4-35b-a3b-ud-q4_k_xl-p16-256k"


def _model_id_from_starter(starter_name: str) -> str:
    """run-qwen4-256k-p16.sh -> qwen4-256k-p16 (used as model id fallback)."""
    return starter_name[len("run-"):-len(".sh")] if starter_name.startswith("run-") \
        else Path(starter_name).stem


def _family_of(model_id: str) -> str:
    """Model family = first token of the id: qwen4-… -> qwen4."""
    return (model_id or "").split("-", 1)[0] or "?"


def _parse_config(path: Path) -> dict:
    """Extract model_name, parallel and the context flag from a strata config JSON.

    The context flag is spelled --max-context on the GGUF builds (qwen4exp)
    and --max-ctx on the .strata builds (strata-q4-lite: Compact/Balanced/
    Ultra), so both spellings are accepted."""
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
        if not isinstance(args, (list, tuple)):
            args = []
        # The setup-generated configs quote every token on its own —
        # "args": "\"--parallel\" \"4\"" — or keep such tokens as list
        # entries; a leftover quote hides the flag, so parallel/context read 0.
        args = [a.strip("\"'") if isinstance(a, str) else str(a) for a in args]
        for i, a in enumerate(args):
            if a == "--parallel" and i + 1 < len(args):
                par = _to_int(par) or _to_int(args[i + 1])
            elif a.startswith("--parallel="):
                par = _to_int(par) or _to_int(a.split("=", 1)[1])
        # _to_int, never int(): "parallel": "auto" raised ValueError here, and
        # an exception in _scan_starters emptied /api/models and turned every
        # start/stop into a 500
        out["parallel"] = _to_int(par)
        ctx = 0
        for i, a in enumerate(args):
            if a in ("--max-context", "--max-ctx") and i + 1 < len(args):
                ctx = _to_int(args[i + 1])
                break
            if a.startswith(("--max-context=", "--max-ctx=")):
                ctx = _to_int(a.split("=", 1)[1])
                break
        if not ctx:
            ctx = _to_int(data.get("max_context_length") or data.get("context_length") or 0)
        out["context"] = ctx
    return out


def _to_int(x):
    """Never raises: configs carry "auto"/null/Infinity and one bad value
    inside _scan_starters used to empty the whole model list."""
    try:
        return int(float(x))
    except (TypeError, ValueError, OverflowError):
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
        return _FAKE_CURRENT
    try:
        from collectors.strata import _poll_engine
        eng = _poll_engine()
        return eng["model_id"] if eng["up"] else ""
    except Exception:
        return ""


def _engine_state_fresh() -> dict:
    """Uncached /v1/models poll, bypassing both caches. The start/stop
    decision must not act on a cache entry from before the model became
    ready: a stale 'down' let a second start kill the loaded model."""
    try:
        from collectors.strata import _poll_engine_fresh
        return _poll_engine_fresh()
    except Exception:
        return {"up": False, "model_id": "", "state": "down"}


def _expire_stopping() -> None:
    """Drop stop entries whose run died without its finally (the service was
    killed mid-stop). Called with _ctl_lock held."""
    if not _stopping:
        return
    now = time.monotonic()
    for mid, ts in list(_stopping.items()):
        if now - ts > _STOPPING_TTL_SEC:
            _stopping.pop(mid, None)


def _clear_starting(model_id: str) -> None:
    """Drop the load guard; takes the lock itself, never call under it."""
    with _ctl_lock:
        _starting.pop(model_id, None)


def _watch_start(model_id: str, preexisting: str = "") -> None:
    """Drop the _starting entry once THIS load's outcome is visible on the port.

    `preexisting` is the model the engine served when the start was accepted.
    On an A->B switch the old engine keeps answering /v1/models for A for the
    first seconds of B's load, and the entry used to be dropped on that very
    first poll (~2 s) — B finished loading unguarded, and the next start
    launched a second starter whose rig-stop.sh killed it. So "up with a named
    model" says nothing: the load counts as resolved only when the engine was
    seen DOWN and then came up with exactly this id (a `preexisting` equal to
    this id needs no down — it already served before the start). Everything
    else — up with another id, or with no id yet while the engine boots — is
    ambiguous and keeps waiting; stop_model and the TTL stay the escapes."""
    deadline = time.monotonic() + _STARTING_TTL_SEC
    seen_down = False
    while time.monotonic() < deadline:
        time.sleep(2.0)
        # uncached: the 1 s engine cache may still hold the pre-start answer
        eng = _engine_state_fresh()
        with _ctl_lock:
            if model_id not in _starting:
                return  # stop_model or the TTL already resolved it
            if not eng.get("up"):
                # a load looks exactly like "down"; remembering it is what
                # makes a later "up" provably the model that came up now
                seen_down = True
                continue
            current = eng.get("model_id") or ""
            if current == model_id and (seen_down or preexisting == model_id):
                _starting.pop(model_id, None)
                return
            # up with a foreign id (the previous model still serving) or with
            # an empty one (engine booted, no model registered yet): neither
            # tells us how THIS load ended — keep the guard
    # the load never showed up on the port (starter died?): let start/stop
    # act on the engine again instead of a stale 409
    with _ctl_lock:
        _starting.pop(model_id, None)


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
    # streams first (ascending), ties broken by context (ascending):
    # fewer slots = a lighter interactive model, more slots = throughput
    items.sort(key=lambda it: (it.get("parallel", 0), it.get("context", 0), it["id"]))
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
    starter = Path(config.STRATA_DIR) / item["starter"]
    if not starter.is_file():
        return {"ok": False, "code": 404, "error": f"starter not found: {starter}"}
    with _ctl_lock:
        # A stop in flight leaves the engine in an unknown half-killed state:
        # a starter launched now would race its own rig-stop.sh against the
        # running one. Refuse until the stop resolves (finally or TTL).
        _expire_stopping()
        if _stopping:
            busy = ", ".join(sorted(_stopping))
            return {"ok": False, "code": 409,
                    "error": f"идёт остановка движка: {busy}"}
        # Any start while a load is in flight is destructive: every starter
        # begins with its own rig-stop.sh, so it would kill the loading
        # model. The cached `running` flag also lags the engine by seconds,
        # so the running check is a fresh poll made under this lock — two
        # racing starts cannot both pass it.
        if model_id in _starting:
            return {"ok": False, "code": 409, "error": "model is already loading"}
        if _starting:
            loading = ", ".join(sorted(_starting))
            return {"ok": False, "code": 409,
                    "error": f"another model is loading: {loading}"}
        eng = _engine_state_fresh()
        if eng.get("up") and eng.get("model_id") == model_id:
            return {"ok": False, "code": 409, "error": "already running"}
        # The model the port serves right now: on an A->B switch the old
        # engine keeps answering for A while B bootstraps, and the watcher
        # must not read that answer as the end of B's load.
        preexisting = (eng.get("model_id") or "") if eng.get("up") else ""
        # stdout/stderr go to the log file; the UI streams that file to the
        # client as terminal output (engine_stream -> /ws/log -> xterm).
        # FORCE_COLOR keeps the terminal look (colours) even though stdout
        # is not a tty. nohup plus setsid plus the unit's KillMode=process
        # make the engine survive every rig-web restart — the UI must NEVER
        # stop the running model (a pty here was tried and rejected: closing
        # its master at restart SIGHUPs the engine).
        log_path = config.LOG_DIR / f"rig-web-{model_id}.log"
        try:
            # "wb", not "ab": a new run is a new terminal — the previous
            # run's output must not leak into this one's viewer, and the
            # file must not grow across runs; the tailer treats
            # size < pos as truncation and rewinds on its own
            log = open(log_path, "wb")
        except OSError as exc:
            return {"ok": False, "code": 500, "error": f"cannot open log: {exc}"}
        env = dict(os.environ, FORCE_COLOR="1", COLORTERM="truecolor")
        try:
            subprocess.Popen(
                ["setsid", "nohup", "bash", str(starter)],
                stdout=log, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                start_new_session=True, cwd=str(starter.parent), env=env,
            )
        except OSError as exc:
            # a missing setsid/nohup or a permission problem used to escape
            # as a bare 500 without a JSON body
            return {"ok": False, "code": 500,
                    "error": f"starter launch failed: {exc}"}
        finally:
            log.close()
        # registered only after a successful launch
        _starting[model_id] = time.monotonic()
    # off the lock: the watcher outlives this request and only touches the
    # registry under the lock
    threading.Thread(target=_watch_start, args=(model_id, preexisting), daemon=True,
                     name=f"rig-web-start-{model_id[:24]}").start()
    return {"ok": True}


def stop_model(model_id: str) -> dict:
    """Stop the engine via rig-stop.sh."""
    item = find_model(model_id)
    if item is None:
        return {"ok": False, "code": 404, "error": "unknown model"}
    if config.FAKE:
        return {"ok": True, "fake": True}
    stop_script = Path(config.STRATA_DIR) / "rig-stop.sh"
    if not stop_script.is_file():
        return {"ok": False, "code": 500, "error": f"stop script missing: {stop_script}"}
    with _ctl_lock:
        # One engine sits on the port, so rig-stop.sh kills whatever serves
        # it: the decision must rest on a fresh id, never on the cached
        # `running` flag / `item["running"]` — they still named A while B
        # already served the port, and «Стоп» on A's card killed B.
        eng = _engine_state_fresh()
        current = (eng.get("model_id") or "") if eng.get("up") else ""
        if current and current != model_id:
            return {"ok": False, "code": 409,
                    "error": f"работает другая модель: {current} — остановка отменена"}
        # During a load /v1/models does not know the model, so the fresh poll
        # says "down" — but rig-stop.sh is the ONLY way to abort a load, so a
        # stop inside the loading window must go through (that is what clears
        # the registry entry as well).
        loading = model_id in _starting
        if not loading and current != model_id:
            return {"ok": False, "code": 409, "error": "not running"}
        _expire_stopping()
        if _stopping:
            busy = ", ".join(sorted(_stopping))
            return {"ok": False, "code": 409,
                    "error": f"остановка уже выполняется: {busy}"}
        # Installed before the script starts, dropped in finally: the lock is
        # released for the run, and this is what keeps a start out of the gap.
        _stopping[model_id] = time.monotonic()
    # rig-stop.sh runs outside the lock: it can take tens of seconds and
    # must not block the next start/stop decision
    try:
        try:
            out = subprocess.run(["bash", str(stop_script)], capture_output=True,
                                 text=True, cwd=str(stop_script.parent),
                                 timeout=_STOP_TIMEOUT_SEC)
        except subprocess.TimeoutExpired:
            # not a silent 500: the script may have killed the engine and hung
            # afterwards, so the answer follows what the port says now
            eng = _engine_state_fresh()
            if not eng.get("up"):
                _clear_starting(model_id)   # confirmed down — the guard is spent
                return {"ok": True}
            return {"ok": False, "code": 500, "error": "rig-stop.sh timed out"}
        if out.returncode != 0:
            # a failed script keeps the load guard unless the engine is
            # provably gone: clearing it here let a start kill a live load
            if not _engine_state_fresh().get("up"):
                _clear_starting(model_id)
            return {"ok": False, "code": 500, "error": out.stderr.strip() or "rig-stop.sh failed"}
        # Successful stop = the aborted load is over (a rig-stop.sh that
        # returned 0 without killing anything leaves the model up, and a
        # stale guard would only block its next start with a bogus 409)
        _clear_starting(model_id)
        return {"ok": True}
    finally:
        with _ctl_lock:
            _stopping.pop(model_id, None)
