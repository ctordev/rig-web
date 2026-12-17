"""Strata model list: starter-directory scan and the cached list (G3).

The scan plane of the strata module: walks config.STRATA_DIR for the
starters glob, parses each starter's --config flag and the config itself,
and serves the merged list (list_models/find_model) that app.py, the
events hub, the settings API and the collectors read. The engine's current
model is folded in from the collector's cached /v1/models poll. Nothing
here starts or stops anything — that is strata_ctl's job.

Read-only towards the Strata directory. The fake-mode fixtures (_FAKE_MODELS,
_FAKE_CURRENT) live in fakes.py — the single source shared with
collectors/strata.py::_fake and the smoke tests; they are imported below.
"""
import json
import logging
import re
import time
from pathlib import Path

import config
import starter_args
from collectors._util import TTLCache
# fake-mode fixtures, shared with collectors/strata.py and the smoke tests
from fakes import _FAKE_CURRENT, _FAKE_MODELS

_log = logging.getLogger("rig-web.strata")

# Every spelling that occurs in the starters: `--config path` and `--config=path`
# (the = form used to be missed, silently yielding context/parallel = 0), plus
# the setup-generated form that quotes every exec argument on its own —
# `--config "path"` and `"--config" "path"` (the fully quoted flag kept the
# config from being found at all, so inkling/ultra showed context/parallel 0).
# K1: the flag must end at its boundary — `--configuration=<path>` used to
# match and yield a garbage path — and a quoted path may contain spaces, which
# the bare regex cannot express; the quoted form is tried first. Both keep
# group(1) = the path (the smoke parser check reads group(1) directly).
_CONFIG_RE_QUOTED = re.compile(
    r"""(?<![\w-])--config(?![\w-])["']?\s*=?\s*"""
    r"""["']([^"']*strata-[^"']*\.json)["']""")
_CONFIG_RE = re.compile(
    r"""(?<![\w-])--config(?![\w-])["']?\s*=?["']?\s*"""
    r"""([^\s"']*strata-[^\s"']*\.json)""")

# The events hub ticks at 2 Hz and _conf_for_model() resolves the running
# model through find_model() -> list_models(); a 3 s cache keeps the starter
# directory scan off the hot path (the `models` SSE poll is 5 s anyway).
_LIST_CACHE_SEC = 3.0
# F1/K11: the cache is a TTLCache read through get_or_set — single-flight:
# a wave of misses at expiry runs the directory scan once, the rest wait on
# the key's lock and share the value. The old plain-dict cache had no such
# guard: every thread arriving past the TTL scanned together (K11).
_LIST_TTL = TTLCache(_LIST_CACHE_SEC)
_LIST_KEY = "models"
# The plain dict stays as the legacy surface the QA tests poke directly
# (StoredContextTests): `update(ts=0.0, data=None)` is their invalidation
# call — a None payload drops the TTL cache before the next scan.
# list_models() keeps the dict in sync, so a snapshot of it reflects the
# last served list.
_LIST_CACHE = {"ts": 0.0, "data": None}


def _model_id_from_starter(starter_name: str) -> str:
    """run-qwen4-256k-p16.sh -> qwen4-256k-p16 (used as model id fallback)."""
    return starter_name[len("run-"):-len(".sh")] if starter_name.startswith("run-") \
        else Path(starter_name).stem


def _family_of(model_id: str) -> str:
    """Model family = first token of the id: qwen4-… -> qwen4."""
    return (model_id or "").split("-", 1)[0] or "?"


