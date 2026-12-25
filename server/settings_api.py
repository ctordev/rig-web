"""GET/PUT /api/settings: the settings section backend.

The spec table (one entry per RIG_WEB_*/RIGWEB_* variable the UI shows), the
value resolution (saved overlay > environment > code default), the
persistence to DATA_DIR/settings.json and the runtime/restart split live
here; app.py keeps the thin handlers (include_router is deliberately unused:
FastAPI mounts routers lazily — see the note on power in app.py). The module
does not import app (no cyclic import).

The validation rules are NOT duplicated here: config.py owns them
(config.validate_setting), the same entry the startup overlay applies at
import. PUT persists every submitted key to settings.json first, then
applies the runtime keys in-process and answers applied/restart_required;
the restart keys are captured by their modules at import time, so they are
persisted now and land at the next service start.
"""
import json
import logging
import os
import threading
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

from fastapi import Request
from fastapi.responses import JSONResponse

import config
from _audit import _client_host
from collectors import usage
from collectors._util import atomic_write

# The logger name is deliberately "rig-web.app": the audit journal must not
# change its shape because of where the block lives (power.py,
# model_settings.py).
_log = logging.getLogger("rig-web.app")

# read-modify-write of settings.json: two parallel PUTs must not lose each
# other's keys (the same policy as model_settings._SETTINGS_WRITE_LOCK).
_WRITE_LOCK = threading.Lock()

# The category order of the GET items; within one category the keys sort
# alphabetically.
_CATEGORY_ORDER = ("engine", "paths", "timing", "usage", "features",
                   "security", "meta")


@dataclass(frozen=True)
class _Spec:
    """One settings row of the section.

    ``default`` resolves the CODE default as the displayed string: for the
    path-like keys the resolved value (the home-based Strata path, the repo
    data dir…), read from the module constants that carry it while the
    variable itself is unset. ``min``/``max`` are the inclusive display
    bounds (null when the rule is an exclusive floor — the positive floats
    — or has no ceiling); validation itself lives in
    config.validate_setting, never in this table."""
    key: str
    category: str
    type: str
    apply: str
    editable: bool
    locked_reason: str | None
    default: Callable[[], str]
    choices: tuple[str, ...] | None = None
    min: float | int | None = None
    max: float | int | None = None


def _const(text: str) -> Callable[[], str]:
    """A literal code default as a resolver."""
    return lambda: text


def _default_strata_dir() -> str:
    """The resolved code default of STRATA_DIR: the home-based terminal path
    (the same expression config.py falls back to)."""
    return str(Path.home() / "Strata" / "terminal")


def _default_data_dir() -> str:
    """The resolved code default of DATA_DIR. While the variable is unset
    the attribute carries exactly the code default (the repo data dir, or
    data-fake in fake mode); when it is set the attribute echoes the
    environment, so the repo-root default is recomputed instead."""
    if os.environ.get("RIG_WEB_DATA_DIR", "").strip():
        return str(config.REPO_ROOT / "data")
    return str(config.DATA_DIR)


def _default_kiosk_release_dir() -> str:
    """The resolved code default of KIOSK_RELEASE_DIR: it derives from the
    effective DATA_DIR, so the attribute carries it while the variable
    itself is unset."""
    if os.environ.get("RIG_WEB_KIOSK_RELEASE_DIR", "").strip():
        return str(config.DATA_DIR / "kiosk-release")
    return str(config.KIOSK_RELEASE_DIR)


def _default_usd_rub() -> str:
    """The usage-ledger default rate, resolved (the seed the journal starts
    from when nothing overrides it)."""
    return str(usage.DEFAULT_PRICES["usd_rub"])


def _default_tariff_rub_kwh() -> str:
    """The usage-ledger default tariff, resolved."""
    return str(usage.DEFAULT_PRICES["tariff_rub_kwh"])


_LOCK_ALLOWLIST = ("allowlist changes can lock everyone out of the "
                   "unauthenticated UI; edit /etc/rig-web.env")
_LOCK_BIND = "bind address belongs to the service unit; edit /etc/rig-web.env"
_LOCK_EXEC = ("execution surface: starters and stop scripts are executed "
              "by the UI")
_LOCK_CMD = ("command executed with elevated privileges; deployment-level "
             "setting")
