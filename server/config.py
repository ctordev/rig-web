"""Configuration from environment variables."""
import ipaddress
import json
import logging
import math
import os
import re
from functools import partial
from pathlib import Path
from urllib.parse import urlsplit

REPO_ROOT = Path(__file__).resolve().parent.parent

# The rig-web namespace: app.py attaches the console handler to it at import,
# but config runs first — warnings logged here reach stderr through logging's
# last-resort handler and land in the journal either way.
_price_log = logging.getLogger("rig-web.config")


def _env_int(name: str, default: int) -> int:
    """int() over an env var, with a message that names the variable: a bare
    ValueError at import time would send systemd into a restart loop with an
    unreadable traceback. Fail-fast."""
    raw = os.environ.get(name, "")
    if not raw:
        return default
    try:
        return int(raw)
    except ValueError:
        raise SystemExit(f"{name}: expected an integer, got {raw!r}") from None


def _env_port(name: str, default: int) -> int:
    """A TCP port in 1..65535. 0 is not a usable listen/connect port here,
    and a value above 65535 would fail much later with an unreadable socket
    error, so both are rejected at import with the variable named."""
    value = _env_int(name, default)
    if not 1 <= value <= 65535:
        raise SystemExit(
            f"{name}: expected a TCP port in 1..65535, got {value!r}")
    return value


def _env_float(name: str, default: float) -> float:
    """float() over an env var, with the same fail-fast contract as _env_int."""
    raw = os.environ.get(name, "")
    if not raw:
        return default
    try:
        value = float(raw)
    except ValueError:
        raise SystemExit(f"{name}: expected a number, got {raw!r}") from None
    if not math.isfinite(value):
        raise SystemExit(f"{name}: expected a finite number, got {raw!r}")
    return value


def _env_int_min(name: str, default: int, minimum: int) -> int:
    """_env_int with a lower bound: a negative session cap refuses every
    session forever, and a negative retention puts the prune cut in the
    future and wipes the whole journal — both silent misconfigurations."""
    v = _env_int(name, default)
    if v < minimum:
        raise SystemExit(f"{name}: expected >= {minimum}, got {v!r}")
    return v


def _env_positive_float(name: str, default: float) -> float:
    """_env_float with a positivity floor: TICK_SEC=0 divides by zero in
    events.py's ring size at import time (a systemd restart loop with a
    traceback), and a non-positive poll interval is a busy loop."""
    v = _env_float(name, default)
    if v <= 0:
        raise SystemExit(f"{name}: expected a positive number, got {v!r}")
    return v


# -- settings section: the validation rules (single source) ------------------

# The settings section edits the values below at runtime
# (server/settings_api.py). The same rules answer both consumers: the
# startup overlay (DATA_DIR/settings.json, applied at the end of this module
# — the restart keys are captured by their modules at import time, so the
# overlay has to land before anything else imports config) and PUT
# /api/settings. Non-fatal by contract: every validator returns
# ``(coerced value, None)`` or ``(None, English error naming the variable)``
# — the overlay warns and skips (a typo in the file must never keep the
# service from starting), the API answers 400. The fail-fast _env_* helpers
# above keep their own contract: a bad environment value still stops the
# import, with the variable named.

def validate_text(name: str, raw: str) -> tuple:
    """A non-empty string (hosts, paths, command overrides)."""
    if not raw.strip():
        return None, f"{name}: expected a non-empty string, got {raw!r}"
    return raw, None


def validate_port(name: str, raw: str) -> tuple:
    """A TCP port in 1..65535 — the _env_port bound without the SystemExit."""
    try:
        value = int(raw.strip())
    except ValueError:
        return None, f"{name}: expected a TCP port in 1..65535, got {raw!r}"
    if not 1 <= value <= 65535:
        return None, f"{name}: expected a TCP port in 1..65535, got {value!r}"
    return value, None


def validate_positive_float(name: str, raw: str) -> tuple:
    """A finite number above zero — the _env_positive_float bound without
    the SystemExit (an engine poll interval, a price seed, a ring period)."""
    try:
        value = float(raw.strip())
    except ValueError:
        return None, f"{name}: expected a number, got {raw!r}"
    if not math.isfinite(value) or value <= 0:
        return None, f"{name}: expected a positive finite number, got {raw!r}"
    return value, None


def validate_int_min(name: str, raw: str, minimum: int) -> tuple:
    """An integer at or above ``minimum`` — the _env_int_min bound without
    the SystemExit."""
    try:
        value = int(raw.strip())
    except ValueError:
        return None, f"{name}: expected an integer, got {raw!r}"
    if value < minimum:
        return None, f"{name}: expected >= {minimum}, got {value!r}"
    return value, None


