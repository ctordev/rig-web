"""Disk I/O collector: /proc/diskstats deltas + per-process read/write rates.

The per-process table is the busiest readers/writers by IO rate — no name
filter: it is about the disk, and during a model load the engine simply wins
on merit.  The /proc walk itself is shared with the process collector
(``procs.process_snapshot``): one scan feeds both blocks.
"""
import math
import os
import re
import time

import psutil

import config

from . import procs
from ._util import RateTracker, TTLCache

# Shared state; collectors.collect_snapshot() holds one lock around the whole
# tick, so the hub thread and the /api/state fallback never interleave here
# (a double sample would divide one interval by the other's timestamp).
_PREV = {"ts": 0.0, "r": 0, "w": 0, "io": {},
         "proc_ts": 0.0, "proc_ready": False, "proc": {}, "top": []}
_MIB = 2048.0  # 512-byte sectors per MiB (diskstats fields 5/9 are sectors)
_TOP_N = 5
# Per-key baselines: a hotplugged disk/interface (or a process that just
# appeared) contributes only a baseline on its first sample.  A device that
# vanished is dropped from the baseline, so it cannot produce a negative rate
# or a spike when its counter is later re-read.
_MIN_DT = 0.05
_DISK_RATE = RateTracker(min_dt=_MIN_DT)
# timestamp of the shared snapshot used by the latest process-rate pass; lets
# _refresh_top keep the compatibility helper's two-value return shape without
# calling process_snapshot twice (one /proc walk per refresh)
_PROC_SNAP_TS = 0.0
# below this total disk rate the per-process walk is skipped: it answers one
# question — which processes move data — and on an idle disk the answer is
# nobody (measured: one walk over this host's ~600 processes costs 30-45 ms)
_IDLE_MIB_S = 1.0
# ... and while the disk IS busy the walk still runs at most once a second:
# at 2 Hz it was 5-9 % of a core, permanently, in the most IO-heavy phase.
# Rates are divided by the real gap between two walks, never by the tick.
_PROC_MIN_SEC = 1.0
# Stacked/virtual devices sit on a physical disk and their IO is already
# counted on it (and in the parent disk's aggregate): summing them next to
# the real disks would count the same sectors twice
_VIRTUAL = re.compile(r"^(?:loop|ram|zram|dm-|md)")
# The sysfs-less fallback sees partitions next to their parent (sda aggregates
# sda1/sda2): a whole-disk name carries no partition index
_PARTITION = re.compile(
    r"^(?:sd[a-z]+|vd[a-z]+|xvd[a-z]+|hd[a-z]+|mmcblk\d+|nvme\d+n\d+)p?\d+$")

# Real storage mounts for the «Диск» card: capacity and free space per
# filesystem. The pseudo filesystems are not disks a model lives on, and
# psutil's own filter is not enough for snaps (real loop devices with a
# squashfs) — filtered by device and fstype here.
_PSEUDO_FS = {"squashfs", "tmpfs", "devtmpfs", "efivarfs", "proc", "sysfs",
              "cgroup", "cgroup2", "overlay", "ramfs", "autofs", "debugfs",
              "securityfs", "pstore", "bpf", "tracefs", "fusectl",
              "mqueue", "hugetlbfs", "configfs", "devpts", "binfmt_misc"}
# The boot partitions are system furniture, not storage a model lives on:
# the card lists data disks only (the user asked /boot/efi away)
_BOOT_MOUNTS = {"/boot", "/boot/efi", "/efi"}
# statvfs is cheap but not free, and capacity changes on a seconds/minutes
# scale; 8 s keeps the card fresh without calling it twice per SSE tick.
_FS_CACHE_SEC = 8.0
_FS_CACHE = TTLCache(_FS_CACHE_SEC)
_FS_KEY = "filesystems"
_MISSING = object()


