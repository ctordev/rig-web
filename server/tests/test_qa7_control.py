#!/usr/bin/env python3
"""Control plane: term.close_all, vpn, strata guards, engine_stream pump.

close_all() tears the session registry down at server shutdown; vpn parses
handshakes, takes the lock for the whole toggle operation and validates the
interface name; strata expires the _starting/_stopping guards through one
parameterized helper and reaps the starter's Popen; the engine_stream pump
drains the per-tick growth up to TICK_MAX_BYTES.

stdlib unittest only; no network, no real wg, no real starters:
subprocess.run is mocked, the children are trivial marker processes.
"""
import json
import os
import signal
import subprocess
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

from harness import TempStrata, wait_for  # noqa: E402

import config  # noqa: E402
import engine_stream  # noqa: E402
import model_settings  # noqa: E402
import starter_args  # noqa: E402
import strata  # noqa: E402
import term  # noqa: E402
import vpn  # noqa: E402

# Sample plain output of `wg show wg0` with the interface up, one peer and
# a fresh handshake (wireguard-tools format, singular unit "handshake").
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


class HandshakeParsingTests(unittest.TestCase):
    """Parsing of the dump output and the plain «N unit(s) ago» durations."""

    def test_parse_handshake_age_plain_durations(self):
        cases = {
            "5 seconds ago": 5.0,
            "1 second ago": 1.0,
            "12 minutes ago": 720.0,
            "1 minute, 23 seconds ago": 83.0,
            "3 minutes, 5 seconds ago": 185.0,
            "2 hours, 3 minutes ago": 7380.0,
            "1 day, 2 hours, 3 minutes, 4 seconds ago": 93784.0,
            # a trailing dot — we do not depend on it
            "1 minute, 23 seconds ago.": 83.0,
        }
        for text, expected in cases.items():
            with self.subTest(text=text):
                self.assertEqual(vpn._parse_handshake_age(text), expected)

    def test_parse_handshake_age_never_and_garbage(self):
        for text in ("Never", "never", "", "   ", "garbage without units", "42"):
            with self.subTest(text=text):
                self.assertIsNone(vpn._parse_handshake_age(text))

    def test_parse_handshakes_dump(self):
        text = ("abc123==\t1700000000\n"
                "def456==\t0\n"          # 0 = never
                "line without an epoch\n"  # broken — skipped
                "\n")
        self.assertEqual(vpn._parse_handshakes_dump(text),
                         {"abc123==": 1700000000, "def456==": 0})

    def test_parse_handshakes_dump_empty(self):
        self.assertEqual(vpn._parse_handshakes_dump(""), {})

    def test_parse_handshakes_dump_format_mismatch(self):
        # output with text and zero parsed lines: the format is wrong, not
        # "no peers" — None sends status() to the plain fallback
        self.assertIsNone(
            vpn._parse_handshakes_dump("peerkey== not-an-epoch\n"))
        self.assertIsNone(vpn._parse_handshakes_dump("garbage\nmore garbage\n"))
        # empty/whitespace output (the peer is absent entirely) is still {}
        self.assertEqual(vpn._parse_handshakes_dump("   \n"), {})


class StatusHandshakeTests(unittest.TestCase):
    """status() takes the age from the dump mode; plain is the fallback."""

    def setUp(self):
        vpn._CACHE.update(ts=0.0, data=None)
        vpn._CONF_CACHE.update(ts=0.0, val=None)
        patcher = mock.patch.object(vpn, "configured", lambda: True)
        patcher.start()
        self.addCleanup(patcher.stop)
        self.addCleanup(vpn._CACHE.update, ts=0.0, data=None)
        self.addCleanup(vpn._CONF_CACHE.update, ts=0.0, val=None)

    def _status(self, plain_out: str, dump_out: str, dump_rc: int = 0) -> dict:
        def fake_run(cmd, **kwargs):
            if cmd[:4] == ["sudo", "-n", "wg", "show"]:
                if "latest-handshakes" in cmd:
                    return subprocess.CompletedProcess(cmd, dump_rc, dump_out, "")
                return subprocess.CompletedProcess(cmd, 0, plain_out, "")
            raise AssertionError(f"unexpected subprocess call: {cmd}")

        with mock.patch.object(vpn.subprocess, "run", fake_run):
            return vpn.status()

    def test_dump_is_primary_path(self):
        # plain says «Never», dump gives the real epoch — dump must win
        epoch = int(time.time()) - 83
        st = self._status(_PLAIN_UP.replace("5 seconds ago", "Never"),
                          f"peerkey==\t{epoch}\n")
        self.assertTrue(st["up"])
        self.assertAlmostEqual(st["handshake_age_s"], 83.0, delta=2)

    def test_plain_fallback_when_dump_unavailable(self):
        # the dump failed (iface down / old wg): the age comes from the
        # plain duration
        st = self._status(_PLAIN_UP, "", dump_rc=1)
        self.assertTrue(st["up"])
        self.assertAlmostEqual(st["handshake_age_s"], 5.0, delta=1)

    def test_never_everywhere_is_none(self):
        st = self._status(_PLAIN_UP.replace("5 seconds ago", "Never"),
                          "peerkey==\t0\n")
        self.assertTrue(st["up"])
        self.assertIsNone(st["handshake_age_s"])

    def test_format_mismatch_falls_back_to_plain(self):
        # the dump returned text but nothing parses (the format changed) —
        # the age must come from the plain path, not get stuck at None
        st = self._status(_PLAIN_UP, "peerkey== not-so-epoch\n")
        self.assertTrue(st["up"])
        self.assertAlmostEqual(st["handshake_age_s"], 5.0, delta=1)


class _FakeWg:
    """Stateful mock wg/wg-quick: the show output follows the iface state."""

    def __init__(self):
        self.lock = threading.Lock()
        self.up = False
        self.wgquick_calls: list[str] = []
        self.delay = 0.2  # widens the race window for code without a local toggle

    def __call__(self, cmd, **kwargs):
        with self.lock:
            if cmd[:3] == ["sudo", "-n", "wg-quick"]:
                action = cmd[3]
                self.wgquick_calls.append(action)
                time.sleep(self.delay)
                self.up = (action == "up")
                return subprocess.CompletedProcess(cmd, 0, "", "")
            if cmd[:4] == ["sudo", "-n", "wg", "show"]:
                if not self.up:
                    return subprocess.CompletedProcess(
                        cmd, 1, "", "Interface wg0 is not running")
                if "latest-handshakes" in cmd:
                    return subprocess.CompletedProcess(
                        cmd, 0, f"peerkey==\t{int(time.time())}\n", "")
                return subprocess.CompletedProcess(cmd, 0, _PLAIN_UP, "")
        raise AssertionError(f"unexpected subprocess call: {cmd}")


