#!/usr/bin/env python3
"""QA-7: control-plane audit fixes (B5/B6/B7 + P2).

- term.close_all(): разбор реестра сессий при остановке сервера — фоновые
  job'ы shell-сессии переживали `systemctl restart` rig-web (KillMode=process,
  SIGHUP уходит только foreground-группе);
- vpn: парсинг рукопожатия (dump-режим как основной путь, plain-длительности
  как запасной), лок на всю toggle-операцию, валидация имени интерфейса;
- strata: TTL-истечение guard'ов _starting/_stopping через один
  параметризованный хелпер и пожинание Popen стартера в _watch_start;
- engine_stream: draining pump'а за тик (было 400 КиБ на 0.25 с).

Только stdlib unittest; сети, настоящего wg и настоящих стартеров нет:
subprocess.run под моком, дети — тривиальные процессы-маркеры.
"""
import json
import os
import subprocess
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

from harness import wait_for  # noqa: E402

import config  # noqa: E402
import engine_stream  # noqa: E402
import strata  # noqa: E402
import term  # noqa: E402
import vpn  # noqa: E402

# Пример plain-вывода `wg show wg0` при поднятом интерфейсе с одним пиром
# и свежим рукопожатием (формат wireguard-tools, ед. число «handshake»).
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
    """B6: разбор dump-вывода и plain-длительностей «N unit(s) ago»."""

    def test_parse_handshake_age_plain_durations(self):
        cases = {
            "5 seconds ago": 5.0,
            "1 second ago": 1.0,
            "12 minutes ago": 720.0,
            "1 minute, 23 seconds ago": 83.0,
            "3 minutes, 5 seconds ago": 185.0,
            "2 hours, 3 minutes ago": 7380.0,
            "1 day, 2 hours, 3 minutes, 4 seconds ago": 93784.0,
            # точка в конце — от неё мы не зависим
            "1 minute, 23 seconds ago.": 83.0,
        }
        for text, expected in cases.items():
            with self.subTest(text=text):
                self.assertEqual(vpn._parse_handshake_age(text), expected)

    def test_parse_handshake_age_never_and_garbage(self):
        for text in ("Never", "never", "", "   ", "мусор без единиц", "42"):
            with self.subTest(text=text):
                self.assertIsNone(vpn._parse_handshake_age(text))

    def test_parse_handshakes_dump(self):
        text = ("abc123==\t1700000000\n"
                "def456==\t0\n"          # 0 = никогда
                "строка без epoch\n"      # битая — пропускается
                "\n")
        self.assertEqual(vpn._parse_handshakes_dump(text),
                         {"abc123==": 1700000000, "def456==": 0})

    def test_parse_handshakes_dump_empty(self):
        self.assertEqual(vpn._parse_handshakes_dump(""), {})


class StatusHandshakeTests(unittest.TestCase):
    """B6: status() берёт возраст из dump-режима, plain — запасной путь."""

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
        # plain говорит «Never», dump даёт настоящий epoch — должен победить dump
        epoch = int(time.time()) - 83
        st = self._status(_PLAIN_UP.replace("5 seconds ago", "Never"),
                          f"peerkey==\t{epoch}\n")
        self.assertTrue(st["up"])
        self.assertAlmostEqual(st["handshake_age_s"], 83.0, delta=2)

    def test_plain_fallback_when_dump_unavailable(self):
        # dump не отдался (iface down/старый wg): возраст из plain-длительности
        st = self._status(_PLAIN_UP, "", dump_rc=1)
        self.assertTrue(st["up"])
        self.assertAlmostEqual(st["handshake_age_s"], 5.0, delta=1)

    def test_never_everywhere_is_none(self):
        st = self._status(_PLAIN_UP.replace("5 seconds ago", "Never"),
                          "peerkey==\t0\n")
        self.assertTrue(st["up"])
        self.assertIsNone(st["handshake_age_s"])


