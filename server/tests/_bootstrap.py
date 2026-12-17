"""Safe environment for the QA suite.

The tests must never bind the developer's real ``data/`` directory or the
production Strata tree.  Import :func:`ensure_test_env` before importing any
``server`` module.  ``run_qa.py`` starts every test file in a fresh process;
running a file directly is safe too.
"""
from __future__ import annotations

import atexit
import os
import shutil
import socket
import tempfile
from pathlib import Path

SERVER_DIR = Path(__file__).resolve().parent.parent
TESTS_DIR = Path(__file__).resolve().parent

_ROOT: Path | None = None


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


def write_marker_stop(directory) -> Path:
    """Write the marker ``rig-stop.sh`` into ``directory``; return its path.

    The single source of the script text (F13(б)): ensure_test_env() and
    harness.TempStrata write exactly this file. The contract the marker
    scripts implement: the stop path only appends «stop:<args>» to
    markers/stops.log and never signals a real process.
    """
    stop = Path(directory) / "rig-stop.sh"
    stop.write_text(
        "#!/usr/bin/env bash\n"
        "set -eu\n"
        "here=\"$(cd \"$(dirname \"$0\")\" && pwd)\"\n"
        "mkdir -p \"$here/markers\"\n"
        "printf '%s\\n' \"stop:$*\" >> \"$here/markers/stops.log\"\n"
        "exit 0\n",
        encoding="utf-8")
    stop.chmod(0o755)
    return stop


def ensure_test_env() -> Path:
    """Point config imports at throwaway directories and fake mode.

    Existing ``RIG_WEB_*`` values are deliberately overwritten: a developer
    shell may point at the real journal or the real Strata tree.  Tests that
    need another mode patch it explicitly (usually in a child process).
    """
    global _ROOT
    if _ROOT is None:
        _ROOT = Path(tempfile.mkdtemp(prefix="rig-web-qa-env-"))
        atexit.register(shutil.rmtree, _ROOT, True)
    root = _ROOT
    strata = root / "empty-strata"
    strata.mkdir(exist_ok=True)
    # the test default for the stop path is the marker script, never the
    # native one: a test that forgets to patch config.STOP_SCRIPT must not
    # reach real process signalling on a machine with a live engine (the
    # rig's QA gate runs this suite while the production engine is up)
    write_marker_stop(strata)
    (strata / "markers").mkdir(exist_ok=True)
    data = root / "data"
    logs = root / "logs"
    data.mkdir(exist_ok=True)
    logs.mkdir(exist_ok=True)

    values = {
        "RIG_WEB_FAKE": "1",
        "RIG_WEB_HOST": "127.0.0.1",
        "RIG_WEB_PORT": str(free_port()),
        "RIG_WEB_DATA_DIR": str(data),
        "RIG_WEB_LOG_DIR": str(logs),
        "RIG_WEB_STRATA_DIR": str(strata),
        "RIG_WEB_STOP_SCRIPT": "rig-stop.sh",
        "RIG_WEB_ENGINE_HOST": "127.0.0.1",
        "RIG_WEB_ENGINE_PORT": str(free_port()),
        "RIG_WEB_GPU_BACKEND": "off",
        "RIG_WEB_TICK_SEC": "0.1",
        "RIG_WEB_HISTORY_SEC": "20",
        "RIG_WEB_MODELS_POLL_SEC": "0.2",
        "RIG_WEB_TERM_ENABLED": "1",
        "RIG_WEB_POWER_ENABLED": "0",
        "RIGWEB_COMFY_PROGRESS": str(root / "unused-comfy-progress.json"),
        "PYTHONDONTWRITEBYTECODE": "1",
    }
    os.environ.update(values)
    return root


# Make ``import app`` / ``import config`` resolve to server/, and make the
# test helpers importable regardless of how unittest was invoked.
for _path in (str(SERVER_DIR), str(TESTS_DIR)):
    if _path not in os.sys.path:
        os.sys.path.insert(0, _path)
