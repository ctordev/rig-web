#!/usr/bin/env python3
"""Migrations onto the shared components: atomic_write and TTLCache.

model_settings and lastmodel write through atomic_write (mode rules are
deliberate; a failed write degrades to a pass); vpn's configured()/status()
caches are single-flight TTLCache — a wave of cold-cache callers runs the
sudo probe exactly once.

Stdlib unittest only; no network, no real sudo (subprocess.run mocked).
Thread boundaries are synchronised with Barrier/Event, never sleep races.
"""
import json
import os
import stat
import subprocess
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

from harness import TempStrata  # noqa: E402

import config  # noqa: E402
import lastmodel  # noqa: E402
import model_settings  # noqa: E402
import strata  # noqa: E402
import vpn  # noqa: E402
from collectors._util import TTLCache  # noqa: E402

# Sample plain `wg show wg0` output with one peer and a fresh handshake
# (wireguard-tools format, singular «handshake»).
_PLAIN_UP = """interface: wg0
  public key: srvkey=
  private key: (hidden)
  listening port: 51820

peer: peerkey==
  endpoint: 10.9.0.2:51820
  allowed ips: 10.13.13.2/32
  latest handshake: 5 seconds ago
  transfer: 1.00 MiB received, 2.00 MiB sent
  persistent keepalive: every 25 seconds
"""


class ModelSettingsAtomicWriteTests(unittest.TestCase):
    """The settings writer goes through the shared atomic_write."""

    def setUp(self):
        self._old_dir = config.STRATA_DIR
        self._old_cache = dict(strata._LIST_CACHE)
        self.addCleanup(self._restore)
        self.ts = TempStrata()
        self.addCleanup(self.ts.close)
        self.ts.add_model("alpha", context=1000)
        config.STRATA_DIR = self.ts.root
        strata._LIST_CACHE.update(ts=0.0, data=None)

    def _restore(self):
        config.STRATA_DIR = self._old_dir
        strata._LIST_CACHE.update(**self._old_cache)

    def _body(self):
        return model_settings.ModelSettingsBody(
            context=None, parallel=None, prefill=None, vram_reserve_mib=None,
            gpus=[model_settings.SettingsGpu(index=0, role="main")])

    def test_write_preserves_mode_and_backs_up(self):
        cfg = self.ts.root / "strata-alpha.json"
        old_text = cfg.read_text(encoding="utf-8")
        cfg.chmod(0o640)
        resp = model_settings.write_settings("alpha", self._body())
        self.assertIsInstance(resp, dict, resp)
        self.assertTrue(resp.get("ok"), resp)
        # the explicit stat at the caller keeps the pre-existing mode —
        # not mkstemp's private 0600, and not the umask either
        self.assertEqual(stat.S_IMODE(cfg.stat().st_mode), 0o640)
        # .bak still holds the pre-write text (copy2)
        bak = self.ts.root / "strata-alpha.json.bak"
        self.assertEqual(bak.read_text(encoding="utf-8"), old_text)
        raw = json.loads(cfg.read_text(encoding="utf-8"))
        self.assertEqual(raw["gpu"], [0])
        self.assertEqual(raw["gpu_roles"], {"0": "main"})

    def test_write_goes_through_atomic_write_with_explicit_mode(self):
        cfg = self.ts.root / "strata-alpha.json"
        cfg.chmod(0o600)
        with mock.patch.object(model_settings, "atomic_write",
                               wraps=model_settings.atomic_write) as spy:
            resp = model_settings.write_settings("alpha", self._body())
        self.assertIsInstance(resp, dict, resp)
        spy.assert_called_once()
        args, kwargs = spy.call_args
        self.assertEqual(args[0], cfg)
        self.assertEqual(kwargs.get("mode"), 0o600)
        self.assertIsInstance(args[1], str)
        json.loads(args[1])  # the payload is the whole config text

    def test_replace_failure_is_a_500_without_tmp_leak(self):
        cfg = self.ts.root / "strata-alpha.json"
        old_text = cfg.read_text(encoding="utf-8")
        bak = self.ts.root / "strata-alpha.json.bak"
        with mock.patch.object(os, "replace",
                               mock.Mock(side_effect=OSError(30, "read-only fs"))):
            resp = model_settings.write_settings("alpha", self._body())
        # the OSError wrapper is intact: a failed write is a 500, not a crash
        self.assertEqual(getattr(resp, "status_code", 200), 500, resp)
        self.assertIn("cannot write", resp.body.decode("utf-8"))
        # the config is untouched and the backup holds the pre-write text
        self.assertEqual(cfg.read_text(encoding="utf-8"), old_text)
        self.assertEqual(bak.read_text(encoding="utf-8"), old_text)
        leftovers = [p.name for p in self.ts.root.iterdir()
                     if p.name.endswith(".tmp")]
        self.assertEqual(leftovers, [])


