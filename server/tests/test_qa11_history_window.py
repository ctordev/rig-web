#!/usr/bin/env python3
"""The history window parameter (E-5 phase 3, kiosk/API.md «window_s»).

Both ring endpoints (/api/kiosk/history and /api/history) answer the
optional ``window_s`` query parameter: the trailing slice of the ring
within window_s seconds of the newest finite ts. The contract checks
here: the default (missing parameter) is identical to the full-ring
answer, the limit is respected, the boundary values (0 / negative /
junk) fall back to the default instead of a 422, the trailing means are
computed over the FULL ring before the slice, and the window is anchored
at the newest point rather than wall-clock now. Stdlib unittest only.

The test env shrinks the ring (_bootstrap: TICK_SEC=0.1,
HISTORY_SEC=20 -> 200 points), so every expectation derives from the
actual ring capacity instead of the production numbers.
"""
import json
import unittest

import _bootstrap

_bootstrap.ensure_test_env()

import events  # noqa: E402
from harness import http_asgi, http_scope  # noqa: E402

import app as app_module  # noqa: E402

# Ring geometry of the fixtures: CAP points at STEP seconds, oldest at
# T0. Filling exactly CAP points leaves the ring exactly full (no point
# pushed out); NEWEST is then the last ts.
CAP = events._HISTORY_MAX
T0 = 1000.0
STEP = 0.5
NEWEST = T0 + STEP * (CAP - 1)

WINDOW = 60.0
CUTOFF = NEWEST - WINDOW
# inclusive boundary on an exact step grid: W/STEP + 1 points kept
KEEPS = int(WINDOW / STEP) + 1
# the window tests need a ring wider than the window (else the window
# covers everything and the slice expectations differ)
WINDOW_FITS = STEP * (CAP - 1) > WINDOW


def pt(t, answer=None):
    """A minimal ring point in the _compact shape: ts plus enough block
    shape for the kiosk projection to walk (rates for the means, one GPU
    with both PCIe counters for the pcie mean)."""
    return {
        "ts": t,
        "cpu": {"load1": 0.5, "load5": 0.4, "load15": 0.3,
                "cores_pct": [1.0], "temp_c": None},
        "gpus": [{"idx": 0, "pcie_rx_mib_s": 1.0, "pcie_tx_mib_s": 2.0}],
        "mem": {"total_gib": 1.0, "used_gib": 1.0, "avail_gib": 1.0},
        "disk": {"read_mib_s": 0.0, "write_mib_s": 0.0, "io_pct": 0.0},
        "net": {"rx_mib_s": 0.0, "tx_mib_s": 0.0},
        "procs": {"top": [], "total": 0},
        "strata": {
            "engine": {"up": True, "known": True},
            "monitor": {"engine_devs": [0],
                        "rates": {"answer_tok_s": answer,
                                  "prefill_tok_s": 100.0}},
        },
        "comfy": {"progress": {"state": "idle", "pct": None,
                               "node_class": None, "link": "down"}},
    }


def fill(t0=T0, step=STEP, n=None, value=None):
    """n points at `step` seconds starting at `t0` (default: exactly
    filling the ring); `value` is a rate or a callable i -> rate."""
    if n is None:
        n = CAP
    for i in range(n):
        ans = value(i) if callable(value) else value
        events._HISTORY.append(pt(t0 + step * i, answer=ans))


class RingCase(unittest.TestCase):
    """Saves, clears and restores the hub ring around each test."""

    def setUp(self):
        self._saved = list(events._HISTORY)
        events._HISTORY.clear()

    def tearDown(self):
        events._HISTORY.clear()
        events._HISTORY.extend(self._saved)


