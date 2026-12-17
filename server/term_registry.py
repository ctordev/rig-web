"""The public session-registry API behind the terminal REST endpoints.

The session table, its lock and the reservation primitives live in
term_session.py (TermSession.close() unregisters under the same lock); this
module is the API app.py calls: create/get/list/kill/restart plus
close_all() for the server teardown.
"""
import json
import logging

from term_session import (TermError, TermNotFound, TermSession,
                          _SESSIONS, _session_lock,
                          _finish_session_reservation, _reserve_session_locked)

_log = logging.getLogger("rig-web.term")


def create_session(loop) -> int:
    """Fork a new shell session and register it; returns its id."""
    with _session_lock:
        sid = _reserve_session_locked()
    try:
        session = TermSession(sid, loop)
    except TermError:
        _finish_session_reservation(sid, None)
        raise
    except Exception as exc:
        _finish_session_reservation(sid, None)
        raise TermError(f"не удалось создать pty-сессию: {exc}") from exc
    _finish_session_reservation(sid, session)
    _log.info("term: session %s started (pid %s)", sid,
              getattr(session, "pid", "?"))
    return sid


def get_session(sid: int) -> TermSession | None:
    with _session_lock:
        session = _SESSIONS.get(sid)
    if session is None or session.closed:
        return None
    return session


def list_sessions() -> list[dict]:
    """The registry for the UI's tab strip: id + liveness of each session."""
    with _session_lock:
        return [{"id": sid, "alive": not s.closed} for sid, s in sorted(_SESSIONS.items())]


def kill_session(sid: int) -> bool:
    """End a session (the UI's close button): shells and job trees die with
    it; attached clients get the exit frame (queued ahead of their closes)
    and the registry drops it."""
    session = get_session(sid)
    if session is None:
        return False
    session.close(json.dumps({"type": "exit"}))
    return True


def restart_session(sid: int, loop) -> int:
    """Kill a session and start a replacement atomically.

    Старая сессия удаляется из реестра и слот резервируется под замену в
    одной критической секции: два параллельных restart не создадут две
    замены, а create не уведёт зарезервированный слот.  Старый shell
    завершается уже после этого, вне _session_lock.
    """
    with _session_lock:
        old = _SESSIONS.get(sid)
        if old is None or old.closed:
            raise TermNotFound(f"сессия {sid} не найдена")
        del _SESSIONS[sid]
        try:
            new_sid = _reserve_session_locked()
        except Exception:
            _SESSIONS[sid] = old  # откат: лимит важнее, старая ещё жива
            raise
    try:
        old.close(json.dumps({"type": "exit"}))
    except Exception:
        _finish_session_reservation(new_sid, None)
        raise
    try:
        session = TermSession(new_sid, loop)
    except TermError:
        _finish_session_reservation(new_sid, None)
        raise
    except Exception as exc:
        _finish_session_reservation(new_sid, None)
        raise TermError(f"не удалось создать pty-сессию: {exc}") from exc
    _finish_session_reservation(new_sid, session)
    _log.info("term: session %s restarted as %s (pid %s)",
              sid, new_sid, getattr(session, "pid", "?"))
    return new_sid


def close_all() -> None:
    """Закрыть все сессии реестра — teardown при остановке сервера.

    Инцидент: rig-web.service имеет KillMode=process — systemd при
    `systemctl restart` не трогает cgroup, а закрытие pty-master шлёт
    SIGHUP только foreground-группе.  Фоновые job'ы shell-сессии (`cmd &`)
    переживали рестарт rig-web, а reaper/sweep работают лишь пока сервер
    жив.  TASK.md обещает, что сессия умирает вместе с процессом сервера,
    — close_all() делает это обещание правдивым: для каждой сессии
    реестра — сигналы close() плюс немедленный SIGKILL-sweep её job'ов
    (рейперу с его грейс-периодом при остановке уже не дождаться).

    Идемпотентна (повторный вызов видит пустой/закрытый реестр; close()
    сам снимает сессию с учёта) и не падает на ошибке отдельной сессии.
    Проходы по /proc блокирующие: вызывающий (lifespan teardown) должен
    делать это из threadpool, а не на event loop."""
    with _session_lock:
        sessions = list(_SESSIONS.values())
    for session in sessions:
        try:
            session.close(json.dumps({"type": "exit"}))
            session._sweep_session_jobs()
        except Exception:
            _log.exception("term: close_all: session %s failed",
                           getattr(session, "sid", "?"))
