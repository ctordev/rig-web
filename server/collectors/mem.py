"""Memory collector: /proc/meminfo (total/used/avail/swap + AnonHugePages)."""
import math
import os
import time

import config


def _parse_meminfo(path="/proc/meminfo"):
    info = {}
    with open(path) as f:
        for line in f:
            key, _, rest = line.partition(":")
            value = rest.strip().split()
            if value:
                info[key] = int(value[0])  # kB
    return info


def _gib(kb):
    return round(kb / 1024.0 / 1024.0, 2)


def _fake():
    t = time.time()
    total = 125.0
    used = 70.0 + 6.0 * math.sin(t / 41.0)
    return {
        "total_gib": total,
        "used_gib": round(used, 2),
        "avail_gib": round(total - used, 2),
        "swap_used_gib": 0.0,
        "hugepages_mib": 47964,
    }


def collect() -> dict:
    if config.FAKE or not os.path.exists("/proc/meminfo"):
        return _fake()
    try:
        info = _parse_meminfo()
        total_kb = info.get("MemTotal", 0)
        avail_kb = info.get("MemAvailable", 0)
        used_kb = total_kb - avail_kb
        swap_total = info.get("SwapTotal", 0)
        swap_free = info.get("SwapFree", 0)
        return {
            "total_gib": _gib(total_kb),
            "used_gib": _gib(used_kb),
            "avail_gib": _gib(avail_kb),
            "swap_used_gib": _gib(swap_total - swap_free),
            "hugepages_mib": info.get("AnonHugePages", 0) // 1024,
        }
    except Exception:
        return _fake()