class WindowSliceTests(RingCase):
    """events.history_points / kiosk_history with window_s."""

    def test_default_is_the_full_ring(self):
        fill(value=10.0)
        full = events.kiosk_history()
        self.assertEqual(len(full), CAP)
        # the default contract: no parameter equals the full answer
        self.assertEqual(events.kiosk_history(), full)
        self.assertEqual(events.kiosk_history(window_s=None), full)
        # a window wider than the ring is the whole ring
        self.assertEqual(events.kiosk_history(window_s=10.0 ** 9), full)
        # the raw ring endpoint the same way
        self.assertEqual(events.history_points(), list(events._HISTORY))
        self.assertEqual(events.history_points(window_s=None),
                         list(events._HISTORY))
        self.assertEqual(events.history_points(window_s=10.0 ** 9),
                         list(events._HISTORY))

    @unittest.skipUnless(WINDOW_FITS, "ring narrower than the window")
    def test_window_keeps_the_trailing_points(self):
        fill(value=10.0)
        win = events.kiosk_history(window_s=WINDOW)
        self.assertEqual(len(win), KEEPS)
        self.assertEqual(win[0]["ts"], CUTOFF)
        self.assertEqual(win[-1]["ts"], NEWEST)
        # the raw ring endpoint slices the same way
        raw = events.history_points(window_s=WINDOW)
        self.assertEqual(len(raw), KEEPS)
        self.assertEqual(raw[0]["ts"], CUTOFF)
        # the ring itself is untouched (the hub owns it)
        self.assertEqual(len(events._HISTORY), CAP)

    @unittest.skipUnless(WINDOW_FITS, "ring narrower than the window")
    def test_window_is_anchored_at_the_newest_point(self):
        # a stalled hub: the ring is an old epoch. The window anchors at
        # the newest point, not wall-clock now — the answer is the
        # freshest data the server holds, deterministically.
        fill(value=10.0)
        win = events.kiosk_history(window_s=30.0)
        self.assertEqual(len(win), int(30.0 / STEP) + 1)
        self.assertEqual(win[0]["ts"], NEWEST - 30.0)
        self.assertEqual(win[-1]["ts"], NEWEST)

    def test_non_positive_window_is_the_default(self):
        fill(value=10.0)
        full = events.kiosk_history()
        # events-level leniency: 0 and negative behave like None
        self.assertEqual(events.kiosk_history(window_s=0), full)
        self.assertEqual(events.kiosk_history(window_s=-5.0), full)
        self.assertEqual(events.history_points(window_s=0),
                         list(events._HISTORY))

    def test_junk_ts_points_leave_the_window_but_stay_in_the_default(self):
        events._HISTORY.append(pt(1000.0, answer=10.0))
        junk = pt(1000.5, answer=20.0)
        junk["ts"] = None
        events._HISTORY.append(junk)
        nan_ts = pt(1001.0, answer=30.0)
        nan_ts["ts"] = float("nan")
        events._HISTORY.append(nan_ts)
        events._HISTORY.append(pt(1030.0, answer=40.0))
        # default: everything rides (the wire nulls the junk ts via
        # finite_json; the events level keeps the points as they are)
        self.assertEqual(len(events.kiosk_history()), 4)
        self.assertEqual(len(events.history_points()), 4)
        # window mode: a point without a usable ts cannot be placed on
        # the time axis and falls outside every window
        win = events.kiosk_history(window_s=30.0)   # anchor 1030 -> cutoff 1000
        self.assertEqual([p["ts"] for p in win], [1000.0, 1030.0])

    def test_empty_ring_with_window(self):
        self.assertEqual(events.kiosk_history(window_s=60.0), [])
        self.assertEqual(events.history_points(window_s=60.0), [])

    @unittest.skipUnless(WINDOW_FITS, "ring narrower than the window")
    def test_means_are_computed_over_the_full_ring(self):
        # alternating rates: any truncated look-back would show up as a
        # different mean
        fill(value=lambda i: 10.0 if i % 2 == 0 else 20.0)
        full = events.kiosk_history()
        win = events.kiosk_history(window_s=WINDOW)
        self.assertLess(len(win), len(full))
        by_ts = {p["ts"]: p for p in full}
        for p in win:
            # every windowed point equals its full-response twin exactly
            self.assertEqual(p, by_ts[p["ts"]])

    @unittest.skipUnless(WINDOW_FITS, "ring narrower than the window")
    def test_first_windowed_point_keeps_its_pre_window_lookback(self):
        # a regime change at the cutoff: points before the window are
        # 100.0, points inside are 1.0. The first windowed point sits AT
        # the cutoff, so its whole 30 s look-back is pre-window: means
        # computed after slicing would answer ~1.0 instead.
        fill(value=lambda i: 100.0 if T0 + STEP * i < CUTOFF else 1.0)
        win = events.kiosk_history(window_s=WINDOW)
        first = win[0]
        self.assertEqual(first["ts"], CUTOFF)
        mean = first["strata"]["monitor"]["rates"]["answer_mean_30s"]
        full = events.kiosk_history()
        twin = next(p for p in full if p["ts"] == CUTOFF)
        self.assertEqual(
            mean,
            twin["strata"]["monitor"]["rates"]["answer_mean_30s"])
        # the pre-window values dominate the look-back (the exact count
        # depends on the inclusive boundary of _window_mean; the point
        # is that the mean stayed near 100 instead of collapsing to 1)
        self.assertGreater(mean, 50.0)


