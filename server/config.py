"""Configuration from environment variables (see TASK.md, "Переменные окружения")."""
import os
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent

HOST = os.environ.get("RIG_WEB_HOST", "0.0.0.0")
PORT = int(os.environ.get("RIG_WEB_PORT", "8090"))
STRATA_DIR = Path(os.environ.get("RIG_WEB_STRATA_DIR", "/home/ashirin/Strata/terminal"))
MONITOR = os.environ.get("RIG_WEB_MONITOR", "/home/ashirin/Strata/monitor.sh")
FAKE = os.environ.get("RIG_WEB_FAKE", "") == "1"

# Comma-separated CIDRs allowed to reach the app (plus loopback always).
# The rig-web UI has no auth, so by default it stays LAN-only.
ALLOWED_NETS = os.environ.get("RIG_WEB_ALLOWED_NET", "192.168.1.0/24")

# Strata production API (read-only polling, never start it from here).
STRATA_API = "http://127.0.0.1:8080/v1/models"

# Log file for a started model: /tmp/rig-web-<id>.log
LOG_DIR = Path("/tmp")

# Where the built frontend lives (served statically if present).
WEB_DIST = REPO_ROOT / "web" / "dist"


def fake_flag() -> bool:
    return FAKE
