"""Strata auto-start: the last model resumed at daemon boot (G3).

The resume plane of the strata module: one pass at daemon start compares
the lastmodel journal with the engine's state and starts the remembered
model when the port is free. The control plane it falls back on lives in
strata_ctl, the model list in strata_scan; strata.py is the facade.

Facade lookups: _resume_engine/resume_once/start_resume_thread resolve the
engine poll, start_model and the wait constants through the strata facade
at call time — the QA suite patches those on the facade (the same
discipline the `import strata` notes in strata_ctl explain).
"""
import logging
import time

import config
import lastmodel

# Журнал автозапуска (rig-web namespace): итог одного прохода при старте
# демона — строка в journalctl, по которой видно, что произошло на риге.
_log = logging.getLogger("rig-web.strata")

# ------------------------------------------------------------------ автозапуск
# Старт демона (загрузка рига, деплой, падение): движок либо уже отдаёт
# модель (стартеры запускают его через setsid/nohup, он переживает рестарты
# rig-web), либо порт пуст.  Журнал lastmodel говорит, что работало на
# момент выключения; решение никогда не запускает ничего в живую модель:
#
# - на порту уже есть модель (своя или чужая) — не запускаем, а принимаем
#   её в журнал: именно она будет запущена при следующей перезагрузке;
# - журнала нет или модель остановлена — ничего не запускаем;
# - журнал говорит «running» — запускаем эту модель стартером.
#
# Известная граница: деплой во время загрузки модели может запустить
# стартер дважды — защитные флаги загрузки живут в памяти демона и умирают
# вместе с ним.  Деплой во время загрузки так же запрещён, как и любой
# параллельный start: не делать.

# Бюджет на то, пока движок станет читаемым (достоверный up/down).  На риге
# движок стартует только по стартеру, поэтому обычный холодный старт — это
# мгновенный «известный down», и бюджет не тратится; он нужен для редких
# таймаутов/перезапуска движка в момент старта демона.
_RESUME_WAIT_SEC = 60.0
_RESUME_POLL_SEC = 2.0


def _resume_engine():
    """Опрос движка до первого читаемого ответа или до дедлайна."""
    # the strata facade: the QA suite patches the constants and the poll on
    # it, and the watcher must see the patches (see the module docstring)
    import strata

    deadline = time.monotonic() + strata._RESUME_WAIT_SEC
    while True:
        eng = strata._engine_state_fresh()
        if eng.get("known") or time.monotonic() >= deadline:
            return eng
        time.sleep(strata._RESUME_POLL_SEC)


def resume_once():
    """Один проход автозапуска при старте демона.  Возвращает строку-итог
    для журнала (journalctl); ничего не бросает."""
    # the strata facade: the QA suite patches strata.start_model on it
    import strata

    eng = _resume_engine()
    if not eng.get("known"):
        return "движок не читается, автозапуск пропущен"
    current = (eng.get("model_id") or "") if eng.get("up") else ""
    if current:
        # Модель уже на порту: не запускаем в неё ничего, но принимаем в
        # журнал — при следующей перезагрузке запускаться будет именно она.
        lastmodel.mark_started(current)
        return (f"на порту уже {current}: автозапуск пропущен, "
                f"модель сохранена для перезагрузки")
    state = lastmodel.read()
    if not state or not state["running"]:
        return "автозапускать нечего"
    result = strata.start_model(state["model"])
    if result.get("ok"):
        return f"автозапуск модели {state['model']}"
    return (f"автозапуск {state['model']} не удался: "
            f"{result.get('error') or result}")


def _resume_worker():
    try:
        outcome = resume_once()
    except Exception:
        _log.exception("автозапуск модели упал")
        return
    _log.info("автозапуск: %s", outcome)


def start_resume_thread():
    """Фоновый автозапуск при старте демона (вызывается из lifespan).

    В fake-режиме нет ни настоящего движка, ни настоящих стартеров: поток не
    создаётся, журнал не пишется.
    """
    if config.FAKE:
        return
    # the strata facade: strata.threading is what the tests replace (see the
    # module docstring)
    import strata

    strata.threading.Thread(target=_resume_worker, daemon=True,
                            name="rig-web-resume").start()
