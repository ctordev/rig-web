"""The GEN/slot speed windows: span recovery, path split, agg_speed refresh.

Split out of collectors/usage.py (pure refactoring, zero behavior change):
the rolling per-path windows the Models tab quotes. Everything here is a
function of (connection, rows, starter-declared slots) — no db state, no
locks: the caller holds _db_lock and resolves `pars` before it.
"""
import math


# the speed window is the task's, per path: the last 1000 GEN uses AND the
# last 1000 slot uses of each model, counted independently — two indexed
# queries fetch each path's own window, no shared row budget
_WINDOW_USES = 1000
# a finite but absurd timing (1e308 and friends) is a broken record, not a
# real measurement: keeping it would let a few rows overflow the rollups to
# Infinity and make the JSON response unserialisable
_MAX_TIMING = 1e12
# only the overlap fallback (models with no journaled slot at all) still
# fetches one pool for both paths: 2000 rows are enough to fill two windows
_FETCH_USES = 2 * _WINDOW_USES
# Bound the per-path window scan. A model whose recent history is entirely
# one path must not re-read (and re-sort) the whole journal on every ingest
# tick just to prove the other path is empty; 8 pages is 8k rows per source,
# far past the 1000-use window, and the cap only bites when one path has no
# candidates at all in that span.
_MAX_WINDOW_PAGES = 8


# the request columns both window queries need
_WIN_COLS = "ts, output_tokens, decode_ms, prompt_ms, duration_s, finish, slot"
# a row is placeable in time only with one of the two decode timings; a
# cancelled/disconnected request never reached the end — the engine stops
# counting when the client goes away and its phase timings are placeholders
# (prompt_ms measured in hours, spans landing in the future), so it stays out
# of the window while its tokens remain in the ledger
_WIN_USABLE = "(decode_ms>0 OR duration_s>0) AND finish NOT IN ('cancel','disconnect')"


def _spans(rows) -> list:
    """(start, end, output, slot) of each row's decode interval.

    The engine's `time` is the admission instant and the phases run in order:
    the prompt is read in [ts, ts + prompt_ms], then the tokens stream — that
    second interval is the span. `decode_ms` makes it exact. Some engines
    leave `decode_ms` null (or 0) on requests they end by `length`: 5 of the
    336k run's 34 uses, 286 of inkling's 294. Only `duration_s` (the whole
    request's wall time) and `prompt_ms` remain there, so the span is
    recovered as [ts + prompt_ms, ts + duration_s]. Verified on the rig's
    /metrics?requests=all: `duration_s` equals (prompt_ms + decode_ms)/1000 on
    every row that carries both (27.9 s == 1.448 + 26.450 s and so on), i.e.
    the same interval to the 0.1 s `duration_s` is rounded to. A row with
    neither number cannot be placed in time and stays out of the window; its
    tokens are still in the ledger."""
    out = []
    for row in rows:
        try:
            ts, tok, dec, pms, dur, _fin, slot = row
            ts = float(ts)
            dec = float(dec or 0.0)
            pms = float(pms or 0.0)
            dur = float(dur or 0.0)
            tok_f = float(tok or 0)
            if not all(math.isfinite(v) for v in (ts, dec, pms, dur, tok_f)):
                continue
            if any(abs(v) > _MAX_TIMING for v in (dec, pms, dur)):
                continue
        except (TypeError, ValueError, OverflowError):
            continue
        start = ts + pms / 1000.0
        if dec > 0:
            end = start + dec / 1000.0
        elif dur > 0:
            end = ts + dur
        else:
            continue
        if end > start:
            out.append((start, end, tok or 0, slot))
    return out


def _split_overlaps(spans: list) -> tuple[list, list]:
    """(GEN pool, slot pool) by decoding-interval overlap.

    Merging the intervals into components: a singleton component decoded
    alone (GEN path), a component of 2+ overlapping uses is the slot path.
    A journaled slot is stronger proof than the time split and wins
    regardless (a slot-path request need not overlap another's interval
    exactly). This is the fallback for rows the telemetry never caught on a
    slot and for models journaled before the slot column existed.

    Touching intervals (one starts exactly when the other ends) do not
    overlap: the comparison is strict."""
    spans = sorted(spans, key=lambda m: (m[0], m[1]))
    solo: list = []
    multi: list = []
    comps: list = []  # [start, end, [(start, end, output, slot), …]]
    for m in spans:
        if comps and m[0] < comps[-1][1]:
            comps[-1][1] = max(comps[-1][1], m[1])
            comps[-1][2].append(m)
        else:
            comps.append([m[0], m[1], [m]])
    for _cs, _ce, members in comps:
        for m in members:
            if m[3] is not None or len(members) > 1:
                multi.append(m)
            else:
                solo.append(m)
    return solo, multi


