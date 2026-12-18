#!/usr/bin/env python3
"""ComfyUI: unit rewrite safety, scheduled stage flush, mirror writer ids.

set_devices() backs the unit up before rewriting it and rolls back when the
change cannot be completed; the whole operation is serialized; the stage log
flushes on a schedule from the mirror poll; the progress node's writer id
carries a random token; the poll warns about seq gaps and skips broken
events; WS frames are deduplicated by seq.

No real systemd, no real sudo, no real nvidia-smi: UNIT_PATH points at a
temporary file, _systemctl/action/_gpu_info are mocked, and the journal is
sandboxed (harness.usage_sandbox).
"""
import asyncio
import contextlib
import importlib.util
import io
import json
import os
import shutil
import subprocess
import sys
import tempfile
import threading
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

    UNIT_SPACED_CUDA = """\
[Unit]
Description=ComfyUI daemon

[Service]
# a hand-edited unit may spell the list with spaces after the commas
ExecStart=/opt/ComfyUI/venv/bin/python main.py --listen 0.0.0.0 --cuda-device 0, 1 --default-device 1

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
        self.action_fail_once = None
        # what fake_action reports after a successful systemctl run
        self.action_result = "active"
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
            if self.action_fail_once:
                msg = self.action_fail_once
                self.action_fail_once = None  # only the first attempt fails
                raise RuntimeError(msg)
            if self.action_fail:
                raise RuntimeError(self.action_fail)
            return self.action_result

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

        # comfy_unit owns the unit logic: patch _systemctl/action/_gpu_info
        # in comfy_unit's namespace; UNIT_PATH stays on the facade, and
        # comfy.subprocess is the subprocess module itself (the patch is
        # global to it)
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
        # the comment mentioning main.py must survive untouched — a bare
        # "main.py" search would extend it instead
        comment = next(l for l in text.splitlines() if l.startswith("#"))
        self.assertEqual(comment,
                         "# a comment mentioning main.py must never be rewritten")
        self.assertEqual(self.action_calls, ["restart"])
        self.assertEqual(self.systemctl_calls, [["daemon-reload"]])
        # the previous text is kept next to the file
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
        self.assertIn("no UUID", str(ctx.exception))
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
        self.assertIn("restored from backup", msg)
        # the unit is back to its previous text
        self.assertEqual(self.unit.read_text(encoding="utf-8"), self.UNIT)
        # the rollback reloaded systemd once more
        self.assertEqual(self.systemctl_calls,
                         [["daemon-reload"], ["daemon-reload"]])
        self.assertEqual(self.action_calls, [])

    def test_restart_failure_rolls_back_from_the_backup(self):
        # the failed restart left the daemon down: the rollback retries the
        # restart, and when even the retry fails the message says so
        self.action_fail = "restart boom"
        with self.assertRaises(RuntimeError) as ctx:
            self.comfy.set_devices([], None)
        msg = str(ctx.exception)
        self.assertIn("restart boom", msg)
        self.assertIn("unit restored from backup, but ComfyUI did not come "
                      "up after the retried restart (restart boom) — manual "
                      "intervention needed", msg)
        self.assertEqual(self.unit.read_text(encoding="utf-8"), self.UNIT)
        # the rollback retried the restart once
        self.assertEqual(self.action_calls, ["restart", "restart"])
        self.assertEqual(self.systemctl_calls,
                         [["daemon-reload"], ["daemon-reload"]])

    def test_restart_failure_rollback_recovers_when_the_retry_works(self):
        # restore + daemon-reload + restart retry; when the retry brings the
        # daemon up, the message reports the actual outcome (the device
        # change itself still failed — the operation stays an error)
        self.action_fail_once = "restart boom"
        with self.assertRaises(RuntimeError) as ctx:
            self.comfy.set_devices([], None)
        msg = str(ctx.exception)
        self.assertIn("restart boom", msg)
        self.assertIn("unit restored from backup, ComfyUI restarted on the "
                      "previous card configuration", msg)
        self.assertEqual(self.unit.read_text(encoding="utf-8"), self.UNIT)
        self.assertEqual(self.action_calls, ["restart", "restart"])

    def test_concurrent_set_devices_is_serialized(self):
        # two concurrent POSTs must not interleave their read-modify-write:
        # the whole operation runs under _device_lock, so only one call is
        # inside the critical section
        import comfy_unit
        real_backup = comfy_unit._backup_unit
        guard = threading.Lock()
        state = {"inflight": 0, "peak": 0}

        def counted_backup(bak):
            with guard:
                state["inflight"] += 1
                state["peak"] = max(state["peak"], state["inflight"])
            # widen the window: without the lock the two calls overlap here
            time.sleep(0.05)
            try:
                return real_backup(bak)
            finally:
                with guard:
                    state["inflight"] -= 1

        errors: list = []

        def worker():
            try:
                self.comfy.set_devices([0], None)
            except Exception as exc:  # noqa: BLE001 - reported below
                errors.append(exc)

        with mock.patch.object(comfy_unit, "_backup_unit", counted_backup):
            threads = [threading.Thread(target=worker) for _ in range(2)]
            for t in threads:
                t.start()
            for t in threads:
                t.join(10)
            self.assertFalse(any(t.is_alive() for t in threads))
        self.assertEqual(errors, [])
        self.assertEqual(state["peak"], 1)

    def test_spaced_cuda_device_list_is_read_whole(self):
        # a hand-edited unit may spell the list «0, 1»; the reader must not
        # stop at the first comma and silently lose the second card
        import comfy_unit
        self.unit.write_text(self.UNIT_SPACED_CUDA, encoding="utf-8")
        self.assertEqual(comfy_unit.unit_devices(), [0, 1])
        self.assertEqual(comfy_unit.unit_default_device(), 1)

    def test_spaced_cuda_device_list_is_replaced_whole(self):
        # the rewrite must consume the whole list — a partial match would
        # leave the tail behind («--cuda-device all 1»)
        self.unit.write_text(self.UNIT_SPACED_CUDA, encoding="utf-8")
        self.comfy.set_devices([], None)
        text = self.unit.read_text(encoding="utf-8")
        self.assertIn("main.py --listen 0.0.0.0 --cuda-device all", text)
        self.assertNotIn("all 1", text)

    def test_three_card_comma_list_is_read_and_replaced_whole(self):
        import comfy_unit
        self.unit.write_text(
            "[Service]\nExecStart=/opt/ComfyUI/main.py "
            "--cuda-device 0,1,2 --default-device 2\n",
            encoding="utf-8")
        self.assertEqual(comfy_unit.unit_devices(), [0, 1, 2])
        self.assertEqual(comfy_unit.unit_default_device(), 2)
        self.comfy.set_devices([], None)
        text = self.unit.read_text(encoding="utf-8")
        self.assertIn("--cuda-device all\n", text)
        self.assertNotIn("all,", text)
        self.assertNotIn("--default-device", text)

    def test_four_card_spaced_list_is_read_and_replaced_whole(self):
        import comfy_unit
        self.unit.write_text(
            "[Service]\nExecStart=/opt/ComfyUI/main.py "
            "--cuda-device 0, 1, 2, 3 --default-device 3\n",
            encoding="utf-8")
        self.assertEqual(comfy_unit.unit_devices(), [0, 1, 2, 3])
        self.assertEqual(comfy_unit.unit_default_device(), 3)
        self.comfy.set_devices([], None)
        text = self.unit.read_text(encoding="utf-8")
        self.assertIn("--cuda-device all\n", text)
        self.assertNotIn("all,", text)
        self.assertNotIn("all 1", text)
        self.assertNotIn("--default-device", text)

    def test_space_separated_card_list_is_replaced_whole(self):
        import comfy_unit
        self.unit.write_text(
            "[Service]\nExecStart=/opt/ComfyUI/main.py "
            "--cuda-device 0 1 2 3\n",
            encoding="utf-8")
        self.assertEqual(comfy_unit.unit_devices(), [0, 1, 2, 3])
        self.comfy.set_devices([], None)
        text = self.unit.read_text(encoding="utf-8")
        self.assertIn("--cuda-device all\n", text)
        self.assertNotIn("all 1", text)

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

    def test_restart_returning_inactive_rolls_back(self):
        # systemctl restart accepted (rc=0) but the daemon did not come up:
        # the API must not report success — the same rollback as a failed
        # restart, and the message carries the actual state
        self.action_result = "inactive"
        with self.assertRaises(RuntimeError) as ctx:
            self.comfy.set_devices([], None)
        msg = str(ctx.exception)
        self.assertIn("restart finished with the daemon inactive", msg)
        self.assertIn("unit restored from backup", msg)
        self.assertIn("manual intervention needed", msg)
        # the unit is back to its previous text
        self.assertEqual(self.unit.read_text(encoding="utf-8"), self.UNIT)
        # the rollback retried the restart once (the daemon stayed down)
        self.assertEqual(self.action_calls, ["restart", "restart"])
        self.assertEqual(self.systemctl_calls,
                         [["daemon-reload"], ["daemon-reload"]])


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
                 "_STAGE_LOADED", "_STAGE_BASE", "_STAGE_SAVED",
                 "_last_running", "_unmatched_log_at")
        self.saved = {n: getattr(comfy, n) for n in names
                      if hasattr(comfy, n)}
        self.saved_log = list(comfy._STAGE_LOG)
        self.saved_open = dict(comfy._STAGE_OPEN)
        self.saved_progress = dict(comfy._PROGRESS)
        self.saved_nodes = dict(comfy._NODE_CLASSES)
        self.saved_models = dict(comfy._RUN_MODELS)
        self.saved_seen = set(comfy._PROMPT_SEEN)
        # the prompt resolver lives in comfy_http; _note_stage resolves it there
        self.ensure_patch = mock.patch.object(comfy_http, "_ensure_prompt",
                                              lambda _pid: None)
        self.ensure_patch.start()
        self._reset_reader()

    def tearDown(self):
        c = self.comfy
        # The status poll hands the stage flush to a daemon thread; it must
        # be finished before the journal sandbox goes away — a write landing
        # in the directory being deleted fails rmtree with ENOTEMPTY (and
        # after the config restore it could even reach the real journal).
        self._wait_flag_cleared()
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
        # no background stage flush may leak in from a previous test
        c._stage_flush_pending = False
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

    @contextlib.contextmanager
    def _status_rig(self, stats: dict, gpu_map: dict):
        """The full patch set for one status() call against a faked daemon:
        systemd, HTTP and nvidia-smi never run, the journal is the sandbox's.
        The stale-while-revalidate caches are pre-stamped so the background
        refreshers stay quiet."""
        import comfy_http
        unit = self.root / "comfyui.service"
        unit.write_text("[Service]\nExecStart=/opt/x main.py\n",
                        encoding="utf-8")

        def fake_http(path, **kw):
            if path == "/system_stats":
                return stats
            if path == "/queue":
                return {"queue_running": [], "queue_pending": []}
            return None

        with mock.patch.dict(comfy_http._history, {"ts": time.time()}), \
                mock.patch.dict(comfy_http._inventory, {"ts": time.time()}), \
                mock.patch.object(self.comfy, "UNIT_PATH", unit), \
                mock.patch.object(self.comfy, "_unit_props",
                                  lambda: {"ActiveState": "active"}), \
                mock.patch.object(self.comfy, "_http", fake_http), \
                mock.patch.object(self.comfy, "_gpu_info",
                                  lambda: dict(gpu_map)):
            yield

    def _wait_flag_cleared(self):
        """Wait for a background stage flush to finish and clear its flag."""
        deadline = time.monotonic() + 5.0
        while self.comfy._stage_flush_pending \
                and time.monotonic() < deadline:
            time.sleep(0.01)
        self.assertFalse(self.comfy._stage_flush_pending)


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
        # once the interval elapsed: merged into the journal — the flush
        # runs on the background thread, the wait joins it
        c._maybe_flush_stages(now=now + c._STAGE_FLUSH_SEC + 1)
        self._wait_flag_cleared()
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
        # the interval elapsed — the next tick persists the log even when
        # the mirror file itself did not change (background flush)
        c._last_stage_flush = time.time() - c._STAGE_FLUSH_SEC - 1
        c.poll_progress_file()
        self._wait_flag_cleared()
        self.assertEqual(len(c._STAGE_LOG), 0)
        rows = {(r["model"], r["stage"])
                for r in self.usage.load_comfy_stage_times()}
        self.assertIn(("m-test", "KSampler"), rows)

    def test_first_flush_after_a_restart_does_not_rewrite_the_journal(self):
        # The journal already carries the rows: the loaded base is recorded
        # as the saved state, so a flush with nothing new must not rewrite
        # the journal — writes happen only on change (idempotency).
        c = self.comfy
        from collectors import usage as journal
        now = time.time()
        c._STAGE_LOG.append({"prompt_id": "r1", "node": "1",
                             "model": "m-restart", "stage": "KSampler",
                             "start": now - 5.0, "end": now, "dur": 5.0})
        c.flush_stages()   # first session: the rows reach the journal
        rows_before = journal.load_comfy_stage_times()
        self.assertEqual(len(rows_before), 1)
        # a rig-web restart: the in-memory state is cold again
        c._STAGE_LOADED = False
        c._STAGE_BASE = {}
        c._STAGE_SAVED = []
        c._LAST_MODEL = None
        c._LAST_MODEL_SAVED = None
        saves: list = []
        real_save = journal.save_comfy_stage_times

        def recording_save(rows):
            saves.append(rows)
            return real_save(rows)

        with mock.patch.object(journal, "save_comfy_stage_times",
                               recording_save):
            c.flush_stages()   # empty log: the loaded base stays as it is
        self.assertEqual(saves, [])
        self.assertEqual(journal.load_comfy_stage_times(), rows_before)
        self.assertTrue(c._STAGE_SAVED)

    def test_evicted_open_interval_is_logged_not_dropped(self):
        c = self.comfy
        now = time.time()
        # the cap keeps only the most recent prompts open; the oldest must
        # not vanish without a trace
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
        # pid reuse within the same second: a "<pid>-<epoch>" writer id would
        # collide; the token makes the fresh process a new writer whose seq
        # starts from zero instead of being blocked by the old high-water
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


class BrokenEventTests(_ComfySandboxCase):
    """One broken mirror event must not freeze the fold forever."""

    def test_broken_event_is_skipped_and_the_high_water_moves_on(self):
        c = self.comfy
        import comfy_progress
        # the full run shape with the middle event broken: the fold must
        # skip it, move the high-water past it and still log the run's stage
        # interval
        payload = self._events("w1", "p1")
        self._write(payload)
        real_apply = comfy_progress._apply_event

        def fake_apply(ev):
            if ev["seq"] == 2:
                raise ValueError("corrupt event")
            return real_apply(ev)

        with mock.patch.object(comfy_progress, "_apply_event", fake_apply):
            with mock.patch.object(comfy_progress, "_bad_event_log_at", 0.0):
                with self.assertLogs("rig-web.comfy", level="ERROR") as ctx:
                    c.poll_progress_file()
        # the high-water moved past the broken event — the fold is not stuck
        # on the same file forever
        self.assertEqual(c._mirror_seq, 4)
        self.assertTrue(any("failed to fold" in m for m in ctx.output))
        # the rest of the batch still folded: the run's interval reached the
        # stage log instead of being lost with the broken event
        self.assertTrue(any(e["prompt_id"] == "p1" for e in c._STAGE_LOG))

    def test_broken_event_logging_is_throttled(self):
        c = self.comfy
        import comfy_progress
        now = time.time()
        real_apply = comfy_progress._apply_event

        def fake_apply(ev):
            if ev["seq"] in (2, 4):
                raise ValueError("corrupt event")
            return real_apply(ev)

        def payload(*specs):
            events = [{"seq": seq, "type": typ,
                       "data": {"prompt_id": pid, "node": "1", "value": 1,
                                "max": 2}, "ts": now}
                      for seq, typ, pid in specs]
            return {"writer": "w1", "seq": events[-1]["seq"],
                    "events": events}

        first = payload((1, "execution_start", "p1"),
                        (2, "progress", "p1"))
        second = payload((3, "execution_start", "p2"),
                         (4, "progress", "p2"))
        with mock.patch.object(comfy_progress, "_apply_event", fake_apply):
            with mock.patch.object(comfy_progress, "_bad_event_log_at", 0.0):
                self._write(first)
                with self.assertLogs("rig-web.comfy", level="ERROR") as ctx:
                    c.poll_progress_file()
                self.assertEqual(len(ctx.output), 1)
                # within the throttle window the next broken event is
                # skipped silently — the fold keeps moving either way
                self._write(second)
                with self.assertNoLogs("rig-web.comfy", level="ERROR"):
                    c.poll_progress_file()
        self.assertEqual(c._mirror_seq, 4)

    def test_gigantic_ts_does_not_break_the_fold(self):
        import comfy_progress
        # a corrupt payload may carry an int without a float representation:
        # float(10**400) raises OverflowError — the guard must fall back to
        # the clock instead of letting it kill the whole fold
        comfy_progress._apply_event({"seq": 1, "type": "status",
                                     "data": {}, "ts": 10 ** 400})
        c = self.comfy
        self._write({"writer": "w1", "seq": 1,
                     "events": [{"seq": 1, "type": "status", "data": {},
                                 "ts": 10 ** 400}]})
        c.poll_progress_file()  # must not raise
        self.assertEqual(c._mirror_seq, 1)

    def test_structurally_broken_ring_does_not_freeze_the_poll(self):
        c = self.comfy
        import comfy_progress
        # The high-water starts at 0, the file claims seq 5 but its only
        # event is structurally broken (an ev_seq above the file's own
        # seq). The poll must move the high-water to the file's seq and
        # remember the mtime — otherwise the same file is re-read and
        # re-parsed every 2 Hz tick forever, without a log.
        self._write({"writer": "w1", "seq": 5,
                     "events": [{"seq": 9, "type": "status", "data": {}}]})
        with mock.patch.object(comfy_progress, "_bad_event_log_at", 0.0):
            with self.assertLogs("rig-web.comfy", level="WARNING") as ctx:
                c.poll_progress_file()
        self.assertEqual(c._mirror_seq, 5)
        self.assertTrue(any("broken" in m for m in ctx.output), ctx.output)
        # the mtime is remembered: the next poll sees an unchanged file
        self.assertEqual(c._mirror_mtime_ns, self.path.stat().st_mtime_ns)
        with self.assertNoLogs("rig-web.comfy", level="WARNING"):
            c.poll_progress_file()
        self.assertEqual(c._mirror_seq, 5)

    def test_structural_garbage_mixed_with_valid_still_folds(self):
        c = self.comfy
        import comfy_progress
        now = time.time()
        # a valid event plus a non-dict garbage entry: the valid one folds,
        # the high-water moves to the file's seq, and the poll stays quiet
        # on the same file afterwards
        self._write({"writer": "w1", "seq": 6,
                     "events": [
                         {"seq": 5, "type": "progress", "ts": now,
                          "data": {"prompt_id": "p1", "node": "1",
                                   "value": 1, "max": 2}},
                         "garbage",
                     ]})
        with mock.patch.object(comfy_progress, "_bad_event_log_at", 0.0):
            with self.assertLogs("rig-web.comfy", level="WARNING") as ctx:
                c.poll_progress_file()
        self.assertTrue(any("broken" in m for m in ctx.output), ctx.output)
        self.assertEqual(c._mirror_seq, 6)
        snap = c.progress_snapshot()
        self.assertEqual(snap["prompt_id"], "p1")
        self.assertEqual(snap["value"], 1)
        self.assertEqual(c._mirror_mtime_ns, self.path.stat().st_mtime_ns)
        with self.assertNoLogs("rig-web.comfy", level="WARNING"):
            c.poll_progress_file()


class WsDisconnectTests(_ComfySandboxCase):
    """A bare WS disconnect must not wipe the mirror-fed run state."""

    def test_disconnect_keeps_the_run_state_and_the_open_stages(self):
        c = self.comfy
        import comfy_progress
        now = time.time()
        with c._progress_lock:
            c._PROGRESS.update(state="running", prompt_id="p1", node="1",
                               value=2, max=4, pct=50.0, link="up",
                               updated=now)
        c._LAST_PROMPT = "p1"
        c._STAGE_OPEN["p1"] = {"node": "1", "stage": "KSampler",
                               "model": "model.safetensors",
                               "start": now - 5.0}
        comfy_progress._ws_disconnected()
        # the link is marked down, but the run state survives: the mirror
        # file is the source of truth and a disconnect says nothing about
        # the run — only the provably-dead paths may reset it
        self.assertEqual(c._PROGRESS["link"], "down")
        self.assertEqual(c._PROGRESS["state"], "running")
        self.assertEqual(c._PROGRESS["prompt_id"], "p1")
        self.assertEqual(c._PROGRESS["value"], 2)
        self.assertEqual(c._LAST_PROMPT, "p1")
        # the open stage interval was not closed either
        self.assertIn("p1", c._STAGE_OPEN)


class MirrorPersistTests(_ComfySandboxCase):
    """The writer/seq high-water pair persists in ONE transaction."""

    def test_both_meta_keys_land_in_one_transaction(self):
        import comfy_progress
        # the code resolves ``from collectors import usage`` at call time —
        # patch the module it actually uses (the sandbox redirects the DB
        # file through config.USAGE_DB, which _db() reads per call)
        from collectors import usage as journal
        real_db = journal._db
        real_set_meta = journal._set_meta
        tx = {"count": 0}
        meta: list = []

        @contextlib.contextmanager
        def recording_db():
            tx["count"] += 1
            with real_db() as con:
                yield con

        def recording_set_meta(con, key, value):
            meta.append((key, value))
            return real_set_meta(con, key, value)

        with mock.patch.object(journal, "_db", recording_db), \
                mock.patch.object(journal, "_set_meta", recording_set_meta):
            comfy_progress._persist_mirror_state("w1", 7)

        # one transaction, both keys — a crash between two separate commits
        # could pair the new seq with the old writer (or the reverse)
        self.assertEqual(tx["count"], 1)
        self.assertEqual(meta, [("comfy_mirror_seq", "7"),
                                ("comfy_mirror_writer", "w1")])
        # the pair really is in the journal
        self.assertEqual(journal.load_meta("comfy_mirror_seq"), "7")
        self.assertEqual(journal.load_meta("comfy_mirror_writer"), "w1")


class StageFlushAsyncTests(_ComfySandboxCase):
    """The status poll must never wait on the journal."""

    def test_status_returns_while_the_stage_flush_is_stuck(self):
        c = self.comfy
        gate = threading.Event()
        started = threading.Event()

        def hanging_flush():
            started.set()
            gate.wait(5.0)

        with self._status_rig({"system": {}, "devices": []}, {}):
            with mock.patch.object(c, "flush_stages", hanging_flush):
                t0 = time.monotonic()
                snap = c.status()
                elapsed = time.monotonic() - t0
                # the poll returns without paying the journal I/O
                self.assertLess(elapsed, 1.0)
                self.assertTrue(snap["installed"])
                self.assertTrue(started.wait(2.0),
                                "the background flush never started")
                gate.set()
                self._wait_flag_cleared()

    def test_a_failed_flush_resets_the_pending_flag(self):
        c = self.comfy
        gate = threading.Event()
        started = threading.Event()

        def failing_flush():
            started.set()
            gate.wait(5.0)
            raise RuntimeError("journal boom")

        with mock.patch.object(c, "flush_stages", failing_flush):
            with self.assertLogs("rig-web.comfy", level="ERROR") as ctx:
                c._flush_stages_later()
                self.assertTrue(started.wait(2.0))
                gate.set()
                self._wait_flag_cleared()
            self.assertTrue(any("background stage flush failed" in m
                                for m in ctx.output))
        # the next poll retries instead of staying blocked forever
        ran = threading.Event()
        with mock.patch.object(c, "flush_stages", lambda: ran.set()):
            c._flush_stages_later()
            self.assertTrue(ran.wait(2.0))

    def test_concurrent_flushes_coalesce_into_one(self):
        c = self.comfy
        gate = threading.Event()
        started = threading.Event()
        calls: list = []

        def slow_flush():
            calls.append(1)
            started.set()
            gate.wait(5.0)

        with mock.patch.object(c, "flush_stages", slow_flush):
            c._flush_stages_later()
            self.assertTrue(started.wait(2.0))
            # two more polls while one flush is in flight: they coalesce
            c._flush_stages_later()
            c._flush_stages_later()
            gate.set()
            self._wait_flag_cleared()
        self.assertEqual(len(calls), 1)

    def test_scheduled_flush_runs_in_the_background(self):
        # The mirror poll runs under the collector's snapshot lock: a busy
        # journal must not stall the whole tick. The scheduled flush goes
        # to the background thread — the poll returns while it hangs.
        c = self.comfy
        gate = threading.Event()
        started = threading.Event()

        def hanging_flush():
            started.set()
            gate.wait(5.0)

        c._STAGE_LOG.append({"prompt_id": "sched-1", "node": "1",
                             "model": "m-test", "stage": "KSampler",
                             "start": time.time() - 5.0, "end": time.time(),
                             "dur": 5.0})
        c._last_stage_flush = time.time() - c._STAGE_FLUSH_SEC - 1
        with mock.patch.object(c, "flush_stages", hanging_flush):
            t0 = time.monotonic()
            c._maybe_flush_stages()
            elapsed = time.monotonic() - t0
            self.assertLess(elapsed, 1.0)
            self.assertTrue(started.wait(2.0),
                            "the scheduled flush never started")
            gate.set()
            self._wait_flag_cleared()

    def test_empty_log_with_a_loaded_base_spawns_no_thread(self):
        # A poll must not spawn a thread when there is nothing to flush:
        # with the base loaded and the log empty there is nothing to do.
        c = self.comfy
        c._STAGE_LOADED = True
        started = threading.Event()
        with mock.patch.object(c, "flush_stages", started.set):
            c._flush_stages_later()
            self.assertFalse(started.wait(0.3))
            self.assertFalse(c._stage_flush_pending)
        # An unloaded base must still load: the first poll after a restart
        # fills stage_times from the journal.
        c._STAGE_LOADED = False
        ran = threading.Event()
        with mock.patch.object(c, "flush_stages", lambda: ran.set()):
            c._flush_stages_later()
            self.assertTrue(ran.wait(2.0))
            self._wait_flag_cleared()

    def test_teardown_wait_joins_the_inflight_flush(self):
        """The teardown wait must join the inflight flush: a write landing
        in the journal sandbox after tearDown removed it fails cleanup
        (ENOTEMPTY) and, after the config restore, could even reach the
        real journal."""
        c = self.comfy
        c._STAGE_LOADED = False
        gate = threading.Event()
        started = threading.Event()
        wrote: list = []

        def gated_flush():
            started.set()
            gate.wait(2.0)
            wrote.append(1)

        releaser = threading.Timer(0.2, gate.set)
        releaser.start()
        self.addCleanup(releaser.cancel)
        with mock.patch.object(c, "flush_stages", gated_flush):
            c._flush_stages_later()
            self.assertTrue(started.wait(2.0))
            t0 = time.monotonic()
            # the same wait tearDown does: it must block until the timer
            # releases the worker (~0.2 s) and the pending flag clears —
            # only then may the sandbox be torn down
            self._wait_flag_cleared()
            self.assertGreaterEqual(time.monotonic() - t0, 0.1)
            # after the wait the worker is done: nothing writes anymore
            self.assertEqual(wrote, [1])


class StatusDeviceMatchTests(_ComfySandboxCase):
    """daemon device → host GPU matching (UUID first, name fallback)."""

    GPU_MAP = {0: {"uuid": "GPU-aaa", "name": "NVIDIA GeForce RTX 3090"},
               1: {"uuid": "GPU-bbb", "name": "Quadro P106"}}

    def test_uuid_match_wins_over_a_divergent_name(self):
        c = self.comfy
        # ComfyUI 0.48 does not report UUIDs in /system_stats — the field is
        # read when present (forward compatibility). When it is there it
        # must match even if the name formats differ beyond substring
        # matching.
        devices = [
            {"name": "3090 [1a6f]", "type": "cuda", "index": 0,
             "uuid": "GPU-bbb", "vram_total": 24 << 30,
             "vram_free": 1 << 30},
        ]
        with self._status_rig({"system": {}, "devices": devices},
                              self.GPU_MAP):
            snap = c.status()
        self.assertEqual(snap["devices"][0]["host_idx"], 1)

    def test_name_fallback_and_unmatched_warning(self):
        c = self.comfy
        devices = [
            {"name": "NVIDIA GeForce RTX 3090", "type": "cuda", "index": 0},
            {"name": "Mystery Card 9000", "type": "cuda", "index": 1},
        ]
        with self._status_rig({"system": {}, "devices": devices},
                              self.GPU_MAP):
            with mock.patch.object(c, "_unmatched_log_at", 0.0):
                with self.assertLogs("rig-web.comfy", level="WARNING") as ctx:
                    snap = c.status()
                self.assertEqual(snap["devices"][0]["host_idx"], 0)
                self.assertIsNone(snap["devices"][1]["host_idx"])
                self.assertTrue(any("not matched" in m for m in ctx.output))
                # throttled: the next poll within the window stays silent
                with self.assertNoLogs("rig-web.comfy", level="WARNING"):
                    c.status()

    def test_longer_host_name_matches_the_shorter_daemon_name(self):
        c = self.comfy
        # nvidia-smi spells the model longer than the daemon's
        # /system_stats («NVIDIA GeForce RTX 3090» vs «GeForce RTX 3090»):
        # a one-direction substring check would send the card to the
        # unmatched fallback although the two names do agree
        devices = [
            {"name": "GeForce RTX 3090", "type": "cuda", "index": 0},
        ]
        with self._status_rig({"system": {}, "devices": devices},
                              self.GPU_MAP):
            snap = c.status()
        self.assertEqual(snap["devices"][0]["host_idx"], 0)


class ResolvePromptHistoryTests(_ComfySandboxCase):
    """The history fallback in _resolve_prompt is one bounded fetch."""

    def test_miss_falls_back_to_a_single_bounded_history(self):
        import comfy_http
        calls: list = []

        def fake_http(path, **kw):
            calls.append(path)
            if path == "/queue":
                return {"queue_running": [], "queue_pending": []}
            return {}   # every history lookup misses

        with mock.patch.object(comfy_http, "_http", fake_http):
            self.assertFalse(comfy_http._resolve_prompt("p-gone"))
        # one fallback, the bounded one — the unbounded /history would pull
        # the daemon's whole history for the same chance of a hit
        self.assertEqual(calls, ["/queue", "/history/p-gone",
                                 "/history?max_items=200"])

    def test_per_prompt_history_hit_skips_the_bulk_fetch(self):
        import comfy_http
        calls: list = []

        def fake_http(path, **kw):
            calls.append(path)
            if path == "/queue":
                return {"queue_running": [], "queue_pending": []}
            if path == "/history/p-gone":
                return {"p-gone": {"prompt": [
                    None, None,
                    {"7": {"class_type": "KSampler",
                           "inputs": {"ckpt_name": "m.safetensors"}}}]}}
            return {}

        with mock.patch.object(comfy_http, "_http", fake_http):
            self.assertTrue(comfy_http._resolve_prompt("p-gone"))
        self.assertEqual(calls, ["/queue", "/history/p-gone"])

    def test_queue_hit_never_touches_history(self):
        import comfy_http
        calls: list = []

        def fake_http(path, **kw):
            calls.append(path)
            if path == "/queue":
                return {"queue_running": [
                    (1, "p-hit", {"7": {"class_type": "KSampler",
                                        "inputs": {"ckpt_name":
                                                   "m.safetensors"}}})],
                    "queue_pending": []}
            return {}

        with mock.patch.object(comfy_http, "_http", fake_http):
            self.assertTrue(comfy_http._resolve_prompt("p-hit"))
        self.assertEqual(calls, ["/queue"])


class PromptRetryAfterBoundTests(unittest.TestCase):
    """_PROMPT_RETRY_AFTER must not grow for the whole process lifetime."""

    def setUp(self):
        import comfy_http
        self.http = comfy_http
        self.saved_retry = dict(comfy_http._PROMPT_RETRY_AFTER)
        self.saved_queued = set(comfy_http._PROMPT_QUEUED)
        comfy_http._PROMPT_RETRY_AFTER.clear()

    def tearDown(self):
        self.http._PROMPT_RETRY_AFTER.clear()
        self.http._PROMPT_RETRY_AFTER.update(self.saved_retry)
        self.http._PROMPT_QUEUED.clear()
        self.http._PROMPT_QUEUED.update(self.saved_queued)

    def test_expired_cooldowns_are_dropped(self):
        now = time.monotonic()
        with self.http._prompt_worker_lock:
            self.http._PROMPT_RETRY_AFTER.update({
                "old1": now - 1.0,
                "old2": now - self.http._QUEUE_RETRY_COOLDOWN_SEC - 1.0,
                "active": now + self.http._QUEUE_RETRY_COOLDOWN_SEC})
            # an early-returning _ensure_prompt still prunes the dead ones
            self.http._PROMPT_QUEUED.add("queued-pid")
        self.http._ensure_prompt("queued-pid")
        self.assertNotIn("old1", self.http._PROMPT_RETRY_AFTER)
        self.assertNotIn("old2", self.http._PROMPT_RETRY_AFTER)
        # a cooldown that has not elapsed stays: dropping it early would
        # re-enqueue a doomed resolve — the request storm it prevents
        self.assertIn("active", self.http._PROMPT_RETRY_AFTER)


class GpuInfoTests(unittest.TestCase):
    """_gpu_info: the shared smi path and the failure backoff."""

    def setUp(self):
        import comfy_unit
        self.unit = comfy_unit
        self.saved_gpu = dict(self.unit._GPU)

    def tearDown(self):
        self.unit._GPU.clear()
        self.unit._GPU.update(self.saved_gpu)

    def test_smi_path_prefers_the_shared_probe(self):
        from collectors import gpu as gpu_collector
        with mock.patch.object(gpu_collector, "_smi_path",
                               lambda: "/opt/bin/nvidia-smi"):
            self.assertEqual(self.unit._smi_path(), "/opt/bin/nvidia-smi")
        # the probe found nothing: the bare name is the fallback
        with mock.patch.object(gpu_collector, "_smi_path", lambda: None):
            self.assertEqual(self.unit._smi_path(), "nvidia-smi")

    def test_uses_the_shared_smi_path(self):
        seen: list = []

        def fake_run(cmd, *a, **kw):
            seen.append([str(x) for x in cmd])
            return subprocess.CompletedProcess(
                cmd, 0, "0, GPU-aaa, NVIDIA GeForce RTX 3090\n", "")

        # an elapsed failure backoff must not block the launch, and the
        # success clears it
        self.unit._GPU["fail_ts"] = (time.monotonic()
                                     - self.unit._GPU_FAIL_TTL_SEC - 1)
        with mock.patch.object(self.unit, "_smi_path",
                               lambda: "/opt/bin/nvidia-smi"), \
                mock.patch.object(self.unit.subprocess, "run", fake_run):
            info = self.unit._gpu_info()
        self.assertEqual(seen, [["/opt/bin/nvidia-smi",
                                 "--query-gpu=index,uuid,name",
                                 "--format=csv,noheader"]])
        self.assertEqual(info[0]["uuid"], "GPU-aaa")
        self.assertIsNone(self.unit._GPU["fail_ts"])

    def test_failed_smi_call_is_cached_briefly(self):
        calls: list = []

        def fake_run(cmd, *a, **kw):
            calls.append(1)
            raise subprocess.TimeoutExpired(cmd, 5)

        with mock.patch.object(self.unit, "_smi_path", lambda: "nvidia-smi"), \
                mock.patch.object(self.unit.subprocess, "run", fake_run):
            self.unit._gpu_info()
            self.unit._gpu_info()
            self.unit._gpu_info()
        # one launch per failure backoff window, not one per status poll
        self.assertEqual(len(calls), 1)
        # once the backoff elapsed the next launch happens again
        self.unit._GPU["fail_ts"] = (time.monotonic()
                                     - self.unit._GPU_FAIL_TTL_SEC - 1)
        with mock.patch.object(self.unit, "_smi_path", lambda: "nvidia-smi"), \
                mock.patch.object(self.unit.subprocess, "run", fake_run):
            self.unit._gpu_info()
        self.assertEqual(len(calls), 2)


class QueueRowTests(unittest.TestCase):
    """One row builder for the «Runs» table (running vs pending)."""

    def test_pending_rows_carry_no_time_anchor(self):
        import comfy
        job = {"id": "p1", "primary": "model.safetensors",
               "loras": ["l"], "files": ["model.safetensors"],
               "steps": 20, "width": 512, "height": 512,
               "started_at": 1234.5}
        running = comfy._queue_row(job, "running")
        pending = comfy._queue_row(job, "pending")
        # only the anchor and the status label differ: a pending job has no
        # elapsed-time clock yet, a running row carries it for the UI —
        # every other field comes from the same job identically
        self.assertEqual(running["at"], 1234.5)
        self.assertIsNone(pending["at"])
        self.assertEqual(running["status"], "running")
        self.assertEqual(pending["status"], "pending")
        for key in running:
            if key in ("at", "status"):
                continue
            self.assertEqual(running[key], pending[key], key)
        self.assertEqual(running["size"], [512, 512])


class WsFrameDedupTests(unittest.TestCase):
    """WS frames carrying an already-folded seq are skipped."""

    def test_dedup_by_seq(self):
        import comfy_progress
        with mock.patch.object(comfy_progress, "_ws_last_seq", 0):
            # a frame without a usable seq passes through (nothing to
            # deduplicate against)
            self.assertFalse(comfy_progress._ws_frame_dup({"type": "status"}))
            self.assertFalse(
                comfy_progress._ws_frame_dup({"seq": "7"}))
            self.assertFalse(
                comfy_progress._ws_frame_dup({"seq": True}))
            # a fresh seq is folded once …
            self.assertFalse(comfy_progress._ws_frame_dup({"seq": 5}))
            # … and never twice, not even an older frame
            self.assertTrue(comfy_progress._ws_frame_dup({"seq": 5}))
            self.assertTrue(comfy_progress._ws_frame_dup({"seq": 3}))
            # a later seq moves the window on
            self.assertFalse(comfy_progress._ws_frame_dup({"seq": 6}))
            self.assertTrue(comfy_progress._ws_frame_dup({"seq": 6}))


class WsReconnectDedupTests(unittest.TestCase):
    """A reconnect forgets the seq window: the writer's seq restarts with
    the daemon, and the old window would drop every frame of the restarted
    stream until rig-web itself restarts."""

    def setUp(self):
        import comfy_progress
        self.cp = comfy_progress
        self.saved_seq = comfy_progress._ws_last_seq
        self.saved_progress = dict(comfy_progress._PROGRESS)

    def tearDown(self):
        self.cp._ws_last_seq = self.saved_seq
        self.cp._PROGRESS.clear()
        self.cp._PROGRESS.update(self.saved_progress)

    def test_reset_forgets_the_seq_window(self):
        with mock.patch.object(self.cp, "_ws_last_seq", 0):
            self.assertFalse(self.cp._ws_frame_dup({"seq": 5}))
            self.assertTrue(self.cp._ws_frame_dup({"seq": 5}))
            self.cp._ws_reset_seq_window()
            # a fresh connection: the same seq is fresh again
            self.assertFalse(self.cp._ws_frame_dup({"seq": 5}))

    def test_reconnect_folds_the_restarted_streams_frames(self):
        import asyncio
        seen: list = []

        class FakeWS:
            def __init__(self, frames, final):
                self._frames = frames
                self._final = final

            async def __aenter__(self):
                return self

            async def __aexit__(self, *exc):
                return False

            async def __aiter__(self):
                for raw in self._frames:
                    yield raw
                raise self._final

        def frame(seq):
            # the reader skips binary frames: the fake must send text
            return json.dumps({"type": "status", "seq": seq,
                               "data": {}})

        # connection 1: seq 1..2 then a clean close; connection 2 (the
        # daemon restarted): the same seqs again, then the loop is stopped
        conns = [
            FakeWS([frame(1), frame(2)], ConnectionError("closed")),
            FakeWS([frame(1), frame(2)], asyncio.CancelledError()),
        ]

        class RanOutOfConnections(BaseException):
            pass

        def connect(url, **kw):
            if not conns:
                # a third connection would mean a bug: fail loudly instead
                # of retry-looping the test away
                raise RanOutOfConnections()
            return conns.pop(0)

        fake_websockets = types.ModuleType("websockets")
        fake_websockets.connect = connect

        async def fast_sleep(_seconds):
            return None

        async def drive():
            task = asyncio.ensure_future(self.cp.progress_loop())
            try:
                await task
            except asyncio.CancelledError:
                pass

        real_apply = self.cp._apply_event

        def spy(msg):
            seen.append(msg.get("seq"))
            return real_apply(msg)

        with mock.patch.dict(sys.modules, {"websockets": fake_websockets}), \
                mock.patch.object(self.cp, "_apply_event", spy), \
                mock.patch.object(asyncio, "sleep", fast_sleep):
            asyncio.run(drive())
        # all four frames reached the fold: the restarted daemon's seq
        # began again and the old window would have dropped it all
        self.assertEqual(seen, [1, 2, 1, 2])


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


class HttpDecodeTests(unittest.TestCase):
    """ComfyUI HTTP answers are untrusted JSON: bad encodings and shapes
    degrade instead of raising."""

    def test_invalid_utf8_body_is_an_empty_answer(self):
        import comfy_http

        class Resp:
            def __enter__(self):
                return self

            def __exit__(self, *exc):
                return False

            def read(self):
                return b'\xff\xfe{"x": 1}'

        with mock.patch.object(comfy_http.urllib.request, "urlopen",
                               lambda *a, **k: Resp()):
            self.assertIsNone(comfy_http._http("/system_stats"))

    def test_history_entry_with_non_object_outputs_is_skipped(self):
        import comfy_http
        payload = {
            "p1": {
                "prompt": [0, 0, {"inputs": {}}],
                "status": {"messages": []},
                "outputs": [],
            },
        }
        with mock.patch.object(comfy_http, "_http", lambda *a, **k: payload):
            out = comfy_http._history_all()
        self.assertEqual(out["total"], 1)
        self.assertEqual(out["items"][0]["outputs"], 0)


class FakeProgressStartTests(unittest.TestCase):
    """The lifespan's fake reader must not open a real ComfyUI socket."""

    def test_start_progress_uses_an_idle_task_in_fake_mode(self):
        import comfy_progress as cp
        fake_websockets = types.ModuleType("websockets")

        def forbidden(*args, **kwargs):
            raise AssertionError("websockets.connect called in fake mode")

        fake_websockets.connect = forbidden

        async def scenario():
            with mock.patch.dict(sys.modules,
                                 {"websockets": fake_websockets}), \
                    mock.patch.object(cp.config, "FAKE", True), \
                    mock.patch.object(cp, "_progress_task", None):
                task = cp.start_progress()
                self.assertEqual(task.get_coro().__name__,
                                 "_fake_progress_idle")
                await asyncio.sleep(0)
                self.assertFalse(task.done())
                task.cancel()
                try:
                    await task
                except asyncio.CancelledError:
                    pass

        asyncio.run(scenario())


