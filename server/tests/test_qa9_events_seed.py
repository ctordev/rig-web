"""Regression tests for the SSE hub's seed payload and device projection."""
import time
import unittest
from unittest.mock import patch

import _bootstrap

_bootstrap.ensure_test_env()

import events  # noqa: E402
import strata_ctl  # noqa: E402


class _OneShotStop:
    """Stop event that ends _run_models after its first poll."""

    def __init__(self):
        self.done = False

    def is_set(self):
        return self.done

    def wait(self, _timeout):
        self.done = True
        return True


class ModelsSeedTests(unittest.TestCase):
    def test_speeds_only_change_updates_seed_without_broadcast(self):
        hub = events.Hub()
        first = {"current": "m", "items": [{"id": "m"}],
                 "speeds": [{"model": "m", "tps": 1.0}]}
        second = {"current": "m", "items": [{"id": "m"}],
                  "speeds": [{"model": "m", "tps": 2.0}]}
        hub._last_models = {k: v for k, v in first.items() if k != "speeds"}
        hub._last_models_payload = first
        sent = []
        with patch.object(events, "models_payload", return_value=second), \
             patch.object(hub, "_broadcast", side_effect=lambda e, d: sent.append((e, d))):
            hub._run_models(_OneShotStop())
        self.assertEqual(hub._last_models_payload, second)
        self.assertEqual(sent, [])

    def test_list_change_still_broadcasts_fresh_payload(self):
        hub = events.Hub()
        payload = {"current": "m", "items": [{"id": "m"}],
                   "speeds": [{"model": "m", "tps": 3.0}]}
        sent = []
        with patch.object(events, "models_payload", return_value=payload), \
             patch.object(hub, "_broadcast", side_effect=lambda e, d: sent.append((e, d))):
            hub._run_models(_OneShotStop())
        self.assertEqual(sent, [("models", payload)])


class CompactEngineDevicesTests(unittest.TestCase):
    def test_carried_engine_devs_win_over_topology(self):
        snap = {
            "ts": 1.0,
            "strata": {
                "engine": {"up": True},
                "monitor": {
                    "engine_devs": [2, 3],
                    "topology": {"selected_devices": [0, 1]},
                    "work": {},
                    "rates": {},
                },
            },
        }
        point = events._compact(snap)
        self.assertEqual(point["strata"]["monitor"]["engine_devs"], [2, 3])

    def test_topology_fallback_still_works(self):
        snap = {
            "ts": 1.0,
            "strata": {
                "engine": {"up": True},
                "monitor": {
                    "topology": {"selected_devices": [1]},
                    "work": {},
                    "rates": {},
                },
            },
        }
        point = events._compact(snap)
        self.assertEqual(point["strata"]["monitor"]["engine_devs"], [1])


class LoadingStateTests(unittest.TestCase):
    def test_guard_exposes_its_ttl(self):
        with patch.dict(strata_ctl._starting,
                        {"m": time.monotonic()}, clear=True):
            state = strata_ctl.loading_state()
        self.assertIsNotNone(state)
        self.assertEqual(state["model_id"], "m")
        self.assertEqual(state["ttl_sec"], strata_ctl._STARTING_TTL_SEC)


if __name__ == "__main__":
    unittest.main()
