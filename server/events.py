"""SSE hub: background thread collects a snapshot every config.TICK_SEC
(default 0.5 s = 2 Hz) and broadcasts to subscribers; also emits `models`
events when the model list changes.
"""
import asyncio
import collections
import json
import logging
import math
import threading
import time

import collectors
import config
import strata as models_ctl

from collectors import usage
from collectors._util import Throttled

_log = logging.getLogger("rig-web.hub")
# One error gate per failure source — snapshot collection, model-list
# polling, history projection. Separate gates are the point: a shared timer
# lets one source's errors mask another's cadence. Throttled measures from
# the last logged error; a blocked call leaves the stamp alone.
_snap_err_gate = Throttled(10.0)
_models_err_gate = Throttled(10.0)
_hist_err_gate = Throttled(10.0)

# Subscriber queue depth: snapshots coalesce (see Hub._offer), so a handful
# of slots is enough to ride out one slow byte write and still leave room
# for edge events.
_QUEUE_MAX = 4

# Concurrent SSE subscriber cap (audit cycle 1, B17/N17): a NAMED CONSTANT,
# not a config key. subscribe() refuses beyond it with the llm-hub shape —
# the app answers 503 {"error": "sse_clients_max"} (cf. llm-hub
# hub/internal/events/hub.go). The value mirrors the llm-hub default
# (SSEClientsMax = 64): a LAN kiosk/monitor fleet stays far below it; the
# cap exists to bound memory under a stuck or abusive client, not to meter
# ordinary use. Read at call time, so tests can shrink it.
SSE_CLIENTS_MAX = 64


class SseClientsMaxError(RuntimeError):
    """subscribe() refused: SSE_CLIENTS_MAX subscribers are already
    connected. The app answers 503 sse_clients_max (llm-hub shape)."""


# server-side chart history: a compact projection of every snapshot, so a
# freshly opened page draws full charts. The window is HISTORY_SEC seconds
# wide; the ring size is config.HISTORY_POINTS — the single validated formula
# in config.py, so a guard change there cannot diverge silently from this
# module. The client's widest window is 15 min plus a left-edge lead, so the
# default 20-min window keeps 15-min charts full on the left after a reload.
_HISTORY_MAX = config.HISTORY_POINTS
_HISTORY: collections.deque = collections.deque(maxlen=_HISTORY_MAX)

# every frame starts with its event name; the backpressure code tells a
# coalescable snapshot from a must-deliver edge event by this prefix
_SNAPSHOT_PREFIX = "event: snapshot\n"


def _safe_int(value):
    """int() that skips junk instead of raising: the monitor topology reaches
    us from the engine, and a string/None among the device indices would take
    the history point and the live SSE frame down with it."""
    try:
        return int(value)
    except (TypeError, ValueError):
        return None


