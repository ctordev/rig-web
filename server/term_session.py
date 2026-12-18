"""The pty session: one shell process bridged to every attached client.

A terminal is a SESSION on the server, not a websocket (see term.py for the
protocol and term_registry.py for the API the REST endpoints call); this
module owns the shell process itself: the pty, the reader/writer/reaper
threads and the session table they share. The per-client output window is
term_client.py.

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
from term_client import _Client, _OUT_MAX_BYTES  # the ring shares the budget

_log = logging.getLogger("rig-web.term")

# pidfd_send_signal addresses one process by an fd pinned to it: unlike
# os.kill(pid) it cannot hit a pid that got reused between the reaper's
# waitpid and our signal (the rig forks constantly, so that window is real)
_pidfd_open = getattr(os, "pidfd_open", None)
_pidfd_send = getattr(signal, "pidfd_send_signal", None)

# The session registry: id -> live session. The UI lists it, attaches by id
# and creates/kills/restarts through the REST endpoints in app.py.  The table
# and its lock live here because TermSession.close() unregisters a session
# under the same lock, while the public registry API (term_registry.py)
# imports this module to build sessions — importing it back would be a cycle.
_SESSIONS: dict[int, "TermSession"] = {}
_session_seq = 0
# reserved but not yet registered sessions (fork/exec in flight): the limit
# must not be bypassed by parallel create/restart calls
_session_starting = 0
_session_lock = threading.Lock()

_READ_CHUNK = 65536

# batching of pty output from the reader thread into the event loop: the
# reader accumulates chunks here and keeps at most ONE callback queued on
# the loop (_queue_output/_flush_output). Otherwise `yes`/`cat /dev/zero`
# would post one call_soon_threadsafe per 64-KiB chunk — faster than the
# loop processes them — and hang the whole UI (memory + a frozen loop).
_DISPATCH_BATCH_BYTES = 256 * 1024
_DISPATCH_MAX_DELAY_SEC = 0.02

# per-session WS client limit: RIG_WEB_MAX_TERM_SESSIONS bounds only the
# session count, while every client holds its own bounded queue (up to
# 2 MiB) and a sender task. The value lives in config (MAX_TERM_CLIENTS),
# validated at import like the neighbouring limits.
_MAX_TERM_CLIENTS = config.MAX_TERM_CLIENTS

# stdin queue: terminal input is small, but a WebSocket client can flood
# megabyte frames faster than the pty consumes them.  Keep both a byte and
# a chunk budget; overflow drops the NEW input (without killing the shell)
# and logs with throttling.
_WQ_MAX_BYTES = 2 * 1024 * 1024
_WQ_MAX_CHUNKS = 1024

_DEFAULT_COLS, _DEFAULT_ROWS = 80, 24
_MIN_DIM, _MAX_DIM = 2, 1000


class TermError(RuntimeError):
    """The bridge could not be set up (reported to the client as an error)."""


class TermLimitError(TermError):
    """RIG_WEB_MAX_TERM_SESSIONS reached."""


class TermClientLimitError(TermError):
    """Per-session WS client limit reached (RIG_WEB_MAX_TERM_CLIENTS)."""


class TermNotFound(TermError):
    """The session vanished before the atomic restart."""


class _Resize:
    """A window-size change queued for the writer thread (the fd owner)."""

    __slots__ = ("cols", "rows")

    def __init__(self, cols: int, rows: int) -> None:
        self.cols = cols
        self.rows = rows


def _dim(value, default: int) -> int | None:
    """Coerce one resize dimension, clamping it to the sane range.

    Returns default for a missing value and None for garbage — a
    {"type":"resize","cols":"x"} frame must never raise and kill the
    session.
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
        self._overflow = False
        self._notified = False
        # stdin byte accounting (queue itself is bounded by chunks)
        self._wq_bytes = 0
        self._wq_bytes_lock = threading.Lock()
        self._stdin_drop_logged = 0.0
        # shared session: output lands in a ring (the recent screen for late
        # attachers) and fans out to every attached client
        self._ring: collections.deque = collections.deque()
        self._ring_bytes = 0
        self._clients: list = []
        # close() may arrive from the threadpool (REST kill/restart) while
        # attach/dispatch live on the event loop: guard the client list
        self._clients_lock = threading.Lock()
        # pty output batching buffer: the reader thread accumulates chunks
        # here and keeps at most one callback queued on the loop
        # (see _queue_output)
        self._out_buf: list = []
        self._out_buf_bytes = 0
        self._out_sched = False
        self._out_last_sched = 0.0
        self._out_buf_lock = threading.Lock()

        # resolve and check the shell BEFORE forking: a missing/broken
        # $SHELL would produce a session that dies instantly with no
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
            # interactive LOGIN shell (-l: .profile/.bash_profile are read —
            # the same shell an ssh login gives); TERM tells xterm-family
            # apps the palette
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
        self._shell_start_ticks = self._read_start_ticks(self.pid)

        try:
            # stdin + resize FIFO: bounded both by chunks and bytes; writer
            # below releases the byte reservation as it drains items
            self._wq: queue.Queue = queue.Queue(maxsize=_WQ_MAX_CHUNKS)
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
        self._wake_writer()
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
        # the pidfd is closed only by _note_exited (reaper path), which never
        # runs on a failed start: one descriptor would leak per attempt. Same
        # lock and None-handoff as _note_exited — a reaper that did start may
        # have closed it already.
        with self._pid_lock:
            if self._pidfd is not None:
                try:
                    os.close(self._pidfd)
                except OSError:
                    pass
                self._pidfd = None

    # ------------------------------------------------------------ output way
    def _to_loop(self, fn, *args) -> None:
        """call_soon_threadsafe that tolerates a closed loop: the pty
        threads are daemons and can outlive the loop by a moment at
        shutdown — a RuntimeError there is harmless (same tolerance as
        events.Hub._broadcast)."""
        try:
            self.loop.call_soon_threadsafe(fn, *args)
        except RuntimeError:
            pass

    def _read_pty(self) -> None:
        """select-based read loop; chunks accumulate in the buffer and go
        to the loop in bounded batches (see _queue_output).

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
            self._queue_output(data)
        # Stop the writer and let it close its OWN dup before our master
        # number goes away: closing a descriptor under an in-flight
        # os.write() on the same number drops the write into a reused
        # descriptor. The writer exits on the None sentinel or within its
        # select timeout, so the join is bounded.
        self._wake_writer()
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
        with self._clients_lock:
            clients = list(self._clients)
        for client in clients:
            client.push(data)

    def _queue_output(self, data: bytes) -> None:
        """Accumulate a pty chunk in the reader thread and hand the loop
        batches.

        The _out_sched flag keeps at most one callback queued on the loop:
        a chatty `yes` cannot post one call_soon_threadsafe per chunk.
        Dispatch is by volume (threshold) or by time (interactive output
        must not wait for the threshold).
        """
        now = time.monotonic()
        with self._out_buf_lock:
            self._out_buf.append(data)
            self._out_buf_bytes += len(data)
            if self._out_sched:
                return
            due = (self._out_buf_bytes >= _DISPATCH_BATCH_BYTES
                   or now - self._out_last_sched >= _DISPATCH_MAX_DELAY_SEC)
            if not due:
                return
            self._out_sched = True
            self._out_last_sched = now
        self._to_loop(self._flush_output)

    def _flush_output(self) -> None:
        """The loop side: take the reader's buffer and hand it to _dispatch
        as ONE batch (chunk order is preserved)."""
        with self._out_buf_lock:
            self._out_sched = False
            data = self._out_buf
            self._out_buf = []
            self._out_buf_bytes = 0
        if data:
            self._dispatch(b"".join(data))

    def attach(self, ws: WebSocket) -> _Client:
        """Attach a websocket: it replays the ring, then follows the live edge.

        The replay is ONE push (the concatenated ring): a per-chunk replay
        could overflow the client's queue and log a false «behind» warning.

        The client count is capped (_MAX_TERM_CLIENTS): the check runs
        BEFORE _Client is created — a refusal (TermClientLimitError) starts
        neither a queue nor a sender task.
        """
        with self._clients_lock:
            if self.closed:
                client = _Client(ws)
                client.request_close(json.dumps({"type": "exit"}))
                return client
            if len(self._clients) >= _MAX_TERM_CLIENTS:
                raise TermClientLimitError(
                    f"too many terminal windows (max {_MAX_TERM_CLIENTS})")
            client = _Client(ws)
            self._clients.append(client)
            ring = b"".join(self._ring) if self._ring else b""
        if ring:
            client.push(ring)
        return client

    def detach(self, client) -> None:
        """Forget a websocket; the session and the shell live on."""
        with self._clients_lock:
            if client in self._clients:
                self._clients.remove(client)
        client.stop()

    # ------------------------------------------------------------- input way
    def _write_pty(self) -> None:
        """Drain stdin into the pty off the event loop.

        Works on its own dup() of the master and closes only that dup: a
        write in flight during teardown can never hit a reused descriptor.
        The dup is non-blocking — os.write on a pty master blocks once the
        slave stops reading (Ctrl-Z, a hung fullscreen app) and the kernel
        buffer fills; the loop below waits for room in select and stays
        responsive to close() instead of parking forever (note: O_NONBLOCK
        lives on the shared file description, hence the reader tolerates
        BlockingIOError).
        """
        try:
            wfd = os.dup(self.fd)
        except OSError:
            _log.warning("term: cannot dup the pty master (pid %s)", self.pid)
            return
        try:
            os.set_blocking(wfd, False)
        except OSError:
            pass
        try:
            while True:
                try:
                    item = self._wq.get(timeout=0.5)
                except queue.Empty:
                    # close() may be unable to enqueue the sentinel into a
                    # full queue; closed + empty is the same stop condition
                    if self.closed:
                        break
                    continue
                if item is None:
                    break
                if isinstance(item, bytes):
                    self._release_wq_bytes(len(item))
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

    def _wake_writer(self) -> None:
        """Best-effort sentinel; writer also polls ``closed`` on timeout."""
        try:
            self._wq.put_nowait(None)
        except (queue.Full, AttributeError):
            pass

    def _release_wq_bytes(self, size: int) -> None:
        with self._wq_bytes_lock:
            self._wq_bytes = max(0, self._wq_bytes - size)

    def _note_stdin_drop(self, size: int) -> None:
        now = time.monotonic()
        if now - self._stdin_drop_logged >= 5.0:
            self._stdin_drop_logged = now
            _log.warning(
                "term: stdin budget exceeded (pid %s), dropping %s bytes",
                self.pid, size)

    def write(self, data: bytes) -> None:
        """Queue stdin for the pty writer (non-blocking, order-preserving).

        The queue is bounded by bytes and chunks.  On overflow the NEW
        input is dropped: better than unbounded memory or silently corrupting
        an already accepted command.
        """
        if self.closed or not data:
            return
        if not isinstance(data, bytes):
            data = bytes(data)
        size = len(data)
        if size > _WQ_MAX_BYTES:
            self._note_stdin_drop(size)
            return
        with self._wq_bytes_lock:
            if self._wq_bytes + size > _WQ_MAX_BYTES:
                allowed = False
            else:
                self._wq_bytes += size
                allowed = True
        if not allowed:
            self._note_stdin_drop(size)
            return
        try:
            self._wq.put_nowait(data)
        except queue.Full:
            self._release_wq_bytes(size)
            self._note_stdin_drop(size)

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
        try:
            self._wq.put_nowait(_Resize(size_cols, size_rows))
        except queue.Full:
            _log.debug("term: resize dropped, stdin queue is full (pid %s)", self.pid)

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
        interactive job control puts every job in its own group, so killpg
        alone leaves background jobs running. The /proc sweep is also what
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

    @staticmethod
    def _read_start_ticks(pid: int) -> int:
        """The starttime field of /proc/<pid>/stat (0 if the process is
        unavailable)."""
        try:
            with open(f"/proc/{pid}/stat", "rb") as fh:
                stat = fh.read()
        except OSError:
            return 0
        end = stat.rfind(b")")  # comm may hold spaces and parentheses
        if end < 0:
            return 0
        fields = stat[end + 2:].split()
        # after state (field 3) starttime is field 22, i.e. index 19
        if len(fields) <= 19:
            return 0
        try:
            return int(fields[19])
        except ValueError:
            return 0

    def _session_id_is_ours(self) -> bool:
        """Is it still safe to address the session id with our pid?

        While the shell is a zombie (WNOWAIT), its pid is not reused.
        After the reap we check starttime: if the number already belongs to
        another session leader, a sweep by session id could hit foreign
        processes.
        """
        if not self._shell_start_ticks:
            return True  # old kernel / proc unavailable: best available path
        current = self._read_start_ticks(self.pid)
        return current in (0, self._shell_start_ticks)

    def _sweep_session_jobs(self) -> None:
        """SIGKILL every process left in the session, even after the shell
        died.

        Called from the reaper after it observes the shell's exit. Unlike
        _signal(), it does not return early on _exited: background jobs
        outlive the shell, and those are exactly the ones to finish off.
        Pid reuse is guarded by the session leader's starttime check.
        """
        if not self._session_id_is_ours():
            _log.warning("term: skip session sweep, pid %s was reused", self.pid)
            return
        for pid in self._session_pids():
            try:
                os.kill(pid, signal.SIGKILL)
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
        except (ChildProcessError, OSError):
            # already reaped by someone else / not our child: stop signalling
            self._note_exited()
            self._to_loop(self._shell_gone)
            return True
        if pid == self.pid:
            self._note_exited()
            # the shell is gone, but the session may still look alive: a
            # background job (`sleep 300 &`) inherits the pty slave, so the
            # reader never sees EIO. Tell the loop directly that the
            # terminal is over.
            self._to_loop(self._shell_gone)
            return True
        return False

    def _poll_shell(self) -> tuple[bool, bool]:
        """(dead, pinned): notice the shell's exit, avoiding a reap when
        possible.

        WNOWAIT leaves the shell a zombie, so its pid/session id cannot be
        reused while we do the SIGKILL sweep of background jobs. On systems
        without waitid/WNOWAIT the old waitpid remains (the sweep runs right
        after it, guarded by the starttime check).
        """
        waitid = getattr(os, "waitid", None)
        wnowait = getattr(os, "WNOWAIT", 0)
        if waitid is not None and wnowait:
            try:
                info = waitid(os.P_PID, self.pid,
                              os.WEXITED | os.WNOHANG | wnowait)
            except (ChildProcessError, OSError):
                info = None
            else:
                if info is None:
                    return False, False
                return True, True
        return self._wait_pid(os.WNOHANG), False

    def _reap_one(self) -> bool:
        dead, pinned = self._poll_shell()
        if not dead:
            return False
        # the shell may have died before its background jobs; finish them
        # off while the session id still belongs to our zombie (or right
        # after the fallback waitpid, guarded by the starttime check)
        self._sweep_session_jobs()
        if pinned and not self._wait_pid(os.WNOHANG):
            return False  # raced with another reaper: retry on the next tick
        return True

    def _reap(self) -> None:
        """Collect the shell so a broken connection never leaves a zombie.

        While the session lives, only poll; once closed, grant the SIGHUP a
        grace period and then SIGKILL what is left of the shell.
        SIGCHLD=SIG_IGN would auto-reap but also breaks .returncode for
        every subprocess.run in this process (stop_model et al), so a
        dedicated thread waits instead.
        """
        while not self.closed:
            if self._reap_one():
                return
            time.sleep(0.2)
        deadline = time.monotonic() + self._KILL_GRACE_SEC
        while time.monotonic() < deadline:
            if self._reap_one():
                return
            time.sleep(0.05)
        self._signal(signal.SIGKILL)
        deadline = time.monotonic() + 5.0
        while time.monotonic() < deadline:
            if self._reap_one():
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

    def _on_event_loop(self) -> bool:
        """Is the current thread the one running this session's event loop?"""
        try:
            return asyncio.get_running_loop() is self.loop
        except RuntimeError:
            return False

    def _signal_shell_offloop(self) -> None:
        """SIGCONT+SIGHUP the shell session, off the event loop when possible.

        The "the shell exited on its own" path reaches close() from
        _shell_gone on the loop, and every _signal sweeps /proc
        (_session_pids): on the loop that stalls all clients at once
        (SSE/WS/terminals). So the signals go to a thread and only
        _close_clients stays on the loop. If the thread cannot start —
        signal synchronously: a block beats a missed signal."""
        # SIGCONT first: a SIGTSTP-stopped shell (Ctrl-Z) keeps even a
        # fatal SIGHUP pending until it resumes — without the resume a
        # hung session survived close() and the reaper waited forever
        def _send() -> None:
            self._signal(signal.SIGCONT)
            self._signal(signal.SIGHUP)

        if not self._on_event_loop():
            _send()
            return
        try:
            threading.Thread(target=_send, daemon=True,
                             name=f"rig-web-term-hup-{self.sid}").start()
        except RuntimeError:
            _send()

    def close(self, exit_text: str | None = None) -> None:
        """End this session: signal the shell, detach clients, forget it.

        Deliberately only sets the flag, signals and wakes the writer: the
        reader thread owns self.fd and closes it after the writer is done,
        and the reaper thread collects the corpse — a WNOHANG here could
        miss the still-alive shell and leave it defunct.
        """
        with self._close_lock:
            if self.closed:
                # a repeat call is NOT a no-op: an already-closed session may
                # still sit in the registry (race: the shell died before
                # registration), so the entry must be removed anyway.
                self._unregister()
                return
            self.closed = True
        self._signal_shell_offloop()
        self._wake_writer()  # wake the writer if it waits on the queue
        with self._clients_lock:
            clients = list(self._clients)
            self._clients.clear()
        if clients:
            # close() may run from the threadpool (REST kill/restart): the
            # client's asyncio.Queue/Event operations go through its own loop
            self._to_loop(self._close_clients, clients, exit_text)
        self._unregister()
        _log.info("term: session %s closed (pid %s)", self.sid, self.pid)

    def _unregister(self) -> None:
        """Remove this session from the registry if its entry is still there."""
        with _session_lock:
            if _SESSIONS.get(self.sid) is self:
                del _SESSIONS[self.sid]

    def _close_clients(self, clients, exit_text) -> None:
        for client in clients:
            client.request_close(exit_text)


