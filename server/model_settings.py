"""GET/PUT /api/models/{id}/settings: the model run-settings form.

Helpers (_model_row, _editable_config, _config_args, _arg_get/_arg_set/
_arg_drop, _gpus and friends), writes under _SETTINGS_WRITE_LOCK, .bak,
validation and the pydantic models. In app.py live the thin handlers
api_model_settings / api_model_settings_write (include_router is deliberately
unused: FastAPI 0.165 puts a lazy _IncludedRouter stub into app.routes
instead of the concrete routes). The module does not import app (no circular
imports).

read/write_settings answer with dicts: a failure carries the HTTP code under
"code" (the strata_ctl convention), and the thin app.py handlers turn it into
a response via _action_response; the module builds no HTTP responses itself.
"""
import fnmatch
import json
import logging
import shutil
import threading
from pathlib import Path

from pydantic import BaseModel

import collectors
import config
import starter_args
import strata as models_ctl
from collectors._util import atomic_write

# The logger name is deliberately "rig-web.app": the settings journal must
# not change its shape because of where the block lives in the modules.
_log = logging.getLogger("rig-web.app")

# The starter knobs live in the run config's JSON: the GPU list and roles and
# the context/parallel/prefill/VRAM-reserve arguments. The editor is a FORM
# over exactly those — the rest of the config (paths, vision, kv, mtp…) stays
# as the engine's setup wrote it, and nothing is written unless every value
# passes the checks the engine would apply at start.
_ARG_FLAGS = {
    # --max-context (GGUF builds), --max-ctx (.strata) and --ctx (the ling32
    # engine) are the same knob: read and replace whichever is present
    # (the spelling table lives once, in starter_args)
    "context": starter_args.CONTEXT_FLAGS,
    "parallel": starter_args.PARALLEL_FLAGS,
    "prefill": starter_args.PREFILL_FLAGS,
    "vram_reserve_mib": ("--vram-reserve-mib",),
}
# The ling32 engine takes --ctx and knows none of the qwen4 knob flags:
# --parallel / --prefill / --vram-reserve-mib in its args would make it
# refuse to start ("unknown option"). It is also single-device: a helper
# card beside the Main would land first in the visibility list and take the
# whole engine, so exactly one card may be on.
_LING_FAMILY = "ling"
_LING_CTX_FLAGS = ("--ctx", "--max-ctx", "--max-context")
_SETTINGS_MAX_CONTEXT = 4 * 1024 * 1024
# read-modify-write of one model's config: two parallel PUTs must not lose
# each other's changes or leave half a JSON behind
_SETTINGS_WRITE_LOCK = threading.Lock()


def _write_config_atomic(path: Path, text: str) -> None:
    """Write the config atomically, keeping the source's mode."""
    # The shared helper fsyncs the directory after os.replace, so the rename
    # is durable.  The mode is stat'ed here, explicitly: the helper keeps
    # mkstemp's private 0600 when mode is not given, and a run config must
    # keep the mode the setup wrote it with.
    atomic_write(path, text, mode=path.stat().st_mode & 0o7777)


def _model_row(model_id: str) -> dict | None:
    # list_models() cache: this path runs on every GET/PUT settings, and a
    # starters scan plus an engine poll per request are not needed
    for row in models_ctl.list_models().get("items", []):
        if model_id in (row.get("id"), row.get("name")):
            return row
    return None


def _editable_config(name: str) -> Path | None:
    if not name or len(name) > 128 or name.startswith("."):
        return None
    if not all(ch.isalnum() or ch in "._-" for ch in name):
        return None
    if not fnmatch.fnmatch(name, "strata-*.json"):
        return None
    directory = Path(config.STRATA_DIR)
    path = directory / name
    if path.parent != directory or path.is_symlink() or not path.is_file():
        return None
    return path


# The GPUs of this rig, taken ONCE when the daemon starts (the same moment
# the run configs are first read into the model list). A hardware change —
# cards swapped, indices shifted — is followed by a daemon restart, and the
# form then shows the new list against the old configs, so roles can be
# reassigned instead of a stale list being silently kept.
_GPUS_AT_START: list[dict] | None = None


