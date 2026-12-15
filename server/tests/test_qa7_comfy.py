#!/usr/bin/env python3
"""QA-7: ComfyUI unit rewrite safety, scheduled stage flush, mirror writer ids.

Covers the audit fixes (B3/B4/COMFY-6):
* set_devices() backs the unit up before rewriting it, checks daemon-reload
  and rolls back from the backup when the change cannot be completed; the
  --cuda-device addition lands on the main.py ExecStart line only.
* The stage log flushes on a schedule from the mirror poll (the tab may be
  closed while the runs go on), and an interval evicted from _STAGE_OPEN is
  logged instead of vanishing without a trace.
* The progress node's writer id carries a random token (a pid reused within
  the same second must not read as "the same writer"), and a mirror write
  failure is counted and logged throttled instead of passing silently.
* The poll warns (throttled) about a seq gap between rings of the same
  writer — events the ring evicted before rig-web read them.

No real systemd, no real sudo, no real nvidia-smi: UNIT_PATH points at a
temporary file, _systemctl/action/_gpu_info are mocked, and the journal is
sandboxed (harness.usage_sandbox).
"""
import importlib.util
import io
import json
import os
import shutil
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

from harness import usage_sandbox  # noqa: E402

NODE_PATH = (_bootstrap.SERVER_DIR.parent / "deploy"
             / "comfyui-progress-node" / "__init__.py")


