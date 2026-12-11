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
    if now - _err_logged.get(name, 0.0) < _ERR_LOG_SEC:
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


# a broken collector reads as zeros / empty lists / engine down — never as a
# missing block, so the frontend contract (TASK.md) stays whole
_FALLBACKS = {
    "cpu": {"cpu": {"load1": 0.0, "load5": 0.0, "load15": 0.0,
                    "cores_pct": [], "temp_c": None}},
    "gpus": {"gpus": []},
    "mem": {"mem": {"total_gib": 0.0, "used_gib": 0.0, "avail_gib": 0.0,
                    "swap_used_gib": 0.0, "hugepages_mib": 0.0}},
    "disk": {"disk": {"read_mib_s": 0.0, "write_mib_s": 0.0, "io_pct": 0.0,
                      "top": [], "fs": []}},
    "net": {"net": {"rx_mib_s": 0.0, "tx_mib_s": 0.0}},
    "procs": {"procs": {"top": [], "total": 0}},
    "strata": {"strata": {"engine": {
        "up": False, "model_id": "", "state": "down",
        "context": 0, "parallel": 0, "port": config.ENGINE_PORT},
        "monitor": None}},
    "comfy": {"comfy": {"progress": {
        "state": "idle", "prompt_id": None, "node": None, "value": 0,
        "max": 0, "pct": None, "updated": 0.0, "link": "down"}}},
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
                snap.update(copy.deepcopy(fallback))
    return snap