def _parse_config(path: Path) -> dict:
    """Extract model_name, parallel and the context flag from a strata config JSON.

    The context flag is spelled --max-context on the GGUF builds (qwen4exp),
    --max-ctx on the .strata builds (strata-q4-lite: Compact/Balanced/
    Ultra) and --ctx on the Ling-3.2-Air builds (strata-ling32), so all
    three spellings are accepted."""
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
        args = starter_args.normalize_args(data.get("args") or [])
        # args — то, что реально уйдёт в командную строку; settings API тоже
        # правит его.  Поэтому явный флаг args важнее legacy-полей верхнего
        # уровня, иначе после PUT список моделей продолжал бы показывать
        # старое значение.
        par_arg = starter_args.arg_get(args, ("--parallel",))
        par = par_arg if par_arg is not None else (
            data.get("parallel") or data.get("n_parallel") or 0)
        # _to_int, never int(): "parallel": "auto" raised ValueError here, and
        # an exception in _scan_starters emptied /api/models and turned every
        # start/stop into a 500
        out["parallel"] = _to_int(par)
        ctx_arg = starter_args.arg_get(args, ("--max-context", "--max-ctx", "--ctx"))
        ctx = ctx_arg if ctx_arg is not None else 0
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


# K10: two starters may carry the same model_name; find_model() returns the
# first item for an id, so a duplicate would stay invisible and unmanageable
# in the UI. Keep the first (sorted order) and warn once per id — the scan
# runs on every cache miss, an unthrottled warning would spam the journal.
_dup_warned: set[str] = set()


def _scan_starters() -> list[dict]:
    """Walk the starters (config.STARTER_GLOB) in STRATA_DIR, parse --config
    and the config itself."""
    items = []
    seen_ids: dict[str, str] = {}
    directory = Path(config.STRATA_DIR)
    if not directory.is_dir():
        return items
    for starter in sorted(directory.glob(config.STARTER_GLOB)):
        try:
            text = starter.read_text(errors="replace")
        except OSError:
            continue
        # K1: the quoted form first — it also covers quoted paths with spaces
        m = _CONFIG_RE_QUOTED.search(text) or _CONFIG_RE.search(text)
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
        if model_id in seen_ids:
            if model_id not in _dup_warned:
                _dup_warned.add(model_id)
                _log.warning("duplicate model id %s: starters %s and %s "
                             "resolve to it — keeping %s",
                             model_id, seen_ids[model_id], starter.name,
                             seen_ids[model_id])
            continue
        seen_ids[model_id] = starter.name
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


def _known_flag(eng: dict) -> bool:
    """K1: ``up`` без ``known`` — старый формат коллектора.

    Успешный ответ старого коллектора достоверно означает ``up`` (иначе он
    не смог бы разобрать модель), а вот его ``up=False`` может быть как
    ECONNREFUSED, так и таймаутом.  Для разрушительных решений такой ответ
    считаем неизвестным.
    """
    known = eng.get("known")
    if known is None:
        return bool(eng.get("up"))
    return known is True


def _engine_current() -> str:
    """Model id currently served by the engine, '' if down/unknown."""
    if config.FAKE:
        return _FAKE_CURRENT
    try:
        from collectors.strata import _poll_engine
        eng = _poll_engine()
        return (eng.get("model_id") or "") if eng.get("up") and _known_flag(eng) else ""
    except Exception:
        return ""


def _public_list(result: dict) -> dict:
    """A copy for the caller: the cache holds one object and handing it out
    would let any caller mutate the shared items in place — the loop below
    already does exactly that before publishing."""
    return {"current": result["current"],
            "items": [dict(it) for it in result["items"]]}


def _build_model_list() -> dict:
    """One full build of the model list: starter scan + engine's current.

    The TTLCache factory behind list_models(): called at most once per miss
    wave (get_or_set is single-flight), never on a cache hit."""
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
    return {"current": current, "items": items}


def list_models() -> dict:
    """GET /api/models payload (cached for a few seconds)."""
    if _LIST_CACHE["data"] is None:
        # explicit invalidation (the QA tests poke the dict directly): the
        # next call must scan, whatever the TTL cache still holds
        _LIST_TTL.clear()
    result = _LIST_TTL.get_or_set(_LIST_KEY, _build_model_list)
    _LIST_CACHE.update(ts=time.monotonic(), data=result)
    return _public_list(result)


def find_model(model_id: str) -> dict | None:
    for it in list_models()["items"]:
        if it["id"] == model_id:
            return it
    return None