# --------------------------------------------------------------- registry
def _reserve_session_locked() -> int:
    """Claim a slot and id for a new session; called with _session_lock held."""
    global _session_seq, _session_starting
    if len(_SESSIONS) + _session_starting >= config.MAX_TERM_SESSIONS:
        raise TermLimitError(
            f"too many terminal sessions (max {config.MAX_TERM_SESSIONS})")
    _session_seq += 1
    _session_starting += 1
    return _session_seq


def _finish_session_reservation(sid: int, session: TermSession | None) -> bool:
    """Finish the reservation: release the slot and register the session, if
    it is still alive. Returns whether the session was registered.

    A session whose shell died instantly may have been closed by the
    reaper/reader (_shell_gone) BEFORE registration: close() then finds
    nothing to remove from the registry, and registering afterwards would
    leave a dead entry forever — the slot stays taken against the limit and
    list_sessions shows alive:false. The closed check and the registration
    run under the same _session_lock that close() removes entries under, so
    there is no gap between them.
    """
    global _session_starting
    with _session_lock:
        _session_starting = max(0, _session_starting - 1)
        if session is None or session.closed:
            return False
        # The reaper marks _exited as soon as the shell is collected, even
        # before close() runs on the loop: registering such a session would
        # hand out a dead id.
        exited = getattr(session, "_exited", None)
        if exited is not None and exited.is_set():
            return False
        _SESSIONS[sid] = session
        return True
