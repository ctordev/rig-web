"""Usage & cost ledger: a persistent request journal + energy totals.

The engine keeps only the last ~20 finished requests in memory and zeroes its
counters on every restart; «Статистика» needs more than that. This module
samples, every 5 s:

  * GET /metrics          — finished requests (deduped by engine request id)
  * the gpu collector     — summed GPU power draw (nvidia-smi), integrated to Wh
  * turbostat (sudo -n)   — CPU package power (PkgWatt via MSR; RAPL domains are
                            dead on this EPYC kernel, so turbostat is the only
                            reader), integrated to Wh

into SQLite at data/usage.db (rsync-excluded: the journal survives deploys).
API-equivalent cost is derived on read from the prices stored in the meta
table, so editing a price recomputes the whole history retroactively.

Everything degrades quietly: engine down -> no new requests, GPU/CPU energy
keeps flowing; turbostat unavailable -> cpu_wh stays 0 (the UI shows "—").
"""
import json
import math
import shutil
import sqlite3
import subprocess
import threading
import time
from contextlib import contextmanager

import config
from . import gpu

_TICK_SEC = 5.0        # worker period: metrics + GPU energy
_CPU_EVERY = 2         # turbostat fork is heavy (~1 s): sample every 10 s
_CPU_HOLD_SEC = 30.0   # keep the last known CPU wattage for at most this gap

_SCHEMA = """
CREATE TABLE IF NOT EXISTS requests(
  id            TEXT PRIMARY KEY,   -- engine request id, the dedup key
  ts            REAL NOT NULL,      -- engine-side finish time (epoch s)
  model         TEXT NOT NULL,
  prompt_tokens INTEGER NOT NULL,
  reused        INTEGER NOT NULL,
  output_tokens INTEGER NOT NULL,
  prompt_ms     REAL NOT NULL,
  decode_ms     REAL NOT NULL,
  finish        TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS requests_ts ON requests(ts);
CREATE TABLE IF NOT EXISTS energy(
  hour   INTEGER PRIMARY KEY,       -- local-time hour start (epoch s)
  gpu_wh REAL NOT NULL DEFAULT 0,
  cpu_wh REAL NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT NOT NULL);
"""

# $ per 1M tokens + cache discount + money conversions — editable via the UI,
# applied retroactively on read
DEFAULT_PRICES = {
    "label": "deepseek-v3",
    "price_in_usd": 0.27,
    "price_out_usd": 1.10,
    "cached_factor": 0.26,   # a cached prompt token costs this fraction of a fresh one
    "usd_rub": 90.0,
    "tariff_rub_kwh": 6.0,   # ₽ per kWh
}
_PRICE_LIMITS = {
    "price_in_usd": (0.0, 1000.0),
    "price_out_usd": (0.0, 1000.0),
    "cached_factor": (0.0, 1.0),
    "usd_rub": (1.0, 10000.0),
    "tariff_rub_kwh": (0.0, 1000.0),
}

_db_lock = threading.Lock()
_worker_lock = threading.Lock()
_worker_started = False
_turbostat = shutil.which("turbostat")

# window name -> (span seconds or None for "all", bucket seconds)
_WINDOWS = {
    "day": (24 * 3600, 3600),
    "week": (7 * 86400, 86400),
    "month": (30 * 86400, 86400),
    "all": (None, 86400),
}


# ------------------------------------------------------------------ storage
def _connect() -> sqlite3.Connection:
    config.DATA_DIR.mkdir(parents=True, exist_ok=True)
    con = sqlite3.connect(config.USAGE_DB, timeout=5.0)
    con.execute("PRAGMA journal_mode=WAL")
    con.executescript(_SCHEMA)   # idempotent CREATE IF NOT EXISTS
    return con


@contextmanager
def _db():
    """Commit-on-success connection that is always closed (the worker runs on
    a 5 s period: a leaked handle per tick would exhaust the process)."""
    con = _connect()
    try:
        with con:
            yield con
    finally:
        con.close()


def _hour_start(ts: float) -> int:
    """Epoch seconds of the local-time hour containing ts (gmtoff per sample,
    so DST transitions bucket cleanly)."""
    off = time.localtime(ts).tm_gmtoff
    return int(ts - ((ts + off) % 3600))


