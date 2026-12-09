"""SSE hub: background thread collects a snapshot at 2 Hz (500 ms) and
broadcasts to subscribers; also emits `models` events when the model list
changes.
"""
import asyncio
import collections
import json
import logging
import threading
import time

import collectors
import strata as models_ctl

_log = logging.getLogger("rig-web.hub")
_last_err_log = 0.0

# server-side chart history: a compact projection of every snapshot, so a
# freshly opened page draws full charts instead of waiting for the buffer to
# fill. 2400 points = 20 min at 2 Hz, ~1.4 MB of memory: the client's widest
# window is 15 min plus a left-edge lead, so a 15-min buffer would leave the
# 15-min charts short on the left after a reload.
_HISTORY_MAX = 2400
_HISTORY: collections.deque = collections.deque(maxlen=_HISTORY_MAX)


def _compact(snap: dict) -> dict:
    """Chart-only projection of a snapshot (no slot tables, rings, topology)."""
    cpu = snap.get("cpu") or {}
    mem = snap.get("mem") or {}
    disk = snap.get("disk") or {}
    net = snap.get("net") or {}
    strata = snap.get("strata") or {}
    engine = strata.get("engine") or {}
    mon = strata.get("monitor") or None
    record = {
        "ts": snap.get("ts"),
        "cpu": {
            "load1": cpu.get("load1") or 0.0,
            "load5": cpu.get("load5") or 0.0,
            "load15": cpu.get("load15") or 0.0,
            "cores_pct": cpu.get("cores_pct") or [],
            "temp_c": cpu.get("temp_c"),
        },
        "gpus": [
            {
                "idx": g.get("idx") or 0,
                "name": g.get("name") or "",
                "util_pct": g.get("util_pct") or 0,
                "mem_used_mib": g.get("mem_used_mib") or 0,
                "mem_total_mib": g.get("mem_total_mib") or 0,
                "temp_c": g.get("temp_c") or 0,
                "power_w": g.get("power_w") or 0,
                "power_limit": g.get("power_limit") or 0,
            }
            for g in (snap.get("gpus") or [])
        ],
        "mem": {
            "total_gib": mem.get("total_gib") or 0.0,
            "used_gib": mem.get("used_gib") or 0.0,
            "avail_gib": mem.get("avail_gib") or 0.0,
            "swap_used_gib": mem.get("swap_used_gib") or 0.0,
            "hugepages_mib": mem.get("hugepages_mib") or 0.0,
        },
        "disk": {
            "read_mib_s": disk.get("read_mib_s") or 0.0,
            "write_mib_s": disk.get("write_mib_s") or 0.0,
            "io_pct": disk.get("io_pct") or 0.0,
            "top": [],
        },
        "net": {
            "rx_mib_s": net.get("rx_mib_s") or 0.0,
            "tx_mib_s": net.get("tx_mib_s") or 0.0,
        },
        "strata": {
            "engine": {
                "up": bool(engine.get("up")),
                "model_id": engine.get("model_id"),
                "state": engine.get("state") or "",
                "context": engine.get("context"),
                "parallel": engine.get("parallel"),
            },
            "monitor": None,
        },
    }
    if mon:
        work = mon.get("work") or {}
        rates = mon.get("rates") or {}
        record["strata"]["monitor"] = {
            "sampled_at": mon.get("sampled_at"),
            "rates": {
                "answer_tok_s": rates.get("answer_tok_s"),
                "prefill_tok_s": rates.get("prefill_tok_s"),
            },
            "work": {
                "active": work.get("active"),
                "slots": [
                    {
                        "slot": s.get("slot"),
                        "state": s.get("state"),
                        "tok_s": s.get("tok_s"),
                    }
                    for s in (work.get("slots") or [])
                ],
            },
        }
    return record


def history_points() -> list:
    """Compact chart history, oldest first."""
    return list(_HISTORY)


def _sse_frame(event: str, data) -> str:
    return f"event: {event}\ndata: {json.dumps(data, ensure_ascii=False)}\n\n"


class Hub:
    def __init__(self):
        self._subscribers: list[asyncio.Queue] = []
        self._loop: asyncio.AbstractEventLoop | None = None
        self._lock = threading.Lock()
        self._last_models = None
        self._thread: threading.Thread | None = None
        self._last_snap = None

    # -- last snapshot ---------------------------------------------------
    def last_snapshot(self) -> dict | None:
        """The newest broadcast snapshot — the same body the SSE `snapshot`
        event carries, at most one tick old. /api/state serves it instead of
        collecting a second time."""
        return self._last_snap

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
        global _last_err_log
        tick = 0.5          # seconds between snapshots (2 Hz)
        models_every = 5.0  # seconds between model-list polls
        last_models_poll = 0.0
        while True:
            t0 = time.monotonic()
            try:
                snap = collectors.collect_snapshot()
                snap = {"ts": time.time(), **snap}
                self._last_snap = snap
                _HISTORY.append(_compact(snap))
                self._broadcast("snapshot", snap)
            except Exception:
                # never kill the hub because of a bad collector, but never
                # swallow it silently either: a swallowed failure left the
                # history empty for minutes after a restart and the charts
                # opened with empty left halves
                now = time.monotonic()
                if now - _last_err_log > 10.0:
                    _last_err_log = now
                    _log.exception("snapshot collection failed")
            now = time.monotonic()
            if now - last_models_poll >= models_every:
                last_models_poll = now
                try:
                    dump = models_ctl.list_models()
                    if dump != self._last_models:
                        self._last_models = dump
                        self._broadcast("models", dump)
                except Exception:
                    # same throttle as the snapshot errors: a silently
                    # swallowed failure here left the `models` SSE stream
                    # stale with no trace in the log at all
                    err_now = time.monotonic()
                    if err_now - _last_err_log > 10.0:
                        _last_err_log = err_now
                        _log.exception("model list poll failed")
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
                # slow consumer: drop the OLDEST frame and enqueue the new
                # one — dropping the fresh frame (the old behaviour) left a
                # slow client chewing 30 stale snapshots (~15 s) behind
                # the live edge and it never caught up
                try:
                    q.get_nowait()
                except asyncio.QueueEmpty:
                    pass
                q.put_nowait(payload)


hub = Hub()
