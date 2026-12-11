#!/usr/bin/env python3
"""QA-5: import the ComfyUI mirror node with a fake PromptServer."""
import importlib.util
import json
import os
import stat
import sys
import tempfile
import types
import unittest
from pathlib import Path
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

NODE_PATH = _bootstrap.SERVER_DIR.parent / "deploy" / "comfyui-progress-node" / "__init__.py"


class FakePromptServer:
    calls: list = []
    result = "original-result"
    raise_error: Exception | None = None

    def send_sync(self, event, data, *args, **kwargs):
        type(self).calls.append((event, data, args, kwargs))
        if type(self).raise_error is not None:
            raise type(self).raise_error
        return type(self).result


class ProgressNodeTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa-node-")
        self.root = Path(self.tmp.name)
        self.mirror = self.root / "progress.json"
        FakePromptServer.calls = []
        FakePromptServer.raise_error = None
        fake_server = types.ModuleType("server")
        fake_server.PromptServer = FakePromptServer
        self.modules = mock.patch.dict(sys.modules, {"server": fake_server})
        self.modules.start()
        self.env = mock.patch.dict(os.environ,
                                   {"RIGWEB_COMFY_PROGRESS": str(self.mirror)})
        self.env.start()
        self.module = None

    def tearDown(self):
        self.env.stop()
        self.modules.stop()
        self.tmp.cleanup()

    def _flush(self, node):
        flush = getattr(node, "_flush_mirror", None)
        if callable(flush):
            flush()
        else:
            import time
            time.sleep(0.05)

    def _import(self):
        name = f"rigweb_progress_qa_{time_ns()}"
        spec = importlib.util.spec_from_file_location(name, NODE_PATH)
        module = importlib.util.module_from_spec(spec)
        sys.modules[name] = module
        try:
            spec.loader.exec_module(module)  # type: ignore[union-attr]
        except Exception:
            sys.modules.pop(name, None)
            raise
        self.module = module
        self.addCleanup(lambda: sys.modules.pop(name, None))
        return module

    def test_normal_call_is_transparent_and_mirrors_event(self):
        node = self._import()
        server = FakePromptServer()
        result = server.send_sync("progress", {"prompt_id": "p", "value": 1,
                                               "max": 2})
        self.assertEqual(result, "original-result")
        self.assertEqual(len(FakePromptServer.calls), 1)
        self._flush(node)
        payload = json.loads(self.mirror.read_text())
        self.assertEqual(payload["events"][-1]["type"], "progress")
        self.assertEqual(payload["events"][-1]["seq"], 1)
        self.assertTrue(hasattr(node, "NODE_CLASS_MAPPINGS"))

    def test_wrapper_accepts_and_forwards_extra_args_kwargs(self):
        self._import()
        server = FakePromptServer()
        result = server.send_sync("progress", {"prompt_id": "p"}, "sid-1",
                                  positional_extra=1, another="x")
        self.assertEqual(result, "original-result")
        _event, _data, args, kwargs = FakePromptServer.calls[0]
        self.assertEqual(args, ("sid-1",))
        self.assertEqual(kwargs, {"positional_extra": 1, "another": "x"})

    def test_disk_failure_does_not_escape_and_original_is_called(self):
        node = self._import()
        node.MIRROR = str(self.root)  # a directory: open(..., "w") fails
        server = FakePromptServer()
        self.assertEqual(server.send_sync("execution_start",
                                          {"prompt_id": "p"}),
                         "original-result")
        self.assertEqual(len(FakePromptServer.calls), 1)

    def test_original_exception_keeps_original_semantics(self):
        self._import()
        FakePromptServer.raise_error = RuntimeError("original failed")
        server = FakePromptServer()
        with self.assertRaises(RuntimeError):
            server.send_sync("progress", {"prompt_id": "p"})
        self.assertEqual(len(FakePromptServer.calls), 1)

    def test_writer_and_payload_filtering(self):
        self._import()
        server = FakePromptServer()
        data = {
            "prompt_id": "p", "node": "7", "value": 1, "max": 2,
            "nodes": {"7": {"value": 1, "max": 2, "state": "running",
                            "output": "secret"}},
            "output": {"images": ["secret"]},
            "traceback": "secret",
            "current_inputs": {"token": "secret"},
            "current_outputs": {"token": "secret"},
        }
        server.send_sync("progress_state", data)
        server.send_sync("progress", {"prompt_id": "p", "value": 2, "max": 2})
        self._flush(self.module)
        payload = json.loads(self.mirror.read_text())
        self.assertIsInstance(payload.get("writer"), str)
        self.assertTrue(payload["writer"])
        first, second = payload["events"]
        self.assertEqual(first["seq"], 1)
        self.assertEqual(second["seq"], 2)
        self.assertEqual(first["data"].get("prompt_id"), "p")
        for forbidden in ("output", "traceback", "current_inputs",
                          "current_outputs"):
            self.assertNotIn(forbidden, first["data"])
        self.assertNotIn("output", first["data"]["nodes"]["7"])

    def test_ring_keeps_terminal_event(self):
        node = self._import()
        server = FakePromptServer()
        cap = getattr(node, "_RING_CAP", None) or node._RING.maxlen or 500
        for i in range(int(cap) + 25):
            server.send_sync("progress", {"prompt_id": "p", "value": i,
                                           "max": 1000})
        server.send_sync("execution_success", {"prompt_id": "p"})
        self._flush(node)
        payload = json.loads(self.mirror.read_text())
        self.assertEqual(len(payload["events"]), cap)
        self.assertEqual(payload["events"][-1]["type"], "execution_success")
        self.assertEqual(payload["seq"], payload["events"][-1]["seq"])

    def test_mirror_file_mode_is_0600(self):
        node = self._import()
        FakePromptServer().send_sync("progress", {"prompt_id": "p"})
        self._flush(node)
        mode = stat.S_IMODE(self.mirror.stat().st_mode)
        self.assertEqual(mode, 0o600, oct(mode))


def time_ns() -> int:
    import time
    return time.time_ns()


if __name__ == "__main__":
    unittest.main(verbosity=2)
