"""Configuration from environment variables."""
import logging
import math
import os
import re
from pathlib import Path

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
# after startup.
_HISTORY_POINTS = HISTORY_SEC / TICK_SEC
if not math.isfinite(_HISTORY_POINTS) or _HISTORY_POINTS > 1_000_000:
    raise SystemExit(
        "RIG_WEB_HISTORY_SEC/RIG_WEB_TICK_SEC: too many history points "
        f"({_HISTORY_POINTS!r})")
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
