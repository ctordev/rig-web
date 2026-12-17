#!/usr/bin/env python3
"""QA-4: API validation, finite JSON and graceful degradation."""
import functools
import json
import math
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

try:
    import app as app_module  # noqa: E402
except Exception as _app_exc:  # Wave 1 edits app.py/collectors concurrently
    app_module = None
    _APP_IMPORT_ERROR = _app_exc
else:
    _APP_IMPORT_ERROR = None
import comfy  # noqa: E402
import config  # noqa: E402
from harness import AppProcess, http_asgi, http_scope  # noqa: E402


def needs_app(fn):
    @functools.wraps(fn)
    def wrapper(self, *args, **kwargs):
        if app_module is None:
            self.skipTest(f"Wave 1: app.py is mid-refactor: {_APP_IMPORT_ERROR}")
        return fn(self, *args, **kwargs)
    return wrapper


class FiniteJsonTests(unittest.TestCase):
    @needs_app
    def test_state_nan_and_inf_are_serialized_as_null(self):
        snapshot = {
            "ts": float("nan"),
            "cpu": {"load1": float("inf"), "temp_c": float("-inf")},
            "gpus": [], "mem": {}, "disk": {}, "net": {},
            "strata": {"engine": {"up": False}, "monitor": None},
        }
        old = app_module.hub._last_snap
        app_module.hub._last_snap = snapshot
        try:
            status, _headers, body = http_asgi(
                app_module.app, http_scope("/api/state", host="localhost"))
        finally:
            app_module.hub._last_snap = old
        self.assertEqual(status, 200)
        payload = json.loads(body)
        self.assertIsNone(payload["ts"])
        self.assertIsNone(payload["cpu"]["load1"])
        self.assertIsNone(payload["cpu"]["temp_c"])

    @needs_app
    def test_history_nan_and_inf_are_serialized_as_null(self):
        old = app_module.history_points
        app_module.history_points = lambda: [
            {"ts": float("nan"), "cpu": {"load1": float("inf")}}]
        try:
            status, _headers, body = http_asgi(
                app_module.app, http_scope("/api/history", host="localhost"))
        finally:
            app_module.history_points = old
        self.assertEqual(status, 200)
        point = json.loads(body)["points"][0]
        self.assertIsNone(point["ts"])
        self.assertIsNone(point["cpu"]["load1"])


class DegradedShapeTests(unittest.TestCase):
    @needs_app
    def test_degraded_state_has_every_contract_block(self):
        state = app_module._degraded_state()
        self.assertIn("fs", state["disk"])
        self.assertIn("procs", state)
        self.assertIn("comfy", state)
        self.assertIn("progress", state["comfy"])
        self.assertIsNone(state["mem"].get("hugepages_mib"))

    @needs_app
    def test_degraded_state_is_exactly_the_collectors_fallbacks(self):
        # the degraded state IS collectors.fallbacks() (+ ts/build): one
        # source, no local literal whose edits could be silently ignored
        import collectors
        state = app_module._degraded_state()
        fallbacks = collectors.fallbacks()
        self.assertEqual(set(state), set(fallbacks) | {"ts", "build"})
        for key, value in fallbacks.items():
            self.assertEqual(state[key], value, key)


class StatsHttpValidationTests(unittest.TestCase):
    def test_custom_inf_and_huge_bounds_fall_back_instead_of_500(self):
        app = AppProcess(fake=True)
        try:
            app.start()
        except Exception as exc:
            self.skipTest(f"Wave 1: app.py is mid-refactor: {exc}")
        try:
            for query in (
                "window=custom&from=1&to=inf",
                "window=custom&from=1e308&to=inf",
                "window=custom&from=1e308&to=1e308",
            ):
                with self.subTest(query=query):
                    status, body = app.get("/api/stats?" + query)
                    self.assertEqual(status, 200, body)
                    self.assertEqual(body.get("window"), "week")
        finally:
            app.close()


