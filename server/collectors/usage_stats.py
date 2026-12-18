"""The public API surface: prices, /api/stats assembly, reset, stage times.

get_prices()/set_prices() over the meta table, get_stats() (window buckets,
totals, speeds, by-model), the journal reset and the persisted ComfyUI
stage-time helpers.
"""
import bisect
import json
import math
import time

import config

from . import usage_ingest
from .usage_ingest import _RESET_IDS, _bound_reset_ids, _forget_seen, \
    _remember_reset_ids
from .usage_store import _db, _db_lock, _set_meta


# the facade forwards ``time`` for clock injection, so local-calendar
# conversion must not go through the rebindable name: a fake clock provides
# localtime(), but mktime() is a property of the real timezone database
_STDLIB_TIME = time


# $ per 1M tokens + money conversions — editable via the UI, applied
# retroactively on read. Reused (cache-hit) tokens carry their own price:
# hosted APIs bill cached input separately, so it is an explicit $/M field;
# older stored settings carrying a cached_factor multiplier are migrated on
# read.
DEFAULT_PRICES = {
    "label": "deepseek-v3",
    "price_in_usd": 0.27,
    "price_cached_usd": 0.07,
    "price_out_usd": 1.10,
    "usd_rub": 90.0,
    "tariff_rub_kwh": 6.0,   # ₽ per kWh
}
_PRICE_LIMITS = {
    "price_in_usd": (0.0, 1000.0),
    "price_cached_usd": (0.0, 1000.0),
    "price_out_usd": (0.0, 1000.0),
    "usd_rub": (1.0, 10000.0),
    "tariff_rub_kwh": (0.0, 1000.0),
}


# window name -> (span seconds or None for "all", bucket seconds)
_WINDOWS = {
    "day": (24 * 3600, 3600),
    "week": (7 * 86400, 86400),
    "month": (30 * 86400, 86400),
    "all": (None, 86400),
}


def _local_day_start(ts: float) -> int:
    """Epoch seconds of the local midnight of the calendar date holding ts.

    Computed from the local *calendar date* via mktime(..., tm_isdst=-1), not
    by subtracting the wall-clock time or by a fixed 86400-second grid. Both
    of those are wrong on a DST transition day: after spring-forward,
    ``ts - 12h`` is 23:00 of the previous day, and a 23/25-hour day shifts a
    fixed grid by an hour. mktime resolves midnight in the correct offset for
    that date."""
    lt = time.localtime(ts)
    return int(_STDLIB_TIME.mktime(
        (lt.tm_year, lt.tm_mon, lt.tm_mday, 0, 0, 0, 0, 0, -1)))


def _next_local_day_start(day_start: float) -> int:
    """Local midnight after `day_start` (a local midnight).

    +36 h lands in the middle of the next local day for both 23 h and 25 h
    DST days; taking that instant's date midnight yields the next boundary.
    """
    nxt = _local_day_start(day_start + 36 * 3600)
    if nxt <= day_start:       # defensive: never loop on one boundary
        nxt = _local_day_start(day_start + 48 * 3600)
    if nxt <= day_start:
        nxt = int(day_start) + 86400
    return nxt


def _local_day_bounds(start: int, stop: int) -> list[int]:
    """[start, next midnight, …, stop] for a daily bucket range."""
    bounds = [start]
    while bounds[-1] < stop:
        bounds.append(_next_local_day_start(bounds[-1]))
    return bounds


# -------------------------------------------------------------------- prices
def _as_finite_float(value) -> float | None:
    try:
        f = float(value)
    except (TypeError, ValueError, OverflowError):
        return None
    return f if math.isfinite(f) else None


