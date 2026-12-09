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
import queue
import select
import signal
import struct
import termios
import threading
import time

from fastapi import WebSocket

# hard cap so a leaky client cannot exhaust fds/processes
MAX_SESSIONS = 4
_sessions = 0
_sessions_lock = threading.Lock()

# pty->WS queue cap: a chatty `cat` behind a slow client must not grow an
# unbounded set of send tasks/buffers; the OLDEST chunks drop so the client
# keeps seeing the fresh edge (same drop-oldest policy as /ws/log in app.py)
_OUT_QUEUE_MAX = 256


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
    """One pty + shell process, bridged to a WebSocket.

    Thread layout: the event loop owns the socket; a reader thread pumps
    pty output into a bounded queue; a writer thread drains stdin into the
    pty (os.write on a master BLOCKS once the slave stops reading and the
    kernel buffer fills — it must never run on the loop); a reaper thread
    waitpids the shell so a broken connection never leaves a zombie.
    """

    def __init__(self, ws: WebSocket, loop):
        self.ws = ws
        self.loop = loop
        self.closed = False
        self.pid, self.fd = pty.fork()
        if self.pid == 0:
            # child: become the session leader on the pty slave and exec an
            # interactive LOGIN shell (TASK.md: -l, so .profile/.bash_profile
            # are read — the same shell an ssh login gives); TERM tells
            # xterm-family apps the palette
            shell = os.environ.get("SHELL") or "/bin/bash"
            env = dict(os.environ)
            env["TERM"] = "xterm-256color"
            env["COLORTERM"] = "truecolor"
            try:
                os.chdir(os.path.expanduser("~"))
                os.execvpe(shell, [shell, "-l", "-i"], env)
            except Exception:
                os._exit(127)
        # one sender task drains _outq in order; the old per-chunk tasks
        # reordered under load and grew without bound
        self._outq: asyncio.Queue = asyncio.Queue(maxsize=_OUT_QUEUE_MAX)
        self._sender = loop.create_task(self._send_loop())
        # stdin side: a plain FIFO queue, unbounded on purpose — terminal
        # input is tiny, and dropping it would corrupt the user's commands
        self._wq: queue.Queue = queue.Queue()
        self._writer = threading.Thread(target=self._write_pty, daemon=True)
        self._reaper = threading.Thread(target=self._reap, daemon=True)
        self._reader = threading.Thread(target=self._read_pty, daemon=True)
        # the reader starts LAST: its epilogue joins the writer, and joining
        # a thread that has not been started raises — this way the writer is
        # already running when the reader can possibly reach the join
        self._writer.start()
        self._reaper.start()
        self._reader.start()

    # ------------------------------------------------------------ output way
    def _to_loop(self, fn, *args) -> None:
        """call_soon_threadsafe that tolerates a closed loop: the pty
        threads are daemons and can outlive the loop by a moment at
        shutdown — an unhandled RuntimeError there was traceback noise
        and nothing else (same tolerance as events.Hub._broadcast)."""
        try:
            self.loop.call_soon_threadsafe(fn, *args)
        except RuntimeError:
            pass

    def _read_pty(self) -> None:
        """select-based read loop; every chunk is handed to the event loop.

        select (not a blocking read) so close() from another thread wakes
        the loop within 0.5 s instead of hanging on a closed fd. This
        thread OWNS self.fd and is the only one closing it: closing from
        the event loop while the reader sits in select could hand the fd
        number to a freshly opened file and let select/read steal its bytes.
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
            self._to_loop(self._dispatch, data)
        # Wake the writer (it may sit in q.get) and let it finish BEFORE the
        # fd goes away: os.close() under an in-flight os.write on the same
        # fd can drop the write into a reused descriptor.
        self._wq.put(None)
        self._writer.join(timeout=2.0)
        try:
            os.close(self.fd)
        except OSError:
            pass
        self._to_loop(self._shell_gone)

    def _dispatch(self, data: bytes) -> None:
        if self.closed:
            return
        q = self._outq
        if q.full():
            # slow client: drop the oldest chunk, keep the fresh edge
            try:
                q.get_nowait()
            except asyncio.QueueEmpty:
                pass
        q.put_nowait(data)

    async def _send_loop(self) -> None:
        while True:
            data = await self._outq.get()
            try:
                await self.ws.send_bytes(data)
            except Exception:
                self.close()
                return

    # ------------------------------------------------------------- input way
    def _write_pty(self) -> None:
        """Drain stdin into the pty off the event loop.

        os.write on a pty master blocks once the slave stops reading
        (Ctrl-Z, a hung fullscreen app) and the kernel buffer fills; called
        from the receive loop it froze the WHOLE event loop — every SSE,
        WS and HTTP client hung with it. One writer thread plus a FIFO
        queue keeps the frame order; short writes (the pty buffer was
        nearly full) are retried until the whole chunk lands instead of
        being silently truncated.
        """
        while True:
            data = self._wq.get()
            if data is None:
                break
            if self.closed:
                continue  # session over: drain and discard
            try:
                view = memoryview(data)
                while view:
                    n = os.write(self.fd, view)
                    view = view[n:]
            except OSError:
                # EIO: the child is gone; teardown runs on the loop
                self._to_loop(self._shell_gone)
                break

    def write(self, data: bytes) -> None:
        """Queue stdin for the pty writer (non-blocking, order-preserving)."""
        if self.closed:
            return
        self._wq.put(data)

    def resize(self, cols, rows) -> None:
        if self.closed:
            return
        cols = max(2, min(int(cols or 80), 1000))
        rows = max(2, min(int(rows or 24), 1000))
        try:
            fcntl.ioctl(self.fd, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, 0, 0))
        except OSError:
            pass

    # -------------------------------------------------------------- teardown
    # close() gives the shell this long to react to SIGHUP before the reaper
    # escalates to SIGKILL: interactive bash defers SIGHUP while it drains
    # an input backlog, and a stopped process parks even a fatal signal
    # until SIGCONT — SIGKILL can be neither deferred nor ignored
    _KILL_GRACE_SEC = 2.0

    def _reap(self) -> None:
        """Collect the shell so a broken connection never leaves a zombie.

        close() used to SIGHUP and WNOHANG-reap immediately — the shell had
        not died yet, the reader thread was already gone, nobody ever
        waited, and a defunct shell piled up per broken connection. While
        the session lives, only poll; once closed, grant the SIGHUP a
        grace period and then SIGKILL what is left of the shell.
        SIGCHLD=SIG_IGN would auto-reap but also breaks .returncode for
        every subprocess.run in this process (stop_model et al), so a
        dedicated thread waits instead.
        """
        while not self.closed:
            try:
                pid, _ = os.waitpid(self.pid, os.WNOHANG)
            except ChildProcessError:
                return
            if pid == self.pid:
                return
            time.sleep(0.2)
        deadline = time.monotonic() + self._KILL_GRACE_SEC
        while time.monotonic() < deadline:
            try:
                pid, _ = os.waitpid(self.pid, os.WNOHANG)
            except ChildProcessError:
                return
            if pid == self.pid:
                return
            time.sleep(0.05)
        try:
            os.kill(self.pid, signal.SIGKILL)
        except OSError:
            pass  # already dead and maybe even reaped
        try:
            os.waitpid(self.pid, 0)
        except (ChildProcessError, OSError):
            pass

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

    def close(self) -> None:
        """Mark the session dead and kill the shell. Runs on the event loop.

        Deliberately only sets the flag, SIGHUPs and wakes the writer: the
        reader thread owns self.fd and closes it after joining the writer,
        and the reaper thread collects the corpse — a WNOHANG here used to
        miss the still-alive shell and leave it defunct.
        """
        if self.closed:
            return
        self.closed = True
        try:
            # SIGCONT first: a SIGTSTP-stopped shell (Ctrl-Z) keeps even a
            # fatal SIGHUP pending until it resumes — without the resume a
            # hung session survived close() and the reaper waited forever
            os.kill(self.pid, signal.SIGCONT)
            os.kill(self.pid, signal.SIGHUP)
        except OSError:
            pass
        self._wq.put(None)  # wake the writer if it waits on the queue
        self._sender.cancel()
        _release()


async def run_session(ws: WebSocket) -> None:
    """Accept one websocket and bridge it to a pty until either side quits."""
    if not _acquire():
        await ws.accept()
        await ws.send_text(json.dumps({"type": "error", "error": f"too many sessions (max {MAX_SESSIONS})"}))
        await ws.close(code=1013)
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
                # 42 / [] / null is valid JSON but not a control frame; it
                # used to AttributeError the whole session
                if not isinstance(ctl, dict):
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