class SetUpToggleTests(unittest.TestCase):
    """The whole toggle operation runs under _ACTION_LOCK; idempotency holds."""

    def setUp(self):
        vpn._CACHE.update(ts=0.0, data=None)
        vpn._CONF_CACHE.update(ts=0.0, val=None)
        self.wg = _FakeWg()
        patchers = [
            mock.patch.object(vpn, "configured", lambda: True),
            mock.patch.object(vpn.subprocess, "run", self.wg),
        ]
        for patcher in patchers:
            patcher.start()
            self.addCleanup(patcher.stop)
        self.addCleanup(vpn._CACHE.update, ts=0.0, data=None)
        self.addCleanup(vpn._CONF_CACHE.update, ts=0.0, val=None)

    def test_parallel_toggle_runs_wgquick_once(self):
        barrier = threading.Barrier(2)
        results: list[dict] = []
        errors: list[BaseException] = []

        def worker():
            try:
                barrier.wait(timeout=5)
                results.append(vpn.set_up(True))
            except BaseException as exc:  # noqa: BLE001 - deliver it to the test
                errors.append(exc)

        threads = [threading.Thread(target=worker) for _ in range(2)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=20)
        self.assertEqual(errors, [], f"set_up raised: {errors}")
        self.assertEqual(len(results), 2)
        # the second toggle is idempotent: wg-quick was called exactly once
        self.assertEqual(self.wg.wgquick_calls, ["up"])
        for st in results:
            self.assertTrue(st["up"], st)

    def test_sequential_idempotency_preserved(self):
        first = vpn.set_up(True)
        self.assertTrue(first["up"])
        second = vpn.set_up(True)  # up over up: wg-quick is not started
        self.assertTrue(second["up"])
        self.assertEqual(self.wg.wgquick_calls, ["up"])
        third = vpn.set_up(False)
        self.assertFalse(third["up"])
        self.assertEqual(self.wg.wgquick_calls, ["up", "down"])
        fourth = vpn.set_up(False)  # down over down
        self.assertFalse(fourth["up"])
        self.assertEqual(self.wg.wgquick_calls, ["up", "down"])


class ProbeFailureTests(unittest.TestCase):
    """A down interface and a failed probe are different states."""

    def setUp(self):
        vpn._CACHE.update(ts=0.0, data=None)
        vpn._CONF_CACHE.update(ts=0.0, val=None)
        self.addCleanup(vpn._CACHE.update, ts=0.0, data=None)
        self.addCleanup(vpn._CONF_CACHE.update, ts=0.0, val=None)

    def test_show_returns_none_for_down_and_raises_for_probe_failure(self):
        down = subprocess.CompletedProcess(
            ["sudo", "-n", "wg", "show", "wg0"], 1, "",
            "Interface wg0 is not running")
        with mock.patch.object(vpn.subprocess, "run", lambda *a, **k: down):
            self.assertIsNone(vpn._show())
        failed = subprocess.CompletedProcess(
            ["sudo", "-n", "wg", "show", "wg0"], 1, "",
            "sudo: a password is required")
        with mock.patch.object(vpn.subprocess, "run", lambda *a, **k: failed):
            with self.assertRaises(vpn.VpnProbeError):
                vpn._show()
        with mock.patch.object(
                vpn.subprocess, "run",
                mock.Mock(side_effect=subprocess.TimeoutExpired("wg", 5))):
            with self.assertRaises(vpn.VpnProbeError):
                vpn._show()

    def test_status_still_degrades_to_down_on_probe_failure(self):
        failed = subprocess.CompletedProcess(
            ["sudo", "-n", "wg", "show", "wg0"], 1, "",
            "sudo: a password is required")
        with mock.patch.object(vpn, "configured", lambda: True), \
                mock.patch.object(vpn.subprocess, "run",
                                  lambda *a, **k: failed):
            st = vpn.status()
        self.assertFalse(st["up"])
        self.assertTrue(st["configured"])

    def test_down_toggle_does_not_succeed_when_state_is_unknown(self):
        calls = []

        def fake_run(cmd, **kwargs):
            if cmd[:4] == ["sudo", "-n", "wg", "show"]:
                return subprocess.CompletedProcess(
                    cmd, 1, "", "sudo: a password is required")
            calls.append(cmd)
            return subprocess.CompletedProcess(cmd, 0, "", "")

        with mock.patch.object(vpn, "configured", lambda: True), \
                mock.patch.object(vpn.subprocess, "run", fake_run):
            with self.assertRaises(vpn.VpnProbeError):
                vpn.set_up(False)
        self.assertEqual(calls, [], "wg-quick ran for an unknown state")


class IfaceValidationTests(unittest.TestCase):

    def setUp(self):
        self._old = config.VPN_IFACE
        self.addCleanup(setattr, config, "VPN_IFACE", self._old)

    def test_bad_names_rejected_with_clear_error(self):
        forbidden = mock.Mock(side_effect=AssertionError("subprocess was called"))
        for bad in ("-x", "--help", "", "a b", "wg0;rm", "wg\n0"):
            config.VPN_IFACE = bad
            with self.subTest(iface=bad):
                with mock.patch.object(vpn.subprocess, "run", forbidden):
                    with self.assertRaises(RuntimeError) as ctx:
                        vpn.set_up(True)
                # canonical English prefix of the vpn.py validation error
                self.assertIn("invalid VPN interface name",
                              str(ctx.exception))

    def test_good_names_accepted(self):
        for good in ("wg0", "wg_1", "a.b-c", "tun6"):
            config.VPN_IFACE = good
            self.assertEqual(vpn._checked_iface(), good)

    def test_show_and_dump_degrade_to_none_on_bad_name(self):
        # status() must never 500: an invalid name = "not configured"
        config.VPN_IFACE = "-x"
        calls: list = []

        def spy(cmd, **kwargs):
            calls.append(cmd)
            return subprocess.CompletedProcess(cmd, 0, "", "")

        with mock.patch.object(vpn.subprocess, "run", spy):
            self.assertIsNone(vpn._show())
            self.assertIsNone(vpn._latest_handshakes_dump())
        self.assertEqual(calls, [])


class _NoopLoop:
    """Event loop stand-in: create_session only stores the loop, it never
    calls it (in a synchronous test _shell_gone/_close_clients are not
    needed)."""

    def call_soon_threadsafe(self, fn, *args):
        pass


