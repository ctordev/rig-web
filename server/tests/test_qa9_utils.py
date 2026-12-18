#!/usr/bin/env python3
"""The shared util components: TTLCache, atomic_write, Throttled, BoundedQueue,
starter_args.parse_config.

Stdlib unittest only, no network; thread boundary cases are synchronised
with Barrier/Event, never with sleep races.
"""
import logging
import os
import stat
import tempfile
import threading
import unittest
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

import collectors  # noqa: E402
import starter_args  # noqa: E402
from collectors._util import (  # noqa: E402
    BoundedQueue,
    TTLCache,
    Throttled,
    atomic_write,
)


class _FakeClock:
    """Injectable monotonic clock: advance() moves time without sleeping."""

    def __init__(self, now: float = 1000.0):
        self.now = float(now)

    def __call__(self) -> float:
        return self.now

    def advance(self, dt: float) -> None:
        self.now += dt


# ------------------------------------------------------------------ TTLCache
class TTLCacheTest(unittest.TestCase):
    def test_get_set_and_expiry(self):
        clock = _FakeClock()
        cache = TTLCache(10.0, clock=clock)
        self.assertIs(cache.get("k", "dflt"), "dflt")
        cache.set("k", 42)
        self.assertEqual(cache.get("k"), 42)
        self.assertEqual(len(cache), 1)
        clock.advance(9.999)
        self.assertEqual(cache.get("k"), 42)
        clock.advance(0.001)  # exactly at expiry: now >= expires_at
        self.assertIs(cache.get("k", "dflt"), "dflt")
        self.assertEqual(len(cache), 0)  # the expired entry was pruned

    def test_cached_none_is_a_hit(self):
        cache = TTLCache(5.0, clock=_FakeClock())
        cache.set("k", None)
        self.assertIsNone(cache.get("k", "dflt"))
        self.assertEqual(len(cache), 1)

    def test_set_with_explicit_ttl_and_invalidate(self):
        clock = _FakeClock()
        cache = TTLCache(100.0, clock=clock)
        cache.set("k", "v", ttl=1.0)
        clock.advance(1.0)
        self.assertIs(cache.get("k", "dflt"), "dflt")
        cache.set("k", "v")
        cache.invalidate("k")
        self.assertIs(cache.get("k", "dflt"), "dflt")
        self.assertEqual(len(cache), 0)

    def test_clear_empties(self):
        cache = TTLCache(60.0, clock=_FakeClock())
        cache.set("a", 1)
        cache.set("b", 2)
        cache.clear()
        self.assertEqual(len(cache), 0)
        self.assertIs(cache.get("a", "dflt"), "dflt")

    def test_get_or_set_reuses_until_expiry(self):
        clock = _FakeClock()
        cache = TTLCache(10.0, clock=clock)
        calls = []

        def factory():
            calls.append(1)
            return object()

        first = cache.get_or_set("k", factory)
        again = cache.get_or_set("k", factory)
        self.assertIs(first, again)
        clock.advance(10.0)
        second = cache.get_or_set("k", factory)
        self.assertIsNot(first, second)
        self.assertEqual(len(calls), 2)

    def test_single_flight_one_computation_for_concurrent_misses(self):
        """A wave of misses on one key runs the factory exactly once; each
        waiter queues on the key lock or finds the landed value."""
        cache = TTLCache(60.0, clock=_FakeClock())
        workers = 8
        calls = []
        calls_lock = threading.Lock()
        in_factory = threading.Event()
        hold = threading.Event()
        objective = object()

        def factory():
            with calls_lock:
                calls.append(1)
            in_factory.set()
            # hold the flight open until every waiter is inside get_or_set
            self.assertTrue(hold.wait(timeout=10))
            return objective

        first: list = []
        t_first = threading.Thread(
            target=lambda: first.append(cache.get_or_set("k", factory)))
        t_first.start()
        self.assertTrue(in_factory.wait(timeout=10))

        go = threading.Event()
        about = [threading.Event() for _ in range(workers)]
        results = [None] * workers
        never: list = []

        def wrong_factory():
            never.append(1)
            return "wrong"

        def waiter(idx):
            self.assertTrue(go.wait(timeout=10))
            about[idx].set()
            results[idx] = cache.get_or_set("k", wrong_factory)

        threads = [threading.Thread(target=waiter, args=(i,))
                   for i in range(workers)]
        for t in threads:
            t.start()
        go.set()
        # every waiter is inside get_or_set with the factory held open:
        # none may finish (or compute) before the first flight lands
        for evt in about:
            self.assertTrue(evt.wait(timeout=10))
        for t in threads:
            self.assertTrue(t.is_alive())
        hold.set()
        t_first.join(timeout=10)
        for t in threads:
            t.join(timeout=10)

        self.assertEqual(len(calls), 1)
        self.assertEqual(never, [])
        self.assertEqual(first, [objective])
        for r in results:
            self.assertIs(r, objective)
        self.assertIs(cache.get("k"), objective)

    def test_different_keys_do_not_block_each_other(self):
        cache = TTLCache(60.0, clock=_FakeClock())
        slow_in = threading.Event()
        hold = threading.Event()
        slow_obj = object()
        slow_calls: list = []

        def slow_factory():
            slow_calls.append(1)
            slow_in.set()
            self.assertTrue(hold.wait(timeout=10))
            return slow_obj

        fast_obj = object()
        fast_calls: list = []

        def fast_factory():
            fast_calls.append(1)
            return fast_obj

        slow_results: list = []
        t_slow = threading.Thread(
            target=lambda: slow_results.append(cache.get_or_set("slow", slow_factory)))
        t_slow.start()
        self.assertTrue(slow_in.wait(timeout=10))

        # the slow key's flight is open: another key must still compute freely
        fast_results: list = []
        t_fast = threading.Thread(
            target=lambda: fast_results.append(cache.get_or_set("fast", fast_factory)))
        t_fast.start()
        t_fast.join(timeout=5)
        self.assertFalse(t_fast.is_alive(), "fast key blocked behind the slow one")
        self.assertEqual(fast_results, [fast_obj])
        self.assertEqual(fast_calls, [1])

        hold.set()
        t_slow.join(timeout=10)
        self.assertEqual(slow_results, [slow_obj])
        self.assertIs(cache.get("slow"), slow_obj)

    def test_failing_factory_caches_nothing_and_retries(self):
        cache = TTLCache(60.0, clock=_FakeClock())
        state = {"fail": True}

        def factory():
            if state["fail"]:
                state["fail"] = False
                raise RuntimeError("boom")
            return "ok"

        with self.assertRaises(RuntimeError):
            cache.get_or_set("k", factory)
        self.assertIs(cache.get("k", "dflt"), "dflt")  # nothing was cached
        self.assertEqual(cache.get_or_set("k", factory), "ok")
        self.assertEqual(cache.get_or_set("k", factory), "ok")  # cached now