class _FakeWg:
    """Stateful mock wg/wg-quick: show-вывод следует состоянию интерфейса."""

    def __init__(self):
        self.lock = threading.Lock()
        self.up = False
        self.wgquick_calls: list[str] = []
        self.delay = 0.2  # расширяет окно гонки для кода без лока toggle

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
    """B7: вся toggle-операция под _ACTION_LOCK; идемпотентность сохранена."""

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
            except BaseException as exc:  # noqa: BLE001 - доставим в тест
                errors.append(exc)

        threads = [threading.Thread(target=worker) for _ in range(2)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=20)
        self.assertEqual(errors, [], f"set_up raised: {errors}")
        self.assertEqual(len(results), 2)
        # второй toggle идемпотентен: wg-quick вызван ровно один раз
        self.assertEqual(self.wg.wgquick_calls, ["up"])
        for st in results:
            self.assertTrue(st["up"], st)

    def test_sequential_idempotency_preserved(self):
        first = vpn.set_up(True)
        self.assertTrue(first["up"])
        second = vpn.set_up(True)  # up поверх up: wg-quick не запускается
        self.assertTrue(second["up"])
        self.assertEqual(self.wg.wgquick_calls, ["up"])
        third = vpn.set_up(False)
        self.assertFalse(third["up"])
        self.assertEqual(self.wg.wgquick_calls, ["up", "down"])
        fourth = vpn.set_up(False)  # down поверх down
        self.assertFalse(fourth["up"])
        self.assertEqual(self.wg.wgquick_calls, ["up", "down"])


class IfaceValidationTests(unittest.TestCase):
    """P2: имя интерфейса проверяется до ухода в wg/wg-quick."""

    def setUp(self):
        self._old = config.VPN_IFACE
        self.addCleanup(setattr, config, "VPN_IFACE", self._old)

    def test_bad_names_rejected_with_clear_error(self):
        forbidden = mock.Mock(side_effect=AssertionError("subprocess вызван"))
        for bad in ("-x", "--help", "", "a b", "wg0;rm", "wg\n0"):
            config.VPN_IFACE = bad
            with self.subTest(iface=bad):
                with mock.patch.object(vpn.subprocess, "run", forbidden):
                    with self.assertRaises(RuntimeError) as ctx:
                        vpn.set_up(True)
                self.assertIn("недопустимое имя VPN-интерфейса",
                              str(ctx.exception))

    def test_good_names_accepted(self):
        for good in ("wg0", "wg_1", "a.b-c", "tun6"):
            config.VPN_IFACE = good
            self.assertEqual(vpn._checked_iface(), good)

    def test_show_and_dump_degrade_to_none_on_bad_name(self):
        # status() не имеет права 500-ить: невалидное имя = «не сконфигурирован»
        config.VPN_IFACE = "-x"
        calls: list = []

        def spy(cmd, **kwargs):
            calls.append(cmd)
            return subprocess.CompletedProcess(cmd, 0, "", "")

        with mock.patch.object(vpn.subprocess, "run", spy):
            self.assertIsNone(vpn._show())
            self.assertIsNone(vpn._latest_handshakes_dump())
        self.assertEqual(calls, [])