def _filesystems_uncached() -> list[dict] | None:
    """[{mount, device, fstype, total_gib, used_gib, free_gib, pct}].

    One row per mount point, real block devices only. A mount that cannot be
    stat'ed (a removed removable, a vfat the kernel refuses) is skipped: not
    a reading beats a fabricated zero.  None means the mount table itself
    could not be read, which is not cached as a real empty answer.
    """
    out = []
    try:
        parts = psutil.disk_partitions(all=False)
    except Exception:  # noqa: BLE001 - /proc/mounts unreadable: no rows
        return None
    seen = set()
    for p in parts:
        device = p.device or ""
        fstype = p.fstype or ""
        mountpoint = p.mountpoint or ""
        if not device.startswith("/dev/") or device.startswith("/dev/loop"):
            continue
        if fstype.lower() in _PSEUDO_FS or mountpoint in seen:
            continue
        if mountpoint.rstrip("/") in _BOOT_MOUNTS or mountpoint.startswith("/boot/efi"):
            continue
        try:
            u = psutil.disk_usage(mountpoint)
        except OSError:
            continue
        seen.add(mountpoint)
        out.append({
            "mount": mountpoint,
            "device": device,
            "fstype": fstype,
            "total_gib": round(u.total / 2**30, 1),
            "used_gib": round(u.used / 2**30, 1),
            "free_gib": round(u.free / 2**30, 1),
            "pct": round(u.percent),
        })
    out.sort(key=lambda f: (f["mount"] != "/", f["mount"]))
    return out


def _filesystems() -> list[dict]:
    """Cached filesystem list (copies, so callers cannot poison the cache)."""
    cached = _FS_CACHE.get(_FS_KEY, _MISSING)
    if cached is not _MISSING:
        return [dict(row) for row in cached]
    try:
        out = _filesystems_uncached()
    except Exception:  # noqa: BLE001 - a broken mount entry: no rows this tick
        return []
    if out is None:
        return []  # transient failure: retry on the next tick, do not cache
    _FS_CACHE.set(_FS_KEY, out)
    return [dict(row) for row in out]


def _whole_devices():
    """Whole disk names from /sys/block (partitions live one level down)."""
    try:
        return {d for d in os.listdir("/sys/block") if not _VIRTUAL.match(d)}
    except OSError:
        return None  # sysfs unavailable: fall back to the raw diskstats lines


def _read_diskstats(path="/proc/diskstats"):
    """{dev: (sectors_read, sectors_written, io_ticks_ms)} — whole disks only.

    /proc/diskstats lists partitions next to their parent (sda aggregates
    what sda1/sda2 carry), so summing every line counts each partition's
    traffic twice.
    """
    whole = _whole_devices()
    data = {}
    with open(path) as f:
        for line in f:
            parts = line.split()
            # fields used below: 2 dev, 5 sectors read, 9 sectors written,
            # 12 io ticks — index 12 needs 13 columns, not 14
            if len(parts) < 13:
                continue
            dev = parts[2]
            if whole:
                if dev not in whole:
                    continue
            elif _VIRTUAL.match(dev) or _PARTITION.match(dev):
                # no sysfs allowlist: drop the virtual stack and the
                # partitions by name, or every sector is counted twice
                continue
            try:
                data[dev] = (int(parts[5]), int(parts[9]), int(parts[12]))
            except ValueError:
                continue
    return data


def _diskio_totals():
    data = _read_diskstats()
    r = sum(v[0] for v in data.values())
    w = sum(v[1] for v in data.values())
    return r, w, data


def _io_pct(io: dict, prev_io: dict, dt: float) -> float:
    """Busiest single device, 0..100 %.

    Per-device share, not the sum: io_ticks are wall-clock milliseconds per
    device, so summing four of them hit the 100 % clamp at a quarter load each
    and the chart saturating told nothing about which disk was busy.
    """
    pcts = []
    for dev, (_, _, ms) in io.items():
        old = prev_io.get(dev)
        if old is None:
            continue
        pcts.append((ms - old[2]) / (dt * 1000.0) * 100.0)
    if not pcts:
        return 0.0
    return min(100.0, max(0.0, max(pcts)))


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
        "fs": [{"mount": "/", "device": "/dev/fake0", "fstype": "ext4",
                "total_gib": 512.0, "used_gib": 128.0, "free_gib": 384.0,
                "pct": 25}],
    }


