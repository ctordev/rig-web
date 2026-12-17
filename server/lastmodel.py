"""Журнал «последней модели» для автозапуска при старте демона.

Один маленький JSON-файл ``<DATA_DIR>/last_model.json`` вида
``{"model": "<id>", "running": true|false}``.  DATA_DIR rsync при деплое не
трогает и перезагрузка рига его не стирает — ровно то, что нужно автозапуску:

- start/stop модели пишут сюда (strata.py), поэтому «модель, запущенная
  последней до выключения сервера» — это состояние журнала на момент
  выключения;
- при старте демона (lifespan -> strata.start_resume_thread) журнал
  сверяется с движком: модель, уже стоящая на порту, принимается в журнал и
  НЕ запускается повторно; запомненная running-модель (ре)запускается;
  остановленная — нет.

Запись атомарная (tmp + os.replace + fsync каталога) под замком: поток
автозапуска и start/stop-запросы пишут в файл параллельно.
"""
import json
import threading

import config
from collectors._util import atomic_write

_LOCK = threading.Lock()


def path():
    """Файл журнала в DATA_DIR (переживает деплой и перезагрузку)."""
    return config.DATA_DIR / "last_model.json"


def read():
    """``{"model": str, "running": bool}`` либо None (журнала нет или мусор)."""
    try:
        data = json.loads(path().read_text())
    except (OSError, json.JSONDecodeError):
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
            # Mode, deliberately not tightened to mkstemp's private 0600:
            # an existing journal keeps its own mode (a deploy or a hand
            # chmod may have set it); a fresh file gets 0o644 — what the
            # old open() under the usual umask produced.
            try:
                mode = target.stat().st_mode & 0o7777
            except OSError:
                mode = 0o644
            # tmp + replace + directory fsync in the shared helper (K7):
            # without the directory fsync the rename is not durable, and a
            # power cut can leave the journal empty or torn after a reboot
            atomic_write(target, payload, mode=mode)
        except OSError:
            # Журнал вспомогательный: полный диск или чужой каталог не должны
            # ронять start/stop — автозапуск просто пойдёт по пустому журналу.
            pass


def mark_started(model_id):
    """Start принят: эта модель — кандидат на автозапуск после перезагрузки."""
    _write(model_id, True)


def mark_stopped(model_id):
    """Stop прошёл: после перезагрузки ничего запускать не надо."""
    _write(model_id, False)
