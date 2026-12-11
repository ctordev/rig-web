"""Process collector: the busiest and the heaviest processes.

The dashboard's «Процессы» block filters and sorts in the browser, so the
collector publishes a union of the two top lists (by CPU and by memory)
instead of every PID: ~600 rows twice a second would dwarf the snapshot on
the SSE wire.

The per-process walk costs ~30-45 ms on this host, so it runs at most once
every two seconds and the last answer is served in between. cpu_percent()
compares against the previous call on the SAME Process object, and
psutil.process_iter caches its instances across calls (checking PID reuse
itself), so the second walk onwards carries real numbers; a process born
between two walks shows 0 % until the next one — no reading yet, not a
wrong one.
"""
import time

import psutil

_WALK_SEC = 2.0
_TOP_N = 40

_LAST = {"ts": 0.0, "top": [], "total": 0}


def _actives() -> tuple[list[dict], int]:
    rows: list[dict] = []
    total = 0
    for p in psutil.process_iter(
            ["pid", "name", "cpu_percent", "memory_percent", "memory_info"]):
        total += 1
        try:
            info = p.info
            mem = info.get("memory_info")
            rows.append({
                "pid": int(info["pid"]),
                "name": (info.get("name") or "")[:40],
                "cpu_pct": round(float(info.get("cpu_percent") or 0.0), 1),
                "mem_pct": round(float(info.get("memory_percent") or 0.0), 1),
                "rss_mib": round((mem.rss if mem else 0) / 2**20, 1),
            })
        except (psutil.NoSuchProcess, psutil.AccessDenied, ValueError):
            continue
    return rows, total


def collect() -> dict:
    now = time.monotonic()
    if now - _LAST["ts"] < _WALK_SEC:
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