class EventTimestampTests(_ComfySandboxCase):
    """bool and implausible epochs must not become stage timestamps."""

    def test_event_ts_rejects_bool_and_implausible_epochs(self):
        import comfy_progress as cp
        now = time.time()
        self.assertIsNone(cp._event_ts(True, now))
        self.assertIsNone(cp._event_ts(False, now))
        self.assertIsNone(cp._event_ts(1, now))
        self.assertIsNone(cp._event_ts(now + 86400, now))
        self.assertIsNone(cp._event_ts(10 ** 400, now))
        self.assertEqual(cp._event_ts(now - 1, now), now - 1)

    def test_bool_ts_falls_back_to_the_clock_in_apply_event(self):
        c = self.comfy
        before = time.time()
        c._apply_event({"type": "executing",
                        "data": {"prompt_id": "p1", "node": "1"},
                        "ts": True})
        after = time.time()
        opened = c._STAGE_OPEN.get("p1")
        self.assertIsNotNone(opened)
        self.assertIsInstance(opened["start"], float)
        self.assertGreaterEqual(opened["start"], before)
        self.assertLessEqual(opened["start"], after)

    def test_bool_ts_falls_back_to_the_clock_in_close_stage(self):
        c = self.comfy
        c._STAGE_OPEN["p1"] = {"node": "1", "stage": "KSampler",
                               "model": "m", "start": time.time() - 1}
        before = time.time()
        c._close_stage("p1", ts=True)
        after = time.time()
        entry = c._STAGE_LOG[-1]
        self.assertIsInstance(entry["end"], float)
        self.assertGreaterEqual(entry["end"], before)
        self.assertLessEqual(entry["end"], after)