def _add_energy(hour_ts: int, gpu_wh: float = 0.0, cpu_wh: float = 0.0) -> None:
    with _db_lock, _db() as con:
        con.execute(
            "INSERT INTO energy(hour, gpu_wh, cpu_wh) VALUES(?,?,?) "
            "ON CONFLICT(hour) DO UPDATE SET "
            "gpu_wh = gpu_wh + excluded.gpu_wh, cpu_wh = cpu_wh + excluded.cpu_wh",
            (hour_ts, gpu_wh, cpu_wh),
        )


def _record_requests(model: str, reqs: list) -> int:
    """INSERT OR IGNORE every finished request; ids dedup across polls."""
    if not reqs:
        return 0
    rows = []
    for r in reqs:
        try:
            rid = str(r["id"])
            rows.append((
                rid,
                float(r.get("time") or 0.0),
                model or "",
                max(0, int(r.get("prompt_tokens") or 0)),
                max(0, int(r.get("reused") or 0)),
                max(0, int(r.get("output_tokens") or 0)),
                max(0.0, float(r.get("prompt_ms") or 0.0)),
                max(0.0, float(r.get("decode_ms") or 0.0)),
                str(r.get("finish") or ""),
            ))
        except (KeyError, TypeError, ValueError):
            continue
    if not rows:
        return 0
    with _db_lock, _db() as con:
        con.executemany(
            "INSERT OR IGNORE INTO requests(id, ts, model, prompt_tokens, reused,"
            " output_tokens, prompt_ms, decode_ms, finish) VALUES(?,?,?,?,?,?,?,?,?)",
            rows,
        )
    return len(rows)


# ------------------------------------------------------------------ sampling
def _fetch_metrics():
    import urllib.request
    try:
        req = urllib.request.Request(config.STRATA_METRICS, method="GET")
        with urllib.request.urlopen(req, timeout=2.0) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        return data if isinstance(data, dict) else None
    except Exception:
        return None


def _cpu_power_w(now: float):
    """CPU package watts via turbostat (reads the AMD energy MSR as root)."""
    if config.FAKE:
        return 60.0 + 40.0 * (0.5 + 0.5 * math.sin(now / 17.0))
    if not _turbostat:
        return None
    try:
        out = subprocess.run(
            ["sudo", "-n", _turbostat, "-q", "-n", "1", "-i", "1", "-s", "PkgWatt"],
            capture_output=True, text=True, timeout=5.0,
        )
        if out.returncode != 0:
            return None
        vals = []
        for token in out.stdout.split():
            try:
                vals.append(float(token))
            except ValueError:
                pass
        return vals[-1] if vals else None
    except Exception:
        return None


_fake_state = {"req_no": 0, "prompt": 9000.0, "out": 0.0}


def _fake_metrics(now: float):
    """Synthetic finished requests every ~3 ticks so fake mode has history."""
    _fake_state["req_no"] += 1
    n = _fake_state["req_no"]
    if n % 3 != 0:
        return {"engine": {"model": "qwen4-35b-a3b-ud-q4_k_xl-p16-256k"}, "requests": []}
    prompt = _fake_state["prompt"] + 400.0
    reused = prompt * (0.80 + 0.15 * (0.5 + 0.5 * math.sin(now / 41.0)))
    out = 150.0 + 900.0 * abs(math.sin(now / 23.0))
    _fake_state["prompt"], _fake_state["out"] = prompt, out
    return {
        "engine": {"model": "qwen4-35b-a3b-ud-q4_k_xl-p16-256k"},
        "requests": [{
            "id": f"fake-{int(now)}-{n}",
            "time": now,
            "finish": "stop",
            "prompt_tokens": int(prompt),
            "reused": int(reused),
            "output_tokens": int(out),
            "prompt_ms": (prompt - reused) / 900.0 * 1000.0,
            "decode_ms": out / 70.0 * 1000.0,
        }],
    }


