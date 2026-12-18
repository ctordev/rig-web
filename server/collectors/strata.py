"""Strata engine collector: /v1/models poll + /v1/telemetry snapshot + /metrics live.

The telemetry snapshot is refreshed by a background thread at 1 Hz (a direct
GET to the engine's own versioned endpoint), so slot/queue/rate data is never
more than ~1 s stale while the SSE hub keeps its 2 Hz cadence. The /metrics
`live` block is polled in the same tick and published as `monitor.live`: it is
the only place the engine reports per-operation progress (prompt_read,
generated, tok_s) for a slot-less (parallel=0) model, whose /v1/telemetry
requests stay in state «admitted» with no counters. Degrades gracefully: if the
engine does not answer -> engine.up=false, monitor=null, no exception escapes.
"""
import errno
import json
import logging
import math
import socket
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

import config
import fakes

_log = logging.getLogger("rig-web.collectors.strata")

_MONITOR_REFRESH_SEC = 1.0   # background refresh period
# Worst-case serial poll time is models (1.0) + telemetry (1.5) + metrics
# (1.5).  A cache exactly at that sum is still being refreshed by a healthy
# worker; keep a margin so a slow but live source is not mistaken for stale.
_MONITOR_TIMEOUT_SUM = 1.0 + 1.5 + 1.5
_MONITOR_STALE_SEC = _MONITOR_TIMEOUT_SUM + 1.0
_MONITOR_CACHE = {"ts": 0.0, "data": None, "live": None}
# _MONITOR_LOCK makes cache reads/swaps atomic; _MONITOR_FETCH_LOCK serialises
# the cold request path against the worker so an older response cannot
# overwrite a newer one.
_MONITOR_LOCK = threading.Lock()
_MONITOR_FETCH_LOCK = threading.Lock()
# {request id: slot} accumulated from every telemetry sample: the engine drops
# a request from its telemetry the moment it finishes and the /metrics history
# record carries no slot, so the slot a request ran on can only be caught
# while it runs — and short requests live well under the usage ledger's 5 s
# tick. The 1 Hz sample cadence here catches them; the ledger reads the map
# when a finished request's history record lands (usage.slot_map below).
_SLOT_MAP: dict = {}
_SLOT_MAP_LOCK = threading.Lock()
_SLOT_MAP_CAP = 4000      # bound the map: drop the oldest entries past it
# The engine wrapper gates rates.answer_tok_s (= live.tok_s) on the state of
# the MOST RECENTLY started request: while it is still reading its prompt the
# field is null even when every other slot decodes at full speed, and the
# chart zero-fills the null. Strata's own TUI derives the aggregate instead
# from the delta of rates.output_tokens_server_counter between consecutive
# samples; same trick here: _RATE_PREV holds the previous sample,
# _note_answer_rate() folds each new telemetry snapshot into rates.answer_tok_s.
_RATE_PREV: dict | None = None
_RATE_MAX_DT_S = 30.0
# /metrics `live` fields the progress card shows: the operation's phase, its
# prefill and generation counters, and the live speeds
_LIVE_KEYS = (
    "state", "phase", "queued", "running", "prompt_tokens", "prompt_read",
    "prompt_total", "generated", "max_tokens", "elapsed_s", "tok_s",
    "tok_s_mean", "prefill_tok_s_mean", "reused",
)
_threads_lock = threading.Lock()
_threads_started = False
# the two poller threads, kept so a failed start can be retried without
# duplicating the one that did start
_engine_thread: threading.Thread | None = None
_monitor_thread: threading.Thread | None = None
# the hub ticks at 2 Hz: one engine poll per second is plenty
_ENGINE_CACHE_SEC = 1.0
# Without an age check a dead poller (or a machine-wide stall) would freeze
# the engine block in the UI forever — a stale «up» feeding start/stop
# decisions. Past this age the tick reports the state as unknown (known=False),
# like the monitor cache's _MONITOR_STALE_SEC. Generous on purpose: a healthy
# poller refreshes at least every _ENGINE_CACHE_SEC + one 1 s poll timeout.
_ENGINE_STALE_SEC = 5.0
# a failing poller must leave a trace but not flood the log (the usage.py
# throttle): one traceback per _ENGINE_LOG_SEC
_ENGINE_LOG_SEC = 30.0
_last_engine_err_log = 0.0
_last_engine_stale_log = 0.0
# One traceback per _ENGINE_LOG_SEC, the same throttle as the engine poller:
# a dead monitor must leave a trace, not flood the log.
_last_worker_err_log = 0.0
# guards the engine/parallel caches; never held across network or file I/O
_ENGINE_LOCK = threading.Lock()
_ENGINE_CACHE = {"ts": 0.0, "data": None}
# `parallel` the model's starter config declares, keyed by model id:
# /v1/models does not report it for slot-less models. Resolved once per
# model, but the entries expire: a config edited on the rig must reach the
# Strata tab without a service restart.
_PARALLEL_CACHE: dict = {}
_PARALLEL_CACHE_SEC = 30.0


