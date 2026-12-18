#!/usr/bin/env python3
"""Usage stats regressions: per-model reset, seen rollback, reset guard."""
import time
import unittest

import _bootstrap

_bootstrap.ensure_test_env()

from harness import usage_sandbox  # noqa: E402


def _request(rid: str, ts: float, *, model_marker: str = "") -> dict:
    return {
        "id": rid, "time": ts, "prompt_tokens": 100,
        "reused": 10, "output_tokens": 20, "prompt_ms": 12.0,
        "decode_ms": 34.0, "duration_s": 0.05, "finish": "stop",
        "marker": model_marker,
    }


class PerModelResetTests(unittest.TestCase):
    def test_old_rollups_of_other_models_and_energy_survive(self):
        with usage_sandbox() as (usage, _root):
            now = time.time()
            usage._record_requests("A", [_request("a-fresh", now - 10)])
            usage._record_requests("B", [_request("b-fresh", now - 9)])
            old_hour = usage._hour_start(now - 120 * 86400)
            with usage._db_lock, usage._db() as con:
                con.execute(
                    "INSERT OR REPLACE INTO agg_hour(hour, requests, prompt,"
                    " reused, output, prompt_ms, decode_ms)"
                    " VALUES(?,?,?,?,?,?,?)",
                    (old_hour, 7, 700, 70, 140, 70.0, 80.0))
                con.executemany(
                    "INSERT OR REPLACE INTO agg_model(model, hour, requests,"
                    " prompt, reused, output, decode_ms, last_ts)"
                    " VALUES(?,?,?,?,?,?,?,?)",
                    [("A", old_hour, 3, 300, 30, 60, 30.0, old_hour + 1),
                     ("B", old_hour, 4, 400, 40, 80, 40.0, old_hour + 2)])
                con.execute(
                    "INSERT OR REPLACE INTO energy(hour, gpu_wh, cpu_wh,"
                    " gpu_meas_s, cpu_meas_s) VALUES(?,?,?,?,?)",
                    (old_hour, 12.5, 3.5, 3600, 3600))
                con.execute("DELETE FROM agg_speed WHERE model IN ('A','B')")
                con.execute(
                    "INSERT INTO agg_speed(model, requests, solo_requests,"
                    " solo_output, solo_ms) VALUES('B', 4, 4, 80, 4000)")

            result = usage.reset("A")
            self.assertTrue(result.get("ok"), result)

            with usage._db_lock, usage._db() as con:
                old_b = con.execute(
                    "SELECT requests, prompt, output FROM agg_model"
                    " WHERE model='B' AND hour=?", (old_hour,)).fetchone()
                old_a = con.execute(
                    "SELECT 1 FROM agg_model WHERE model='A' AND hour=?",
                    (old_hour,)).fetchone()
                hour = con.execute(
                    "SELECT requests, prompt, output FROM agg_hour WHERE hour=?",
                    (old_hour,)).fetchone()
                energy = con.execute(
                    "SELECT gpu_wh, cpu_wh FROM energy WHERE hour=?",
                    (old_hour,)).fetchone()
                speed_b = con.execute(
                    "SELECT requests FROM agg_speed WHERE model='B'").fetchone()
            self.assertEqual(old_b, (4, 400, 80))
            self.assertIsNone(old_a)
            self.assertEqual(hour, (4, 400, 80))
            self.assertEqual(energy, (12.5, 3.5))
            self.assertIsNotNone(speed_b)

    def test_model_raw_is_exposed_for_unnamed_rows(self):
        with usage_sandbox() as (usage, _root):
            usage._record_requests("", [_request("unnamed", time.time() - 2)])
            row = next(r for r in usage.get_stats("all")["by_model"]
                       if r["model"] == "—")
            self.assertEqual(row.get("model_raw"), "")

    def test_empty_string_reset_deletes_only_unnamed_rows(self):
        with usage_sandbox() as (usage, _root):
            now = time.time()
            usage._record_requests("", [_request("unnamed", now - 2)])
            usage._record_requests("named", [_request("named", now - 1)])
            result = usage.reset("")
            self.assertTrue(result.get("ok"), result)
            with usage._db_lock, usage._db() as con:
                rows = {r[0] for r in con.execute("SELECT id FROM requests")}
            self.assertEqual(rows, {"named"})


class SeenRollbackTests(unittest.TestCase):
    def test_failed_transaction_does_not_mark_request_seen(self):
        with usage_sandbox() as (usage, _root):
            original = usage._refresh_speed

            def boom(*_args, **_kwargs):
                raise RuntimeError("injected failure after INSERT")

            usage._refresh_speed = boom
            try:
                with self.assertRaises(RuntimeError):
                    usage._record_requests(
                        "m", [_request("rollback-me", time.time() - 1)])
            finally:
                usage._refresh_speed = original

            self.assertNotIn("rollback-me", usage._SEEN_SET)
            # The next tick must insert it: the first transaction rolled back.
            usage._record_requests(
                "m", [_request("rollback-me", time.time() - 1)])
            with usage._db_lock, usage._db() as con:
                count = con.execute(
                    "SELECT COUNT(*) FROM requests WHERE id='rollback-me'"
                ).fetchone()[0]
            self.assertEqual(count, 1)


class PersistentResetGuardTests(unittest.TestCase):
    def test_two_resets_and_restart_do_not_resurrect_ids(self):
        with usage_sandbox() as (usage, _root):
            now = time.time()
            usage._record_requests("m", [_request("old-1", now - 3),
                                          _request("old-2", now - 2)])
            usage.reset("m")
            usage.reset(None)

            # The engine's history deque offers the same ids again.
            usage._record_requests("m", [_request("old-1", now - 3)])
            with usage._db_lock, usage._db() as con:
                self.assertEqual(con.execute(
                    "SELECT COUNT(*) FROM requests").fetchone()[0], 0)

            # Simulate a fresh process: every in-memory dedup/reset set is
            # empty.  The persistent guard must still reject the id.
            for name in ("_SEEN_IDS", "_SEEN_SET", "_RESET_IDS"):
                obj = getattr(usage, name, None)
                if hasattr(obj, "clear"):
                    obj.clear()
            usage._record_requests("m", [_request("old-2", now - 2)])
            with usage._db_lock, usage._db() as con:
                self.assertEqual(con.execute(
                    "SELECT COUNT(*) FROM requests").fetchone()[0], 0)


class CustomRangeTests(unittest.TestCase):
    def test_infinite_and_huge_custom_bounds_fall_back_to_week(self):
        with usage_sandbox() as (usage, _root):
            cases = [
                (1.0, float("inf")),
                (1e308, float("inf")),
                (1e308, time.time()),
                (float("nan"), time.time()),
            ]
            for frm, to in cases:
                with self.subTest(frm=frm, to=to):
                    result = usage.get_stats("custom", frm, to)
                    self.assertEqual(result["window"], "week")
                    self.assertTrue(result["buckets"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
