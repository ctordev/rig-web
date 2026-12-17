"""Small shared helpers, originally for the metric collectors.

The collectors are imported by the SSE loop, the usage worker and a few
request-time fallbacks.  They must therefore stay cheap and, above all, must
never let a missing binary, a sysfs file or one bad sample take down a whole
snapshot.  This module holds the primitives that used to be re-implemented in
several collectors: a tiny TTL cache, a non-throwing subprocess wrapper, a
cached ``which`` and a per-key rate tracker — plus the shared components the
server proper builds on: ``atomic_write`` (durable tmp+replace), ``Throttled``
(log cadence) and ``BoundedQueue`` (drop-oldest byte budget).
"""
from __future__ import annotations

import logging
import os
import shutil
import subprocess
import tempfile
import threading
import time
from collections import deque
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

    ``get_or_set`` is single-flight: a wave of concurrent misses on one key
    runs the factory once — the other callers wait on that key's lock and get
    the same value back.  The lock is per key, so a slow factory for one key
    never blocks another key.  A factory that raises caches nothing and
    propagates to its caller (the next miss retries).  Two caveats: the
    factory must not re-enter ``get_or_set`` for the same key (the per-key
    lock is not reentrant), and a concurrent ``invalidate``/``clear`` can let
    one extra factory run for a key whose load was already in flight.
    """

    def __init__(self, ttl: float, *, clock: Callable[[], float] | None = None):
        self.ttl = max(0.0, float(ttl))
        # resolve time.monotonic at call time so tests/injected clocks work
        self._clock = clock if clock is not None else lambda: time.monotonic()
        self._data: dict[Any, tuple[float, Any]] = {}
        self._lock = threading.RLock()
        # one lock per key, created lazily by get_or_set and guarded by
        # self._lock; a key's lock lives until the key is invalidated or the
        # cache is cleared (only get_or_set keys ever get one)
        self._key_locks: dict[Any, threading.Lock] = {}

    def _fresh(self, key: Any) -> tuple[float, Any] | None:
        """The live ``(expires_at, value)`` entry or None, expiring it."""
        with self._lock:
            item = self._data.get(key, _MISSING)
            if item is _MISSING:
                return None
            if self._clock() >= item[0]:
                self._data.pop(key, None)
                return None
            return item

    def get(self, key: Any, default: Any = None) -> Any:
        item = self._fresh(key)
        return default if item is None else item[1]

    def set(self, key: Any, value: Any, ttl: float | None = None) -> Any:
        expires_at = self._clock() + (self.ttl if ttl is None else max(0.0, float(ttl)))
        with self._lock:
            self._data[key] = (expires_at, value)
        return value

    def get_or_set(self, key: Any, factory: Callable[[], Any],
                   ttl: float | None = None) -> Any:
        """The live value for ``key``, computing it once per miss wave.

        Single-flight: see the class docstring.  The factory runs while holding
        the key's lock but never the global one, so other keys stay free;
        waiters re-check under that lock, so a value that landed (or expired)
        while they waited is handled without a second factory run.
        """
        hit = self.get(key, _MISSING)
        if hit is not _MISSING:
            return hit
        with self._lock:
            lock = self._key_locks.get(key)
            if lock is None:
                lock = self._key_locks[key] = threading.Lock()
            # the flight we are about to join may have landed meanwhile
            item = self._fresh(key)
            if item is not None:
                return item[1]
        with lock:
            # re-check: the flight we waited for may have landed, or its value
            # may have expired while we waited — then this caller recomputes
            item = self._fresh(key)
            if item is not None:
                return item[1]
            value = factory()
            self.set(key, value, ttl)
            return value

    def invalidate(self, key: Any) -> None:
        with self._lock:
            self._data.pop(key, None)
            self._key_locks.pop(key, None)

    def clear(self) -> None:
        with self._lock:
            self._data.clear()
            self._key_locks.clear()

    def __len__(self) -> int:
        now = self._clock()
        with self._lock:
            expired = [k for k, (expires_at, _) in self._data.items()
                       if now >= expires_at]
            for key in expired:
                self._data.pop(key, None)
            return len(self._data)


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


def atomic_write(path: str | os.PathLike[str], data: bytes | str,
                 mode: int | None = None) -> None:
    """Write ``data`` to ``path`` atomically and durably (tmp + replace).

    Sequence: mkstemp in the TARGET's directory -> write -> flush -> fsync the
    file -> fchmod (only when ``mode`` is given) -> os.replace -> fsync the
    directory.  A concurrent reader therefore sees the old file or the new
    one, never a half-written one: os.replace is atomic within a filesystem,
    which is why the temporary file must live in the same directory.

    The directory fsync is what makes the RENAME itself durable: without it a
    sudden power loss can leave the file data on disk while the directory
    entry still names the old file — or a zero-length one.  It runs after the
    replace because that is when the new directory entry exists.

    ``str`` data is encoded UTF-8.  mkstemp creates the file 0600 and that
    mode survives when ``mode=None``; pass the target's current mode
    (``path.stat().st_mode & 0o7777``) to preserve it, as the model settings
    writer does.  The parent directory must exist.  On any failure before the
    replace the temporary file is removed and the target is untouched; a
    failure of the directory fsync happens AFTER the replace — the new file is
    already in place, only its durability is unconfirmed — and still raises.
    """
    path = os.fspath(path)
    if isinstance(data, str):
        data = data.encode("utf-8")
    directory = os.path.dirname(path) or os.curdir
    fd, tmp = tempfile.mkstemp(prefix=f".{os.path.basename(path)}.",
                               suffix=".tmp", dir=directory)
    replaced = False
    try:
        with os.fdopen(fd, "wb") as fh:
            fd = -1  # the file object owns the descriptor from here on
            fh.write(data)
            fh.flush()
            os.fsync(fh.fileno())
            if mode is not None:
                os.fchmod(fh.fileno(), mode)
        os.replace(tmp, path)
        replaced = True
        # durability of the rename itself, see the docstring
        dir_fd = os.open(directory, os.O_RDONLY)
        try:
            os.fsync(dir_fd)
        finally:
            os.close(dir_fd)
    except BaseException:
        if fd >= 0:
            try:
                os.close(fd)
            except OSError:
                pass
        if not replaced:
            try:
                os.unlink(tmp)
            except OSError:
                pass
        raise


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

    def reset(self) -> None:
        with self._lock:
            self._prev.clear()

    def snapshot(self) -> dict[Any, tuple[float, tuple[float, ...]]]:
        with self._lock:
            return dict(self._prev)


class Throttled:
    """A gate that opens at most once per ``interval`` seconds.

    ``allow()`` returns True and stamps the clock when at least ``interval``
    seconds have passed since the last ALLOWED call — the first call always
    passes.  A blocked call leaves the stamp alone, so the cadence is measured
    from the last event that got through, not from the suppressed ones.
    ``log`` is the common shape: log through ``logger`` only when allowed and
    report whether it did.  Thread-safe; ``clock`` is injectable for tests.
    """

    def __init__(self, interval: float, *,
                 clock: Callable[[], float] | None = None):
        self.interval = max(0.0, float(interval))
        self._clock = clock if clock is not None else lambda: time.monotonic()
        self._last: float | None = None
        self._lock = threading.Lock()

    def allow(self) -> bool:
        with self._lock:
            now = self._clock()
            if self._last is not None and now - self._last < self.interval:
                return False
            self._last = now
            return True

    def log(self, logger: logging.Logger, level: int, msg: str,
            *args: Any, **kwargs: Any) -> bool:
        """``logger.log(level, msg, *args, **kwargs)`` when allowed."""
        if not self.allow():
            return False
        logger.log(level, msg, *args, **kwargs)
        return True


class BoundedQueue:
    """A FIFO whose total element size is hard-capped in bytes, drop-oldest.

    Built for the two output buffers that must never grow without bound behind
    a slow consumer — term.py's per-client output queue and app.py's /ws/log
    offer queue — and for both the OLDEST data drops so the fresh edge
    survives.

    ``push(element, size, pinned=False)`` appends, then evicts from the front
    while the budget is exceeded; it returns the number of evicted items, so
    callers can log the first drop.  An item pushed ``pinned=True`` is never
    evicted (term.py's control frames and close sentinel ride the same queue),
    and ``keep_last=True`` protects a queue holding a single item (app.py's
    ``qsize() > 1`` guard).

    Not thread-safe — both current consumers live entirely on one event loop;
    concurrent users must serialise themselves.  An element larger than
    ``max_bytes`` must be truncated (or pinned) by the caller: eviction would
    drop it right away.
    """

    def __init__(self, max_bytes: int, *, keep_last: bool = False):
        self.max_bytes = max(0, int(max_bytes))
        self.keep_last = keep_last
        self._items: deque[tuple[Any, int, bool]] = deque()
        self._bytes = 0

    @property
    def bytes(self) -> int:
        """Total size of the queued elements."""
        return self._bytes

    def __len__(self) -> int:
        return len(self._items)

    def push(self, element: Any, size: int, *, pinned: bool = False) -> int:
        """Append ``element``, evicting oldest unpinned items until the budget
        holds; returns how many items this push evicted."""
        size = max(0, int(size))
        self._items.append((element, size, pinned))
        self._bytes += size
        evicted = 0
        while self._bytes > self.max_bytes:
            victim = None
            for idx, (_, _, pin) in enumerate(self._items):
                if not pin and (not self.keep_last or len(self._items) > 1):
                    victim = idx
                    break
            if victim is None:
                break
            _, vsize, _ = self._items[victim]
            del self._items[victim]
            self._bytes -= vsize
            evicted += 1
        return evicted

    def popleft(self) -> Any:
        """Remove and return the oldest element; IndexError when empty."""
        element, size, _ = self._items.popleft()
        self._bytes -= size
        return element

    def snapshot(self) -> list:
        """The queued elements, oldest first (a copy; internals stay private)."""
        return [element for element, _, _ in self._items]

    def __iter__(self):
        return iter(self.snapshot())

    def clear(self) -> None:
        self._items.clear()
        self._bytes = 0