def _gpus() -> list[dict]:
    """GPU indices and names for the settings form, fixed at daemon start.

    The list comes from the GPU collector (NVIDIA through nvidia-smi, AMD
    through the amdgpu sysfs interface, fake cards in fake mode) and is taken
    ONCE at daemon start: a hardware change (a card swapped, indices shifted)
    is followed by a daemon restart, and the form then shows the new list
    against the old configs so the roles can be reassigned. The indices are
    the collector's (NVIDIA: nvidia-smi numbers, the same CUDA_VISIBLE_DEVICES
    uses; AMD: the sysfs card order — a mixed rig needs the AMD part checked
    by hand)."""
    global _GPUS_AT_START
    if _GPUS_AT_START is None:
        try:
            live = collectors.gpu.collect().get("gpus") or []
        except Exception:  # noqa: BLE001 - a dead driver must not kill the form
            live = []
        out = []
        for g in live:
            try:
                idx = int(g.get("idx"))
            except (TypeError, ValueError):
                continue
            out.append({"idx": idx, "name": str(g.get("name") or f"GPU {idx}")})
        if out:
            # Fix the list for the process lifetime only after a successful
            # non-empty detection. A transient driver error or an empty
            # answer leaves the cache unset, so the next settings read
            # retries instead of freezing an empty form forever.
            _GPUS_AT_START = out
        _log.info("settings: GPUs at start: %s",
                  ", ".join(f"{g['idx']} {g['name']}" for g in out) or "none")
        return out
    return _GPUS_AT_START


def _config_args(raw: dict) -> list:
    return starter_args.normalize_args(raw.get("args") or [])


def _config_gpus(raw: dict) -> list[int]:
    gpus = raw.get("gpu")
    if isinstance(gpus, int) and not isinstance(gpus, bool):
        return [gpus]
    out = []
    if isinstance(gpus, (list, tuple)):
        for x in gpus:
            try:
                out.append(int(x))
            except (TypeError, ValueError):
                continue
    return out


def _arg_get(args: list, key: str) -> int | None:
    return starter_args.arg_get(args, _ARG_FLAGS[key])


def _arg_drop(args: list, key: str) -> list:
    """0 in the form means the engine default — remove the flag entirely."""
    return starter_args.arg_drop(args, _ARG_FLAGS[key])


def _arg_set(args: list, key: str, value: int,
             flags: tuple[str, ...] | None = None) -> list:
    """Replace (or append) the flag's value; 0 clears it (engine default).

    ``flags`` overrides the spelling table: arg_set keeps a spelling that is
    already in the args and appends ``flags[0]``, so a per-family tuple picks
    the canonical form of a flag that is not there yet."""
    return starter_args.arg_set(args, flags or _ARG_FLAGS[key], value)


def _stored_context(path: Path) -> int:
    """The context the config currently stores; 0 when unknown.

    The prefill-vs-context cross-check needs a bound even when the request
    omits context: a partial PUT {prefill: 8192} against a stored 4096 must
    not pass validation and only fail when the engine refuses to start. The
    flag spellings are read first (the same table read_settings uses), then
    the top-level fields setup sometimes wrote; an unreadable or odd config
    yields 0 ("no bound stored", range-only check). The parse is the same
    starter_args.parse_config the model list uses."""
    try:
        raw = json.loads(path.read_text(encoding="utf-8-sig"))
    except (OSError, ValueError):
        return 0
    return starter_args.parse_config(raw)["context"]


class SettingsGpu(BaseModel):
    index: int
    role: str


class ModelSettingsBody(BaseModel):
    # the form sends only filled fields: an omitted numeric field leaves the
    # config key untouched (an omitted field must not travel as 0 and silently
    # overwrite the stored value — 0 = the engine's default)
    context: int | None = None
    parallel: int | None = None
    prefill: int | None = None
    vram_reserve_mib: int | None = None
    gpus: list[SettingsGpu]


class SettingsResult(dict):
    """A dict answer that also carries the HTTP face of a failure.

    A failure is ``{"ok": False, "error": ..., "code": <http status>}`` (the
    strata_ctl convention) and the thin app.py handlers turn it into a
    response via _action_response.  The status_code/body attributes mirror a
    JSONResponse, so callers reading resp.status_code/resp.body still see a
    failure (getattr(resp, "status_code", 200), resp.body).
    """

    def __init__(self, payload: dict):
        super().__init__(payload)
        self.status_code = int(payload["code"])
        # the wire bytes the handlers send: _action_response pops "code"
        # before rendering, so body carries the payload without it
        self.body = json.dumps({k: v for k, v in payload.items() if k != "code"},
                               ensure_ascii=False,
                               separators=(",", ":")).encode("utf-8")


def _settings_error(message: str, code: int) -> SettingsResult:
    """One failure shape for the whole block."""
    return SettingsResult({"ok": False, "error": message, "code": code})