def validate_choice(name: str, raw: str, choices) -> tuple:
    """Exact membership in ``choices`` — the GPU_BACKEND/POWER_ENABLED
    style enum check without the SystemExit."""
    if raw not in choices:
        return None, f"{name}: expected {'|'.join(choices)}, got {raw!r}"
    return raw, None


def _validate_log_dir(name: str, raw: str) -> tuple:
    """A path: the text rule plus the Path coercion the attribute carries."""
    value, error = validate_text(name, raw)
    if error:
        return None, error
    return Path(value), None


# The editable set with its single-source rules: env name -> (config
# attribute, validator). The section's locked keys are absent here:
# validate_setting rejects them and the startup overlay skips them with the
# locked reason below (the per-key reason texts live in
# server/settings_api.py; the membership only classifies the warning).
_SETTINGS_RULES = {
    # apply "runtime"
    "RIG_WEB_ENGINE_HOST": ("ENGINE_HOST", validate_text),
    "RIG_WEB_ENGINE_PORT": ("ENGINE_PORT", validate_port),
    "RIG_WEB_LOG_DIR": ("LOG_DIR", _validate_log_dir),
    "RIG_WEB_USD_RUB": ("USD_RUB", validate_positive_float),
    "RIG_WEB_TARIFF_RUB_KWH": ("TARIFF_RUB_KWH", validate_positive_float),
    "RIG_WEB_MAX_TERM_SESSIONS": ("MAX_TERM_SESSIONS",
                                  partial(validate_int_min, minimum=1)),
    # apply "restart": persisted now, captured by their modules at import
    "RIG_WEB_TICK_SEC": ("TICK_SEC", validate_positive_float),
    "RIG_WEB_HISTORY_SEC": ("HISTORY_SEC", validate_positive_float),
    "RIG_WEB_MODELS_POLL_SEC": ("MODELS_POLL_SEC", validate_positive_float),
    "RIG_WEB_STOP_TIMEOUT_SEC": ("STOP_TIMEOUT_SEC", validate_positive_float),
    "RIG_WEB_STARTING_TTL_SEC": ("STARTING_TTL_SEC", validate_positive_float),
    "RIG_WEB_RETENTION_DAYS": ("RETENTION_DAYS",
                               partial(validate_int_min, minimum=1)),
    "RIG_WEB_MAX_LOG_SESSIONS": ("MAX_LOG_SESSIONS",
                                 partial(validate_int_min, minimum=1)),
    "RIG_WEB_MAX_TERM_CLIENTS": ("MAX_TERM_CLIENTS",
                                 partial(validate_int_min, minimum=1)),
    "RIG_WEB_GPU_BACKEND": ("GPU_BACKEND",
                            partial(validate_choice,
                                    choices=("auto", "nvidia", "amd", "off"))),
}

# The deployment-level keys the section shows read-only. They are never
# applied — at runtime (PUT answers 400 with the locked reason) nor at
# startup (the overlay below skips them) — because each one moves the
# service's trust surface: bind/allowlists, privilege switches, executed
# commands and paths, the WireGuard target, the kiosk staging dir, the
# journal location itself, the ComfyUI mirror (comfy.py reads it straight
# from the environment at import), the authorization/TLS material of
# plan 2026-12-25 (the credential and the certificate paths live in the
# root-only env file; deploy.sh owns the TLS generation) or the relay
# tunnel keys of plan 2026-12-27 (the hub URL and both tokens are the
# deployment's network credential — env file only).
_SETTINGS_LOCKED = frozenset({
    "RIG_WEB_ALLOWED_NET", "RIG_WEB_ALLOWED_HOSTS", "RIG_WEB_HOST",
    "RIG_WEB_PORT", "RIG_WEB_BUILD", "RIG_WEB_FAKE", "RIG_WEB_DATA_DIR",
    "RIG_WEB_STRATA_DIR", "RIG_WEB_STARTER_GLOB", "RIG_WEB_STOP_SCRIPT",
    "RIG_WEB_CPU_POWER_CMD", "RIG_WEB_POWER_REBOOT_CMD",
    "RIG_WEB_POWER_SHUTDOWN_CMD", "RIG_WEB_POWER_ENABLED",
    "RIG_WEB_TERM_ENABLED", "RIG_WEB_NVIDIA_SMI", "RIG_WEB_LSPCI",
    "RIG_WEB_VPN_IFACE", "RIG_WEB_VPN_CONF_DIR", "RIG_WEB_KIOSK_RELEASE_DIR",
    "RIG_WEB_AUTH_ADMIN_TOKEN", "RIG_WEB_AUTH_SESSION_DAYS",
    "RIG_WEB_TLS_CERT", "RIG_WEB_TLS_KEY",
    "RIG_WEB_RELAY_URL", "RIG_WEB_RELAY_TUNNEL_TOKEN",
    "RIG_WEB_RELAY_KIOSK_TOKEN", "RIG_WEB_RELAY_CA",
    "RIGWEB_COMFY_PROGRESS",
})


