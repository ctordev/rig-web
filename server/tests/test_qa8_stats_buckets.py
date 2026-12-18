#!/usr/bin/env python3
"""Bucket aggregation regressions.

Every bucket must equal the sum of its own hours, and the bucket sums must
equal the totals.  The db is a usage_sandbox temporary; nothing touches
production.
"""
import json
import math
import os
import time
import unittest

import _bootstrap

_bootstrap.ensure_test_env()

from harness import usage_sandbox  # noqa: E402

# bucket field -> totals field (the two shapes name the token counters
# differently: prompt/prompt_tokens, output/output_tokens)
_FIELD_MAP = (("requests", "requests"), ("prompt", "prompt_tokens"),
              ("fresh", "fresh"), ("reused", "reused"),
              ("output", "output_tokens"))


class BucketAggregationTests(unittest.TestCase):
    def _seed_day(self, usage) -> dict:
        """Five consecutive hours ending at the current one, keyed by the
        hour rollup timestamp."""
        now = time.time()
        seeds = {}
        for i in range(5):
            hour = usage._hour_start(now - i * 3600)
            # reused <= prompt per hour, so the per-bucket and the totals
            # reused clamps agree and the sums are exact
            seeds[hour] = {
                "requests": i + 1,
                "prompt": 100 * (i + 1),
                "reused": 10 * (i + 1),
                "output": 20 * (i + 1),
            }
        with usage._db_lock, usage._db({}) as con:
            for hour, s in sorted(seeds.items()):
                con.execute(
                    "INSERT OR REPLACE INTO agg_hour(hour, requests, prompt,"
                    " reused, output, prompt_ms, decode_ms)"
                    " VALUES(?,?,?,?,?,?,?)",
                    (hour, s["requests"], s["prompt"], s["reused"],
                     s["output"], 0.0, 0.0))
        return seeds

    def test_daily_buckets_sum_their_hours_and_match_totals(self):
        with usage_sandbox() as (usage, _root):
            seeds = self._seed_day(usage)
            stats = usage.get_stats("week")
            self.assertEqual(stats["bucket_sec"], 86400)

            # a multi-hour bucket must exist, or this test would be vacuous
            multi = 0
            for b in stats["buckets"]:
                lo, hi = b["t"], b["t"] + stats["bucket_sec"]
                own = [s for h, s in seeds.items() if lo <= h < hi]
                if len(own) > 1:
                    multi += 1
                expected = {
                    "requests": sum(s["requests"] for s in own),
                    "prompt": sum(s["prompt"] for s in own),
                    "reused": sum(s["reused"] for s in own),
                    "fresh": sum(s["prompt"] - s["reused"] for s in own),
                    "output": sum(s["output"] for s in own),
                }
                for field in ("requests", "prompt", "fresh", "reused",
                              "output"):
                    self.assertEqual(
                        b[field], expected[field],
                        f"bucket t={b['t']} field {field}: "
                        f"bucket {b[field]} != sum of its hours "
                        f"{expected[field]}")
            self.assertGreater(multi, 0,
                               "no multi-hour bucket seeded: the test would "
                               "not catch the single-hour-survives bug")

            # and the bars must add up to the totals
            totals = stats["totals"]
            for bucket_field, total_field in _FIELD_MAP:
                self.assertEqual(
                    sum(b[bucket_field] for b in stats["buckets"]),
                    totals[total_field],
                    f"totals {total_field} != sum of the buckets")
            # the seeded hours are the whole journal: totals equal their sum
            for bucket_field, total_field in _FIELD_MAP:
                if bucket_field == "fresh":
                    seed_sum = sum(s["prompt"] - s["reused"]
                                   for s in seeds.values())
                else:
                    seed_sum = sum(s[bucket_field] for s in seeds.values())
                self.assertEqual(seed_sum, totals[total_field])

    def test_hourly_buckets_still_match_totals(self):
        # bucket=3600: one row per bucket, SUM is the identity — the day view
        with usage_sandbox() as (usage, _root):
            seeds = self._seed_day(usage)
            stats = usage.get_stats("day")
            self.assertEqual(stats["bucket_sec"], 3600)
            totals = stats["totals"]
            for bucket_field, total_field in _FIELD_MAP:
                self.assertEqual(
                    sum(b[bucket_field] for b in stats["buckets"]),
                    totals[total_field], bucket_field)
            self.assertEqual(
                sum(s["requests"] for s in seeds.values()),
                totals["requests"])

    def test_stats_exposes_the_rig_tz_offset(self):
        with usage_sandbox() as (usage, _root):
            stats = usage.get_stats("day")
            self.assertIn("server_tz_offset_sec", stats)
            self.assertIsInstance(stats["server_tz_offset_sec"], int)
            self.assertEqual(stats["server_tz_offset_sec"],
                             time.localtime(time.time()).tm_gmtoff)


