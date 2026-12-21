#!/usr/bin/env python3
"""GET /api/kiosk/history + the kiosk rates means (kiosk/API.md).

The kiosk seed ring is the chart ring minus the dead core grid and plus
the trailing 30 s means the server now owns (user decision 2026-12-20,
offload analysis). Pure-projection checks plus the two endpoints in
process; nothing here touches the production rig. Stdlib unittest only.
"""
import json
import unittest
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

import config  # noqa: E402
import events  # noqa: E402
from harness import http_asgi, http_scope  # noqa: E402

import app as app_module  # noqa: E402


def ring_point(t, answer=None, pcie=(1.0, 2.0), idx=0, devs=(0,),
               cores=(50.0,)):
    """One synthetic _HISTORY point in the _compact shape."""
    gpus = [{"idx": idx, "pcie_rx_mib_s": pcie[0], "pcie_tx_mib_s": pcie[1]}] \
        if pcie else []
    return {
        "ts": t,
        "cpu": {"load1": 0.5, "load5": 0.4, "load15": 0.3,
                "cores_pct": list(cores), "temp_c": None},
        "gpus": gpus,
        "mem": {"total_gib": 1.0, "used_gib": 1.0, "avail_gib": 1.0,
                "swap_used_gib": 0.0, "hugepages_mib": None},
        "disk": {"read_mib_s": 0.0, "write_mib_s": 0.0, "io_pct": 0.0,
                 "top": [], "fs": []},
        "net": {"rx_mib_s": 0.0, "tx_mib_s": 0.0},
        "procs": {"top": [], "total": 0},
        "strata": {
            "engine": {"up": True, "known": True, "reason": "ok",
                       "model_id": "m", "state": "loaded",
                       "context": 8192, "parallel": 2},
            "monitor": {
                "sampled_at": t,
                "engine_devs": list(devs),
                "rates": {"answer_tok_s": answer, "prefill_tok_s": 100.0},
                "work": {"active": 0, "slots": []},
            },
        },
        "comfy": {"progress": {"state": "idle", "pct": None,
                               "node_class": None, "link": "down"}},
    }


class KioskHistoryTests(unittest.TestCase):
    """kiosk_history(): the strip, the means, the ring untouched."""

    def setUp(self):
        self._saved = list(events._HISTORY)
        events._HISTORY.clear()

    def tearDown(self):
        events._HISTORY.clear()
        events._HISTORY.extend(self._saved)

    def _fill(self):
        # 0.5 s ticks: 12 points of answer=10, then 12 of answer=20; the
        # 30 s window holds 60 points, so the whole ring is the window
        for i in range(12):
            events._HISTORY.append(ring_point(1000.0 + 0.5 * i, answer=10.0))
        for i in range(12):
            events._HISTORY.append(
                ring_point(1006.0 + 0.5 * i, answer=20.0))

    def test_cores_pct_stripped_ring_untouched(self):
        self._fill()
        out = events.kiosk_history()
        self.assertEqual(len(out), 24)
        for p in out:
            self.assertNotIn("cores_pct", p["cpu"])
            self.assertIn("load1", p["cpu"])
        # the hub's ring keeps its own shape (the web core grid needs it)
        for p in events._HISTORY:
            self.assertIn("cores_pct", p["cpu"])

    def test_means_trailing_window(self):
        self._fill()
        out = events.kiosk_history()
        # point 12 (t=1006): window covers t in (976, 1006] = points 0..12,
        # twelve 10.0 values and one 20.0 -> (12*10+20)/13
        self.assertAlmostEqual(out[12]["strata"]["monitor"]["rates"]
                               ["answer_mean_30s"], (120.0 + 20.0) / 13.0)
        # point 23 (t=1017.5): window (987.5, 1017.5] holds the whole ring
        # (every ts > 987.5): twelve 10.0 and twelve 20.0
        self.assertAlmostEqual(out_mean(events.kiosk_history(), 23,
                                        "answer_mean_30s"),
                               (12 * 10.0 + 12 * 20.0) / 24)
        # the very first point: window is just itself
        self.assertEqual(out_mean(events.kiosk_history(), 0,
                                  "answer_mean_30s"), 10.0)

    def test_window_leaves_after_30s(self):
        # a 40 s gap: the window of the new point holds only its own side
        events._HISTORY.append(ring_point(1000.0, answer=10.0))
        events._HISTORY.append(ring_point(1005.0, answer=10.0))
        events._HISTORY.append(ring_point(1045.0, answer=99.0))
        out = events.kiosk_history()
        self.assertEqual(out[2]["strata"]["monitor"]["rates"]
                         ["answer_mean_30s"], 99.0)
        self.assertAlmostEqual(out[1]["strata"]["monitor"]["rates"]
                               ["answer_mean_30s"], 10.0)

    def test_gaps_are_gaps(self):
        events._HISTORY.append(ring_point(1000.0, answer=10.0))
        events._HISTORY.append(ring_point(1000.5, answer=None))
        events._HISTORY.append(ring_point(1001.0, answer=20.0))
        out = events.kiosk_history()
        # a gap on the current point gaps the mean with it
        self.assertIsNone(out[1]["strata"]["monitor"]["rates"]
                          ["answer_mean_30s"])
        # the next point skips the gap and averages 10 and 20
        self.assertEqual(out[2]["strata"]["monitor"]["rates"]
                         ["answer_mean_30s"], 15.0)

    def test_pcie_mean_respects_engine_devs(self):
        p = ring_point(1000.0, answer=10.0, pcie=(1.0, 2.0), devs=(0,))
        p["gpus"].append({"idx": 1, "pcie_rx_mib_s": 100.0,
                          "pcie_tx_mib_s": 100.0})
        events._HISTORY.append(p)
        out = events.kiosk_history()
        # only idx 0 counts: 1+2
        self.assertEqual(out[0]["strata"]["monitor"]["rates"]
                         ["pcie_mean_30s"], 3.0)
        # a card in the set without both counters is a gap
        p2 = ring_point(1001.0, answer=10.0, pcie=None, devs=(0,))
        events._HISTORY.append(p2)
        out = events.kiosk_history()
        self.assertIsNone(out[1]["strata"]["monitor"]["rates"]
                          ["pcie_mean_30s"])

    def test_monitor_null_point_keeps_shape(self):
        p = ring_point(1000.0, answer=10.0)
        p["strata"]["monitor"] = None
        events._HISTORY.append(p)
        out = events.kiosk_history()
        self.assertIsNone(out[0]["strata"]["monitor"])

    def test_current_means_newest_point(self):
        events._HISTORY.append(ring_point(1000.0, answer=10.0))
        events._HISTORY.append(ring_point(1001.0, answer=20.0))
        m = events.current_means_30s()
        self.assertEqual(m["answer_mean_30s"], 15.0)
        events._HISTORY.clear()
        self.assertEqual(events.current_means_30s(),
                         {"answer_mean_30s": None, "pcie_mean_30s": None})


