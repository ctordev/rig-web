"""SSE hub: background thread collects a snapshot at 2 Hz (500 ms) and
broadcasts to subscribers; also emits `models` events when the model list
changes.
"""
import asyncio
import json
import threading
import time

import collectors
import strata as models_ctl


def _sse_frame(event: str, data) -> str:
    return f"event: {event}\ndata: {json.dumps(data, ensure_ascii=False)}\n\n"


class Hub:
    def __init__(self):
        self._subscribers: list[asyncio.Queue] = []
        self._loop: asyncio.AbstractEventLoop | None = None
        self._lock = threading.Lock()
        self._last_models = None
        self._thread: threading.Thread | None = None

    # -- subscription --------------------------------------------------
    def subscribe(self) -> asyncio.Queue:
        q: asyncio.Queue = asyncio.Queue(maxsize=30)
        self._subscribers.append(q)
        # seed a fresh subscriber with the latest models dump so clients do
        # not have to wait for the next change event
        if self._last_models is not None:
            try:
                q.put_nowait(_sse_frame("models", self._last_models))
            except asyncio.QueueFull:
                pass
        return q

    def unsubscribe(self, q: asyncio.Queue) -> None:
        with self._lock:
            if q in self._subscribers:
                self._subscribers.remove(q)

    # -- background loop -----------------------------------------------
    def start(self, loop: asyncio.AbstractEventLoop) -> None:
        self._loop = loop
        self._thread = threading.Thread(target=self._run, daemon=True,
                                        name="rig-web-events")
        self._thread.start()

    def _run(self) -> None:
        tick = 0.5          # seconds between snapshots (2 Hz)
        models_every = 5.0  # seconds between model-list polls
        last_models_poll = 0.0
        while True:
            t0 = time.monotonic()
            try:
                snap = collectors.collect_snapshot()
                snap = {"ts": time.time(), **snap}
                self._broadcast("snapshot", snap)
            except Exception:
                pass  # never kill the hub because of a bad collector
            now = time.monotonic()
            if now - last_models_poll >= models_every:
                last_models_poll = now
                try:
                    dump = models_ctl.list_models()
                    if dump != self._last_models:
                        self._last_models = dump
                        self._broadcast("models", dump)
                except Exception:
                    pass
            # keep the 500 ms cadence even if a collector was slow
            time.sleep(max(0.05, tick - (time.monotonic() - t0)))

    def _broadcast(self, event: str, data) -> None:
        loop = self._loop
        if loop is None or loop.is_closed():
            return
        try:
            asyncio.run_coroutine_threadsafe(self._put(event, data), loop)
        except RuntimeError:
            pass

    async def _put(self, event: str, data) -> None:
        payload = _sse_frame(event, data)
        for q in list(self._subscribers):
            try:
                q.put_nowait(payload)
            except asyncio.QueueFull:
                pass  # slow consumer: drop, next snapshot will come


hub = Hub()
