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

# Shared state; collectors.collect_snapshot() holds one lock around the whole
# tick, so the hub thread and the /api/state fallback never interleave here
# (a double sample would divide one interval by the other's timestamp).
_PREV = {"ts": 0.0, "r": 0, "w": 0, "io": {},
         "proc_ts": 0.0, "proc": {}, "top": []}
_MIB = 2048.0  # 512-byte sectors per MiB (diskstats fields 5/9 are sectors)
_PROC_FILTER = config.proc_filters()  # RIG_WEB_PROC_FILTER, default "strata,engine"
_TOP_N = 5
# below this total disk rate the per-process walk is skipped: it answers one
# question — which processes move data — and on an idle disk the answer is
# nobody (measured: one walk over this host's ~600 processes costs 30-45 ms)
_IDLE_MIB_S = 1.0
# ... and while the disk IS busy the walk still runs at most once a second:
# at 2 Hz it was 5-9 % of a core, permanently, in the most IO-heavy phase.
# Rates are divided by the real gap between two walks, never by the tick.
_PROC_MIN_SEC = 1.0
# Shortest interval two samples may be divided by. Two concurrent ticks (or a
# duplicate call) land microseconds apart: any delta over such a window reads
# as a huge spike, and a zero dt divides by zero. Below the floor the rates
# stay at 0 and the BASELINE IS KEPT, so the next tick averages over the real
# gap instead of over the artefact.
_MIN_DT = 0.05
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


def _filesystems() -> list[dict]:
    """[{mount, device, fstype, total_gib, used_gib, free_gib, pct}].

    One row per mount point, real block devices only. A mount that cannot be
    stat'ed (a removed removable, a vfat the kernel refuses) is skipped: not
    a reading beats a fabricated zero."""
    out = []
    try:
        parts = psutil.disk_partitions(all=False)
    except Exception:  # noqa: BLE001 - /proc/mounts unreadable: no rows
        return out
    seen = set()
    for p in parts:
        if not p.device.startswith("/dev/") or p.device.startswith("/dev/loop"):
            continue
        if p.fstype.lower() in _PSEUDO_FS or p.mountpoint in seen:
            continue
        if p.mountpoint.rstrip("/") in _BOOT_MOUNTS or p.mountpoint.startswith("/boot/efi"):
            continue
        try:
            u = psutil.disk_usage(p.mountpoint)
        except OSError:
            continue
        seen.add(p.mountpoint)
        out.append({
            "mount": p.mountpoint,
            "device": p.device,
            "fstype": p.fstype,
            "total_gib": round(u.total / 2**30, 1),
            "used_gib": round(u.used / 2**30, 1),
            "free_gib": round(u.free / 2**30, 1),
            "pct": round(u.percent),
        })
    out.sort(key=lambda f: (f["mount"] != "/", f["mount"]))
    return out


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
    traffic twice."""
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


def _process_rates_and_snapshot(now, prev_proc):
    """One walk over the processes: rates against `prev_proc` for this tick
    and the io snapshot for the next. Two walks used to run per tick — both
    loops read the same counters, so one pass serves both."""
    rows = []
    proc_map = {}
    for proc in psutil.process_iter(["pid", "name", "cmdline"]):
        try:
            pid = proc.info["pid"]
            name = proc.info["name"] or ""
            # comm is truncated to 15 chars and a venv engine can show as
            # python3.x — the full cmdline carries the venv path with the
            # product name, so the filter matches both spellings
            cmdline = " ".join(proc.info["cmdline"] or [])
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
        # clamped at 0: a recycled PID inherits a lower counter and a negative
        # rate would sort the table from the wrong end
        r = max(0.0, (io.read_bytes - prev["r"]) / dt / (1024 * 1024))
        w = max(0.0, (io.write_bytes - prev["w"]) / dt / (1024 * 1024))
        if r < 0.01 and w < 0.01:
            continue
        rows.append({"pid": pid, "cmd": name, "read_mib_s": round(r, 1),
                     "write_mib_s": round(w, 1),
                     "_match": f"{name} {cmdline}".lower()})
    rows.sort(key=lambda x: -(x["read_mib_s"] + x["write_mib_s"]))
    filtered = [row for row in rows if any(k in row["_match"] for k in _PROC_FILTER)]
    filtered = filtered[:_TOP_N]
    shown = {row["pid"] for row in filtered}
    others = [row for row in rows if row["pid"] not in shown][:_TOP_N]
    out = filtered + others
    for row in out:
        row.pop("_match", None)  # the API shape stays {pid, cmd, rates}
    return out, proc_map


def _refresh_top(now: float, result: dict, total_rate: float) -> None:
    """Fill result["top"] with per-process rates, at most once per _PROC_MIN_SEC.

    A skipped tick keeps the previous table: it is under a second old, and
    blanking it twice a second made the load readout blink.
    """
    prev = _PREV
    if total_rate < _IDLE_MIB_S and not prev["top"]:
        # idle disk: nobody moves data — skip the walk and drop the snapshot,
        # a stale one would average the next burst over the idle gap
        result["top"] = []
        prev["proc"] = {}
        prev["proc_ts"] = 0.0
        return
    # the idle check comes before the throttle on purpose: a burst that just
    # ended still has a table on screen, and one walk now empties it instead of
    # leaving a stale "890 MiB/s" beside a quiet disk for a whole second
    if prev["proc"] and now - prev["proc_ts"] < _PROC_MIN_SEC:
        return  # throttled: the last table stands
    top, proc_map = _process_rates_and_snapshot(now, prev["proc"])
    result["top"] = top
    prev["proc"] = proc_map
    prev["proc_ts"] = now


def collect() -> dict:
    if config.FAKE:
        return _fake()  # synthetic: dev/CI only
    try:
        now = time.monotonic()
        r, w, io = _diskio_totals()
        prev = _PREV
        dt = now - prev["ts"]
        result = {"read_mib_s": 0.0, "write_mib_s": 0.0, "io_pct": 0.0,
                  "top": prev["top"], "fs": _filesystems()}
        # dt guard: a second call in the same instant (or the hub and the
        # /api/state fallback interleaving) divides by ~zero — either a
        # ZeroDivisionError that dropped the whole block to zeros, or a spike
        # of gigabytes per second. Rates need a real interval; below the floor
        # the baseline is kept, so the next tick covers the real gap.
        if prev["ts"] and dt >= _MIN_DT:
            dr = max(0.0, (r - prev["r"]) / dt / _MIB)
            dw = max(0.0, (w - prev["w"]) / dt / _MIB)
            result["read_mib_s"] = round(dr, 1)
            result["write_mib_s"] = round(dw, 1)
            result["io_pct"] = round(_io_pct(io, prev["io"], dt), 1)
            prev.update(ts=now, r=r, w=w, io=io)
            _refresh_top(now, result, dr + dw)
        elif not prev["ts"]:
            # the very first sample: rates are unknown, the baseline is this one
            prev.update(ts=now, r=r, w=w, io=io)
        prev["top"] = result["top"]
        return result
    except Exception:
        # no reading: a zeroed tick, never the synthetic collector output
        return {"read_mib_s": 0.0, "write_mib_s": 0.0, "io_pct": 0.0,
                "top": [], "fs": []}