class CloseAllTests(unittest.TestCase):
    """close_all() — teardown of the session registry at server shutdown."""

    class _FakeSession:
        def __init__(self, sid: int, fail: bool = False):
            self.sid = sid
            self.fail = fail
            self.close_calls = 0
            self.sweep_calls = 0
            self.exit_texts: list = []

        def close(self, exit_text=None):
            self.close_calls += 1
            self.exit_texts.append(exit_text)
            if self.fail:
                raise RuntimeError("boom")
            with term._session_lock:
                term._SESSIONS.pop(self.sid, None)

        def _sweep_session_jobs(self):
            self.sweep_calls += 1

    def setUp(self):
        self._saved = dict(term._SESSIONS)
        term._SESSIONS.clear()
        self.addCleanup(self._restore)

    def _restore(self):
        term._SESSIONS.clear()
        term._SESSIONS.update(self._saved)

    def test_empty_registry_is_safe(self):
        term.close_all()  # does not raise

    def test_closes_every_session_with_sweep(self):
        a = self._FakeSession(1)
        b = self._FakeSession(2)
        term._SESSIONS[1] = a
        term._SESSIONS[2] = b
        term.close_all()
        self.assertEqual((a.close_calls, b.close_calls), (1, 1))
        self.assertEqual((a.sweep_calls, b.sweep_calls), (1, 1))
        self.assertEqual(term._SESSIONS, {})
        # clients get the exit frame (same as kill_session does)
        self.assertEqual(json.loads(a.exit_texts[0]), {"type": "exit"})

    def test_idempotent(self):
        a = self._FakeSession(1)
        term._SESSIONS[1] = a
        term.close_all()
        term.close_all()  # the registry is already empty: a no-op
        self.assertEqual(a.close_calls, 1)
        self.assertEqual(a.sweep_calls, 1)

    def test_single_failure_does_not_break_the_rest(self):
        bad = self._FakeSession(1, fail=True)
        good = self._FakeSession(2)
        term._SESSIONS[1] = bad
        term._SESSIONS[2] = good
        term.close_all()  # must not raise
        self.assertEqual(good.close_calls, 1)
        self.assertEqual(good.sweep_calls, 1)
        self.assertEqual(bad.sweep_calls, 0)  # close() raised — sweep skipped
        # the failed session stays in the registry: the next call retries it
        term.close_all()
        self.assertEqual(bad.close_calls, 2)

    def test_close_all_removes_an_already_closed_session(self):
        # Race: a session whose shell died instantly closed BEFORE
        # registration, and the dead entry stayed in the registry.
        # close_all() must remove it: close() on an already-closed session
        # no longer exits without unregistering.
        with mock.patch.dict(os.environ, {"SHELL": "/bin/sh"}):
            sid = term.create_session(_NoopLoop())
        session = term._SESSIONS[sid]
        session.close()
        self.assertNotIn(sid, term._SESSIONS)
        term._SESSIONS[sid] = session  # a stale entry
        term.close_all()
        self.assertEqual(term._SESSIONS, {})


class GuardExpiryTests(unittest.TestCase):
    """_starting/_stopping expiry through one parameterized helper."""

    def setUp(self):
        self._clear()
        self.addCleanup(self._clear)

    def _clear(self):
        with strata._ctl_lock:
            strata._starting.clear()
            strata._stopping.clear()
            strata._start_procs.clear()

    def test_expire_starting_drops_only_stale(self):
        now = time.monotonic()
        with strata._ctl_lock:
            strata._starting["stale"] = now - strata._STARTING_TTL_SEC - 1
            strata._starting["fresh"] = now
            strata._expire_starting()
            self.assertEqual(list(strata._starting), ["fresh"])

    def test_expire_stopping_drops_only_stale(self):
        now = time.monotonic()
        with strata._ctl_lock:
            strata._stopping["stale"] = now - strata._STOPPING_TTL_SEC - 1
            strata._stopping["fresh"] = now
            strata._expire_stopping()
            self.assertEqual(list(strata._stopping), ["fresh"])

    def test_expire_on_empty_is_safe(self):
        with strata._ctl_lock:
            strata._expire_starting()
            strata._expire_stopping()

    def test_clear_starting_one_and_all(self):
        with strata._ctl_lock:
            strata._starting["a"] = time.monotonic()
            strata._starting["b"] = time.monotonic()
            strata._clear_starting_locked("a")
            self.assertEqual(list(strata._starting), ["b"])
        strata._clear_starting()  # takes the lock itself
        self.assertEqual(strata._starting, {})


class StartProcReapTests(unittest.TestCase):
    """_watch_start reaps the starter's Popen (no zombie may linger)."""

    def setUp(self):
        with strata._ctl_lock:
            strata._starting.clear()
            strata._stopping.clear()
            strata._start_procs.clear()
        self.addCleanup(self._clear)

    def _clear(self):
        with strata._ctl_lock:
            strata._starting.clear()
            strata._stopping.clear()
            strata._start_procs.clear()

    def test_watch_start_reaps_finished_starter(self):
        proc = subprocess.Popen(["/bin/true"])
        self.addCleanup(proc.wait)  # backup: do not leave a zombie for the test
        eng = {"known": True, "up": True, "model_id": "m", "reason": "ok"}
        with strata._ctl_lock:
            strata._starting["m"] = time.monotonic()
            strata._start_procs["m"] = proc
        with mock.patch.object(strata, "_engine_state_fresh",
                               lambda: dict(eng)):
            t = threading.Thread(target=strata._watch_start,
                                 args=("m", "m", None, proc))
            t.start()
            self.assertTrue(wait_for(lambda: not t.is_alive(), timeout=15),
                            "the watcher never finished")
        self.assertFalse(os.path.exists(f"/proc/{proc.pid}"),
                         "the starter zombie was not reaped by the watcher")
        self.assertNotIn("m", strata._start_procs)
        self.assertNotIn("m", strata._starting)

    def test_reap_helper_tolerates_none_and_live_proc(self):
        strata._reap_start_proc(None)  # does not raise
        proc = subprocess.Popen(["/bin/sleep", "5"])
        try:
            started = time.monotonic()
            strata._reap_start_proc(proc)  # WNOHANG: returns at once, leaves the live one alone
            self.assertLess(time.monotonic() - started, 1.0)
            self.assertIsNone(proc.poll())  # still alive
        finally:
            proc.kill()
            proc.wait(timeout=5)


