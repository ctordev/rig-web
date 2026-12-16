"""Metric collector plugins. Each module exposes collect() -> dict.

REGISTRY is the dispatch the events loop runs on every tick: one
(collect, extract, fallback) triple per /api/state block. A collector that
raises — or a payload missing a field — degrades to that block's neutral
fallback instead of killing the whole snapshot: the hub keeps ticking and
/api/state keeps its full shape.
"""
import copy
import logging
import threading
import time

import config

from . import comfyui, cpu, diskio, gpu, mem, net, procs, strata

_log = logging.getLogger("rig-web.collectors")

# Serialises a whole tick. The hub thread collects at 2 Hz and /api/state's
# startup fallback (or a test) may collect at the same moment; most collectors
# keep deltas in module state, so two interleaved passes read each other's
# baseline and one of them divides a tiny interval — a wild rate spike plus a
# corrupted baseline for the next tick.
_SNAPSHOT_LOCK = threading.Lock()

# A failing collector is logged once a minute, not on every tick: one dead
# hwmon would otherwise write 2 lines/s into the journal forever.
_ERR_LOG_SEC = 60.0
_err_logged: dict[str, float] = {}


def _log_failure(name: str) -> None:
    now = time.monotonic()
    if now - _err_logged.get(name, float("-inf")) < _ERR_LOG_SEC:
        return
    _err_logged[name] = now
    # called from the except handler below: the traceback comes along, so the
    # journal says which collector broke and why, not just "zeros in the UI"
    _log.exception("collector %s failed; its block is served from the fallback", name)


def _cpu(d: dict) -> dict:
    return {"cpu": {
        "load1": d["load1"],
        "load5": d["load5"],
        "load15": d["load15"],
        "cores_pct": d["cores_pct"],
        "temp_c": d.get("temp_c"),
    }}


def _gpus(d: dict) -> dict:
    return {"gpus": d["gpus"]}


def _mem(d: dict) -> dict:
    return {"mem": {
        "total_gib": d["total_gib"],
        "used_gib": d["used_gib"],
        "avail_gib": d["avail_gib"],
        "swap_used_gib": d["swap_used_gib"],
        "hugepages_mib": d["hugepages_mib"],
    }}


def _disk(d: dict) -> dict:
    return {"disk": {
        "read_mib_s": d["read_mib_s"],
        "write_mib_s": d["write_mib_s"],
        "io_pct": d["io_pct"],
        "top": d["top"],
        "fs": d["fs"],
    }}


def _net(d: dict) -> dict:
    return {"net": {"rx_mib_s": d["rx_mib_s"], "tx_mib_s": d["tx_mib_s"]}}


def _procs(d: dict) -> dict:
    return {"procs": {"top": d["top"], "total": d["total"]}}


def _strata(d: dict) -> dict:
    return {"strata": d["strata"]}


def _comfy(d: dict) -> dict:
    return {"comfy": {"progress": d["progress"]}}


# The fallback blocks use exactly the same shape as the normal extractors.
# They live in one place so a new field cannot be added to a collector (and
# the frontend contract) while the degraded snapshot silently keeps the old
# shape.
_BLOCKS = {
    "cpu": {"load1": 0.0, "load5": 0.0, "load15": 0.0,
            "cores_pct": [], "temp_c": None},
    "gpus": [],
    "mem": {"total_gib": 0.0, "used_gib": 0.0, "avail_gib": 0.0,
            "swap_used_gib": 0.0, "hugepages_mib": None},
    "disk": {"read_mib_s": 0.0, "write_mib_s": 0.0, "io_pct": 0.0,
             "top": [], "fs": []},
    "net": {"rx_mib_s": 0.0, "tx_mib_s": 0.0},
    "procs": {"top": [], "total": 0},
    "strata": {
        "engine": {
            "up": False,
            "known": False,
            "reason": "error",
            "model_id": "",
            "state": "down",
            "context": 0,
            "parallel": 0,
            "port": config.ENGINE_PORT,
            # the degraded path cannot know the daemon's guards: a null here
            # is the honest reading, and the live collect() overwrites it
            "loading": None,
        },
        "monitor": None,
    },
    # the fallback must carry every key comfy.progress_snapshot() emits —
    # `status_updated` (the last /ws status frame) was missing here, so a
    # degraded snapshot differed in shape from a live one
    "comfy": {"progress": {
        "state": "idle", "prompt_id": None, "node": None, "value": 0,
        "max": 0, "pct": None, "updated": 0.0, "status_updated": 0.0,
        "link": "down", "node_class": None,
    }},
}

# REGISTRY wants the collector-wrapped form; the public helpers below expose
# the bare /api/state blocks.
_FALLBACKS = {
    "cpu": {"cpu": copy.deepcopy(_BLOCKS["cpu"])},
    "gpus": {"gpus": copy.deepcopy(_BLOCKS["gpus"])},
    "mem": {"mem": copy.deepcopy(_BLOCKS["mem"])},
    "disk": {"disk": copy.deepcopy(_BLOCKS["disk"])},
    "net": {"net": copy.deepcopy(_BLOCKS["net"])},
    "procs": {"procs": copy.deepcopy(_BLOCKS["procs"])},
    "strata": {"strata": copy.deepcopy(_BLOCKS["strata"])},
    "comfy": {"comfy": copy.deepcopy(_BLOCKS["comfy"])},
}

REGISTRY = [
    (cpu.collect, _cpu, _FALLBACKS["cpu"]),
    (gpu.collect, _gpus, _FALLBACKS["gpus"]),
    (mem.collect, _mem, _FALLBACKS["mem"]),
    (diskio.collect, _disk, _FALLBACKS["disk"]),
    (net.collect, _net, _FALLBACKS["net"]),
    (procs.collect, _procs, _FALLBACKS["procs"]),
    (strata.collect, _strata, _FALLBACKS["strata"]),
    (comfyui.collect, _comfy, _FALLBACKS["comfy"]),
]


def fallbacks() -> dict:
    """A deep copy of the neutral blocks, keyed like ``collect_snapshot()``.

    The app's degraded state and the registry fallbacks share this single
    source of truth, so e.g. ``disk.fs``, ``procs`` and ``comfy.progress.
    node_class`` cannot go missing from one of the two paths.
    """
    blocks = copy.deepcopy(_BLOCKS)
    # config is static in production, but keeping the port live makes the
    # degraded shape correct in tests/embedded uses that rebind it
    blocks["strata"]["engine"]["port"] = config.ENGINE_PORT
    return blocks


def empty_snapshot() -> dict:
    """Contract-shaped empty snapshot (the same keys as a real collect).

    ``ts`` is intentionally left to the caller: ``collect_snapshot()`` also
    returns only the blocks, and the app stamps the final /api/state body.
    """
    return fallbacks()


def collect_snapshot() -> dict:
    """Collect all collectors into the /api/state payload shape (TASK.md).

    Serialised: see _SNAPSHOT_LOCK.
    """
    snap: dict = {}
    with _SNAPSHOT_LOCK:
        for collect, extract, fallback in REGISTRY:
            try:
                snap.update(extract(collect()))
            except Exception:
                # one dead collector costs its own block, never the tick
                _log_failure(getattr(collect, "__module__", "?").rsplit(".", 1)[-1])
                # a copy: the fallback dicts are module state, and a caller that
                # tweaks its snapshot would otherwise poison every later tick
                fb = copy.deepcopy(fallback)
                if "strata" in fb:
                    fb["strata"]["engine"]["port"] = config.ENGINE_PORT
                snap.update(fb)
    return snap