#!/usr/bin/env python3
"""QA-2: Comfy mirror replay and quoted starter args."""
import json
import time
import unittest
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

from harness import AppProcess, TempStrata, usage_sandbox  # noqa: E402


class StarterArgsTests(unittest.TestCase):
    def test_normalize_args_contract(self):
        from starter_args import arg_get, arg_set, normalize_args

        self.assertEqual(normalize_args('"--parallel" "4" --max-context=8192'),
                         ["--parallel", "4", "--max-context=8192"])
        self.assertEqual(normalize_args(['"--parallel"', '"4"']),
                         ["--parallel", "4"])
        self.assertEqual(arg_get(["--parallel", "2"], ("--parallel",)), 2)
        args = ["--parallel", "2", "--parallel=3"]
        updated = arg_set(args, ("--parallel",), 4)
        self.assertEqual(sum(a == "--parallel" or a.startswith("--parallel=")
                             for a in updated), 1)
        self.assertEqual(arg_get(updated, ("--parallel",)), 4)

    def test_settings_reads_quoted_args_and_put_does_not_duplicate_flags(self):
        with TempStrata() as strata:
            strata.add_model(
                "quoted", parallel=1, context=1024,
                args='"--parallel" "4" "--max-context" "8192"')
            with AppProcess(fake=True, strata=strata) as app:
                status, body = app.get("/api/models/quoted/settings")
                self.assertEqual(status, 200, body)
                self.assertEqual(body.get("parallel"), 4, body)
                self.assertEqual(body.get("context"), 8192, body)

                status, body = app.put("/api/models/quoted/settings", {
                    "context": 8192, "parallel": 4, "prefill": 0,
                    "vram_reserve_mib": 0,
                    "gpus": [{"index": 0, "role": "main"}],
                })
                self.assertEqual(status, 200, body)
                saved = json.loads(
                    (strata.root / "strata-quoted.json").read_text())
                args = saved["args"]
                self.assertIsInstance(args, list)
                for flag in ("--parallel", "--max-context"):
                    self.assertEqual(
                        sum(a == flag or a.startswith(flag + "=") for a in args),
                        1, args)
                self.assertIn("4", args)
                self.assertIn("8192", args)


class _ComfyMirrorCase(unittest.TestCase):
    def setUp(self):
        self.usage_cm = usage_sandbox()
        self.usage, self.root = self.usage_cm.__enter__()
        import comfy
        import comfy_http
        self.comfy = comfy
        self.path = self.root / "comfy-progress.json"
        self.saved = {
            "_PROGRESS_FILE": comfy._PROGRESS_FILE,
            "_mirror_mtime_ns": comfy._mirror_mtime_ns,
            "_mirror_seq": comfy._mirror_seq,
            "_LAST_PROMPT": comfy._LAST_PROMPT,
            "_LAST_MODEL": comfy._LAST_MODEL,
        }
        for name in ("_mirror_writer", "_mirror_saved", "_mirror_persisted",
                     "_mirror_meta_loaded", "_mirror_present"):
            if hasattr(comfy, name):
                self.saved[name] = getattr(comfy, name)
        self.progress = dict(comfy._PROGRESS)
        self.nodes = dict(comfy._NODE_CLASSES)
        self.models = dict(comfy._RUN_MODELS)
        self.prompt_seen = set(comfy._PROMPT_SEEN)
        self.stage_log = list(comfy._STAGE_LOG)
        self.stage_open = dict(comfy._STAGE_OPEN)
        # the prompt resolver lives in comfy_http after the split; _note_stage
        # (comfy_stages) resolves _ensure_prompt there
        self.ensure_patch = mock.patch.object(comfy_http, "_ensure_prompt",
                                              lambda _pid: None)
        self.ensure_patch.start()
        self._reset_reader()

    def tearDown(self):
        self.ensure_patch.stop()
        c = self.comfy
        for key, value in self.saved.items():
            setattr(c, key, value)
        c._PROGRESS.clear()
        c._PROGRESS.update(self.progress)
        c._NODE_CLASSES.clear()
        c._NODE_CLASSES.update(self.nodes)
        c._RUN_MODELS.clear()
        c._RUN_MODELS.update(self.models)
        c._PROMPT_SEEN.clear()
        c._PROMPT_SEEN.update(self.prompt_seen)
        c._STAGE_LOG.clear()
        c._STAGE_LOG.extend(self.stage_log)
        c._STAGE_OPEN.clear()
        c._STAGE_OPEN.update(self.stage_open)
        self.usage_cm.__exit__(None, None, None)

    def _reset_reader(self):
        c = self.comfy
        c._PROGRESS_FILE = str(self.path)
        c._mirror_mtime_ns = 0
        c._mirror_seq = 0
        for name in ("_mirror_writer", "_mirror_saved", "_mirror_persisted"):
            if hasattr(c, name):
                setattr(c, name, None)
        if hasattr(c, "_mirror_meta_loaded"):
            c._mirror_meta_loaded = False
        if hasattr(c, "_mirror_present"):
            c._mirror_present = False
        c._LAST_PROMPT = None
        c._PROGRESS.clear()
        c._PROGRESS.update({"state": "idle", "prompt_id": None, "node": None,
                            "value": 0, "max": 0, "pct": None, "updated": 0.0,
                            "link": "down"})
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

    def _write(self, payload: dict):
        self.path.write_text(json.dumps(payload), encoding="utf-8")
        # Filesystems with coarse mtime need a visible change.
        stamp = time.time_ns() + 1_000_000
        import os
        os.utime(self.path, ns=(stamp, stamp))

    def test_new_writer_is_processed_after_reader_restart(self):
        self._write(self._events("writer-A", "p1"))
        self.comfy.poll_progress_file()
        self.assertGreaterEqual(len(self.comfy._STAGE_LOG), 1)

        self._reset_reader()
        self._write(self._events("writer-B", "p2", seqs=(1, 2, 3, 4)))
        self.comfy.poll_progress_file()
        self.assertGreaterEqual(len(self.comfy._STAGE_LOG), 1)
        self.assertEqual(self.comfy._STAGE_LOG[-1]["prompt_id"], "p2")

    def test_same_writer_replay_after_reader_restart_adds_no_stages(self):
        payload = self._events("writer-A", "p1")
        self._write(payload)
        self.comfy.poll_progress_file()
        self.assertGreaterEqual(len(self.comfy._STAGE_LOG), 1)

        # A rig-web restart loses the in-memory reader state.  The persisted
        # writer/seq high-water mark must suppress the same ring.
        self._reset_reader()
        self._write(payload)
        self.comfy.poll_progress_file()
        self.assertEqual(len(self.comfy._STAGE_LOG), 0)


if __name__ == "__main__":
    unittest.main(verbosity=2)