def out_mean(points, i, key):
    return points[i]["strata"]["monitor"]["rates"][key]


class EndpointTests(unittest.TestCase):
    """The two routes in process."""

    def _get(self, path):
        status, _headers, body = http_asgi(
            app_module.app, http_scope(path, host="localhost"))
        self.assertEqual(status, 200, body)
        return json.loads(body)

    def test_kiosk_history_route(self):
        saved = list(events._HISTORY)
        events._HISTORY.clear()
        try:
            events._HISTORY.append(ring_point(1000.0, answer=10.0))
            body = self._get("/api/kiosk/history")
        finally:
            events._HISTORY.clear()
            events._HISTORY.extend(saved)
        self.assertEqual(len(body["points"]), 1)
        p = body["points"][0]
        self.assertNotIn("cores_pct", p["cpu"])
        self.assertEqual(p["strata"]["monitor"]["rates"]["answer_mean_30s"],
                         10.0)
        json.dumps(body, allow_nan=False)

    def test_kiosk_state_rates_carry_means(self):
        saved = list(events._HISTORY)
        snap = {"ts": 1000.0,
                "strata": {"engine": {"up": True, "known": True,
                                      "reason": "ok", "model_id": "m",
                                      "state": "loaded", "context": 8192,
                                      "parallel": 2, "port": 8080,
                                      "loading": None},
                           "monitor": {"rates": {"answer_tok_s": 42.0},
                                       "work": {}}}}
        old = app_module.hub._last_snap
        app_module.hub._last_snap = snap
        events._HISTORY.clear()
        events._HISTORY.append(ring_point(1000.0, answer=42.0))
        try:
            with mock.patch.object(config, "BUILD", "b"):
                body = self._get("/api/kiosk/state")
        finally:
            app_module.hub._last_snap = old
            events._HISTORY.clear()
            events._HISTORY.extend(saved)
        rates = body["rates"]
        self.assertEqual(rates["answer_mean_30s"], 42.0)
        self.assertIn("pcie_mean_30s", rates)

    def test_kiosk_state_without_monitor_has_no_rates(self):
        saved = list(events._HISTORY)
        snap = {"ts": 1000.0,
                "strata": {"engine": {"up": False, "known": True,
                                      "reason": "down", "model_id": None,
                                      "state": None, "context": 0,
                                      "parallel": 0, "port": 8080,
                                      "loading": None},
                           "monitor": None}}
        old = app_module.hub._last_snap
        app_module.hub._last_snap = snap
        try:
            body = self._get("/api/kiosk/state")
        finally:
            app_module.hub._last_snap = old
            events._HISTORY.clear()
            events._HISTORY.extend(saved)
        self.assertIsNone(body["rates"])


if __name__ == "__main__":
    unittest.main(verbosity=2)