def _process_rates_from_snapshot(now, prev_proc):
    """Per-process rates from the shared /proc snapshot.

    The snapshot is the one walk shared with procs; ``prev_proc`` is this
    collector's own per-key baseline.  A new key only establishes a baseline,
    a disappeared key is absent from the new map, so neither can produce a
    spike (the same per-key rule as RateTracker for disks/interfaces).
    """
    global _PROC_SNAP_TS
    snap = procs.process_snapshot(max_age=_PROC_MIN_SEC, now=now)
    sample_ts = snap["ts"]
    _PROC_SNAP_TS = sample_ts
    rows = []
    proc_map = {}
    for row in snap["rows"]:
        r, w = row.get("read_bytes"), row.get("write_bytes")
        if r is None or w is None:
            continue
        key = f"{row['pid']}:{row['name']}"
        proc_map[key] = {"ts": sample_ts, "r": r, "w": w}
        prev = prev_proc.get(key)
        if prev is None:
            continue
        dt = sample_ts - prev["ts"]
        if dt <= 0:
            continue
        # clamped at 0: a recycled PID inherits a lower counter and a negative
        # rate would sort the table from the wrong end
        r_rate = max(0.0, (r - prev["r"]) / dt / (1024 * 1024))
        w_rate = max(0.0, (w - prev["w"]) / dt / (1024 * 1024))
        if r_rate < 0.01 and w_rate < 0.01:
            continue
        rows.append({"pid": row["pid"], "cmd": row["name"],
                     "read_mib_s": round(r_rate, 1),
                     "write_mib_s": round(w_rate, 1)})
    rows.sort(key=lambda x: -(x["read_mib_s"] + x["write_mib_s"]))
    # the busiest readers/writers, whatever their name: the table is about
    # the disk, not about the engine (the UI still highlights strata rows,
    # but the ranking is honest and a backup/rsync gets its place)
    return rows[:_TOP_N], proc_map, sample_ts


def _process_rates_and_snapshot(now, prev_proc):
    """Compatibility shape: (top rows, per-key baseline map)."""
    rows, proc_map, _sample_ts = _process_rates_from_snapshot(now, prev_proc)
    return rows, proc_map


def _refresh_top(now: float, result: dict, total_rate: float) -> None:
    """Fill result["top"] with per-process rates, at most once per _PROC_MIN_SEC.

    A skipped tick keeps the previous table: it is under a second old, and
    blanking it twice a second made the load readout blink.
    """
    prev = _PREV
    if total_rate < _IDLE_MIB_S:
        # idle disk: nobody moves data — skip the walk and drop the snapshot,
        # a stale one would average the next burst over the idle gap
        result["top"] = []
        prev["top"] = []
        prev["proc"] = {}
        prev["proc_ts"] = 0.0
        prev["proc_ready"] = False
        return
    if (prev.get("proc_ready")
                and now - (prev.get("proc_ts") or 0.0) < _PROC_MIN_SEC):
        result["top"] = prev["top"]
        return
    try:
        top, proc_map = _process_rates_and_snapshot(now, prev.get("proc", {}))
        snap_ts = _PROC_SNAP_TS or now
    except Exception:  # noqa: BLE001 - process detail is optional for disk IO
        result["top"] = prev["top"]
        return
    if prev.get("proc_ready") and snap_ts == prev.get("proc_ts"):
        result["top"] = prev["top"]
        return
    result["top"] = top
    prev["top"] = top
    prev["proc"] = proc_map
    prev["proc_ts"] = snap_ts
    prev["proc_ready"] = True


def collect() -> dict:
    if config.FAKE:
        return _fake()  # synthetic: dev/CI only
    now = time.monotonic()
    result = {"read_mib_s": 0.0, "write_mib_s": 0.0, "io_pct": 0.0,
              "top": list(_PREV["top"]), "fs": []}
    # The three sources are independent: a diskstats failure must not remove
    # the filesystem card, and a process-walk failure must not zero the disk
    # rates (and vice versa).
    try:
        result["fs"] = _filesystems()
    except Exception:  # noqa: BLE001 - no capacity reading, rates still matter
        result["fs"] = []
    total_rate = 0.0
    disk_ok = False
    try:
        r, w, io = _diskio_totals()
        rates = _DISK_RATE.update(io, now=now)
        if rates:
            dr = sum(max(0.0, v[0]) for v in rates.values()) / _MIB
            dw = sum(max(0.0, v[1]) for v in rates.values()) / _MIB
            result["read_mib_s"] = round(dr, 1)
            result["write_mib_s"] = round(dw, 1)
            # io_ticks is ms of wall-clock per device; a rate of 1000 ms/s
            # is one fully busy device, i.e. 100 %
            result["io_pct"] = round(
                min(100.0, max(0.0, max(v[2] for v in rates.values()) / 10.0)), 1)
            total_rate = dr + dw
        _PREV.update(ts=now, r=r, w=w, io=io)
        disk_ok = True
    except Exception:  # noqa: BLE001 - no reading: a zeroed rate tick
        pass
    try:
        # With diskstats unavailable the total rate is unknown, not zero: still
        # give the independent process source a chance to refresh its table.
        _refresh_top(now, result, total_rate if disk_ok else _IDLE_MIB_S)
    except Exception:  # noqa: BLE001 - process detail must not drop the block
        result["top"] = _PREV["top"]
    return result