class PumpDrainTests(unittest.TestCase):
    """The pump drains the per-tick growth up to TICK_MAX_BYTES."""

    def test_drain_reads_whole_growth_under_cap(self):
        with tempfile.TemporaryDirectory(prefix="rig-web-qa-drain-") as td:
            path = Path(td) / "engine.log"
            payload = b"x" * 2_500_000  # > 6 old per-tick portions (400 KiB)
            path.write_bytes(payload)
            tailer = engine_stream._Tailer(path)
            with tailer._lock:
                data = tailer._drain_new_locked()
            self.assertEqual(data, payload)

    def test_drain_stops_at_tick_cap(self):
        with tempfile.TemporaryDirectory(prefix="rig-web-qa-drain-") as td:
            path = Path(td) / "engine.log"
            size = 6 * 1024 * 1024
            path.write_bytes(b"y" * size)
            tailer = engine_stream._Tailer(path)
            with tailer._lock:
                data = tailer._drain_new_locked()
                pos = tailer._pos
            self.assertGreaterEqual(len(data), engine_stream.TICK_MAX_BYTES)
            self.assertLess(len(data), size)  # the cap kicked in: not everything was read
            self.assertEqual(pos, len(data))

    def test_drain_idle_returns_none(self):
        with tempfile.TemporaryDirectory(prefix="rig-web-qa-drain-") as td:
            path = Path(td) / "engine.log"
            path.write_bytes(b"")
            tailer = engine_stream._Tailer(path)
            with tailer._lock:
                self.assertIsNone(tailer._drain_new_locked())


class LoadingStateTests(unittest.TestCase):
    """strata.engine.loading: the loading state for the UI. After
    "cancel" (which clears only the local timeout expectation) the loading
    row and its "Stop" are drawn from here — including from another tab."""

    def setUp(self):
        with strata._ctl_lock:
            strata._starting.clear()
        self.addCleanup(self._clear)

    def _clear(self):
        with strata._ctl_lock:
            strata._starting.clear()

    def test_no_guard_is_none(self):
        self.assertIsNone(strata.loading_state())

    def test_guard_set_reports_id_and_wall_clock(self):
        with strata._ctl_lock:
            strata._starting["m1"] = time.monotonic()
        state = strata.loading_state()
        self.assertIsNotNone(state)
        self.assertEqual(state["model_id"], "m1")
        # since is a wall-clock epoch, not monotonic: the client needs to date it
        self.assertAlmostEqual(state["since"], time.time(), delta=5.0)

    def test_expired_guard_is_dropped_and_not_reported(self):
        with strata._ctl_lock:
            strata._starting["m1"] = (
                time.monotonic() - strata._STARTING_TTL_SEC - 1)
        self.assertIsNone(strata.loading_state())
        with strata._ctl_lock:
            self.assertNotIn("m1", strata._starting)


class ConfigRegexTests(unittest.TestCase):
    """The --config regex: flag boundary, quotes, spaces in the path."""

    def _path(self, text):
        m = (strata._CONFIG_RE_QUOTED.search(text)
             or strata._CONFIG_RE.search(text))
        self.assertIsNotNone(m, f"no match in: {text}")
        return m.group(1)

    def test_plain_and_equals_forms(self):
        self.assertEqual(self._path("exec x --config /opt/strata-m.json"),
                         "/opt/strata-m.json")
        self.assertEqual(self._path("exec x --config=/opt/strata-m.json"),
                         "/opt/strata-m.json")

    def test_quoted_flag_and_value(self):
        # the setup-generator form: every exec argument in its own quotes
        self.assertEqual(
            self._path('exec x "--engine" "strata" '
                       '"--config" "$D/strata-m.json" "--port" "8080"'),
            "$D/strata-m.json")
        self.assertEqual(self._path('exec x --config "$D/strata-m.json"'),
                         "$D/strata-m.json")
        self.assertEqual(
            self._path("exec x --config '/opt/strata-m.json'"),
            "/opt/strata-m.json")

    def test_quoted_path_with_spaces(self):
        # the bare regex does not match this path at all (the space breaks
        # the token) — the quoted alternative must win
        self.assertEqual(
            self._path('exec x --config "/opt/my dir/strata-m.json"'),
            "/opt/my dir/strata-m.json")

    def test_flag_boundary_blocks_lookalikes(self):
        for text in ("--configuration=/opt/strata-x.json",
                     "--config-foo /opt/strata-x.json",
                     "my--config /opt/strata-x.json"):
            with self.subTest(text=text):
                self.assertIsNone(
                    strata._CONFIG_RE_QUOTED.search(text)
                    or strata._CONFIG_RE.search(text))


class ConfCacheStampTests(unittest.TestCase):
    """The configured() cache stamp is set AFTER the sudo probe."""

    def setUp(self):
        vpn._CONF_CACHE.update(ts=0.0, val=None)
        self.addCleanup(vpn._CONF_CACHE.update, ts=0.0, val=None)
        self.calls = 0

        def slow_run(cmd, **kwargs):
            self.calls += 1
            time.sleep(0.4)  # longer than the TTL
            return subprocess.CompletedProcess(cmd, 0, "", "")

        patchers = [
            mock.patch.object(vpn.os.path, "isfile", lambda p: False),
            mock.patch.object(vpn.subprocess, "run", slow_run),
            mock.patch.object(vpn, "_CONF_TTL_SEC", 0.2),
        ]
        for p in patchers:
            p.start()
            self.addCleanup(p.stop)

    def test_stamp_is_fresh_after_a_slow_probe(self):
        self.assertTrue(vpn.configured())
        self.assertEqual(self.calls, 1)
        # the probe took 0.4 s, the TTL is 0.2 s: a stamp taken BEFORE the
        # call would already be stale
        self.assertLess(time.monotonic() - vpn._CONF_CACHE["ts"], 0.2)
        # the next call is served from the fresh cache, without sudo
        self.assertTrue(vpn.configured())
        self.assertEqual(self.calls, 1)


class NegativeFlagValueTests(unittest.TestCase):
    """A negative flag value reads as absent."""

    def test_positional_and_equals_forms(self):
        self.assertIsNone(
            starter_args.arg_get(["--parallel", "-3"], ("--parallel",)))
        self.assertIsNone(
            starter_args.arg_get(["--parallel=-3"], ("--parallel",)))
        self.assertIsNone(
            starter_args.arg_get(["--parallel", "-1.5"], ("--parallel",)))

    def test_positive_and_absent_unchanged(self):
        self.assertEqual(
            starter_args.arg_get(["--parallel", "4"], ("--parallel",)), 4)
        self.assertEqual(
            starter_args.arg_get(["--parallel=4"], ("--parallel",)), 4)
        self.assertIsNone(
            starter_args.arg_get(["--other", "x"], ("--parallel",)))

    def test_last_occurrence_wins_even_when_negative(self):
        self.assertIsNone(starter_args.arg_get(
            ["--parallel", "4", "--parallel", "-2"], ("--parallel",)))
        self.assertEqual(starter_args.arg_get(
            ["--parallel", "-2", "--parallel", "8"], ("--parallel",)), 8)

    def test_token_consumption_unchanged(self):
        # the negative value is still consumed as the flag's value: the
        # neighbouring tokens are not re-read
        args = ["--parallel", "-2", "--max-ctx", "100"]
        self.assertIsNone(starter_args.arg_get(args, ("--parallel",)))
        self.assertEqual(starter_args.arg_get(args, ("--max-ctx",)), 100)


