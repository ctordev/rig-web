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

Запись атомарная (tmp + os.replace) под замком: поток автозапуска и
start/stop-запросы пишут в файл параллельно.
"""
import json
import os
import threading

import config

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
            tmp = target.with_suffix(".tmp")
            # flush+fsync до replace: без него os.replace публикует файл,
            # данные которого могут остаться только в кэше ядра — после
            # перезагрузки журнал перечитывается пустым или оборванным
            with open(tmp, "w", encoding="utf-8") as fh:
                fh.write(payload)
                fh.flush()
                os.fsync(fh.fileno())
            os.replace(tmp, target)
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
