#!/usr/bin/env python3
"""QA-7: control-plane audit fixes (B5/B6/B7 + P2 + план 2026-12-17).

- term.close_all(): разбор реестра сессий при остановке сервера — фоновые
  job'ы shell-сессии переживали `systemctl restart` rig-web (KillMode=process,
  SIGHUP уходит только foreground-группе);
- vpn: парсинг рукопожатия (dump-режим как основной путь, plain-длительности
  как запасной), лок на всю toggle-операцию, валидация имени интерфейса;
- strata: TTL-истечение guard'ов _starting/_stopping через один
  параметризованный хелпер и пожинание Popen стартера в _watch_start;
- engine_stream: draining pump'а за тик (было 400 КиБ на 0.25 с).
- регрессии плана 2026-12-17: C1 (смерть стартера), C2 (убой группы
  стартера при stop), C3 (prefill против сохранённого контекста), C4
  (формат dump-рукопожатий), K1 (regex --config), K2 (ответ запуска при
  сбое публикации лога), K3 (ограниченный раннер stop-скрипта), K4 (опрос
  движка вне _ctl_lock), K9 (метка кэша configured() после sudo), K10
  (дедупликация id), K12 (отрицательные значения флагов).

Только stdlib unittest; сети, настоящего wg и настоящих стартеров нет:
subprocess.run под моком, дети — тривиальные процессы-маркеры.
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

    def test_parse_handshakes_dump_format_mismatch(self):
        # C4: вывод с текстом и нулём разобранных строк — формат не тот, а не
        # «нет пиров»: None отправляет status() на запасной plain-разбор
        self.assertIsNone(
            vpn._parse_handshakes_dump("peerkey== not-an-epoch\n"))
        self.assertIsNone(vpn._parse_handshakes_dump("garbage\nещё мусор\n"))
        # пустой/пробельный вывод (пир отсутствует вовсе) — по-прежнему {}
        self.assertEqual(vpn._parse_handshakes_dump("   \n"), {})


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

    def test_format_mismatch_falls_back_to_plain(self):
        # C4: dump вернул текст, но разобрать нечего (формат сменился) —
        # возраст должен прийти из plain-пути, а не застрять в None
        st = self._status(_PLAIN_UP, "peerkey== не-so-epoch\n")
        self.assertTrue(st["up"])
        self.assertAlmostEqual(st["handshake_age_s"], 5.0, delta=1)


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


class ConfigRegexTests(unittest.TestCase):
    """K1: --config regex — граница флага, кавычки, пробелы в пути."""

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
        # форма setup-генератора: каждый аргумент exec в своих кавычках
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
        # bare-regex такой путь не берёт вовсе (пробел рвёт токен) —
        # кавычечная альтернатива обязана его выигрывать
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
    """K9: метка кэша configured() ставится ПОСЛЕ sudo-зонда."""

    def setUp(self):
        vpn._CONF_CACHE.update(ts=0.0, val=None)
        self.addCleanup(vpn._CONF_CACHE.update, ts=0.0, val=None)
        self.calls = 0

        def slow_run(cmd, **kwargs):
            self.calls += 1
            time.sleep(0.4)  # дольше TTL: до правки метка была бы просрочена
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
        # зонд шёл 0.4 с, TTL — 0.2 с: метка ДО вызова (старый код) была бы
        # уже протухша в момент записи
        self.assertLess(time.monotonic() - vpn._CONF_CACHE["ts"], 0.2)
        # следующий вызов обслуживается из свежего кэша, без sudo
        self.assertTrue(vpn.configured())
        self.assertEqual(self.calls, 1)


class NegativeFlagValueTests(unittest.TestCase):
    """K12: отрицательное значение флага читается как отсутствие."""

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
        # отрицательное значение всё равно съедается как значение флага:
        # соседние токены не перечитываются заново
        args = ["--parallel", "-2", "--max-ctx", "100"]
        self.assertIsNone(starter_args.arg_get(args, ("--parallel",)))
        self.assertEqual(starter_args.arg_get(args, ("--max-ctx",)), 100)


class StoredContextTests(unittest.TestCase):
    """C3: граница prefill берётся из сохранённого контекста, если PUT
    пропустил поле context."""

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
            # spelling ling32 — тоже контекст
            path.write_text(json.dumps(
                {"model_name": "x", "args": ["--ctx", "262144"]}))
            self.assertEqual(model_settings._stored_context(path), 262144)
            # top-level-поля, которые setup иногда писал туда
            path.write_text(json.dumps(
                {"model_name": "x", "max_context_length": 8192}))
            self.assertEqual(model_settings._stored_context(path), 8192)
            path.write_text(json.dumps(
                {"model_name": "x", "context_length": 1234}))
            self.assertEqual(model_settings._stored_context(path), 1234)
            # нет контекста нигде / битый конфиг — 0 («границы нет»)
            path.write_text(json.dumps({"model_name": "x"}))
            self.assertEqual(model_settings._stored_context(path), 0)
            path.write_text("[1, 2, 3]")
            self.assertEqual(model_settings._stored_context(path), 0)
            path.write_text("не json")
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
            # JSONResponse = отказ; dict = запись прошла. Раньше пропущенный
            # context снимал cross-check вовсе и prefill 2000 > 1000 записался.
            self.assertEqual(getattr(resp, "status_code", 200), 400,
                             f"prefill 2000 при сохранённом 1000 принят: {resp}")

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


class _NoopThreadMod:
    """Замена strata.threading: наблюдатель запуска не стартует."""

    class Thread:
        def __init__(self, *args, **kwargs):
            pass

        def start(self):
            pass


class _FakeStarterProc:
    """Popen-заглушка запуска: живой poll, pid не используется."""

    pid = 999999

    def poll(self):
        return None


class StartLaunchTests(unittest.TestCase):
    """K2: ответ запуска должен соответствовать тому, что произошло."""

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
        # K2: стартер ЗАПУЩЕН и загрузка под guard'ом — голое 500 говорило
        # пользователю «не удалось», хотя загрузка шла
        res = self._launch(replace_exc=OSError(30, "read-only file system"))
        self.assertIs(res.get("ok"), True, res)
        self.assertIn("warning", res)
        # staged .tmp не должен течь в LOG_DIR (уборка K2)
        self.assertEqual(self._tmp_files(), [])
        # публикация не прошла — самого файла лога нет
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
    """K4: свежий опрос движка не должен держать _ctl_lock (тик SSE 2 Гц
    виснет на время опроса)."""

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
                            "опрос движка так и не начался")
            # пока опрос в полёте, лок обязан быть свободен: loading_state()
            # (SSE-тик) его берёт. Старый код держал лок поверх опроса.
            acquired = strata._ctl_lock.acquire(timeout=1.0)
            if acquired:
                strata._ctl_lock.release()
            self.assertTrue(acquired,
                            "_ctl_lock удерживается во время опроса движка (K4)")
        finally:
            release.set()
            t.join(timeout=10)
        self.assertEqual(len(results), 1)
        self.assertTrue(results[0].get("ok"), results[0])


class StarterDeathWatchTests(unittest.TestCase):
    """C1: смерть стартера с ошибкой снимает guard сразу, а не держит его
    полный TTL."""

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
        proc = subprocess.Popen(["/bin/false"])  # exit 1 сразу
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
                            "наблюдатель не завершился после смерти стартера")
        self.assertNotIn("m", strata._starting)
        self.assertNotIn("m", strata._start_procs)
        self.assertEqual(proc.poll(), 1)
        err_log.assert_called_once()  # смерть зафиксирована в журнале

    def test_success_beats_starter_failure(self):
        # движок уже отдаёт ЭТУ модель — загрузка разрешена, чем бы стартер
        # ни закончился (ошибка пост-стартовой очистки не должна ломать
        # работающую загрузку)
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
        # стартер мог отдать движок в фон и выйти с 0 — это не смерть:
        # guard переживает исход за пределами наблюдателя (движок/TTL)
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
            time.sleep(2.5)  # первый тик (2 с) прошёл
            self.assertTrue(t.is_alive(), "наблюдатель бросил guard при выходе 0")
            with strata._ctl_lock:
                self.assertIn("m", strata._starting)
            # снимаем guard так, как это сделал бы stop_model — наблюдатель
            # обязан выйти по пути «guard больше не жив»
            with strata._ctl_lock:
                strata._starting.clear()
            self.assertTrue(wait_for(lambda: not t.is_alive(), timeout=10))
        err_log.assert_not_called()


class StopKillsStarterTests(unittest.TestCase):
    """C2: stop убивает процесс-группу стартера, а не только движок."""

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
        """Запустить стартер той же цепочкой, что и start_model."""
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
                            "стартер так не создал своего потомка")
            child_pid = int(pidfile.read_text().strip())
            result = self._stop(proc)
            self.assertTrue(result.get("ok"), result)
            self.assertTrue(wait_for(lambda: proc.poll() is not None,
                                     timeout=6),
                            "обёртка стартера пережила stop")
            # внук был в той же группе — SIGTERM группы добрался и до него
            self.assertTrue(
                wait_for(lambda: not Path(f"/proc/{child_pid}").exists(),
                         timeout=5),
                "потомок стартера пережил stop")
        finally:
            if proc.poll() is None:
                os.killpg(proc.pid, signal.SIGKILL)
                proc.wait(timeout=5)

    def test_stop_escalates_to_sigkill_against_a_stubborn_starter(self):
        # стартер игнорирует SIGTERM. Обёртка игнорирует его тоже (trap в
        # _STARTER_WRAPPER) и остаётся живым якорем группы: эскалация видит
        # живого лидера и добивает всю группу SIGKILL.
        ready = self.root / "ready"
        proc = self._chain("#!/bin/sh\ntrap '' TERM\ntouch %s\n"
                           "while :; do sleep 1; done\n" % ready)
        try:
            self.assertTrue(wait_for(ready.exists, timeout=5),
                            "упрямый стартер не поднялся")
            result = self._stop(proc)
            self.assertTrue(result.get("ok"), result)
            self.assertTrue(wait_for(lambda: proc.poll() is not None,
                                     timeout=8),
                            "упрямый стартер пережил stop")
            self.assertEqual(proc.returncode, -signal.SIGKILL,
                             "выживший не был добит SIGKILL")
        finally:
            if proc.poll() is None:
                os.killpg(proc.pid, signal.SIGKILL)
                proc.wait(timeout=5)


class CappedStopRunnerTests(unittest.TestCase):
    """K3: раннер stop-скрипта ограничивает буферы, но не блокирует
    болтливый скрипт и соблюдает таймаут."""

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
            "seq 1 30000 >&2\n"   # ~180 КиБ в stderr: выше потолка
            "seq 1 30000\n"       # столько же в stdout: буфер обязан дренироваться
            "exit 0\n"))
        rc, err = strata._run_capped(["bash", str(script)], cwd=str(self.root),
                                     timeout=20)
        self.assertEqual(rc, 0)
        self.assertEqual(len(err), strata._OUTPUT_CAP_BYTES)
        self.assertTrue(err.startswith(b"1\n"))  # сохранена голова вывода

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
            "зависший stop-скрипт пережил таймаут")


class DuplicateModelIdTests(unittest.TestCase):
    """K10: два стартера с одним model_name — остаётся первый, шумит
    предупреждение один раз на id."""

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
        self.assertEqual(items[0]["starter"], "run-a.sh")  # первый в сортировке

    def test_warning_is_once_per_id(self):
        self._write_pair()
        with mock.patch.object(strata._log, "warning") as warn:
            strata._scan_starters()
            self.assertEqual(warn.call_count, 1)
            strata._scan_starters()  # повторный скан молчит (иначе спам 3 с)
            strata._scan_starters()
            self.assertEqual(warn.call_count, 1)


if __name__ == "__main__":
    unittest.main(verbosity=2)
