#!/usr/bin/env python3
"""GET /api/kiosk/state: the kiosk projection contract (kiosk/API.md).

Pure-projection checks (full shape with a monitor, monitor=None, the
degraded fallbacks, NaN/Inf, dropped blocks, missing-key leniency), the
endpoint in-process (hub snapshot + cold path + power_enabled gate) and
the end-to-end fake-mode run (AppProcess, RIG_WEB_FAKE=1 — the kiosk
emulator tests against exactly this mode). Stdlib unittest only; nothing
here touches the production rig.
"""
import copy
import json
import math
import time
import unittest
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

import collectors  # noqa: E402
import config  # noqa: E402
import kiosk_api  # noqa: E402
from harness import AppProcess, http_asgi, http_scope  # noqa: E402

import app as app_module  # noqa: E402

# The kiosk contract's top-level key set (kiosk/API.md, GET /api/kiosk/state).
KIOSK_KEYS = {"ts", "build", "power_enabled", "engine", "instance",
              "model", "source", "live", "slots", "requests", "queue",
              "rates", "totals", "recent", "topology", "devices", "cpu",
              "gpus", "mem", "disk", "net", "procs", "comfy"}
QUEUE_KEYS = {"queued", "max_queue", "admission_rejected",
              "oldest_queue_s", "active", "slots_effective", "waiting",
              "groups", "occupied_slots", "outside_slots",
              "queue_timeouts", "client_disconnect_cancels"}


def full_snapshot() -> dict:
    """A hub-shaped snapshot carrying every source key API.md mentions,
    including all the ones the projection must drop — it mirrors the live
    collector blocks (collectors/strata.py, collectors/gpu.py) and the
    fake collector shape at once."""
    t = 1734690000.0
    return {
        "ts": t,
        "build": "test-build",
        "cpu": {"load1": 0.5, "load5": 0.4, "load15": 0.3,
                "cores_pct": [12.0, 8.0], "temp_c": None},
        "gpus": [{"idx": 0, "name": "V100-SXM2-32GB", "util_pct": 55.0,
                  "mem_used_mib": 16000, "mem_total_mib": 32768,
                  "temp_c": 65.0, "power_w": 180.0, "power_limit": 300,
                  "pcie_rx_mib_s": 211.1, "pcie_tx_mib_s": 30.7,
                  "pcie_counters": True, "pcie_gen": 3, "pcie_width": 16}],
        "mem": {"total_gib": 125.0, "used_gib": 70.0, "avail_gib": 50.0,
                "swap_used_gib": 0.0, "hugepages_mib": 47964},
        "disk": {"read_mib_s": 10.0, "write_mib_s": 2.0, "io_pct": 3.0,
                 "top": [{"pid": 1234, "cmd": "strata"}],
                 "fs": [{"mount": "/", "size_gib": 100.0}]},
        "net": {"rx_mib_s": 1.0, "tx_mib_s": 0.5},
        "procs": {"top": [{"pid": 1, "name": "a", "cmd": "a",
                           "cpu_pct": 5.0, "mem_pct": 1.0, "rss_mib": 10.0},
                          {"pid": 2, "name": "b", "cmd": "b",
                           "cpu_pct": 9.0, "mem_pct": 2.0, "rss_mib": 20.0},
                          {"pid": 3, "name": "c", "cmd": "c",
                           "mem_pct": 0.5}],
                  "total": 100},
        "strata": {
            "engine": {"up": True, "known": True, "reason": "ok",
                       "model_id": "m1", "state": "loaded",
                       "context": 262144, "parallel": 14, "port": 8080,
                       "loading": None},
            "monitor": {
                "schema_version": 1, "source": "test", "sampled_at": t,
                "instance": {"id": "i1", "state": "ready"},
                "model": {"id": "m1", "loaded": True},
                "work": {
                    "slots_requested": 4, "slots_effective": 4,
                    "active": 1, "queued": 2, "waiting": 0,
                    "outside_slots": 0, "groups": 1, "occupied_slots": 1,
                    "max_queue": 16, "admission_limit": 8,
                    "admission_reserved": 0, "admission_rejected": 1,
                    "oldest_queue_s": None, "queue_timeout_s": 300.0,
                    "queue_timeouts": 0, "client_disconnect_cancels": 0,
                    "slots": [{"slot": 0, "state": "busy",
                               "request_id": "r1", "held_tokens": 128,
                               "prompt_tokens": 1024, "prompt_read": 1024,
                               "generated": 123, "elapsed_s": 5.2,
                               "tok_s": 42.1, "group": 0, "replica": 0}],
                    "requests": [{"id": "r1", "state": "decoding",
                                  "slot": 0, "group": 0, "replica": 0,
                                  "prompt_tokens": 1024,
                                  "prompt_read": 1024, "generated": 123,
                                  "first_engine_token_s": 0.1,
                                  "queued_at": t - 5.0,
                                  "admitted_at": t - 4.8}],
                },
                "live": {"state": "generating", "phase": "generating",
                         "queued": 0, "running": 1, "prompt_tokens": 1024,
                         "prompt_read": 1024, "prompt_total": 1024,
                         "generated": 123, "max_tokens": 900,
                         "elapsed_s": 5.2, "tok_s": 42.1,
                         "tok_s_mean": 40.5, "prefill_tok_s_mean": 1800.0,
                         "reused": 700, "ts": t},
                "rates": {"answer_tok_s": 42.1, "answer_window_s": 5.0,
                          "prefill_tok_s": 1800.0,
                          "output_tokens_server_counter": 999},
                "topology": {"mode": "split", "configured_split": "1:1",
                             "selected_devices": [0, 1], "resolved": True,
                             "stages": [{"stage": 0}], "source": "test"},
                "devices": [{"index": 0, "name": "V100-SXM2-32GB",
                             "mem_used": 16000000000,
                             "mem_total": 34300000000, "util": 55.0,
                             "temp": 65, "power": 180.0,
                             "power_limit": 300, "pcie_gen": 3,
                             "pcie_gen_max": 3, "pcie_width": 16,
                             "pcie_width_max": 16}],
                "engine_devs": [0, 1],
                "ram": {"used": 75000000000, "total": 134000000000},
                "recent": [{"id": "x"}],
                "recent": [{"id": "x", "time": t - 10.0,
                            "finish": "error", "junk": 1},
                           {"finish": "stop"}, "junkrow"],
                "totals": {"requests": 1},
                "activity": {"available": True, "events": []},
            },
        },
        "comfy": {"progress": {"state": "idle", "prompt_id": None,
                               "node": None, "value": 0, "max": 0,
                               "pct": None, "updated": 0.0,
                               "status_updated": 0.0, "link": "down",
                               "node_class": None}},
    }


