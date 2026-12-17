#!/usr/bin/env python3
"""QA-8: bucket aggregation regressions (review plan B2, prod bug confirmed
2026-12-17).

The bucket query used to SELECT raw agg_hour rows without GROUP BY/SUM: with
bucket=86400 (week/month/all) the per-bucket dict overwrote the hours of one
day and a single hour survived, so the bar sums came out many times below the
totals (the energy query next to it always had GROUP BY and was correct).
The regression: for a day spanning several hours, every bucket must equal the
sum of its own hours and the bucket sums must equal the totals.

Nothing here touches the production engine, the live UI or the repository
journal: the db is a usage_sandbox temporary.
"""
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
        hour rollup timestamp. At most one hour can fall into the previous
        day, so one bucket always holds at least four of them — exactly the
        shape the old query collapsed to a single hour."""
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

            # the shape that broke the old query must exist, or this test
            # would pass even with the bug back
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
        # bucket=3600: one row per bucket, SUM is the identity — the fix must
        # not change the day view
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


if __name__ == "__main__":
    unittest.main(verbosity=2)