class StoredContextTests(unittest.TestCase):
    """The prefill bound is taken from the stored context when the PUT
    omitted the context field."""

    def setUp(self):
        self._old_dir = config.STRATA_DIR
        self._old_cache = dict(strata._LIST_CACHE)
        self.addCleanup(self._restore)

    def _restore(self):
        config.STRATA_DIR = self._old_dir
        strata._LIST_CACHE.update(**self._old_cache)

    def test_stored_context_reads_flag_then_top_level(self):
        with tempfile.TemporaryDirectory(prefix="rig-web-qa-ctx-") as td:
            path = Path(td) / "strata-x.json"
            path.write_text(json.dumps(
                {"model_name": "x", "args": ["--max-context", "4096"]}))
            self.assertEqual(model_settings._stored_context(path), 4096)
            # the ling32 spelling is a context too
            path.write_text(json.dumps(
                {"model_name": "x", "args": ["--ctx", "262144"]}))
            self.assertEqual(model_settings._stored_context(path), 262144)
            # top-level fields setup sometimes wrote there
            path.write_text(json.dumps(
                {"model_name": "x", "max_context_length": 8192}))
            self.assertEqual(model_settings._stored_context(path), 8192)
            path.write_text(json.dumps(
                {"model_name": "x", "context_length": 1234}))
            self.assertEqual(model_settings._stored_context(path), 1234)
            # no context anywhere / broken config — 0 ("no bound")
            path.write_text(json.dumps({"model_name": "x"}))
            self.assertEqual(model_settings._stored_context(path), 0)
            path.write_text("[1, 2, 3]")
            self.assertEqual(model_settings._stored_context(path), 0)
            path.write_text("not json")
            self.assertEqual(model_settings._stored_context(path), 0)

    def test_partial_prefill_put_is_checked_against_stored_context(self):
        with TempStrata() as ts:
            ts.add_model("alpha", context=1000)
            config.STRATA_DIR = ts.root
            strata._LIST_CACHE.update(ts=0.0, data=None)
            body = model_settings.ModelSettingsBody(
                context=None, prefill=2000,
                gpus=[model_settings.SettingsGpu(index=0, role="main")])
            resp = model_settings.write_settings("alpha", body)
            # a JSONResponse = refusal; a dict = the write went through: a
            # missing context does not lift the cross-check
            self.assertEqual(getattr(resp, "status_code", 200), 400,
                             f"prefill 2000 accepted against a stored 1000: {resp}")

    def test_prefill_within_stored_context_is_written(self):
        with TempStrata() as ts:
            ts.add_model("alpha", context=1000)
            config.STRATA_DIR = ts.root
            strata._LIST_CACHE.update(ts=0.0, data=None)
            body = model_settings.ModelSettingsBody(
                context=None, prefill=500,
                gpus=[model_settings.SettingsGpu(index=0, role="main")])
            resp = model_settings.write_settings("alpha", body)
            self.assertIsInstance(resp, dict, resp)
            self.assertTrue(resp.get("ok"), resp)
            cfg = json.loads(
                (ts.root / "strata-alpha.json").read_text(encoding="utf-8"))
            self.assertEqual(
                starter_args.arg_get(cfg.get("args") or [], ("--prefill",)),
                500)


class SettingsWriteValidationTests(unittest.TestCase):
    """context=0 clears the top-level fallback, GPU indices stay sane, and
    a transient GPU probe failure does not freeze the form."""

    def setUp(self):
        self._old_dir = config.STRATA_DIR
        self._old_cache = dict(strata._LIST_CACHE)
        self.ts = TempStrata()
        self.addCleanup(self.ts.close)
        self.ts.add_model("alpha", context=1000)
        config.STRATA_DIR = self.ts.root
        strata._LIST_CACHE.update(ts=0.0, data=None)
        self.addCleanup(self._restore)

    def _restore(self):
        config.STRATA_DIR = self._old_dir
        strata._LIST_CACHE.update(**self._old_cache)

    def _body(self, **over):
        fields = dict(context=None, parallel=None, prefill=None,
                      vram_reserve_mib=None,
                      gpus=[model_settings.SettingsGpu(index=0, role="main")])
        fields.update(over)
        return model_settings.ModelSettingsBody(**fields)

    def test_context_zero_clears_the_top_level_fields(self):
        cfg = self.ts.root / "strata-alpha.json"
        cfg.write_text(json.dumps({
            "model_name": "alpha",
            "gpu": [0],
            "max_context_length": 8192,
            "context_length": 4096,
            "args": ["--max-context", "8192"],
        }), encoding="utf-8")
        strata._LIST_CACHE.update(ts=0.0, data=None)
        resp = model_settings.write_settings("alpha", self._body(context=0))
        self.assertIsInstance(resp, dict, resp)
        self.assertTrue(resp.get("ok"), resp)
        raw = json.loads(cfg.read_text(encoding="utf-8"))
        for key in starter_args.CONTEXT_TOP_KEYS:
            self.assertNotIn(key, raw)
        self.assertEqual(starter_args.parse_config(raw)["context"], 0)
        # the form reads the same cleared value back
        read = model_settings.read_settings("alpha")
        self.assertTrue(read.get("ok"), read)
        self.assertEqual(read["context"], 0)

    def test_ling_save_drops_unsupported_flags_and_keeps_ctx(self):
        self.ts.add_model(
            "ling",
            args=["--ctx", "262144", "--parallel", "4",
                  "--prefill", "128", "--vram-reserve-mib", "512"])
        strata._LIST_CACHE.update(ts=0.0, data=None)
        resp = model_settings.write_settings(
            "ling", self._body(gpus=[
                model_settings.SettingsGpu(index=0, role="main")]))
        self.assertIsInstance(resp, dict, resp)
        self.assertTrue(resp.get("ok"), resp)
        raw = json.loads(
            (self.ts.root / "strata-ling.json").read_text(encoding="utf-8"))
        args = raw.get("args") or []
        self.assertEqual(starter_args.arg_get(args, ("--ctx",)), 262144)
        for flags in (("--parallel",), ("--prefill",),
                      ("--vram-reserve-mib",)):
            self.assertIsNone(starter_args.arg_get(args, flags))
        self.assertFalse(
            any(a in ("--parallel", "--prefill", "--vram-reserve-mib")
                for a in args))

    def test_prefill_is_checked_against_the_final_context(self):
        resp = model_settings.write_settings(
            "alpha", self._body(context=1000, prefill=2000))
        self.assertEqual(getattr(resp, "status_code", 200), 400, resp)
        resp = model_settings.write_settings(
            "alpha", self._body(context=2000, prefill=1500))
        self.assertIsInstance(resp, dict, resp)
        self.assertTrue(resp.get("ok"), resp)
        raw = json.loads(
            (self.ts.root / "strata-alpha.json").read_text(encoding="utf-8"))
        self.assertEqual(
            starter_args.arg_get(raw["args"], ("--prefill",)), 1500)
        self.assertEqual(
            starter_args.arg_get(raw["args"], ("--max-context",)), 2000)

    def test_gpu_index_bounds_and_indices_outside_the_live_list(self):
        with mock.patch.object(model_settings, "_gpus",
                               lambda: [{"idx": 0, "name": "GPU 0"}]):
            resp = model_settings.write_settings(
                "alpha", self._body(
                    gpus=[model_settings.SettingsGpu(index=7, role="main")]))
            self.assertIsInstance(resp, dict, resp)
            self.assertTrue(resp.get("ok"), resp)
            raw = json.loads((self.ts.root / "strata-alpha.json")
                             .read_text(encoding="utf-8"))
            self.assertEqual(raw["gpu"], [7])
            for bad in (-1, 16):
                with self.subTest(index=bad):
                    resp = model_settings.write_settings(
                        "alpha", self._body(gpus=[
                            model_settings.SettingsGpu(index=bad, role="main")]))
                    self.assertEqual(getattr(resp, "status_code", 200), 400,
                                     resp)

    def test_empty_or_failed_gpu_detection_is_retried(self):
        saved = model_settings._GPUS_AT_START
        model_settings._GPUS_AT_START = None
        self.addCleanup(setattr, model_settings, "_GPUS_AT_START", saved)
        calls = []

        def failing():
            calls.append("fail")
            raise RuntimeError("driver gone")

        def empty():
            calls.append("empty")
            return {"gpus": []}

        def ok():
            calls.append("ok")
            return {"gpus": [{"idx": 3, "name": "Card"}]}

        with mock.patch.object(model_settings.collectors.gpu, "collect", failing):
            self.assertEqual(model_settings._gpus(), [])
        self.assertIsNone(model_settings._GPUS_AT_START)
        with mock.patch.object(model_settings.collectors.gpu, "collect", empty):
            self.assertEqual(model_settings._gpus(), [])
        self.assertIsNone(model_settings._GPUS_AT_START)
        with mock.patch.object(model_settings.collectors.gpu, "collect", ok):
            self.assertEqual(model_settings._gpus(),
                             [{"idx": 3, "name": "Card"}])
            # a successful non-empty detection is fixed for the process
            self.assertEqual(model_settings._gpus(),
                             [{"idx": 3, "name": "Card"}])
        self.assertEqual(calls, ["fail", "empty", "ok"])