def read_settings(model_id: str):
    row = _model_row(model_id)
    path = _editable_config((row or {}).get("config") or "")
    if row is None or path is None:
        return _settings_error("model or its config not found", 404)
    try:
        raw = json.loads(path.read_text(encoding="utf-8-sig"))
    except (OSError, ValueError) as exc:
        return _settings_error(f"cannot read config: {exc}", 500)
    if not isinstance(raw, dict):
        raw = {}
    roles = raw.get("gpu_roles")
    roles = ({str(k): v for k, v in roles.items() if isinstance(v, str)}
             if isinstance(roles, dict) else {})
    order = _config_gpus(raw)
    role_of: dict[int, str] = {}
    for pos, idx in enumerate(order):
        role = roles.get(str(idx))
        if role not in ("main", "helper", "off"):
            # a legacy hand-edited list defines the order: the engine's last
            # card is Main there
            role = "main" if pos == len(order) - 1 else "helper"
        role_of[idx] = role
    cards = raw.get("gpu_cards")
    cards = cards if isinstance(cards, dict) else {}
    live = _gpus()
    seen = set()
    items = []
    for g in live:
        idx = g["idx"]
        seen.add(idx)
        items.append({"index": idx,
                      "name": g["name"] or str(cards.get(str(idx)) or f"GPU {idx}"),
                      "role": role_of.get(idx, "off")})
    # a card the config names but the collector did not answer for keeps its
    # row: hiding it would silently drop it from the next save
    for idx in order:
        if idx not in seen:
            items.append({"index": idx,
                          "name": str(cards.get(str(idx)) or f"GPU {idx}"),
                          "role": role_of.get(idx, "off")})
    args = _config_args(raw)
    # context/parallel/prefill come from the shared parse
    # (starter_args.parse_config): a knob lives either in an args flag or in
    # a top-level config field, and the form must read both places from one
    # parse — otherwise a save would erase a top-level knob with zero
    knobs = starter_args.parse_config(raw)
    return {"ok": True, "id": model_id, "starter": row.get("starter"),
            "config": path.name,
            "family": row.get("family") or "",
            "context": knobs["context"],
            "parallel": knobs["parallel"],
            "prefill": knobs["prefill"],
            "vram_reserve_mib": _arg_get(args, "vram_reserve_mib") or 0,
            "gpus": items}


