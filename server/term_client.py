"""Per-client output window and the frame bridge for /ws/term.

Every attached WebSocket gets its own _Client: a bounded output queue (the
byte budget and the drop-oldest policy live in collectors._util.BoundedQueue)
and a sender task that drains it in order. Control frames and the close
sentinel ride the same queue pinned, so a client is guaranteed to see every
byte that reached it before its close. _bridge pumps one client's frames
into the session until either side quits.

The session entity lives in term_session.py, the registry API in
term_registry.py and the /ws/term entry point in term.py.
"""
import asyncio
import json
import logging

from fastapi import WebSocket

from collectors._util import BoundedQueue

_log = logging.getLogger("rig-web.term")

# per-session output budget: a chatty `cat` behind a slow client must not
# grow an unbounded buffer. Volume is capped in BYTES (a chunk cap alone
# does not bound bytes) and the OLDEST data drops so the client keeps
# seeing the fresh edge (same drop-oldest policy as /ws/log). The ring
# doubles as the late-attacher replay (the recent screen).
_OUT_MAX_BYTES = 2 * 1024 * 1024
_OUT_QUEUE_MAX = 1024     # secondary chunk cap, the byte budget binds first

# A silent-but-alive client is NEVER dropped (sessions are shared and their
# windows step away for hours); the nudge exists only so a half-open TCP
# surfaces as an error and detaches that client — the session and the shell
# live on for the next window. ASGI has no ping frame, so the nudge is an
# empty binary frame (a no-op for xterm); uvicorn's own ws ping (20 s / 20 s)
# normally reaps a dead peer first.
_WS_IDLE_TIMEOUT = 60.0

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

    def __init__(self, ws: WebSocket):
        self.ws = ws
        self.dropped = False
        # the byte budget and the drop-oldest eviction live in BoundedQueue;
        # data frames ride unpinned, control frames and the close sentinel
        # pinned so the budget never evicts them
        self._outq: BoundedQueue = BoundedQueue(_OUT_MAX_BYTES)
        self._wake = asyncio.Event()
        self._close_queued = False
        # ws.close() is one-shot: stop() and the _send_loop finally may both
        # ask for it — the socket gets closed exactly once
        self._ws_closed = False
        self._sender = asyncio.get_running_loop().create_task(self._send_loop())

    @staticmethod
    def _size(item) -> int:
        if isinstance(item, bytes):
            return len(item)
        if isinstance(item, str):
            return len(item.encode("utf-8", "replace"))
        return 0

    def push(self, data: bytes | str) -> None:
        if self._close_queued:
            return
        if isinstance(data, bytes) and len(data) > _OUT_MAX_BYTES:
            data = data[-_OUT_MAX_BYTES:]
        evicted = self._outq.push(data, self._size(data),
                                  pinned=isinstance(data, str))
        if evicted and not self.dropped:
            self.dropped = True
            _log.warning("term: client behind, dropping oldest output")
        # secondary cap on the chunk count: guards against a stream of tiny
        # control/empty frames the byte budget does not catch
        while len(self._outq) > _OUT_QUEUE_MAX:
            # popleft() takes the head whatever it is: the close sentinel
            # must survive (it only enters the queue via request_close(),
            # after which push() returns at once — this check is a backup).
            # The head is read from the deque directly: snapshot() would
            # copy the whole queue on every chunk of a chatty session.
            if self._outq._items[0][0] is _CLOSE:
                break
            self._outq.popleft()
        self._wake.set()

    def request_close(self, text: str | None = None) -> None:
        """Orderly shutdown: `text` (if any) goes out ahead of the close."""
        if self._close_queued:
            return
        if text is not None:
            self._outq.push(text, self._size(text), pinned=True)
        self._outq.push(_CLOSE, 0, pinned=True)
        self._close_queued = True
        self._wake.set()

    async def _send_loop(self) -> None:
        try:
            while True:
                while not self._outq:
                    self._wake.clear()
                    await self._wake.wait()
                closing = False
                while self._outq:
                    item = self._outq.popleft()
                    if item is _CLOSE:
                        closing = True
                        break
                    try:
                        if isinstance(item, str):
                            await self.ws.send_text(item)
                        else:
                            await self.ws.send_bytes(item)
                    except Exception:
                        closing = True
                        break
                if closing:
                    break
        finally:
            await self._close_ws()

    async def keepalive(self) -> bool:
        """Queue a no-op frame in the sender's queue without racing it.

        The frame rides the same ordered queue; the actual transport death
        is detected by the sender / uvicorn ping.
        """
        if self._sender.done() or self._close_queued:
            return False
        self.push(b"")
        return True

    def stop(self) -> None:
        """Force: drop the queue and close the socket now.

        Used when a client LEAVES (detach): there is no point draining its
        backlog to a socket that is going away. Orderly shutdowns (the exit
        frame) go through request_close().
        """
        self._close_queued = True
        if not self._sender.done():
            self._sender.cancel()
        try:
            asyncio.get_running_loop().create_task(self._close_ws())
        except RuntimeError:
            pass

    async def _close_ws(self) -> None:
        # one-shot: stop() and the _send_loop finally may call together
        if self._ws_closed:
            return
        self._ws_closed = True
        try:
            await self.ws.close()
        except Exception:
            pass


async def _bridge(ws: WebSocket, session: "TermSession", client: _Client) -> None:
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
        # 42 / [] / null is valid JSON but not a control frame — skip it
        if not isinstance(ctl, dict):
            continue
        if ctl.get("type") == "resize":
            # never raises: bad dimensions are clamped or ignored; with
            # several windows attached the LAST resize wins (one pty)
            session.resize(ctl.get("cols"), ctl.get("rows"))
