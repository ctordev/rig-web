"""Journal of the "last model" for the auto-start at daemon boot.

One small JSON file ``<DATA_DIR>/last_model.json`` shaped
``{"model": "<id>", "running": true|false}``. DATA_DIR is untouched by the
deploy rsync and survives a rig reboot — exactly what the auto-start needs:

- model start/stop write here (strata.py), so "the model started last
  before the server went down" is the journal's state at shutdown time;
- at daemon start (lifespan -> strata.start_resume_thread) the journal is
  checked against the engine: a model already on the port is accepted into
  the journal and NOT started again; a remembered running model is
  (re)started; a stopped one is not.

Writes are atomic (tmp + os.replace + directory fsync) under a lock: the
auto-start thread and the start/stop requests write the file in parallel.
"""
import json
import threading

import config
from collectors._util import atomic_write

_LOCK = threading.Lock()


def path():
    """The journal file in DATA_DIR (survives deploys and reboots)."""
    return config.DATA_DIR / "last_model.json"


def read():
    """``{"model": str, "running": bool}`` or None (no journal or garbage)."""
    try:
        data = json.loads(path().read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, ValueError):
        # no journal, unreadable file or a torn/invalid-UTF-8 write: the
        # auto-start simply proceeds on an empty journal
        return None
    if not isinstance(data, dict):
        return None
    model = data.get("model")
    if not isinstance(model, str) or not model:
        return None
    return {"model": model, "running": data.get("running") is True}


def _write(model_id, running):
    if not model_id:
        return
    payload = json.dumps({"model": model_id, "running": running})
    with _LOCK:
        try:
            target = path()
            target.parent.mkdir(parents=True, exist_ok=True)
            # Mode, deliberately not tightened to mkstemp's private 0600: an
            # existing journal keeps its own mode (a deploy or a hand chmod
            # may have set it); a fresh file gets 0o644.
            try:
                mode = target.stat().st_mode & 0o7777
            except OSError:
                mode = 0o644
            # tmp + replace + directory fsync in the shared helper: without
            # the directory fsync the rename is not durable, and a power cut
            # can leave the journal empty or torn after a reboot
            atomic_write(target, payload, mode=mode)
        except OSError:
            # the journal is auxiliary: a full disk or a foreign directory
            # must not break start/stop — the auto-start simply proceeds on
            # an empty journal.
            pass


def mark_started(model_id):
    """Start accepted: this model is the auto-start candidate after a reboot."""
    _write(model_id, True)


def mark_stopped(model_id):
    """Stop done: nothing has to be started after a reboot."""
    _write(model_id, False)
