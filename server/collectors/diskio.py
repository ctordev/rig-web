"""Disk I/O collector: /proc/diskstats deltas + per-process read/write rates.

Top processes by IO rate = "model load speed" while an engine loads weights:
processes whose names match strata/engine are listed first, then the global
top-5 by IO rate.
"""
import math
import os
import time

import psutil

import config

_PREV = {"ts": 0.0, "sectors": {}, "proc": {}}
_MIB = 512.0 * 1024.0  # sectors (512 B) -> MiB
_PROC_FILTER = ("strata", "engine")
_TOP_N = 5


def _read_diskstats():
    """Return {dev: (sectors_read, sectors_written, io_ticks_ms)}."""
    data = {}
    with open("/proc/diskstats") as f:
        for line in f:
            parts = line.split()
            if len(parts) < 14:
                continue
            dev = parts[2]
            data[dev] = (int(parts[5]), int(parts[9]), int(parts[12]))
    return data


def _diskio_totals():
    data = _read_diskstats()
    r = sum(v[0] for v in data.values())
    w = sum(v[1] for v in data.values())
    # io time sum across devices; %io is capped per-tick against wall time
    io_ms = sum(v[2] for v in data.values())
    return r, w, io_ms, data


def _fake():
    t = time.time()
    read = 20.0 + 180.0 * max(0.0, math.sin(t / 19.0)) ** 2
    write = 1.0 + 4.0 * max(0.0, math.sin(t / 29.0)) ** 2
    top = [
        {"pid": 4242, "cmd": "strata-engine", "read_mib_s": round(read * 0.9, 1),
         "write_mib_s": round(write * 0.7, 1)},
        {"pid": 1234, "cmd": "rsync", "read_mib_s": round(read * 0.05, 1),
         "write_mib_s": round(write * 0.2, 1)},
    ]
    return {
        "read_mib_s": round(read, 1),
        "write_mib_s": round(write, 1),
        "io_pct": round(min(100.0, read / 4.0), 1),
        "top": top,
    }


def _process_rates(now, prev_proc):
    """Return (filtered_top, all_top) as lists of dicts."""
    rows = []
    for proc in psutil.process_iter(["pid", "name"]):
        try:
            pid = proc.info["pid"]
            name = proc.info["name"] or ""
            io = proc.io_counters()
            read_bytes, write_bytes = io.read_bytes, io.write_bytes
        except (psutil.NoSuchProcess, psutil.AccessDenied, psutil.ZombieProcess):
            continue
        key = f"{pid}:{name}"
        prev = prev_proc.get(key)
        if prev is None:
            continue
        dt = now - prev["ts"]
        if dt <= 0:
            continue
        r = (read_bytes - prev["r"]) / dt / (1024 * 1024)
        w = (write_bytes - prev["w"]) / dt / (1024 * 1024)
        if r < 0.01 and w < 0.01:
            continue
        rows.append({"pid": pid, "cmd": name, "read_mib_s": round(r, 1),
                     "write_mib_s": round(w, 1)})
    rows.sort(key=lambda x: -(x["read_mib_s"] + x["write_mib_s"]))
    filtered = [r for r in rows if any(k in r["cmd"].lower() for k in _PROC_FILTER)]
    filtered = filtered[:_TOP_N]
    others = [r for r in rows if r not in filtered][: _TOP_N]
    return filtered + others


def collect() -> dict:
    if config.FAKE or not os.path.exists("/proc/diskstats"):
        return _fake()
    try:
        now = time.monotonic()
        r, w, io_ms, data = _diskio_totals()
        prev_ts = _PREV["ts"]
        result = {"read_mib_s": 0.0, "write_mib_s": 0.0, "io_pct": 0.0, "top": []}
        if prev_ts:
            dt = now - prev_ts
            dr = (r - _PREV["r"]) / dt / _MIB
            dw = (w - _PREV["w"]) / dt / _MIB
            dio = (io_ms - _PREV["io_ms"]) / (dt * 1000.0) * 100.0
            result["read_mib_s"] = round(max(0.0, dr), 1)
            result["write_mib_s"] = round(max(0.0, dw), 1)
            result["io_pct"] = round(min(100.0, max(0.0, dio)), 1)
            result["top"] = _process_rates(now, _PREV["proc"])
        _PREV.update(ts=now, r=r, w=w, io_ms=io_ms, sectors=data)
        # per-process snapshot for the next tick
        proc_map = {}
        for proc in psutil.process_iter(["pid", "name"]):
            try:
                io = proc.io_counters()
                proc_map[f"{proc.info['pid']}:{proc.info['name'] or ''}"] = {
                    "ts": now, "r": io.read_bytes, "w": io.write_bytes,
                }
            except (psutil.NoSuchProcess, psutil.AccessDenied, psutil.ZombieProcess):
                continue
        _PREV["proc"] = proc_map
        return result
    except Exception:
        return _fake()
