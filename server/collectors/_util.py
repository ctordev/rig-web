"""Small shared helpers for the metric collectors.

The collectors are imported by the SSE loop, the usage worker and a few
request-time fallbacks.  They must therefore stay cheap and, above all, must
never let a missing binary, a sysfs file or one bad sample take down a whole
snapshot.  This module holds the primitives that used to be re-implemented in
several collectors: a tiny TTL cache, a non-throwing subprocess wrapper, a
cached ``which`` and a per-key rate tracker.
"""
from __future__ import annotations

import os
import shutil
import subprocess
import threading
import time
from collections.abc import Callable, Mapping, Sequence
from pathlib import Path
from typing import Any, TypeVar

_MISSING = object()
_K = TypeVar("_K")


class TTLCache:
    """A small thread-safe ``key -> value`` cache with per-entry expiry.

    ``get`` returns the caller-provided ``default`` for a miss, so ``None`` can
    be cached without being confused with an absent entry.  Values are never
    copied: callers that mutate a cached mutable object must store a private
    copy first.
    """

    def __init__(self, ttl: float, *, clock: Callable[[], float] | None = None):
        self.ttl = max(0.0, float(ttl))
        # resolve time.monotonic at call time so tests/injected clocks work
        self._clock = clock if clock is not None else lambda: time.monotonic()
        self._data: dict[Any, tuple[float, Any]] = {}
        self._lock = threading.RLock()

    def get(self, key: Any, default: Any = None) -> Any:
        now = self._clock()
        with self._lock:
            item = self._data.get(key, _MISSING)
            if item is _MISSING:
                return default
            expires_at, value = item
            if now >= expires_at:
                self._data.pop(key, None)
                return default
            return value

    def set(self, key: Any, value: Any, ttl: float | None = None) -> Any:
        expires_at = self._clock() + (self.ttl if ttl is None else max(0.0, float(ttl)))
        with self._lock:
            self._data[key] = (expires_at, value)
        return value

    def get_or_set(self, key: Any, factory: Callable[[], Any],
                   ttl: float | None = None) -> Any:
        hit = self.get(key, _MISSING)
        if hit is not _MISSING:
            return hit
        # Two callers may build the same value concurrently; that is cheaper
        # than holding a lock across the factory (which often does I/O).
        return self.set(key, factory(), ttl)

    def invalidate(self, key: Any) -> None:
        with self._lock:
            self._data.pop(key, None)

    def clear(self) -> None:
        with self._lock:
            self._data.clear()

    def __len__(self) -> int:
        now = self._clock()
        with self._lock:
            expired = [k for k, (expires_at, _) in self._data.items()
                       if now >= expires_at]
            for key in expired:
                self._data.pop(key, None)
            return len(self._data)

    # common spellings used by callers
    put = set
    get_or_create = get_or_set
    delete = invalidate


_WHICH_CACHE = TTLCache(60.0)
_WHICH_LOCK = threading.Lock()


def which_cached(name: str, ttl: float = 60.0,
                 path: str | os.PathLike[str] | None = None,
                 *, refresh: bool = False) -> str | None:
    """Resolve an executable, caching both hits and misses for ``ttl`` seconds.

    ``path`` is an explicit override (the ``RIG_WEB_*`` settings): it is
    returned as-is, without touching the cache.  The cache key includes PATH so
    a test or a service that changes its environment cannot keep a stale
    answer from an unrelated PATH.  ``refresh=True`` bypasses a cached answer
    (used after a previously resolved binary failed to spawn).
    """
    if path:
        return str(path)
    if not name:
        return None
    key = (str(name), os.environ.get("PATH", ""))
    if not refresh:
        hit = _WHICH_CACHE.get(key, _MISSING)
        if hit is not _MISSING:
            return hit
    try:
        found = shutil.which(str(name))
    except Exception:  # noqa: BLE001 - a lookup failure is a cache miss
        found = None
    with _WHICH_LOCK:
        _WHICH_CACHE.set(key, found, ttl)
    return found


def which_forget(name: str) -> None:
    """Drop a cached ``which_cached`` answer for the current PATH."""
    if not name:
        return
    _WHICH_CACHE.invalidate((str(name), os.environ.get("PATH", "")))