def write_settings(model_id: str, req: ModelSettingsBody):
    row = _model_row(model_id)
    path = _editable_config((row or {}).get("config") or "")
    if row is None or path is None:
        return _settings_error("model or its config not found", 404)
    with _SETTINGS_WRITE_LOCK:
        allowed_roles = ("main", "helper", "off")
        bad_roles = sorted({g.role for g in req.gpus if g.role not in allowed_roles})
        if bad_roles:
            return _settings_error(f"unknown GPU role: {', '.join(bad_roles)}"
                                   f" (allowed: main, helper, off)", 400)
        if len({g.index for g in req.gpus}) != len(req.gpus):
            return _settings_error("GPU indices must not repeat", 400)
        # Sane bounds only: an index outside the current collector answer is
        # still valid (a card may be missing from a transient probe, and the
        # smoke test uses index 7 on a one-GPU host) — the form keeps such a
        # row instead of silently dropping it on save. Negative indices and
        # absurd values are not GPU indices.
        if any(not (0 <= g.index <= 15) for g in req.gpus):
            return _settings_error("GPU index: 0 … 15", 400)
        role_of = {g.index: g.role for g in req.gpus}
        mains = [i for i, r in role_of.items() if r == "main"]
        if len(mains) != 1:
            return _settings_error("exactly one card must be main", 400)
        family = (row.get("family") or "").strip()
        is_ling = family == _LING_FAMILY
        on_cards = [i for i, r in role_of.items() if r != "off"]
        if is_ling and len(on_cards) > 1:
            return _settings_error("the ling32 engine is single-device: enable "
                                   "exactly one card (main) — a second one would "
                                   "not be used anyway, but would take the first "
                                   "visibility slot", 400)
        if is_ling and (req.parallel or req.prefill or req.vram_reserve_mib):
            unknown = [name for name, v in (
                ("--parallel", req.parallel), ("--prefill", req.prefill),
                ("--vram-reserve-mib", req.vram_reserve_mib)) if v]
            # the None fields above were dropped (if v), so the check is
            # unchanged: 0/None means "not set", and any non-zero value is
            # forbidden for ling32
            return _settings_error("the ling32 engine does not know the flag "
                                   f"{' '.join(unknown)} (it plans expert pools "
                                   "and slots on its own): this field is not for "
                                   "this model", 400)
        if req.context is not None and not (0 <= req.context <= _SETTINGS_MAX_CONTEXT):
            return _settings_error("context: 0 … 4194304 (0 = engine default)", 400)
        if req.parallel is not None and not (0 <= req.parallel <= 256):
            return _settings_error("parallel: 0 … 256 (0 = engine default)", 400)
        # the prefill-vs-context cross-check needs both fields: when the request
        # omits context, the bound is the one the config stores — an omitted
        # context must not leave prefill bounded by the absolute range only, or a
        # partial PUT could write prefill > context. 0 means "no bound known":
        # range only.
        # Effective context of the config this PUT will produce: an explicit
        # context=0 clears both the args flag and the legacy top-level fields, so
        # the engine falls back to its own default (no numeric bound to check
        # prefill against); a positive value is the bound; an omitted field
        # leaves the stored context in force.
        eff_context = req.context
        if eff_context is None and req.prefill is not None:
            eff_context = _stored_context(path)
        if req.prefill is not None and (
                not (0 <= req.prefill <= _SETTINGS_MAX_CONTEXT)
                or (eff_context is not None and eff_context > 0
                    and req.prefill > eff_context)):
            return _settings_error("prefill: 0 … context (0 = engine default)", 400)
        if req.vram_reserve_mib is not None and not (0 <= req.vram_reserve_mib <= 65536):
            return _settings_error("VRAM reserve: 0 … 65536 MiB", 400)
        try:
            raw = json.loads(path.read_text(encoding="utf-8-sig"))
        except (OSError, ValueError) as exc:
            return _settings_error(f"cannot read config: {exc}", 500)
        if not isinstance(raw, dict):
            return _settings_error("config is not a JSON object", 500)
        # helpers first, Main last: the engine reads the visibility order that
        # way (the same rule its own roles-to-list builder uses)
        order = sorted(i for i, r in role_of.items() if r == "helper") + mains
        names = {}
        for g in _gpus():
            names[g["idx"]] = g["name"]
        raw["gpu"] = order
        raw["gpu_roles"] = {str(i): role_of[i] for i in order}
        raw["gpu_order"] = "as_given"
        raw["gpu_cards"] = {str(i): (names.get(i) or f"GPU {i}") for i in order}
        args = _config_args(raw)
        # the ling32 engine spells the context flag --ctx and refuses the
        # flag names it does not know, so a fresh --max-context append must
        # not land in its args. Existing unsupported flags are removed even
        # when the form does not send those fields: leaving them would keep
        # the engine refusing to start after any save.
        if is_ling:
            for key in ("parallel", "prefill", "vram_reserve_mib"):
                args = starter_args.arg_drop(args, _ARG_FLAGS[key])
        # an omitted field (None) leaves its config key untouched — the form
        # sends only what the user actually filled in
        if req.context is not None:
            if req.context == 0:
                # The flag and the legacy top-level fields are one knob:
                # leaving the top-level context behind would resurrect the
                # old value through parse_config's fallback (and the engine
                # reads it too). 0 means "engine default".
                for key in starter_args.CONTEXT_TOP_KEYS:
                    raw.pop(key, None)
            args = _arg_set(args, "context", req.context,
                            flags=_LING_CTX_FLAGS if is_ling else None)
        # parallel: a flag when the args carry one, the top-level field when
        # the setup wrote it there (the qwen4 "parallel": the launcher reads
        # both, the flag wins — so edit it where it lives)
        if req.parallel is not None:
            if starter_args.arg_get(args, _ARG_FLAGS["parallel"]) is not None:
                args = _arg_set(args, "parallel", req.parallel)
            elif any(k in raw for k in ("parallel", "n_parallel")):
                key = "parallel" if "parallel" in raw else "n_parallel"
                if req.parallel > 0:
                    raw[key] = req.parallel
                else:
                    raw.pop(key, None)  # 0 = the engine's own default
            elif req.parallel > 0:
                args = _arg_set(args, "parallel", req.parallel)
        if req.prefill is not None:
            args = _arg_set(args, "prefill", req.prefill)
        if req.vram_reserve_mib is not None:
            args = _arg_set(args, "vram_reserve_mib", req.vram_reserve_mib)
        raw["args"] = args
        text = json.dumps(raw, indent=2, ensure_ascii=False) + "\n"
        try:
            shutil.copy2(path, path.with_name(path.name + ".bak"))
            _write_config_atomic(path, text)
        except OSError as exc:
            return _settings_error(f"cannot write settings: {exc}", 500)
        return {"ok": True, "id": model_id, "config": path.name}