class _NoopThreadMod:
    """A replacement for strata.threading: the launch watcher never starts."""

    class Thread:
        def __init__(self, *args, **kwargs):
            pass

        def start(self):
            pass


class _FakeStarterProc:
    """A Popen stand-in for launches: poll stays alive, the pid is unused."""

    pid = 999999

    def poll(self):
        return None


class StartLaunchTests(unittest.TestCase):
    """The launch answer must match what actually happened."""

    def setUp(self):
        self._old = {k: getattr(config, k)
                     for k in ("FAKE", "STRATA_DIR", "LOG_DIR")}
        self.tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa-launch-")
        self.root = Path(self.tmp.name)
        config.FAKE = False
        config.STRATA_DIR = self.root
        config.LOG_DIR = self.root
        (self.root / "run-x.sh").write_text("#!/bin/sh\nexit 0\n")
        self._clear_registries()
        self.addCleanup(self._restore)

    def _clear_registries(self):
        with strata._ctl_lock:
            strata._starting.clear()
            strata._stopping.clear()
            strata._start_procs.clear()

    def _restore(self):
        for k, v in self._old.items():
            setattr(config, k, v)
        self._clear_registries()
        self.tmp.cleanup()

    def _tmp_files(self):
        return [p.name for p in self.root.iterdir() if p.suffix == ".tmp"]

    def _launch(self, popen=None, replace_exc=None):
        eng = {"known": True, "up": False, "reason": "down", "model_id": ""}
        patches = [
            mock.patch.object(strata, "find_model",
                              lambda mid: {"id": mid, "starter": "run-x.sh"}),
            mock.patch.object(strata, "_engine_state_fresh",
                              lambda: dict(eng)),
            mock.patch.object(strata.subprocess, "Popen",
                              popen or mock.Mock(return_value=_FakeStarterProc())),
            mock.patch.object(strata.lastmodel, "mark_started",
                              lambda mid: None),
            mock.patch.object(strata, "threading", _NoopThreadMod()),
        ]
        if replace_exc is not None:
            patches.append(mock.patch.object(strata.os, "replace",
                                             side_effect=replace_exc))
        for p in patches:
            p.start()
            self.addCleanup(p.stop)
        return strata.start_model("x")

    def test_publish_failure_is_a_warning_not_a_500(self):
        # the starter IS launched and the loading is under the guard: a bare
        # 500 would tell the user "failed" although the loading was running
        res = self._launch(replace_exc=OSError(30, "read-only file system"))
        self.assertIs(res.get("ok"), True, res)
        self.assertIn("warning", res)
        # the staged .tmp must not leak into LOG_DIR
        self.assertEqual(self._tmp_files(), [])
        # the publish failed — the log file itself is not there
        self.assertFalse((self.root / "rig-web-x.log").exists())

    def test_launch_failure_is_a_500_without_tmp_leak(self):
        res = self._launch(popen=mock.Mock(side_effect=OSError("no nohup")))
        self.assertIs(res.get("ok"), False, res)
        self.assertEqual(res.get("code"), 500, res)
        self.assertIn("starter launch failed", res.get("error", ""))
        self.assertEqual(self._tmp_files(), [])

    def test_clean_launch_has_no_warning(self):
        res = self._launch()
        self.assertEqual(res, {"ok": True})
        self.assertTrue((self.root / "rig-web-x.log").exists())
        self.assertEqual(self._tmp_files(), [])


