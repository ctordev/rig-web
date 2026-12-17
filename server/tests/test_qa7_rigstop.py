#!/usr/bin/env python3
"""QA-7: встроенная остановка движка (rigstop) — rig-stop.sh, перенесённый
в сервис.

Ни один тест здесь не имеет права посигналить настоящий процесс движка:
юнит-тесты патчат psutil/os.kill на швах rigstop, обвязка strata.stop_model
едет с застабленным rigstop.stop_engine. Единственный сквозной случай
сигналит только dummy-listener, которого сам же поднял тест, на эфемерном
порту, с застабленным в пустой паттерн-сканом — QA-гейт на риге работает при
запрод-движке, и его трогать нельзя.
"""
import os
import signal
import subprocess
import sys
import tempfile
import time
import types
import unittest
from pathlib import Path
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

from harness import free_port  # noqa: E402

import config  # noqa: E402
import rigstop  # noqa: E402
import strata  # noqa: E402


class _FakeUids:
    def __init__(self, real):
        self.real = real


class _FakeProc:
    def __init__(self, pid, cmdline, uid, raise_uids=False):
        self.info = {"pid": pid, "cmdline": cmdline}
        self._uid = uid
        self._raise = raise_uids

    def uids(self):
        if self._raise:
            raise PermissionError("owner unknown")
        return _FakeUids(self._uid)


class _FakeConn:
    # у настоящего psutil laddr — адрес с .ip/.port; SimpleNamespace
    # даёт ровно эти атрибуты
    def __init__(self, port, status, pid):
        self.laddr = (types.SimpleNamespace(ip="127.0.0.1", port=port)
                      if port is not None else None)
        self.status = status
        self.pid = pid


class MatchingPidsTests(unittest.TestCase):
    def test_filters_owner_self_and_patterns(self):
        uid = os.getuid()
        procs = [
            _FakeProc(111, ["serve/server.py", "--engine", "strata"], uid),
            _FakeProc(222, ["serve/server.py", "--engine", "strata"], uid + 1),
            _FakeProc(rigstop._SELF_PID, ["serve/server.py", "--engine", "strata"], uid),
            _FakeProc(333, ["bash", "-c", "echo hi"], uid),
            _FakeProc(444, None, uid),
        ]
        with mock.patch.object(rigstop.psutil, "process_iter",
                               lambda attrs: iter(procs)):
            got = rigstop._matching_pids(rigstop.ENGINE_PATTERNS)
        self.assertEqual(got, [111])

    def test_unverifiable_owner_is_skipped(self):
        # pkill без root сигналит только процессы вызывающего; pid с
        # непроверяемым владельцем целью быть не может
        procs = [_FakeProc(555, ["x", "strata", "--serve"], 0, raise_uids=True)]
        with mock.patch.object(rigstop.psutil, "process_iter",
                               lambda attrs: iter(procs)):
            self.assertEqual(rigstop._matching_pids(rigstop.ENGINE_PATTERNS), [])

    def test_process_iter_failure_is_not_fatal(self):
        def boom(attrs):
            raise RuntimeError("psutil gone")
        with mock.patch.object(rigstop.psutil, "process_iter", boom):
            self.assertEqual(rigstop._matching_pids(rigstop.ENGINE_PATTERNS), [])


class PortHoldersTests(unittest.TestCase):
    def test_listen_only_own_user_not_self(self):
        uid = os.getuid()
        port = free_port()
        other = free_port()
        conns = [
            _FakeConn(port, "LISTEN", 100),
            _FakeConn(port, "LISTEN", rigstop._SELF_PID),
            _FakeConn(port, "ESTABLISHED", 101),
            _FakeConn(port, "LISTEN", None),
            _FakeConn(other, "LISTEN", 102),
        ]
        owners = {100: uid}

        def fake_process(pid):
            if pid in owners:
                return _FakeProc(pid, [], owners[pid])
            raise PermissionError("foreign pid")

        with mock.patch.object(rigstop.psutil, "net_connections",
                               lambda kind=None: conns), \
                mock.patch.object(rigstop.psutil, "Process", fake_process):
            got = rigstop._port_holders((port,))
        self.assertEqual(got[port], [100])

    def test_net_connections_failure_is_not_fatal(self):
        def boom(kind=None):
            raise RuntimeError("no permissions")
        port = free_port()
        with mock.patch.object(rigstop.psutil, "net_connections", boom):
            # отказ net_connections не роняет остановку: порты считаются
            # свободными (как и в паттерн-скане — шаг просто пропускается)
            self.assertEqual(rigstop._port_holders((port,)), {port: []})


class StopEngineTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa-rigstop-")
        self.dir = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def test_step_order_and_signals(self):
        port_a, port_b = free_port(), free_port()
        sigs = []
        pat_calls = []
        calls = {"a": 0}

        def fake_holders(ports):
            out = {int(p): [] for p in ports}
            for p in ports:
                if int(p) == port_a and calls["a"] < 2:
                    calls["a"] += 1
                    out[int(p)] = [7001]
            return out

        def fake_matching(patterns):
            pat_calls.append(tuple(patterns))
            return [8001]

        def fake_kill(pid, sig):
            sigs.append((pid, sig))

        sup_calls = []

        def fake_run(cmd, **kw):
            sup_calls.append((cmd, kw.get("cwd")))
            return subprocess.CompletedProcess(cmd, 0, "", "")

        (self.dir / "bin").mkdir()
        (self.dir / "bin" / "strata").write_text("#!/bin/sh\nexit 0\n")

        with mock.patch.object(rigstop, "_matching_pids", fake_matching), \
                mock.patch.object(rigstop, "_port_holders", fake_holders), \
                mock.patch.object(rigstop.os, "kill", fake_kill), \
                mock.patch.object(rigstop.subprocess, "run", fake_run):
            res = rigstop.stop_engine((port_a, port_b), self.dir,
                                      deadline=time.monotonic() + 30,
                                      _sleep=lambda s: None)

        self.assertTrue(res["ok"], res)
        self.assertFalse(res["timeout"])
        # шаг 1: supervisor, если бинарь на месте
        self.assertEqual(sup_calls[0][0],
                         [str(self.dir / "bin" / "strata"), "launch", "--stop"])
        self.assertEqual(sup_calls[0][1], str(self.dir))
        # шаг 2: ранний TERM сервящего паттерна; шаг 4: два раунда по всем
        self.assertEqual(pat_calls, [rigstop.ENGINE_PATTERNS[:1],
                                     rigstop.ENGINE_PATTERNS,
                                     rigstop.ENGINE_PATTERNS])
        # TERM+KILL сироты и TERM держателя порта
        self.assertIn((8001, signal.SIGTERM), sigs)
        self.assertIn((8001, signal.SIGKILL), sigs)
        self.assertIn((7001, signal.SIGTERM), sigs)
        self.assertNotIn((7001, signal.SIGKILL), sigs)  # успел уйти по TERM
        self.assertEqual(sorted(set(res["killed"])), [7001, 8001])

    def test_deadline_gives_timeout(self):
        with mock.patch.object(rigstop, "_matching_pids", lambda p: []), \
                mock.patch.object(rigstop, "_port_holders",
                                  lambda ports: {int(p): [] for p in ports}), \
                mock.patch.object(rigstop.os, "kill", lambda pid, sig: None):
            res = rigstop.stop_engine((free_port(),), self.dir,
                                      deadline=time.monotonic() - 1,
                                      _sleep=lambda s: None)
        self.assertFalse(res["ok"])
        self.assertTrue(res["timeout"])

    def test_port_still_held_is_not_ok(self):
        port = free_port()
        sigs = []

        def stuck(ports):
            return {int(p): [9001] for p in ports}

        with mock.patch.object(rigstop, "_matching_pids", lambda p: []), \
                mock.patch.object(rigstop, "_port_holders", stuck), \
                mock.patch.object(rigstop.os, "kill",
                                  lambda pid, sig: sigs.append((pid, sig))):
            res = rigstop.stop_engine((port,), self.dir,
                                      deadline=time.monotonic() + 0.5,
                                      _sleep=lambda s: None)
        self.assertFalse(res["ok"])
        self.assertFalse(res["timeout"])
        self.assertIn("still held", res["detail"])
        # держатель порта пережил раунды TERM — его добил KILL
        self.assertIn((9001, signal.SIGTERM), sigs)
        self.assertIn((9001, signal.SIGKILL), sigs)

    def test_dummy_listener_is_really_killed(self):
        # единственный сквозной случай: свой процесс, свой эфемерный порт,
        # паттерн-скан застаблен в пустой — на риге живой прод-движок
        port = free_port()
        dummy = subprocess.Popen(
            [sys.executable, "-c",
             "import socket, time;"
             "s = socket.socket();"
             "s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1);"
             f"s.bind(('127.0.0.1', {port}));"
             "s.listen(1);"
             "time.sleep(60)"],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            deadline = time.monotonic() + 5
            holders = {port: []}
            while time.monotonic() < deadline and not holders[port]:
                holders = rigstop._port_holders((port,))
                if not holders[port]:
                    time.sleep(0.1)
            self.assertEqual(holders[port], [dummy.pid],
                             "dummy listener not found via real psutil")
            with mock.patch.object(rigstop, "_matching_pids", lambda p: []):
                res = rigstop.stop_engine((port,), self.dir,
                                          deadline=time.monotonic() + 20,
                                          _sleep=lambda s: time.sleep(min(s, 0.05)))
            self.assertTrue(res["ok"], res)
            self.assertIn(dummy.pid, res["killed"])
            dummy.wait(timeout=5)
            self.assertNotEqual(dummy.returncode, 0)  # умер от сигнала
        finally:
            if dummy.poll() is None:
                dummy.kill()
                dummy.wait(timeout=5)


class NativeStopWiringTests(unittest.TestCase):
    """stop_model по встроенному пути — _run_capped/Popen и зонд движка
    полностью застаблены (дисциплина StopDuringLoadTests из qa2)."""

    def setUp(self):
        self.old = {"FAKE": config.FAKE, "STRATA_DIR": config.STRATA_DIR,
                    "STOP_SCRIPT": config.STOP_SCRIPT,
                    "ENGINE_PORT": config.ENGINE_PORT}
        self.tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa-stop-native-")
        self.root = Path(self.tmp.name)
        (self.root / "rig-stop.sh").write_text("#!/bin/sh\nexit 0\n")
        config.FAKE = False
        config.STRATA_DIR = self.root
        config.STOP_SCRIPT = ""
        config.ENGINE_PORT = free_port()
        self.native_calls = []
        self.run_calls = []
        self.marked = []
        self.native_result = {"ok": True, "timeout": False, "detail": "",
                              "killed": []}
        self.engine_state = {"up": True, "known": True, "reason": "ok",
                             "model_id": "A", "state": "loaded", "context": 1,
                             "parallel": 1, "port": 8080}
        self.patches = [
            mock.patch.object(strata, "find_model",
                              lambda mid: {"id": mid, "starter": "run-x.sh"}),
            mock.patch.object(strata.rigstop, "stop_engine", self._fake_native),
            # K3: the stop script runs through the bounded runner now; the
            # stub keeps this test at the stop_model wiring level.
            mock.patch.object(strata, "_run_capped", self._fake_capped),
            mock.patch.object(strata, "_engine_state_fresh",
                              lambda: dict(self.engine_state)),
            mock.patch.object(strata.lastmodel, "mark_stopped",
                              lambda mid: self.marked.append(mid)),
        ]
        for p in self.patches:
            p.start()
        with strata._ctl_lock:
            strata._starting.clear()
            strata._stopping.clear()
            strata._start_procs.clear()

    def tearDown(self):
        for p in reversed(self.patches):
            p.stop()
        for k, v in self.old.items():
            setattr(config, k, v)
        with strata._ctl_lock:
            strata._starting.clear()
            strata._stopping.clear()
            strata._start_procs.clear()
        self.tmp.cleanup()

    def _fake_native(self, **kw):
        self.native_calls.append(kw)
        return dict(self.native_result)

    def _fake_capped(self, cmd, **kw):
        self.run_calls.append(cmd)
        return 0, b""

    def _stop_loading(self, mid="B"):
        with strata._ctl_lock:
            strata._starting[mid] = time.monotonic()
        return strata.stop_model(mid)

    def test_native_stop_success_clears_guards_and_marks(self):
        res = self._stop_loading()
        self.assertTrue(res.get("ok"), res)
        self.assertEqual(len(self.native_calls), 1)
        self.assertEqual(self.native_calls[0]["ports"],
                         (config.ENGINE_PORT, rigstop.VISION_PORT))
        self.assertEqual(self.native_calls[0]["strata_dir"], config.STRATA_DIR)
        self.assertIn("deadline", self.native_calls[0])
        self.assertEqual(self.run_calls, [])
        self.assertEqual(self.marked, ["B"])
        with strata._ctl_lock:
            self.assertNotIn("B", strata._starting)
            self.assertEqual(strata._stopping, {})

    def test_native_failure_is_500_and_keeps_the_guard(self):
        self.native_result = {"ok": False, "timeout": False,
                              "detail": "port still held", "killed": []}
        res = self._stop_loading()
        self.assertEqual(res.get("code"), 500, res)
        self.assertIn("port still held", res.get("error", ""))
        with strata._ctl_lock:
            # движок достоверно живёт (A отвечает) — guard загрузки держим
            self.assertIn("B", strata._starting)

    def test_native_timeout_with_confirmed_down_is_ok(self):
        self.native_result = {"ok": False, "timeout": True, "detail": "d",
                              "killed": []}
        self.engine_state = {"up": False, "known": True, "reason": "down",
                             "model_id": "", "state": "down", "context": 0,
                             "parallel": 0, "port": config.ENGINE_PORT}
        res = self._stop_loading()
        self.assertTrue(res.get("ok"), res)
        self.assertEqual(self.marked, ["B"])
        with strata._ctl_lock:
            self.assertNotIn("B", strata._starting)

    def test_native_timeout_with_unknown_engine_is_503(self):
        self.native_result = {"ok": False, "timeout": True, "detail": "d",
                              "killed": []}
        self.engine_state = {"up": False, "known": False, "reason": "timeout",
                             "model_id": "", "state": "", "context": 0,
                             "parallel": 0, "port": config.ENGINE_PORT}
        res = self._stop_loading()
        self.assertEqual(res.get("code"), 503, res)

    def test_script_path_is_untouched_when_configured(self):
        config.STOP_SCRIPT = "rig-stop.sh"
        res = self._stop_loading()
        self.assertTrue(res.get("ok"), res)
        self.assertEqual(self.native_calls, [])
        self.assertEqual(len(self.run_calls), 1)
        self.assertEqual(self.run_calls[0][:2],
                         ["bash", str(self.root / "rig-stop.sh")])

    def test_missing_script_is_500(self):
        config.STOP_SCRIPT = "no-such-stop.sh"
        with strata._ctl_lock:
            strata._starting["B"] = time.monotonic()
        res = strata.stop_model("B")
        self.assertEqual(res.get("code"), 500, res)
        self.assertIn("stop script missing", res.get("error", ""))
        self.assertEqual(self.native_calls, [])


class ConfigDefaultTests(unittest.TestCase):
    def test_stop_script_default_is_empty(self):
        env = {k: v for k, v in os.environ.items()
               if k != "RIG_WEB_STOP_SCRIPT"}
        proc = subprocess.run(
            [sys.executable, "-c",
             "import config; print(repr(config.STOP_SCRIPT))"],
            cwd=str(Path(strata.__file__).resolve().parent), env=env,
            capture_output=True, text=True, timeout=30)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(proc.stdout.strip(), "''")


if __name__ == "__main__":
    unittest.main()
