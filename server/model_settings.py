"""GET/PUT /api/models/{id}/settings: форма настроек запуска моделей (R3).

Чистый рефакторинг, поведение не меняется: весь блок переехал сюда —
хелперы (_model_row, _editable_config, _config_args, _arg_get/_arg_set/
_arg_drop, _gpus и т.п.), запись под _SETTINGS_WRITE_LOCK, .bak, валидация
и pydantic-модели.  В app.py остаются тонкие хендлеры api_model_settings /
api_model_settings_write, зарегистрированные теми же декораторами @api.get /
@api.put, поэтому список маршрутов и OpenAPI-схема прежние (include_router
не используется намеренно: FastAPI 0.165 кладёт в app.routes ленивую
заглушку _IncludedRouter вместо конкретных маршрутов).  Модуль не импортирует
app (циклических импортов нет).

K13: read/write_settings answer with dicts only — a failure carries its
HTTP code under "code" (the strata_ctl convention) and the thin app.py
handlers turn it into a response via _action_response; the module no
longer builds HTTP responses itself.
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

# Имя логгера намеренно «rig-web.app»: строка «settings: GPUs at start» в
# журнале не должна менять вид после выноса блока в модуль (ноль
# изменения поведения).
_log = logging.getLogger("rig-web.app")

# The starter knobs live in the run config's JSON: the GPU list and roles and
# the context/parallel/prefill/VRAM-reserve arguments. The editor is a FORM
# over exactly those — the rest of the config (paths, vision, kv, mtp…) stays
# as the engine's setup wrote it, and nothing is written unless every value
# passes the checks the engine would apply at start.
_ARG_FLAGS = {
    # --max-context (GGUF builds), --max-ctx (.strata) and --ctx (the ling32
    # engine) are the same knob: read and replace whichever is present
    "context": ("--max-context", "--max-ctx", "--ctx"),
    "parallel": ("--parallel",),
    "prefill": ("--prefill",),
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
# read-modify-write конфига одной модели: два параллельных PUT не должны
# потерять изменения друг друга или оставить половину JSON
_SETTINGS_WRITE_LOCK = threading.Lock()


def _write_config_atomic(path: Path, text: str) -> None:
    """Атомарно записать конфиг, сохранив mode исходника."""
    # K7: the shared helper fsyncs the directory after os.replace, so the
    # rename itself is durable — the old hand-rolled write stopped at the
    # replace and a power cut could leave the config missing or stale.  The
    # mode is stat'ed here, explicitly: the helper keeps mkstemp's private
    # 0600 when mode is not given, and a run config must keep the mode the
    # setup wrote it with.
    atomic_write(path, text, mode=path.stat().st_mode & 0o7777)


def _model_row(model_id: str) -> dict | None:
    # кэш list_models(): этот путь дёргается на каждый GET/PUT settings, а
    # сканирование starters + опрос движка на каждый запрос не нужны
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

    The list comes from the GPU collector — the same vendor-agnostic
    detection the dashboard uses (NVIDIA through nvidia-smi, AMD through the
    amdgpu sysfs interface, fake cards in fake mode), so a Radeon-only or a
    mixed host configures its roles exactly like a V100 one. It is taken
    ONCE, when the daemon starts, together with the first read of the run
    configs: a hardware change (a card swapped, indices shifted) is followed
    by a daemon restart, and the form then shows the new list against the
    old configs so the roles can be reassigned instead of a stale list being
    kept. The indices are the collector's (NVIDIA: nvidia-smi numbers, the
    same CUDA_VISIBLE_DEVICES uses; AMD: the sysfs card order, a pure-AMD
    rig's HIP order — a mixed rig needs the AMD part checked by hand)."""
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
        _GPUS_AT_START = out
        _log.info("settings: GPUs at start: %s",
                  ", ".join(f"{g['idx']} {g['name']}" for g in out) or "none")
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


def _cfg_int(raw: dict, *keys: str) -> int | None:
    """The first integer of the config's top-level fields (setup wrote some
    knobs there: the qwen4 "parallel"), None when there is none."""
    for k in keys:
        v = raw.get(k)
        if isinstance(v, bool) or v is None:
            continue
        try:
            return int(v)
        except (TypeError, ValueError):
            continue
    return None


def _stored_context(path: Path) -> int:
    """The context the config currently stores; 0 when unknown (C3).

    The prefill-vs-context cross-check needs a bound even when the request
    omits context: a partial PUT {prefill: 8192} against a stored 4096 used
    to pass validation and only fail when the engine refused to start — the
    worst possible moment. The flag spellings are read first (the same table
    read_settings uses), then the top-level fields setup sometimes wrote; an
    unreadable or odd config yields 0, which means "no bound stored" and
    leaves the check at the absolute range only."""
    try:
        raw = json.loads(path.read_text(encoding="utf-8-sig"))
    except (OSError, ValueError):
        return 0
    if not isinstance(raw, dict):
        return 0
    ctx = _arg_get(_config_args(raw), "context")
    if ctx is None:
        ctx = _cfg_int(raw, "max_context_length", "context_length")
    return ctx or 0


class SettingsGpu(BaseModel):
    index: int
    role: str


class ModelSettingsBody(BaseModel):
    # the form sends only filled fields: an omitted numeric field leaves the
    # config key untouched. Before, an empty field travelled as 0 and silently
    # overwrote the stored value (0 = the engine's default), losing the user's
    # previous setting without a trace.
    context: int | None = None
    parallel: int | None = None
    prefill: int | None = None
    vram_reserve_mib: int | None = None
    gpus: list[SettingsGpu]