def _migrate_prices(prices: dict) -> dict:
    """cached_factor (legacy) -> explicit price_cached_usd; the multiplier key
    disappears so the UI and the stored JSON have exactly one cached price.
    Without a stored factor nothing is invented: the default fills in later.

    A legacy factor is a multiplier, so it is clamped to 0..1 and the derived
    price to its configured limits. An explicit price_cached_usd always wins
    over the factor (the API accepts both during the transition)."""
    factor = prices.pop("cached_factor", None)
    for key, (lo, hi) in _PRICE_LIMITS.items():
        if key in prices:
            value = _as_finite_float(prices[key])
            if value is None:
                prices.pop(key, None)
            else:
                prices[key] = min(hi, max(lo, value))
    if prices.get("price_cached_usd") is None and factor is not None:
        factor = _as_finite_float(factor)
        if factor is not None:
            factor = min(1.0, max(0.0, factor))
            base = _as_finite_float(prices.get("price_in_usd"))
            if base is None:
                base = DEFAULT_PRICES["price_in_usd"]
            lo_in, hi_in = _PRICE_LIMITS["price_in_usd"]
            base = min(hi_in, max(lo_in, base))
            lo, hi = _PRICE_LIMITS["price_cached_usd"]
            prices["price_cached_usd"] = min(hi, max(lo, base * factor))
    return prices


def _default_prices() -> dict:
    """DEFAULT_PRICES with the RIG_WEB_USD_RUB / RIG_WEB_TARIFF_RUB_KWH seeds
    applied — a fresh install on another currency or tariff starts from the
    machine's numbers. Stored prices (the meta row) still win over both. A
    malformed (or negative) env value is config.py's problem, not this
    function's: the import warns with the variable and the value named and
    hands over None, which falls through to the default below."""
    prices = dict(DEFAULT_PRICES)
    # config validates both variables at import time (None = unset or invalid,
    # already warned about there); the `if` + _as_finite_float pair stays as a
    # second line of defence so a value that slips through keeps the default
    # instead of raising SystemExit per request — SystemExit is not an
    # Exception and would kill the handler thread instead of degrading
    if config.USD_RUB:
        value = _as_finite_float(config.USD_RUB)
        if value is not None:
            prices["usd_rub"] = value
    if config.TARIFF_RUB_KWH:
        value = _as_finite_float(config.TARIFF_RUB_KWH)
        if value is not None:
            prices["tariff_rub_kwh"] = value
    return prices


def _read_prices(con) -> dict:
    """Stored prices over the defaults; raises nothing a caller must handle
    beyond sqlite/json errors (get_prices turns those into the defaults)."""
    prices = _default_prices()
    row = con.execute("SELECT value FROM meta WHERE key='prices'").fetchone()
    if row:
        stored = json.loads(row[0])
        if isinstance(stored, dict):
            # migrate the stored dict first: a legacy cached_factor must
            # win over the default cached price, not be shadowed by it
            prices.update(_migrate_prices(stored))
    return prices


def get_prices() -> dict:
    # no starter map here: this path never reads it, and a cold first connect
    # resolves one lazily inside _connect() only if a migration needs it
    try:
        with _db_lock, _db() as con:
            return _read_prices(con)
    except Exception:
        return _default_prices()


def set_prices(patch: dict) -> dict:
    # read-modify-write under one lock: two overlapping PUTs must not lose
    # each other's fields (single-admin LAN, but it costs nothing)
    with _db_lock, _db() as con:
        try:
            prices = _read_prices(con)
        except Exception:
            prices = _default_prices()  # unreadable settings: start over
        explicit_cached = False
        for key, (lo, hi) in _PRICE_LIMITS.items():
            if key in patch and patch[key] is not None:
                value = _as_finite_float(patch[key])
                if value is not None:
                    prices[key] = min(hi, max(lo, value))
                    if key == "price_cached_usd":
                        explicit_cached = True
        # legacy API shape: a cached_factor PUT rewrites the explicit cached
        # price only when the caller did not send an explicit one
        if patch.get("cached_factor") is not None and not explicit_cached:
            factor = _as_finite_float(patch["cached_factor"])
            if factor is not None:
                factor = min(1.0, max(0.0, factor))
                # full precision in storage; the UI rounds on output
                prices["price_cached_usd"] = prices["price_in_usd"] * factor
        if "label" in patch and patch["label"] is not None:
            prices["label"] = str(patch["label"])[:48]
        _set_meta(con, "prices", json.dumps(prices, allow_nan=False))
        return prices


