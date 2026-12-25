#!/usr/bin/env python3
"""TLS configuration guards (plan 2026-12-25, sections 3.3/3.4/5/7).

Never touches a real socket and never deploys:

* the config fail-fast is probed with fresh `import config` subprocesses
  (cert without key and vice versa must die naming the missing variable);
* the uvicorn ssl-argument assembly is verified without a socket — plus the
  pinned uvicorn actually accepts the keyword arguments;
* GET /api/tls/ca answers 404 without TLS, serves the public CA pem when
  configured and 404 when the CA file is missing; the session cookie gains
  the Secure attribute exactly under TLS;
* the deploy.sh TLS branch runs the REAL openssl against stubs: the CA is
  generated once and never regenerated, the leaf carries the SAN set of the
  plan (loopback included), the env-file write is idempotent with a .bak,
  a half CA is refused, without sudo -n the exact manual instruction is
  printed and the deploy continues;
* the health-check probe switches to https with --cacert exactly when the
  rig env file carries RIG_WEB_TLS_CERT.

The deploy-side helpers mirror test_qa8_deploy_guards (extraction + stubs).
"""
from __future__ import annotations

import json
import os
import re
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

import app as app_module  # noqa: E402
import config  # noqa: E402
from harness import http_asgi, http_scope  # noqa: E402
from test_qa8_deploy_guards import (_deploy_text, _extract_func,  # noqa: E402
                                    _run_deploy_mode)

SERVER_DIR = Path(_bootstrap.SERVER_DIR)
_TIMEOUT = 120


def _import_config(overrides: dict, data_dir: str):
    """A fresh `import config` in a clean environment: the fail-fast and
    the both/neither outcomes observed exactly as the service meets them."""
    env = {k: v for k, v in os.environ.items()
           if not k.startswith(("RIG_WEB_", "RIGWEB_"))}
    env.update({
        "PYTHONPATH": str(SERVER_DIR),
        "PYTHONDONTWRITEBYTECODE": "1",
        "RIG_WEB_FAKE": "1",
        "RIG_WEB_DATA_DIR": data_dir,
    })
    env.update(overrides)
    return subprocess.run(
        [sys.executable, "-c",
         "import config; print(config.TLS_ENABLED, config.TLS_CERT,"
         " config.TLS_KEY)"],
        env=env, capture_output=True, text=True, timeout=_TIMEOUT)


class ConfigFailFastTests(unittest.TestCase):
    """RIG_WEB_TLS_CERT without RIG_WEB_TLS_KEY (and vice versa) is a
    misconfiguration: the import dies naming the missing variable."""

    def test_cert_without_key_names_the_key(self):
        with tempfile.TemporaryDirectory(prefix="rigweb-qa13-cfg-") as tmp:
            proc = _import_config({"RIG_WEB_TLS_CERT": "/rig/tls/cert.pem"},
                                  tmp)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("RIG_WEB_TLS_KEY", proc.stderr)
        self.assertIn("RIG_WEB_TLS_CERT", proc.stderr)

    def test_key_without_cert_names_the_cert(self):
        with tempfile.TemporaryDirectory(prefix="rigweb-qa13-cfg-") as tmp:
            proc = _import_config({"RIG_WEB_TLS_KEY": "/rig/tls/key.pem"},
                                  tmp)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("RIG_WEB_TLS_CERT", proc.stderr)

    def test_both_set_enables_tls(self):
        with tempfile.TemporaryDirectory(prefix="rigweb-qa13-cfg-") as tmp:
            proc = _import_config({"RIG_WEB_TLS_CERT": "/rig/tls/cert.pem",
                                   "RIG_WEB_TLS_KEY": "/rig/tls/key.pem"},
                                  tmp)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(proc.stdout.split(),
                         ["True", "/rig/tls/cert.pem", "/rig/tls/key.pem"])

    def test_neither_set_stays_http(self):
        with tempfile.TemporaryDirectory(prefix="rigweb-qa13-cfg-") as tmp:
            proc = _import_config({}, tmp)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(proc.stdout.split(), ["False"])