class SetDevicesTests(unittest.TestCase):
    """set_devices on a temporary «unit»: rewrite, backup, rollback."""

    UNIT = """\
[Unit]
Description=ComfyUI daemon

[Service]
# a comment mentioning main.py must never be rewritten
ExecStart=/opt/ComfyUI/venv/bin/python main.py --listen 0.0.0.0

[Install]
WantedBy=multi-user.target
"""

    UNIT_PINNED = """\
[Unit]
Description=ComfyUI daemon

[Service]
ExecStart=/opt/ComfyUI/main.py --listen 0.0.0.0 --cuda-device 0,1 --default-device 1
Environment=CUDA_VISIBLE_DEVICES=GPU-aaa,GPU-bbb

[Install]
WantedBy=multi-user.target
"""

    UNIT_NO_EXECSTART = """\
[Unit]
Description=ComfyUI daemon

[Service]
# main.py lives in a comment only; there is no ExecStart to extend
"""

    GPU_MAP = {0: {"uuid": "GPU-aaa", "name": "Card A"},
               1: {"uuid": "GPU-bbb", "name": "Card B"}}

    def setUp(self):
        import comfy
        import comfy_unit
        self.comfy = comfy
        self.tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa7-unit-")
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.unit = self.root / "comfyui.service"
        self.bak = self.root / "comfyui.service.rigweb-bak"
        self.unit.write_text(self.UNIT, encoding="utf-8")
        self.systemctl_calls: list = []
        self.action_calls: list = []
        self.cp_calls: list = []
        self.reload_fail = False
        self.action_fail = None
        self.fail_backup = False
        self.fail_write = False

        def fake_systemctl(*args, **kwargs):
            self.systemctl_calls.append(list(args))
            if args and args[0] == "daemon-reload" and self.reload_fail:
                return subprocess.CompletedProcess(
                    args, 1, "", "reload boom")
            return subprocess.CompletedProcess(args, 0, "", "")

        def fake_action(what):
            self.action_calls.append(what)
            if self.action_fail:
                raise RuntimeError(self.action_fail)
            return "active"

        def fake_run(cmd, *a, **kw):
            cmd = [str(c) for c in cmd]
            self.cp_calls.append(cmd)
            if cmd[:3] == ["sudo", "-n", "cp"]:
                src, dst = cmd[-2], cmd[-1]
                if dst == str(self.bak) and self.fail_backup:
                    return subprocess.CompletedProcess(
                        cmd, 1, "", "backup denied")
                if (dst == str(self.unit) and self.fail_write
                        and src != str(self.bak)):
                    return subprocess.CompletedProcess(
                        cmd, 1, "", "write denied")
                shutil.copyfile(src, dst)
                return subprocess.CompletedProcess(cmd, 0, "", "")
            raise AssertionError(f"unexpected subprocess command: {cmd}")

        # comfy_unit owns the unit logic after the split: _systemctl/action/
        # _gpu_info are resolved in comfy_unit's namespace (set_devices and
        # _rollback_unit call them there). UNIT_PATH and subprocess.run keep
        # their targets: the facade owns UNIT_PATH, and comfy.subprocess is
        # the subprocess module itself (the patch is global to it).
        for patch in (
            mock.patch.object(comfy, "UNIT_PATH", self.unit),
            mock.patch.object(comfy_unit, "_systemctl", fake_systemctl),
            mock.patch.object(comfy_unit, "action", fake_action),
            mock.patch.object(comfy_unit, "_gpu_info", lambda: dict(self.GPU_MAP)),
            mock.patch.object(comfy.subprocess, "run", fake_run),
        ):
            patch.start()
            self.addCleanup(patch.stop)

    def test_cuda_device_added_only_on_the_execstart_line(self):
        self.comfy.set_devices([], None)
        text = self.unit.read_text(encoding="utf-8")
        exec_line = next(l for l in text.splitlines()
                         if l.startswith("ExecStart="))
        self.assertTrue(exec_line.endswith("--listen 0.0.0.0 --cuda-device all"),
                        exec_line)
        # B3: the comment mentioning main.py must survive untouched — the
        # old bare "main.py" search would have extended it instead
        comment = next(l for l in text.splitlines() if l.startswith("#"))
        self.assertEqual(comment,
                         "# a comment mentioning main.py must never be rewritten")
        self.assertEqual(self.action_calls, ["restart"])
        self.assertEqual(self.systemctl_calls, [["daemon-reload"]])
        # B3: the previous text is kept next to the file
        self.assertEqual(self.bak.read_text(encoding="utf-8"), self.UNIT)

    def test_existing_cuda_device_and_default_device_converge(self):
        self.unit.write_text(self.UNIT_PINNED, encoding="utf-8")
        self.comfy.set_devices([], None)
        text = self.unit.read_text(encoding="utf-8")
        self.assertIn("main.py --listen 0.0.0.0 --cuda-device all", text)
        self.assertNotIn("--default-device", text)
        # an empty selection removes a live pin («all cards», out of the box)
        self.assertNotIn("CUDA_VISIBLE_DEVICES", text)
        self.assertEqual(self.action_calls, ["restart"])

    def test_devices_are_pinned_by_uuid_default_first(self):
        self.comfy.set_devices([0, 1], default=1)
        text = self.unit.read_text(encoding="utf-8")
        lines = text.splitlines()
        i = next(k for k, l in enumerate(lines) if l.startswith("ExecStart="))
        self.assertEqual(lines[i + 1],
                         "Environment=CUDA_VISIBLE_DEVICES=GPU-bbb,GPU-aaa")

    def test_default_outside_the_list_is_tolerated(self):
        # app.py validates this (its zone); set_devices only raises when a
        # card has no UUID — the order simply stays as given
        self.comfy.set_devices([0, 1], default=5)
        text = self.unit.read_text(encoding="utf-8")
        self.assertIn("Environment=CUDA_VISIBLE_DEVICES=GPU-aaa,GPU-bbb", text)

    def test_missing_uuid_raises_and_leaves_the_unit_alone(self):
        with self.assertRaises(RuntimeError) as ctx:
            self.comfy.set_devices([7])
        self.assertIn("нет UUID", str(ctx.exception))
        self.assertEqual(self.unit.read_text(encoding="utf-8"), self.UNIT)
        self.assertEqual(self.cp_calls, [])
        self.assertEqual(self.action_calls, [])

    def test_no_main_py_execstart_raises(self):
        self.unit.write_text(self.UNIT_NO_EXECSTART, encoding="utf-8")
        with self.assertRaises(RuntimeError) as ctx:
            self.comfy.set_devices([], None)
        self.assertIn("no main.py ExecStart", str(ctx.exception))
        self.assertEqual(self.unit.read_text(encoding="utf-8"),
                         self.UNIT_NO_EXECSTART)

    def test_reload_failure_restores_the_backup(self):
        self.reload_fail = True
        with self.assertRaises(RuntimeError) as ctx:
            self.comfy.set_devices([], None)
        msg = str(ctx.exception)
        self.assertIn("reload boom", msg)
        self.assertIn("восстановлен из бэкапа", msg)
        # B3: the unit is back to its previous text
        self.assertEqual(self.unit.read_text(encoding="utf-8"), self.UNIT)
        # the rollback reloaded systemd once more
        self.assertEqual(self.systemctl_calls,
                         [["daemon-reload"], ["daemon-reload"]])
        self.assertEqual(self.action_calls, [])

    def test_restart_failure_rolls_back_from_the_backup(self):
        self.action_fail = "restart boom"
        with self.assertRaises(RuntimeError) as ctx:
            self.comfy.set_devices([], None)
        msg = str(ctx.exception)
        self.assertIn("restart boom", msg)
        self.assertIn("юнит восстановлен из бэкапа, "
                      "ComfyUI работает на старой конфигурации карт", msg)
        self.assertEqual(self.unit.read_text(encoding="utf-8"), self.UNIT)
        self.assertEqual(self.action_calls, ["restart"])
        self.assertEqual(self.systemctl_calls,
                         [["daemon-reload"], ["daemon-reload"]])

    def test_empty_selection_without_a_pin_is_idempotent(self):
        # a pin that was never set: the removal regex matches nothing and the
        # unit still converges to «all cards» — no crash, restart still runs
        self.comfy.set_devices([], None)
        self.comfy.set_devices([], None)
        text = self.unit.read_text(encoding="utf-8")
        self.assertEqual(text.count("--cuda-device all"), 1)
        self.assertNotIn("CUDA_VISIBLE_DEVICES", text)
        self.assertEqual(self.action_calls, ["restart", "restart"])

    def test_unit_write_failure_raises_and_leaves_the_unit_alone(self):
        self.fail_write = True
        with self.assertRaises(RuntimeError) as ctx:
            self.comfy.set_devices([], None)
        self.assertIn("write denied", str(ctx.exception))
        self.assertEqual(self.unit.read_text(encoding="utf-8"), self.UNIT)
        self.assertEqual(self.action_calls, [])

    def test_backup_failure_is_a_warning_not_fatal(self):
        self.fail_backup = True
        with self.assertLogs("rig-web.comfy", level="WARNING") as ctx:
            self.comfy.set_devices([], None)
        self.assertTrue(any("backup failed" in m for m in ctx.output),
                        ctx.output)
        self.assertIn("--cuda-device all", self.unit.read_text(encoding="utf-8"))
        self.assertEqual(self.action_calls, ["restart"])


