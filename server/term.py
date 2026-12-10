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

Ownership rules (why the fd handling looks the way it does):
  * the reader thread owns the pty master (self.fd) and is the only thread
    that closes it;
  * the writer thread works on its own os.dup() and closes that dup itself,
    so an in-flight os.write can never land in a reused descriptor;
  * resize commands travel through the writer's queue — the event loop never
    touches the fd (the reader may already have closed it);
  * the reaper is the only thread that waitpids the shell and it marks
    self._exited under self._pid_lock before the pid can be handed out
    again, so close()'s signals can never reach a stranger's pid.
"""
import asyncio
import collections
import fcntl
import json
import logging
import os
import pty
import pwd
import queue
import select
import signal
import struct
import termios
import threading
import time

from fastapi import WebSocket

import config

_log = logging.getLogger("rig-web.term")

# pidfd_send_signal addresses one process by an fd pinned to it: unlike
# os.kill(pid) it cannot hit a pid that got reused between the reaper's
# waitpid and our signal (the rig forks constantly, so that window is real)
_pidfd_open = getattr(os, "pidfd_open", None)
_pidfd_send = getattr(signal, "pidfd_send_signal", None)

# The session registry: id -> live session. The UI lists it, attaches by id
# and creates/kills/restarts through the REST endpoints in app.py.
_SESSIONS: dict[int, "TermSession"] = {}
_session_seq = 0
_session_lock = threading.Lock()

# per-session output budget: a chatty `cat` behind a slow client must not
# grow an unbounded buffer. Volume is capped in BYTES (not just in chunks:
# 256 x 64 KiB was up to 16 MiB per client) and the OLDEST data drops so the
# client keeps seeing the fresh edge (same drop-oldest policy as /ws/log).
# The ring doubles as the late-attacher replay (the recent screen).
_OUT_MAX_BYTES = 2 * 1024 * 1024
_OUT_QUEUE_MAX = 1024     # secondary chunk cap, the byte budget binds first
_READ_CHUNK = 65536

# A silent-but-alive client is NEVER dropped (sessions are shared and their
# windows step away for hours); the nudge exists only so a half-open TCP
# surfaces as an error and detaches that client — the session and the shell
# live on for the next window. ASGI has no ping frame, so the nudge is an
# empty binary frame (a no-op for xterm); uvicorn's own ws ping (20 s / 20 s)
# normally reaps a dead peer first.
_WS_IDLE_TIMEOUT = 60.0

_DEFAULT_COLS, _DEFAULT_ROWS = 80, 24
_MIN_DIM, _MAX_DIM = 2, 1000


class TermError(RuntimeError):
    """The bridge could not be set up (reported to the client as an error)."""


class _Resize:
    """A window-size change queued for the writer thread (the fd owner)."""

    __slots__ = ("cols", "rows")

    def __init__(self, cols: int, rows: int) -> None:
        self.cols = cols
        self.rows = rows


_CLOSE = object()  # sender sentinel: drain the queue, then close the socket


class _Client:
    """One attached WebSocket: its own bounded output queue and sender task.

    A client that falls behind drops chunks (the live edge matters more than
    history — the same spirit as the ring's drop-oldest), and a client whose
    transport dies is detached by its sender failing, never by the session.

    Output AND control text (the exit frame) share ONE ordered queue, so a
    client is guaranteed to see every byte that reached it before its close:
    request_close() queues the farewell text and a sentinel, and the sender
    drains both before shutting the socket down.
    """

    def __init__(self, ws: WebSocket, loop):
        self.ws = ws
        self.loop = loop
        self.dropped = False
        self._outq: asyncio.Queue = asyncio.Queue(maxsize=_OUT_QUEUE_MAX)
        self._sender = loop.create_task(self._send_loop())

    def push(self, data: bytes | str) -> None:
        try:
            self._outq.put_nowait(data)
        except asyncio.QueueFull:
            if not self.dropped:
                self.dropped = True
                _log.warning("term: client behind, dropping output chunks")

    def request_close(self, text: str | None = None) -> None:
        """Orderly shutdown: `text` (if any) goes out ahead of the close."""
        try:
            if text is not None:
                self._outq.put_nowait(text)
            self._outq.put_nowait(_CLOSE)
        except asyncio.QueueFull:
            # the farewell would be dropped: tear the sender down NOW rather
            # than leave its task and the socket hanging
            if not self._sender.done():
                self._sender.cancel()
            try:
                asyncio.get_running_loop().create_task(self._close_ws())
            except RuntimeError:
                pass

    async def _send_loop(self) -> None:
        while True:
            item = await self._outq.get()
            if item is _CLOSE:
                break
            try:
                if isinstance(item, str):
                    await self.ws.send_text(item)
                else:
                    await self.ws.send_bytes(item)
            except Exception:
                break
        await self._close_ws()

    async def keepalive(self) -> bool:
        """Nudge the socket so a half-open TCP surfaces as an error.

        An empty binary frame is a no-op for xterm (and stays inside the
        existing protocol); a dead transport raises here.
        """
        try:
            await asyncio.wait_for(self.ws.send_bytes(b""), timeout=5.0)
            return True
        except Exception:
            return False

    def stop(self) -> None:
        """Force: drop the queue and close the socket now.

        Used when a client LEAVES (detach): there is no point draining its
        backlog to a socket that is going away. Orderly shutdowns (the exit
        frame) go through request_close().
        """
        if not self._sender.done():
            self._sender.cancel()
        try:
            asyncio.get_running_loop().create_task(self._close_ws())
        except RuntimeError:
            pass

    async def _close_ws(self) -> None:
        try:
            await self.ws.close()
        except Exception:
            pass


def _dim(value, default: int) -> int | None:
    """Coerce one resize dimension, clamping it to the sane range.

    Returns default for a missing value and None for garbage — a
    {"type":"resize","cols":"x"} frame used to raise ValueError inside
    run_session and silently kill the session.
    """
    if value is None:
        return default
    # bool is an int subclass; a JSON true is not a size
    if isinstance(value, bool) or not isinstance(value, (int, float, str)):
        return None
    try:
        size = int(value)
    except (TypeError, ValueError, OverflowError):
        return None
    return max(_MIN_DIM, min(size, _MAX_DIM))


def _account_shell() -> str:
    """The login shell of the user this process runs as ("" if unknown).

    The passwd database is the ground truth a service manager cannot
    provide: systemd units do not export $SHELL, so without this the web
    terminal would always fall through to the generic default."""
    try:
        return pwd.getpwuid(os.getuid()).pw_shell or ""
    except KeyError:
        return ""


class TermSession:
    """One pty + shell process, bridged to every attached client.

    Thread layout: the event loop owns the sockets; a reader thread pumps
    pty output into the ring and fans it out to the clients' queues; a writer
    thread drains stdin into the pty (os.write on a master BLOCKS once the
    slave stops reading and the kernel buffer fills — it must never run on
    the loop); a reaper thread waitpids the shell so a broken connection
    never leaves a zombie.
    """

    def __init__(self, sid: int, loop):
        self.sid = sid
        self.loop = loop
        self.closed = False
        self._close_lock = threading.Lock()
        # _exited: the shell has been collected, its pid may be reused
        self._exited = threading.Event()
        # _pid_lock serialises "look at the pid and signal it" against the
        # reaper: whoever holds it either signals while the pid is still
        # ours, or sees _exited and sends nothing
        self._pid_lock = threading.Lock()
        self._pidfd: int | None = None
        self._writer_done = threading.Event()
        self._overflow = False
        self._notified = False
        self._last_out = time.monotonic()
        # shared session: output lands in a ring (the recent screen for late
        # attachers) and fans out to every attached client
        self._ring: collections.deque = collections.deque()
        self._ring_bytes = 0
        self._clients: list = []

        # resolve and check the shell BEFORE forking: a missing/broken
        # $SHELL used to produce a session that died instantly with no
        # explanation on the client. A systemd unit does not export
        # $SHELL, so the chain continues with the account shell from the
        # passwd database, then /bin/sh.
        shell = ""
        for candidate in (os.environ.get("SHELL"), _account_shell(), "/bin/sh"):
            if candidate and os.access(candidate, os.X_OK):
                shell = candidate
                break
        if not shell:
            # nothing in the chain is executable: report the last resort
            shell = "/bin/sh"
        if not os.access(shell, os.X_OK):
            raise TermError(f"shell is not executable: {shell}")

        try:
            self.pid, self.fd = pty.fork()
        except OSError as exc:
            raise TermError(f"cannot allocate a pty: {exc}") from exc
        if self.pid == 0:
            # child: become the session leader on the pty slave and exec an
            # interactive LOGIN shell (TASK.md: -l, so .profile/.bash_profile
            # are read — the same shell an ssh login gives); TERM tells
            # xterm-family apps the palette
            env = dict(os.environ)
            env["TERM"] = "xterm-256color"
            env["COLORTERM"] = "truecolor"
            try:
                os.chdir(os.path.expanduser("~"))
                os.execvpe(shell, [shell, "-l", "-i"], env)
            except BaseException as exc:
                # the exec itself failed after the parent's check (a broken
                # interpreter line, a raced unlink): say so on the pty, the
                # client renders it, instead of a silent 127
                try:
                    os.write(2, f"[rig-web] cannot exec {shell}: {exc}\n".encode())
                except OSError:
                    pass
            os._exit(127)

        try:
            if _pidfd_open is not None and _pidfd_send is not None:
                self._pidfd = _pidfd_open(self.pid)
        except OSError:
            self._pidfd = None  # old kernel: the _exited/_pid_lock guard stays

        try:
            # stdin + resize FIFO: unbounded on purpose — terminal input is
            # tiny, and dropping it would corrupt the user's commands
            self._wq: queue.Queue = queue.Queue()
            self._writer = threading.Thread(target=self._write_pty, daemon=True)
            self._reaper = threading.Thread(target=self._reap, daemon=True)
            self._reader = threading.Thread(target=self._read_pty, daemon=True)
            # the reader starts LAST: its epilogue joins the writer, and
            # joining a thread that has not been started raises — this way
            # the writer is already running when the reader can reach it
            self._writer.start()
            self._reaper.start()
            self._reader.start()
        except Exception:
            # never leak a forked shell or the master fd on a bad startup
            self._abort_start()
            raise

    def _abort_start(self) -> None:
        """Tear down a session that failed before the bridge went live."""
        self.closed = True
        self._signal(signal.SIGKILL)
        wq = getattr(self, "_wq", None)
        if wq is not None:
            wq.put(None)
        for name in ("_writer", "_reaper"):
            thread = getattr(self, name, None)
            if thread is not None and thread.is_alive():
                thread.join(timeout=1.0)
        reader = getattr(self, "_reader", None)
        if reader is None or not reader.is_alive():
            # a live reader owns the master and closes it in its epilogue;
            # closing the number under it here would risk a double close
            try:
                os.close(self.fd)
            except OSError:
                pass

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
                data = os.read(self.fd, _READ_CHUNK)
            except BlockingIOError:
                # the writer put the shared file description in non-blocking
                # mode (see _write_pty); an empty select result is not an exit
                continue
            except OSError:
                data = None  # EIO: child exited, master drained
            if not data:
                break
            self._to_loop(self._dispatch, data)
        # Stop the writer and let it close its OWN dup before our master
        # number goes away: closing a descriptor under an in-flight
        # os.write() on the same number drops the write into a reused
        # descriptor. The writer exits on the None sentinel or within its
        # select timeout, so the join is bounded.
        self._wq.put(None)
        self._writer.join(timeout=3.0)
        if self._writer.is_alive():
            # join() cannot be interrupted, but the writer never blocks for
            # long: it only waits on the queue or on a select with 0.5 s. Its
            # own dup keeps the pty open for a moment longer — harmless, it
            # closes that dup itself and never touches our number.
            _log.warning("term: writer thread still busy at teardown (pid %s)", self.pid)
        try:
            os.close(self.fd)
        except OSError:
            pass
        self._to_loop(self._shell_gone)

    def _dispatch(self, data: bytes) -> None:
        """Runs on the loop: append to the ring, then fan out to clients.

        The ring is the late-attacher replay (the recent screen); its byte
        budget drops the OLDEST data — a chatty `cat` behind a slow window
        must not grow an unbounded buffer, and the fresh edge survives.
        """
        if self.closed:
            return
        self._last_out = time.monotonic()
        if len(data) >= _OUT_MAX_BYTES:
            # one read can never be this big today; keep the fresh tail anyway
            data = data[-_OUT_MAX_BYTES:]
        self._ring.append(data)
        self._ring_bytes += len(data)
        while self._ring_bytes > _OUT_MAX_BYTES and len(self._ring) > 1:
            old = self._ring.popleft()
            self._ring_bytes -= len(old)
            if not self._overflow:
                self._overflow = True  # once per session, not once per chunk
                _log.warning("term: output budget exceeded (pid %s), oldest data dropped",
                             self.pid)
        for client in list(self._clients):
            client.push(data)

    def attach(self, ws: WebSocket, loop) -> _Client:
        """Attach a websocket: it replays the ring, then follows the live edge.

        The replay is ONE push (the concatenated ring): a per-chunk replay
        could overflow the client's queue and log a false «behind» warning.
        """
        client = _Client(ws, loop)
        self._clients.append(client)
        if self._ring:
            client.push(b"".join(self._ring))
        return client

    def detach(self, client) -> None:
        """Forget a websocket; the session and the shell live on."""
        if client in self._clients:
            self._clients.remove(client)
        client.stop()

    # ------------------------------------------------------------- input way
    def _write_pty(self) -> None:
        """Drain stdin into the pty off the event loop.

        Works on its own dup() of the master and closes only that dup: the
        old code wrote on the number the reader also closed, so a write in
        flight during teardown could hit a freshly opened descriptor. The
        dup is non-blocking — os.write on a pty master blocks once the slave
        stops reading (Ctrl-Z, a hung fullscreen app) and the kernel buffer
        fills; the loop below waits for room in select and stays responsive
        to close() instead of parking forever (note: O_NONBLOCK lives on the
        shared file description, hence the reader tolerates BlockingIOError).
        """
        try:
            wfd = os.dup(self.fd)
        except OSError:
            _log.warning("term: cannot dup the pty master (pid %s)", self.pid)
            self._writer_done.set()
            return
        try:
            os.set_blocking(wfd, False)
        except OSError:
            pass
        try:
            while True:
                item = self._wq.get()
                if item is None:
                    break
                if self.closed:
                    continue  # session over: drain and discard
                if isinstance(item, _Resize):
                    try:
                        fcntl.ioctl(wfd, termios.TIOCSWINSZ,
                                    struct.pack("HHHH", item.rows, item.cols, 0, 0))
                    except OSError:
                        pass
                    continue
                view = memoryview(item)
                while view:
                    if self.closed:
                        break
                    try:
                        n = os.write(wfd, view)
                    except BlockingIOError:
                        # slave is not reading: wait for room, but keep
                        # noticing a close() in the meantime
                        try:
                            _, wlist, _ = select.select([], [wfd], [], 0.5)
                        except OSError:
                            return
                        if wlist:
                            # writable yet EAGAIN: do not spin on it
                            time.sleep(0.005)
                        continue
                    except OSError:
                        # EIO: the child is gone; teardown runs on the loop
                        self._to_loop(self._shell_gone)
                        return
                    view = view[n:]
        finally:
            try:
                os.close(wfd)
            except OSError:
                pass
            self._writer_done.set()

    def write(self, data: bytes) -> None:
        """Queue stdin for the pty writer (non-blocking, order-preserving)."""
        if self.closed:
            return
        self._wq.put(data)

    def resize(self, cols, rows) -> None:
        """Queue a window-size change for the writer thread.

        Runs on the event loop and never touches the pty fd: the writer owns
        the dup it ioctls, so a frame that arrives after the reader closed
        the master is simply queued behind a session that no longer writes.
        Unparsable dimensions are clamped or ignored — never an exception
        that would escape run_session and drop the connection.
        """
        if self.closed:
            return
        size_cols = _dim(cols, _DEFAULT_COLS)
        size_rows = _dim(rows, _DEFAULT_ROWS)
        if size_cols is None or size_rows is None:
            _log.debug("term: ignoring resize with bad dimensions cols=%r rows=%r",
                       cols, rows)
            return
        self._wq.put(_Resize(size_cols, size_rows))

    # -------------------------------------------------------------- teardown
    # close() gives the shell this long to react to SIGHUP before the reaper
    # escalates to SIGKILL: interactive bash defers SIGHUP while it drains
    # an input backlog, and a stopped process parks even a fatal signal
    # until SIGCONT — SIGKILL can be neither deferred nor ignored
    _KILL_GRACE_SEC = 2.0

    def _signal(self, sig: int) -> None:
        """Signal the shell and everything else left in its session.

        Two independent guards against a reused pid:
          * self._exited is set by the reaper under self._pid_lock, so a
            signaller either gets the lock first (the pid is still ours,
            zombie or alive) or sees the flag and sends nothing;
          * the pidfd pins the exact process: once it is gone
            pidfd_send_signal raises ESRCH and we never fall back to the
            bare number.
        Delivery is tripled on purpose, for three different targets: the
        pidfd reaches the shell itself (pid safe), killpg reaches its own
        process group, and the /proc sweep reaches the rest of its SESSION —
        interactive job control puts every job in its own group, so
        `python train.py &` and a hung fullscreen app were left running
        after the tab closed, killpg or not. The /proc sweep is also what
        the UI's restart button reaches for a hung process: it takes the
        whole job tree down with the shell.
        """
        with self._pid_lock:
            if self._exited.is_set():
                return
            if self._pidfd is not None:
                try:
                    _pidfd_send(self._pidfd, sig)
                except ProcessLookupError:
                    return  # the pinned process is gone: leave the pid alone
                except OSError:
                    pass  # ENOSYS and friends: use the number path below
            try:
                os.killpg(self.pid, sig)
            except OSError:
                # no such group (the leader is gone or is not a leader in
                # this namespace): fall back to the bare pid
                try:
                    os.kill(self.pid, sig)
                except OSError:
                    pass
            # sid == self.pid is unambiguous only while our shell (the
            # session leader pty.fork() created) is alive, which is exactly
            # the state _exited guards
            for pid in self._session_pids():
                try:
                    os.kill(pid, sig)
                except OSError:
                    pass

    def _session_pids(self) -> list[int]:
        """Pids of the live processes left in the shell's session.

        Interactive job control gives every job its own process group, so
        killpg(shell) alone is not enough; the session id (== the shell's
        pid, pty.fork made it a session leader) is the real boundary of "the
        terminal's processes". Zombies are skipped, our own pid too.
        """
        found = []
        me = os.getpid()
        try:
            entries = os.listdir("/proc")
        except OSError:
            return found
        for name in entries:
            if not name.isdigit():
                continue
            pid = int(name)
            if pid == me:
                continue
            try:
                with open(f"/proc/{pid}/stat", "rb") as fh:
                    stat = fh.read()
            except OSError:
                continue
            end = stat.rfind(b")")  # comm may hold spaces and parentheses
            if end < 0:
                continue
            fields = stat[end + 2:].split(None, 5)
            if len(fields) < 4 or fields[0] == b"Z":
                continue
            try:
                if int(fields[3]) == self.pid:  # state ppid pgrp session ...
                    found.append(pid)
            except ValueError:
                continue
        return found

    def _note_exited(self) -> None:
        """The shell is collected: from now on its pid may belong to someone
        else. Called by the reaper under _pid_lock."""
        with self._pid_lock:
            self._exited.set()
            if self._pidfd is not None:
                try:
                    os.close(self._pidfd)
                except OSError:
                    pass
                self._pidfd = None

    def _wait_pid(self, flags: int) -> bool:
        """waitpid once; True when the shell is collected (or not ours)."""
        try:
            pid, _ = os.waitpid(self.pid, flags)
        except ChildProcessError:
            # already reaped by someone else: stop signalling this pid
            self._note_exited()
            return True
        except OSError:
            self._note_exited()
            return True
        if pid == self.pid:
            self._note_exited()
            # the shell is gone, but the session may still look alive: a
            # background job (`sleep 300 &`) inherits the pty slave, so the
            # reader never sees EIO and the tab used to hang until that job
            # exited. Tell the loop directly that the terminal is over.
            self._to_loop(self._shell_gone)
            return True
        return False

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
            if self._wait_pid(os.WNOHANG):
                return
            time.sleep(0.2)
        deadline = time.monotonic() + self._KILL_GRACE_SEC
        while time.monotonic() < deadline:
            if self._wait_pid(os.WNOHANG):
                return
            time.sleep(0.05)
        self._signal(signal.SIGKILL)
        deadline = time.monotonic() + 5.0
        while time.monotonic() < deadline:
            if self._wait_pid(os.WNOHANG):
                return
            time.sleep(0.05)
        _log.warning("term: pid %s survived SIGKILL", self.pid)

    def _shell_gone(self) -> None:
        """The terminal is over (shell reaped, pty EIO or write failed).

        Runs on the loop; the reader and the reaper can both get here, so
        the notification is latched — one {"type":"exit"} frame per client,
        not two. The frame rides the client's ordered queue ahead of the
        close, so every client sees it before the socket goes away.
        """
        if self.closed or self._notified:
            return
        self._notified = True
        self.close(json.dumps({"type": "exit"}))

    def close(self, exit_text: str | None = None) -> None:
        """End this session: signal the shell, detach clients, forget it.

        Deliberately only sets the flag, signals and wakes the writer: the
        reader thread owns self.fd and closes it after the writer is done,
        and the reaper thread collects the corpse — a WNOHANG here used to
        miss the still-alive shell and leave it defunct.
        """
        if self.closed:
            return
        with self._close_lock:
            if self.closed:
                return
            self.closed = True
        # SIGCONT first: a SIGTSTP-stopped shell (Ctrl-Z) keeps even a
        # fatal SIGHUP pending until it resumes — without the resume a
        # hung session survived close() and the reaper waited forever
        self._signal(signal.SIGCONT)
        self._signal(signal.SIGHUP)
        self._wq.put(None)  # wake the writer if it waits on the queue
        for client in list(self._clients):
            self._clients.remove(client)
            client.request_close(exit_text)
        with _session_lock:
            if _SESSIONS.get(self.sid) is self:
                del _SESSIONS[self.sid]
        _log.info("term: session %s closed (pid %s)", self.sid, self.pid)


# --------------------------------------------------------------- registry
def _next_sid() -> int:
    global _session_seq
    with _session_lock:
        _session_seq += 1
        return _session_seq


def create_session(loop) -> int:
    """Fork a new shell session and register it; returns its id."""
    sid = _next_sid()
    session = TermSession(sid, loop)
    with _session_lock:
        _SESSIONS[sid] = session
    _log.info("term: session %s started (pid %s)", sid, session.pid)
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
    """Kill a session and start a replacement: the button for a hung
    process. Returns the new session's id."""
    kill_session(sid)
    return create_session(loop)


# ------------------------------------------------------------------ bridge
async def _bridge(ws: WebSocket, session: TermSession, client: _Client) -> None:
    """Pump one client's frames into the session until either side quits.

    A silent-but-alive client is NEVER dropped — sessions are shared and
    their windows step away for hours; the nudge exists only so a half-open
    TCP surfaces as an error and detaches that client.
    """
    while True:
        try:
            msg = await asyncio.wait_for(ws.receive(), timeout=_WS_IDLE_TIMEOUT)
        except asyncio.TimeoutError:
            if session.closed:
                break
            if not await client.keepalive():
                _log.warning("term: client socket is gone (keep-alive write failed)")
                break
            continue
        if msg["type"] == "websocket.disconnect":
            break
        data = msg.get("bytes")
        if data:
            session.write(data)
            continue
        text = msg.get("text")
        if not text:
            continue
        try:
            ctl = json.loads(text)
        except ValueError:
            continue
        # 42 / [] / null is valid JSON but not a control frame; it
        # used to AttributeError the whole session
        if not isinstance(ctl, dict):
            continue
        if ctl.get("type") == "resize":
            # never raises: bad dimensions are clamped or ignored; with
            # several windows attached the LAST resize wins (one pty)
            session.resize(ctl.get("cols"), ctl.get("rows"))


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
                    {"type": "error", "error": f"сессия {sid} не существует или завершилась"}))
                await ws.close()
                return
        if session is None:
            session = get_session(create_session(asyncio.get_running_loop()))
            assert session is not None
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
    client = session.attach(ws, asyncio.get_running_loop())
    try:
        await _bridge(ws, session, client)
    finally:
        # detach only: the session and the shell survive this window
        session.detach(client)