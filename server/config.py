"""Configuration from environment variables (see TASK.md, "Переменные окружения")."""
import os
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent


def _env_int(name: str, default: int) -> int:
    """int() over an env var, with a message that names the variable: a bare
    ValueError at import time sent systemd into a restart loop with a
    traceback nobody could act on. Fail-fast itself stays."""
    raw = os.environ.get(name, "")
    if not raw:
        return default
    try:
        return int(raw)
    except ValueError:
        raise SystemExit(f"{name}: expected an integer, got {raw!r}") from None


HOST = os.environ.get("RIG_WEB_HOST", "0.0.0.0")
PORT = _env_int("RIG_WEB_PORT", 8090)
STRATA_DIR = Path(os.environ.get("RIG_WEB_STRATA_DIR", "/home/ashirin/Strata/terminal"))
FAKE = os.environ.get("RIG_WEB_FAKE", "") == "1"

# Comma-separated CIDRs allowed to reach the app (plus loopback always).
# The rig-web UI has no auth, so by default it stays LAN-only.
ALLOWED_NETS = os.environ.get("RIG_WEB_ALLOWED_NET", "192.168.1.0/24")

# The engine's HTTP port: where rig-web polls the production engine and the
# port the engine's built-in web app (chat + the standard Monitor tab) is
# served on. One port per deployment — the starters share it; move it here
# (RIG_WEB_ENGINE_PORT) if that ever changes.
ENGINE_PORT = _env_int("RIG_WEB_ENGINE_PORT", 8080)

# Strata production API (read-only polling, never start it from here).
STRATA_API = f"http://127.0.0.1:{ENGINE_PORT}/v1/models"

# The engine's versioned telemetry endpoint (schema 1): the same snapshot
# monitor.sh wraps (monitor.sh prefers this endpoint itself). A direct GET
# replaces the ~0.16 s shell+python subprocess per sample.
STRATA_TELEMETRY = f"http://127.0.0.1:{ENGINE_PORT}/v1/telemetry"

# Full engine metrics: totals, kept finished requests, hardware — the usage
# ledger (collectors/usage.py) samples the request list from here.
STRATA_METRICS = f"http://127.0.0.1:{ENGINE_PORT}/metrics"

# Usage & cost journal (SQLite) + editable price settings. The rsync in
# deploy.sh excludes this directory, so the ledger survives every deploy.
DATA_DIR = Path(os.environ.get("RIG_WEB_DATA_DIR", REPO_ROOT / "data"))
USAGE_DB = DATA_DIR / "usage.db"

# Log file for a started model: /tmp/rig-web-<id>.log
LOG_DIR = Path("/tmp")

# Where the built frontend lives (served statically if present).
WEB_DIST = REPO_ROOT / "web" / "dist"


def fake_flag() -> bool:
    return FAKE