class StartPollOutsideLockTests(unittest.TestCase):
    """A fresh engine poll must not hold _ctl_lock (the 2 Hz SSE tick would
    hang for the duration of the poll)."""

    def setUp(self):
        self._old = {k: getattr(config, k)
                     for k in ("FAKE", "STRATA_DIR", "LOG_DIR")}
        self.tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa-k4-")
        self.root = Path(self.tmp.name)
        config.FAKE = False
        config.STRATA_DIR = self.root
        config.LOG_DIR = self.root
        (self.root / "run-x.sh").write_text("#!/bin/sh\nexit 0\n")
        with strata._ctl_lock:
            strata._starting.clear()
            strata._stopping.clear()
            strata._start_procs.clear()
        self.addCleanup(self._restore)

    def _restore(self):
        for k, v in self._old.items():
            setattr(config, k, v)
        with strata._ctl_lock:
            strata._starting.clear()
            strata._stopping.clear()
            strata._start_procs.clear()
        self.tmp.cleanup()

    def test_poll_runs_outside_the_control_lock(self):
        entered = threading.Event()
        release = threading.Event()

        def slow_poll():
            entered.set()
            release.wait(timeout=10)
            return {"known": True, "up": False, "reason": "down",
                    "model_id": ""}

        results: list = []

        def run_start():
            results.append(strata.start_model("x"))

        patches = [
            mock.patch.object(strata, "find_model",
                              lambda mid: {"id": mid, "starter": "run-x.sh"}),
            mock.patch.object(strata, "_engine_state_fresh", slow_poll),
            mock.patch.object(strata.subprocess, "Popen",
                              mock.Mock(return_value=_FakeStarterProc())),
            mock.patch.object(strata.lastmodel, "mark_started",
                              lambda mid: None),
            mock.patch.object(strata, "threading", _NoopThreadMod()),
        ]
        for p in patches:
            p.start()
            self.addCleanup(p.stop)
        t = threading.Thread(target=run_start)
        t.start()
        try:
            self.assertTrue(entered.wait(timeout=5),
                            "the engine poll never started")
            # while the poll is in flight the lock must be free:
            # loading_state() (the SSE tick) takes it
            acquired = strata._ctl_lock.acquire(timeout=1.0)
            if acquired:
                strata._ctl_lock.release()
            self.assertTrue(acquired,
                            "_ctl_lock is held during the engine poll (K4)")
        finally:
            release.set()
            t.join(timeout=10)
        self.assertEqual(len(results), 1)
        self.assertTrue(results[0].get("ok"), results[0])


class StarterDeathWatchTests(unittest.TestCase):
    """A starter death with an error drops the guard immediately instead of
    holding it for the full TTL."""

    def setUp(self):
        self._clear()
        self.addCleanup(self._clear)

    def _clear(self):
        with strata._ctl_lock:
            strata._starting.clear()
            strata._stopping.clear()
            strata._start_procs.clear()

    def test_starter_exit_code_helper(self):
        self.assertIsNone(strata._starter_exit_code(None))
        live = subprocess.Popen(["/bin/sleep", "5"])
        try:
            self.assertIsNone(strata._starter_exit_code(live))
        finally:
            live.kill()
            live.wait(timeout=5)
        ok = subprocess.Popen(["/bin/true"])
        fail = subprocess.Popen(["/bin/false"])
        self.assertTrue(wait_for(lambda: ok.poll() is not None, timeout=5))
        self.assertTrue(wait_for(lambda: fail.poll() is not None, timeout=5))
        self.assertEqual(strata._starter_exit_code(ok), 0)
        self.assertEqual(strata._starter_exit_code(fail), 1)

    def test_watch_start_drops_guard_on_starter_failure(self):
        proc = subprocess.Popen(["/bin/false"])  # exit 1 right away
        eng = {"known": True, "up": False, "reason": "down", "model_id": ""}
        with strata._ctl_lock:
            strata._starting["m"] = time.monotonic()
            strata._start_procs["m"] = proc
        with mock.patch.object(strata, "_engine_state_fresh",
                               lambda: dict(eng)), \
             mock.patch.object(strata._log, "error") as err_log:
            t = threading.Thread(target=strata._watch_start,
                                 args=("m", "", None, proc))
            t.start()
            self.assertTrue(wait_for(lambda: not t.is_alive(), timeout=15),
                            "the watcher never finished after the starter died")
        self.assertNotIn("m", strata._starting)
        self.assertNotIn("m", strata._start_procs)
        self.assertEqual(proc.poll(), 1)
        err_log.assert_called_once()  # the death is recorded in the log

    def test_success_beats_starter_failure(self):
        # the engine already serves THIS model — the loading is allowed no
        # matter how the starter ended (a post-launch cleanup error must not
        # break a working loading)
        proc = subprocess.Popen(["/bin/false"])
        eng = {"known": True, "up": True, "model_id": "m", "reason": "ok"}
        with strata._ctl_lock:
            strata._starting["m"] = time.monotonic()
        with mock.patch.object(strata, "_engine_state_fresh",
                               lambda: dict(eng)), \
             mock.patch.object(strata._log, "error") as err_log:
            t = threading.Thread(target=strata._watch_start,
                                 args=("m", "m", None, proc))
            t.start()
            self.assertTrue(wait_for(lambda: not t.is_alive(), timeout=15))
        self.assertNotIn("m", strata._starting)
        err_log.assert_not_called()

    def test_zero_exit_keeps_the_guard(self):
        # the starter may hand the engine to the background and exit 0 —
        # that is not a death: the guard outlives the outcome outside the
        # watcher (the engine / the TTL)
        proc = subprocess.Popen(["/bin/true"])
        eng = {"known": True, "up": False, "reason": "down", "model_id": ""}
        with strata._ctl_lock:
            strata._starting["m"] = time.monotonic()
            strata._start_procs["m"] = proc
        with mock.patch.object(strata, "_engine_state_fresh",
                               lambda: dict(eng)), \
             mock.patch.object(strata._log, "error") as err_log:
            t = threading.Thread(target=strata._watch_start,
                                 args=("m", "", None, proc))
            t.start()
            time.sleep(2.5)  # the first tick (2 s) has passed
            self.assertTrue(t.is_alive(), "the watcher dropped the guard on exit 0")
            with strata._ctl_lock:
                self.assertIn("m", strata._starting)
            # drop the guard the way stop_model would — the watcher must
            # exit via the "the guard is no longer alive" path
            with strata._ctl_lock:
                strata._starting.clear()
            self.assertTrue(wait_for(lambda: not t.is_alive(), timeout=10))
        err_log.assert_not_called()