def validate_setting(key: str, raw):
    """Validate one settings value against the editable rules.

    ``(coerced value, None)`` on success, ``(None, English error naming the
    key)`` on failure. The single validation entry point shared by the
    startup overlay (below) and PUT /api/settings — the bounds live here
    once. ``raw`` must be a string: settings.json stores strings and PUT
    refuses anything else, so a hand-edited number is rejected like a bad
    value."""
    if not isinstance(raw, str):
        return None, f"{key}: expected a string value, got {raw!r}"
    rule = _SETTINGS_RULES.get(key)
    if rule is None:
        if key in _SETTINGS_LOCKED:
            return None, f"{key}: locked (deployment-level setting)"
        return None, f"{key}: unknown setting"
    _attr, validator = rule
    return validator(key, raw)


def setting_attribute(key: str) -> str | None:
    """The config attribute a settings key writes to; None when the key is
    not editable (unknown or locked)."""
    rule = _SETTINGS_RULES.get(key)
    return rule[0] if rule else None


def history_points_error(points: float) -> str | None:
    """The history-points guard as a reusable non-fatal check: None when the
    pair is usable, else an English error naming both variables. The import
    below raises SystemExit with this message; PUT /api/settings answers 400
    with it — one source for the rule."""
    if not math.isfinite(points) or points > 1_000_000:
        return ("RIG_WEB_HISTORY_SEC/RIG_WEB_TICK_SEC: too many history "
                f"points ({points!r})")
    return None


def _url_host(host: str) -> str:
    """Host part of an engine URL, IPv6 wrapped in brackets.

    http://::1:8080/... is not a valid URL — the port would parse as part
    of the address — so RIG_WEB_ENGINE_HOST in IPv6 form must be bracketed
    before it goes into STRATA_API / STRATA_TELEMETRY / STRATA_METRICS.
    Empty falls back to the default loopback; an already-bracketed value
    is left alone."""
    host = (host or "").strip() or "127.0.0.1"
    if ":" in host and not host.startswith("["):
        return f"[{host}]"
    return host


HOST = os.environ.get("RIG_WEB_HOST", "0.0.0.0")
PORT = _env_port("RIG_WEB_PORT", 8090)
# Identity of the deployed tree for health-checks: deploy renders the git
# short sha; a plain source checkout answers "dev".
BUILD = os.environ.get("RIG_WEB_BUILD", "dev") or "dev"
# Strata starters and configs live in the terminal directory. The default
# follows the user's home, so the same tree works for any rig user
# (<strata-dir>/terminal, where <strata-dir> is the Strata checkout root).
# `or` and not a plain default: an empty RIG_WEB_STRATA_DIR must fall back to
# the home default, not collapse STRATA_DIR to Path("") == the CWD (same rule
# as DATA_DIR below).
STRATA_DIR = Path(os.environ.get("RIG_WEB_STRATA_DIR")
                  or (Path.home() / "Strata" / "terminal"))
FAKE = os.environ.get("RIG_WEB_FAKE", "") == "1"

# Comma-separated CIDRs allowed to reach the app (plus loopback always).
# The rig-web UI has no auth, so by default it stays LAN-only.
ALLOWED_NETS = os.environ.get("RIG_WEB_ALLOWED_NET", "192.168.1.0/24")

# Extra Host names that pass the DNS-rebinding guard (comma-separated; the
# machine's own hostname, its interface addresses and loopback are always
# allowed). Empty by default.
ALLOWED_HOSTS = os.environ.get("RIG_WEB_ALLOWED_HOSTS", "")

# The engine's HTTP port: where rig-web polls the production engine and the
# port the engine's built-in web app (chat + the standard Monitor tab) is
# served on. One port per deployment — the starters share it; move it here
# (RIG_WEB_ENGINE_PORT) if that ever changes.
ENGINE_PORT = _env_port("RIG_WEB_ENGINE_PORT", 8080)