def _walk_keys(obj, prefix=""):
    """Every key path in a JSON-shaped tree, for the absence scans."""
    if isinstance(obj, dict):
        for key, value in obj.items():
            yield prefix + str(key)
            yield from _walk_keys(value, prefix + str(key) + ".")
    elif isinstance(obj, list):
        for item in obj:
            yield from _walk_keys(item, prefix)


class ProjectionTests(unittest.TestCase):
    """project() against a realistic snapshot, the degraded fallbacks and
    junk input — the pure half of the contract."""

    def test_full_shape_projects_every_block(self):
        out = kiosk_api.project(full_snapshot(), True)
        self.assertEqual(set(out), KIOSK_KEYS)

        self.assertEqual(out["ts"], 1734690000.0)
        self.assertEqual(out["build"], "test-build")
        self.assertIs(out["power_enabled"], True)

        # engine: the contract keys, no port, loading as-is
        self.assertEqual(out["engine"], {
            "up": True, "known": True, "reason": "ok", "model_id": "m1",
            "state": "loaded", "context": 262144, "parallel": 14,
            "loading": None})

        # live: the monitor.live block minus its own ts
        src_live = full_snapshot()["strata"]["monitor"]["live"]
        self.assertEqual(out["live"],
                         {k: v for k, v in src_live.items() if k != "ts"})

        # slots: every source key preserved (group/replica included)
        self.assertEqual(out["slots"],
                         full_snapshot()["strata"]["monitor"]["work"]["slots"])
        # requests: every source key preserved (the Strata route prints
        # group/replica)
        self.assertEqual(out["requests"],
                         full_snapshot()["strata"]["monitor"]["work"]["requests"])
        # queue: exactly the contract keys, values from work
        self.assertEqual(out["queue"], {
            "queued": 2, "max_queue": 16, "admission_rejected": 1,
            "oldest_queue_s": None, "active": 1, "slots_effective": 4,
            "waiting": 0, "groups": 1, "occupied_slots": 1,
            "outside_slots": 0, "queue_timeouts": 0,
            "client_disconnect_cancels": 0})
        # instance/model/source: the nullable monitor blocks ride as they
        # are (the Strata instance card and the source hints read them)
        self.assertEqual(out["instance"], {"id": "i1", "state": "ready"})
        self.assertEqual(out["model"], {"id": "m1", "loaded": True})
        self.assertEqual(out["source"], "test")
        # rates: as they are (the speed card's IO ledger reads the counter)
        self.assertEqual(out["rates"], full_snapshot()["strata"]["monitor"]["rates"])
        # totals: the monitor's totals block rides through for the hint row
        self.assertEqual(out["totals"], {"requests": 1})
        # recent: full rows ride; junk rows drop (the Strata recent-
        # requests table reads the token/latency columns)
        self.assertEqual(out["recent"], [
            {"id": "x", "time": 1734690000.0 - 10.0, "finish": "error",
             "junk": 1},
            {"finish": "stop"}])
        # topology: as it is; engine_devs and ram folded in
        self.assertEqual(out["topology"], {
            "mode": "split", "configured_split": "1:1",
            "selected_devices": [0, 1], "resolved": True,
            "stages": [{"stage": 0}], "source": "test",
            "engine_devs": [0, 1],
            "ram": {"used": 75000000000, "total": 134000000000}})
        # devices: the PCIe link keys ride (the Strata device table's
        # PCIe column), the throughput keys drop
        self.assertEqual(out["devices"], [{
            "index": 0, "name": "V100-SXM2-32GB",
            "mem_used": 16000000000, "mem_total": 34300000000,
            "util": 55.0, "temp": 65, "power": 180.0, "power_limit": 300,
            "pcie_gen": 3, "pcie_gen_max": 3, "pcie_width": 16,
            "pcie_width_max": 16}])

        # cpu/net/mem/disk/gpus as they are (the dashboard draws every
        # series the web cards carry: pcie, swap badge, fs rows)
        self.assertEqual(out["cpu"], full_snapshot()["cpu"])
        self.assertEqual(out["net"], full_snapshot()["net"])
        self.assertEqual(out["mem"], full_snapshot()["mem"])
        self.assertEqual(out["disk"], full_snapshot()["disk"])
        self.assertEqual(out["gpus"], full_snapshot()["gpus"])
        # procs: top-10 by cpu desc, null cpu last
        self.assertEqual(out["procs"], {"top": [
            {"pid": 2, "name": "b", "cmd": "b",
             "cpu_pct": 9.0, "mem_pct": 2.0, "rss_mib": 20.0},
            {"pid": 1, "name": "a", "cmd": "a",
             "cpu_pct": 5.0, "mem_pct": 1.0, "rss_mib": 10.0},
            {"pid": 3, "name": "c", "cmd": "c", "mem_pct": 0.5}],
            "total": 100})
        # comfy: the four-key progress projection
        self.assertEqual(out["comfy"], {"state": "idle", "pct": None,
                                        "node_class": None,
                                        "link": "down"})

    def test_monitor_null_shape(self):
        snap = full_snapshot()
        snap["strata"]["monitor"] = None
        out = kiosk_api.project(snap, False)
        self.assertEqual(set(out), KIOSK_KEYS)
        self.assertIsNone(out["instance"])
        self.assertIsNone(out["model"])
        self.assertIsNone(out["source"])
        self.assertIsNone(out["live"])
        self.assertEqual(out["slots"], [])
        self.assertEqual(out["requests"], [])
        self.assertEqual(out["queue"], {"queued": 0, "max_queue": 0,
                                        "admission_rejected": 0,
                                        "oldest_queue_s": None,
                                        "active": 0, "slots_effective": 0,
                                        "waiting": 0, "groups": 0,
                                        "occupied_slots": 0,
                                        "outside_slots": 0,
                                        "queue_timeouts": 0,
                                        "client_disconnect_cancels": 0})
        self.assertIsNone(out["rates"])
        self.assertIsNone(out["topology"])
        self.assertEqual(out["devices"], [])
        self.assertEqual(out["recent"], [])
        # the rest of the snapshot still projects
        self.assertEqual(out["engine"]["up"], True)
        self.assertIs(out["power_enabled"], False)

    def test_degraded_fallbacks_project_with_identical_keys(self):
        degraded = {"ts": time.time(), **collectors.fallbacks()}
        out = kiosk_api.project(degraded, False)
        full = kiosk_api.project(full_snapshot(), False)
        self.assertEqual(set(out), set(full))
        self.assertEqual(set(out), KIOSK_KEYS)
        # the degraded engine/monitor readings, same form as the live path
        self.assertIs(out["engine"]["up"], False)
        self.assertIs(out["engine"]["known"], False)
        self.assertNotIn("port", out["engine"])
        self.assertIsNone(out["live"])
        self.assertEqual(out["slots"], [])
        self.assertEqual(out["queue"]["queued"], 0)
        self.assertEqual(out["comfy"]["state"], "idle")
        self.assertEqual(out["cpu"]["cores_pct"], [])
        # object blocks carry the same keys on both paths; the monitor-
        # derived blocks are null/empty in the degraded form by contract
        # (kiosk/API.md: the form does not differ, only the values do)
        for block in ("engine", "queue", "comfy", "mem", "disk", "net",
                      "cpu"):
            self.assertEqual(set(out[block]), set(full[block]), block)

    def test_nan_and_inf_become_null(self):
        snap = full_snapshot()
        snap["ts"] = float("nan")
        snap["cpu"]["load1"] = float("inf")
        snap["mem"]["used_gib"] = float("nan")
        snap["strata"]["monitor"]["rates"]["answer_tok_s"] = \
            float("-inf")
        snap["strata"]["monitor"]["live"]["tok_s"] = float("inf")
        out = kiosk_api.project(snap, True)
        self.assertIsNone(out["ts"])
        self.assertIsNone(out["cpu"]["load1"])
        self.assertIsNone(out["mem"]["used_gib"])
        self.assertIsNone(out["rates"]["answer_tok_s"])
        self.assertIsNone(out["live"]["tok_s"])
        # proof the output is wire-safe: strict JSON accepts it
        json.dumps(out, allow_nan=False)

    def test_dropped_blocks_are_absent_anywhere(self):
        out = kiosk_api.project(full_snapshot(), True)
        keys = list(_walk_keys(out))
        # the system blocks ride through (the dashboard is a web port)
        self.assertIn("disk.top", keys)
        self.assertIn("disk.fs", keys)
        self.assertIn("mem.swap_used_gib", keys)
        self.assertIn("mem.hugepages_mib", keys)
        self.assertIn("gpus.pcie_rx_mib_s", keys)
        self.assertIn("rates.output_tokens_server_counter", keys)
        self.assertIn("procs", out)
        # the devices block keeps the PCIe link keys (the Strata device
        # table prints them) but drops the throughput/counter keys —
        # those ride on the system gpus block only
        for device in out["devices"]:
            for drop in ("pcie_rx_mib_s", "pcie_tx_mib_s", "pcie_counters"):
                self.assertNotIn(drop, device)
            self.assertIn("pcie_gen", device)
        # the work rows ride with group/replica (the Strata route and the
        # slots card print them)
        for row in out["requests"]:
            self.assertIn("group", row)
            self.assertIn("replica", row)
        # topology rides as it is (the hint reads stages/source)
        self.assertIn("stages", out["topology"])
        self.assertIn("source", out["topology"])
        self.assertNotIn("port", out["engine"])
        self.assertNotIn("ts", out["live"])
        # the remaining monitor-level blocks never reach the output;
        # instance/model/source ride as top-level keys
        for key in ("schema_version", "sampled_at", "activity"):
            self.assertNotIn(key, keys)
        self.assertIn("instance", out)
        self.assertIn("model", out)
        self.assertIn("source", out)

    def test_missing_keys_and_garbage_are_lenient(self):
        # a bare snapshot projects to the full contract shape
        out = kiosk_api.project({}, True)
        self.assertEqual(set(out), KIOSK_KEYS)
        self.assertIsNone(out["ts"])
        self.assertEqual(out["engine"]["up"], False)
        self.assertIsNone(out["live"])
        self.assertEqual(out["queue"]["queued"], 0)
        self.assertEqual(out["comfy"]["state"], None)
        self.assertEqual(out["procs"], {"top": [], "total": 0})
        self.assertEqual(out["totals"], {})
        self.assertEqual(out["recent"], [])

    def test_monitor_without_topology_projects_null_devs(self):
        # documented edge (kiosk/API.md «Правила проекции»): monitor is
        # present but carries no topology key -> topology is a dict with
        # null engine_devs/ram, NOT null; the kiosk GPU fallback then
        # shows all host cards. Null topology only for monitor == null.
        snap = {"ts": 1.0, "strata": {"engine": {"up": True},
                                      "monitor": {"work": {}}}}
        out = kiosk_api.project(snap, True)
        self.assertEqual(out["topology"], {"engine_devs": None, "ram": None})
        self.assertEqual(out["recent"], [])
        # partial blocks: a monitor without work/live/rates/topology
        snap = {"ts": 1.0, "strata": {"engine": {"up": True},
                                      "monitor": {"devices": [
                                          {"index": 0}, "junk", None]}}}
        out = kiosk_api.project(snap, True)
        self.assertEqual(out["engine"]["context"], 0)
        self.assertEqual(out["engine"]["parallel"], 0)
        self.assertIsNone(out["live"])
        self.assertEqual(out["slots"], [])
        self.assertEqual(out["queue"], {"queued": 0, "max_queue": 0,
                                        "admission_rejected": 0,
                                        "oldest_queue_s": None,
                                        "active": 0, "slots_effective": 0,
                                        "waiting": 0, "groups": 0,
                                        "occupied_slots": 0,
                                        "outside_slots": 0,
                                        "queue_timeouts": 0,
                                        "client_disconnect_cancels": 0})
        self.assertIsNone(out["rates"])
        self.assertEqual(out["topology"]["engine_devs"], None)
        self.assertEqual(out["devices"], [{"index": 0}])

    def test_project_does_not_mutate_the_snapshot(self):
        snap = full_snapshot()
        before = copy.deepcopy(snap)
        kiosk_api.project(snap, True)
        self.assertEqual(snap, before)


