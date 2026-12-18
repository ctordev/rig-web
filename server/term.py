"""WebSocket terminal: a registry of interactive shells, bridged to /ws/term.

The backend already runs on the rig, so the "server console" is a local
interactive login shell in a pty — the same shell an SSH login to this box
would give, without sshd key setup or secrets. The UI is a trusted-LAN tool
(no auth anywhere in the app); destructive power actions are confirmed twice
in the UI (see POST /api/power in app.py).

A terminal is a SESSION on the server, not a websocket: every window/tab of
the UI attaches to the sessions listed by GET /api/term/sessions (POST
creates one, POST /api/term/<id>/kill ends it, /restart kills and creates a
replacement — the button for a hung process). Attaching or detaching never
starts or kills a shell: a window may close, reload or step away for hours
and reconnect to the same session (late clients replay the output ring —
the recent screen — before the live edge). A session ends only when its
shell exits, when it is killed through the API, or with the process itself.

Protocol on the socket:
  query parameter  sid=<id>   attach to session <id>; omitted = create one
  binary frames  client -> server: raw stdin bytes for the pty
  text frames    client -> server: JSON control, {"type": "resize", cols, rows}
  binary frames  server -> client: pty output
  text frames    server -> client: {"type": "exit"} when the shell quits,
                 {"type": "error", error} when a session cannot be used

With several clients attached to one session, output fans out to all of
them and stdin from any of them goes to the same pty (with several windows
the LAST resize wins — there is one pty).

This module is the facade app.py and the tests import: the implementation
lives in term_client.py (the per-client output window and the frame
bridge), term_session.py (the pty session and its threads) and
term_registry.py (the registry API). run_session stays here because it
resolves create_session through this module's namespace — the WS path and
the REST path stay interchangeable.
"""
import asyncio
import json
import logging

from fastapi import WebSocket
from fastapi.concurrency import run_in_threadpool

from term_client import _bridge
from term_registry import (close_all, create_session, get_session, kill_session,
                           list_sessions, restart_session)
from term_session import (TermClientLimitError, TermError, TermLimitError,
                          TermNotFound, TermSession, _SESSIONS, _session_lock)

_log = logging.getLogger("rig-web.term")


async def run_session(ws: WebSocket, sid: int | None) -> None:
    """Accept one websocket and bridge it to the session registry.

    `sid` omitted creates a session (the first tab of a fresh UI); an id
    attaches to it (and replays its ring); an id that is gone gets an error
    frame instead of a silently closed socket. Detaching never ends the
    session: only the shell exiting, a kill/restart call or the process
    itself does.
    """
    try:
        await ws.accept()
        if sid is None:
            session = None
        else:
            session = get_session(sid)
            if session is None:
                _log.warning("term: ws attach to dead session %s", sid)
                await ws.send_text(json.dumps(
                    {"type": "error", "error":
                        f"session {sid} does not exist or has already ended"}))
                await ws.close()
                return
        if session is None:
            # pty.fork + shell resolution + session threads are blocking work
            # (the REST path already runs them in a threadpool): keep them
            # off the event loop here too
            loop = asyncio.get_running_loop()
            new_sid = await run_in_threadpool(create_session, loop)
            session = get_session(new_sid)
            if session is None:
                raise TermError(
                    f"session {new_sid} vanished right after creation")
    except TermLimitError as exc:
        _log.warning("term: session limit reached: %s", exc)
        try:
            await ws.send_text(json.dumps(
                {"type": "error", "code": 429, "error": str(exc)}))
        except Exception:
            pass
        try:
            await ws.close(code=1013)
        except Exception:
            pass
        return
    except TermError as exc:
        # pty/fork/exec could not be set up: the client gets the reason in
        # the terminal instead of a silently closed socket
        _log.error("term: cannot start a session: %s", exc)
        try:
            await ws.send_text(json.dumps({"type": "error", "error": str(exc)}))
        except Exception:
            pass
        try:
            await ws.close()
        except Exception:
            pass
        return
    except Exception as exc:
        # no assert / bare traceback escapes: any unexpected setup failure
        # becomes an error frame instead
        _log.exception("term: unexpected session setup failure")
        try:
            await ws.send_text(json.dumps(
                {"type": "error", "error": f"cannot open session: {exc}"}))
        except Exception:
            pass
        try:
            await ws.close()
        except Exception:
            pass
        return
    try:
        client = session.attach(ws)
    except TermClientLimitError as exc:
        # per-session window limit: refuse before the bridge — the socket
        # gets an error frame and code 1013 (retry later), same as on the
        # session limit; no _Client was created (see TermSession.attach)
        _log.warning("term: client limit reached (sid %s): %s", sid, exc)
        try:
            await ws.send_text(json.dumps(
                {"type": "error", "code": 429, "error": str(exc)}))
        except Exception:
            pass
        try:
            await ws.close(code=1013)
        except Exception:
            pass
        return
    try:
        await _bridge(ws, session, client)
    finally:
        # detach only: the session and the shell survive this window
        session.detach(client)
