"""Memory collector: /proc/meminfo (total/used/avail/swap + huge pages)."""
import math
import time

import config


def _parse_meminfo(path="/proc/meminfo"):
    info = {}
    with open(path) as f:
        for line in f:
            key, _, rest = line.partition(":")
            value = rest.strip().split()
            if not value:
                continue
            try:
                info[key] = int(value[0])  # kB (HugePages_* are plain counts)
            except ValueError:
                continue  # a line without a leading number, not a broken file
    return info


def _gib(kb):
    return round(kb / 1024.0 / 1024.0, 2)


def _avail_fallback(info: dict) -> int:
    """MemAvailable proxy in kB for a kernel/ns that does not export it.

    The same estimate the kernel's own heuristic starts from: free + page
    cache + reclaimable slab, minus the shared pages that cannot be dropped.
    The result is an *available* estimate, not a used one, and is clamped to
    the physical range so a half-populated meminfo cannot invent memory.
    """
    total = max(0, info.get("MemTotal", 0))
    free = info.get("MemFree", 0)
    buffers = info.get("Buffers", 0)
    cached = info.get("Cached", 0)
    slab = info.get("SReclaimable", 0)
    shmem = info.get("Shmem", 0)
    avail = free + buffers + cached + slab - shmem
    return max(0, min(total, avail))


def _hugepages_mib(info: dict) -> int | None:
    """Huge page memory in MiB, transparent + explicit.

    AnonHugePages alone only counts THP-backed anonymous memory; on the rig the
    engine maps its weights into the explicit hugetlbfs pool
    (HugePages_Total × Hugepagesize), which that counter does not see — so the
    card read ~0 exactly while the model was resident in huge pages.

    ``None`` when the kernel exports neither counter: no reading is not zero.
    """
    if "AnonHugePages" not in info and "HugePages_Total" not in info:
        return None
    anon = info.get("AnonHugePages", 0)
    pool = info.get("HugePages_Total", 0) * info.get("Hugepagesize", 0)
    return (anon + pool) // 1024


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
    if config.FAKE:
        return _fake()  # synthetic host profile: dev/CI only
    try:
        info = _parse_meminfo()
    except OSError:
        # real mode never fabricates a reading: an unavailable value is 0,
        # never the synthetic profile the fake collector would return
        return {"total_gib": 0.0, "used_gib": 0.0, "avail_gib": 0.0,
                "swap_used_gib": 0.0,
                # null, not 0: a missing reading is a gap, and the int here
                # floated against the float contract of every other branch
                "hugepages_mib": None}
    total_kb = info.get("MemTotal", 0)
    avail_kb = info.get("MemAvailable")
    if avail_kb is None:
        avail_kb = _avail_fallback(info)
    swap_total = info.get("SwapTotal", 0)
    swap_free = info.get("SwapFree", 0)
    # each field stands on its own: a missing counter zeroes that number, not
    # the whole block (the old catch-all also swallowed total_gib)
    return {
        "total_gib": _gib(total_kb),
        "used_gib": _gib(max(0, total_kb - avail_kb)),
        "avail_gib": _gib(avail_kb),
        "swap_used_gib": _gib(max(0, swap_total - swap_free)),
        "hugepages_mib": _hugepages_mib(info),
    }