class EndpointTests(unittest.TestCase):
    """The route in-process: hub-snapshot path, cold path, power gate."""

    def _get(self, path="/api/kiosk/state"):
        status, _headers, body = http_asgi(
            app_module.app, http_scope(path, host="localhost"))
        self.assertEqual(status, 200, body)
        return json.loads(body)

    def test_hub_snapshot_is_projected_and_build_stamped(self):
        snap = full_snapshot()
        old = app_module.hub._last_snap
        app_module.hub._last_snap = snap
        try:
            with mock.patch.object(config, "BUILD", "endpoint-build"):
                out = self._get()
        finally:
            app_module.hub._last_snap = old
        self.assertEqual(set(out), KIOSK_KEYS)
        # the handler stamps config.BUILD over the snapshot's own build
        self.assertEqual(out["build"], "endpoint-build")
        self.assertEqual(out["engine"]["model_id"], "m1")
        self.assertEqual(out["queue"]["queued"], 2)
        # the hub's shared object must not have been touched
        self.assertEqual(snap.get("build"), "test-build")

    def test_power_enabled_reflects_config(self):
        old = app_module.hub._last_snap
        app_module.hub._last_snap = full_snapshot()
        try:
            with mock.patch.object(config, "POWER_ENABLED", "1"):
                self.assertIs(self._get()["power_enabled"], True)
            with mock.patch.object(config, "POWER_ENABLED", "0"):
                self.assertIs(self._get()["power_enabled"], False)
        finally:
            app_module.hub._last_snap = old

    def test_nan_and_inf_via_endpoint_are_null(self):
        snap = full_snapshot()
        snap["ts"] = float("nan")
        snap["cpu"]["load5"] = float("inf")
        old = app_module.hub._last_snap
        app_module.hub._last_snap = snap
        try:
            out = self._get()
        finally:
            app_module.hub._last_snap = old
        self.assertIsNone(out["ts"])
        self.assertIsNone(out["cpu"]["load5"])

    def test_cold_path_without_a_hub_snapshot(self):
        # hub never started in-process: the route collects fresh (fake
        # mode) and stamps the load guard, like api_state does
        old = app_module.hub._last_snap
        app_module.hub._last_snap = None
        try:
            out = self._get()
        finally:
            app_module.hub._last_snap = old
        self.assertEqual(set(out), KIOSK_KEYS)
        self.assertIsInstance(out["ts"], float)
        self.assertEqual(out["build"], config.BUILD)
        # the fake engine is up and carries a full monitor
        self.assertIs(out["engine"]["up"], True)
        self.assertIsInstance(out["live"], dict)
        self.assertTrue(out["slots"])
        self.assertEqual(out["topology"]["engine_devs"], [0, 1])

    def test_route_is_registered_read_only(self):
        routes = {r.path: r for r in app_module.api.routes
                  if getattr(r, "path", None) == "/api/kiosk/state"}
        self.assertIn("/api/kiosk/state", routes)
        methods = routes["/api/kiosk/state"].methods
        self.assertEqual(methods, {"GET"})