_LOCK_PRIV = "privilege switches; only the environment may enable them"
_LOCK_PATH = "paths to executables; deployment-level setting"
_LOCK_VPN = "WireGuard target; deployment-level setting"

# The exhaustive inventory: one entry per variable the section shows. The
# completeness invariant (every RIG_WEB_*/RIGWEB_* name in config.py and
# comfy.py has exactly one entry here, and nothing else) is enforced by
# server/tests/test_qa12_settings.py.
_SPEC_LIST = [
    # -- engine ---------------------------------------------------------------
    _Spec("RIG_WEB_ENGINE_HOST", "engine", "str", "runtime", True, None,
          _const("127.0.0.1")),
    _Spec("RIG_WEB_ENGINE_PORT", "engine", "int", "runtime", True, None,
          _const("8080"), min=1, max=65535),
    _Spec("RIG_WEB_STRATA_DIR", "engine", "str", "static", False, _LOCK_EXEC,
          _default_strata_dir),
    _Spec("RIG_WEB_STARTER_GLOB", "engine", "str", "static", False,
          _LOCK_EXEC, _const("run-*.sh")),
    _Spec("RIG_WEB_STOP_SCRIPT", "engine", "str", "static", False,
          _LOCK_EXEC, _const("")),
    # -- paths --------------------------------------------------------------------
    _Spec("RIG_WEB_LOG_DIR", "paths", "str", "runtime", True, None,
          _const("/tmp")),
    _Spec("RIG_WEB_DATA_DIR", "paths", "str", "static", False,
          "location of the journal and the settings file itself",
          _default_data_dir),
    _Spec("RIG_WEB_NVIDIA_SMI", "paths", "str", "static", False, _LOCK_PATH,
          _const("")),
    _Spec("RIG_WEB_LSPCI", "paths", "str", "static", False, _LOCK_PATH,
          _const("")),
    _Spec("RIG_WEB_KIOSK_RELEASE_DIR", "paths", "str", "static", False,
          "kiosk release staging; deployment infrastructure",
          _default_kiosk_release_dir),
    # comfy.py reads this straight from the environment at import (not a
    # config.py attribute); the value below comes from os.environ like any
    # other key, the default is comfy.py's fallback.
    _Spec("RIGWEB_COMFY_PROGRESS", "paths", "str", "static", False,
          "must match the comfyui.service environment; deployment-level "
          "setting", _const("/tmp/rigweb-comfy-progress.json")),
    # -- timing --------------------------------------------------------------------
    _Spec("RIG_WEB_TICK_SEC", "timing", "float", "restart", True, None,
          _const("0.5")),
    _Spec("RIG_WEB_HISTORY_SEC", "timing", "float", "restart", True, None,
          _const("1200")),
    _Spec("RIG_WEB_MODELS_POLL_SEC", "timing", "float", "restart", True,
          None, _const("5.0")),
    _Spec("RIG_WEB_STOP_TIMEOUT_SEC", "timing", "float", "restart", True,
          None, _const("90.0")),
    _Spec("RIG_WEB_STARTING_TTL_SEC", "timing", "float", "restart", True,
          None, _const("300.0")),
    _Spec("RIG_WEB_RETENTION_DAYS", "timing", "int", "restart", True, None,
          _const("90"), min=1),
    _Spec("RIG_WEB_MAX_LOG_SESSIONS", "timing", "int", "restart", True, None,
          _const("4"), min=1),
    _Spec("RIG_WEB_MAX_TERM_SESSIONS", "timing", "int", "runtime", True,
          None, _const("8"), min=1),
    _Spec("RIG_WEB_MAX_TERM_CLIENTS", "timing", "int", "restart", True, None,
          _const("8"), min=1),
    # -- usage ----------------------------------------------------------------------
    _Spec("RIG_WEB_USD_RUB", "usage", "float", "runtime", True, None,
          _default_usd_rub),
    _Spec("RIG_WEB_TARIFF_RUB_KWH", "usage", "float", "runtime", True, None,
          _default_tariff_rub_kwh),
    _Spec("RIG_WEB_CPU_POWER_CMD", "usage", "str", "static", False,
          _LOCK_CMD, _const("")),
    _Spec("RIG_WEB_POWER_REBOOT_CMD", "usage", "str", "static", False,
          _LOCK_CMD, _const("")),
    _Spec("RIG_WEB_POWER_SHUTDOWN_CMD", "usage", "str", "static", False,
          _LOCK_CMD, _const("")),
    # -- features -------------------------------------------------------------------
    _Spec("RIG_WEB_GPU_BACKEND", "features", "enum", "restart", True, None,
          _const("auto"), choices=("auto", "nvidia", "amd", "off")),
    _Spec("RIG_WEB_VPN_IFACE", "features", "str", "static", False, _LOCK_VPN,
          _const("wg0")),
    _Spec("RIG_WEB_VPN_CONF_DIR", "features", "str", "static", False,
          _LOCK_VPN, _const("/etc/wireguard")),
    _Spec("RIG_WEB_POWER_ENABLED", "features", "enum", "static", False,
          _LOCK_PRIV, _const("1"), choices=("1", "0")),
    _Spec("RIG_WEB_TERM_ENABLED", "features", "enum", "static", False,
          _LOCK_PRIV, _const("1"), choices=("1", "0")),
    # -- security ---------------------------------------------------------------------
    _Spec("RIG_WEB_HOST", "security", "str", "static", False, _LOCK_BIND,
          _const("0.0.0.0")),
    _Spec("RIG_WEB_PORT", "security", "int", "static", False, _LOCK_BIND,
          _const("8090"), min=1, max=65535),
    _Spec("RIG_WEB_ALLOWED_NET", "security", "str", "static", False,
          _LOCK_ALLOWLIST, _const("192.168.1.0/24")),
    _Spec("RIG_WEB_ALLOWED_HOSTS", "security", "str", "static", False,
          _LOCK_ALLOWLIST, _const("")),
    _Spec("RIG_WEB_FAKE", "security", "str", "static", False,
          "development flag captured throughout the code", _const("")),
    # -- meta ---------------------------------------------------------------------------
    _Spec("RIG_WEB_BUILD", "meta", "str", "static", False,
          "deployment identity, rendered by deploy.sh", _const("dev")),
]