# --------------------------------------------------------------------- stats
def _usd_for(prompt_sum: float, reused_sum: float, out_sum: float, p: dict) -> float:
    """Fresh prompt at the full input price, reused tokens at the cached price."""
    fresh = max(prompt_sum - reused_sum, 0.0)
    return (fresh * p["price_in_usd"] + reused_sum * p["price_cached_usd"]
            + out_sum * p["price_out_usd"]) / 1e6


def _model_active(model: str, pars: dict) -> bool:
    """Whether the model still has a starter on the rig.

    The journal outlives the config. A failed starter scan (a ParallelMap
    with ``ok=False``) knows nothing, so nobody is blamed and every row stays
    active — the historical behaviour. A successful scan, including a
    successfully empty catalogue, is authoritative: a named model missing
    from it is inactive, while an unnamed journal row ("") is never accused.
    A plain dict has no status and counts as a successful scan.
    """
    if not getattr(pars, "ok", True):
        return True
    return not model or model in pars


def _finite_or_zero(value) -> float:
    """A finite float for the response, or 0.0 for Inf/NaN/garbage.

    Old journals may already carry a poisoned energy row; the stats answer
    must stay JSON-serialisable (allow_nan=False) even then.
    """
    number = _as_finite_float(value)
    return number if number is not None else 0.0


def _finite_num(value):
    """A finite number for the response, preserving the normal type.

    SQLite SUM/MAX over a poisoned legacy row can be Inf or NaN; every numeric
    field the stats response carries goes through here. Normal integers stay
    integers (the API shape), normal floats stay floats, and garbage becomes 0.
    """
    if isinstance(value, bool):
        return int(value)
    if isinstance(value, int):
        return value
    number = _as_finite_float(value)
    return number if number is not None else 0


def _safe_ratio(numerator, denominator) -> float:
    """numerator / (denominator / 1000), finite or 0.0.

    Both operands are already _finite_num-sanitized; a legacy denominator
    close to zero can still overflow the float division, so the result is
    checked before it reaches round()/JSON.
    """
    return _finite_or_zero(numerator / (denominator / 1000.0))


def _by_model_row(mrow, prices: dict, pars: dict) -> dict:
    """One agg_model row -> the by_model element of the API.

    Every numeric field is sanitized: a legacy Inf/NaN in any rollup column
    must not make /api/stats unserialisable (JSONResponse allow_nan=False).
    """
    requests = _finite_num(mrow[1])
    prompt = _finite_num(mrow[2])
    reused = min(_finite_num(mrow[3]), prompt)
    out = _finite_num(mrow[4])
    decode_ms = _finite_num(mrow[5])
    last_ts = _finite_num(mrow[6])
    return {
        "model": mrow[0] or "—",
        "model_raw": mrow[0] or "",
        "requests": requests,
        "prompt": prompt,
        "reused": reused,
        "fresh": max(prompt - reused, 0),
        "output": out,
        "decode_ms": decode_ms,
        "last_ts": last_ts,
        "api_cost_usd": round(
            _finite_or_zero(_usd_for(prompt, reused, out, prices)), 6),
        # false when a successful starter scan no longer lists the model; a
        # failed scan blames nobody, and an unnamed journal row ("—") is
        # never accused
        "active": _model_active(mrow[0], pars),
    }