def _split_with_anchors(unsampled: list, anchors: list) -> tuple[list, list]:
    """Split unsampled rows using journaled slot intervals as anchors.

    Slot rows are proof of the slot path and are always in the multi pool.
    Components are built from both sets, but only unsampled rows are assigned
    here: an unsampled row that overlaps a slot interval (or another
    unsampled row) belongs to the slot path; a lone unsampled component with
    no anchor stays on GEN. Touching is strict, as in _split_overlaps."""
    tagged = ([(s, e, o, sl, True) for s, e, o, sl in anchors]
              + [(s, e, o, sl, False) for s, e, o, sl in unsampled])
    tagged.sort(key=lambda m: (m[0], m[1]))
    comps: list = []  # [start, end, [tagged row, …]]
    for m in tagged:
        if comps and m[0] < comps[-1][1]:
            comps[-1][1] = max(comps[-1][1], m[1])
            comps[-1][2].append(m)
        else:
            comps.append([m[0], m[1], [m]])
    solo: list = []
    multi: list = list(anchors)
    for _cs, _ce, members in comps:
        has_anchor = any(m[4] for m in members)
        uns = [(m[0], m[1], m[2], m[3]) for m in members if not m[4]]
        if has_anchor or len(uns) > 1:
            multi.extend(uns)
        else:
            solo.extend(uns)
    return solo, multi


def _fetch_window_rows(con, model: str, slot_cond: str,
                       limit: int, offset: int) -> list:
    return con.execute(
        f"SELECT {_WIN_COLS} FROM requests WHERE model=? AND {slot_cond}"
        f" AND {_WIN_USABLE} ORDER BY ts DESC, id DESC LIMIT ? OFFSET ?",
        (model, limit, offset)).fetchall()