# The contract order: by category (fixed above), then by key.
SPEC: tuple[_Spec, ...] = tuple(
    sorted(_SPEC_LIST,
           key=lambda s: (_CATEGORY_ORDER.index(s.category), s.key)))
SPEC_BY_KEY = {s.key: s for s in SPEC}


# ------------------------------------------------------------- value resolution

def overlay_path() -> Path:
    """The settings file — config.settings_overlay_path, the same path the
    startup overlay reads."""
    return config.settings_overlay_path()


def _read_overlay() -> dict:
    """The settings.json overlay as stored, no validation: {} when absent,
    unreadable or not an object. The startup path validates every entry
    separately (config.load_settings_overlay warns and skips); this is the
    merge base for writes, so unrelated entries survive a save."""
    try:
        data = json.loads(overlay_path().read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}
    return data if isinstance(data, dict) else {}


def _saved_settings() -> dict:
    """The overlay entries that are valid settings: spec-known keys whose
    value passes the shared validation. A broken hand-edit falls through to
    env/default in the GET items (the startup overlay skips it the same
    way), so what the UI shows is what the service runs with."""
    out = {}
    for key, value in _read_overlay().items():
        if key not in SPEC_BY_KEY:
            continue
        if config.validate_setting(key, value)[1] is None:
            out[key] = value
    return out


def settings_payload() -> dict:
    """The GET /api/settings body: {"items": [...]} in the contract order.

    ``value``/``default`` are always strings (as displayed); the source is
    resolved per key: saved overlay (valid entries only) > non-empty
    environment > the spec's resolved code default."""
    saved = _saved_settings()
    items = []
    for spec in SPEC:
        default = spec.default()
        env = os.environ.get(spec.key) or ""
        if spec.key in saved:
            value, source = saved[spec.key], "saved"
        elif env:
            value, source = env, "env"
        else:
            value, source = default, "default"
        items.append({
            "key": spec.key,
            "category": spec.category,
            "type": spec.type,
            "value": value,
            "default": default,
            "source": source,
            "editable": spec.editable,
            "apply": spec.apply,
            "choices": list(spec.choices) if spec.choices else None,
            "min": spec.min,
            "max": spec.max,
            "locked_reason": spec.locked_reason,
        })
    return {"items": items}