class CloseAllTests(unittest.TestCase):
    """B5: close_all() — teardown реестра сессий при остановке сервера."""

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
        term.close_all()  # не падает

    def test_closes_every_session_with_sweep(self):
        a = self._FakeSession(1)
        b = self._FakeSession(2)
        term._SESSIONS[1] = a
        term._SESSIONS[2] = b
        term.close_all()
        self.assertEqual((a.close_calls, b.close_calls), (1, 1))
        self.assertEqual((a.sweep_calls, b.sweep_calls), (1, 1))
        self.assertEqual(term._SESSIONS, {})
        # клиентам уходит exit-фрейм (те же действия, что и у kill_session)
        self.assertEqual(json.loads(a.exit_texts[0]), {"type": "exit"})

    def test_idempotent(self):
        a = self._FakeSession(1)
        term._SESSIONS[1] = a
        term.close_all()
        term.close_all()  # реестр уже пуст: повтор — no-op
        self.assertEqual(a.close_calls, 1)
        self.assertEqual(a.sweep_calls, 1)

    def test_single_failure_does_not_break_the_rest(self):
        bad = self._FakeSession(1, fail=True)
        good = self._FakeSession(2)
        term._SESSIONS[1] = bad
        term._SESSIONS[2] = good
        term.close_all()  # не должно бросить
        self.assertEqual(good.close_calls, 1)
        self.assertEqual(good.sweep_calls, 1)
        self.assertEqual(bad.sweep_calls, 0)  # close() упал — sweep пропущен
        # неудачная сессия остаётся в реестре: следующий вызов повторит
        term.close_all()
        self.assertEqual(bad.close_calls, 2)


class GuardExpiryTests(unittest.TestCase):
    """P2: истечение _starting/_stopping через один параметризованный хелпер."""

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
        strata._clear_starting()  # берёт лок сам
        self.assertEqual(strata._starting, {})


class StartProcReapTests(unittest.TestCase):
    """P2: _watch_start пожинать Popen стартера (зомби висеть не должен)."""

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
        self.addCleanup(proc.wait)  # подстраховка: не оставить зомби тесту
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
                            "наблюдатель не завершился")
        self.assertFalse(os.path.exists(f"/proc/{proc.pid}"),
                         "зомби стартера не пожинат наблюдателем")
        self.assertNotIn("m", strata._start_procs)
        self.assertNotIn("m", strata._starting)

    def test_reap_helper_tolerates_none_and_live_proc(self):
        strata._reap_start_proc(None)  # не бросает
        proc = subprocess.Popen(["/bin/sleep", "5"])
        try:
            started = time.monotonic()
            strata._reap_start_proc(proc)  # WNOHANG: выходит сразу, живого не трогает
            self.assertLess(time.monotonic() - started, 1.0)
            self.assertIsNone(proc.poll())  # ещё жив
        finally:
            proc.kill()
            proc.wait(timeout=5)


class PumpDrainTests(unittest.TestCase):
    """P2: pump выгребает прирост за тик до TICK_MAX_BYTES (было 400 КиБ)."""

    def test_drain_reads_whole_growth_under_cap(self):
        with tempfile.TemporaryDirectory(prefix="rig-web-qa-drain-") as td:
            path = Path(td) / "engine.log"
            payload = b"x" * 2_500_000  # > 6 старых порций за тик (400 КиБ)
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
            self.assertLess(len(data), size)  # потолок сработал: всё не прочитано
            self.assertEqual(pos, len(data))

    def test_drain_idle_returns_none(self):
        with tempfile.TemporaryDirectory(prefix="rig-web-qa-drain-") as td:
            path = Path(td) / "engine.log"
            path.write_bytes(b"")
            tailer = engine_stream._Tailer(path)
            with tailer._lock:
                self.assertIsNone(tailer._drain_new_locked())


class LoadingStateTests(unittest.TestCase):
    """strata.engine.loading: состояние загрузки для UI. После «отменить»
    (которое снимает лишь локальное ожидание тама) строка загрузки и её
    «Стоп» рисуются отсюда — в том числе с другого таба."""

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
        # since — wall-clock epoch, не monotonic: клиенту нужно датировать
        self.assertAlmostEqual(state["since"], time.time(), delta=5.0)

    def test_expired_guard_is_dropped_and_not_reported(self):
        with strata._ctl_lock:
            strata._starting["m1"] = (
                time.monotonic() - strata._STARTING_TTL_SEC - 1)
        self.assertIsNone(strata.loading_state())
        with strata._ctl_lock:
            self.assertNotIn("m1", strata._starting)


if __name__ == "__main__":
    unittest.main(verbosity=2)
