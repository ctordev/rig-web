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


def _register_started(sid: int, session: TermSession) -> None:
    """Register a freshly started session or fail the API call.

    A shell can die between the fork and the registration (bad startup
    files, an immediate exit). Reporting success then would hand the client
    an id that is already dead — and, before _finish_session_reservation
    learned to skip closed sessions, a registry entry that never goes away.
    """
    registered = _finish_session_reservation(sid, session)
    exited = getattr(session, "_exited", None)
    if registered and (getattr(session, "closed", False)
                       or (exited is not None and exited.is_set())):
        # It died right after registration: close() removes the entry.
        registered = False
    if registered:
        return
    close = getattr(session, "close", None)
    if callable(close):
        try:
            close(json.dumps({"type": "exit"}))
        except Exception:  # noqa: BLE001 - the failure below is the answer
            pass
    raise TermError("session exited during startup")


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
        raise TermError(f"cannot create a pty session: {exc}") from exc
    _register_started(sid, session)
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

    The old session is removed from the registry and the replacement's slot
    is reserved in ONE critical section: two parallel restarts cannot create
    two replacements, and create cannot steal the reserved slot. The old
    shell is terminated after that, outside _session_lock.
    """
    with _session_lock:
        old = _SESSIONS.get(sid)
        if old is None or old.closed:
            raise TermNotFound(f"session {sid} not found")
        del _SESSIONS[sid]
        try:
            new_sid = _reserve_session_locked()
        except Exception:
            _SESSIONS[sid] = old  # rollback: the limit matters more, the old
            # session is still alive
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
        raise TermError(f"cannot create a pty session: {exc}") from exc
    _register_started(new_sid, session)
    _log.info("term: session %s restarted as %s (pid %s)",
              sid, new_sid, getattr(session, "pid", "?"))
    return new_sid


def close_all() -> None:
    """Close every session in the registry — teardown at server shutdown.

    rig-web.service has KillMode=process: systemd does not touch the cgroup
    on `systemctl restart`, and closing the pty master sends SIGHUP only to
    the foreground group — background jobs of a shell session would survive
    the restart. close_all() makes that impossible: for every session it
    runs the close() signals plus an immediate SIGKILL sweep of its jobs
    (the reaper with its grace period would never get there during a stop).

    Idempotent (a repeat call sees an empty/closed registry; close() itself
    unregisters the session) and does not fail on a single session's error.
    The /proc sweeps are blocking: the caller (lifespan teardown) must run
    this from a threadpool, not on the event loop."""
    with _session_lock:
        sessions = list(_SESSIONS.values())
    for session in sessions:
        try:
            session.close(json.dumps({"type": "exit"}))
            session._sweep_session_jobs()
        except Exception:
            _log.exception("term: close_all: session %s failed",
                           getattr(session, "sid", "?"))