def settings_response() -> JSONResponse:
    """The thin GET handler's response (app.py stays route-only)."""
    return JSONResponse(settings_payload())


# ------------------------------------------------------------------- PUT side

def _persist(values: dict) -> None:
    """Merge ``values`` into settings.json and write it atomically.

    The mode policy is lastmodel.py's: an existing file keeps its mode, a
    fresh one gets 0o644 (mkstemp's private 0600 would surprise a hand
    chmod). Raises OSError — the caller degrades it into a clean error
    body, never a traceback."""
    target = overlay_path()
    target.parent.mkdir(parents=True, exist_ok=True)
    data = _read_overlay()
    data.update(values)
    try:
        mode = target.stat().st_mode & 0o7777
    except OSError:
        mode = 0o644
    atomic_write(target,
                 json.dumps(data, indent=2, sort_keys=True) + "\n",
                 mode=mode)


def apply_settings(values: dict, request: Request = None) -> JSONResponse:
    """PUT /api/settings: validate everything, persist everything, apply the
    runtime keys, answer applied/restart_required.

    All-or-nothing: the first invalid entry answers 400 (naming the key) and
    nothing is written. ``request`` feeds the audit line; handlers that
    tests call directly may omit it («?» peer, the _client_host contract)."""
    coerced: dict[str, object] = {}
    for key, raw in values.items():
        spec = SPEC_BY_KEY.get(key)
        if spec is None:
            return JSONResponse({"ok": False,
                                 "error": f"unknown setting: {key}"},
                                status_code=400)
        if not spec.editable:
            # the locked reason repeats verbatim: the UI shows what the
            # deploy docs say to edit instead
            return JSONResponse(
                {"ok": False, "error": f"{key}: {spec.locked_reason}"},
                status_code=400)
        value, error = config.validate_setting(key, raw)
        if error:
            return JSONResponse({"ok": False, "error": error},
                                status_code=400)
        coerced[key] = value
    # The cross-key guard the import applies (config.history_points_error):
    # the ring size HISTORY_SEC/TICK_SEC stays finite and bounded. The
    # effective values of both keys decide — a submitted key overrides the
    # current attribute.
    if "RIG_WEB_TICK_SEC" in coerced or "RIG_WEB_HISTORY_SEC" in coerced:
        tick = (coerced["RIG_WEB_TICK_SEC"]
                if "RIG_WEB_TICK_SEC" in coerced else config.TICK_SEC)
        history = (coerced["RIG_WEB_HISTORY_SEC"]
                   if "RIG_WEB_HISTORY_SEC" in coerced
                   else config.HISTORY_SEC)
        points_error = config.history_points_error(history / tick)
        if points_error:
            return JSONResponse({"ok": False, "error": points_error},
                                status_code=400)
    if not coerced:
        # an empty values object is a no-op: nothing written, nothing applied
        return JSONResponse({"ok": True, "applied": [],
                             "restart_required": []})
    try:
        with _WRITE_LOCK:
            _persist({key: str(raw) for key, raw in values.items()})
    except OSError as exc:
        # a full disk or a foreign directory: the values stay in the
        # environment, the client gets the reason — no traceback
        return JSONResponse({"ok": False,
                             "error": f"failed to save settings: {exc}"},
                            status_code=500)
    applied: list[str] = []
    restart_required: list[str] = []
    engine_changed = False
    for key, value in coerced.items():
        spec = SPEC_BY_KEY[key]
        if spec.apply == "runtime":
            setattr(config, config.setting_attribute(key), value)
            applied.append(key)
            if key in ("RIG_WEB_ENGINE_HOST", "RIG_WEB_ENGINE_PORT"):
                engine_changed = True
        else:
            # captured at import elsewhere: persisted now, effective at the
            # next service start — never applied live
            restart_required.append(key)
    if engine_changed:
        # the engine URLs are frozen f-strings the consumers read per call:
        # recompute them from the new host/port
        config.refresh_derived()
    _log.info("audit: settings update from %s: applied=%s restart_required=%s",
              _client_host(request), applied, restart_required)
    return JSONResponse({"ok": True, "applied": applied,
                         "restart_required": restart_required})