def _refresh_speed(con, model: str, par: int | None) -> None:
    """Recompute one model's rolling speed windows, split by execution path.

    `par` is the parallel slots the model's starter declares, resolved by
    the caller: the lookup walks the starter directory and may poll the
    engine, which has no business happening under the db lock.

    The engine decodes a lone request on the GEN path and batches overlapping
    ones through slots — two different routes with different per-stream
    speeds, so one blended number lies about both. Which route a request took
    is in the journal: the worker records the slot the engine's telemetry
    showed the request running on, and a request seen on a slot went through
    the slot path even when its decode interval happens not to overlap
    another's.

    The window is the task's, per path: the last 1000 GEN uses AND the last
    1000 slot uses of this model, each counted on its own. Two indexed
    queries fetch them (requests_gen_ts / requests_slot_ts), so the window is
    1000 uses of THAT path whatever the traffic mix is — one 2000-row fetch
    of the model used to starve the slot window on GEN-heavy traffic (1500
    GEN + 500 slot uses left the slot path with 500 of the 1000 it deserves).
    Rows with no journaled slot keep the time split inside the GEN pool: an
    unsampled slot-path request still overlaps another, a lone one did go
    through GEN. Models with no slot journaled at all (history from before
    the column, telemetry that never caught a request) keep the plain
    component split over their newest rows.

    A starter that declares 0/1 slots cannot decode two requests at once, so
    for it the whole window is one GEN path (multi stays empty) — its
    telemetry still reports slot 0, which is no proof of a second path.

    Aggregates:
      solo  = the GEN uses: output / their decode wall time;
      multi = the slot uses: output / the union of their intervals (the
              engine's total throughput, overlapping streams counted once
              in the denominator)."""
    if par is not None and par <= 1:
        rows = con.execute(
            f"SELECT {_WIN_COLS} FROM requests WHERE model=? AND {_WIN_USABLE}"
            " ORDER BY ts DESC, id DESC LIMIT ?",
            (model, _WINDOW_USES)).fetchall()
        solo_pool = sorted(_spans(rows), key=lambda m: (m[0], m[1]))
        multi_pool = []
    elif con.execute("SELECT 1 FROM requests WHERE model=? AND slot IS NOT NULL"
                     " LIMIT 1", (model,)).fetchone():
        # both paths are journaled. Slot intervals are anchors: an unsampled
        # request overlapping one took the slot path too, even when it does
        # not overlap another unsampled request. Each path has its own 1000-use
        # window, so keep reading pages until both are full or the rows run
        # out — one 1000-row page of unsampled traffic can be entirely
        # overlapping and leave the GEN window empty while older solo rows
        # exist.
        slot_rows: list = []
        unsampled_rows: list = []
        slot_off = unsampled_off = 0
        slot_more = unsampled_more = True
        slot_pages = unsampled_pages = 0
        while True:
            if slot_more:
                page = _fetch_window_rows(
                    con, model, "slot IS NOT NULL", _WINDOW_USES, slot_off)
                slot_off += len(page)
                slot_rows.extend(page)
                slot_pages += 1
                slot_more = len(page) == _WINDOW_USES \
                    and slot_pages < _MAX_WINDOW_PAGES
            if unsampled_more:
                page = _fetch_window_rows(
                    con, model, "slot IS NULL", _WINDOW_USES, unsampled_off)
                unsampled_off += len(page)
                unsampled_rows.extend(page)
                unsampled_pages += 1
                unsampled_more = len(page) == _WINDOW_USES \
                    and unsampled_pages < _MAX_WINDOW_PAGES
            solo_pool, multi_pool = _split_with_anchors(
                _spans(unsampled_rows), _spans(slot_rows))
            if len(solo_pool) >= _WINDOW_USES \
                    and len(multi_pool) >= _WINDOW_USES:
                break
            if not unsampled_more and not solo_pool \
                    and len(multi_pool) >= _WINDOW_USES:
                # the unsampled source is exhausted and every row in it is
                # already on the slot path: older slot rows cannot create a
                # GEN candidate
                break
            if not slot_more and not unsampled_more:
                break
        solo_pool = sorted(solo_pool, key=lambda m: (m[0], m[1]))
        multi_pool = sorted(multi_pool, key=lambda m: (m[0], m[1]))
    else:
        # no slot was ever journaled for this model: one pool feeds both
        # paths. Read it in pages too — a newest page can be all overlapping
        # (or all solo) while the other path's rows sit just behind it.
        rows = con.execute(
            f"SELECT {_WIN_COLS} FROM requests WHERE model=? AND {_WIN_USABLE}"
            " ORDER BY ts DESC, id DESC LIMIT ?",
            (model, _FETCH_USES)).fetchall()
        all_rows = list(rows)
        offset = len(rows)
        pages = 1
        while True:
            solo_pool, multi_pool = _split_overlaps(_spans(all_rows))
            if len(solo_pool) >= _WINDOW_USES \
                    and len(multi_pool) >= _WINDOW_USES:
                break
            if len(rows) < _FETCH_USES or pages >= _MAX_WINDOW_PAGES:
                break
            rows = con.execute(
                f"SELECT {_WIN_COLS} FROM requests WHERE model=?"
                f" AND {_WIN_USABLE} ORDER BY ts DESC, id DESC LIMIT ? OFFSET ?",
                (model, _FETCH_USES, offset)).fetchall()
            offset += len(rows)
            pages += 1
            all_rows.extend(rows)
    # each path keeps its own window: the newest _WINDOW_USES uses of THAT
    # path — the pools arrive in decode-start order from the sort above, so
    # the tail is the recent end — then the two aggregates
    solo_pool = solo_pool[-_WINDOW_USES:]
    multi_pool = multi_pool[-_WINDOW_USES:]
    if not solo_pool and not multi_pool:
        con.execute("DELETE FROM agg_speed WHERE model=?", (model,))
        return
    solo_n = len(solo_pool)
    solo_out = sum(o for _s, _e, o, _sl in solo_pool)
    solo_ms = sum(e - s for s, e, _o, _sl in solo_pool)
    # the slot path: the union of the decode intervals, overlaps counted
    # once — merge the uses into connected runs and sum their lengths. A run
    # that starts exactly where the previous one ends is a new run (strict <).
    episodes: list = []  # [start, end] of the connected runs
    for s, e, _o, _sl in multi_pool:
        if episodes and s < episodes[-1][1]:
            episodes[-1][1] = max(episodes[-1][1], e)
        else:
            episodes.append([s, e])
    multi_n = len(multi_pool)
    multi_out = sum(o for _s, _e, o, _sl in multi_pool)
    multi_ms = sum(e - s for s, e in episodes)
    # `requests` is the windows' real size: the uses inside both of them
    con.execute(
        "INSERT INTO agg_speed(model, requests, solo_requests, solo_output,"
        " solo_ms, multi_requests, multi_output, multi_union_ms)"
        " VALUES(?,?,?,?,?,?,?,?)"
        " ON CONFLICT(model) DO UPDATE SET"
        " requests=excluded.requests, solo_requests=excluded.solo_requests,"
        " solo_output=excluded.solo_output, solo_ms=excluded.solo_ms,"
        " multi_requests=excluded.multi_requests,"
        " multi_output=excluded.multi_output, multi_union_ms=excluded.multi_union_ms",
        (model, solo_n + multi_n, solo_n, solo_out, solo_ms * 1000,
         multi_n, multi_out, multi_ms * 1000))


def _refresh_all_speeds(con, pars: dict) -> None:
    """Recompute every model's speed windows from the raw journal.

    `pars` (the starter-declared slot counts) is resolved by the caller: the
    lookup walks the run-*.sh directory and may poll the engine, which has no
    business happening under the db lock. The four call sites (the migration's
    speed chain, its rebuilt-agg branch, _refresh_dirty_speeds and
    _rebuild_agg's refresh) all did this loop inline; one helper keeps them
    from drifting apart."""
    for (mo,) in con.execute("SELECT DISTINCT model FROM requests"):
        _refresh_speed(con, mo, pars.get(mo))