def _worker_loop():
    last_gpu: float | None = None
    last_cpu: float | None = None
    last_cpu_w: float | None = None
    tick = 0
    while True:
        t0 = time.monotonic()
        now = time.time()
        try:
            # 1. finished requests (engine session only; ids dedup)
            data = _fake_metrics(now) if config.FAKE else _fetch_metrics()
            if data:
                _record_requests(str((data.get("engine") or {}).get("model") or ""),
                                 data.get("requests") or [])
            # 2. GPU energy — every tick, whatever the engine state
            power = sum(g.get("power_w") or 0.0 for g in gpu.collect()["gpus"])
            if last_gpu is not None and 0 < now - last_gpu < 4 * _TICK_SEC:
                _add_energy(_hour_start(now), gpu_wh=power * (now - last_gpu) / 3600.0)
            last_gpu = now
            # 3. CPU energy — every second tick; hold the last reading briefly
            # across a failed sample so a single hiccup does not punch a hole
            if tick % _CPU_EVERY == 0:
                w = _cpu_power_w(now)
                if w is None and last_cpu_w is not None and last_cpu is not None \
                        and now - last_cpu <= _CPU_HOLD_SEC:
                    w = last_cpu_w
                if w is not None and last_cpu is not None and 0 < now - last_cpu < 8 * _TICK_SEC * _CPU_EVERY:
                    _add_energy(_hour_start(now), cpu_wh=w * (now - last_cpu) / 3600.0)
                if w is not None:
                    last_cpu_w = w
                last_cpu = now
            tick += 1
        except Exception:
            pass
        time.sleep(max(0.05, _TICK_SEC - (time.monotonic() - t0)))


def start_worker() -> None:
    global _worker_started
    if not _worker_started:
        with _worker_lock:
            if not _worker_started:
                _worker_started = True
                threading.Thread(target=_worker_loop, daemon=True,
                                 name="rig-web-usage").start()


# -------------------------------------------------------------------- prices
def get_prices() -> dict:
    prices = dict(DEFAULT_PRICES)
    try:
        with _db_lock, _db() as con:
            row = con.execute("SELECT value FROM meta WHERE key='prices'").fetchone()
        if row:
            stored = json.loads(row[0])
            if isinstance(stored, dict):
                prices.update(stored)
    except Exception:
        pass
    return prices