class LastmodelWriteTests(unittest.TestCase):
    """The journal goes through atomic_write with a deliberate mode rule."""

    def setUp(self):
        self._old_dir = config.DATA_DIR
        self.addCleanup(setattr, config, "DATA_DIR", self._old_dir)
        self.tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa9-lm-")
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        config.DATA_DIR = self.root
        self.journal = self.root / "last_model.json"

    def test_fresh_journal_is_0644_not_the_mkstemp_0600(self):
        lastmodel.mark_started("m1")
        self.assertEqual(stat.S_IMODE(self.journal.stat().st_mode), 0o644)
        self.assertEqual(lastmodel.read(), {"model": "m1", "running": True})

    def test_existing_journal_keeps_its_own_mode(self):
        self.journal.write_text("{}")
        self.journal.chmod(0o600)
        lastmodel.mark_stopped("m2")
        # not forced to 0644 and not silently tightened: the existing
        # mode wins
        self.assertEqual(stat.S_IMODE(self.journal.stat().st_mode), 0o600)
        self.assertEqual(lastmodel.read(), {"model": "m2", "running": False})

    def test_missing_data_dir_is_still_created(self):
        config.DATA_DIR = self.root / "nested"
        lastmodel.mark_started("m1")
        self.assertTrue((self.root / "nested" / "last_model.json").is_file())

    def test_failed_write_is_swallowed_and_leaves_no_tmp(self):
        with mock.patch.object(os, "replace",
                               mock.Mock(side_effect=OSError(30, "read-only fs"))):
            lastmodel.mark_started("m1")  # must not raise
        self.assertIsNone(lastmodel.read())
        leftovers = [p.name for p in self.root.iterdir() if ".tmp" in p.name]
        self.assertEqual(leftovers, [])