# Address the engine listens on. The engine runs on the rig itself and rig-web
# polls it over loopback; only a remote engine would need RIG_WEB_ENGINE_HOST.
ENGINE_HOST = os.environ.get("RIG_WEB_ENGINE_HOST", "127.0.0.1")

# Strata production API (read-only polling, never start it from here).
STRATA_API = f"http://{_url_host(ENGINE_HOST)}:{ENGINE_PORT}/v1/models"

# The engine's versioned telemetry endpoint (schema 1): the same snapshot
# monitor.sh wraps (monitor.sh prefers this endpoint itself). A direct GET
# replaces the ~0.16 s shell+python subprocess per sample.
STRATA_TELEMETRY = (f"http://{_url_host(ENGINE_HOST)}:{ENGINE_PORT}"
                    f"/v1/telemetry")

# Full engine metrics: totals, kept finished requests, hardware — the usage
# ledger (collectors/usage.py) samples the request list from here.
STRATA_METRICS = f"http://{_url_host(ENGINE_HOST)}:{ENGINE_PORT}/metrics"


def refresh_derived() -> None:
    """Re-freeze the three engine URL constants from the current
    ENGINE_HOST/ENGINE_PORT.

    The constants are frozen f-strings at import and the consumers read them
    per call (collectors/strata.py, collectors/usage_ingest.py), so a
    runtime change of either engine key (PUT /api/settings) must recompute
    them here — without this the pollers would keep the old host/port. Call
    after changing ENGINE_HOST or ENGINE_PORT."""
    global STRATA_API, STRATA_TELEMETRY, STRATA_METRICS
    STRATA_API = f"http://{_url_host(ENGINE_HOST)}:{ENGINE_PORT}/v1/models"
    STRATA_TELEMETRY = (f"http://{_url_host(ENGINE_HOST)}:{ENGINE_PORT}"
                        f"/v1/telemetry")
    STRATA_METRICS = f"http://{_url_host(ENGINE_HOST)}:{ENGINE_PORT}/metrics"


# Log file for a started model: <LOG_DIR>/rig-web-<id>.log. /tmp by default;
# move it out of /tmp if the rig wipes /tmp on reboot. Empty means the default
# (/tmp), not Path("") == the CWD.
LOG_DIR = Path(os.environ.get("RIG_WEB_LOG_DIR") or "/tmp")


def log_path_for(model_id: str) -> Path:
    """Log file a started model writes to (the live-log stream tails this).

    ``model_id`` comes from a starter/config name and must never turn into
    a path: separators, ``..`` and other special characters become ``_``.
    """
    safe = re.sub(r"[^A-Za-z0-9._-]", "_", str(model_id))
    return LOG_DIR / f"rig-web-{safe}.log"


# Usage & cost journal (SQLite) + editable price settings. The rsync in
# deploy.sh excludes this directory, so the ledger survives every deploy.
# `or` and not a plain default: an empty RIG_WEB_DATA_DIR must fall back to
# the repo default, not collapse DATA_DIR to Path("") == the CWD.
DATA_DIR = Path(os.environ.get("RIG_WEB_DATA_DIR") or (REPO_ROOT / "data"))
if FAKE and not os.environ.get("RIG_WEB_DATA_DIR"):
    # fake mode writes synthetic journal rows every ~15 s; without an explicit
    # dir they would land in the production journal the default points at
    DATA_DIR = REPO_ROOT / "data-fake"
USAGE_DB = DATA_DIR / "usage.db"

# -- timings and limits ------------------------------------------------------

# Seconds between collected snapshots (the SSE `snapshot` cadence, 2 Hz).
TICK_SEC = _env_positive_float("RIG_WEB_TICK_SEC", 0.5)
# Seconds of chart history kept server-side. The ring buffer holds
# HISTORY_SEC / TICK_SEC points (defaults: 1200 / 0.5 = 2400 points).
HISTORY_SEC = _env_positive_float("RIG_WEB_HISTORY_SEC", 1200)
# Even finite env values can divide into an infinite/unsized ring (1e308 /
# 1e-308). A clear fail-fast beats an OverflowError inside events.deque
# after startup. The rule itself lives in history_points_error — the settings
# API answers 400 with the same message instead of raising.
_HISTORY_POINTS = HISTORY_SEC / TICK_SEC
_POINTS_ERROR = history_points_error(_HISTORY_POINTS)
if _POINTS_ERROR:
    raise SystemExit(_POINTS_ERROR)
