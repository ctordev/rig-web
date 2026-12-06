"""CPU collector: loadavg from /proc/loadavg + per-core percent via psutil."""
import os
import time

import psutil

import config


def _read_loadavg():
    with open("/proc/loadavg") as f:
        parts = f.read().split()
    return float(parts[0]), float(parts[1]), float(parts[2])


def _fake():
    import math
    t = time.time()
    base = 4.0 + 3.0 * math.sin(t / 17.0)
    cores = []
    for i in range(psutil.cpu_count(logical=True) or 2):
        cores.append(round(max(0.0, base + 25.0 * math.sin(t / 5.0 + i * 0.7)), 1))
    return {
        "load1": round(2.5 + 1.5 * math.sin(t / 31.0), 2),
        "load5": round(2.0 + 1.2 * math.sin(t / 47.0), 2),
        "load15": round(1.7 + 0.9 * math.sin(t / 61.0), 2),
        "cores_pct": cores,
    }


def collect() -> dict:
    if config.FAKE or not os.path.exists("/proc/loadavg"):
        return _fake()
    load1, load5, load15 = _read_loadavg()
    return {
        "load1": load1,
        "load5": load5,
        "load15": load15,
        "cores_pct": psutil.cpu_percent(percpu=True),
    }