class VpnCacheTests(unittest.TestCase):
    """configured()/status() caches are single-flight TTLCache."""

    def setUp(self):
        self._old = {name: getattr(config, name)
                     for name in ("VPN_IFACE", "VPN_CONF_DIR")}
        self.addCleanup(self._restore_config)
        self.tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa9-vpn-")
        self.addCleanup(self.tmp.cleanup)
        config.VPN_IFACE = "wg0"
        # an empty conf dir: isfile() cannot short-circuit the probe
        config.VPN_CONF_DIR = self.tmp.name
        self._clear_caches()
        self.addCleanup(self._clear_caches)
        # a stray probe fails loudly instead of reaching a real sudo
        guard = mock.Mock(side_effect=AssertionError("unexpected subprocess call"))
        patcher = mock.patch.object(vpn.subprocess, "run", guard)
        patcher.start()
        self.addCleanup(patcher.stop)

    def _restore_config(self):
        for name, value in self._old.items():
            setattr(config, name, value)

    def _clear_caches(self):
        vpn._CACHE.clear()
        vpn._CONF_CACHE.clear()

    def test_caches_are_ttl_cache_instances(self):
        # single-flight caches, not plain dicts
        self.assertIsInstance(vpn._CACHE, TTLCache)
        self.assertIsInstance(vpn._CONF_CACHE, TTLCache)

    def test_configured_single_flight_one_probe_per_wave(self):
        workers = 8
        calls: list = []
        calls_lock = threading.Lock()
        in_factory = threading.Event()
        hold = threading.Event()

        def fake_run(cmd, **kwargs):
            with calls_lock:
                calls.append(list(cmd))
            in_factory.set()
            # hold the flight open: no worker may finish before the test says so
            self.assertTrue(hold.wait(timeout=10))
            return subprocess.CompletedProcess(cmd, 0, "", "")

        results: list = []
        errors: list = []
        barrier = threading.Barrier(workers)

        def worker():
            try:
                barrier.wait(timeout=10)
                results.append(vpn.configured())
            except BaseException as exc:  # noqa: BLE001 - surface it in the test
                errors.append(exc)

        threads = [threading.Thread(target=worker) for _ in range(workers)]
        with mock.patch.object(vpn.subprocess, "run", fake_run):
            for t in threads:
                t.start()
            self.assertTrue(in_factory.wait(timeout=10), "the probe never started")
            # cold cache + a held flight: every worker must still be waiting,
            # none may have computed or returned
            for t in threads:
                self.assertTrue(t.is_alive(), "a worker finished during the flight")
            hold.set()
            for t in threads:
                t.join(timeout=10)
        self.assertEqual(errors, [])
        self.assertEqual(len(results), workers)
        self.assertTrue(all(results), results)
        # exactly one sudo probe for the whole wave
        self.assertEqual(len(calls), 1, calls)
        self.assertEqual(calls[0][:4], ["sudo", "-n", "test", "-f"])

    def test_status_single_flight_one_build_per_wave(self):
        workers = 6
        plain_calls: list = []
        plain_lock = threading.Lock()
        in_factory = threading.Event()
        hold = threading.Event()

        def fake_run(cmd, **kwargs):
            if "latest-handshakes" in cmd:
                return subprocess.CompletedProcess(
                    cmd, 0, f"peerkey==\t{int(time.time())}\n", "")
            with plain_lock:
                plain_calls.append(list(cmd))
            in_factory.set()
            self.assertTrue(hold.wait(timeout=10))
            return subprocess.CompletedProcess(cmd, 0, _PLAIN_UP, "")

        results: list = []
        errors: list = []
        barrier = threading.Barrier(workers)

        def worker():
            try:
                barrier.wait(timeout=10)
                results.append(vpn.status())
            except BaseException as exc:  # noqa: BLE001 - surface it in the test
                errors.append(exc)

        threads = [threading.Thread(target=worker) for _ in range(workers)]
        with mock.patch.object(vpn, "configured", lambda: True), \
                mock.patch.object(vpn.subprocess, "run", fake_run):
            for t in threads:
                t.start()
            self.assertTrue(in_factory.wait(timeout=10), "the build never started")
            for t in threads:
                self.assertTrue(t.is_alive(), "a worker finished during the flight")
            hold.set()
            for t in threads:
                t.join(timeout=10)
        self.assertEqual(errors, [])
        self.assertEqual(len(results), workers)
        for st in results:
            self.assertTrue(st["up"], st)
            self.assertEqual(st["iface"], "wg0")
        # the whole build (wg show + dump) ran once for the wave
        self.assertEqual(len(plain_calls), 1, plain_calls)

    def test_status_shape_and_copy_semantics(self):
        epoch = int(time.time()) - 83

        def fake_run(cmd, **kwargs):
            if "latest-handshakes" in cmd:
                return subprocess.CompletedProcess(
                    cmd, 0, f"peerkey==\t{epoch}\n", "")
            return subprocess.CompletedProcess(cmd, 0, _PLAIN_UP, "")

        with mock.patch.object(vpn, "configured", lambda: True), \
                mock.patch.object(vpn.subprocess, "run", fake_run):
            st = vpn.status()
        self.assertEqual(
            set(st),
            {"configured", "iface", "up", "handshake_age_s",
             "rx_mib", "tx_mib", "endpoint"})
        self.assertTrue(st["configured"])
        self.assertEqual(st["iface"], "wg0")
        self.assertTrue(st["up"])
        self.assertAlmostEqual(st["handshake_age_s"], 83.0, delta=2)
        self.assertEqual(st["rx_mib"], 1.0)
        self.assertEqual(st["tx_mib"], 2.0)
        self.assertEqual(st["endpoint"], "10.9.0.2:51820")
        # callers keep getting their own copy: poisoning one result must
        # not poison the cache
        st["up"] = False
        st2 = vpn.status()
        self.assertTrue(st2["up"])

    def test_configured_isfile_then_cached_probe(self):
        conf = Path(self.tmp.name) / "wg0.conf"
        conf.write_text("")
        # the file is visible without sudo: no probe at all (the setUp
        # guard would fail the test on any subprocess call)
        self.assertIsInstance(vpn.configured(), bool)
        self.assertTrue(vpn.configured())
        conf.unlink()
        # the dir hides the file from the backend user: the sudo probe
        # decides, and its answer is cached for the ttl
        probe = mock.Mock(return_value=subprocess.CompletedProcess(None, 0, "", ""))
        with mock.patch.object(vpn.subprocess, "run", probe):
            self.assertTrue(vpn.configured())
            self.assertTrue(vpn.configured())
        self.assertEqual(probe.call_count, 1)
        # a negative answer is cached too
        vpn._CONF_CACHE.clear()
        probe = mock.Mock(return_value=subprocess.CompletedProcess(None, 1, "", ""))
        with mock.patch.object(vpn.subprocess, "run", probe):
            self.assertFalse(vpn.configured())
            self.assertFalse(vpn.configured())
        self.assertEqual(probe.call_count, 1)
        # a spawn failure degrades to False like any other failure
        vpn._CONF_CACHE.clear()
        with mock.patch.object(vpn.subprocess, "run",
                               mock.Mock(side_effect=OSError("no sudo"))):
            self.assertFalse(vpn.configured())

    def test_ttl_expiry_reprobes_without_sleep(self):
        # ttl 0: the entry expires at once — the knob is read per call, so
        # the patch takes effect without touching the cache internals
        with mock.patch.object(vpn, "_CONF_TTL_SEC", 0.0):
            probe = mock.Mock(
                return_value=subprocess.CompletedProcess(None, 0, "", ""))
            with mock.patch.object(vpn.subprocess, "run", probe):
                self.assertTrue(vpn.configured())
                self.assertTrue(vpn.configured())
            self.assertEqual(probe.call_count, 2)

        plain_calls: list = []

        def fake_run(cmd, **kwargs):
            if "latest-handshakes" in cmd:
                return subprocess.CompletedProcess(cmd, 0, "peerkey==\t0\n", "")
            plain_calls.append(list(cmd))
            return subprocess.CompletedProcess(cmd, 0, _PLAIN_UP, "")

        with mock.patch.object(vpn, "configured", lambda: True), \
                mock.patch.object(vpn, "_TTL_SEC", 0.0), \
                mock.patch.object(vpn.subprocess, "run", fake_run):
            first = vpn.status()
            second = vpn.status()
        self.assertTrue(first["up"])
        self.assertTrue(second["up"])
        # both calls rebuilt: an expired entry is never served
        self.assertEqual(len(plain_calls), 2, plain_calls)

    def test_toggle_does_not_keep_a_stale_in_flight_build(self):
        # A status build that started before a toggle must not be able to
        # land its pre-toggle value after the toggle's invalidation:
        # TTLCache.invalidate drops the key's lock, so a get_or_set build
        # in flight would write its stale value right after the invalidation
        # and the next poll would serve it for a whole TTL.
        state = {"up": False}
        plain_shows: list = []
        build_started = threading.Event()
        release_build = threading.Event()
        results: list = []

        def fake_run(cmd, **kwargs):
            if cmd[:3] == ["sudo", "-n", "wg-quick"]:
                state["up"] = cmd[3] == "up"
                return subprocess.CompletedProcess(cmd, 0, "", "")
            if cmd[:4] == ["sudo", "-n", "wg", "show"]:
                if "latest-handshakes" in cmd:
                    return subprocess.CompletedProcess(
                        cmd, 0, f"peerkey==\t{int(time.time())}\n", "")
                plain_shows.append(list(cmd))
                if len(plain_shows) == 1:
                    # the pre-toggle build: hold it open, then always answer
                    # "down" no matter what happened while it was held
                    build_started.set()
                    self.assertTrue(release_build.wait(timeout=10))
                    return subprocess.CompletedProcess(
                        cmd, 1, "", "Interface wg0 is not running")
                if not state["up"]:
                    return subprocess.CompletedProcess(
                        cmd, 1, "", "Interface wg0 is not running")
                return subprocess.CompletedProcess(cmd, 0, _PLAIN_UP, "")
            raise AssertionError(f"unexpected subprocess call: {cmd}")

        def build():
            results.append(("build", vpn.status()))

        def toggle():
            results.append(("toggle", vpn.set_up(True)))

        with mock.patch.object(vpn, "configured", lambda: True), \
                mock.patch.object(vpn.subprocess, "run", fake_run):
            builder = threading.Thread(target=build)
            builder.start()
            self.assertTrue(build_started.wait(timeout=10),
                            "the status build never started")
            toggler = threading.Thread(target=toggle)
            toggler.start()
            # the toggle's invalidation must wait for the in-flight build
            # instead of landing beside it (a moment is enough for set_up to
            # reach wg-quick and the invalidation with fakes this fast)
            time.sleep(0.3)
            self.assertTrue(toggler.is_alive(),
                            "set_up raced past the in-flight build")
            release_build.set()
            builder.join(timeout=10)
            toggler.join(timeout=10)
            self.assertFalse(builder.is_alive())
            self.assertFalse(toggler.is_alive())
            by_kind = dict(results)
            # the toggle's own answer reflects the new state...
            self.assertTrue(by_kind["toggle"]["up"], by_kind)
            # ...and the stale pre-toggle build did not survive the
            # invalidation: the cache (and every later poll) sees up
            self.assertTrue(vpn.status()["up"])
            cached = vpn._CACHE.get(vpn._STATUS_KEY)
            self.assertIsNotNone(cached)
            self.assertTrue(cached["up"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