def run_tool(args: Sequence[str] | str, timeout: float = 2.0,
             **kwargs: Any) -> subprocess.CompletedProcess | None:
    """Run a helper process without ever raising into a collector.

    Returns the ``CompletedProcess`` (including non-zero exits) so callers can
    distinguish a real answer from an execution failure; spawn errors,
    timeouts and a bad argv return ``None`` instead.
    """
    try:
        if isinstance(args, str):
            argv: Sequence[str] | str = args
        else:
            argv = [str(a) for a in args]
        kwargs.setdefault("capture_output", True)
        kwargs.setdefault("text", True)
        return subprocess.run(argv, timeout=timeout, **kwargs)
    except Exception:  # noqa: BLE001 - a collector must not fail on a tool
        return None


def read_int(path: str | os.PathLike[str] | None) -> int | None:
    """Read a sysfs/proc integer file; ``None`` when absent or malformed."""
    if path is None:
        return None
    try:
        return int(Path(path).read_text().strip())
    except (OSError, ValueError, TypeError):
        return None


class RateTracker:
    """Per-key counter baselines for hot-plug-safe rate calculation.

    A counter that appears for the first time only establishes its baseline:
    its current (possibly large) value is never divided by the previous
    sample's interval.  Keys absent from a new sample are forgotten, so a
    device/interface that disappears and later reappears starts from a fresh
    baseline instead of producing a negative or huge spike.

    ``update`` returns raw per-second deltas keyed by the caller's keys.  A key
    absent from the result has no trustworthy rate yet (new key, counter reset
    or an interval shorter than ``min_dt``).
    """

    def __init__(self, min_dt: float = 0.05, *,
                 clock: Callable[[], float] | None = None):
        self.min_dt = max(0.0, float(min_dt))
        self._clock = clock if clock is not None else lambda: time.monotonic()
        self._prev: dict[Any, tuple[float, tuple[float, ...]]] = {}
        self._lock = threading.RLock()

    def update(self, values: Mapping[_K, Sequence[float] | float],
               now: float | None = None) -> dict[_K, tuple[float, ...]]:
        t = self._clock() if now is None else float(now)
        rates: dict[_K, tuple[float, ...]] = {}
        next_prev: dict[Any, tuple[float, tuple[float, ...]]] = {}
        with self._lock:
            for key, raw in values.items():
                if isinstance(raw, (int, float)):
                    vals = (float(raw),)
                else:
                    try:
                        vals = tuple(float(v) for v in raw)
                    except (TypeError, ValueError):
                        continue
                prev = self._prev.get(key)
                if prev is None:
                    # hotplug/first sample: baseline only, never a rate
                    next_prev[key] = (t, vals)
                    continue
                prev_ts, prev_vals = prev
                dt = t - prev_ts
                if dt < 0.0:
                    # clock moved backwards: restart the baseline rather than
                    # dividing by a negative interval
                    next_prev[key] = (t, vals)
                    continue
                if dt == 0.0:
                    # duplicate timestamp: no division, baseline stays put
                    next_prev[key] = prev
                    continue
                if len(vals) != len(prev_vals):
                    # the caller changed the counter shape: start a new
                    # baseline instead of comparing incompatible tuples
                    next_prev[key] = (t, vals)
                    continue
                if dt < self.min_dt:
                    # duplicate/too-short sample: keep the old baseline so the
                    # next real interval is measured from the last good one
                    next_prev[key] = prev
                    continue
                if any(cur < old for cur, old in zip(vals, prev_vals)):
                    # the counter was reset (NIC/disk re-created): no negative
                    # rate and no spike on the following sample
                    next_prev[key] = (t, vals)
                    continue
                rates[key] = tuple((cur - old) / dt
                                   for cur, old in zip(vals, prev_vals))
                next_prev[key] = (t, vals)
            # keys not present above disappear from the baseline
            self._prev = next_prev
        return rates

    # readable aliases for callers that think of a poll as a sample
    sample = update
    update_many = update
    rates = update

    def reset(self) -> None:
        with self._lock:
            self._prev.clear()

    def snapshot(self) -> dict[Any, tuple[float, tuple[float, ...]]]:
        with self._lock:
            return dict(self._prev)