# The ring size in points, computed once: events.py uses this value instead
# of recomputing the formula, so a guard change here cannot diverge silently
# from the hub's deque.
HISTORY_POINTS = max(1, int(_HISTORY_POINTS))
# Seconds between model-list polls (their own thread, see events.py).
MODELS_POLL_SEC = _env_positive_float("RIG_WEB_MODELS_POLL_SEC", 5.0)
# Seconds a stop may wait for the engine before it is declared failed.
STOP_TIMEOUT_SEC = _env_positive_float("RIG_WEB_STOP_TIMEOUT_SEC", 90.0)
# Seconds after which a model still reported as "starting" is considered
# stuck (a load that never finishes).
STARTING_TTL_SEC = _env_positive_float("RIG_WEB_STARTING_TTL_SEC", 300.0)
# Days the usage journal is kept before old rows are dropped.
RETENTION_DAYS = _env_int_min("RIG_WEB_RETENTION_DAYS", 90, 1)
# Concurrent live-log sessions (WS /ws/log), same cap policy.
MAX_LOG_SESSIONS = _env_int_min("RIG_WEB_MAX_LOG_SESSIONS", 4, 1)
# Concurrent interactive shells (REST/WS terminal).  Each session owns a pty,
# three threads and up to 2 MiB of replay output, so an unbounded registry is
# a trivial local DoS.
MAX_TERM_SESSIONS = _env_int_min("RIG_WEB_MAX_TERM_SESSIONS", 8, 1)
# Concurrent WS windows per terminal session. MAX_TERM_SESSIONS bounds only
# the session count, while every client holds its own bounded queue (up to
# 2 MiB) and a sender task, so the window count per session is capped too.
MAX_TERM_CLIENTS = _env_int_min("RIG_WEB_MAX_TERM_CLIENTS", 8, 1)

# -- GPU collector backend ------------------------------------------------------

# auto (probe nvidia/amd) | nvidia | amd | off. Validated here so a typo dies
# at import with a clear message instead of picking a silent wrong backend.
GPU_BACKEND = os.environ.get("RIG_WEB_GPU_BACKEND", "auto")
if GPU_BACKEND not in ("auto", "nvidia", "amd", "off"):
    raise SystemExit(
        f"RIG_WEB_GPU_BACKEND: expected auto|nvidia|amd|off, got {GPU_BACKEND!r}")

# Explicit tool paths for the GPU collectors. Empty = find on PATH
# (shutil.which).
NVIDIA_SMI = os.environ.get("RIG_WEB_NVIDIA_SMI", "")
LSPCI = os.environ.get("RIG_WEB_LSPCI", "")

# CPU power reading command. Empty = the current `sudo -n turbostat ...`
# default in collectors/usage.py.
CPU_POWER_CMD = os.environ.get("RIG_WEB_CPU_POWER_CMD", "")

# -- usage ledger pricing --------------------------------------------------------

# Default price inputs. None = the defaults in collectors/usage.py; prices
# edited in the UI (usage.db) still win over both. usage._default_prices
# reads both through `if config.X:` + _as_finite_float, so None falls through
# to the default without touching usage.py.
def _env_positive_price(name: str) -> float | None:
    """Positive finite float from an env var, None when unset or invalid.

    A price seed is not worth failing the import over: warn with the variable
    and the value named, keep the default — a bad value must not take the
    service down or flow negatives into the price database."""
    raw = os.environ.get(name, "")
    if not raw.strip():
        return None
    try:
        value = float(raw)
    except ValueError:
        _price_log.warning("%s: expected a number, got %r — using the default",
                           name, raw)
        return None
    if not math.isfinite(value) or value <= 0:
        _price_log.warning("%s: expected a positive finite number, got %r"
                           " — using the default", name, raw)
        return None
    return value


USD_RUB = _env_positive_price("RIG_WEB_USD_RUB")
TARIFF_RUB_KWH = _env_positive_price("RIG_WEB_TARIFF_RUB_KWH")

# -- start/stop helpers -----------------------------------------------------------

# Stop script and starter glob: a bare name is resolved against STRATA_DIR,
# an absolute path is used as-is. Empty (the default) — the native stop in
# server/rigstop.py; a set value keeps the external-script path.
STOP_SCRIPT = os.environ.get("RIG_WEB_STOP_SCRIPT", "")
# The glob is resolved against STRATA_DIR by Path.glob(), which rejects
# absolute patterns with a late, unreadable NotImplementedError. Empty means
# the default (an empty env var must not turn into "match nothing"), and an
# absolute path is a deployment mistake: fail at import with the variable
# named instead of at the first model-list poll.
_STARTER_GLOB_DEFAULT = "run-*.sh"
_starter_glob = os.environ.get("RIG_WEB_STARTER_GLOB", "")
if not _starter_glob.strip():
    STARTER_GLOB = _STARTER_GLOB_DEFAULT