# --------------------------------------------------------------- atomic_write
class AtomicWriteTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = tmp.name
        self.path = os.path.join(self.dir, "target.json")

    def test_creates_file_with_str_content(self):
        atomic_write(self.path, "hello")
        with open(self.path, encoding="utf-8") as fh:
            self.assertEqual(fh.read(), "hello")

    def test_bytes_content_is_exact(self):
        atomic_write(self.path, b"\x00\x01\xff")
        with open(self.path, "rb") as fh:
            self.assertEqual(fh.read(), b"\x00\x01\xff")

    def test_mode_is_applied_when_given(self):
        atomic_write(self.path, "x", mode=0o640)
        self.assertEqual(stat.S_IMODE(os.stat(self.path).st_mode), 0o640)
        atomic_write(self.path, "y", mode=0o600)
        self.assertEqual(stat.S_IMODE(os.stat(self.path).st_mode), 0o600)

    def test_default_mode_is_the_mkstemp_private_one(self):
        atomic_write(self.path, "x")
        self.assertEqual(stat.S_IMODE(os.stat(self.path).st_mode), 0o600)

    def test_temp_file_is_created_in_the_target_directory(self):
        real_replace = os.replace
        src_dirs: list = []

        def spy(src, dst):
            src_dirs.append(os.path.dirname(os.fspath(src)))
            return real_replace(src, dst)

        with mock.patch.object(os, "replace", spy):
            atomic_write(self.path, "x")
        # same directory: os.replace is only atomic within one filesystem
        self.assertEqual(src_dirs, [self.dir])

    def test_reader_never_sees_a_torn_file(self):
        old = b"A" * (256 * 1024)
        new = b"B" * (256 * 1024)
        with open(self.path, "wb") as fh:
            fh.write(old)
        stop = threading.Event()
        first_read = threading.Event()
        violations: list = []

        def reader():
            first = True
            while True:
                with open(self.path, "rb") as fh:
                    content = fh.read()
                # atomicity contract: the old file or the new one, nothing between
                if content not in (old, new):
                    violations.append(len(content))
                if first:
                    first = False
                    first_read.set()
                if stop.is_set():
                    return

        t_read = threading.Thread(target=reader)
        t_read.start()
        self.assertTrue(first_read.wait(timeout=10))

        def writer():
            for _ in range(10):
                atomic_write(self.path, new)

        t_write = threading.Thread(target=writer)
        t_write.start()
        t_write.join(timeout=30)
        stop.set()
        t_read.join(timeout=10)
        self.assertEqual(violations, [])
        with open(self.path, "rb") as fh:
            self.assertEqual(fh.read(), new)

    def test_fsync_order_file_replace_dir(self):
        """Structural check of the durability sequence: fsync(file) before
        the replace, fsync(directory) after it."""
        events: list = []
        real_fsync = os.fsync
        real_replace = os.replace

        def fsync_spy(fd):
            st = os.fstat(fd)
            kind = "dir" if stat.S_ISDIR(st.st_mode) else "file"
            events.append(("fsync", kind))
            return real_fsync(fd)

        def replace_spy(src, dst):
            events.append(("replace", None))
            return real_replace(src, dst)

        with mock.patch.object(os, "fsync", fsync_spy), \
                mock.patch.object(os, "replace", replace_spy):
            atomic_write(self.path, "payload")

        self.assertEqual(events, [("fsync", "file"), ("replace", None),
                                  ("fsync", "dir")])

    def test_failure_before_replace_leaves_target_and_cleans_tmp(self):
        with open(self.path, "wb") as fh:
            fh.write(b"old")
        with mock.patch.object(os, "replace",
                               mock.Mock(side_effect=OSError("nope"))):
            with self.assertRaises(OSError):
                atomic_write(self.path, b"new", mode=0o600)
        with open(self.path, "rb") as fh:
            self.assertEqual(fh.read(), b"old")
        self.assertEqual(os.listdir(self.dir), ["target.json"])

    def test_dir_fsync_failure_raises_but_file_is_in_place(self):
        real_fsync = os.fsync
        real_replace = os.replace
        state = {"replaced": False}

        def replace_spy(src, dst):
            result = real_replace(src, dst)
            state["replaced"] = True
            return result

        def fsync_spy(fd):
            st = os.fstat(fd)
            if state["replaced"] and stat.S_ISDIR(st.st_mode):
                raise OSError("dir fsync failed")
            return real_fsync(fd)

        with mock.patch.object(os, "replace", replace_spy), \
                mock.patch.object(os, "fsync", fsync_spy):
            with self.assertRaises(OSError):
                atomic_write(self.path, b"new")
        # documented: the replace already happened — the file is in place,
        # only its durability is unconfirmed
        with open(self.path, "rb") as fh:
            self.assertEqual(fh.read(), b"new")
        self.assertEqual(os.listdir(self.dir), ["target.json"])