class FakeEndToEndTests(unittest.TestCase):
    """The whole app in fake mode (RIG_WEB_FAKE=1) — the mode the kiosk
    emulator tests against — polled over real HTTP."""

    def test_fake_mode_serves_the_kiosk_shape(self):
        app_proc = AppProcess(fake=True,
                              extra_env={"RIG_WEB_POWER_ENABLED": "1"})
        try:
            app_proc.start()
        except Exception as exc:
            self.fail(f"app failed to start: {exc}")
        try:
            status, body = app_proc.get("/api/kiosk/state")
            self.assertEqual(status, 200, body)
            self.assertEqual(set(body), KIOSK_KEYS)
            self.assertIsInstance(body["ts"], float)
            self.assertTrue(math.isfinite(body["ts"]))
            self.assertIsInstance(body["build"], str)
            self.assertTrue(body["build"])
            self.assertIs(body["power_enabled"], True)
            self.assertIs(body["engine"]["up"], True)
            self.assertNotIn("port", body["engine"])
            # the fake monitor rides through: live/slots/queue/devices
            self.assertIsInstance(body["live"], dict)
            self.assertIn("state", body["live"])
            self.assertNotIn("ts", body["live"])
            self.assertTrue(body["slots"])
            self.assertEqual(set(body["queue"]), QUEUE_KEYS)
            self.assertIsInstance(body["rates"], dict)
            self.assertEqual(body["topology"]["engine_devs"], [0, 1])
            self.assertTrue(body["devices"])
            for device in body["devices"]:
                # the fake collector carries the PCIe link keys; the
                # throughput keys stay on the system gpus block
                self.assertIn("pcie_gen", device)
                for drop in ("pcie_rx_mib_s", "pcie_tx_mib_s",
                             "pcie_counters"):
                    self.assertNotIn(drop, device)
            # the fake recent rows ride whole (the Strata table reads
            # the token/latency columns)
            self.assertTrue(body["recent"])
            self.assertIn("prompt_tokens", body["recent"][0])
            # the system blocks ride through as the collectors shaped them
            self.assertIsInstance(body["mem"], dict)
            self.assertIn("used_gib", body["mem"])
            self.assertIsInstance(body["disk"], dict)
            self.assertIsInstance(body["procs"], dict)
            self.assertIn("total", body["procs"])
            self.assertIsInstance(body["procs"]["top"], list)
            self.assertIsInstance(body["totals"], dict)
            self.assertIsInstance(body["recent"], list)
            self.assertEqual(set(body["comfy"]),
                             {"state", "pct", "node_class", "link"})
        finally:
            app_proc.close()


if __name__ == "__main__":
    unittest.main(verbosity=2)