class _ComfySandboxCase(unittest.TestCase):
    """comfy on a temporary journal: the mirror reader state is reset per
    test, and every module global a test moves is restored afterwards."""

    def setUp(self):
        self.usage_cm = usage_sandbox()
        self.usage, self.root = self.usage_cm.__enter__()
        import comfy
        import comfy_http
        self.comfy = comfy
        self.path = self.root / "comfy-progress.json"
        self._stamp = time.time_ns()
        names = ("_PROGRESS_FILE", "_mirror_mtime_ns", "_mirror_seq",
                 "_mirror_writer", "_mirror_saved", "_mirror_saved_path",
                 "_mirror_persisted", "_mirror_meta_loaded", "_mirror_present",
                 "_gap_log_at", "_last_stage_flush",
                 "_LAST_PROMPT", "_LAST_MODEL", "_LAST_MODEL_SAVED",
                 "_STAGE_LOADED", "_STAGE_BASE", "_STAGE_SAVED")
        self.saved = {n: getattr(comfy, n) for n in names
                      if hasattr(comfy, n)}
        self.saved_log = list(comfy._STAGE_LOG)
        self.saved_open = dict(comfy._STAGE_OPEN)
        self.saved_progress = dict(comfy._PROGRESS)
        self.saved_nodes = dict(comfy._NODE_CLASSES)
        self.saved_models = dict(comfy._RUN_MODELS)
        self.saved_seen = set(comfy._PROMPT_SEEN)
        # the prompt resolver lives in comfy_http after the split; _note_stage
        # (comfy_stages) resolves _ensure_prompt there
        self.ensure_patch = mock.patch.object(comfy_http, "_ensure_prompt",
                                              lambda _pid: None)
        self.ensure_patch.start()
        self._reset_reader()

    def tearDown(self):
        c = self.comfy
        self.ensure_patch.stop()
        for key, value in self.saved.items():
            setattr(c, key, value)
        c._PROGRESS.clear()
        c._PROGRESS.update(self.saved_progress)
        c._NODE_CLASSES.clear()
        c._NODE_CLASSES.update(self.saved_nodes)
        c._RUN_MODELS.clear()
        c._RUN_MODELS.update(self.saved_models)
        c._PROMPT_SEEN.clear()
        c._PROMPT_SEEN.update(self.saved_seen)
        c._STAGE_LOG.clear()
        c._STAGE_LOG.extend(self.saved_log)
        c._STAGE_OPEN.clear()
        c._STAGE_OPEN.update(self.saved_open)
        self.usage_cm.__exit__(None, None, None)

    def _reset_reader(self):
        c = self.comfy
        c._PROGRESS_FILE = str(self.path)
        c._mirror_mtime_ns = 0
        c._mirror_seq = 0
        c._mirror_writer = None
        c._mirror_saved = None
        c._mirror_saved_path = None
        c._mirror_persisted = None
        c._mirror_meta_loaded = False
        c._mirror_present = False
        c._gap_log_at = 0.0
        # keep the scheduled flush out of the way unless a test asks for it
        c._last_stage_flush = time.time()
        c._LAST_PROMPT = None
        c._PROGRESS.clear()
        c._PROGRESS.update({"state": "idle", "prompt_id": None, "node": None,
                            "value": 0, "max": 0, "pct": None, "updated": 0.0,
                            "status_updated": 0.0, "link": "down"})
        c._NODE_CLASSES.clear()
        c._NODE_CLASSES["p1"] = {"1": "KSampler"}
        c._NODE_CLASSES["p2"] = {"1": "KSampler"}
        c._RUN_MODELS.clear()
        c._RUN_MODELS.update({"p1": "model.safetensors",
                              "p2": "model.safetensors"})
        c._PROMPT_SEEN.clear()
        c._PROMPT_SEEN.update({"p1", "p2"})
        c._STAGE_LOG.clear()
        c._STAGE_OPEN.clear()

    def _write(self, payload: dict):
        self.path.write_text(json.dumps(payload), encoding="utf-8")
        # Filesystems with coarse mtime need a visible change.
        self._stamp += 1_000_000
        os.utime(self.path, ns=(self._stamp, self._stamp))

    def _events(self, writer: str, pid: str, seqs=(1, 2, 3, 4)) -> dict:
        now = time.time() - 10
        specs = [
            ("execution_start", {"prompt_id": pid}),
            ("executing", {"prompt_id": pid, "node": "1"}),
            ("progress", {"prompt_id": pid, "node": "1", "value": 2,
                          "max": 4}),
            ("execution_success", {"prompt_id": pid}),
        ]
        events = [{"seq": seq, "type": typ, "data": data, "ts": now + i}
                  for i, (seq, (typ, data)) in enumerate(zip(seqs, specs))]
        return {"writer": writer, "seq": events[-1]["seq"], "events": events}