class UvicornAssemblyTests(unittest.TestCase):
    """ssl_certfile/ssl_keyfile reach uvicorn.run exactly under TLS — the
    argument assembly verified without a socket, and the pinned uvicorn
    must actually accept the keywords."""

    def test_tls_kwargs_when_enabled(self):
        with mock.patch.object(config, "TLS_ENABLED", True), \
             mock.patch.object(config, "TLS_CERT", "/rig/tls/cert.pem"), \
             mock.patch.object(config, "TLS_KEY", "/rig/tls/key.pem"):
            self.assertEqual(app_module._uvicorn_tls_kwargs(),
                             {"ssl_certfile": "/rig/tls/cert.pem",
                              "ssl_keyfile": "/rig/tls/key.pem"})

    def test_no_tls_kwargs_when_disabled(self):
        with mock.patch.object(config, "TLS_ENABLED", False):
            self.assertEqual(app_module._uvicorn_tls_kwargs(), {})

    def test_pinned_uvicorn_accepts_the_ssl_kwargs(self):
        import inspect

        import uvicorn
        params = inspect.signature(uvicorn.Config.__init__).parameters
        self.assertIn("ssl_certfile", params)
        self.assertIn("ssl_keyfile", params)


class TlsCaEndpointTests(unittest.TestCase):
    """GET /api/tls/ca serves the public CA (not a secret) for device trust
    install; 404 while TLS is not configured or the CA file is missing."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="rigweb-qa13-ca-")
        self.addCleanup(self._tmp.cleanup)
        self.dir = Path(self._tmp.name)

    def test_404_when_tls_not_configured(self):
        with mock.patch.object(config, "TLS_ENABLED", False):
            status, _headers, body = http_asgi(
                app_module.app, http_scope("/api/tls/ca"))
        self.assertEqual(status, 404)
        self.assertEqual(json.loads(body),
                         {"ok": False, "error": "TLS is not configured"})

    def test_serves_the_ca_pem(self):
        pem = (b"-----BEGIN CERTIFICATE-----\nqa-ca-material\n"
               b"-----END CERTIFICATE-----\n")
        (self.dir / "ca.pem").write_bytes(pem)
        with mock.patch.object(config, "TLS_ENABLED", True), \
             mock.patch.object(config, "TLS_CERT",
                               str(self.dir / "cert.pem")):
            status, headers, body = http_asgi(
                app_module.app, http_scope("/api/tls/ca"))
        self.assertEqual(status, 200)
        self.assertEqual(body, pem)
        self.assertEqual(headers.get("content-type"), "application/x-pem-file")
        self.assertIn("rigweb_ca.pem", headers.get("content-disposition", ""))

    def test_404_when_the_ca_file_is_missing(self):
        with mock.patch.object(config, "TLS_ENABLED", True), \
             mock.patch.object(config, "TLS_CERT",
                               str(self.dir / "cert.pem")):
            status, _headers, body = http_asgi(
                app_module.app, http_scope("/api/tls/ca"))
        self.assertEqual(status, 404)
        self.assertIn("not found", json.loads(body)["error"])

    def test_session_cookie_is_secure_only_under_tls(self):
        login = ({"type": "http.request",
                  "body": json.dumps({"token": "qa-admin"}).encode(),
                  "more_body": False})
        scope = http_scope("/api/auth/login", "POST",
                           headers={"content-type": "application/json"})
        with mock.patch.object(config, "AUTH_ADMIN_TOKEN", "qa-admin"), \
             mock.patch.object(config, "TLS_ENABLED", True):
            status, headers, _body = http_asgi(app_module.app, scope,
                                               [dict(login)])
        self.assertEqual(status, 200)
        self.assertRegex(headers.get("set-cookie", ""), r"(?i)\bsecure\b")
        # and without TLS the cookie stays a plain http cookie
        with mock.patch.object(config, "AUTH_ADMIN_TOKEN", "qa-admin"), \
             mock.patch.object(config, "TLS_ENABLED", False):
            status, headers, _body = http_asgi(app_module.app, scope,
                                               [dict(login)])
        self.assertEqual(status, 200)
        self.assertNotRegex(headers.get("set-cookie", ""), r"(?i)\bsecure\b")


# ------------------------------------------------------------- deploy side
class DeployTlsValidationTests(unittest.TestCase):
    """RIG_WEB_TLS accepts only 1/0/empty; a bad value dies at the fail-fast
    validation (before any ssh), a good one passes it."""

    CONF = "RIG_HOST=rigweb-qa-tls\nRIG_DIR=/home/rigweb-qa-tls/rig-web\n"
    BASE_ENV = {"RIG_USER": "rigweb-qa-tls",
                "RIG_HOME": "/home/rigweb-qa-tls"}

    def _probe(self, tls_value, tmp):
        overrides = dict(self.BASE_ENV)
        if tls_value is not None:
            overrides["RIG_WEB_TLS"] = tls_value
        return _run_deploy_mode(self.CONF, overrides, tmp)

    def test_bad_values_fail_with_the_exact_message(self):
        for bad in ("2", "yes", "true", "on"):
            with self.subTest(bad=bad):
                with tempfile.TemporaryDirectory(prefix="rigweb-qa13-val-") \
                        as tmp:
                    proc = self._probe(bad, tmp)
                self.assertNotEqual(proc.returncode, 0)
                self.assertIn(
                    f"RIG_WEB_TLS='{bad}' must be 1 (TLS on), 0 or empty "
                    "(HTTP)", proc.stderr)

    def test_good_values_pass_the_tls_validation(self):
        # 0/empty/1 pass the TLS check; the probes then die at the stubbed
        # ssh (canonicalization) — never at RIG_WEB_TLS
        for good in ("", "0", "1"):
            with self.subTest(good=good):
                with tempfile.TemporaryDirectory(prefix="rigweb-qa13-val-") \
                        as tmp:
                    proc = self._probe(good, tmp)
                self.assertNotIn("RIG_WEB_TLS", proc.stderr)
                self.assertIn("STUB-ssh-reached", proc.stderr)


class _TlsScriptCase(unittest.TestCase):
    """Shared scaffolding for the _setup_tls / _remote_state_curl runs: the
    extracted function executes locally through a stub _ssh_bash, with stub
    sudo/curl in PATH and a throwaway rig dir + env file."""

    func_name = ""

    @classmethod
    def setUpClass(cls):
        cls.func = _extract_func(_deploy_text(), cls.func_name)

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="rigweb-qa13-deploy-")
        self.addCleanup(self._tmp.cleanup)
        root = Path(self._tmp.name)
        self.rig = root / "rig"
        self.rig.mkdir()
        self.etc = root / "etc"
        self.etc.mkdir()
        self.envfile = self.etc / "rig-web.env"
        self.bin = root / "bin"
        self.bin.mkdir()
        # deterministic sudo by default: unavailable (the deploy must warn
        # and continue, never touch the real sudo)
        self._write_stub("sudo", "#!/bin/sh\nexit 1\n")

    def _write_stub(self, name: str, body: str) -> Path:
        stub = self.bin / name
        stub.write_text(body, encoding="utf-8")
        stub.chmod(0o755)
        return stub

    def _write_sudo(self, succeeding: bool):
        # the real callers pass sudo -n ...: the stub strips the flag before
        # exec-ing the command (a failing stub simply exits 1)
        self._write_stub("sudo",
                         "#!/bin/sh\n[ \"$1\" = \"-n\" ] && shift\n"
                         + ("exec \"$@\"\n" if succeeding else "exit 1\n"))

    def _run(self, extra_env: dict | None = None):
        script = "\n".join([
            "set -euo pipefail",
            '_ssh_bash() { local script=$1; shift; bash -c "$script" _ "$@"; }',
            self.func,
            self.func_name,
        ]) + "\n"
        env = {
            "PATH": f"{self.bin}:{os.environ.get('PATH', '/usr/bin:/bin')}",
            "HOME": os.environ.get("HOME", "/root"),
            "RIG_DIR": str(self.rig),
            "RIG_WEB_ENV_FILE": str(self.envfile),
            # the health probe reads the port from the environment (deploy.sh
            # always has it; the extracted function relies on set -u safety)
            "RIG_WEB_PORT": "8090",
        }
        env.update(extra_env or {})
        return subprocess.run(["bash", "-c", script], env=env,
                              capture_output=True, text=True,
                              timeout=_TIMEOUT)

    @property
    def tls_dir(self) -> Path:
        return self.rig / "data" / "tls"


class SetupTlsTests(_TlsScriptCase):
    """The rig-side TLS step against the REAL openssl: generate once, keep
    the CA forever, reissue only the leaf, idempotent env write."""

    func_name = "_setup_tls"

    def _mode(self, path: Path) -> int:
        return stat.S_IMODE(path.stat().st_mode)

    def test_fresh_generation_permissions_and_san(self):
        self._write_sudo(succeeding=True)  # so the env file gets written
        hostname = subprocess.run(["hostname"], capture_output=True,
                                  text=True, timeout=10).stdout.strip()
        proc = self._run()
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("CA generated", proc.stdout)
        self.assertIn("leaf certificate generated", proc.stdout)
        tls = self.tls_dir
        for name in ("ca.pem", "ca.key", "cert.pem", "key.pem", "san.cnf"):
            self.assertTrue((tls / name).is_file(), name)
        self.assertFalse((tls / "csr.pem").exists(),
                         "the CSR must not linger")
        self.assertEqual(self._mode(self.tls_dir / "ca.key"), 0o600)
        self.assertEqual(self._mode(self.tls_dir / "key.pem"), 0o600)
        self.assertEqual(self._mode(self.tls_dir / "cert.pem"), 0o600)
        self.assertEqual(self._mode(self.tls_dir), 0o700)
        # the CA is a real CA and the leaf is signed by it (not self-signed)
        ca_text = subprocess.run(
            ["openssl", "x509", "-in", str(self.tls_dir / "ca.pem"),
             "-noout", "-text"],
            capture_output=True, text=True, timeout=30).stdout
        self.assertIn("CA:TRUE", ca_text)
        verify = subprocess.run(
            ["openssl", "verify", "-CAfile", str(self.tls_dir / "ca.pem"),
             str(self.tls_dir / "cert.pem")],
            capture_output=True, text=True, timeout=30)
        self.assertEqual(verify.returncode, 0, verify.stderr)
        # the leaf SAN set of the plan: hostname, rig.local, localhost,
        # 127.0.0.1 (the rig IP joins when the host reports one); the exact
        # IP:/DNS: form lives in the CSR config, openssl renders the
        # installed extension as "IP Address:" in -text output
        hostname = subprocess.run(["hostname"], capture_output=True,
                                  text=True, timeout=10).stdout.strip()
        san_cnf = (self.tls_dir / "san.cnf").read_text(encoding="utf-8")
        for san in (f"DNS:{hostname}", "DNS:rig.local", "DNS:localhost",
                    "IP:127.0.0.1"):
            self.assertIn(san, san_cnf)
        leaf_text = subprocess.run(
            ["openssl", "x509", "-in", str(self.tls_dir / "cert.pem"),
             "-noout", "-text"],
            capture_output=True, text=True, timeout=30).stdout
        for san in (f"DNS:{hostname}", "DNS:rig.local", "DNS:localhost",
                    "IP Address:127.0.0.1"):
            self.assertIn(san, leaf_text)
        # the env file carries both lines
        lines = self.envfile.read_text(encoding="utf-8").splitlines()
        self.assertEqual(lines, [
            f"RIG_WEB_TLS_CERT={self.rig}/data/tls/cert.pem",
            f"RIG_WEB_TLS_KEY={self.rig}/data/tls/key.pem",
        ])

    def test_rerun_keeps_the_ca_and_the_env_file(self):
        self._write_sudo(succeeding=True)  # the env file must exist after run 1
        first = self._run()
        self.assertEqual(first.returncode, 0, first.stderr)
        ca_before = (self.tls_dir / "ca.pem").read_bytes()
        ca_mtime = (self.tls_dir / "ca.pem").stat().st_mtime_ns
        cert_before = (self.tls_dir / "cert.pem").read_bytes()
        env_before = self.envfile.read_text(encoding="utf-8")
        second = self._run()
        self.assertEqual(second.returncode, 0, second.stderr)
        self.assertIn("CA already present", second.stdout)
        self.assertIn("leaf certificate already present", second.stdout)
        self.assertIn("already carries the TLS lines", second.stdout)
        # the trust anchor is untouched — content AND mtime
        self.assertEqual((self.tls_dir / "ca.pem").read_bytes(), ca_before)
        self.assertEqual((self.tls_dir / "ca.pem").stat().st_mtime_ns,
                         ca_mtime)
        self.assertEqual((self.tls_dir / "cert.pem").read_bytes(),
                         cert_before)
        # no duplicated env lines
        self.assertEqual(self.envfile.read_text(encoding="utf-8"), env_before)
        text = self.envfile.read_text(encoding="utf-8")
        self.assertEqual(text.count("RIG_WEB_TLS_CERT="), 1)
        self.assertEqual(text.count("RIG_WEB_TLS_KEY="), 1)

    def test_existing_env_entries_survive_with_a_bak(self):
        self.envfile.write_text("RIG_WEB_KEEP=1\n", encoding="utf-8")
        proc = self._run()
        self.assertEqual(proc.returncode, 0, proc.stderr)
        text = self.envfile.read_text(encoding="utf-8")
        self.assertIn("RIG_WEB_KEEP=1", text)
        self.assertIn("RIG_WEB_TLS_CERT=", text)
        self.assertIn("RIG_WEB_TLS_KEY=", text)
        bak = self.etc / "rig-web.env.bak"
        self.assertTrue(bak.exists(), "the previous env file must be kept")
        self.assertEqual(bak.read_text(encoding="utf-8"),
                         "RIG_WEB_KEEP=1\n")

    def test_partial_tls_lines_are_replaced_not_duplicated(self):
        self.envfile.write_text("RIG_WEB_KEEP=1\n"
                                "RIG_WEB_TLS_CERT=/old/tls/cert.pem\n",
                                encoding="utf-8")
        proc = self._run()
        self.assertEqual(proc.returncode, 0, proc.stderr)
        text = self.envfile.read_text(encoding="utf-8")
        self.assertIn("RIG_WEB_KEEP=1", text)
        self.assertNotIn("/old/tls/cert.pem", text)
        self.assertEqual(text.count("RIG_WEB_TLS_CERT="), 1)
        self.assertEqual(text.count("RIG_WEB_TLS_KEY="), 1)
        self.assertIn(f"RIG_WEB_TLS_CERT={self.rig}/data/tls/cert.pem", text)

    def test_half_ca_is_refused_without_regenerating(self):
        self.tls_dir.mkdir(parents=True)
        (self.tls_dir / "ca.pem").write_text("not a ca\n", encoding="utf-8")
        proc = self._run()
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("half CA", proc.stderr)
        self.assertIn("refusing to regenerate", proc.stderr)
        # the trust anchor candidate is untouched
        self.assertEqual((self.tls_dir / "ca.pem").read_text(encoding="utf-8"),
                         "not a ca\n")
        self.assertFalse((self.tls_dir / "ca.key").exists())

    def test_without_sudo_the_instruction_prints_and_deploy_continues(self):
        # the default stub: sudo always fails (never the real sudo)
        proc = self._run()
        self.assertEqual(proc.returncode, 0,
                         "the missing sudo -n must NOT fail the deploy")
        self.assertIn("WARN", proc.stderr)
        self.assertIn("sudo tee -a", proc.stderr)
        self.assertIn(str(self.envfile), proc.stderr)
        # the TLS material exists anyway; the env file was not created
        self.assertTrue((self.tls_dir / "ca.pem").is_file())
        self.assertFalse(self.envfile.exists())

    def test_sudo_writable_env_file_is_written_through_sudo(self):
        self._write_sudo(succeeding=True)
        proc = self._run()
        self.assertEqual(proc.returncode, 0, proc.stderr)
        text = self.envfile.read_text(encoding="utf-8")
        self.assertEqual(text.splitlines(), [
            f"RIG_WEB_TLS_CERT={self.rig}/data/tls/cert.pem",
            f"RIG_WEB_TLS_KEY={self.rig}/data/tls/key.pem",
        ])


class HealthProbeTests(_TlsScriptCase):
    """The health/build probe reads the rig env file: RIG_WEB_TLS_CERT there
    switches it to https with --cacert <dir of the cert>/ca.pem."""

    func_name = "_remote_state_curl"

    def setUp(self):
        super().setUp()
        self.curl_args = Path(self._tmp.name) / "curl-args.txt"
        self._write_stub(
            "curl",
            "#!/bin/sh\nprintf '%s\\n' \"$@\" > \"$CURL_ARGS\"\nexit 0\n")

    def _probe(self, envfile_text: str | None):
        if envfile_text is None:
            self.envfile.unlink(missing_ok=True)
        else:
            self.envfile.write_text(envfile_text, encoding="utf-8")
        return self._run({"CURL_ARGS": str(self.curl_args)})

    def _args(self) -> list[str]:
        return self.curl_args.read_text(encoding="utf-8").splitlines()

    def test_plain_http_without_tls_lines(self):
        proc = self._probe("RIG_WEB_KEEP=1\n")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        args = self._args()
        self.assertEqual(args[-1], "http://127.0.0.1:8090/api/state")
        self.assertNotIn("--cacert", args)

    def test_https_with_cacert_when_tls_cert_is_set(self):
        proc = self._probe("RIG_WEB_TLS_CERT=/rig/data/tls/cert.pem\n")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        args = self._args()
        self.assertEqual(args[-1], "https://127.0.0.1:8090/api/state")
        self.assertIn("--cacert", args)
        self.assertEqual(args[args.index("--cacert") + 1],
                         "/rig/data/tls/ca.pem")

    def test_missing_env_file_stays_http(self):
        proc = self._probe(None)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        args = self._args()
        self.assertEqual(args[-1], "http://127.0.0.1:8090/api/state")
        self.assertNotIn("--cacert", args)


class DeployTlsStructureTests(unittest.TestCase):
    """The TLS step runs only under RIG_WEB_TLS=1, before the unit restart;
    the health loop and the build probe both go through the TLS-aware probe
    (the old inline http curl is gone)."""

    @classmethod
    def setUpClass(cls):
        cls.text = _deploy_text()

    def test_tls_step_is_guarded_by_the_flag(self):
        pattern = re.compile(
            r'if \[ "\$RIG_WEB_TLS" = 1 \]; then\n'
            r'[^\n]*\n'          # the _step announcement
            r'[^\n]*_setup_tls\n'
            r'fi')
        self.assertRegex(self.text, pattern)

    def test_health_loop_and_build_probe_use_the_tls_aware_curl(self):
        self.assertIn("state=$(_remote_state_curl)", self.text)
        probe = _extract_func(self.text, "_remote_build_probe")
        self.assertIn("$(_remote_state_curl)", probe)
        # the old inline probe is gone (both call sites were replaced)
        self.assertNotIn('curl -sf -m 5 "$1"', self.text)

    def test_env_file_seam_defaults_to_the_system_path(self):
        # RIG_WEB_ENV_FILE is a test seam only: the production default is
        # /etc/rig-web.env inside the remote scripts
        probe = _extract_func(self.text, "_remote_state_curl")
        self.assertIn("RIG_WEB_ENV_FILE:-/etc/rig-web.env", probe)
        tls = _extract_func(self.text, "_setup_tls")
        self.assertIn("RIG_WEB_ENV_FILE:-/etc/rig-web.env", tls)


if __name__ == "__main__":
    unittest.main(verbosity=2)
