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
# Потолок выгребания за один тик (4 МиБ при 0.25 с = 16 МиБ/с).  Раньше
# pump делал один read на 400 КиБ за тик — предел 1.6 МиБ/с: при более
# быстром росте лога подписчики отстали всё сильнее, и задержка росла
# неограниченно (данные не терялись, но догоняли бесконечно долго).
# Потолок нужен, чтобы вечный писатель не голодил остальных подписчиков и
# другие tailer'ы: pump держит общий _lock на всё чтение.
TICK_MAX_BYTES = 4 * 1024 * 1024


class _Tailer:
    """Follows one log file, notifying subscribers of new bytes."""

    def __init__(self, path: Path):
        self.path = path
        self._lock = threading.Lock()
        self._subs: dict[int, callable] = {}
        self._seq = 0
        self._pos = 0
        self._ident: tuple[int, int] | None = None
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
            try:
                self._ensure_pump_locked()
            except BaseException:
                # a pump that never started would never drain cb: unregister
                # before the exception leaves (a RuntimeError from thread
                # exhaustion used to leave the subscription in the registry
                # for the life of the process — stat-polling a dead file)
                self._subs.pop(key, None)
                raise

            def detach() -> None:
                with self._lock:
                    self._subs.pop(key, None)
                    # Обычный tailer тоже останавливается при нуле
                    # подписчиков: держать stat-поток на каждый когда-либо
                    # открытый лог — утечка.  Следующий attach поднимет pump
                    # заново (и перечитает backlog/identity).
                    if not self._subs:
                        self._stop.set()
                        self._thread = None

            return backlog, detach

    def _ensure_pump_locked(self) -> None:
        """Start a pump if none is alive; call with self._lock held."""
        if self._thread is not None and self._thread.is_alive():
            return
        # старый поток мог ещё завершаться после stop: даём ему собственный
        # event, новый pump не должен сбросить его stop
        self._stop = threading.Event()
        self._thread = threading.Thread(
            target=self._pump, args=(self._stop,), daemon=True,
            name=f"rig-web-tail-{self.path.name[:32]}")
        self._thread.start()

    def _read_tail_locked(self) -> bytes:
        try:
            st = self.path.stat()
            with self.path.open("rb") as fh:
                fh.seek(0, 2)
                size = fh.tell()
                start = max(0, size - BACKLOG_BYTES)
                fh.seek(start)
                data = fh.read()
                self._pos = start + len(data)
                self._ident = (st.st_dev, st.st_ino)
                return data
        except OSError:
            self._pos = 0  # file may not exist yet (model not started)
            self._ident = None
            return b""

    # ---------------------------------------------------------------- pump
    def _pump(self, stop: threading.Event) -> None:
        while not stop.is_set():
            with self._lock:
                data = self._drain_new_locked()
                subs = list(self._subs.values())
            if data:  # _drain_new_locked yields None while the file is idle
                for cb in subs:
                    try:
                        cb(data)
                    except Exception:
                        pass
            stop.wait(POLL_SEC)

    def _drain_new_locked(self) -> bytes | None:
        """Выгрести всё, что файл прирос за тик, с потолком на тик.

        Цикл читает порциями BACKLOG_BYTES, пока есть данные или пока не
        выбран TICK_MAX_BYTES: остаток придёт на следующем тике, поэтому
        задержка подписчиков ограничена, а чужие tailer'ы и отправители не
        голодают.  Семантика offset/limit-сессий (RIG_WEB_MAX_LOG_SESSIONS)
        не меняется — это внутренний путь WS-хвоста."""
        out = bytearray()
        while len(out) < TICK_MAX_BYTES:
            chunk = self._read_new_locked()
            if not chunk:
                break
            out += chunk
            if len(chunk) < BACKLOG_BYTES:
                break  # прочитано меньше запроса: файл здесь кончился
        return bytes(out) or None

    def _read_new_locked(self) -> bytes | None:
        try:
            st = self.path.stat()
        except OSError:
            return None
        ident = (st.st_dev, st.st_ino)
        if self._ident is None:
            self._ident = ident
        elif ident != self._ident:
            # logrotate/атомарная замена: новый inode даже при большем size
            # означает новый файл — читаем его с начала, а не со старого pos
            self._ident = ident
            self._pos = 0
        if st.st_size < self._pos:  # truncated in place -> restart from the top
            self._pos = 0
        if st.st_size == self._pos:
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
                self._thread = None

    def shutdown(self) -> None:
        """Stop the pump regardless of subscribers (app shutdown)."""
        with self._lock:
            self._retired = True
            self._stop.set()
            self._thread = None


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

    def stop(self) -> None:
        """Остановить все tailer'ы (вызывается из lifespan teardown)."""
        with self._lock:
            tailers = list(self._tailers.values())
            self._tailers.clear()
        for tailer in tailers:
            tailer.shutdown()


stream = EngineStream()