class StageFlushTests(_ComfySandboxCase):
    """The stage log must reach the journal without the tab polling status()."""

    def test_scheduled_flush_persists_the_stage_log(self):
        c = self.comfy
        now = time.time()
        c._STAGE_LOG.append({"prompt_id": "old-run", "node": "1",
                             "model": "m-test", "stage": "KSampler",
                             "start": now - 5.0, "end": now, "dur": 5.0})
        # within the interval: the log waits
        c._maybe_flush_stages(now=now + 10)
        self.assertEqual(len(c._STAGE_LOG), 1)
        # once the interval elapsed: merged into the journal
        c._maybe_flush_stages(now=now + c._STAGE_FLUSH_SEC + 1)
        self.assertEqual(len(c._STAGE_LOG), 0)
        rows = {(r["model"], r["stage"]): r
                for r in self.usage.load_comfy_stage_times()}
        self.assertIn(("m-test", "KSampler"), rows)
        self.assertEqual(rows[("m-test", "KSampler")]["runs"], 1)

    def test_poll_flushes_the_log_once_the_interval_elapsed(self):
        c = self.comfy
        now = time.time()
        c._STAGE_LOG.append({"prompt_id": "old-run", "node": "1",
                             "model": "m-test", "stage": "KSampler",
                             "start": now - 5.0, "end": now, "dur": 5.0})
        # the tab is closed: the mirror poll is the only flush left
        c._last_stage_flush = now
        self._write({"writer": "w1", "seq": 1,
                     "events": [{"seq": 1, "type": "status", "data": {}}]})
        c.poll_progress_file()
        self.assertEqual(len(c._STAGE_LOG), 1)  # still within the interval
        self.assertEqual(self.usage.load_comfy_stage_times(), [])
        # the interval elapsed — the next tick persists the log even when the
        # mirror file itself did not change
        c._last_stage_flush = time.time() - c._STAGE_FLUSH_SEC - 1
        c.poll_progress_file()
        self.assertEqual(len(c._STAGE_LOG), 0)
        rows = {(r["model"], r["stage"])
                for r in self.usage.load_comfy_stage_times()}
        self.assertIn(("m-test", "KSampler"), rows)

    def test_evicted_open_interval_is_logged_not_dropped(self):
        c = self.comfy
        now = time.time()
        # the cap keeps only the most recent prompts open; the oldest must
        # not vanish without a trace (a silent pop used to swallow it)
        for i in range(9):
            c._STAGE_OPEN[f"old{i}"] = {"node": "1", "stage": "KSampler",
                                        "model": "m-old",
                                        "start": now - 100.0}
        with c._nodes_lock:
            c._NODE_CLASSES["p-new"] = {"2": "VAEDecode"}
            c._RUN_MODELS["p-new"] = "m-new"
        with c._progress_lock:
            c._PROGRESS.update(state="running", prompt_id="p-new", node="2")
        c._note_stage(ts=now)
        self.assertEqual(len(c._STAGE_LOG), 1)
        entry = c._STAGE_LOG[0]
        self.assertEqual(entry["prompt_id"], "old0")
        self.assertEqual(entry["stage"], "KSampler")
        self.assertEqual(entry["model"], "m-old")
        self.assertEqual(entry["end"], now)
        self.assertAlmostEqual(entry["dur"], 100.0, places=3)
        self.assertNotIn("old0", c._STAGE_OPEN)
        self.assertIn("p-new", c._STAGE_OPEN)

    def test_replaced_interval_is_logged_once_at_the_cap(self):
        c = self.comfy
        now = time.time()
        with c._nodes_lock:
            c._NODE_CLASSES["p1"] = {"1": "KSampler", "2": "VAEDecode"}
            c._RUN_MODELS["p1"] = "m"
        # p1 opens first, then the dict is filled to the cap: when p1 moves
        # to another node, its closed interval must be logged exactly once —
        # the eviction loop must not see the entry it replaced a moment ago
        c._STAGE_OPEN["p1"] = {"node": "1", "stage": "KSampler",
                               "model": "m", "start": now - 10.0}
        for i in range(8):
            c._STAGE_OPEN[f"old{i}"] = {"node": "1", "stage": "KSampler",
                                        "model": "m", "start": now - 10.0}
        with c._progress_lock:
            c._PROGRESS.update(state="running", prompt_id="p1", node="2")
        c._note_stage(ts=now)
        p1_entries = [e for e in c._STAGE_LOG if e["prompt_id"] == "p1"]
        self.assertEqual(len(p1_entries), 1)
        self.assertEqual(p1_entries[0]["stage"], "KSampler")
        # nothing was evicted: p1's slot was reused, not added
        self.assertIn("old0", c._STAGE_OPEN)
        self.assertEqual(c._STAGE_OPEN["p1"]["node"], "2")