def _speed_row(s, pars: dict) -> dict:
    """One agg_speed row -> the speeds element of the API. Shared by
    get_stats() and get_speeds() so the two answers cannot drift.

    Every numeric field is sanitized: a legacy Inf/NaN in agg_speed must not
    make /api/stats unserialisable (JSONResponse allow_nan=False).
    """
    requests = _finite_num(s[1])
    solo_requests = _finite_num(s[2])
    solo_output = _finite_num(s[3])
    solo_ms = _finite_num(s[4])
    multi_requests = _finite_num(s[5])
    multi_output = _finite_num(s[6])
    multi_ms = _finite_num(s[7])
    return {
        "model": s[0],
        "model_raw": s[0] or "",
        "requests": requests,
        "solo_requests": solo_requests,
        # GEN path: requests that decoded without overlapping another
        "tps_stream": _safe_ratio(solo_output, solo_ms) if solo_ms > 0 else 0.0,
        "multi_requests": multi_requests,
        # slot path: total throughput of the overlapping runs
        "tps": _safe_ratio(multi_output, multi_ms) if multi_ms > 0 else 0.0,
        "active": _model_active(s[0], pars),
    }


_SPEED_QUERY = (
    "SELECT model, requests, solo_requests, solo_output, solo_ms,"
    " multi_requests, multi_output, multi_union_ms FROM agg_speed")