# ------------------------------------------------------------------ Throttled
class ThrottledTest(unittest.TestCase):
    def test_first_call_passes_then_the_interval_gates(self):
        clock = _FakeClock()
        gate = Throttled(10.0, clock=clock)
        self.assertTrue(gate.allow())
        self.assertFalse(gate.allow())
        clock.advance(9.999)
        self.assertFalse(gate.allow())
        clock.advance(0.001)  # exactly 10.0 s since the allowed call
        self.assertTrue(gate.allow())
        self.assertFalse(gate.allow())

    def test_blocked_calls_do_not_move_the_stamp(self):
        clock = _FakeClock()
        gate = Throttled(5.0, clock=clock)
        self.assertTrue(gate.allow())
        clock.advance(4.0)
        self.assertFalse(gate.allow())  # suppressed, the stamp stays at t0
        clock.advance(1.0)              # 5.0 s since t0, not since the block
        self.assertTrue(gate.allow())

    def test_zero_interval_every_call_passes(self):
        clock = _FakeClock()
        gate = Throttled(0.0, clock=clock)
        self.assertTrue(gate.allow())
        self.assertTrue(gate.allow())

    def test_log_helper_reports_and_forwards(self):
        clock = _FakeClock()
        gate = Throttled(1.0, clock=clock)
        logger = mock.Mock(spec=logging.Logger)
        self.assertTrue(gate.log(logger, logging.WARNING, "disk %s full", "sda"))
        self.assertFalse(gate.log(logger, logging.WARNING, "disk %s full", "sdb"))
        logger.log.assert_called_once_with(logging.WARNING, "disk %s full", "sda")
        clock.advance(1.0)
        self.assertTrue(gate.log(logger, logging.ERROR, "boom"))
        self.assertEqual(logger.log.call_count, 2)

    def test_concurrent_threads_get_exactly_one_pass(self):
        gate = Throttled(60.0)  # real clock: no thread advances it 60 s here
        workers = 8
        barrier = threading.Barrier(workers)
        passed: list = []
        passed_lock = threading.Lock()

        def worker():
            barrier.wait(timeout=10)
            if gate.allow():
                with passed_lock:
                    passed.append(1)

        threads = [threading.Thread(target=worker) for _ in range(workers)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=10)
        self.assertEqual(len(passed), 1)

    def test_collectors_log_failure_is_throttled_per_name(self):
        collectors._err_throttles.clear()
        self.addCleanup(collectors._err_throttles.clear)
        logger = logging.getLogger("rig-web.collectors")
        with self.assertLogs(logger, level="ERROR") as captured:
            collectors._log_failure("cpu")
            collectors._log_failure("cpu")  # suppressed: same name, same window
            collectors._log_failure("gpu")  # a name gets its own timer
        messages = [r.getMessage() for r in captured.records]
        self.assertEqual(len(messages), 2)
        self.assertTrue(any("cpu" in m for m in messages))
        self.assertTrue(any("gpu" in m for m in messages))


