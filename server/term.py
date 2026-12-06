"""WebSocket terminal: an interactive shell under a pty, bridged to /ws/term.

The backend already runs on the rig, so the "server console" is a local
interactive login shell in a pty — the same shell an SSH login to this box
would give, without sshd key setup or secrets. The UI is a trusted-LAN tool
(no auth anywhere in the app); destructive power actions are confirmed twice
in the UI (see POST /api/power in app.py).

Protocol on the socket:
  binary frames  client -> server: raw stdin bytes for the pty
  text frames    client -> server: JSON control, {"type": "resize", cols, rows}
  binary frames  server -> client: pty output
  text frames    server -> client: {"type": "exit"} when the shell quits
The session ends when the socket closes or the shell exits.
"""
import asyncio
import fcntl
import json
import os
import pty
import select
import signal
import struct
import termios
import threading

from fastapi import WebSocket

# hard cap so a leaky client cannot exhaust fds/processes
MAX_SESSIONS = 4
_sessions = 0
_sessions_lock = threading.Lock()


def _acquire() -> bool:
    global _sessions
    with _sessions_lock:
        if _sessions >= MAX_SESSIONS:
            return False
        _sessions += 1
        return True


def _release() -> None:
    global _sessions
    with _sessions_lock:
        _sessions -= 1


class TermSession:
    """One pty + shell process, with a reader thread pumping output."""

    def __init__(self, ws: WebSocket, loop):
        self.ws = ws
        self.loop = loop
        self.closed = False
        self.pid, self.fd = pty.fork()
        if self.pid == 0:
            # child: become the session leader on the pty slave and exec an
            # interactive shell; TERM tells xterm-family apps the palette
            shell = os.environ.get("SHELL") or "/bin/bash"
            env = dict(os.environ)
            env["TERM"] = "xterm-256color"
            env["COLORTERM"] = "truecolor"
            try:
                os.chdir(os.path.expanduser("~"))
                os.execvpe(shell, [shell, "-i"], env)
            except Exception:
                os._exit(127)
        self._reader = threading.Thread(target=self._read_pty, daemon=True)
        self._reader.start()

    def _read_pty(self) -> None:
        """select-based read loop; every chunk is handed to the event loop.

        select (not a blocking read) so close() from another thread wakes the
        loop within 0.5 s instead of hanging on a closed fd.
        """
        while not self.closed:
            try:
                r, _, _ = select.select([self.fd], [], [], 0.5)
                if not r:
                    continue
                data = os.read(self.fd, 65536)
            except OSError:
                data = None  # EIO: child exited, master drained
            if data is None:
                break
            if not data:
                break
            self.loop.call_soon_threadsafe(self._dispatch, data)
        self.loop.call_soon_threadsafe(self._shell_gone)

    def _dispatch(self, data: bytes) -> None:
        asyncio.create_task(self._send(data))

    async def _send(self, data: bytes) -> None:
        try:
            await self.ws.send_bytes(data)
        except Exception:
            self.close()

    def _shell_gone(self) -> None:
        if self.closed:
            return
        asyncio.create_task(self._close_ws())

    async def _close_ws(self) -> None:
        try:
            await self.ws.send_text(json.dumps({"type": "exit"}))
        except Exception:
            pass
        self.close()
        try:
            await self.ws.close()
        except Exception:
            pass

    def write(self, data: bytes) -> None:
        try:
            os.write(self.fd, data)
        except OSError:
            self.close()

    def resize(self, cols, rows) -> None:
        cols = max(2, min(int(cols or 80), 1000))
        rows = max(2, min(int(rows or 24), 1000))
        try:
            fcntl.ioctl(self.fd, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, 0, 0))
        except OSError:
            pass

    def close(self) -> None:
        if self.closed:
            return
        self.closed = True
        try:
            os.close(self.fd)
        except OSError:
            pass
        try:
            os.kill(self.pid, signal.SIGHUP)
        except OSError:
            pass
        try:
            os.waitpid(self.pid, os.WNOHANG)
        except ChildProcessError:
            pass
        _release()


async def run_session(ws: WebSocket) -> None:
    """Accept one websocket and bridge it to a pty until either side quits."""
    if not _acquire():
        await ws.accept()
        await ws.send_text(json.dumps({"type": "error", "error": f"too many sessions (max {MAX_SESSIONS})"}))
        await ws.close(code=1013)
        _release()
        return
    session: TermSession | None = None
    try:
        await ws.accept()
        session = TermSession(ws, asyncio.get_running_loop())
        while True:
            msg = await ws.receive()
            if msg["type"] == "websocket.disconnect":
                break
            data = msg.get("bytes")
            if data:
                session.write(data)
                continue
            text = msg.get("text")
            if text:
                try:
                    ctl = json.loads(text)
                except ValueError:
                    continue
                if ctl.get("type") == "resize":
                    session.resize(ctl.get("cols"), ctl.get("rows"))
    except Exception:
        pass
    finally:
        if session:
            session.close()
        else:
            _release()