def get_stats(window: str = "week", from_ts=None, to_ts=None) -> dict:
    now = time.time()

    # custom range: explicit [from, to) in epoch seconds; the bucket follows
    # the span (hours up to 2 days, days beyond), the range is capped so the
    # response never exceeds the ~366 daily buckets
    custom = None
    if window == "custom":
        try:
            f, t = float(from_ts), float(to_ts)
            if not math.isfinite(f) or not math.isfinite(t):
                raise ValueError("custom window needs finite bounds")
            if f <= 0 or t <= 0:
                raise ValueError("custom window needs positive bounds")
            # clamp both ends to now first, then cap the span: the other order
            # lets a far-future `to` push `from` past `to` (and localtime
            # overflow on 1e308)
            t = min(t, now)
            f = min(f, now)
            f = max(f, t - 366 * 86400)
            if not f < t:
                raise ValueError("custom window needs from < to after clamp")
            custom = (f, t)
        except (TypeError, ValueError, OverflowError):
            window = "week"   # garbage parameters -> the default window
            custom = None
    if window not in _WINDOWS and window != "custom":
        window = "week"

    pars = usage_ingest._parallel_map()   # a cold first connect migrates: resolve before the lock
    with _db_lock, _db(pars) as con:
        # prices ride the same connection as the stats: one poll is one
        # SQLite connection, and the response cannot mix two price reads
        try:
            prices = _read_prices(con)
        except Exception:
            prices = _default_prices()   # unreadable settings: start over
        # the read path sums the hour rollups, never the raw journal: ~24 rows
        # a day no matter how many requests piled up, and the window aligns to
        # the same hour boundaries the buckets use
        first_ts = con.execute(
            "SELECT MIN(t) FROM (SELECT MIN(hour) t FROM agg_hour UNION ALL "
            "SELECT MIN(hour) t FROM energy)").fetchone()[0]
        first_ts = _as_finite_float(first_ts)
        if first_ts is not None:
            # a malformed legacy timestamp must not overflow localtime();
            # a future first row is not a meaningful start either
            first_ts = min(first_ts, now) if first_ts > 0 else None
        if window == "custom":
            frm, stop_ts = custom
            bucket = 3600 if stop_ts - frm <= 48 * 3600 else 86400
        else:
            span, bucket = _WINDOWS[window]
            frm = first_ts if span is None and first_ts else (now - span if span else now - 30 * 86400)
            frm = min(frm, now)
            stop_ts = None
        # local-time alignment: buckets start at local midnight / full hours.
        # Daily buckets follow the calendar, not a fixed 86400-second grid:
        # a DST day is 23 or 25 hours, so a fixed grid would shift the bucket
        # boundary by an hour after the transition and mis-file the rows.
        daily = bucket == 86400
        if daily:
            start = _local_day_start(frm)
            if stop_ts is not None:
                # the local day holding the last requested second, exclusive
                stop = _next_local_day_start(_local_day_start(stop_ts - 1))
            else:
                stop = _next_local_day_start(_local_day_start(now))
            if stop <= start:
                stop = _next_local_day_start(start)
        else:
            off = time.localtime(frm).tm_gmtoff
            start = frm - ((frm + off) % bucket)
            if stop_ts is not None:
                # the bucket holding the last requested second, exclusive end
                stop = (stop_ts - 1) - ((stop_ts - 1 + time.localtime(stop_ts).tm_gmtoff) % bucket) + bucket
            else:
                stop = now - ((now + time.localtime(now).tm_gmtoff) % bucket) + bucket
        sums = con.execute(
            "SELECT COALESCE(SUM(requests),0), COALESCE(SUM(prompt),0),"
            " COALESCE(SUM(reused),0), COALESCE(SUM(output),0),"
            " COALESCE(SUM(prompt_ms),0), COALESCE(SUM(decode_ms),0)"
            " FROM agg_hour WHERE hour>=? AND hour<?", (start, stop)).fetchone()
        tok = {
            "requests": _finite_num(sums[0]),
            "prompt_tokens": _finite_num(sums[1]),
            "reused": _finite_num(sums[2]),
            "output_tokens": _finite_num(sums[3]),
            "prompt_ms": _finite_num(sums[4]),
            "decode_ms": _finite_num(sums[5]),
        }
        e_sums = con.execute(
            "SELECT COALESCE(SUM(gpu_wh),0), COALESCE(SUM(cpu_wh),0),"
            " COALESCE(SUM(gpu_meas_s),0), COALESCE(SUM(cpu_meas_s),0) FROM energy"
            " WHERE hour>=? AND hour<?", (start, stop)).fetchone()
        if daily:
            # bucket index per local calendar day: the day boundaries come
            # from the wall clock, so 23 h/25 h DST days stay one bucket and
            # the rows of each local day sum into their own bar
            day_starts = _local_day_bounds(start, stop)
            n_all = max(1, len(day_starts) - 1)
            by_b: dict = {}
            for hour, rq, prompt, reused, out in con.execute(
                    "SELECT hour, requests, prompt, reused, output"
                    " FROM agg_hour WHERE hour>=? AND hour<?", (start, stop)):
                i = bisect.bisect_right(day_starts, hour) - 1
                if 0 <= i < n_all:
                    acc = by_b.setdefault(i, [0, 0, 0, 0])
                    acc[0] += rq
                    acc[1] += prompt
                    acc[2] += reused
                    acc[3] += out
            eby_b: dict = {}
            for hour, gpu_wh, cpu_wh, gpu_s, cpu_s in con.execute(
                    "SELECT hour, gpu_wh, cpu_wh, gpu_meas_s, cpu_meas_s"
                    " FROM energy WHERE hour>=? AND hour<?", (start, stop)):
                i = bisect.bisect_right(day_starts, hour) - 1
                if 0 <= i < n_all:
                    acc = eby_b.setdefault(i, [i, 0.0, 0.0, 0.0, 0.0])
                    acc[1] += gpu_wh
                    acc[2] += cpu_wh
                    acc[3] += gpu_s
                    acc[4] += cpu_s
        else:
            day_starts = None
            n_all = max(1, int((stop - start) // bucket))
            # GROUP BY/SUM like the energy query below: one daily bucket holds
            # up to 24 hour rows; a plain SELECT would let the repeats
            # overwrite each other and a single hour survive
            rows = con.execute(
                "SELECT CAST((hour - ?) / ? AS INT) b, SUM(requests),"
                " SUM(prompt), SUM(reused), SUM(output)"
                " FROM agg_hour WHERE hour>=? AND hour<? GROUP BY b",
                (start, bucket, start, stop)).fetchall()
            erows = con.execute(
                "SELECT CAST((hour - ?) / ? AS INT) b, SUM(gpu_wh), SUM(cpu_wh),"
                " SUM(gpu_meas_s), SUM(cpu_meas_s)"
                " FROM energy WHERE hour>=? AND hour<? GROUP BY b",
                (start, bucket, start, stop)).fetchall()
            by_b = {r[0]: r[1:] for r in rows}
            eby_b = {r[0]: r for r in erows}
        models = con.execute(
            "SELECT model, SUM(requests), SUM(prompt), SUM(reused),"
            " SUM(output), SUM(decode_ms), MAX(last_ts) FROM agg_model"
            " WHERE hour>=? AND hour<? GROUP BY model"
            # the model tie-break keeps the top-12 composition deterministic
            # when two models share the prompt+output sum: without it the
            # boundary row migrated between polls and the table twitched
            " ORDER BY SUM(prompt)+SUM(output) DESC, model LIMIT 12",
            (start, stop)).fetchall()
        # rolling speed windows are window-independent: the last 1000 uses
        # of each path (GEN vs slots), each on its own
        speeds = con.execute(_SPEED_QUERY).fetchall()

    buckets = []
    # the response caps at 400 buckets; a window spanning more (window=all
    # over an old journal) keeps the NEWEST 400 — totals above still cover
    # the whole range
    first_b = n_all - 400 if n_all > 400 else 0
    for i in range(first_b, n_all):
        b = day_starts[i] if daily else start + i * bucket
        r = by_b.get(i)
        e = eby_b.get(i)
        requests = _finite_num(r[0]) if r else 0
        prompt = _finite_num(r[1]) if r else 0
        reused = min(_finite_num(r[2]), prompt) if r else 0
        out = _finite_num(r[3]) if r else 0
        buckets.append({
            "t": b,
            "requests": requests,
            "prompt": prompt,
            "fresh": max(prompt - reused, 0),
            "reused": reused,
            "output": out,
            "gpu_wh": round(_finite_or_zero(e[1]), 2) if e else 0.0,
            "cpu_wh": round(_finite_or_zero(e[2]), 2) if e else 0.0,
            "measured_sec": round(max(_finite_or_zero(e[3]),
                                      _finite_or_zero(e[4])), 1) if e else 0.0,
            "api_cost_usd": round(
                _finite_or_zero(_usd_for(prompt, reused, out, prices)), 6),
        })

    reused_total = min(tok["reused"], tok["prompt_tokens"])
    api_usd = _finite_or_zero(
        _usd_for(tok["prompt_tokens"], reused_total, tok["output_tokens"],
                 prices))
    # a legacy row may carry Inf/NaN from before the write-side guard: the
    # response must stay finite (JSONResponse allow_nan=False) regardless
    e_gpu_wh = _finite_or_zero(e_sums[0])
    e_cpu_wh = _finite_or_zero(e_sums[1])
    e_gpu_s = _finite_or_zero(e_sums[2])
    e_cpu_s = _finite_or_zero(e_sums[3])
    energy_wh = {"gpu": round(e_gpu_wh, 1), "cpu": round(e_cpu_wh, 1)}
    # seconds the collectors actually measured in the range — GPU ticks every
    # 5 s and CPU every second tick, so the larger is the covered time; the UI
    # divides Wh by it for «average power» (the window itself can be far longer)
    measured_sec = round(max(e_gpu_s, e_cpu_s), 1)
    tz_offset = time.localtime(now).tm_gmtoff
    return {
        "window": window,
        "bucket_sec": bucket,
        "from": frm,
        "to": stop,
        "first_ts": first_ts,
        # the rig's local UTC offset at ``now``: the frontend labels daily
        # buckets and manual ranges on the rig's calendar, not the browser's
        "server_tz_offset_sec": int(tz_offset or 0),
        "totals": {
            **tok,
            "reused": reused_total,
            "fresh": max(tok["prompt_tokens"] - reused_total, 0),
            "api_cost_usd": round(api_usd, 6),
            "api_cost_rub": round(
                _finite_or_zero(api_usd * prices["usd_rub"]), 4),
            "energy_wh": energy_wh,
            "measured_sec": measured_sec,
            "energy_rub": round(_finite_or_zero(
                (e_gpu_wh + e_cpu_wh) / 1000.0
                * prices["tariff_rub_kwh"]), 4),
        },
        "buckets": buckets,
        "speeds": [_speed_row(s, pars) for s in speeds],
        "by_model": [_by_model_row(mrow, prices, pars) for mrow in models],
        "prices": prices,
    }


def get_speeds() -> list[dict]:
    """The rolling speed windows on their own — the /api/models `speeds`
    field: the same agg_speed rows and active flag the /api/stats speeds
    carry, on their own rolling windows (the last 1000 uses of each path per
    model) and independent of any report window.

    A SQLite failure raises: «no journal yet» and «journal unreadable» must
    not look the same to the caller — the /api/models route degrades the
    field to [] instead of reporting an empty journal as an error."""
    # the starter map resolves before the lock, exactly as get_stats does:
    # a cold first connect migrates and needs it ready-made
    pars = usage_ingest._parallel_map()
    with _db_lock, _db(pars) as con:
        rows = con.execute(_SPEED_QUERY).fetchall()
    return [_speed_row(s, pars) for s in rows]


def reset(model: str | None = None) -> dict:
    """Wipe the journal; the price settings and ComfyUI stage times stay.

    `model is None` is the full reset: requests, energy and all rollups are
    cleared. `model` is a raw journal value, so the empty string clears only
    the unnamed rows; it is NOT the display placeholder "—".

    A per-model reset subtracts that model's hourly rollup from agg_hour and
    deletes its agg_model/agg_speed/requests rows. It must not rebuild the
    other models from raw: raw is pruned after retention while agg_hour and
    agg_model are the long history. Energy is a whole-rig measurement and
    stays untouched.

    The wipe holds against the engine's own history: it keeps a deque of
    finished requests and re-offers every id in it, so the deleted ids are
    merged into the persistent reset_guard (never replaced) and
    _record_requests skips them, across restarts too. The in-memory seen-set
    and the telemetry slot map are dropped with the rows."""
    with _db_lock, _db() as con:
        if model is not None:
            guarded_ids = _remember_reset_ids(con, model)
            # subtract this model's contribution from the long hour rollups;
            # agg_model is the per-model breakdown that makes it exact
            rows = con.execute(
                "SELECT hour, requests, prompt, reused, output, prompt_ms,"
                " decode_ms FROM agg_model WHERE model=?", (model,)).fetchall()
            for hour, rq, p, ru, out, pms, dms in rows:
                # MAX(0, …): a divergence between the rollups would otherwise
                # push the hour's counters negative and every read downstream
                # would carry the bogus number
                con.execute(
                    "UPDATE agg_hour SET requests=MAX(0, requests-?),"
                    " prompt=MAX(0, prompt-?), reused=MAX(0, reused-?),"
                    " output=MAX(0, output-?), prompt_ms=MAX(0, prompt_ms-?),"
                    " decode_ms=MAX(0, decode_ms-?) WHERE hour=?",
                    (rq, p, ru, out, pms, dms, hour))
            # drop only rows that are now empty; another model's history in
            # the same hour keeps the row alive
            con.execute(
                "DELETE FROM agg_hour WHERE requests<=0 AND prompt<=0"
                " AND reused<=0 AND output<=0 AND prompt_ms<=0.000001"
                " AND decode_ms<=0.000001")
            rq = con.execute("DELETE FROM requests WHERE model=?",
                             (model,)).rowcount
            con.execute("DELETE FROM agg_model WHERE model=?", (model,))
            con.execute("DELETE FROM agg_speed WHERE model=?", (model,))
            out = {"ok": True, "model": model,
                   "deleted": {"requests": rq or 0, "energy_rows": 0}}
        else:
            rq = con.execute("SELECT COUNT(*) FROM requests").fetchone()[0]
            en = con.execute("SELECT COUNT(*) FROM energy").fetchone()[0]
            guarded_ids = _remember_reset_ids(con, None)
            con.execute("DELETE FROM requests")
            con.execute("DELETE FROM energy")
            con.execute("DELETE FROM agg_hour")
            con.execute("DELETE FROM agg_model")
            con.execute("DELETE FROM agg_speed")
            out = {"ok": True, "model": None,
                   "deleted": {"requests": rq, "energy_rows": en}}
    # the guard rows are durable now; only then update the fast path (a
    # rollback must not leave ids blocked in memory)
    _RESET_IDS.update(guarded_ids)
    _bound_reset_ids()
    _forget_seen()
    return out


def save_comfy_stage_times(rows: list) -> None:
    """Upsert the per-model per-stage timing windows of ComfyUI runs.

    comfy.py keeps the per-run log in memory and flushes the merged windows
    here (``samples``: JSON of the ≤25 last durations, the rest derived from
    them), so the estimates the ComfyUI tab quotes survive a rig-web
    restart; an empty list is a no-op."""
    if not rows:
        return
    with _db_lock, _db() as con:
        con.executemany(
            "INSERT INTO comfy_stage_times(model, stage, runs, total_sec,"
            " last_sec, first, samples, updated) VALUES(?,?,?,?,?,?,?,?)"
            " ON CONFLICT(model, stage) DO UPDATE SET runs=excluded.runs,"
            " total_sec=excluded.total_sec, last_sec=excluded.last_sec,"
            " first=excluded.first, samples=excluded.samples,"
            " updated=excluded.updated",
            [(r.get("model") or "—", r["stage"], int(r.get("runs") or 0),
              float(r.get("total_sec") or 0.0), r.get("last_sec"),
              r.get("first"),
              json.dumps(r["samples"]) if r.get("samples") is not None
              else None,
              time.time()) for r in rows])


def delete_comfy_stage_times(model: str | None = None) -> int:
    """Drop the persisted stage rows — one model, or every model when None;
    returns how many rows went. A SQLite failure raises (the caller keeps
    its in-memory state untouched, so nothing is lost on a failed reset)."""
    with _db_lock, _db() as con:
        if model is None:
            return con.execute("DELETE FROM comfy_stage_times").rowcount
        return con.execute(
            "DELETE FROM comfy_stage_times WHERE model=?",
            (model,)).rowcount


def load_comfy_stage_times() -> list:
    """The persisted stage aggregates; empty when the journal has none.

    A SQLite failure raises: the caller must distinguish «no stages yet» from
    «could not read», otherwise its next flush would overwrite the stored
    history with a session-only base."""
    with _db_lock, _db() as con:
        rows = con.execute(
            "SELECT model, stage, runs, total_sec, last_sec, first, samples"
            " FROM comfy_stage_times").fetchall()
    out = []
    for r in rows:
        raw = r[6]
        samples = None
        if isinstance(raw, str):
            try:
                parsed = json.loads(raw)
                if isinstance(parsed, list):
                    samples = [float(x) for x in parsed]
            except (ValueError, TypeError):
                samples = None
        out.append({"model": r[0], "stage": r[1], "runs": int(r[2] or 0),
                    "total_sec": float(r[3] or 0.0), "last_sec": r[4],
                    "first": r[5], "samples": samples})
    return out


def load_meta(key: str) -> str | None:
    """A string from the meta table; None only when the key is absent.

    A SQLite failure raises: «no value yet» and «journal unavailable» must
    not look the same to the caller (comfy.py keeps its stage base unloaded
    and retries instead of overwriting history with a session-only base)."""
    with _db_lock, _db() as con:
        row = con.execute("SELECT value FROM meta WHERE key=?",
                          (key,)).fetchone()
    return row[0] if row else None


def save_meta(key: str, value: str) -> None:
    """Upsert a string into the meta table.

    A SQLite failure raises (the caller decides whether to retry); there is
    no «absent» case to confuse it with."""
    with _db_lock, _db() as con:
        _set_meta(con, key, value)
