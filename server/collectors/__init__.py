"""Metric collector plugins. Each module exposes collect() -> dict.

REGISTRY is the dispatch the events loop runs on every tick: one
(collect, extract, fallback) triple per /api/state block. A collector that
raises — or a payload missing a field — degrades to that block's neutral
fallback instead of killing the whole snapshot: the hub keeps ticking and
/api/state keeps its full shape.
"""
import config

from . import cpu, diskio, gpu, mem, net, strata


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
    }}


def _net(d: dict) -> dict:
    return {"net": {"rx_mib_s": d["rx_mib_s"], "tx_mib_s": d["tx_mib_s"]}}


def _strata(d: dict) -> dict:
    return {"strata": d["strata"]}


# a broken collector reads as zeros / empty lists / engine down — never as a
# missing block, so the frontend contract (TASK.md) stays whole
_FALLBACKS = {
    "cpu": {"cpu": {"load1": 0.0, "load5": 0.0, "load15": 0.0,
                    "cores_pct": [], "temp_c": None}},
    "gpus": {"gpus": []},
    "mem": {"mem": {"total_gib": 0.0, "used_gib": 0.0, "avail_gib": 0.0,
                    "swap_used_gib": 0.0, "hugepages_mib": 0.0}},
    "disk": {"disk": {"read_mib_s": 0.0, "write_mib_s": 0.0, "io_pct": 0.0,
                      "top": []}},
    "net": {"net": {"rx_mib_s": 0.0, "tx_mib_s": 0.0}},
    "strata": {"strata": {"engine": {
        "up": False, "model_id": "", "state": "down",
        "context": 0, "parallel": 0, "port": config.ENGINE_PORT},
        "monitor": None}},
}

REGISTRY = [
    (cpu.collect, _cpu, _FALLBACKS["cpu"]),
    (gpu.collect, _gpus, _FALLBACKS["gpus"]),
    (mem.collect, _mem, _FALLBACKS["mem"]),
    (diskio.collect, _disk, _FALLBACKS["disk"]),
    (net.collect, _net, _FALLBACKS["net"]),
    (strata.collect, _strata, _FALLBACKS["strata"]),
]


def collect_snapshot() -> dict:
    """Collect all collectors into the /api/state payload shape (TASK.md)."""
    snap: dict = {}
    for collect, extract, fallback in REGISTRY:
        try:
            snap.update(extract(collect()))
        except Exception:
            # one dead collector costs its own block, never the tick
            snap.update(fallback)
    return snap