def set_prices(patch: dict) -> dict:
    prices = get_prices()
    for key, (lo, hi) in _PRICE_LIMITS.items():
        if key in patch and patch[key] is not None:
            prices[key] = min(hi, max(lo, float(patch[key])))
    if "label" in patch and patch["label"] is not None:
        prices["label"] = str(patch["label"])[:48]
    with _db_lock, _db() as con:
        con.execute("INSERT INTO meta(key, value) VALUES('prices', ?) "
                    "ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                    (json.dumps(prices),))
    return prices


# --------------------------------------------------------------------- stats
def _usd_for(prompt_sum: float, reused_sum: float, out_sum: float, p: dict) -> float:
    fresh = max(prompt_sum - reused_sum, 0.0)
    return (fresh * p["price_in_usd"] + reused_sum * p["price_in_usd"] * p["cached_factor"]
            + out_sum * p["price_out_usd"]) / 1e6


def get_stats(window: str = "week") -> dict:
    if window not in _WINDOWS:
        window = "week"
    span, bucket = _WINDOWS[window]
    prices = get_prices()
    now = time.time()
    with _db_lock, _db() as con:
        first_ts = con.execute(
            "SELECT MIN(t) FROM (SELECT MIN(ts) t FROM requests UNION ALL "
            "SELECT MIN(hour) t FROM energy)").fetchone()[0]
        frm = first_ts if span is None and first_ts else (now - span if span else now - 30 * 86400)
        frm = min(frm, now)
        # local-time alignment: buckets start at local midnight / full hours
        off = time.localtime(frm).tm_gmtoff
        start = frm - ((frm + off) % bucket)
        stop = now - ((now + time.localtime(now).tm_gmtoff) % bucket) + bucket
        sums = con.execute(
            "SELECT COUNT(*), COALESCE(SUM(prompt_tokens),0), COALESCE(SUM(reused),0),"
            " COALESCE(SUM(output_tokens),0), COALESCE(SUM(prompt_ms),0),"
            " COALESCE(SUM(decode_ms),0)"
            " FROM requests WHERE ts>=? AND ts<?", (frm, stop)).fetchone()
        tok = {
            "requests": sums[0], "prompt_tokens": sums[1], "reused": sums[2],
            "output_tokens": sums[3], "prompt_ms": sums[4], "decode_ms": sums[5],
        }
        e_sums = con.execute(
            "SELECT COALESCE(SUM(gpu_wh),0), COALESCE(SUM(cpu_wh),0) FROM energy"
            " WHERE hour>=? AND hour<?", (start, stop)).fetchone()
        rows = con.execute(
            "SELECT CAST((ts - ?) / ? AS INT) b, COUNT(*), SUM(prompt_tokens),"
            " SUM(reused), SUM(output_tokens) FROM requests WHERE ts>=? AND ts<?"
            " GROUP BY b", (start, bucket, frm, stop)).fetchall()
        erows = con.execute(
            "SELECT CAST((hour - ?) / ? AS INT) b, SUM(gpu_wh), SUM(cpu_wh)"
            " FROM energy WHERE hour>=? AND hour<? GROUP BY b",
            (start, bucket, start, stop)).fetchall()
        models = con.execute(
            "SELECT model, COUNT(*), SUM(prompt_tokens), SUM(reused),"
            " SUM(output_tokens), SUM(decode_ms), MAX(ts) FROM requests"
            " WHERE ts>=? AND ts<? GROUP BY model ORDER BY SUM(prompt_tokens)+"
            " SUM(output_tokens) DESC LIMIT 12", (frm, stop)).fetchall()

    by_b = {r[0]: r for r in rows}
    eby_b = {r[0]: r for r in erows}
    buckets = []
    n = int(max(1, min(400, (stop - start) / bucket)))
    for i in range(n):
        b = start + i * bucket
        r = by_b.get(i)
        e = eby_b.get(i)
        prompt = r[1] if r else 0
        reused = min(r[2], prompt) if r else 0
        out = r[3] if r else 0
        buckets.append({
            "t": b,
            "requests": r[0] if r else 0,
            "prompt": prompt,
            "reused": reused,
            "output": out,
            "gpu_wh": round(e[1], 2) if e else 0.0,
            "cpu_wh": round(e[2], 2) if e else 0.0,
            "api_cost_usd": round(_usd_for(prompt, reused, out, prices), 6),
        })

    reused_total = min(tok["reused"], tok["prompt_tokens"])
    api_usd = _usd_for(tok["prompt_tokens"], reused_total, tok["output_tokens"], prices)
    # what the cache hits saved at the fresh-token price
    cache_saved_usd = reused_total * prices["price_in_usd"] * (1 - prices["cached_factor"]) / 1e6
    energy_wh = {"gpu": round(e_sums[0], 1), "cpu": round(e_sums[1], 1)}
    return {
        "window": window,
        "bucket_sec": bucket,
        "from": frm,
        "to": stop,
        "first_ts": first_ts,
        "totals": {
            **tok,
            "reused": reused_total,
            "api_cost_usd": round(api_usd, 6),
            "api_cost_rub": round(api_usd * prices["usd_rub"], 4),
            "cache_saved_usd": round(cache_saved_usd, 6),
            "energy_wh": energy_wh,
            "energy_rub": round((e_sums[0] + e_sums[1]) / 1000.0 * prices["tariff_rub_kwh"], 4),
        },
        "buckets": buckets,
        "by_model": [
            {
                "model": mrow[0] or "—",
                "requests": mrow[1], "prompt": mrow[2], "reused": min(mrow[3], mrow[2]),
                "output": mrow[4], "decode_ms": mrow[5], "last_ts": mrow[6],
                "api_cost_usd": round(_usd_for(mrow[2], min(mrow[3], mrow[2]), mrow[4], prices), 6),
            }
            for mrow in models
        ],
        "prices": prices,
    }


def reset(model: str | None = None) -> dict:
    """Wipe the journal; the price settings stay.

    Without a model: everything (requests + energy). With one: only that
    model's request rows — energy is a whole-rig measurement and cannot be
    attributed to a model, so it stays untouched."""
    with _db_lock, _db() as con:
        if model:
            rq = con.execute("DELETE FROM requests WHERE model=?",
                             (model,)).rowcount
            return {"ok": True, "model": model,
                    "deleted": {"requests": rq or 0, "energy_rows": 0}}
        rq = con.execute("SELECT COUNT(*) FROM requests").fetchone()[0]
        en = con.execute("SELECT COUNT(*) FROM energy").fetchone()[0]
        con.execute("DELETE FROM requests")
        con.execute("DELETE FROM energy")
    return {"ok": True, "model": None,
            "deleted": {"requests": rq, "energy_rows": en}}