elif Path(_starter_glob).is_absolute():
    raise SystemExit(
        "RIG_WEB_STARTER_GLOB: expected a glob relative to "
        f"RIG_WEB_STRATA_DIR, got the absolute path {_starter_glob!r}")
else:
    STARTER_GLOB = _starter_glob

# -- VPN button --------------------------------------------------------------------

# WireGuard interface and config dir for the dashboard button (server/vpn.py):
# the button only appears where the wg-quick config exists, so a rig without
# WireGuard shows no control. Names are neutral defaults on purpose; the
# personal setup stays in the environment, not in the repo.
VPN_IFACE = os.environ.get("RIG_WEB_VPN_IFACE", "wg0")
VPN_CONF_DIR = os.environ.get("RIG_WEB_VPN_CONF_DIR", "/etc/wireguard")

# -- power tab ----------------------------------------------------------------------

# "1" keeps the reboot/shutdown actions enabled; "0" disables them. Validated
# like GPU_BACKEND: a typo must not silently flip the power controls.
POWER_ENABLED = os.environ.get("RIG_WEB_POWER_ENABLED", "1")
if POWER_ENABLED not in ("1", "0"):
    raise SystemExit(
        f"RIG_WEB_POWER_ENABLED: expected 1 or 0, got {POWER_ENABLED!r}")

# The web terminal hands out a shell as the service user, which on the rig
# holds NOPASSWD sudo (power tab, turbostat) — effectively root for anyone in
# the LAN. Deployments that do not trust their LAN switch it off here,
# symmetrically to the power switch.
TERM_ENABLED = os.environ.get("RIG_WEB_TERM_ENABLED", "1")
if TERM_ENABLED not in ("1", "0"):
    raise SystemExit(
        f"RIG_WEB_TERM_ENABLED: expected 1 or 0, got {TERM_ENABLED!r}")

# Explicit reboot/shutdown commands. Empty = the defaults in power.py
# (sudo -n /sbin/reboot and sudo -n /sbin/shutdown -h now).
POWER_REBOOT_CMD = os.environ.get("RIG_WEB_POWER_REBOOT_CMD", "")
POWER_SHUTDOWN_CMD = os.environ.get("RIG_WEB_POWER_SHUTDOWN_CMD", "")

# -- authorization (dangerous operations) --------------------------------------

# The emergency admin token (plan 2026-12-25): one shared credential for the
# login endpoint, compared with hmac.compare_digest. Empty (the default) —
# no admin credential. Together with the presence of <DATA_DIR>/auth.json it
# decides whether authorization is enabled at all: neither set -> the app
# behaves exactly as before (backward compatibility, dev/fake untouched).
AUTH_ADMIN_TOKEN = os.environ.get("RIG_WEB_AUTH_ADMIN_TOKEN", "")
# Days the session cookie stays valid (Max-Age). >= 1; a 0-day cookie would
# log every client out at the next request.
AUTH_SESSION_DAYS = _env_int_min("RIG_WEB_AUTH_SESSION_DAYS", 30, 1)

# -- TLS (own CA, generated on the rig by deploy.sh) ----------------------------

# Paths to the leaf certificate and its key. Both set -> the app serves https
# on PORT; neither set -> plain http (dev, fake, old deploys). Exactly one
# set is a misconfiguration: fail at import with the variable named, instead
# of a cryptic uvicorn socket error later in a systemd restart loop.
TLS_CERT = os.environ.get("RIG_WEB_TLS_CERT", "")
TLS_KEY = os.environ.get("RIG_WEB_TLS_KEY", "")
if bool(TLS_CERT) != bool(TLS_KEY):
    _tls_set, _tls_missing = (
        ("RIG_WEB_TLS_CERT", "RIG_WEB_TLS_KEY") if TLS_CERT
        else ("RIG_WEB_TLS_KEY", "RIG_WEB_TLS_CERT"))
    raise SystemExit(
        f"{_tls_missing} is required together with {_tls_set} — TLS needs "
        "both the certificate and the key (set both or neither)")
TLS_ENABLED = bool(TLS_CERT)

# -- relay tunnel (public hub, plan 2026-12-27) --------------------------------

