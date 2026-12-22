#!/usr/bin/env python3
"""API validation, finite JSON and graceful degradation."""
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
except Exception as _app_exc:  # app.py/collectors may be edited concurrently
    app_module = None
    _APP_IMPORT_ERROR = _app_exc
else:
    _APP_IMPORT_ERROR = None
import comfy  # noqa: E402
import config  # noqa: E402
import power  # noqa: E402
from harness import AppProcess, http_asgi, http_scope  # noqa: E402


def needs_app(fn):
    @functools.wraps(fn)
    def wrapper(self, *args, **kwargs):
        if app_module is None:
            # no silent skip: an import failure is a test failure, not a skip
            self.fail(f"app failed to import: {_APP_IMPORT_ERROR}")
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
        # the route passes the parsed window_s (E-5 phase 3); the stub
        # keeps the parameter shape and answers one fixed point
        app_module.history_points = lambda window_s=None: [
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
            # no silent skip: a start failure is a test failure
            self.fail(f"app failed to start: {exc}")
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


class ConfigEngineUrlTests(unittest.TestCase):
    """An IPv6 engine host must be bracketed in the engine URLs, and an
    empty RIG_WEB_DATA_DIR must not collapse DATA_DIR to the CWD."""

    def test_url_host_brackets_ipv6_and_keeps_ipv4(self):
        self.assertEqual(config._url_host("::1"), "[::1]")
        self.assertEqual(config._url_host("2001:db8::1"), "[2001:db8::1]")
        self.assertEqual(config._url_host("127.0.0.1"), "127.0.0.1")
        self.assertEqual(config._url_host("[::1]"), "[::1]")  # idempotent
        self.assertEqual(config._url_host(""), "127.0.0.1")

    def _import_config(self, env_overrides):
        env = dict(os.environ)
        env.update(env_overrides)
        proc = subprocess.run(
            [sys.executable, "-c",
             "import config;"
             " print(config.STRATA_API);"
             " print(config.STRATA_TELEMETRY);"
             " print(config.STRATA_METRICS);"
             " print(config.DATA_DIR)"],
            cwd=str(_bootstrap.SERVER_DIR), env=env,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            text=True, timeout=15)
        self.assertEqual(proc.returncode, 0, proc.stdout)
        return proc.stdout.splitlines()

    def test_ipv6_engine_host_is_bracketed_in_all_engine_urls(self):
        lines = self._import_config({
            "RIG_WEB_ENGINE_HOST": "fd00::1",
            "RIG_WEB_ENGINE_PORT": "8080",
            "RIG_WEB_FAKE": "1",
            "RIG_WEB_DATA_DIR": "/tmp/rig-web-cfg-url-test",
        })
        self.assertEqual(lines[0], "http://[fd00::1]:8080/v1/models")
        self.assertEqual(lines[1], "http://[fd00::1]:8080/v1/telemetry")
        self.assertEqual(lines[2], "http://[fd00::1]:8080/metrics")

    def test_empty_data_dir_env_falls_back_to_the_repo_default(self):
        # an empty env var means unset: without the `or` fallback Path("")
        # would make DATA_DIR the CWD (here: the tests' own directory)
        lines = self._import_config({
            "RIG_WEB_DATA_DIR": "",
            "RIG_WEB_FAKE": "0",
        })
        self.assertEqual(Path(lines[3]),
                         _bootstrap.SERVER_DIR.parent / "data")


class ConfigPortAndGlobTests(unittest.TestCase):
    """Ports fail fast outside 1..65535; STARTER_GLOB is a relative glob."""

    def _import_config(self, **overrides):
        with tempfile.TemporaryDirectory(prefix="rig-web-cfg-port-") as td:
            env = {k: v for k, v in os.environ.items()
                   if not k.startswith("RIG_WEB_")}
            env.update({
                "RIG_WEB_FAKE": "1",
                "RIG_WEB_DATA_DIR": td,
                "RIG_WEB_STRATA_DIR": td,
                "PYTHONDONTWRITEBYTECODE": "1",
            })
            for key, value in overrides.items():
                env[key] = str(value)
            return subprocess.run(
                [sys.executable, "-c",
                 "import config;"
                 " print(config.PORT);"
                 " print(config.ENGINE_PORT);"
                 " print(config.STARTER_GLOB)"],
                cwd=str(_bootstrap.SERVER_DIR), env=env,
                stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                text=True, timeout=15)

    def test_env_port_rejects_out_of_range_values(self):
        for bad in ("0", "65536", "-1"):
            with mock.patch.dict(os.environ, {"RIG_WEB_TEST_PORT": bad}):
                with self.assertRaises(SystemExit) as caught:
                    config._env_port("RIG_WEB_TEST_PORT", 8090)
            self.assertIn("RIG_WEB_TEST_PORT", str(caught.exception))
            self.assertIn("1..65535", str(caught.exception))
        with mock.patch.dict(os.environ, {"RIG_WEB_TEST_PORT": "65535"}):
            self.assertEqual(config._env_port("RIG_WEB_TEST_PORT", 8090),
                             65535)

    def test_both_configured_ports_are_validated(self):
        for name in ("RIG_WEB_PORT", "RIG_WEB_ENGINE_PORT"):
            for bad in ("0", "65536"):
                with self.subTest(name=name, bad=bad):
                    proc = self._import_config(**{name: bad})
                    self.assertNotEqual(proc.returncode, 0, proc.stdout)
                    self.assertIn(name, proc.stdout)
                    self.assertIn("1..65535", proc.stdout)

    def test_valid_ports_pass(self):
        proc = self._import_config(RIG_WEB_PORT="18090",
                                   RIG_WEB_ENGINE_PORT="18080")
        self.assertEqual(proc.returncode, 0, proc.stdout)
        self.assertEqual(proc.stdout.splitlines()[:2],
                         ["18090", "18080"])

    def test_empty_starter_glob_uses_the_default(self):
        proc = self._import_config(RIG_WEB_STARTER_GLOB="")
        self.assertEqual(proc.returncode, 0, proc.stdout)
        self.assertEqual(proc.stdout.splitlines()[2], "run-*.sh")

    def test_absolute_starter_glob_fails_fast(self):
        proc = self._import_config(RIG_WEB_STARTER_GLOB="/tmp/run-*.sh")
        self.assertNotEqual(proc.returncode, 0, proc.stdout)
        self.assertIn("RIG_WEB_STARTER_GLOB", proc.stdout)
        self.assertIn("absolute", proc.stdout)

    def test_relative_starter_glob_is_accepted(self):
        proc = self._import_config(RIG_WEB_STARTER_GLOB="sub/run-*.sh")
        self.assertEqual(proc.returncode, 0, proc.stdout)
        self.assertEqual(proc.stdout.splitlines()[2], "sub/run-*.sh")


class PowerActionIsolationTests(unittest.TestCase):
    """Per-action override resolution (a broken override of one action must
    not break the other), raw shell-line execution and reaping of the
    detached child."""

    @needs_app
    def _run(self, action, *, reboot_cmd="", shutdown_cmd=""):
        """Drive api_power with subprocess faked out; returns
        (response, run_mock, popen_mock, proc_mock, thread_mock)."""
        pre = mock.Mock(returncode=0, stderr="")
        proc = mock.Mock()
        with mock.patch.object(config, "POWER_ENABLED", "1"), \
                mock.patch.object(config, "POWER_REBOOT_CMD", reboot_cmd), \
                mock.patch.object(config, "POWER_SHUTDOWN_CMD", shutdown_cmd), \
                mock.patch.object(config, "FAKE", False), \
                mock.patch.object(subprocess, "run", return_value=pre) as run, \
                mock.patch.object(subprocess, "Popen",
                                  return_value=proc) as popen, \
                mock.patch.object(power.threading, "Thread") as thread:
            response = app_module.api_power(
                app_module.PowerRequest(action=action))
        return response, run, popen, proc, thread

    def test_default_reboot_preflights_sudo_and_reaps_the_child(self):
        response, run, popen, proc, thread = self._run("reboot")
        self.assertEqual(json.loads(response.body).get("ok"), True)
        run.assert_called_once()  # sudo preflight
        self.assertEqual(popen.call_args.args[0],
                         ["/bin/sh", "-c", "sleep 1; sudo -n /sbin/reboot"])
        thread.assert_called_once_with(target=proc.wait, daemon=True)

    def test_broken_shutdown_override_does_not_break_reboot(self):
        response, _run, popen, _proc, _thread = self._run(
            "reboot", shutdown_cmd='"')
        self.assertEqual(json.loads(response.body).get("ok"), True)
        self.assertIn("sudo -n /sbin/reboot", popen.call_args.args[0][2])

    def test_broken_override_of_the_selected_action_names_the_variable(self):
        response, _run, _popen, _proc, _thread = self._run(
            "reboot", reboot_cmd='"')
        self.assertEqual(response.status_code, 502)
        self.assertIn("RIG_WEB_POWER_REBOOT_CMD",
                      json.loads(response.body)["error"])

    def test_override_runs_as_a_shell_line_without_requoting(self):
        # the override is a shell command line: shlex.split must not become
        # a lossy parse-and-rejoin round trip
        response, run, popen, _proc, _thread = self._run(
            "reboot", reboot_cmd="echo a; reboot")
        self.assertEqual(json.loads(response.body).get("ok"), True)
        run.assert_not_called()  # argv[0] is not sudo -> no preflight
        self.assertEqual(popen.call_args.args[0][2],
                         "sleep 1; echo a; reboot")

    def test_whitespace_only_override_keeps_the_default(self):
        response, run, popen, _proc, _thread = self._run(
            "reboot", reboot_cmd="   ")
        self.assertEqual(json.loads(response.body).get("ok"), True)
        run.assert_called_once()
        self.assertEqual(popen.call_args.args[0][2],
                         "sleep 1; sudo -n /sbin/reboot")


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