class StatusShapeTests(_ComfySandboxCase):
    """Valid JSON of the wrong shape must degrade, not 500 the tab."""

    def test_system_stats_as_a_list_is_degraded(self):
        with self._status_rig([], {}):
            out = self.comfy.status()
        self.assertTrue(out["installed"])
        self.assertEqual(out["devices"], [])
        self.assertEqual(out["packages"], [])
        self.assertEqual(out["queue_running"], 0)

    def test_queue_as_a_list_is_degraded(self):
        with self._status_rig({"system": {}, "devices": []}, {}):
            with mock.patch.object(
                    self.comfy, "_http",
                    lambda path, **kw: [] if path == "/queue" else None):
                out = self.comfy.status()
        self.assertTrue(out["installed"])
        self.assertEqual(out["running"], [])
        self.assertEqual(out["pending"], [])
        self.assertEqual(out["queue_running"], 0)

    def test_prompt_with_non_object_exec_info_is_degraded(self):
        with self._status_rig({"system": {}, "devices": []}, {}):
            with mock.patch.object(
                    self.comfy, "_http",
                    lambda path, **kw: {"exec_info": []} if path == "/prompt"
                    else None):
                out = self.comfy.status()
        self.assertTrue(out["installed"])
        self.assertIsNone(out["queue_remaining"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
