"""Live streaming of engine output to /ws/log subscribers.

A model started from the UI writes its stdout/stderr to /tmp/rig-web-<id>.log
(see strata.start_model); a model started by hand in a terminal tees into
Strata's terminal dir. In both cases that file IS the process' live output —
we tail it and push every new chunk to the WebSocket subscribers, which the
frontend renders in xterm.

Tailing (rather than a pty we own) is deliberate: rig-web restarts on every
deploy, and the engine must not notice that. Closing a pty master would
SIGHUP/kill the model process; a closed tailer leaves the writer untouched.
"""
import threading
from pathlib import Path

BACKLOG_BYTES = 400_000  # tail sent to a fresh subscriber so the screen fills up
POLL_SEC = 0.25          # file growth poll


class _Tailer:
    """Follows one log file, notifying subscribers of new bytes."""

    def __init__(self, path: Path):
        self.path = path
        self._lock = threading.Lock()
        self._subs: dict[int, callable] = {}
        self._seq = 0
        self._pos = 0
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._retired = False

    # ---------------------------------------------------------- subscribers
    def attach(self, cb) -> tuple[bytes, callable]:
        """Register cb(bytes); returns (backlog, detach) atomically, so live
        chunks continue exactly where the backlog ends."""
        with self._lock:
            key = self._seq
            self._seq += 1
            backlog = self._read_tail_locked()
            self._subs[key] = cb
            if self._thread is None:
                self._thread = threading.Thread(target=self._pump, daemon=True)
                self._thread.start()

            def detach() -> None:
                with self._lock:
                    self._subs.pop(key, None)
                    # a retired tailer (its file was replaced by a newer one)
                    # serves only its existing subscribers; the last detach
                    # ends its pump instead of leaking one poll loop per
                    # replaced file
                    if self._retired and not self._subs:
                        self._stop.set()

            return backlog, detach

    def _read_tail_locked(self) -> bytes:
        try:
            with self.path.open("rb") as fh:
                fh.seek(0, 2)
                size = fh.tell()
                start = max(0, size - BACKLOG_BYTES)
                fh.seek(start)
                data = fh.read()
                self._pos = start + len(data)
                return data
        except OSError:
            self._pos = 0  # file may not exist yet (model not started)
            return b""

    # ---------------------------------------------------------------- pump
    def _pump(self) -> None:
        while not self._stop.is_set():
            with self._lock:
                data = self._read_new_locked()
                subs = list(self._subs.values())
            if data:  # _read_new_locked yields None while the file is idle
                for cb in subs:
                    try:
                        cb(data)
                    except Exception:
                        pass
            self._stop.wait(POLL_SEC)

    def _read_new_locked(self) -> bytes | None:
        try:
            size = self.path.stat().st_size
        except OSError:
            return None
        if size < self._pos:  # truncated / replaced -> restart from the top
            self._pos = 0
        if size == self._pos:
            return None
        try:
            with self.path.open("rb") as fh:
                fh.seek(self._pos)
                data = fh.read(BACKLOG_BYTES)
                self._pos = fh.tell()
                return data or None
        except OSError:
            return None

    def retire(self) -> None:
        """The file was replaced by a newer output (see EngineStream.attach):
        no new subscriber can arrive — the registry now points elsewhere —
        but the current subscribers must keep receiving chunks until the
        last one detaches; stopping the pump right here left their sockets
        alive but silent forever, with no frame and no close."""
        with self._lock:
            self._retired = True
            if not self._subs:
                self._stop.set()


class EngineStream:
    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._tailers: dict[str, _Tailer] = {}

    def attach(self, model_id: str, path: Path | None, cb) -> tuple[bytes, callable]:
        """Subscribe to chunks of the model's output file.

        Returns (backlog_bytes, unsubscribe). A missing file (model never
        started) yields an empty backlog and a no-op unsubscribe. The
        tailer thread stays alive while the app runs (one per model file,
        a stat poll every POLL_SEC) so concurrent subscribers never disturb
        each other; a tailer whose file was replaced is retired — it keeps
        serving its subscribers until the last one detaches.
        """
        if path is None:
            return b"", lambda: None
        with self._lock:
            tailer = self._tailers.get(model_id)
            if tailer is None or tailer.path != path:
                if tailer is not None:
                    # the output moved to a different file: retire the old
                    # tailer instead of stopping it dead — its subscribers
                    # would hang on a socket that never speaks again
                    tailer.retire()
                tailer = _Tailer(path)
                self._tailers[model_id] = tailer
            # attach under the same lock: a retire racing this registration
            # from another attach() could otherwise stop the pump right
            # after this cb signed up, muting it
            backlog, detach = tailer.attach(cb)  # detach removes only this subscriber
        return backlog, detach


stream = EngineStream()