class RouteWindowTests(RingCase):
    """The two routes with the window_s query parameter."""

    def _get(self, path, query=b""):
        status, _headers, body = http_asgi(
            app_module.app, http_scope(path, host="localhost",
                                       query_string=query))
        return status, json.loads(body)

    def test_kiosk_route_default_equals_a_wide_window(self):
        fill(value=10.0)
        _s1, plain = self._get("/api/kiosk/history")
        _s2, wide = self._get("/api/kiosk/history",
                              b"window_s=100000000")
        self.assertEqual(len(plain["points"]), CAP)
        self.assertEqual(plain, wide)
        # the response shape is unchanged and wire-safe
        json.dumps(plain, allow_nan=False)

    @unittest.skipUnless(WINDOW_FITS, "ring narrower than the window")
    def test_kiosk_route_window_slices(self):
        fill(value=10.0)
        _s, body = self._get("/api/kiosk/history", b"window_s=60")
        self.assertEqual(len(body["points"]), KEEPS)
        self.assertEqual(body["points"][0]["ts"], CUTOFF)
        # the kiosk projection still rides: means present, cores stripped
        p = body["points"][0]
        self.assertNotIn("cores_pct", p["cpu"])
        self.assertIn("answer_mean_30s", p["strata"]["monitor"]["rates"])

    def test_kiosk_route_boundary_values_fall_back_to_default(self):
        fill(value=10.0)
        _s, plain = self._get("/api/kiosk/history")
        junk = ["abc", "0", "-3", "", "NaN", "nan", "inf", "-inf",
                "1e400", "  ", "960x", "60s"]
        for value in junk:
            status, body = self._get(
                "/api/kiosk/history",
                ("window_s=" + value).encode("latin-1"))
            # never a 422: a broken parameter is a fallback, not an error
            self.assertEqual(status, 200, f"window_s={value!r}")
            self.assertEqual(body, plain, f"window_s={value!r}")

    @unittest.skipUnless(WINDOW_FITS, "ring narrower than the window")
    def test_kiosk_route_accepts_a_float_window(self):
        fill(value=10.0)
        _s, body = self._get("/api/kiosk/history", b"window_s=60.25")
        # cutoff NEWEST-60.25: the first kept point is the first grid
        # ts at or after it -> NEWEST-60 grid point
        self.assertEqual(body["points"][0]["ts"], NEWEST - 60.0)
        self.assertEqual(len(body["points"]), KEEPS)

    @unittest.skipUnless(WINDOW_FITS, "ring narrower than the window")
    def test_web_route_window_same_semantics(self):
        fill(value=10.0)
        _s1, plain = self._get("/api/history")
        _s2, wide = self._get("/api/history", b"window_s=100000000")
        self.assertEqual(len(plain["points"]), CAP)
        self.assertEqual(plain, wide)
        _s3, win = self._get("/api/history", b"window_s=60")
        self.assertEqual(len(win["points"]), KEEPS)
        self.assertEqual(win["points"][0]["ts"], CUTOFF)
        for value in ["abc", "0", "-3"]:
            status, body = self._get(
                "/api/history", ("window_s=" + value).encode("latin-1"))
            self.assertEqual(status, 200, f"window_s={value!r}")
            self.assertEqual(body, plain, f"window_s={value!r}")

    def test_web_route_window_keeps_the_raw_shape(self):
        # /api/history serves the raw ring: cores_pct stays (the web
        # core grid draws it), no means are baked in
        fill(value=10.0)
        _s, win = self._get("/api/history", b"window_s=60")
        p = win["points"][0]
        self.assertIn("cores_pct", p["cpu"])
        self.assertNotIn("answer_mean_30s",
                         p["strata"]["monitor"]["rates"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
