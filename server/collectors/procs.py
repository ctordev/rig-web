"""Process collector: the busiest and the heaviest processes.

The dashboard's «Процессы» block filters and sorts in the browser, so the
collector publishes a union of the two top lists (by CPU and by memory)
instead of every PID: ~600 rows twice a second would dwarf the snapshot on
the SSE wire.

The per-process walk is shared with diskio.  ``process_snapshot()`` performs
one ``psutil.process_iter`` pass and keeps the raw rows (including IO
counters) for a short interval; diskio and procs both read that same snapshot
instead of walking /proc twice per tick.
"""
import threading
import time

import psutil

_WALK_SEC = 2.0
_TOP_N = 40

_LAST = {"ts": None, "top": [], "total": 0}

# Shared raw process table.  The lock is deliberately held across the walk:
# two collectors asking for a refresh at the same moment must not pay for two
# /proc scans (and must not interleave psutil's per-Process cpu baselines).
_PROCESS_SNAPSHOT = {"ts": None, "rows": [], "total": 0}
_PROCESS_LOCK = threading.Lock()


def _read_process_table() -> tuple[list[dict], int]:
    """One /proc pass: CPU/memory for procs and IO counters for diskio."""
    rows: list[dict] = []
    total = 0
    attrs = ["pid", "name", "cpu_percent", "memory_percent", "memory_info",
             "create_time"]
    # Note (known, kept as is): a process seen for the first time has no
    # cpu_percent baseline yet, so the very first walk can read 0.0 for it;
    # every later walk measures the real delta against it.
    for p in psutil.process_iter(attrs):
        total += 1
        try:
            info = p.info
            mem = info.get("memory_info")
            row = {
                "pid": int(info["pid"]),
                "name": info.get("name") or "",
                "create_time": float(info.get("create_time") or 0.0),
                "cpu_pct": round(float(info.get("cpu_percent") or 0.0), 1),
                "mem_pct": round(float(info.get("memory_percent") or 0.0), 1),
                "rss_mib": round((mem.rss if mem else 0) / 2**20, 1),
                "read_bytes": None,
                "write_bytes": None,
            }
        except (psutil.NoSuchProcess, psutil.AccessDenied,
                psutil.ZombieProcess, KeyError, AttributeError,
                ValueError, TypeError):
            continue
        try:
            io = p.io_counters()
            row["read_bytes"] = int(io.read_bytes)
            row["write_bytes"] = int(io.write_bytes)
        except (psutil.NoSuchProcess, psutil.AccessDenied,
                psutil.ZombieProcess, AttributeError, OSError):
            # A process may deny its IO counters while still being a valid
            # CPU/memory row; diskio simply has no rate for it.
            pass
        rows.append(row)
    return rows, total


def process_snapshot(max_age: float = _WALK_SEC,
                     now: float | None = None) -> dict:
    """Shared raw process table, refreshed at most once per ``max_age``.

    diskio asks with its 1 s cadence while the disk is busy; procs asks with
    its 2 s presentation cadence.  Whichever asks first performs the single
    /proc walk, the other reuses it.
    """
    t = time.monotonic() if now is None else now
    with _PROCESS_LOCK:
        cached = _PROCESS_SNAPSHOT
        if cached["ts"] is not None and t - cached["ts"] < max_age:
            return cached
        rows, total = _read_process_table()
        # a caller-provided sample time keeps injected/fake clocks coherent;
        # otherwise stamp after the walk
        snap = {"ts": time.monotonic() if now is None else t,
                "rows": rows, "total": total}
        _PROCESS_SNAPSHOT.clear()
        _PROCESS_SNAPSHOT.update(snap)
        return _PROCESS_SNAPSHOT


# readable aliases for callers that only need "the shared process table"
shared_snapshot = process_snapshot
snapshot = process_snapshot


def _public_row(row: dict) -> dict:
    return {
        "pid": row["pid"],
        "name": row["name"][:40],
        "cpu_pct": row["cpu_pct"],
        "mem_pct": row["mem_pct"],
        "rss_mib": row["rss_mib"],
    }


def _actives() -> tuple[list[dict], int]:
    """Compatibility helper: public process rows from the shared snapshot."""
    snap = process_snapshot()
    return [_public_row(r) for r in snap["rows"]], snap["total"]


def collect() -> dict:
    now = time.monotonic()
    if _LAST["ts"] is not None and now - _LAST["ts"] < _WALK_SEC:
        return {"top": _LAST["top"], "total": _LAST["total"]}
    try:
        rows, total = _actives()
    except Exception:  # noqa: BLE001 - a broken /proc must not drop the block
        return {"top": _LAST["top"], "total": _LAST["total"]}
    by_cpu = sorted(rows, key=lambda r: r["cpu_pct"], reverse=True)[:_TOP_N]
    by_mem = sorted(rows, key=lambda r: r["mem_pct"], reverse=True)[:_TOP_N]
    picked: dict[int, dict] = {}
    for r in by_cpu + by_mem:
        picked.setdefault(r["pid"], r)
    # the command line names the process («python server/app.py», a starter):
    # read it only for the selected rows, not for every process on the box
    for r in picked.values():
        try:
            r["cmd"] = " ".join(psutil.Process(r["pid"]).cmdline())[:200]
        except (psutil.NoSuchProcess, psutil.AccessDenied, OSError):
            r["cmd"] = ""
    top = sorted(picked.values(), key=lambda r: r["cpu_pct"], reverse=True)
    _LAST.update(ts=now, top=top, total=total)
    return {"top": top, "total": total}