# ---------------------------------------------------------------- BoundedQueue
class BoundedQueueTest(unittest.TestCase):
    def test_under_budget_keeps_fifo_order(self):
        q = BoundedQueue(100)
        self.assertEqual(q.push("a", 10), 0)
        q.push("b", 20)
        self.assertEqual(q.snapshot(), ["a", "b"])
        self.assertEqual(list(q), ["a", "b"])
        self.assertEqual(q.bytes, 30)
        self.assertEqual(len(q), 2)

    def test_overflow_drops_oldest_first(self):
        q = BoundedQueue(20)
        q.push("a", 10)
        q.push("b", 10)
        evicted = q.push("c", 10)  # 30 > 20 -> drop "a" -> 20, stop
        self.assertEqual(evicted, 1)
        self.assertEqual(q.snapshot(), ["b", "c"])
        self.assertEqual(q.bytes, 20)

    def test_overflow_can_drop_several(self):
        q = BoundedQueue(10)
        q.push("a", 4)
        q.push("b", 4)
        evicted = q.push("c", 8)  # 16 -> drop a (12) -> still over -> drop b
        self.assertEqual(evicted, 2)
        self.assertEqual(q.snapshot(), ["c"])
        self.assertEqual(q.bytes, 8)

    def test_pinned_items_are_never_evicted(self):
        q = BoundedQueue(25)
        q.push("ctl", 5, pinned=True)
        q.push("d1", 15)
        evicted = q.push("d2", 15)  # 35 -> drop d1, the oldest unpinned
        self.assertEqual(evicted, 1)
        self.assertEqual(q.snapshot(), ["ctl", "d2"])
        self.assertEqual(q.bytes, 20)

    def test_pinned_item_over_budget_stays(self):
        q = BoundedQueue(10)
        q.push("ctl", 30, pinned=True)
        self.assertEqual(q.snapshot(), ["ctl"])
        self.assertEqual(q.bytes, 30)

    def test_keep_last_protects_the_only_item(self):
        q = BoundedQueue(10, keep_last=True)
        q.push("huge", 50)
        self.assertEqual(q.snapshot(), ["huge"])
        self.assertEqual(q.bytes, 50)
        q.push("x", 1)  # 51 > 10: two items, so keep_last steps aside
        self.assertEqual(q.snapshot(), ["x"])
        self.assertEqual(q.bytes, 1)

    def test_oversized_unpinned_item_evicts_itself(self):
        # documented caller contract: truncate before push (term.py does)
        q = BoundedQueue(10)
        evicted = q.push("huge", 50)
        self.assertEqual(evicted, 1)
        self.assertEqual(q.snapshot(), [])
        self.assertEqual(q.bytes, 0)

    def test_popleft_returns_oldest_and_updates_accounting(self):
        q = BoundedQueue(100)
        q.push("a", 10)
        q.push("b", 20)
        self.assertEqual(q.popleft(), "a")
        self.assertEqual(q.bytes, 20)
        self.assertEqual(len(q), 1)
        q.popleft()
        self.assertEqual(q.bytes, 0)
        with self.assertRaises(IndexError):
            q.popleft()

    def test_clear_resets_everything(self):
        q = BoundedQueue(100)
        q.push("a", 10)
        q.push("b", 20)
        q.clear()
        self.assertEqual(q.snapshot(), [])
        self.assertEqual(len(q), 0)
        self.assertEqual(q.bytes, 0)