class StopKillsStarterTests(unittest.TestCase):
    """stop kills the starter's process group, not only the engine."""

    def setUp(self):
        self._old = {k: getattr(config, k) for k in
                     ("FAKE", "STRATA_DIR", "STOP_SCRIPT", "LOG_DIR")}
        self.tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa-c2-")
        self.root = Path(self.tmp.name)
        config.FAKE = False
        config.STRATA_DIR = self.root
        config.STOP_SCRIPT = "rig-stop.sh"
        config.LOG_DIR = self.root
        (self.root / "rig-stop.sh").write_text("#!/bin/sh\nexit 0\n")
        self._clear_registries()
        self.addCleanup(self._restore)

    def _clear_registries(self):
        with strata._ctl_lock:
            strata._starting.clear()
            strata._stopping.clear()
            strata._start_procs.clear()

    def _restore(self):
        for k, v in self._old.items():
            setattr(config, k, v)
        self._clear_registries()
        self.tmp.cleanup()

    def _chain(self, body: str) -> subprocess.Popen:
        """Launch a starter through the same chain as start_model."""
        starter = self.root / "run-b.sh"
        starter.write_text(body)
        starter.chmod(0o755)
        return subprocess.Popen(
            ["nohup", "bash", "-c", strata._STARTER_WRAPPER,
             "rig-web-starter", str(starter)],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            stdin=subprocess.DEVNULL, start_new_session=True,
            cwd=str(self.root))

    def _stop(self, proc) -> dict:
        with strata._ctl_lock:
            strata._starting["B"] = time.monotonic()
            strata._start_procs["B"] = proc
        eng = {"known": True, "up": True, "reason": "ok", "model_id": "B",
               "state": "loading", "context": 1, "parallel": 1, "port": 8080}
        with mock.patch.object(strata, "find_model",
                               lambda mid: {"id": mid, "starter": "run-b.sh"}), \
             mock.patch.object(strata, "_engine_state_fresh",
                               lambda: dict(eng)), \
             mock.patch.object(strata, "_run_capped",
                               lambda cmd, **kw: (0, b"")), \
             mock.patch.object(strata.lastmodel, "mark_stopped",
                               lambda mid: None):
            return strata.stop_model("B")

    def test_stop_terminates_the_whole_starter_group(self):
        pidfile = self.root / "child.pid"
        proc = self._chain("#!/bin/sh\nsleep 60 &\necho $! > %s\nwait\n"
                           % pidfile)
        try:
            self.assertTrue(wait_for(pidfile.exists, timeout=5),
                            "the starter did not create its child this way")
            child_pid = int(pidfile.read_text().strip())
            result = self._stop(proc)
            self.assertTrue(result.get("ok"), result)
            self.assertTrue(wait_for(lambda: proc.poll() is not None,
                                     timeout=6),
                            "the starter wrapper survived stop")
            # the grandchild was in the same group — the group SIGTERM
            # reached it too
            self.assertTrue(
                wait_for(lambda: not Path(f"/proc/{child_pid}").exists(),
                         timeout=5),
                "the starter's child survived stop")
        finally:
            if proc.poll() is None:
                os.killpg(proc.pid, signal.SIGKILL)
                proc.wait(timeout=5)

    def test_stop_escalates_to_sigkill_against_a_stubborn_starter(self):
        # the starter ignores SIGTERM. The wrapper ignores it too (the trap
        # in _STARTER_WRAPPER) and stays as the group's living anchor: the
        # escalation sees a live leader and finishes the whole group with
        # SIGKILL.
        ready = self.root / "ready"
        proc = self._chain("#!/bin/sh\ntrap '' TERM\ntouch %s\n"
                           "while :; do sleep 1; done\n" % ready)
        try:
            self.assertTrue(wait_for(ready.exists, timeout=5),
                            "the stubborn starter never came up")
            result = self._stop(proc)
            self.assertTrue(result.get("ok"), result)
            self.assertTrue(wait_for(lambda: proc.poll() is not None,
                                     timeout=8),
                            "the stubborn starter survived stop")
            self.assertEqual(proc.returncode, -signal.SIGKILL,
                             "the survivor was not finished off with SIGKILL")
        finally:
            if proc.poll() is None:
                os.killpg(proc.pid, signal.SIGKILL)
                proc.wait(timeout=5)


class CappedStopRunnerTests(unittest.TestCase):
    """The stop-script runner caps the buffers but does not block a chatty
    script and honours the timeout."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa-capped-")
        self.root = Path(self.tmp.name)
        self.addCleanup(self.tmp.cleanup)

    def _script(self, name: str, body: str) -> Path:
        path = self.root / name
        path.write_text(body)
        path.chmod(0o755)
        return path

    def test_chatty_script_completes_and_stderr_is_capped(self):
        script = self._script("chatty.sh", (
            "#!/bin/sh\n"
            "seq 1 30000 >&2\n"   # ~180 KiB to stderr: above the cap
            "seq 1 30000\n"       # the same to stdout: the buffer must drain
            "exit 0\n"))
        rc, err = strata._run_capped(["bash", str(script)], cwd=str(self.root),
                                     timeout=20)
        self.assertEqual(rc, 0)
        self.assertEqual(len(err), strata._OUTPUT_CAP_BYTES)
        self.assertTrue(err.startswith(b"1\n"))  # the head of the output is kept

    def test_failing_script_stderr_reaches_the_caller(self):
        script = self._script("fail.sh",
                              "#!/bin/sh\necho 'port still held' >&2\nexit 3\n")
        rc, err = strata._run_capped(["bash", str(script)], cwd=str(self.root),
                                     timeout=10)
        self.assertEqual(rc, 3)
        self.assertIn(b"port still held", err)

    def test_timeout_kills_the_script(self):
        pidfile = self.root / "pid"
        script = self._script("hang.sh",
                              f"#!/bin/sh\necho $$ > {pidfile}\nsleep 30\n")
        with self.assertRaises(subprocess.TimeoutExpired):
            strata._run_capped(["bash", str(script)], cwd=str(self.root),
                               timeout=0.5)
        pid = int(pidfile.read_text().strip())
        self.assertTrue(
            wait_for(lambda: not Path(f"/proc/{pid}").exists(), timeout=5),
            "the hung stop script survived the timeout")


class DuplicateModelIdTests(unittest.TestCase):
    """Two starters with the same model_name: the first one stays, a warning
    is logged once per id."""

    def setUp(self):
        self._old_dir = config.STRATA_DIR
        self.tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa-dup-")
        self.root = Path(self.tmp.name)
        config.STRATA_DIR = self.root
        strata._dup_warned.clear()
        self.addCleanup(self._restore)

    def _restore(self):
        config.STRATA_DIR = self._old_dir
        strata._dup_warned.clear()
        self.tmp.cleanup()

    def _write_pair(self):
        (self.root / "strata-same.json").write_text(
            json.dumps({"model_name": "dup"}))
        for name in ("run-a.sh", "run-b.sh"):
            (self.root / name).write_text(
                f"#!/bin/sh\n# --config {self.root}/strata-same.json\nexit 0\n")

    def test_duplicate_ids_keep_the_first(self):
        self._write_pair()
        items = strata._scan_starters()
        ids = [it["id"] for it in items]
        self.assertEqual(ids.count("dup"), 1)
        self.assertEqual(items[0]["starter"], "run-a.sh")  # first in sort order

    def test_warning_is_once_per_id(self):
        self._write_pair()
        with mock.patch.object(strata._log, "warning") as warn:
            strata._scan_starters()
            self.assertEqual(warn.call_count, 1)
            strata._scan_starters()  # a repeated scan stays silent (otherwise spam every 3 s)
            strata._scan_starters()
            self.assertEqual(warn.call_count, 1)


if __name__ == "__main__":
    unittest.main(verbosity=2)