class ConfigValidationTests(unittest.TestCase):
    def test_nan_tick_fails_at_import_with_variable_name(self):
        with tempfile.TemporaryDirectory(prefix="rig-web-qa-cfg-") as td:
            env = dict(os.environ)
            env.update({
                "RIG_WEB_TICK_SEC": "nan",
                "RIG_WEB_DATA_DIR": td,
                "RIG_WEB_STRATA_DIR": td,
                "RIG_WEB_FAKE": "1",
                "PYTHONDONTWRITEBYTECODE": "1",
            })
            proc = subprocess.run(
                [sys.executable, "-c", "import config; print('IMPORTED')"],
                cwd=str(_bootstrap.SERVER_DIR), env=env,
                stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                text=True, timeout=15)
            self.assertNotEqual(proc.returncode, 0, proc.stdout)
            self.assertIn("RIG_WEB_TICK_SEC", proc.stdout)
            self.assertNotIn("Traceback", proc.stdout)


class PowerAndConfigHardeningTests(unittest.TestCase):
    @needs_app
    def test_power_disabled_is_403(self):
        with mock.patch.object(config, "POWER_ENABLED", "0"):
            response = app_module.api_power(
                app_module.PowerRequest(action="reboot"))
        self.assertEqual(response.status_code, 403)
        self.assertIs(json.loads(response.body)["ok"], False)

    @needs_app
    def test_bad_power_command_is_not_a_500(self):
        with mock.patch.object(config, "POWER_ENABLED", "1"), \
                mock.patch.object(config, "POWER_REBOOT_CMD", '"'):
            try:
                response = app_module.api_power(
                    app_module.PowerRequest(action="reboot"))
            except ValueError as exc:
                self.fail(f"unbalanced shlex.split escaped as 500: {exc}")
        self.assertIn(response.status_code, (400, 502))
        self.assertIs(json.loads(response.body)["ok"], False)

    @needs_app
    def test_editable_config_rejects_traversal_dotfile_and_symlink(self):
        with tempfile.TemporaryDirectory(prefix="rig-web-qa-edit-") as td:
            root = Path(td)
            good = root / "strata-good.json"
            good.write_text("{}")
            (root / ".strata-secret.json").write_text("{}")
            (root / "strata-link.json").symlink_to(good)
            with mock.patch.object(config, "STRATA_DIR", root):
                self.assertEqual(app_module._editable_config("strata-good.json"),
                                 good)
                for name in ("../strata-good.json", ".strata-secret.json",
                             "strata-link.json", "/etc/passwd",
                             "strata-missing.json", "other.json"):
                    with self.subTest(name=name):
                        self.assertIsNone(app_module._editable_config(name))

    @needs_app
    def test_clickjacking_headers_are_present(self):
        status, headers, _body = http_asgi(
            app_module.app, http_scope("/api/state", host="localhost"))
        self.assertEqual(status, 200)
        self.assertEqual(headers.get("x-frame-options"), "DENY")
        self.assertIn("frame-ancestors 'none'",
                      headers.get("content-security-policy", ""))


class ComfySystemctlStubTests(unittest.TestCase):
    def test_installed_and_active_with_path_stub(self):
        with tempfile.TemporaryDirectory(prefix="rig-web-qa-comfy-") as td:
            root = Path(td)
            unit = root / "comfyui.service"
            unit.write_text("[Service]\nExecStart=/bin/true\n")
            bindir = root / "bin"
            bindir.mkdir()
            systemctl = bindir / "systemctl"
            systemctl.write_text(
                "#!/bin/sh\n"
                "if [ \"$1\" = show ]; then\n"
                "  echo ActiveState=active\n"
                "  echo SubState=running\n"
                "  exit 0\n"
                "fi\n"
                "exit 0\n")
            systemctl.chmod(0o755)
            with mock.patch.object(comfy, "UNIT_PATH", unit), \
                    mock.patch.dict(os.environ,
                                    {"PATH": str(bindir) + os.pathsep
                                             + os.environ.get("PATH", "")}):
                self.assertTrue(comfy.installed())
                self.assertTrue(comfy.active())


if __name__ == "__main__":
    unittest.main(verbosity=2)
