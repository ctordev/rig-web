"""Disk I/O collector: /proc/diskstats deltas + per-process read/write rates.

Top processes by IO rate = "model load speed" while an engine loads weights:
processes whose names match strata/engine are listed first, then the global
top-5 by IO rate.
"""
import math
import os
import re
import time

import psutil

import config

_PREV = {"ts": 0.0, "r": 0, "w": 0, "io_ms": 0, "proc": {}, "top": []}
_MIB = 2048.0  # 512-byte sectors per MiB (diskstats fields 5/9 are sectors)
_PROC_FILTER = ("strata", "engine")
_TOP_N = 5
# below this total disk rate the per-process walk is skipped: it answers one
# question — which processes move data — and on an idle disk the answer is
# nobody (measured: one walk over this host's ~600 processes costs ~27 ms,
# and two of them ran per 500 ms tick)
_IDLE_MIB_S = 1.0
# Stacked/virtual devices sit on a physical disk and their IO is already
# counted on it (and in the parent disk's aggregate): summing them next to
# the real disks would count the same sectors twice
_VIRTUAL = re.compile(r"^(?:loop|ram|zram|dm-|md)")


def _whole_devices():
    """Whole disk names from /sys/block (partitions live one level down)."""
    try:
        return {d for d in os.listdir("/sys/block") if not _VIRTUAL.match(d)}
    except OSError:
        return None  # sysfs unavailable: fall back to the raw diskstats lines


def _read_diskstats():
    """{dev: (sectors_read, sectors_written, io_ticks_ms)} — whole disks only.

    /proc/diskstats lists partitions next to their parent (sda aggregates
    what sda1/sda2 carry), so summing every line counts each partition's
    traffic twice."""
    whole = _whole_devices()
    data = {}
    with open("/proc/diskstats") as f:
        for line in f:
            parts = line.split()
            if len(parts) < 14:
                continue
            dev = parts[2]
            if whole and dev not in whole:
                continue
            data[dev] = (int(parts[5]), int(parts[9]), int(parts[12]))
    return data


def _diskio_totals():
    data = _read_diskstats()
    r = sum(v[0] for v in data.values())
    w = sum(v[1] for v in data.values())
    # io time sum across devices; %io is capped per-tick against wall time
    io_ms = sum(v[2] for v in data.values())
    return r, w, io_ms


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


def _process_rates_and_snapshot(now, prev_proc):
    """One walk over the processes: rates against `prev_proc` for this tick
    and the io snapshot for the next. Two walks used to run per tick — both
    loops read the same counters, so one pass serves both."""
    rows = []
    proc_map = {}
    for proc in psutil.process_iter(["pid", "name"]):
        try:
            pid = proc.info["pid"]
            name = proc.info["name"] or ""
            io = proc.io_counters()
        except (psutil.NoSuchProcess, psutil.AccessDenied, psutil.ZombieProcess):
            continue
        key = f"{pid}:{name}"
        proc_map[key] = {"ts": now, "r": io.read_bytes, "w": io.write_bytes}
        prev = prev_proc.get(key)
        if prev is None:
            continue
        dt = now - prev["ts"]
        if dt <= 0:
            continue
        r = (io.read_bytes - prev["r"]) / dt / (1024 * 1024)
        w = (io.write_bytes - prev["w"]) / dt / (1024 * 1024)
        if r < 0.01 and w < 0.01:
            continue
        rows.append({"pid": pid, "cmd": name, "read_mib_s": round(r, 1),
                     "write_mib_s": round(w, 1)})
    rows.sort(key=lambda x: -(x["read_mib_s"] + x["write_mib_s"]))
    filtered = [row for row in rows if any(k in row["cmd"].lower() for k in _PROC_FILTER)]
    filtered = filtered[:_TOP_N]
    shown = {row["pid"] for row in filtered}
    others = [row for row in rows if row["pid"] not in shown][:_TOP_N]
    return filtered + others, proc_map


def collect() -> dict:
    if config.FAKE:
        return _fake()  # synthetic: dev/CI only
    try:
        now = time.monotonic()
        r, w, io_ms = _diskio_totals()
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
            # idle gate: on a quiet disk with nothing to show last tick, skip
            # the process walk entirely and drop the snapshot — a stale one
            # would average the next burst over the idle gap. The first tick
            # after IO resumes then has no rates (the walk runs, the snapshot
            # is new); the tick after that is exact. A load test lasts
            # minutes; one blank tick at its start is invisible.
            if dr + dw < _IDLE_MIB_S and not _PREV["top"]:
                result["top"] = []
                _PREV["proc"] = {}
            else:
                top, proc_map = _process_rates_and_snapshot(now, _PREV["proc"])
                result["top"] = top
                _PREV["proc"] = proc_map
        _PREV.update(ts=now, r=r, w=w, io_ms=io_ms)
        _PREV["top"] = result["top"]
        return result
    except Exception:
        # no reading: a zeroed tick, never the synthetic collector output
        return {"read_mib_s": 0.0, "write_mib_s": 0.0, "io_pct": 0.0, "top": []}
