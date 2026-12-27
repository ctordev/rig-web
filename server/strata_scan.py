"""Strata model list: starter-directory scan and the cached list.

Walks config.STRATA_DIR for the starters glob, parses each starter's
--config flag and the config itself, and serves the merged list
(list_models/find_model) that app.py, the events hub, the settings API and
the collectors read. The engine's current model is folded in from the
collector's cached /v1/models poll. Read-only towards the Strata directory:
nothing here starts or stops anything — that is strata_ctl's job. The
fake-mode fixtures (_FAKE_MODELS, _FAKE_CURRENT) live in fakes.py — the
single source shared with collectors/strata.py::_fake and the smoke tests.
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

# Every spelling that occurs in the starters: `--config path`,
# `--config=path`, and the setup-generated forms that quote every exec
# argument on its own — `--config "path"` and `"--config" "path"`. The
# quoted form is tried first (a quoted path may contain spaces, which the
# bare regex cannot express); both keep group(1) = the path (callers read
# group(1) directly).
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
# the cache is a TTLCache read through get_or_set — single-flight: a wave
# of misses at expiry runs the directory scan once, the rest wait on the
# key's lock and share the value.
_LIST_TTL = TTLCache(_LIST_CACHE_SEC)
_LIST_KEY = "models"
# Snapshot of the last served model list (ts + data), written by
# list_models() only. RULE: the snapshot is an observation surface, not a
# second invalidation path — it is reset only through
# invalidate_list_cache(); direct poking is allowed only as save/restore
# for test isolation, never as invalidation.
_LIST_CACHE = {"ts": 0.0, "data": None}


def invalidate_list_cache() -> None:
    """Explicit invalidation of the model-list cache: drop the TTL entry and
    reset the snapshot, so the next list_models() scans the starter directory
    again whatever the TTL still holds. The only supported way to force a
    rescan; production code relies on TTL expiry alone."""
    _LIST_TTL.clear()
    _LIST_CACHE.update(ts=0.0, data=None)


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
    three spellings are accepted.

    The parse itself is starter_args.parse_config: the same source the
    settings form (model_settings) uses, so the model list and the form
    cannot drift apart. A broken/unreadable config yields zero values, not
    an exception: one bad entry must not empty the whole model list."""
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, ValueError):
        # A config that is not valid UTF-8/JSON is one broken entry: the
        # scan must keep the rest of the model list, not fail as a whole.
        data = None
    return starter_args.parse_config(data)


def _to_int(x):
    """Never raises: configs carry "auto"/null/Infinity; one bad value must
    not empty the whole model list."""
    try:
        return int(float(x))
    except (TypeError, ValueError, OverflowError):
        return 0


# two starters may carry the same model_name; find_model() returns the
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
        if config.FAKE:
            # make dev on a workstation without a Strata checkout: the
            # caller substitutes the fake fixtures
            return items
        # Real mode: a missing/unreadable starter dir is a scan failure, not
        # an empty catalogue. /api/models turns it into the error marker and
        # usage._parallel_map records a failed scan instead of caching an
        # empty slot map as a success.
        raise FileNotFoundError(
            f"Strata starter directory is missing or unreadable: {directory}")
    try:
        starters = sorted(directory.glob(config.STARTER_GLOB))
    except OSError:
        if config.FAKE:
            return items
        raise
    for starter in starters:
        try:
            text = starter.read_text(errors="replace")
        except OSError:
            continue
        # Ignore whole-line comments: a commented example may point at a real
        # file and hijack the parse. Inline comments are left alone — telling
        # a '#' inside quotes/a path from a shell comment is a shell parser's
        # job, not this scan's. If the starter has no active --config at all,
        # fall back to the full text: the marker-style starters (and older
        # hand-written ones) document their config in a comment.
        active = "\n".join(
            line for line in text.splitlines()
            if not line.lstrip().startswith("#"))
        m = (_CONFIG_RE_QUOTED.search(active) or _CONFIG_RE.search(active)
             or _CONFIG_RE_QUOTED.search(text) or _CONFIG_RE.search(text))
        cfg_path = None
        if m:
            raw = m.group(1)
            candidate = Path(raw)
            if not candidate.is_absolute():
                # A relative path resolves against the starters directory
                # WHOLE: a subdirectory (./configs/strata-x.json) is kept,
                # otherwise such a config would not be found at all.
                candidate = directory / candidate
            if not candidate.is_file():
                # The starter paths usually go through a shell variable ("$D/strata-x.json"):
                # such a «path» is not a path at all — the config sits next to
                # the starter, so resolve by basename.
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
    """``up`` without ``known`` — the old collector format.

    A successful answer of the old collector means ``up`` for sure (otherwise
    it could not have parsed the model), but its ``up=False`` may be either an
    ECONNREFUSED or a timeout. For destructive decisions such an answer counts
    as unknown.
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
    result = _LIST_TTL.get_or_set(_LIST_KEY, _build_model_list)
    _LIST_CACHE.update(ts=time.monotonic(), data=result)
    return _public_list(result)


def find_model(model_id: str) -> dict | None:
    for it in list_models()["items"]:
        if it["id"] == model_id:
            return it
    return None