class SettingsResult(dict):
    """A dict answer that also carries the HTTP face of a failure.

    K13: read/write_settings answer with dicts only — like every other
    action in the app (the strata_ctl convention), a failure is
    ``{"ok": False, "error": ..., "code": <http status>}`` and the thin
    app.py handlers turn it into a response via _action_response.  The
    status_code/body attributes mirror the pre-K13 JSONResponse for the
    callers that used to receive one directly, so a failure still reads
    as a failure to them (getattr(resp, "status_code", 200), resp.body).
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
    """One failure shape for the whole block (K13)."""
    return SettingsResult({"ok": False, "error": message, "code": code})


def read_settings(model_id: str):
    row = _model_row(model_id)
    path = _editable_config((row or {}).get("config") or "")
    if row is None or path is None:
        return _settings_error("модель или её конфиг не найдены", 404)
    try:
        raw = json.loads(path.read_text(encoding="utf-8-sig"))
    except (OSError, ValueError) as exc:
        return _settings_error(f"не прочитать конфиг: {exc}", 500)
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
    # the qwen4 setup wrote the slot count as a top-level "parallel", not as
    # an --parallel flag: the form must show it (the models list already does)
    par = _arg_get(args, "parallel")
    if par is None:
        par = _cfg_int(raw, "parallel", "n_parallel")
    return {"ok": True, "id": model_id, "starter": row.get("starter"),
            "config": path.name,
            "family": row.get("family") or "",
            "context": _arg_get(args, "context") or 0,
            "parallel": par or 0,
            "prefill": _arg_get(args, "prefill") or 0,
            "vram_reserve_mib": _arg_get(args, "vram_reserve_mib") or 0,
            "gpus": items}


def write_settings(model_id: str, req: ModelSettingsBody):
    row = _model_row(model_id)
    path = _editable_config((row or {}).get("config") or "")
    if row is None or path is None:
        return _settings_error("модель или её конфиг не найдены", 404)
    allowed_roles = ("main", "helper", "off")
    bad_roles = sorted({g.role for g in req.gpus if g.role not in allowed_roles})
    if bad_roles:
        return _settings_error(f"неизвестная роль GPU: {', '.join(bad_roles)}"
                               f" (допустимо: main, helper, off)", 400)
    if len({g.index for g in req.gpus}) != len(req.gpus):
        return _settings_error("GPU не должны повторяться", 400)
    role_of = {g.index: g.role for g in req.gpus}
    mains = [i for i, r in role_of.items() if r == "main"]
    if len(mains) != 1:
        return _settings_error("ровно одна карта должна быть «main»", 400)
    family = (row.get("family") or "").strip()
    is_ling = family == _LING_FAMILY
    on_cards = [i for i, r in role_of.items() if r != "off"]
    if is_ling and len(on_cards) > 1:
        return _settings_error("движок ling32 однодевайсный: включите ровно "
                               "одну карту (main) — вторая всё равно не "
                               "используется, но забирает видимость первой", 400)
    if is_ling and (req.parallel or req.prefill or req.vram_reserve_mib):
        unknown = [name for name, v in (
            ("--parallel", req.parallel), ("--prefill", req.prefill),
            ("--vram-reserve-mib", req.vram_reserve_mib)) if v]
        # None-поля выше отброшены (if v), проверка не меняется: 0/None —
        # «значение не задано», для ling32 запрещено любое ненулевое
        return _settings_error("движок ling32 не знает флаг "
                               f"{' '.join(unknown)} (пул экспертов и слоты "
                               "он планирует сам): поле не для этой модели", 400)
    if req.context is not None and not (0 <= req.context <= _SETTINGS_MAX_CONTEXT):
        return _settings_error("контекст: 0 … 4 194 304 (0 — умолчание)", 400)
    if req.parallel is not None and not (0 <= req.parallel <= 256):
        return _settings_error("слотов: 0 … 256 (0 — умолчание)", 400)
    # the prefill-vs-context cross-check needs both fields. C3: when the
    # request omits context, the bound is the one the config stores — an
    # omitted context used to leave prefill bounded by the absolute range
    # only, so a partial PUT could write prefill > context and the engine
    # would refuse to start much later. 0 means "no bound known": range only.
    eff_context = req.context
    if eff_context is None and req.prefill is not None:
        eff_context = _stored_context(path)
    if req.prefill is not None and (
            not (0 <= req.prefill <= _SETTINGS_MAX_CONTEXT)
            or (eff_context is not None and eff_context > 0
                and req.prefill > eff_context)):
        return _settings_error("prefill: 0 … контекст (0 — умолчание)", 400)
    if req.vram_reserve_mib is not None and not (0 <= req.vram_reserve_mib <= 65536):
        return _settings_error("VRAM reserve: 0 … 65536 МиБ", 400)
    with _SETTINGS_WRITE_LOCK:
        try:
            raw = json.loads(path.read_text(encoding="utf-8-sig"))
        except (OSError, ValueError) as exc:
            return _settings_error(f"не прочитать конфиг: {exc}", 500)
        if not isinstance(raw, dict):
            return _settings_error("конфиг не объект JSON", 500)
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
        # not land in its args
        # an omitted field (None) leaves its config key untouched — the form
        # sends only what the user actually filled in
        if req.context is not None:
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
            return _settings_error(f"не записать: {exc}", 500)
    return {"ok": True, "id": model_id, "config": path.name}