class MirrorSeqGapTests(_ComfySandboxCase):
    """Reader-side mirror semantics: seq-gap warnings and writer identity."""

    def test_seq_gap_warns_once_for_the_same_writer(self):
        c = self.comfy
        self._write({"writer": "w1", "seq": 5,
                     "events": [{"seq": i, "type": "status", "data": {}}
                                for i in range(1, 6)]})
        c.poll_progress_file()
        self.assertEqual(c._mirror_seq, 5)

        # events 6..9 were evicted from the ring before the next poll
        with self.assertLogs("rig-web.comfy", level="WARNING") as ctx:
            self._write({"writer": "w1", "seq": 12,
                         "events": [{"seq": i, "type": "status", "data": {}}
                                    for i in range(10, 13)]})
            c.poll_progress_file()
        self.assertEqual(len(ctx.output), 1)
        self.assertIn("seq gap", ctx.output[0])
        self.assertIn("6..9", ctx.output[0])
        self.assertEqual(c._mirror_seq, 12)

        # the next gap within the throttle window must not log again
        with self.assertNoLogs("rig-web.comfy", level="WARNING"):
            self._write({"writer": "w1", "seq": 20,
                         "events": [{"seq": i, "type": "status", "data": {}}
                                    for i in range(18, 21)]})
            c.poll_progress_file()
        self.assertEqual(c._mirror_seq, 20)

    def test_writer_change_resets_the_high_water_without_a_warning(self):
        # a new writer legitimately restarts seq — that is not a ring loss
        c = self.comfy
        self._write({"writer": "w1", "seq": 9,
                     "events": [{"seq": i, "type": "status", "data": {}}
                                for i in range(1, 10)]})
        c.poll_progress_file()
        with self.assertNoLogs("rig-web.comfy", level="WARNING"):
            self._write({"writer": "w2", "seq": 3,
                         "events": [{"seq": i, "type": "status", "data": {}}
                                    for i in range(1, 4)]})
            c.poll_progress_file()
        self.assertEqual(c._mirror_seq, 3)
        self.assertEqual(c._mirror_writer, "w2")

    def test_token_only_writer_change_is_a_new_writer(self):
        # pid reuse within the same second: the old "<pid>-<epoch>" writer id
        # would collide; the token makes the fresh process a new writer whose
        # seq starts from zero instead of being blocked by the old high-water
        c = self.comfy
        self._write(self._events("1-100-aaaa1111", "p1"))
        c.poll_progress_file()
        self.assertGreaterEqual(len(c._STAGE_LOG), 1)

        # a rig-web restart: the reader reloads the persisted high-water
        self._reset_reader()
        self._write(self._events("1-100-bbbb2222", "p2"))
        c.poll_progress_file()
        fresh = [e for e in c._STAGE_LOG if e["prompt_id"] == "p2"]
        self.assertGreaterEqual(len(fresh), 1)
        self.assertEqual(c._mirror_writer, "1-100-bbbb2222")

    def test_same_writer_replay_stays_suppressed(self):
        # the token must not weaken the replay protection: the same writer
        # re-sending its ring after a reader restart adds nothing
        c = self.comfy
        payload = self._events("1-100-aaaa1111", "p1")
        self._write(payload)
        c.poll_progress_file()
        self.assertGreaterEqual(len(c._STAGE_LOG), 1)

        self._reset_reader()
        self._write(payload)
        c.poll_progress_file()
        self.assertEqual(len(c._STAGE_LOG), 0)