def _compact(snap: dict) -> dict:
    """Chart-only projection of a snapshot (no slot tables, rings, topology)."""
    cpu = snap.get("cpu") or {}
    mem = snap.get("mem") or {}
    disk = snap.get("disk") or {}
    net = snap.get("net") or {}
    procs = snap.get("procs") or {}
    strata = snap.get("strata") or {}
    comfy = snap.get("comfy") or {}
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
                # a missing sensor reading stays None: `or 0` would flatten
                # the fields collected while nvidia-smi had no answer (engine
                # loading, driver hiccup) into real zeroes — the frontend
                # breaks the line on null
                "util_pct": g.get("util_pct"),
                "mem_used_mib": g.get("mem_used_mib"),
                "mem_total_mib": g.get("mem_total_mib"),
                "temp_c": g.get("temp_c"),
                "power_w": g.get("power_w"),
                "power_limit": g.get("power_limit"),
                # PCIe link throughput: NVML counters on NVIDIA, RSMI
                # (librocm_smi64) on AMD; None stays a gap. A card that never
                # answered any source has pcie_counters=false below and the UI
                # hides its PCIe charts instead of drawing an empty one
                "pcie_rx_mib_s": g.get("pcie_rx_mib_s"),
                "pcie_tx_mib_s": g.get("pcie_tx_mib_s"),
                # whether this card HAS a PCIe throughput source at all (the
                # UI hides the charts for a card that never answered)
                "pcie_counters": g.get("pcie_counters") is True,
            }
            for g in (snap.get("gpus") or [])
        ],
        "mem": {
            "total_gib": mem.get("total_gib") or 0.0,
            "used_gib": mem.get("used_gib") or 0.0,
            "avail_gib": mem.get("avail_gib") or 0.0,
            "swap_used_gib": mem.get("swap_used_gib") or 0.0,
            # None stays None: a missing reading is a gap on the chart,
            # not zero (the `or 0.0` flattened it like the sensor zeroes)
            "hugepages_mib": mem.get("hugepages_mib"),
        },
        "disk": {
            "read_mib_s": disk.get("read_mib_s") or 0.0,
            "write_mib_s": disk.get("write_mib_s") or 0.0,
            "io_pct": disk.get("io_pct") or 0.0,
            "top": [],
            "fs": disk.get("fs") or [],
        },
        "net": {
            "rx_mib_s": net.get("rx_mib_s") or 0.0,
            "tx_mib_s": net.get("tx_mib_s") or 0.0,
        },
        # the process table is a live-only readout (Dashboard reads it from
        # `latest`); keeping it out of every history point is what makes the
        # 2400-point ring affordable. The total stays for shape parity.
        "procs": {
            "top": [],
            "total": procs.get("total") or 0,
        },
        "strata": {
            "engine": {
                "up": bool(engine.get("up")),
                "known": engine.get("known"),
                "reason": engine.get("reason"),
                "model_id": engine.get("model_id"),
                "state": engine.get("state") or "",
                "context": engine.get("context"),
                "parallel": engine.get("parallel"),
            },
            "monitor": None,
        },
        # the ComfyUI run progress (WS-fed, see comfy.py): the ComfyUI tab's
        # progress chart is built from these points, so it survives a reload
        # like every other series
        "comfy": {"progress": comfy.get("progress")},
    }
    if mon:
        work = mon.get("work") or {}
        rates = mon.get("rates") or {}
        # the frontend sums PCIe io over the GPUs the engine runs (its
        # "engine devices" set); the compact history must carry the same
        # set per point, or the series changes meaning at the history/live
        # boundary: a history point without the set falls back to the whole
        # host while a live point falls back to the engine's devices. Same
        # precedence as the frontend's engineDeviceIndices()
        # The collector may already have resolved the engine's device set
        # (live frames); history points carry the same set so the PCIe series
        # keeps one meaning across the history/live boundary. Older payloads
        # without the field fall back to the topology chain.
        carried = mon.get("engine_devs")
        if isinstance(carried, list) and carried:
            engine_devs = [i for i in (_safe_int(d) for d in carried)
                           if i is not None]
        else:
            topo = mon.get("topology") or {}
            sel = topo.get("selected_devices") or []
            if sel:
                engine_devs = [i for i in (_safe_int(d) for d in sel)
                               if i is not None]
            else:
                engine_devs = [
                    i for i in (_safe_int(s.get("device_index"))
                                for s in (topo.get("stages") or [])
                                if isinstance(s, dict))
                    if i is not None
                ] or [
                    i for i in (_safe_int(d.get("index"))
                                for d in (mon.get("devices") or [])
                                if isinstance(d, dict))
                    if i is not None
                ]
        record["strata"]["monitor"] = {
            "sampled_at": mon.get("sampled_at"),
            "engine_devs": engine_devs or None,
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


def _stamp_loading(snap: dict) -> None:
    """Put the daemon's load guard onto the snapshot's engine block.

    The collectors do not import the control plane (collectors/strata.py
    carries a null `loading` for shape parity), so the hub — the only place
    that knows both sides — stamps the live guard state onto every snapshot
    it builds: the one it broadcasts, stores for history and serves via
    /api/state. loading_state() takes the control lock only briefly (the
    engine poll runs outside it), so the 2 Hz tick pays almost nothing."""
    engine = (snap.get("strata") or {}).get("engine")
    if isinstance(engine, dict):
        engine["loading"] = models_ctl.loading_state()


def history_points(window_s: float | None = None) -> list:
    """Compact chart history, oldest first. ``window_s`` (E-5 phase 3):
    the trailing slice within window_s seconds of the newest finite ts
    (``_slice_window``); None keeps the whole ring — the default
    contract of android/rig-web-kiosk/docs/API.md."""
    return _slice_window(list(_HISTORY), window_s)


# The trailing mean window of the kiosk's 30 s average series (user decision
# 2026-12-20, offload analysis: the server owns the ring, so it owns the
# mean).
_MEAN_WINDOW_S = 30.0


def _finite_or_none(value):
    if isinstance(value, bool):
        return None
    if isinstance(value, (int, float)) and math.isfinite(value):
        return float(value)
    return None


def _slice_window(points: list, window_s: float | None) -> list:
    """The trailing slice of a chronological ring within a time window
    (E-5 phase 3, android/rig-web-kiosk/docs/API.md «window_s»): the seed only needs its
    chart window, not the whole ring.

    The anchor is the newest finite ts in the ring — not wall-clock now:
    a stalled hub then answers with its freshest data instead of an empty
    window, and the slice stays deterministic under test. Points within
    ``[anchor - window_s, anchor]`` (inclusive) are kept; a point without
    a usable ts cannot be placed on the time axis and falls outside
    every window. ``window_s`` None or non-positive returns the list
    unchanged — the default contract is the full ring (the routes
    normalize junk to None before calling, the defense here keeps the
    events-level API lenient the same way)."""
    if window_s is None or window_s <= 0 or not points:
        return points
    anchor = None
    for p in reversed(points):
        t = _finite_or_none(p.get("ts"))
        if t is not None:
            anchor = t
            break
    if anchor is None:
        return []
    cutoff = anchor - window_s
    out = []
    for p in points:
        t = _finite_or_none(p.get("ts"))
        if t is not None and t >= cutoff:
            out.append(p)
    return out


def _point_answer(point: dict):
    """The point's answer rate, or None (a gap, not a zero)."""
    mon = (point.get("strata") or {}).get("monitor")
    rates = mon.get("rates") if isinstance(mon, dict) else None
    return _finite_or_none(rates.get("answer_tok_s")) \
        if isinstance(rates, dict) else None


def _point_pcie(point: dict):
    """rx+tx MiB/s over the engine device set. The set precedence is the
    web's engineDeviceIndices(): the point's engine_devs when carried, else
    every card. A card without both counters makes the point a gap."""
    mon = (point.get("strata") or {}).get("monitor") or {}
    devs = mon.get("engine_devs")
    use_devs = isinstance(devs, list) and len(devs) > 0
    total = 0.0
    seen = False
    for g in point.get("gpus") or []:
        if not isinstance(g, dict):
            continue
        if use_devs and (g.get("idx") or 0) not in devs:
            continue
        rx = _finite_or_none(g.get("pcie_rx_mib_s"))
        tx = _finite_or_none(g.get("pcie_tx_mib_s"))
        if rx is None or tx is None:
            return None
        total += rx + tx
        seen = True
    return total if seen else None


def _window_mean(values: list, times: list, i: int) -> float | None:
    """Trailing mean of the finite values with ts in (times[i]-30, times[i]]
    (the window grows from the left until it leaves the range; gaps skipped,
    an all-gap window is a gap)."""
    t_i = _finite_or_none(times[i]) if i < len(times) else None
    if t_i is None:
        return None
    s = 0.0
    n = 0
    for j in range(i, -1, -1):
        t = _finite_or_none(times[j])
        if t is None or t_i - t > _MEAN_WINDOW_S:
            break
        v = values[j]
        if v is not None:
            s += v
            n += 1
    return (s / n) if n else None


def _ring_series(points: list):
    ts = [p.get("ts") for p in points]
    return ([_point_answer(p) for p in points],
            [_point_pcie(p) for p in points], ts)


def kiosk_history(window_s: float | None = None) -> list:
    """The kiosk seed history: the chart ring minus the dead core grid
    (the kiosk dashboard removed the cores card — cores_pct was 30-40% of
    the seed payload for nothing) and plus the trailing 30 s means baked
    into each point's rates block. Nested blocks are rebuilt, never
    mutated: the ring stays owned by the hub.

    ``window_s`` (E-5 phase 3, android/rig-web-kiosk/docs/API.md): return only the trailing
    slice within window_s seconds of the newest finite ts. The means are
    computed over the FULL ring before the slice, so every returned
    point carries exactly the mean of the full response — the window
    never truncates a mean's 30 s look-back."""
    points = list(_HISTORY)
    ans, pcie, ts = _ring_series(points)
    out = []
    for i, point in enumerate(points):
        p = dict(point)
        cpu = dict(p.get("cpu") or {})
        cpu.pop("cores_pct", None)
        p["cpu"] = cpu
        strata = dict(p.get("strata") or {})
        mon = strata.get("monitor")
        if isinstance(mon, dict):
            mon = dict(mon)
            rates = dict(mon.get("rates") or {})
            # a gap on the current point gaps the mean with it: the mean
            # line breaks together with the raw series instead of surviving
            # on stale window values
            rates["answer_mean_30s"] = \
                _window_mean(ans, ts, i) if ans[i] is not None else None
            rates["pcie_mean_30s"] = \
                _window_mean(pcie, ts, i) if pcie[i] is not None else None
            mon["rates"] = rates
            strata["monitor"] = mon
        p["strata"] = strata
        out.append(p)
    return _slice_window(out, window_s)


def current_means_30s() -> dict:
    """The live trailing 30 s means for the kiosk state's rates block
    (the newest ring point is the current reading)."""
    points = list(_HISTORY)
    if not points:
        return {"answer_mean_30s": None, "pcie_mean_30s": None}
    ans, pcie, ts = _ring_series(points)
    i = len(points) - 1
    return {"answer_mean_30s":
            _window_mean(ans, ts, i) if ans[i] is not None else None,
            "pcie_mean_30s":
            _window_mean(pcie, ts, i) if pcie[i] is not None else None}


def finite_json(obj):
    """NaN/Inf must not reach the wire as JSON literals: a browser's
    JSON.parse rejects them and the SSE channel dies silently. A collector
    bug that produces one gets nulled and logged, not broadcast."""
    if isinstance(obj, float):
        return obj if math.isfinite(obj) else None
    if isinstance(obj, dict):
        return {k: finite_json(v) for k, v in obj.items()}
    if isinstance(obj, (list, tuple)):
        return [finite_json(v) for v in obj]
    return obj


def _sse_frame(event: str, data) -> str:
    try:
        payload = json.dumps(data, ensure_ascii=False, allow_nan=False)
    except ValueError:
        _log.warning("sse %s frame contained non-finite numbers, nulled", event)
        payload = json.dumps(finite_json(data), ensure_ascii=False)
    return f"event: {event}\ndata: {payload}\n\n"


def models_payload() -> dict:
    """The /api/models body: the model list plus its rolling speed windows.

    One serializer for the REST endpoint and the hub's models event, so the
    two can never drift apart. A journal failure degrades the speeds to []
    (the chips stay silent), never the whole payload; a broken model list
    propagates — the REST handler answers the empty shape, the poller logs
    through its own gate."""
    body = models_ctl.list_models()
    try:
        body["speeds"] = usage.get_speeds()
    except Exception:
        body["speeds"] = []
    return body


class Hub:
    def __init__(self):
        self._subscribers: list[asyncio.Queue] = []
        self._loop: asyncio.AbstractEventLoop | None = None
        self._lock = threading.Lock()
        # the models list view drives change detection (the event contract is
        # «when the list changes»); the payload adds the speeds, which move
        # on every poll and must not re-fire the event
        self._last_models = None
        self._last_models_payload = None
        self._thread: threading.Thread | None = None
        self._models_thread: threading.Thread | None = None
        self._last_snap = None
        # per-thread stop events: a restart must not leave a surviving thread
        # orphaned on the old event — every thread gets its own.
        self._tick_stop: threading.Event | None = None
        self._models_stop: threading.Event | None = None
        # legacy hook: set by stop() for an external observer
        self._stop: threading.Event | None = None

    # -- last snapshot ---------------------------------------------------
    def last_snapshot(self) -> dict | None:
        """The newest broadcast snapshot — the same body the SSE `snapshot`
        event carries, at most one tick old. /api/state serves it instead of
        collecting a second time."""
        return self._last_snap

    # -- subscription --------------------------------------------------
    def subscriber_count(self) -> int:
        """Current subscriber count (under the hub lock). The SSE endpoint
        reads this BEFORE the stream starts, so a full hub can answer 503
        while the status is still changeable."""
        with self._lock:
            return len(self._subscribers)

    def subscribe(self) -> asyncio.Queue:
        q: asyncio.Queue = asyncio.Queue(maxsize=_QUEUE_MAX)
        # the same lock as unsubscribe(): a subscriber is either registered and
        # seeded or not registered at all, never half-way. (Both calls come
        # from the event loop, but the lock keeps that independent of the
        # caller's threading.)
        with self._lock:
            if len(self._subscribers) >= SSE_CLIENTS_MAX:
                # B17/N17: the cap binds HERE — the single registration
                # point — so the count can never exceed it, even when the
                # endpoint's pre-check raced a concurrent subscriber.
                raise SseClientsMaxError(
                    f"too many concurrent SSE clients (cap {SSE_CLIENTS_MAX})")
            self._subscribers.append(q)
            seeds = (("snapshot", self._last_snap),
                     ("models", self._last_models_payload))
        # seed a fresh subscriber with the newest snapshot and the latest model
        # payload: the snapshot so the UI does not sit on its "connecting"
        # placeholder for half a second until the next tick, the models payload
        # so clients do not have to wait for the next change event
        for event, data in seeds:
            if data is None:
                continue
            try:
                q.put_nowait(_sse_frame(event, data))
            except asyncio.QueueFull:
                # unreachable today (maxsize=4, two seeds, no await between
                # the puts): kept as a guard so a future seed/maxsize change
                # degrades to a dropped seed instead of breaking subscribe()
                break
        return q

    def unsubscribe(self, q: asyncio.Queue) -> None:
        with self._lock:
            if q in self._subscribers:
                self._subscribers.remove(q)

    # -- background loops -----------------------------------------------
    def start(self, loop: asyncio.AbstractEventLoop) -> None:
        """Start the collector threads; idempotent.

        A second lifespan (a dev reload, a test that builds the app twice)
        must not spawn a second collector thread: two nvidia-smi forks per
        tick and every snapshot appended to _HISTORY twice."""
        to_start: list[threading.Thread] = []
        with self._lock:
            self._loop = loop
            tick_alive = (self._thread is not None
                          and self._thread.is_alive()
                          and self._tick_stop is not None
                          and not self._tick_stop.is_set())
            models_alive = (self._models_thread is not None
                            and self._models_thread.is_alive()
                            and self._models_stop is not None
                            and not self._models_stop.is_set())
            if tick_alive and models_alive:
                return
            if not tick_alive:
                if self._tick_stop is not None:
                    self._tick_stop.set()
                # what was collected before a (re)start belongs to another
                # process state (uptime, engine) and would draw a jump
                self._tick_stop = threading.Event()
                _HISTORY.clear()
                self._thread = threading.Thread(
                    target=self._run, args=(self._tick_stop,), daemon=True,
                    name="rig-web-events")
                to_start.append(self._thread)
            if not models_alive:
                if self._models_stop is not None:
                    self._models_stop.set()
                self._models_stop = threading.Event()
                self._models_thread = threading.Thread(
                    target=self._run_models, args=(self._models_stop,),
                    daemon=True, name="rig-web-models")
                to_start.append(self._models_thread)
            self._stop = threading.Event()
        for t in to_start:
            t.start()

    def stop(self) -> None:
        """Stop the collector threads; idempotent and safe on a hub that was
        never started.

        Synchronous on purpose: the lifespan teardown calls it from the event
        loop and must not hand back a half-dead hub. The stop event wakes both
        loops out of their waits (they never sleep blindly), the join gives a
        slow collector up to 2 s to finish, and a thread that overruns is left
        as a daemon — it sees the event on its next loop and exits by itself.
        """
        with self._lock:
            events = [e for e in (self._tick_stop, self._models_stop)
                      if e is not None]
            threads = [t for t in (self._thread, self._models_thread)
                       if t is not None]
            legacy = self._stop
            self._loop = None
            # no subscriber may survive a stopped app, and the next lifespan
            # must not seed a stale snapshot from the previous process state
            self._subscribers.clear()
            self._last_snap = None
            self._last_models = None
            self._last_models_payload = None
            self._thread = None
            self._models_thread = None
        if legacy is not None:
            legacy.set()
        for event in events:
            event.set()
        current = threading.current_thread()
        for t in threads:
            if t is not current:
                t.join(2.0)

    def _run(self, stop: threading.Event) -> None:
        tick = config.TICK_SEC  # seconds between snapshots (default 2 Hz)
        while not stop.is_set():
            t0 = time.monotonic()
            try:
                snap = collectors.collect_snapshot()
                snap = {"ts": time.time(), **snap, "build": config.BUILD}
                # the hub is the only place that knows both sides — the
                # collectors (which do not see the control plane) and the
                # load guards: it stamps the live guard onto the engine block
                # before the snapshot is stored, broadcast and served.
                _stamp_loading(snap)
                if stop.is_set():
                    break
                self._last_snap = snap
                # the history point is chart-only dressing: a projection that
                # fails must cost the point, not the frame — inside the outer
                # try it would also swallow the live SSE broadcast
                try:
                    _HISTORY.append(_compact(snap))
                except Exception:
                    if _hist_err_gate.allow():
                        _log.exception("history projection failed")
                self._broadcast("snapshot", snap)
            except Exception:
                # never kill the hub because of a bad collector, but never
                # swallow it silently either: log it (throttled) so the
                # failures stay visible
                if _snap_err_gate.allow():
                    _log.exception("snapshot collection failed")
            # keep the tick cadence even if a collector was slow; waiting on
            # the stop event instead of sleeping keeps shutdown immediate
            stop.wait(max(0.05, tick - (time.monotonic() - t0)))

    def _run_models(self, stop: threading.Event) -> None:
        """Model-list poller on its own thread.

        The poll is an HTTP call to the engine (~1 s timeout) plus a starter
        directory scan; inline on the tick thread it would punch holes into
        the 2 Hz snapshot row whenever the engine was slow or down.
        """
        poll_every = config.MODELS_POLL_SEC  # seconds between model-list polls
        while not stop.is_set():
            try:
                payload = models_payload()
                if stop.is_set():
                    break
                # change detection stays on the list view: speeds move on
                # every poll and the event contract is «when the list
                # changes» — comparing the full payload would fire an event
                # on every poll. The cached seed payload, however, must stay
                # fresh: a new subscriber gets the latest speeds even when
                # no event was fired for them.
                view = {k: v for k, v in payload.items() if k != "speeds"}
                self._last_models_payload = payload
                if view != self._last_models:
                    self._last_models = view
                    self._broadcast("models", payload)
            except Exception:
                # same throttle as the snapshot errors, but a separate gate:
                # a shared timer would let a snapshot error mask a poll error
                if _models_err_gate.allow():
                    _log.exception("model list poll failed")
            stop.wait(poll_every)

    def _broadcast(self, event: str, data) -> None:
        loop = self._loop
        if loop is None or loop.is_closed():
            return
        # call_soon_threadsafe instead of run_coroutine_threadsafe: _put has no
        # awaits, so it is handed to the loop directly — no coroutine object,
        # no future to pile up on a stalled loop, and a raising _put reaches
        # the loop's exception handler instead of vanishing.
        try:
            loop.call_soon_threadsafe(self._put, event, data)
        except RuntimeError:
            pass  # the loop closed between the is_closed() check and the call

    def _put(self, event: str, data) -> None:
        payload = _sse_frame(event, data)
        for q in list(self._subscribers):
            self._offer(q, payload, event)

    def _offer(self, q: asyncio.Queue, payload: str, event: str) -> None:
        """Enqueue with backpressure that keeps a slow client's view usable.

        * `snapshot` coalesces: on a full queue the OLDEST queued snapshot goes,
          so the client always holds the newest frames instead of chewing a
          stale backlog;
        * edge events (`models`) are never silently lost: they evict an oldest
          snapshot first, and when the queue holds nothing but edge events the
          oldest of those is replaced by the newest.
        """
        try:
            q.put_nowait(payload)
            return
        except asyncio.QueueFull:
            pass
        # no awaits below, and only the event loop touches this queue: draining,
        # editing and refilling cannot race another producer
        frames: list[str] = []
        while True:
            try:
                frames.append(q.get_nowait())
            except asyncio.QueueEmpty:
                break
        if event == "snapshot":
            for i, frame in enumerate(frames):
                if frame.startswith(_SNAPSHOT_PREFIX):
                    del frames[i]           # drop the stalest snapshot
                    frames.append(payload)
                    break
            # else: the queue is full of edge events only — this snapshot is
            # the one to lose, the next one is 500 ms away
        else:
            made_room = False
            for i, frame in enumerate(frames):
                if frame.startswith(_SNAPSHOT_PREFIX):
                    del frames[i]           # make room for the edge event
                    made_room = True
                    break
            if not made_room and frames:
                frames.pop(0)               # oldest edge event, newest wins
            frames.append(payload)
        for frame in frames:
            q.put_nowait(frame)


hub = Hub()