class PoisonedRollupTests(unittest.TestCase):
    """Legacy Inf/NaN in any rollup must not break the stats response."""

    def test_poisoned_rollups_stay_json_finite(self):
        with usage_sandbox() as (usage, _root):
            now = time.time()
            hour = usage._hour_start(now)
            inf = float("inf")
            with usage._db_lock, usage._db({}) as con:
                con.execute(
                    "INSERT INTO agg_hour(hour, requests, prompt, reused,"
                    " output, prompt_ms, decode_ms) VALUES(?,?,?,?,?,?,?)",
                    (hour, inf, inf, inf, inf, inf, inf))
                con.execute(
                    "INSERT INTO agg_model(model, hour, requests, prompt,"
                    " reused, output, prompt_ms, decode_ms, last_ts)"
                    " VALUES(?,?,?,?,?,?,?,?,?)",
                    ("bad", hour, inf, inf, inf, inf, inf, inf, inf))
                con.execute(
                    "INSERT INTO agg_speed(model, requests, solo_requests,"
                    " solo_output, solo_ms, multi_requests, multi_output,"
                    " multi_union_ms) VALUES(?,?,?,?,?,?,?,?)",
                    ("bad", inf, inf, inf, inf, inf, 1e308, 1e-300))
            stats = usage.get_stats("day")
            json.dumps(stats, allow_nan=False)
            for b in stats["buckets"]:
                for key in ("requests", "prompt", "reused", "fresh",
                            "output", "gpu_wh", "cpu_wh", "measured_sec",
                            "api_cost_usd"):
                    self.assertTrue(math.isfinite(float(b[key])), (key, b[key]))
            for row in stats["by_model"]:
                for key in ("requests", "prompt", "reused", "fresh",
                            "output", "decode_ms", "last_ts",
                            "api_cost_usd"):
                    self.assertTrue(math.isfinite(float(row[key])),
                                    (key, row[key]))
            for row in stats["speeds"]:
                for key in ("requests", "solo_requests", "tps_stream",
                            "multi_requests", "tps"):
                    self.assertTrue(math.isfinite(float(row[key])),
                                    (key, row[key]))
            self.assertEqual(stats["speeds"][0]["tps"], 0.0)
            json.dumps(usage.get_speeds(), allow_nan=False)

    def test_normal_rollup_values_keep_their_types(self):
        with usage_sandbox() as (usage, _root):
            now = time.time()
            hour = usage._hour_start(now)
            with usage._db_lock, usage._db({}) as con:
                con.execute(
                    "INSERT INTO agg_hour(hour, requests, prompt, reused,"
                    " output, prompt_ms, decode_ms) VALUES(?,?,?,?,?,?,?)",
                    (hour, 3, 100, 10, 20, 1.5, 2.5))
                con.execute(
                    "INSERT INTO agg_model(model, hour, requests, prompt,"
                    " reused, output, prompt_ms, decode_ms, last_ts)"
                    " VALUES(?,?,?,?,?,?,?,?,?)",
                    ("ok", hour, 3, 100, 10, 20, 1.5, 2.5, now))
                con.execute(
                    "INSERT INTO agg_speed(model, requests, solo_requests,"
                    " solo_output, solo_ms, multi_requests, multi_output,"
                    " multi_union_ms) VALUES(?,?,?,?,?,?,?,?)",
                    ("ok", 3, 3, 20, 2500.0, 0, 0, 0.0))
            stats = usage.get_stats("day")
            bucket = next(b for b in stats["buckets"] if b["requests"])
            self.assertEqual(bucket["requests"], 3)
            self.assertIsInstance(bucket["requests"], int)
            self.assertEqual(bucket["prompt"], 100)
            self.assertIsInstance(bucket["prompt"], int)
            model = stats["by_model"][0]
            self.assertEqual(model["requests"], 3)
            self.assertIsInstance(model["requests"], int)
            self.assertEqual(model["decode_ms"], 2.5)
            speed = stats["speeds"][0]
            self.assertEqual(speed["requests"], 3)
            self.assertIsInstance(speed["requests"], int)
            self.assertEqual(speed["tps_stream"], 8.0)