# The rig-side relay (server/relay.py): one outgoing WebSocket to the public
# hub — wss:// verified against RIG_WEB_RELAY_CA (the hub's own CA, D1), or
# ws:// to a loopback host only (development, D11). All four empty (the
# default) -> the relay is fully off and the app behaves exactly as before
# (D10, backward compatibility). Any one set without the rest is a
# misconfiguration: fail at import with the variable named, like the TLS
# pair above.
RELAY_URL = os.environ.get("RIG_WEB_RELAY_URL", "")
RELAY_TUNNEL_TOKEN = os.environ.get("RIG_WEB_RELAY_TUNNEL_TOKEN", "")
RELAY_KIOSK_TOKEN = os.environ.get("RIG_WEB_RELAY_KIOSK_TOKEN", "")
RELAY_CA = os.environ.get("RIG_WEB_RELAY_CA", "")


def _relay_is_loopback(host: str) -> bool:
    """Is a relay URL host the local machine? The ws:// allowance (D11):
    localhost and the loopback addresses; anything else needs wss://."""
    try:
        return ipaddress.ip_address(host).is_loopback
    except ValueError:
        return host == "localhost" or host.endswith(".localhost")


if RELAY_CA and not RELAY_URL:
    raise SystemExit(
        "RIG_WEB_RELAY_CA is meaningless without RIG_WEB_RELAY_URL — the CA "
        "verifies the hub certificate of the tunnel target (set the URL or "
        "drop the CA)")
if RELAY_URL or RELAY_TUNNEL_TOKEN or RELAY_KIOSK_TOKEN:
    # the URL and the two tokens are one credential set (the tunnel leg and
    # the kiosk leg of the same relay): the error names everything missing
    _relay_missing = [name for name, value in (
        ("RIG_WEB_RELAY_URL", RELAY_URL),
        ("RIG_WEB_RELAY_TUNNEL_TOKEN", RELAY_TUNNEL_TOKEN),
        ("RIG_WEB_RELAY_KIOSK_TOKEN", RELAY_KIOSK_TOKEN),
    ) if not value]
    if _relay_missing:
        raise SystemExit(
            "the relay tunnel needs RIG_WEB_RELAY_URL together with both "
            "tokens — missing: " + ", ".join(_relay_missing) +
            " (set all or none)")
if RELAY_URL:
    _relay_parts = urlsplit(RELAY_URL)
    _relay_scheme = _relay_parts.scheme.lower()
    _relay_host = _relay_parts.hostname or ""
    if _relay_scheme not in ("ws", "wss"):
        raise SystemExit(
            f"RIG_WEB_RELAY_URL: expected a ws:// or wss:// URL, got "
            f"{RELAY_URL!r}")
    if not _relay_host:
        raise SystemExit(
            f"RIG_WEB_RELAY_URL: expected a host, got {RELAY_URL!r}")
    if _relay_scheme == "wss" and not RELAY_CA:
        # a wss:// without the hub CA would silently fall back to the system
        # trust — the opposite of the own-CA rule (D1/D11)
        raise SystemExit(
            "RIG_WEB_RELAY_CA is required for a wss:// RIG_WEB_RELAY_URL — "
            "the hub certificate is verified against the hub CA, never "
            "against the system trust")
    if _relay_scheme == "ws" and not _relay_is_loopback(_relay_host):
        raise SystemExit(
            f"RIG_WEB_RELAY_URL: ws:// is allowed only for loopback hosts "
            f"(development), got {_relay_host!r} — use wss:// with "
            f"RIG_WEB_RELAY_CA for anything else")

# Where the built frontend lives (served statically if present).
WEB_DIST = REPO_ROOT / "web" / "dist"

# -- kiosk self-update releases ------------------------------------------------
# Directory on the rig holding the newest kiosk APK plus its manifest
# (kiosk-release.json: {"versionCode": N, "versionName": "x.y"}). The tablet
# pulls updates from here (user decision 2026-12-20): the app downloads the
# APK to /sdcard and a root boot script installs it silently — the app
# itself never uses "su". Deploy steps copy the built APK and a rendered
# manifest into this directory; nothing in the repo is personal.
KIOSK_RELEASE_DIR = Path(os.environ.get("RIG_WEB_KIOSK_RELEASE_DIR")
                         or (DATA_DIR / "kiosk-release"))
KIOSK_APK_NAME = "kiosk-release.apk"
KIOSK_MANIFEST_NAME = "kiosk-release.json"


def fake_flag() -> bool:
    return FAKE


# -- settings overlay (the settings section persistence) ---------------------