def _fake():
    # The engine snapshot is derived from the shared fake fixtures (fakes.py)
    # so it cannot drift from the model list. The monitor block mirrors the
    # full MonitorSnapshot shape (types in web/src/api.ts): the fake UI
    # exercises the same fields the real /v1/telemetry carries.
    t = time.time()
    util = 60.0 + 30.0 * math.sin(t / 7.0)
    cur = fakes.fake_current()
    boot = t - (t % 3600.0)
    queued = int(abs(math.sin(t / 21.0)) * 3)
    generated = int(t * 40 % 900)
    slots = [
        {"slot": i, "state": "busy" if i == 0 else "idle",
         "request_id": "fake-req-1" if i == 0 else None,
         "held_tokens": 128 if i == 0 else 0,
         "prompt_tokens": 1024 if i == 0 else 0,
         "prompt_read": 1024 if i == 0 else 0,
         "generated": generated if i == 0 else 0,
         "elapsed_s": round(t % 24.0, 1) if i == 0 else 0.0,
         "tok_s": round(util * (0.5 + 0.5 * math.sin(t / 3.0 + i)), 1)
         if i == 0 else 0.0}
        for i in range(4)
    ]
    active = sum(1 for s in slots if s["state"] == "busy")
    return {"strata": {
        "engine": {
            "up": True,
            "known": True,
            "reason": "ok",
            "model_id": cur["id"],
            "state": "loaded",
            "context": cur["context"],
            "parallel": cur["parallel"],
            "port": config.ENGINE_PORT,
            # fake mode never guards a load: the key is here for shape parity
            "loading": None,
        },
        "monitor": {
            # the real telemetry carries it and events._compact projects it
            # into the history; the fake has to as well or the shape diverges
            "schema_version": 1,
            "source": "fake",
            "sampled_at": t,
            "instance": {
                "id": "fake-engine",
                "boot_time": boot,
                "uptime_s": int(t - boot),
                "server": "strata-fake",
                "state": "ready",
            },
            "model": {"id": cur["id"], "loaded": True,
                      "context": cur["context"],
                      "parallel": cur["parallel"]},
            "work": {
                "slots_requested": 4,
                "slots_effective": 4,
                "active": active,
                "queued": queued,
                "waiting": 0,
                "outside_slots": 0,
                "groups": 1,
                "occupied_slots": active,
                "max_queue": 16,
                "admission_limit": 8,
                "admission_reserved": 0,
                "admission_rejected": 0,
                "oldest_queue_s": None,
                "queue_timeout_s": 300.0,
                "queue_timeouts": 0,
                "client_disconnect_cancels": 0,
                "slots": slots,
                "requests": [{
                    "id": "fake-req-1",
                    "state": "decoding",
                    "slot": 0,
                    "group": 0,
                    "replica": 0,
                    "prompt_tokens": 1024,
                    "prompt_read": 1024,
                    "generated": generated,
                    "first_engine_token_s": 0.1,
                    "queued_at": t - 5.0,
                    "admitted_at": t - 4.8,
                }],
            },
            # the engine's /metrics `live` block, the progress card's source
            "live": {
                "state": "generating", "phase": "generating", "queued": queued,
                "running": 1, "prompt_tokens": 1024, "prompt_read": 1024,
                "prompt_total": 1024, "generated": generated, "max_tokens": 900,
                "elapsed_s": round(t % 24.0, 1), "tok_s": round(util, 1),
                "tok_s_mean": round(util * 0.95, 1),
                "prefill_tok_s_mean": 1800.0, "reused": 700, "ts": t,
            },
            "rates": {
                "answer_tok_s": round(util, 1),
                "answer_window_s": 5.0,
                "prefill_tok_s": 1800.0,
                "output_tokens_server_counter": int(t * 40) + 400,
            },
            "topology": {
                "mode": "split",
                "configured_split": "1:1",
                "selected_devices": [0, 1],
                "resolved": True,
                "stages": [
                    {"stage": 0, "layer_start": 0, "layer_end": 15,
                     "engine_ordinal": 0, "device_index": 0},
                    {"stage": 1, "layer_start": 16, "layer_end": 31,
                     "engine_ordinal": 1, "device_index": 1},
                ],
                "source": "fake",
            },
            "devices": [
                {"index": i, "name": "V100-SXM2-32GB",
                 # MonitorDevice.mem_* are bytes (the UI formats GiB)
                 "mem_used": int((16000 + 8000 * (0.5 + 0.5 * math.sin(t / 23.0 + i))) * 2**20),
                 "mem_total": 32768 * 2**20,
                 "util": round(max(0.0, 50.0 + 40.0 * math.sin(t / 9.0 + i * 1.3)), 1),
                 "temp": int(65 + 12 * math.sin(t / 37.0 + i)),
                 "power": round(180.0 + 90.0 * (0.5 + 0.5 * math.sin(t / 13.0 + i)), 1),
                 "power_limit": 300,
                 "pcie_gen": 3, "pcie_gen_max": 3,
                 "pcie_width": 16, "pcie_width_max": 16}
                for i in range(2)
            ],
            "engine_devs": [0, 1],
            "ram": {"used": int(70 * 2**30), "total": int(125 * 2**30)},
            "recent": [
                {"id": f"fake-recent-{i}", "time": t - (i + 1) * 17.0,
                 "duration_s": round(2.0 + i * 0.7, 1),
                 "finish": "error" if i == 2 else "stop",
                 "prompt_tokens": 900 + i * 10, "reused": 700,
                 "output_tokens": 120 + i, "prompt_ms": 500.0 + i * 20,
                 "decode_ms": 1500.0 + i * 100,
                 "first_engine_token_s": 0.2}
                for i in range(3)
            ],
            "totals": {
                "since": boot,
                "requests": int(t // 7) % 100000 + 3,
                "prompt_tokens": int(t * 13) % 10000000 + 3000,
                "output_tokens": int(t * 40) + 400,
            },
            "activity": {
                "available": True,
                "last_seq": int(t) % 100000,
                "events": [],
            },
        },
    }}


def _engine_result(*, up: bool, known: bool, reason: str,
                   model_id: str = "", state: str = "down",
                   context: int = 0, parallel: int = 0) -> dict:
    """Engine state: every answer carries up/known/reason and identity."""
    return {
        "up": bool(up),
        "known": bool(known),
        "reason": reason,
        "model_id": model_id,
        "state": state,
        "context": context,
        "parallel": parallel,
        "port": config.ENGINE_PORT,
    }


def _engine_failure(reason: str) -> dict:
    # known=False means "do not make a destructive decision on this answer":
    # only ECONNREFUSED proves that nothing is listening on the port. `state`
    # stays coarse; `known`/`reason` carry the distinction.
    return _engine_result(up=False, known=False, reason=reason, state="down")


def _as_int(value) -> int:
    try:
        return int(value or 0)
    except (TypeError, ValueError, OverflowError):
        return 0


def _error_chain(exc: BaseException):
    """The exception plus urllib's nested ``reason``/cause chain.

    ``URLError.reason`` is often a plain string; it is evidence for the text
    checks below, not an exception to descend into.
    """
    seen = set()
    cur: BaseException | None = exc
    while cur is not None and id(cur) not in seen:
        seen.add(id(cur))
        yield cur
        nxt = getattr(cur, "reason", None)
        if not isinstance(nxt, BaseException):
            nxt = getattr(cur, "__cause__", None) or getattr(cur, "__context__", None)
        cur = nxt if isinstance(nxt, BaseException) else None


def _is_timeout(exc: BaseException) -> bool:
    for cur in _error_chain(exc):
        if isinstance(cur, (TimeoutError, socket.timeout)):
            return True
        if getattr(cur, "errno", None) == errno.ETIMEDOUT:
            return True
    text = str(exc).lower()
    return "timed out" in text or "timeout" in text


def _is_conn_refused(exc: BaseException) -> bool:
    for cur in _error_chain(exc):
        if isinstance(cur, ConnectionRefusedError):
            return True
        if getattr(cur, "errno", None) == errno.ECONNREFUSED:
            return True
    text = str(exc).lower()
    return ("connection refused" in text or "errno 111" in text
            or "winerror 10061" in text)


def _poll_engine():
    """GET /v1/models with a short timeout, cached for 1 s. Engine dict.

    Returns a copy on both the hit and the miss: the cached object is shared
    by every caller, so no consumer may patch it in place. The cache stamp is
    taken *after* the HTTP request finishes (stamping before it would make a
    slow answer look fresher than it was).
    """
    now = time.monotonic()
    with _ENGINE_LOCK:
        data = _ENGINE_CACHE["data"]
        if data is not None and now - _ENGINE_CACHE["ts"] < _ENGINE_CACHE_SEC:
            return dict(data)
    result = _poll_engine_fresh()   # the poll itself runs outside the lock
    finished = time.monotonic()
    with _ENGINE_LOCK:
        if _ENGINE_CACHE["data"] is None or finished >= _ENGINE_CACHE["ts"]:
            _ENGINE_CACHE.update(ts=finished, data=result)
    return dict(result)


def _poll_engine_fresh():
    """Uncached /v1/models poll implementing the known/reason contract.

    The cache's age check lives in the cache readers (_engine_snapshot /
    _poll_engine): this path never serves cached data, so it cannot go stale
    — every failure mode below already answers known=False (or a proven
    ECONNREFUSED down), the same shape a stale cache degrades to."""
    try:
        req = urllib.request.Request(config.STRATA_API, method="GET")
        with urllib.request.urlopen(req, timeout=1.0) as resp:
            # no status >= 400 check here: urlopen raises HTTPError for every
            # 4xx/5xx before returning (handled below), so a response object
            # only ever carries a 2xx/3xx status
            raw = resp.read()
    except urllib.error.HTTPError:
        # the port answered, but not with a usable model listing (5xx, or an
        # unexpected 4xx): the engine state is not proven either way
        return _engine_failure("bad_response")
    except (urllib.error.URLError, TimeoutError, socket.timeout, OSError) as exc:
        if _is_timeout(exc):
            return _engine_failure("timeout")
        if _is_conn_refused(exc):
            return _engine_result(up=False, known=True, reason="down",
                                  state="down")
        return _engine_failure("error")
    except Exception:
        # bad URL/configuration or another local failure: not an engine answer
        return _engine_failure("error")

    try:
        text = raw.decode("utf-8") if isinstance(raw, bytes) else str(raw)
        payload = json.loads(text)
    except (ValueError, UnicodeError):
        # invalid UTF-8 / JSON is a bad answer, not a network failure
        return _engine_failure("bad_response")
    except Exception:
        return _engine_failure("bad_response")

    if not isinstance(payload, dict):
        return _engine_failure("bad_response")
    models = payload.get("data")
    if not isinstance(models, list):
        return _engine_failure("bad_response")
    if not models:
        # a valid empty list is a live engine with no registered model
        return _engine_result(up=True, known=True, reason="ok",
                              model_id="", state="unknown")
    m = models[0]
    if not isinstance(m, dict):
        return _engine_failure("bad_response")
    status = m.get("status")
    state = ((status.get("value") if isinstance(status, dict) else None)
             or m.get("state") or "loaded")
    context = (m.get("max_context_length") or m.get("context_length")
               or m.get("context") or 0)
    parallel = m.get("n_parallel") or m.get("parallel") or 0
    return _engine_result(
        up=True, known=True, reason="ok",
        model_id=str(m.get("id") or ""), state=str(state),
        context=_as_int(context), parallel=_as_int(parallel),
    )


def _engine_snapshot() -> dict:
    """The engine block for the hub tick: the cache only, never inline I/O.

    A poll in the tick thread would cost the full 1.0 s timeout on nearly
    every tick whenever the engine is silent (model load, restart, RAM
    pressure), so the poller thread pays that timeout instead; the tick takes
    whatever the cache holds, at most one poll-cycle stale. Only the very
    first call fetches inline so the first frame is not empty — a stopped
    engine refuses instantly.

    The cache is age-checked (_ENGINE_STALE_SEC): past the age the block
    reports the state as unknown (known=False) instead of a frozen answer.
    """
    _ensure_threads()
    global _last_engine_stale_log
    with _ENGINE_LOCK:
        data = _ENGINE_CACHE["data"]
        if data is not None:
            age = time.monotonic() - _ENGINE_CACHE["ts"]
            if age <= _ENGINE_STALE_SEC:
                return dict(data)
            # the poller has been silent too long: the cached answer is no
            # longer evidence of anything. Report unknown rather than a
            # confident down — only a live ECONNREFUSED proves the engine is
            # stopped. No inline poll here (see the docstring); the poller's
            # recovery refreshes the cache and the block goes known again on
            # its own.
            now = time.monotonic()
            if now - _last_engine_stale_log > _ENGINE_LOG_SEC:
                _last_engine_stale_log = now
                _log.warning(
                    "engine cache is %.0f s old (poller silent?): reporting "
                    "the engine state as unknown", age)
            return _engine_failure("stale")
    return _poll_engine()          # cold start only


def _engine_loop(stop_event: threading.Event | None = None) -> None:
    """Refresh the engine block off the hub tick, every _ENGINE_CACHE_SEC.

    stop_event is for tests: the production thread lives with an event no
    one ever sets (the daemon dies with the process), while a test loop can
    be stopped instead of left spinning after the test."""
    global _last_engine_err_log
    stop = stop_event if stop_event is not None else threading.Event()
    while not stop.is_set():
        t0 = time.monotonic()
        try:
            result = _poll_engine_fresh()
            finished = time.monotonic()
            with _ENGINE_LOCK:
                # the same order rule as _poll_engine: an older response
                # must not overwrite a newer one (a control-path fetch races)
                if _ENGINE_CACHE["data"] is None or finished >= _ENGINE_CACHE["ts"]:
                    _ENGINE_CACHE.update(ts=finished, data=result)
        except Exception:
            # never swallow a poller failure silently: a dead thread would
            # freeze the engine block with no trace (the age check in
            # _engine_snapshot is the second line of defence). One traceback
            # per _ENGINE_LOG_SEC, the usual throttle.
            now = time.monotonic()
            if now - _last_engine_err_log > _ENGINE_LOG_SEC:
                _last_engine_err_log = now
                _log.exception("engine poller failed")
        stop.wait(max(0.05, _ENGINE_CACHE_SEC - (time.monotonic() - t0)))


def _conf_for_model(model_id):
    """Config path of the running model, via the parsed starter list (read-only).

    The starter text often names the model only inside the config (and the path goes
    through a shell variable), so the search goes through strata_scan.find_model,
    which resolves model_name/config properly. strata_scan is the data plane — it
    reads the starter directory and knows nothing about the control plane's
    guards. The import stays lazy so a broken scan degrades to no
    parallel hint instead of breaking the collector's import."""
    if not model_id:
        return None
    try:
        import strata_scan
        item = strata_scan.find_model(model_id)
        if item and item.get("config"):
            p = Path(config.STRATA_DIR) / item["config"]
            if p.is_file():
                return str(p)
    except Exception:
        pass
    return None


def _config_field(conf, key):
    """A top-level field of the config JSON (0 when missing/unreadable)."""
    if not conf:
        return 0
    try:
        return int(json.loads(Path(conf).read_text()).get(key) or 0)
    except Exception:
        return 0


def _scan_parallel(model_id: str) -> int:
    """Slot count of the model from the parsed starter list (0 when unknown).

    The list applies the same priority as the settings API and the Models
    tab: an explicit --parallel in args wins over the top-level fields
    (n_parallel is the old spelling), so a model whose slots come from args
    or n_parallel no longer looks slot-less. When the list does not resolve
    the model, the old path remains: the top-level «parallel» field of the
    config itself."""
    if not model_id:
        return 0
    try:
        import strata_scan
        item = strata_scan.find_model(model_id)
        if item is not None:
            return _as_int(item.get("parallel"))
    except Exception:
        pass
    return _config_field(_conf_for_model(model_id), "parallel")


def _declared_parallel(model_id: str) -> int:
    """Slots the model's starter config declares (0 when unknown).

    /v1/models reports no `parallel` for slot-less models, so collect() fills
    it in from the config JSON. The lookup walks the starter list and reads
    the file — cached per model id (ids come from the engine's own list, a
    handful), it runs once per model per TTL window instead of once per
    second, yet a config edit on the rig surfaces within _PARALLEL_CACHE_SEC.

    The value comes from the parsed starter list (_scan_parallel): the
    top-level «parallel» field alone says nothing about --parallel in args
    or n_parallel, so slot-carrying models there got a false «no slots»."""
    if not model_id:
        return 0
    now = time.monotonic()
    with _ENGINE_LOCK:
        hit = _PARALLEL_CACHE.get(model_id)
        if hit is not None and now - hit[0] < _PARALLEL_CACHE_SEC:
            return hit[1]
    par = _scan_parallel(model_id)
    with _ENGINE_LOCK:
        _PARALLEL_CACHE[model_id] = (now, par)
    return par


def _fetch_telemetry():
    """GET /v1/telemetry — the engine's versioned telemetry endpoint (schema 1).

    The same sanitized snapshot monitor.sh wraps (monitor.sh prefers this
    endpoint itself); a direct GET skips the shell+python startup (~0.16 s)
    per sample. None on any failure or schema mismatch — the view degrades
    to «monitor unavailable».
    """
    try:
        req = urllib.request.Request(config.STRATA_TELEMETRY, method="GET")
        with urllib.request.urlopen(req, timeout=1.5) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        if not isinstance(data, dict) or data.get("schema_version") != 1:
            return None
        return data
    except Exception:
        return None


def _fetch_live():
    """GET /metrics — the engine's `live` block: its own per-operation counters.

    Strata's monitor reads this endpoint, and for good reason: a model with no
    declared parallel slots runs on the singleton GEN path, which /v1/telemetry
    reports as one state («admitted») with no counters at all, while /metrics
    `live` carries the real progress — prompt_read/prompt_total while the prompt
    is read, generated/max_tokens and tok_s while it answers. Trimmed to the
    fields the UI shows; None on any failure.
    """
    try:
        req = urllib.request.Request(config.STRATA_METRICS, method="GET")
        with urllib.request.urlopen(req, timeout=1.5) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        live = data.get("live")
        if not isinstance(live, dict):
            return None
        out = {k: live.get(k) for k in _LIVE_KEYS if k in live}
        if not out:
            return None
        out["ts"] = data.get("time")
        return out
    except Exception:
        return None


def _note_slots(data):
    """Fold one telemetry snapshot's in-flight requests into the slot map."""
    try:
        fresh = {}
        for r in ((data.get("work") or {}).get("requests") or []):
            rid, sl = r.get("id"), r.get("slot")
            if rid is None or not isinstance(sl, (int, float)) or sl < 0:
                continue
            fresh[str(rid)] = int(sl)
        if not fresh:
            return
        with _SLOT_MAP_LOCK:
            # pop+reinsert, not a plain update: dict.update keeps the key at
            # its FIRST-seen position, so a long-lived request would sit at
            # the head of the map and be truncated first. Reinserting makes
            # the map least-recently-seen ordered, which the truncation below
            # assumes.
            for rid, sl in fresh.items():
                _SLOT_MAP.pop(rid, None)
                _SLOT_MAP[rid] = sl
            if len(_SLOT_MAP) > _SLOT_MAP_CAP:   # drop the oldest entries
                for k in list(_SLOT_MAP)[: _SLOT_MAP_CAP // 4]:
                    del _SLOT_MAP[k]
    except Exception:
        pass


def slot_map() -> dict:
    """{request id: slot} seen in any telemetry sample so far (a copy).

    The journal's proof which execution path a request took: a request in
    this map ran on the slot path; one that never shows up either ran the
    lone GEN path or was too brief to be sampled — the usage ledger then
    falls back to the decode-interval overlap split."""
    with _SLOT_MAP_LOCK:
        return dict(_SLOT_MAP)


def _note_answer_rate(data) -> None:
    """Fold one telemetry sample into the aggregate answer rate.

    rates.answer_tok_s becomes the counter's delta rate — tokens/s across
    ALL streams, ungated by the last request's state — and answer_window_s
    the interval it was measured over. The counter is cumulative and the
    in-flight-to-totals transition is atomic server-side, so a malformed
    sample in between does not break the chain (the delta between the two
    valid samples around it is still correct). When a rate cannot be
    derived — first sample after start, engine restart (instance change or
    counter regression), a gap past _RATE_MAX_DT_S — the engine's own value
    stands: a narrow window beats a made-up number. An instance change also
    drops the slot map: the new process may reuse request ids, and the old
    process's slots would misclassify those requests' path.
    """
    global _RATE_PREV
    if not isinstance(data, dict):
        return
    rates = data.get("rates")
    if not isinstance(rates, dict):
        return
    counter = rates.get("output_tokens_server_counter")
    sampled_at = data.get("sampled_at")
    if not isinstance(counter, (int, float)) or not isinstance(sampled_at, (int, float)):
        return          # malformed sample: the baseline survives, the chain continues
    instance = data.get("instance")
    instance = instance.get("id") if isinstance(instance, dict) else None
    prev = _RATE_PREV
    _RATE_PREV = {"counter": counter, "at": sampled_at, "instance": instance}
    if prev is None:
        return
    if prev.get("instance") != instance:
        # A new engine process may reuse request ids (its counter/deque
        # starts over). Slots learned from the previous instance describe
        # different requests, so keeping them could classify a GEN-path
        # request as slot-path in the journal. Drop them with the rate
        # baseline; the 1 Hz sampler repopulates the map from live telemetry.
        with _SLOT_MAP_LOCK:
            _SLOT_MAP.clear()
        return
    dt = sampled_at - prev["at"]
    if dt <= 0 or dt > _RATE_MAX_DT_S or counter < prev["counter"]:
        return
    rates["answer_tok_s"] = round((counter - prev["counter"]) / dt, 1)
    rates["answer_window_s"] = round(dt, 1)


def _store_monitor(data, live) -> None:
    """Atomically publish a telemetry/live pair with a post-request stamp."""
    with _MONITOR_LOCK:
        _MONITOR_CACHE.update(ts=time.monotonic(), data=data, live=live)


def _monitor_cache() -> dict:
    with _MONITOR_LOCK:
        return dict(_MONITOR_CACHE)


def _monitor_cold(cache: dict) -> bool:
    """Cold start.  ts=0 is a valid injected clock value, so an empty cache
    is recognised by its empty payload as well as the zero stamp.  A missing
    stamp is always cold (the age would be unknowable)."""
    if cache.get("ts") is None:
        return True
    return (cache.get("ts") == 0.0 and cache.get("data") is None
            and cache.get("live") is None)


def _worker_loop():
    """Refresh the monitor snapshot every second, off the hub thread.

    The engine block comes from the engine poller's cache — this loop only
    decides whether the telemetry endpoints are worth a request this cycle."""
    global _last_worker_err_log
    while True:
        t0 = time.monotonic()
        try:
            # one fetch at a time: cold requests and the worker must not
            # overwrite each other with out-of-order responses
            with _MONITOR_FETCH_LOCK:
                engine = _engine_snapshot()
                up = engine["up"]
                data = _fetch_telemetry() if up else None
                if data is not None:
                    _note_slots(data)
                    _note_answer_rate(data)
                live = _fetch_live() if up else None
                _store_monitor(data, live)
        except Exception:
            # never swallow a worker failure silently (the engine poller's
            # rule): one traceback per _ENGINE_LOG_SEC.
            now = time.monotonic()
            if now - _last_worker_err_log > _ENGINE_LOG_SEC:
                _last_worker_err_log = now
                _log.exception("monitor worker failed")
        time.sleep(max(0.05, _MONITOR_REFRESH_SEC - (time.monotonic() - t0)))


def _ensure_threads() -> None:
    """Start the two engine poller threads once per process.

    Separate loops, not one chained cycle: the telemetry/metrics worker can
    spend up to 3 s in timeouts on a hung engine, and sharing its cycle
    would freeze the engine state chip (and the /metrics `live` progress)
    for the same duration.

    A failed Thread.start() rolls _threads_started back so the next caller
    retries. The already-started thread is remembered: the retry only starts
    the missing half instead of duplicating a live poller.
    """
    global _threads_started, _engine_thread, _monitor_thread
    if _threads_started:
        return
    with _threads_lock:
        if _threads_started:
            return
        try:
            if _engine_thread is None or not _engine_thread.is_alive():
                thread = threading.Thread(
                    target=_engine_loop, daemon=True, name="rig-web-engine")
                thread.start()
                # publish only after a successful start: a failed start must
                # not leave a dead thread object that blocks the retry
                _engine_thread = thread
            if _monitor_thread is None or not _monitor_thread.is_alive():
                thread = threading.Thread(
                    target=_worker_loop, daemon=True, name="rig-web-monitor")
                thread.start()
                _monitor_thread = thread
        except Exception:
            _threads_started = False
            raise
        _threads_started = True


def _device_index(value):
    """int() that skips junk instead of raising (engine payload data)."""
    try:
        return int(value)
    except (TypeError, ValueError, OverflowError):
        return None


def _engine_device_indices(data: dict) -> list[int]:
    """The GPUs the engine runs on: selected_devices -> stages -> devices.

    Same precedence as events._compact and the frontend's
    engineDeviceIndices(). The collector resolves it once per live snapshot
    so history and the browser do not have to re-derive it from the raw
    topology; junk entries are skipped, never raised.
    """
    carried = data.get("engine_devs")
    if isinstance(carried, list) and carried:
        return [i for i in (_device_index(v) for v in carried)
                if i is not None]
    topo = data.get("topology") or {}
    if not isinstance(topo, dict):
        topo = {}
    sel = topo.get("selected_devices") or []
    if isinstance(sel, (list, tuple)) and sel:
        return [i for i in (_device_index(v) for v in sel) if i is not None]
    stages = topo.get("stages") or []
    if isinstance(stages, (list, tuple)):
        idx = [i for i in (_device_index(s.get("device_index"))
                           for s in stages if isinstance(s, dict))
               if i is not None]
        if idx:
            return idx
    devices = data.get("devices") or []
    if isinstance(devices, (list, tuple)):
        return [i for i in (_device_index(d.get("index"))
                            for d in devices if isinstance(d, dict))
                if i is not None]
    return []


def _monitor_snapshot():
    """Latest cached snapshot; the worker thread fills it at 1 Hz.

    The /metrics `live` block rides along under `monitor.live` — the engine's
    own progress counters, which the telemetry snapshot does not carry for a
    slot-less (parallel=0) request. The key is always present (None when the
    /metrics poll failed). Cold start fetches once synchronously so the first
    paint is not empty, and that cold telemetry sample feeds the slot map just
    like the worker's samples do.
    """
    _ensure_threads()
    cache = _monitor_cache()
    if _monitor_cold(cache):
        with _MONITOR_FETCH_LOCK:
            cache = _monitor_cache()
            if _monitor_cold(cache):
                data = _fetch_telemetry()
                if data is not None:
                    _note_slots(data)
                    _note_answer_rate(data)
                live = _fetch_live()
                _store_monitor(data, live)
                cache = _monitor_cache()
    if not isinstance(cache["data"], dict):
        return None
    if time.monotonic() - cache["ts"] > _MONITOR_STALE_SEC:
        return None
    # always carry the key: a failed /metrics poll is a null reading, not a
    # missing field (the frontend and history projection rely on the shape).
    # engine_devs is resolved here so the browser does not re-derive it from
    # topology; null when the engine reported no usable device index.
    engine_devs = _engine_device_indices(cache["data"])
    return {**cache["data"], "live": cache.get("live"),
            "engine_devs": engine_devs or None}


def collect() -> dict:
    if config.FAKE:
        return _fake()
    # cache-only engine read: an inline /v1/models poll here stalled the
    # whole hub whenever the engine went silent (model load) — see
    # _engine_snapshot
    engine = _engine_snapshot()
    # the collector does not know the daemon's load guards — the key stays
    # for shape parity with a null reading, and the hub (events.py) stamps
    # the live guard onto every snapshot it broadcasts, serves via /api/state
    # and feeds to history: the hub is the only place that knows both sides.
    # The UI still draws its pending row from this field, so «cancel»
    # (which clears the tab-local wait only) can never hide a load the
    # backend still guards.
    engine["loading"] = None
    monitor = None
    if engine["up"]:
        if not engine["parallel"]:
            engine["parallel"] = _declared_parallel(engine["model_id"])
        monitor = _monitor_snapshot()
    return {"strata": {"engine": engine, "monitor": monitor}}