class DstDailyBucketTests(unittest.TestCase):
    """Daily buckets follow local calendar dates across DST transitions."""

    def setUp(self):
        self._old_tz = os.environ.get("TZ")
        os.environ["TZ"] = "America/New_York"
        time.tzset()

    def tearDown(self):
        if self._old_tz is None:
            os.environ.pop("TZ", None)
        else:
            os.environ["TZ"] = self._old_tz
        time.tzset()

    @staticmethod
    def _mktime(year, month, day):
        return int(time.mktime((year, month, day, 0, 0, 0, 0, 0, -1)))

    def _nth_sunday(self, year, month, n):
        first = self._mktime(year, month, 1)
        # tm_wday: Monday=0 … Sunday=6
        day = 1 + (6 - time.localtime(first).tm_wday) % 7 + (n - 1) * 7
        return self._mktime(year, month, day)

    def _recent_transition_day(self, month, n):
        now = time.time()
        year = time.localtime(now).tm_year
        ts = self._nth_sunday(year, month, n)
        if ts > now - 2 * 86400:
            ts = self._nth_sunday(year - 1, month, n)
        return ts

    @staticmethod
    def _next_midnight(ts):
        lt = time.localtime(ts)
        return int(time.mktime((lt.tm_year, lt.tm_mon, lt.tm_mday + 1,
                                0, 0, 0, 0, 0, -1)))

    def _check_transition_day(self, month, n, expected_hours):
        day = self._recent_transition_day(month, n)
        next_day = self._next_midnight(day)
        # sanity: the test is really on a 23/25-hour local day
        self.assertEqual(next_day - day, expected_hours * 3600)
        with usage_sandbox() as (usage, _root):
            with usage._db_lock, usage._db({}) as con:
                for i in range(expected_hours):
                    hour = day + i * 3600
                    con.execute(
                        "INSERT OR REPLACE INTO agg_hour(hour, requests,"
                        " prompt, reused, output, prompt_ms, decode_ms)"
                        " VALUES(?,?,?,?,?,?,?)",
                        (hour, 1, 10, 1, 5, 0.0, 0.0))
                    con.execute(
                        "INSERT OR REPLACE INTO energy(hour, gpu_wh, cpu_wh,"
                        " gpu_meas_s, cpu_meas_s) VALUES(?,?,?,?,?)",
                        (hour, 1.0, 0.5, 60.0, 60.0))
            stats = usage.get_stats("custom", day - 3 * 86400,
                                    day + 3 * 86400)
            self.assertEqual(stats["bucket_sec"], 86400)
            by_t = {b["t"]: b for b in stats["buckets"]}
            self.assertIn(day, by_t)
            self.assertIn(next_day, by_t)
            self.assertEqual(by_t[day]["requests"], expected_hours)
            self.assertEqual(by_t[day]["prompt"], 10 * expected_hours)
            self.assertEqual(by_t[day]["gpu_wh"],
                             round(float(expected_hours), 2))
            for b in stats["buckets"]:
                lt = time.localtime(b["t"])
                self.assertEqual((lt.tm_hour, lt.tm_min, lt.tm_sec),
                                 (0, 0, 0))
            # the bars and the totals must stay in agreement
            self.assertEqual(
                sum(b["requests"] for b in stats["buckets"]),
                stats["totals"]["requests"])
            self.assertEqual(stats["totals"]["requests"], expected_hours)
            self.assertEqual(stats["totals"]["energy_wh"]["gpu"],
                             round(float(expected_hours), 1))

    def test_spring_forward_day_has_23_local_hours(self):
        self._check_transition_day(3, 2, 23)

    def test_fall_back_day_has_25_local_hours(self):
        self._check_transition_day(11, 1, 25)


if __name__ == "__main__":
    unittest.main(verbosity=2)