# DATA_DIR/settings.json: the saved values of the section, applied at import
# — BEFORE any other module reads config, because the restart keys are
# captured at import time (events.py's ring, strata_ctl's TTLs, the usage
# retention, the session caps). Priority: saved > env > code default; a
# valid entry lands here via setattr, an invalid or locked one is skipped
# with a warning naming the variable and the reason — a typo in the file
# must never keep the service from starting. The write side (PUT
# /api/settings) lives in server/settings_api.py; the validation rules are
# shared (validate_setting above).


def settings_overlay_path() -> Path:
    """The settings file in DATA_DIR (rsync-excluded: it survives every
    deploy, like the usage journal)."""
    return DATA_DIR / "settings.json"


def load_settings_overlay() -> None:
    """Apply DATA_DIR/settings.json onto the attributes above (idempotent).

    Runs at import; the QA suite re-runs it to exercise the overlay path.
    Every entry goes through validate_setting — the same rules PUT
    /api/settings enforces — and only editable keys are applied; locked and
    invalid ones are warned about by name and skipped (env/default stays in
    effect), so a broken file degrades to the environment, never to a
    failed start. The TICK_SEC/HISTORY_SEC pair gets the ring-size guard
    BEFORE either key lands (a pathological pair would size a huge ring or
    leave HISTORY_POINTS stale), and HISTORY_POINTS is recomputed when the
    pair changes — events.py captures it at import for the deque maxlen."""
    path = settings_overlay_path()
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError:
        return  # the common case: nothing saved yet
    except (OSError, ValueError) as exc:
        _price_log.warning("settings overlay %s unreadable (%s) — "
                           "starting without it", path, exc)
        return
    if not isinstance(raw, dict):
        _price_log.warning("settings overlay %s: expected a JSON object — "
                           "starting without it", path)
        return
    # The ring-size pair guard: TICK_SEC and HISTORY_SEC decide the history
    # ring, so the effective pair (overlay value where valid, else the
    # current attribute) is checked with the very rule the import and PUT
    # enforce — before either key lands. A failing pair skips BOTH keys:
    # neither lands, the attributes keep the env/default values and
    # HISTORY_POINTS stays consistent with them.
    pair_skipped = False
    if "RIG_WEB_TICK_SEC" in raw or "RIG_WEB_HISTORY_SEC" in raw:
        tick = TICK_SEC
        history = HISTORY_SEC
        for key in ("RIG_WEB_TICK_SEC", "RIG_WEB_HISTORY_SEC"):
            if key in raw:
                coerced, error = validate_setting(key, raw[key])
                if error is None:
                    if key == "RIG_WEB_TICK_SEC":
                        tick = coerced
                    else:
                        history = coerced
        points_error = history_points_error(history / tick)
        if points_error:
            pair_skipped = True
            _price_log.warning(
                "settings overlay: skipping RIG_WEB_TICK_SEC and "
                "RIG_WEB_HISTORY_SEC — %s", points_error)
    engine_changed = False
    pair_applied = False
    applied = 0
    for key in sorted(raw):
        value = raw[key]
        if pair_skipped and key in ("RIG_WEB_TICK_SEC", "RIG_WEB_HISTORY_SEC"):
            # warned above: the pair is rejected together, neither lands
            continue
        rule = _SETTINGS_RULES.get(key)
        if rule is None:
            if key in _SETTINGS_LOCKED:
                _price_log.warning("settings overlay: skipping %s — locked "
                                   "(deployment-level setting)", key)
            else:
                _price_log.warning("settings overlay: skipping %s — unknown "
                                   "setting", key)
            continue
        coerced, error = validate_setting(key, value)
        if error:
            _price_log.warning("settings overlay: skipping %s — %s",
                               key, error)
            continue
        attr = rule[0]
        # the overlay lands on this module itself; the engine pair also
        # re-freezes the derived URL constants below
        globals()[attr] = coerced
        applied += 1
        if attr in ("ENGINE_HOST", "ENGINE_PORT"):
            engine_changed = True
        if attr in ("TICK_SEC", "HISTORY_SEC"):
            pair_applied = True
    if engine_changed:
        refresh_derived()
    if pair_applied:
        # the ring size follows the applied pair — the same formula the
        # import uses — so events.py's import-time read sizes the deque for
        # the new tick instead of keeping the pre-overlay one
        points = HISTORY_SEC / TICK_SEC
        globals()["_HISTORY_POINTS"] = points
        globals()["HISTORY_POINTS"] = max(1, int(points))
    if applied:
        _price_log.info("settings overlay: applied %d value(s) from %s",
                        applied, path)


load_settings_overlay()