class FakePromptServer:
    calls: list = []
    result = "original-result"

    def send_sync(self, event, data, *args, **kwargs):
        type(self).calls.append((event, data, args, kwargs))
        return type(self).result


class MirrorWriterIdTests(unittest.TestCase):
    """The progress node's writer id and mirror-write isolation."""

    _import_seq = 0

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa7-node-")
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.mirror = self.root / "progress.json"
        FakePromptServer.calls = []
        fake_server = types.ModuleType("server")
        fake_server.PromptServer = FakePromptServer
        modules = mock.patch.dict(sys.modules, {"server": fake_server})
        modules.start()
        self.addCleanup(modules.stop)
        env = mock.patch.dict(os.environ,
                              {"RIGWEB_COMFY_PROGRESS": str(self.mirror)})
        env.start()
        self.addCleanup(env.stop)

    def _import(self):
        type(self)._import_seq += 1
        name = f"rigweb_progress_qa7_{type(self)._import_seq}"
        spec = importlib.util.spec_from_file_location(name, NODE_PATH)
        module = importlib.util.module_from_spec(spec)
        sys.modules[name] = module
        try:
            spec.loader.exec_module(module)  # type: ignore[union-attr]
        except Exception:
            sys.modules.pop(name, None)
            raise
        self.addCleanup(lambda: sys.modules.pop(name, None))
        return module

    def test_writer_id_carries_a_random_token(self):
        node = self._import()
        self.assertRegex(node.WRITER, r"^\d+-\d+-[0-9a-f]{8}$")

    def test_same_pid_and_epoch_still_yield_different_writers(self):
        # pid reuse within the same second: without the token both processes
        # would carry the very same writer id
        with mock.patch("os.getpid", return_value=4321), \
                mock.patch("time.time", return_value=1700000000.0):
            first = self._import()
            second = self._import()
        self.assertEqual(first.WRITER.rsplit("-", 1)[0], "4321-1700000000")
        self.assertEqual(second.WRITER.rsplit("-", 1)[0], "4321-1700000000")
        self.assertNotEqual(first.WRITER, second.WRITER)

    def test_write_failure_is_counted_logged_and_never_raised(self):
        node = self._import()
        node.MIRROR = str(self.root / "no-such-dir" / "progress.json")
        err = io.StringIO()
        with mock.patch.object(sys, "stderr", err):
            node._write_snapshot({"writer": "w", "seq": 1, "events": []})
            self.assertEqual(node._write_errors, 1)
            # throttled: the second failure counts but does not log again
            node._write_snapshot({"writer": "w", "seq": 2, "events": []})
            self.assertEqual(node._write_errors, 2)
        self.assertEqual(err.getvalue().count("mirror write failed"), 1)
        self.assertIn("rigweb_progress", err.getvalue())

    def test_send_sync_survives_a_dead_mirror(self):
        node = self._import()
        node.MIRROR = str(self.root / "no-such-dir" / "progress.json")
        server = FakePromptServer()
        err = io.StringIO()
        with mock.patch.object(sys, "stderr", err):
            self.assertEqual(
                server.send_sync("progress", {"prompt_id": "p", "value": 1,
                                              "max": 2}),
                "original-result")
            # the synchronous flush must swallow the write failure too
            node._flush_mirror()
        self.assertGreaterEqual(node._write_errors, 1)
        self.assertEqual(len(FakePromptServer.calls), 1)


if __name__ == "__main__":
    unittest.main(verbosity=2)