# --------------------------------------------------- starter_args.parse_config
class ParseConfigTests(unittest.TestCase):
    """The single parse of the run knobs from the JSON config: the model
    list and the settings form read them from one place and cannot drift."""

    def test_flags_win_over_top_level_fields(self):
        # args is what really goes to the command line and what the PUT
        # edits: an explicit flag beats the legacy top-level field
        got = starter_args.parse_config({
            "model_name": "m", "parallel": 16,
            "args": ["--parallel", "4", "--max-context", "262144"]})
        self.assertEqual(got["parallel"], 4)
        self.assertEqual(got["context"], 262144)
        self.assertEqual(got["model_name"], "m")

    def test_top_level_fallback(self):
        got = starter_args.parse_config({
            "model_name": "m", "max_context_length": 8192,
            "n_parallel": 2})
        self.assertEqual(got["context"], 8192)
        self.assertEqual(got["parallel"], 2)
        got = starter_args.parse_config({"context_length": 1234})
        self.assertEqual(got["context"], 1234)

    def test_all_context_spellings(self):
        for flag in ("--max-context", "--max-ctx", "--ctx"):
            with self.subTest(flag=flag):
                got = starter_args.parse_config({"args": [flag, "4096"]})
                self.assertEqual(got["context"], 4096)

    def test_zero_flag_does_not_fall_through(self):
        # a 0 in the flag is a value (the engine default), not "no flag":
        # the top-level field must not resurrect the old number
        got = starter_args.parse_config({
            "max_context_length": 8192,
            "args": ["--max-context", "0"]})
        self.assertEqual(got["context"], 0)

    def test_garbage_values_never_raise(self):
        # "auto"/null/broken value — 0, not an exception: one bad entry must
        # not empty the whole model list
        got = starter_args.parse_config({"args": ["--parallel", "auto"]})
        self.assertEqual(got["parallel"], 0)
        got = starter_args.parse_config({"parallel": None,
                                         "max_context_length": "x"})
        self.assertEqual((got["parallel"], got["context"]), (0, 0))

    def test_non_dict_config_is_zeros(self):
        for raw in (None, "[1, 2]", 42):
            with self.subTest(raw=raw):
                self.assertEqual(
                    starter_args.parse_config(raw),
                    {"model_name": "", "parallel": 0, "context": 0,
                     "prefill": 0})

    def test_model_name_shapes(self):
        self.assertEqual(
            starter_args.parse_config({"name": "x"})["model_name"], "x")
        self.assertEqual(
            starter_args.parse_config({"model": {"name": "y"}})["model_name"],
            "y")

    def test_prefill_from_args(self):
        got = starter_args.parse_config({"args": ["--prefill", "150"]})
        self.assertEqual(got["prefill"], 150)


if __name__ == "__main__":
    unittest.main()
