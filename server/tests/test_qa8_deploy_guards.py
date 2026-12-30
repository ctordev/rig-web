#!/usr/bin/env python3
"""deploy.sh guard tests.

The tests never deploy and never touch the rig:

* deploy.conf loading is probed behaviourally — deploy.sh runs in deploy
  mode, but every probe dies at the fail-fast validation (RIG_HOST /
  RIG_DIR / port checks) that precedes RIG_USER resolution over ssh, the
  gates and rsync, so nothing is created, fetched or deployed;
* the remaining checks extract single functions from deploy.sh and run
  them in a bash subprocess against stubs (fake ssh/rsync, fake
  interpreter, stubbed _restart_service/_cleanup);
* `deploy.sh --check` is read-only by design — RIG_CHECK_LOCAL=1, no ssh.

No server module is imported, so _bootstrap.ensure_test_env() is not needed.
"""
from __future__ import annotations

import fnmatch
import hashlib
import os
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

TESTS_DIR = Path(__file__).resolve().parent
REPO = TESTS_DIR.parent.parent
DEPLOY_SH = REPO / "deploy" / "deploy.sh"
UNIT_TEMPLATE = REPO / "deploy" / "rig-web.service"
CHECK_SH = REPO / "scripts" / "check.sh"
GATES_SH = REPO / "scripts" / "gates.sh"
ENSURE_VENV_SH = REPO / "scripts" / "ensure-venv.sh"
SMOKE_PY = TESTS_DIR / "smoke.py"
RUN_QA_PY = TESTS_DIR / "run_qa.py"
EXCLUDES_TXT = REPO / "deploy" / "rsync-excludes.txt"

_TIMEOUT = 60


def _deploy_text() -> str:
    return DEPLOY_SH.read_text(encoding="utf-8")


def _extract_func(text: str, name: str) -> str:
    """The body of `name() {` ... `}`.

    Every top-level function in deploy.sh opens at column 0. The closing
    brace is the first lone `}` (optional trailing whitespace/comment)
    OUTSIDE single-quoted strings: the ssh-script functions (_sync_venv,
    _rig_smoke, _install_comfy_node, ...) carry whole bash programs as
    single-quoted arguments, and those contain their own column-0
    `name() { ... }` definitions (venv_sig inside _sync_venv). Counting
    braces is not an option — the ssh scripts contain literal
    "{}.{}.{}|{}" strings. Per-line parity of `'` characters is the state;
    an apostrophe inside a comment would flip it, so deploy.sh must keep
    apostrophe-possessives out of function bodies (its comment lines with
    apostrophes are top-level, between functions).
    """
    lines = text.splitlines()
    open_re = re.compile(rf"{re.escape(name)}\(\) \{{[ \t]*(?:#.*)?$")
    one_line_re = re.compile(rf"{re.escape(name)}\(\) \{{(.*)\}}[ \t]*$")
    close_re = re.compile(r"[ \t]*\}[ \t]*(?:#.*)?")
    start = None
    for i, line in enumerate(lines):
        m = open_re.fullmatch(line)
        if m:
            start = i
            break
        if one_line_re.fullmatch(line):
            return line  # single-line function: the line IS the body
    if start is None:
        raise AssertionError(f"{name}() not found in deploy.sh")
    in_single = False
    for i in range(start + 1, len(lines)):
        line = lines[i]
        if not in_single and close_re.fullmatch(line):
            return "\n".join(lines[start:i + 1])
        in_single ^= line.count("'") % 2 == 1
    raise AssertionError(f"unterminated function {name}() in deploy.sh")


def _base_env(overrides: dict | None = None) -> dict:
    """Minimal env — a stray RIG_* in the caller must never leak in."""
    env = {
        "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
        "HOME": os.environ.get("HOME", "/root"),
    }
    env.update(overrides or {})
    return env


def _run_bash(script: str, overrides: dict | None = None):
    return subprocess.run(["bash", "-c", script], env=_base_env(overrides),
                          capture_output=True, text=True, timeout=_TIMEOUT)


def _run_deploy_mode(conf_text: str | None, overrides: dict | None,
                     tmp: str):
    """Run deploy.sh WITHOUT --check. Every probe must die at the fail-fast
    validation (before RIG_USER resolution over ssh, gates and rsync) — the
    assertions check the exact validation message, so a probe that ever gets
    past validation fails loudly instead of side-effecting. As insurance the
    PATH leads with stub npm/ssh/rsync that fail loudly instead of running
    the real thing, and TMPDIR contains the deploy lock inside the probe's
    temp dir."""
    stub_bin = Path(tmp) / "stub-bin"
    stub_bin.mkdir()
    for tool, rc in (("npm", 97), ("ssh", 98), ("rsync", 99)):
        p = stub_bin / tool
        p.write_text(f"#!/bin/sh\necho STUB-{tool}-reached >&2\n"
                     f"exit {rc}\n", encoding="utf-8")
        p.chmod(0o755)
    env = _base_env({
        "PATH": f"{stub_bin}:{os.environ.get('PATH', '/usr/bin:/bin')}",
        "TMPDIR": tmp,
        "RIG_USER": "rigweb-qa8",
        "RIG_HOME": "/home/rigweb-qa8",
    })
    if conf_text is None:
        env["RIG_DEPLOY_CONF"] = "/dev/null"
    else:
        conf = Path(tmp) / "deploy.conf"
        conf.write_text(conf_text, encoding="utf-8")
        env["RIG_DEPLOY_CONF"] = str(conf)
    env.update(overrides or {})
    return subprocess.run(["bash", str(DEPLOY_SH)], env=env,
                          capture_output=True, text=True, timeout=_TIMEOUT)


class ConfLoadingTests(unittest.TestCase):
    """deploy.conf is parsed as DATA in deploy mode and is never read in
    --check. The probes observe parsed values through the fail-fast
    validation messages, which carry the effective values."""

    SAFE_DIR = "/home/rigweb-qa8/rig-web"  # two segments under /home pass
    # the /home/<user> rule lexically; --check/deploy validation never
    # creates it

    def _probe(self, conf_text, overrides=None):
        with tempfile.TemporaryDirectory(prefix="rigweb-qa8-conf-") as tmp:
            proc = _run_deploy_mode(conf_text, overrides, tmp)
        self.assertNotEqual(proc.returncode, 0,
                            "probe must fail at validation, got rc=0: "
                            + proc.stdout)
        return proc

    def test_conf_fills_rig_host(self):
        # the conf's RIG_HOST passes the non-empty check — the failure moves
        # to RIG_DIR; with no conf at all the failure stays on RIG_HOST
        proc = self._probe("RIG_HOST=conf-host\n")
        self.assertIn("RIG_DIR is not set", proc.stderr)
        self.assertNotIn("RIG_HOST is not set", proc.stderr)
        proc = self._probe(None)
        self.assertIn("RIG_HOST is not set", proc.stderr)

    def test_conf_rig_dir_reaches_validation_as_data(self):
        proc = self._probe("RIG_DIR=conf-rel\n", {"RIG_HOST": "localhost"})
        self.assertIn("RIG_DIR='conf-rel' must be an absolute path",
                      proc.stderr)

    def test_env_wins_over_conf(self):
        proc = self._probe("RIG_WEB_PORT=9090\n",
                           {"RIG_HOST": "localhost",
                            "RIG_DIR": self.SAFE_DIR,
                            "RIG_WEB_PORT": "abc"})
        self.assertIn("RIG_WEB_PORT='abc' must be a number", proc.stderr)

    def test_set_but_empty_env_counts_as_set(self):
        # RIG_DIR="" in the environment is still set: the conf must not
        # "fill" it (${!name+x} semantics) — the failure stays on "is not
        # set" instead of showing the conf value. (RIG_WEB_PORT would not do:
        # ${RIG_WEB_PORT:-8090} silently replaces the empty value.)
        proc = self._probe("RIG_DIR=conf-rel\n",
                           {"RIG_HOST": "localhost", "RIG_DIR": ""})
        self.assertIn("RIG_DIR is not set", proc.stderr)
        self.assertNotIn("conf-rel", proc.stderr)

    def test_export_prefix_and_inline_comment(self):
        proc = self._probe("export RIG_DIR=rel # comment\n",
                           {"RIG_HOST": "localhost"})
        self.assertIn("RIG_DIR='rel' must be an absolute path",
                      proc.stderr)

    def test_garbage_lines_are_skipped(self):
        proc = self._probe(
            "# comment\n"
            "\n"
            "not an assignment\n"
            "EOF\n"          # single word, no '=' — must not be executed
            "BAD-NAME=1\n"   # not an identifier — must be skipped
            "  RIG_GROUP=indented\n"
            "export RIG_DIR=rel # c\n",
            {"RIG_HOST": "localhost"})
        self.assertIn("RIG_DIR='rel' must be an absolute path",
                      proc.stderr)

    def test_quoted_values(self):
        # matching simple quotes are stripped, the value keeps its spaces
        proc = self._probe('RIG_DIR="rel dir"\n', {"RIG_HOST": "localhost"})
        self.assertIn("RIG_DIR='rel dir' contains whitespace", proc.stderr)
        proc = self._probe("RIG_DIR='rel dir'\n", {"RIG_HOST": "localhost"})
        self.assertIn("RIG_DIR='rel dir' contains whitespace", proc.stderr)

    def test_code_in_conf_never_executes(self):
        # $( ), ` ` and ; chains in conf values stay DATA: the validation
        # message shows the literal chain, and no command ever runs
        with tempfile.TemporaryDirectory(prefix="rigweb-qa8-inject-") as tmp:
            conf = (f"RIG_HOST=$(touch {tmp}/pwned1)\n"
                    f"RIG_DIR=`touch {tmp}/pwned2`rel\n"
                    f"RIG_GROUP=rig; touch {tmp}/pwned3\n")
            proc = _run_deploy_mode(conf, None, tmp)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("RIG_DIR=", proc.stderr)
        for name in ("pwned1", "pwned2", "pwned3"):
            self.assertFalse((Path(tmp) / name).exists(),
                             f"{name} created — conf code was executed!")


class UnitRenderTests(unittest.TestCase):
    """The rendered unit's ExecStart and the nohup fallback must match the
    pkill pattern and the _remote_process_ok case patterns, and every
    template placeholder must be substituted by _render_unit."""

    RIG_DIR = "/home/rigrig/rig-web.v2"  # the dot guards _ere_escape
    RIG_USER = "rigrig"
    RIG_HOME = "/home/rigrig"
    RIG_GROUP = "rigrig"
    BUILD = "dev-abc123def456"

    @classmethod
    def setUpClass(cls):
        text = _deploy_text()
        script = "\n".join([
            "set -euo pipefail",
            f"HERE={shlex.quote(str(REPO))}",
            f"RIG_USER={shlex.quote(cls.RIG_USER)}",
            f"RIG_DIR={shlex.quote(cls.RIG_DIR)}",
            f"RIG_HOME={shlex.quote(cls.RIG_HOME)}",
            f"RIG_GROUP={shlex.quote(cls.RIG_GROUP)}",
            f"RIG_WEB_BUILD={shlex.quote(cls.BUILD)}",
            _extract_func(text, "_sed_escape"),
            _extract_func(text, "_render_unit"),
            "_render_unit",
        ]) + "\n"
        proc = _run_bash(script)
        assert proc.returncode == 0, f"unit render failed: {proc.stderr}"
        cls.unit = proc.stdout
        # _pkill_pattern built exactly the way deploy.sh builds it: through
        # _pkill_pattern_for (the function carries the contract, not strings)
        pat_script = "\n".join([
            "set -euo pipefail",
            f"RIG_DIR={shlex.quote(cls.RIG_DIR)}",
            _extract_func(text, "_ere_escape"),
            _extract_func(text, "_pkill_pattern_for"),
            'printf "%s\\n" "$(_pkill_pattern_for "$RIG_DIR")"',
        ]) + "\n"
        proc = _run_bash(pat_script)
        assert proc.returncode == 0, f"pattern build failed: {proc.stderr}"
        cls.pkill_pattern = proc.stdout.strip()
        # the nohup fallback cmdline, derived from the script itself
        cls.nohup_src = next(
            l for l in _extract_func(text, "_start_nohup").splitlines()
            if l.strip().startswith("setsid nohup"))

    def _python_pattern(self) -> re.Pattern:
        # POSIX [[:space:]] has no Python equivalent; expand it explicitly
        return re.compile(self.pkill_pattern.replace(
            "[[:space:]]", "[ \\t\\n\\r\\f\\v]"))

    def test_no_placeholders_remain(self):
        self.assertIsNone(re.search(r"@[A-Z][A-Z0-9_]*@", self.unit),
                          "unsubstituted placeholder in the rendered unit")

    def test_rendered_fields_carry_values(self):
        for frag in (f"User={self.RIG_USER}",
                     f"Group={self.RIG_GROUP}",
                     f"WorkingDirectory={self.RIG_DIR}",
                     f"Environment=HOME={self.RIG_HOME}",
                     f"Environment=RIG_WEB_BUILD={self.BUILD}"):
            self.assertIn(frag, self.unit)

    def test_placeholders_subset_of_render_names(self):
        # every @NAME@ in the template must have a sed line in _render_unit,
        # or the unit installs with a literal placeholder
        tpl = UNIT_TEMPLATE.read_text(encoding="utf-8")
        placeholders = set(re.findall(r"@[A-Z][A-Z0-9_]*@", tpl))
        sed_names = {"@" + n + "@" for n in
                     re.findall(r"s\|@([A-Z][A-Z0-9_]*)@\|",
                                _extract_func(_deploy_text(), "_render_unit"))}
        self.assertTrue(placeholders, "template has no placeholders?")
        self.assertLessEqual(placeholders, sed_names)

    def test_execstart_matches_pkill_pattern(self):
        # systemd execs through /usr/bin/env, which disappears from cmdline
        # after exec — the live process cmdline is what the cleanup step
        # must recognize
        execstart = next(l for l in self.unit.splitlines()
                         if l.startswith("ExecStart="))
        parts = execstart[len("ExecStart="):].split()
        self.assertEqual(parts[0], "/usr/bin/env")
        argv = [p for p in parts[1:]
                if not re.match(r"^[A-Za-z_][A-Za-z0-9_]*=", p)]
        cmdline = " ".join(argv)
        self.assertEqual(cmdline,
                         f"{self.RIG_DIR}/.venv/bin/python server/app.py")
        rx = self._python_pattern()
        self.assertIsNotNone(rx.match(cmdline),
                             f"systemd cmdline not matched: {cmdline}")
        # the nohup fallback: same venv layout, absolute script path
        self.assertIn('"$dir/.venv/bin/python"', self.nohup_src)
        tokens = [t.strip('"') for t in
                  self.nohup_src.split("nohup", 1)[1].split(">")[0].split()]
        nohup_cmdline = " ".join(t.replace("$dir", self.RIG_DIR)
                                 for t in tokens)
        self.assertEqual(nohup_cmdline,
                         f"{self.RIG_DIR}/.venv/bin/python "
                         f"{self.RIG_DIR}/server/app.py")
        self.assertIsNotNone(rx.match(nohup_cmdline),
                             f"nohup cmdline not matched: {nohup_cmdline}")

    def test_pattern_rejects_foreign_processes(self):
        rx = self._python_pattern()
        for cmdline in (
                "/home/rigrig/other/.venv/bin/python server/app.py",
                "/home/rigrig/rig-webXv2/.venv/bin/python server/app.py",
                f"bash {self.RIG_DIR}/deploy/deploy.sh",
                f"pgrep -f {self.pkill_pattern}",
        ):
            self.assertIsNone(rx.match(cmdline),
                              f"pattern wrongly matched: {cmdline}")

    def test_case_patterns_of_remote_process_ok(self):
        # the health probe's case globs must recognize both launch shapes of
        # THIS deploy and ignore other checkouts
        fn = _extract_func(_deploy_text(), "_remote_process_ok")
        self.assertIn('*"server/app.py"*', fn)
        case_line = next(l for l in fn.splitlines()
                         if '"$target/.venv/bin/python "' in l)
        inner = case_line.rstrip()
        self.assertTrue(inner.endswith(")"),
                        f"unexpected case line shape: {case_line}")
        inner = inner[:-1]  # drop the alternative terminator `)` — the `*`
        # before it belongs to the LAST pattern, not to the terminator
        globs = []
        for p in inner.split("|"):
            p = p.strip()
            # shape: "<glob>*" — a quoted prefix plus the trailing wildcard
            self.assertTrue(p.startswith('"') and p.endswith('"*'),
                            f"unexpected case pattern shape: {p}")
            globs.append(p[1:-2] + "*")
        self.assertEqual(len(globs), 2)
        target_glob, bare_glob = globs
        target_glob = target_glob.replace("$target", self.RIG_DIR)
        systemd_cmd = f"{self.RIG_DIR}/.venv/bin/python server/app.py"
        self.assertTrue(fnmatch.fnmatchcase(systemd_cmd, target_glob))
        self.assertTrue(fnmatch.fnmatchcase(
            f"{self.RIG_DIR}/.venv/bin/python {self.RIG_DIR}/server/app.py",
            target_glob))
        # relative launch: only the bare glob catches it
        self.assertTrue(fnmatch.fnmatchcase(".venv/bin/python server/app.py",
                                            bare_glob))
        # another checkout: neither glob (absolute) nor the cwd check would
        # accept it
        self.assertFalse(fnmatch.fnmatchcase(
            "/elsewhere/.venv/bin/python server/app.py", target_glob))


class SyncVenvTests(unittest.TestCase):
    """_sync_venv rebuild decisions, probed against a fake interpreter.

    The ssh block runs locally through a stub _ssh_bash (`bash -c "$script"
    _ "$@"`); the fake python prints $FAKE_SIG for -c and builds a venv
    skeleton for -m venv (bin/python echoing the signature baked at
    creation time, bin/pip exiting 0). The temp rig dir carries an empty
    server/requirements.txt — no pip ever touches the network.
    """

    RIG_PY = "3.11.2|cpython"
    OLD_PY = "3.9.9|cpython"

    @classmethod
    def setUpClass(cls):
        cls.func = _extract_func(_deploy_text(), "_sync_venv")

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="rigweb-qa8-venv-")
        self.addCleanup(self._tmp.cleanup)
        root = Path(self._tmp.name)
        self.rig = root / "rig"
        (self.rig / "server").mkdir(parents=True)
        (self.rig / "server" / "requirements.txt").write_text("",
                                                              encoding="utf-8")
        self.fakepy = root / "fakepy"
        self.fakepy.write_text(FAKE_PY, encoding="utf-8")
        self.fakepy.chmod(0o755)
        self.rig_dir = str(self.rig)

    def _req_want(self) -> str:
        digest = hashlib.sha256(
            (Path(self.rig_dir) / "server" / "requirements.txt")
            .read_bytes()).hexdigest()
        return f"sha256={digest}\n"

    def _sync(self, py_sig: str, extra_env: dict | None = None,
              expect_ok: bool = True):
        script = "\n".join([
            "set -euo pipefail",
            '_ssh_bash() { local script=$1; shift; bash -c "$script" _ "$@"; }',
            self.func,
            "_sync_venv",
        ]) + "\n"
        env = {
            "FAKE_SIG": py_sig,
            "RIG_DIR": self.rig_dir,
            "RIG_PYTHON": str(self.fakepy),
        }
        env.update(extra_env or {})
        proc = _run_bash(script, env)
        if expect_ok:
            self.assertEqual(proc.returncode, 0,
                             f"_sync_venv failed: {proc.stderr}")
        else:
            self.assertNotEqual(proc.returncode, 0,
                                "_sync_venv unexpectedly succeeded")
        return proc

    def _make_venv_with_sig(self, sig: str):
        """Pre-build a venv whose bin/python echoes `sig`.

        The dependency stamp matches the test requirements, so this isolates
        the interpreter/python-stamp behaviour the test is about.
        """
        proc = subprocess.run(
            [str(self.fakepy), "-m", "venv", str(Path(self.rig_dir) / ".venv")],
            env=_base_env({"FAKE_SIG": sig}),
            capture_output=True, text=True, timeout=_TIMEOUT)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        (Path(self.rig_dir) / ".venv" / ".rigweb-requirements").write_text(
            self._req_want(), encoding="utf-8")

    def _stamp_text(self) -> str | None:
        p = Path(self.rig_dir) / ".venv" / ".rigweb-python"
        return p.read_text(encoding="utf-8") if p.exists() else None

    def _want_stamp(self) -> str:
        return f"command={self.fakepy}\npython={self.RIG_PY}\n"

    def test_fresh_install_writes_two_line_stamp(self):
        self._sync(self.RIG_PY)
        venv = Path(self.rig_dir) / ".venv"
        self.assertTrue((venv / "bin" / "python").exists())
        self.assertEqual(self._stamp_text(), self._want_stamp())
        self.assertFalse((Path(self.rig_dir) / ".venv.old").exists())

    def test_matching_sig_and_stamp_is_a_noop(self):
        self._sync(self.RIG_PY)
        stamp = self._stamp_text()
        py = Path(self.rig_dir) / ".venv" / "bin" / "python"
        before = py.stat()
        self._sync(self.RIG_PY)
        self.assertEqual(self._stamp_text(), stamp)
        after = py.stat()
        self.assertEqual((before.st_ino, before.st_mtime_ns),
                         (after.st_ino, after.st_mtime_ns),
                         "venv was rebuilt although sig+stamp match")
        self.assertFalse((Path(self.rig_dir) / ".venv.old").exists())

    def test_interpreter_mismatch_rebuilds(self):
        # the old check only asked "does the venv python run": a working
        # venv with a DIFFERENT interpreter survived and the stamp was
        # rewritten to the new signature, hiding the mismatch
        self._make_venv_with_sig(self.OLD_PY)
        self._sync(self.RIG_PY)
        self.assertTrue((Path(self.rig_dir) / ".venv.old").exists(),
                        "mismatched venv must be swapped to .venv.old")
        self.assertEqual(self._stamp_text(), self._want_stamp())
        # the new venv really carries the requested interpreter
        proc = subprocess.run([str(Path(self.rig_dir) / ".venv/bin/python"),
                               "-c", "x"],
                              env=_base_env({"FAKE_SIG": self.RIG_PY}),
                              capture_output=True, text=True, timeout=_TIMEOUT)
        self.assertEqual(proc.stdout.strip(), self.RIG_PY)

    def test_old_format_stamp_forces_one_rebuild(self):
        # the local side used to write a one-line stamp; the rig side
        # compares two lines (command + signature) — a one-line stamp must
        # force exactly one staged rebuild
        self._make_venv_with_sig(self.RIG_PY)  # sig matches
        (Path(self.rig_dir) / ".venv" / ".rigweb-python").write_text(
            self.RIG_PY + "\n", encoding="utf-8")
        self._sync(self.RIG_PY)
        self.assertTrue((Path(self.rig_dir) / ".venv.old").exists(),
                        "stale one-line stamp must force a rebuild")
        self.assertEqual(self._stamp_text(), self._want_stamp())

    def test_missing_stamp_without_mismatch_keeps_venv(self):
        self._make_venv_with_sig(self.RIG_PY)  # sig matches, no stamp file
        self._sync(self.RIG_PY)
        self.assertFalse((Path(self.rig_dir) / ".venv.old").exists(),
                         "a missing stamp alone must not rebuild a healthy venv")
        self.assertEqual(self._stamp_text(), self._want_stamp())

    def test_requirements_change_rebuilds_staged(self):
        self._sync(self.RIG_PY)
        req = Path(self.rig_dir) / "server" / "requirements.txt"
        req.write_text("fastapi==0\n", encoding="utf-8")
        self._sync(self.RIG_PY)
        self.assertTrue((Path(self.rig_dir) / ".venv.old").exists(),
                        "a requirements change must rebuild into .venv.new")
        self.assertFalse((Path(self.rig_dir) / ".venv.new").exists())
        deps = (Path(self.rig_dir) / ".venv"
                / ".rigweb-requirements").read_text(encoding="utf-8")
        self.assertEqual(deps, self._req_want())

    def test_failed_dependency_install_keeps_live_venv(self):
        self._make_venv_with_sig(self.RIG_PY)
        (Path(self.rig_dir) / ".venv" / ".rigweb-python").write_text(
            self._want_stamp(), encoding="utf-8")
        old_deps = self._req_want()
        req = Path(self.rig_dir) / "server" / "requirements.txt"
        req.write_text("fastapi==0\n", encoding="utf-8")
        self._sync(self.RIG_PY, {"FAKE_PIP_RC": "1"}, expect_ok=False)
        venv = Path(self.rig_dir) / ".venv"
        self.assertTrue((venv / "bin" / "python").exists(),
                        "the live venv must survive a failed staged install")
        self.assertFalse((Path(self.rig_dir) / ".venv.old").exists(),
                         "the swap must not happen before pip succeeds")
        self.assertTrue((Path(self.rig_dir) / ".venv.new").exists(),
                        "the failed staging tree is left for diagnostics")
        self.assertEqual(
            (venv / ".rigweb-requirements").read_text(encoding="utf-8"),
            old_deps)

    def test_failed_swap_restores_live_venv(self):
        # The two renames of the swap are not atomic: a failure of the second
        # one must put .venv.old back instead of leaving no venv at all.
        self._make_venv_with_sig(self.RIG_PY)
        (Path(self.rig_dir) / ".venv" / ".rigweb-python").write_text(
            self._want_stamp(), encoding="utf-8")
        req = Path(self.rig_dir) / "server" / "requirements.txt"
        req.write_text("fastapi==0\n", encoding="utf-8")
        fakebin = Path(self._tmp.name) / "fakebin"
        fakebin.mkdir()
        mv = fakebin / "mv"
        mv.write_text(
            "#!/bin/sh\n"
            "if [ \"$1\" = .venv.new ] && [ \"$2\" = .venv ]; then exit 1; fi\n"
            "exec /bin/mv \"$@\"\n",
            encoding="utf-8")
        mv.chmod(0o755)
        self._sync(
            self.RIG_PY,
            {"PATH": f"{fakebin}:{os.environ.get('PATH', '/usr/bin:/bin')}"},
            expect_ok=False)
        venv = Path(self.rig_dir) / ".venv"
        self.assertTrue((venv / "bin" / "python").exists(),
                        "the previous venv must be restored")
        self.assertFalse((Path(self.rig_dir) / ".venv.old").exists(),
                         "the rollback must move .venv.old back")
        self.assertTrue((Path(self.rig_dir) / ".venv.new").exists(),
                        "the staged tree is left for diagnostics")


FAKE_PY = """#!/bin/sh
# fake python for the _sync_venv tests: -c prints $FAKE_SIG; -m venv DIR
# builds a skeleton whose bin/python echoes the signature baked at creation
# time and whose bin/pip exits 0 (requirements are empty in the test rig).
case "$1" in
  -c)
    printf '%s\\n' "$FAKE_SIG"
    ;;
  -m)
    d=$3
    baked=${FAKE_VENV_SIG-$FAKE_SIG}
    mkdir -p "$d/bin"
    printf '#!/bin/sh\\necho "%s"\\n' "$baked" > "$d/bin/python"
    printf '#!/bin/sh\\nexit %s\\n' "${FAKE_PIP_RC:-0}" > "$d/bin/pip"
    chmod +x "$d/bin/python" "$d/bin/pip"
    ;;
  *)
    exit 2
    ;;
esac
"""


class BackupPreviousTests(unittest.TestCase):
    """_backup_previous stages .prev.new and only replaces a healthy .prev
    after the new copy is complete."""

    @classmethod
    def setUpClass(cls):
        cls.func = _extract_func(_deploy_text(), "_backup_previous")

    def _run(self, fail_rsync: bool):
        tmp = tempfile.TemporaryDirectory(prefix="rigweb-qa8-backup-")
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        rig = root / "rig"
        rig.mkdir()
        (rig / "new.txt").write_text("new", encoding="utf-8")
        prev = root / "rig.prev"
        prev.mkdir()
        (prev / "old.txt").write_text("old", encoding="utf-8")
        fakebin = root / "bin"
        fakebin.mkdir()
        rsync = fakebin / "rsync"
        rsync.write_text(
            "#!/bin/sh\n"
            "if [ \"${FAKE_RSYNC_FAIL:-0}\" = 1 ]; then exit 1; fi\n"
            "n=$#\n"
            "eval \"src=\\${$((n-1))}\"\n"
            "eval \"dst=\\${$n}\"\n"
            "cp -a \"$src/.\" \"$dst/\"\n",
            encoding="utf-8")
        rsync.chmod(0o755)
        script = "\n".join([
            "set -uo pipefail",
            f"HERE={shlex.quote(str(REPO))}",
            f"RIG_DIR={shlex.quote(str(rig))}",
            f"PATH={shlex.quote(str(fakebin))}:$PATH",
            '_ssh_bash() { local script=$1; shift; '
            'bash -c "$script" _ "$@"; }',
            self.func,
            "_backup_previous",
            'echo "rc=$?"',
        ]) + "\n"
        proc = _run_bash(script, {"FAKE_RSYNC_FAIL": "1" if fail_rsync else "0"})
        self.assertEqual(proc.returncode, 0, proc.stderr)
        return rig, prev, proc

    def test_failed_backup_keeps_previous_backup(self):
        rig, prev, proc = self._run(fail_rsync=True)
        self.assertIn("rc=1", proc.stdout)
        self.assertEqual((prev / "old.txt").read_text(encoding="utf-8"), "old")
        self.assertFalse((prev / "new.txt").exists())
        self.assertFalse((rig.parent / "rig.prev.old").exists())

    def test_successful_backup_replaces_previous_backup(self):
        rig, prev, proc = self._run(fail_rsync=False)
        self.assertIn("rc=0", proc.stdout)
        self.assertEqual((prev / "new.txt").read_text(encoding="utf-8"), "new")
        self.assertFalse((prev / "old.txt").exists())
        self.assertFalse((rig.parent / "rig.prev.old").exists())
        self.assertFalse((rig.parent / "rig.prev.new").exists())


class InstallComfyNodeTests(unittest.TestCase):
    """_install_comfy_node passes the canonical exclude list to rsync and
    clears stale __pycache__ on the target. ssh and rsync are stubs: the ssh
    stub runs the remote script locally (the last argv word is the
    `bash -c ...` command string), the rsync stub records its argv."""

    @classmethod
    def setUpClass(cls):
        text = _deploy_text()
        cls.funcs = "\n".join([
            _extract_func(text, "_sh_quote"),
            _extract_func(text, "_ssh_bash_stdin"),
            _extract_func(text, "_ssh_bash"),
            _extract_func(text, "_install_comfy_node"),
        ])

    def _install(self, with_comfy_dir: bool = True):
        # the temp dir outlives the call: the assertions inspect its files
        tmp = tempfile.TemporaryDirectory(prefix="rigweb-qa8-comfy-")
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        comfy = root / "comfy"
        (comfy / "custom_nodes").mkdir(parents=True)
        stale = comfy / "custom_nodes" / "rigweb_progress" / "__pycache__"
        stale.mkdir(parents=True)
        (stale / "x.pyc").write_bytes(b"\x00stub\x00")
        argv_file = root / "rsync-argv.txt"
        lines = [
            "set -uo pipefail",
            f"HERE={shlex.quote(str(REPO))}",
            "RIG_HOST=localhost",
            "_rsync_ssh_cmd=ssh",  # top-level in deploy.sh, not a function
            f"RSYNC_ARGV_FILE={shlex.quote(str(argv_file))}",
            "SSH_ARGV=()",
            'ssh() { local cmd=${@: -1}; bash -c "$cmd"; }',
            'rsync() { printf "%s\\n" "$@" > "$RSYNC_ARGV_FILE"; }',
        ]
        if with_comfy_dir:
            lines.append(f"COMFY_DIR={shlex.quote(str(comfy))}")
        lines += [self.funcs, "_install_comfy_node"]
        proc = _run_bash("\n".join(lines) + "\n")
        argv = (argv_file.read_text(encoding="utf-8").splitlines()
                if argv_file.exists() else [])
        return proc, argv, stale, comfy

    def test_exclude_from_canonical_list_and_pycache_cleared(self):
        proc, argv, stale, comfy = self._install()
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("OK: node ->", proc.stdout)
        # the rsync argv carries the canonical exclude list and the target
        self.assertTrue(any(a.startswith("--exclude-from=") for a in argv),
                        f"no --exclude-from in rsync argv: {argv}")
        self.assertIn(f'--exclude-from={REPO / "deploy" / "rsync-excludes.txt"}',
                      argv)
        self.assertNotIn("--delete", argv)
        self.assertIn(str(comfy / "custom_nodes" / "rigweb_progress"),
                      " ".join(argv))
        # the stale __pycache__ under the target was removed remotely
        self.assertFalse(stale.exists(),
                         "__pycache__ must be cleared before rsync")
        self.assertTrue((comfy / "custom_nodes" / "rigweb_progress").is_dir())

    def test_no_comfy_dir_skips_quietly(self):
        proc, argv, stale, comfy = self._install(with_comfy_dir=False)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("note: COMFY_DIR is not set", proc.stdout)
        self.assertEqual(argv, [], "rsync must not run without COMFY_DIR")
        self.assertTrue(stale.exists(), "nothing must be touched")


class TarExcludesTests(unittest.TestCase):
    """_tar_exclude_patterns converts the canonical rsync-excludes.txt into
    tar --exclude shapes; verified against a real tar round-trip."""

    @classmethod
    def setUpClass(cls):
        cls.func = _extract_func(_deploy_text(), "_tar_exclude_patterns")

    def _patterns(self) -> list[str]:
        script = "\n".join([
            "set -euo pipefail",
            self.func,
            f"_tar_exclude_patterns {shlex.quote(str(EXCLUDES_TXT))}",
        ]) + "\n"
        proc = _run_bash(script)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        return proc.stdout.splitlines()

    def test_conversion_shapes(self):
        pats = self._patterns()
        # anchored patterns keep the root anchor (./name, trailing / cut)
        for anchored in ("./data", "./data-fake", "./.dev-data",
                         "./.dev-data2"):
            self.assertIn(anchored, pats)
        # unanchored patterns match at any depth (*/name) — deploy/deploy.conf
        # has no leading slash in the canonical list, so it is unanchored
        for unanchored in ("*/.git", "*/node_modules", "*/.venv",
                           "*/.venv.new", "*/.venv.old",
                           "*/__pycache__", "*/*.log", "*/.env",
                           "*/deploy/deploy.conf"):
            self.assertIn(unanchored, pats)
        # nothing survives as a raw rsync pattern (the converter must not
        # pass list syntax through to tar)
        for raw in ("/data/", "/data-fake/", ".git", "__pycache__", "*.log"):
            self.assertNotIn(raw, pats)

    def test_tar_round_trip(self):
        with tempfile.TemporaryDirectory(prefix="rigweb-qa8-tar-") as tmp:
            tree = Path(tmp) / "tree"
            for rel in ("keep.txt", "data/top.txt", "server/data/keep.txt",
                        ".git/cfg", "nested/.git/cfg", "top.log",
                        "deep/dir/x.log", ".env", "deploy/deploy.conf",
                        ".venv/bin/python", ".venv.new/bin/python",
                         ".venv.old/bin/python", "node_modules/pkg/index.js",
                        "server/__pycache__/mod.pyc"):
                p = tree / rel
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text("x", encoding="utf-8")
            script = "\n".join([
                "set -euo pipefail",
                f"HERE={shlex.quote(str(REPO))}",
                f"tree={shlex.quote(str(tree))}",
                self.func,
                "excludes=()",
                'while IFS= read -r pat; do excludes+=(--exclude "$pat"); '
                'done < <(_tar_exclude_patterns '
                '"$HERE/deploy/rsync-excludes.txt")',
                'tar -C "$tree" ${excludes[@]+"${excludes[@]}"} -cf - . '
                "| tar -tf -",
            ]) + "\n"
            proc = _run_bash(script)
            self.assertEqual(proc.returncode, 0, proc.stderr)
            entries = set(proc.stdout.splitlines())
        for rel in ("./keep.txt", "./server/data/keep.txt", "./server/",
                    "./nested/", "./deep/"):
            self.assertIn(rel, entries)
        for rel in ("./data/", "./data/top.txt", "./.git/", "./.git/cfg",
                    "./nested/.git/", "./nested/.git/cfg", "./top.log",
                    "./deep/dir/x.log", "./.env", "./deploy/deploy.conf",
                    "./.venv/", "./.venv/bin/python", "./.venv.new/",
                    "./.venv.new/bin/python", "./.venv.old/",
                    "./.venv.old/bin/python", "./node_modules/",
                    "./node_modules/pkg/index.js", "./server/__pycache__/",
                    "./server/__pycache__/mod.pyc"):
            self.assertNotIn(rel, entries)


class EnsureVenvTests(unittest.TestCase):
    """scripts/ensure-venv.sh: the stamp is two lines (command + signature,
    the same format as the rig side) and the second run is a no-op. A real
    python3 builds a throwaway venv from an EMPTY requirements file — the
    pip stub of an empty req list never touches the network."""

    def _run(self, root: Path, extra: dict | None = None):
        env = {"VENV_DIR": str(root / "venv"),
               "REQ": str(root / "requirements.txt"),
               "PYTHON": "python3"}
        env.update(extra or {})
        return subprocess.run(["bash", str(ENSURE_VENV_SH)],
                              env=_base_env(env), capture_output=True,
                              text=True, timeout=_TIMEOUT)

    def test_two_line_stamp_and_idempotent_rerun(self):
        with tempfile.TemporaryDirectory(prefix="rigweb-qa8-ensure-") as tmp:
            root = Path(tmp)
            (root / "requirements.txt").write_text("", encoding="utf-8")
            venv = root / "venv"
            proc = self._run(root)
            self.assertEqual(proc.returncode, 0, proc.stderr)
            sig = subprocess.run(
                ["python3", "-c",
                 'import sys; print("{}.{}.{}|{}".format('
                 "sys.version_info[0], sys.version_info[1], "
                 "sys.version_info[2], sys.implementation.name))"],
                capture_output=True, text=True, timeout=_TIMEOUT).stdout.strip()
            stamp = (venv / ".rigweb-python").read_text(encoding="utf-8")
            self.assertEqual(stamp, f"command=python3\npython={sig}\n")
            py = venv / "bin" / "python"
            self.assertTrue(py.exists())
            before = py.stat()
            proc = self._run(root)  # second run: nothing to do
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertEqual(
                (venv / ".rigweb-python").read_text(encoding="utf-8"), stamp)
            after = py.stat()
            self.assertEqual((before.st_ino, before.st_mtime_ns),
                         (after.st_ino, after.st_mtime_ns),
                         "the second run must not rebuild the venv")

    def test_healthy_repairs_missing_python_stamp_without_rebuild(self):
        # the rig side repairs a missing .rigweb-python stamp in place; the
        # local healthy path must do the same without rebuilding
        with tempfile.TemporaryDirectory(prefix="rigweb-qa8-ensure-") as tmp:
            root = Path(tmp)
            (root / "requirements.txt").write_text("", encoding="utf-8")
            venv = root / "venv"
            proc = self._run(root)
            self.assertEqual(proc.returncode, 0, proc.stderr)
            stamp = venv / ".rigweb-python"
            want = stamp.read_text(encoding="utf-8")
            py = venv / "bin" / "python"
            before = py.stat()
            stamp.unlink()
            proc = self._run(root)
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertTrue(stamp.exists(),
                            "the healthy branch must repair the missing stamp")
            self.assertEqual(stamp.read_text(encoding="utf-8"), want)
            after = py.stat()
            self.assertEqual((before.st_ino, before.st_mtime_ns),
                             (after.st_ino, after.st_mtime_ns),
                             "stamp repair must not rebuild the venv")

    def test_healthy_marker_touch_failure_is_best_effort(self):
        # the marker touch runs outside the rebuild lock; a failed touch (a
        # concurrent rebuild swapping the tree) must not fail a healthy run
        with tempfile.TemporaryDirectory(prefix="rigweb-qa8-ensure-") as tmp:
            root = Path(tmp)
            (root / "requirements.txt").write_text("", encoding="utf-8")
            venv = root / "venv"
            proc = self._run(root)
            self.assertEqual(proc.returncode, 0, proc.stderr)
            stamp = venv / ".rigweb-stamp"
            if stamp.exists():
                stamp.unlink()
            fakebin = root / "touchbin"
            fakebin.mkdir()
            touch = fakebin / "touch"
            touch.write_text("#!/bin/sh\nexit 1\n", encoding="utf-8")
            touch.chmod(0o755)
            proc = self._run(root, {
                "PATH": f"{fakebin}:{os.environ.get('PATH', '/usr/bin:/bin')}",
            })
            self.assertEqual(
                proc.returncode, 0,
                "a failed marker touch must not fail the healthy exit")

    def test_lock_lives_in_a_per_user_0700_dir_not_the_old_path(self):
        # the lock moved into ${TMPDIR}/rig-web-<uid> (0700); a pre-created
        # symlink at the old predictable path is never followed
        with tempfile.TemporaryDirectory(prefix="rigweb-qa8-ensure-") as tmp:
            root = Path(tmp) / "proj"
            root.mkdir()
            tmpd = Path(tmp) / "tmp"
            tmpd.mkdir()
            (root / "requirements.txt").write_text("", encoding="utf-8")
            venv = root / "venv"
            key = hashlib.sha256(
                os.path.realpath(str(venv)).encode()).hexdigest()[:16]
            victim = Path(tmp) / "victim"
            victim.write_text("VICTIM\n", encoding="utf-8")
            old_lock = tmpd / f"rig-web-venv-{key}.lock"
            old_lock.symlink_to(victim)
            proc = self._run(root, {"TMPDIR": str(tmpd)})
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertEqual(victim.read_text(encoding="utf-8"), "VICTIM\n")
            lockdir = tmpd / f"rig-web-{os.getuid()}"
            self.assertTrue(lockdir.is_dir())
            self.assertEqual(lockdir.stat().st_mode & 0o777, 0o700)
            self.assertEqual(lockdir.stat().st_uid, os.getuid())
            self.assertTrue((lockdir / f"rig-web-venv-{key}.lock").is_file())

    def test_no_unpinned_pip_upgrade(self):
        # the unpinned `pip install --upgrade pip` silently mutated the venv
        # on every rebuild; versions change only via requirements.txt now
        text = ENSURE_VENV_SH.read_text(encoding="utf-8")
        self.assertNotIn("--upgrade pip", text)

    def test_failed_swap_restores_previous_venv(self):
        # The two renames of the swap are not atomic: a failure of the second
        # one must put the old venv back instead of leaving none.
        with tempfile.TemporaryDirectory(prefix="rigweb-qa8-ensure-") as tmp:
            root = Path(tmp)
            req = root / "requirements.txt"
            req.write_text("", encoding="utf-8")
            venv = root / "venv"
            proc = self._run(root)
            self.assertEqual(proc.returncode, 0, proc.stderr)
            req.write_text("# changed\n", encoding="utf-8")
            fakebin = root / "bin"
            fakebin.mkdir()
            mv = fakebin / "mv"
            mv.write_text(
                "#!/bin/sh\n"
                "if [ \"$1\" = \"$FAIL_SRC\" ] && [ \"$2\" = \"$FAIL_DST\" ]; "
                "then exit 1; fi\n"
                "exec /bin/mv \"$@\"\n",
                encoding="utf-8")
            mv.chmod(0o755)
            proc = self._run(root, {
                "PATH": f"{fakebin}:{os.environ.get('PATH', '/usr/bin:/bin')}",
                "FAIL_SRC": str(root / "venv.new"),
                "FAIL_DST": str(venv),
            })
            self.assertNotEqual(proc.returncode, 0)
            self.assertTrue((venv / "bin" / "python").exists(),
                            "the previous venv must be restored")
            self.assertFalse((root / "venv.old").exists(),
                             "the rollback must move .venv.old back")
            self.assertTrue((root / "venv.new").exists(),
                            "the staged tree is left for diagnostics")


class OnExitTests(unittest.TestCase):
    """_on_exit prints a FAIL verdict for ANY non-zero deploy rc — the trap
    is installed before the backup step, so failures before rsync must also
    say what happened to the rig directory. _restart_service/_cleanup are
    stubs; nothing is deployed."""

    @classmethod
    def setUpClass(cls):
        cls.func = _extract_func(_deploy_text(), "_on_exit")

    def _run(self, *, rc: int, killed_old: int, rsync_started: int,
             complete: int = 0, restart_ok: bool = True):
        script = "\n".join([
            "set -uo pipefail",
            "MODE=deploy",
            "_deploy_step=\"probe\"",
            "_failed_line=",
            f"_rsync_started={rsync_started}",
            f"_killed_old={killed_old}",
            f"_deploy_complete={complete}",
            '_restart_service() { echo "STUB-RESTART"; '
            + ("return 0" if restart_ok else "return 1") + "; }",
            '_cleanup() { echo "STUB-CLEANUP"; }',
            self.func,
            f"(exit {rc})",
            "_on_exit",
        ]) + "\n"
        return _run_bash(script)

    def test_failure_before_rsync_says_rig_untouched(self):
        proc = self._run(rc=3, killed_old=0, rsync_started=0)
        self.assertEqual(proc.returncode, 3)
        self.assertIn("deploy aborted at step 'probe' (rc 3)", proc.stderr)
        self.assertIn("rsync did not run — the rig working directory is "
                      "untouched", proc.stderr)
        self.assertIn("STUB-CLEANUP", proc.stdout)
        self.assertNotIn("STUB-RESTART", proc.stdout)
        self.assertNotIn("old instance", proc.stderr)

    def test_failure_after_rsync_before_kill(self):
        proc = self._run(rc=3, killed_old=0, rsync_started=1)
        self.assertEqual(proc.returncode, 3)
        self.assertIn("the old instance keeps running", proc.stderr)
        self.assertIn("rollback: deploy/README.md", proc.stderr)
        self.assertNotIn("rsync did not run", proc.stderr)

    def test_failure_after_kill_attempts_restart(self):
        proc = self._run(rc=3, killed_old=1, rsync_started=1)
        self.assertEqual(proc.returncode, 3)
        self.assertIn("trying to bring the service back to a consistent "
                      "state (restart)", proc.stderr)
        self.assertIn("STUB-RESTART", proc.stdout)
        self.assertNotIn("automatic recovery failed", proc.stderr)

    def test_restart_failure_is_reported(self):
        proc = self._run(rc=3, killed_old=1, rsync_started=1,
                         restart_ok=False)
        self.assertIn("automatic recovery failed", proc.stderr)

    def test_success_or_complete_print_no_fail(self):
        proc = self._run(rc=0, killed_old=0, rsync_started=0)
        self.assertEqual(proc.returncode, 0)
        self.assertNotIn("FAIL", proc.stderr)
        proc = self._run(rc=5, killed_old=0, rsync_started=0, complete=1)
        self.assertEqual(proc.returncode, 5)
        self.assertNotIn("FAIL", proc.stderr)


class RestartServiceTests(unittest.TestCase):
    """A dead/unmanageable unit must not make an old process look restarted:
    only a build match counts; a still-running old process blocks nohup."""

    @classmethod
    def setUpClass(cls):
        cls.func = _extract_func(_deploy_text(), "_restart_service")

    def _run(self, *, systemctl_rc: int, process_rc: int, probe: str,
             nohup_rc: int = 0):
        script = "\n".join([
            "set -uo pipefail",
            "RIG_DIR=/home/rigrig/rig-web",
            "RIG_WEB_BUILD=build-1",
            "RIG_WEB_PORT=8090",
            f"_ssh_bash() {{ return {systemctl_rc}; }}",
            f"_remote_process_ok() {{ return {process_rc}; }}",
            f"_remote_build_probe() {{ printf '%s\\n' {shlex.quote(probe)}; }}",
            f"_start_nohup() {{ echo STUB-NOHUP; return {nohup_rc}; }}",
            "sleep() { :; }",
            self.func,
            "_restart_service",
        ]) + "\n"
        return _run_bash(script)

    def test_systemd_success_needs_no_probe(self):
        proc = self._run(systemctl_rc=0, process_rc=1, probe="unreachable")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertNotIn("STUB-NOHUP", proc.stdout)

    def test_old_process_with_matching_build_is_ok(self):
        proc = self._run(systemctl_rc=1, process_rc=0, probe="match")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("already running", proc.stdout)
        self.assertNotIn("STUB-NOHUP", proc.stdout)

    def test_old_process_without_build_match_is_an_error(self):
        for probe in ("missing", "mismatch:'old'", "unreachable"):
            proc = self._run(systemctl_rc=1, process_rc=0, probe=probe)
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("not manageable", proc.stderr)
            self.assertNotIn("STUB-NOHUP", proc.stdout)

    def test_no_live_process_falls_back_to_nohup(self):
        proc = self._run(systemctl_rc=1, process_rc=1, probe="unreachable")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("STUB-NOHUP", proc.stdout)


class CheckModeTests(unittest.TestCase):
    """End-to-end through `deploy.sh --check` (read-only)."""

    # A deploy-dir-looking path that must never exist: --check only realpath's
    # it. A fictitious user dir — two segments under /home pass the
    # /home/<user> rule lexically everywhere, whoever runs the tests (the
    # old version derived it from $HOME and broke when the home dir sat
    # under a forbidden prefix, e.g. a worktree under /tmp).
    SAFE_DIR = "/home/rigweb-qa8/rig-web"
    RIG_USER = "rigweb-qa8"
    RIG_HOME = "/home/rigweb-qa8"

    def _check(self, env_overrides: dict, conf_text: str | None = None):
        with tempfile.TemporaryDirectory(prefix="rigweb-qa8-check-") as tmp:
            if conf_text is None:
                conf = "/dev/null"
            else:
                conf = str(Path(tmp) / "deploy.conf")
                Path(conf).write_text(conf_text, encoding="utf-8")
            env = _base_env({
                "RIG_DEPLOY_CONF": conf,
                "RIG_CHECK_LOCAL": "1",  # never ssh from a guard test
                "RIG_USER": self.RIG_USER,
                "RIG_HOME": self.RIG_HOME,
            })
            env.update(env_overrides)
            return subprocess.run(["bash", str(DEPLOY_SH), "--check"],
                                  env=env, capture_output=True, text=True,
                                  timeout=_TIMEOUT)

    def test_env_port_beats_conf_port(self):
        # the env value reaches validation; --check does not read deploy.conf
        # at all, so the conf's port cannot replace it
        proc = self._check(
            {"RIG_HOST": "localhost", "RIG_DIR": self.SAFE_DIR,
             "RIG_WEB_PORT": "abc"},
            conf_text="RIG_WEB_PORT=8090\n")
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("RIG_WEB_PORT='abc'", proc.stderr)

    def test_check_fails_fast_without_host(self):
        # no built-in default — an unset RIG_HOST stops with a pointer
        proc = self._check({})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("RIG_HOST is not set", proc.stderr)

    def test_host_with_whitespace_is_rejected(self):
        proc = self._check({"RIG_HOST": "local host",
                            "RIG_DIR": self.SAFE_DIR})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("contains whitespace", proc.stderr)

    def test_host_starting_with_dash_is_rejected(self):
        # otherwise ssh would parse it as an option (e.g. -oProxyCommand=...)
        proc = self._check({"RIG_HOST": "-oProxyCommand=evil",
                            "RIG_DIR": self.SAFE_DIR})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("must not start with '-'", proc.stderr)

    def test_check_fails_fast_without_dir(self):
        proc = self._check({"RIG_HOST": "localhost"})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("RIG_DIR is not set", proc.stderr)

    def test_conf_rig_dir_does_not_leak_into_check(self):
        # the machine file's RIG_DIR must not feed --check — a guard run
        # without an explicit RIG_DIR fails instead of inheriting it
        proc = self._check({"RIG_HOST": "localhost"},
                           conf_text="RIG_DIR=/home/rigrig/leak\n")
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("RIG_DIR is not set", proc.stderr)

    def test_check_mode_never_reads_conf(self):
        # --check never loads deploy.conf: even a conf full of executable
        # code stays inert (finding: the old loader ran it through eval, and
        # --check only unset the leftovers afterwards)
        with tempfile.TemporaryDirectory(prefix="rigweb-qa8-inj-") as tmp:
            conf = (f"RIG_HOST=$(touch {tmp}/pwned1)\n"
                    f"RIG_DIR=$(touch {tmp}/pwned2)\n")
            proc = self._check({"RIG_HOST": "localhost",
                                "RIG_DIR": self.SAFE_DIR}, conf_text=conf)
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertIn("OK: canonical RIG_DIR=", proc.stderr)
            self.assertEqual(proc.stdout.strip(),
                             os.path.realpath(self.SAFE_DIR))
            for name in ("pwned1", "pwned2"):
                self.assertFalse((Path(tmp) / name).exists(),
                                 f"{name} created — conf code was executed!")

    def test_symlink_to_strata_is_resolved_and_rejected(self):
        # mirrors the scripts/check.sh guard: the symlink AND its Strata
        # target live under a fake RIG_HOME. The verdict must name the
        # Strata reason — possible only if realpath -m resolved the symlink
        # (otherwise the reason would be the /tmp system prefix).
        with tempfile.TemporaryDirectory(prefix="rigweb-qa8-link-") as tmp:
            guard_home = Path(tmp) / "guard-home"
            (guard_home / "Strata").mkdir(parents=True)
            link = Path(tmp) / "rigweb-strata-link"
            link.symlink_to(guard_home / "Strata")
            proc = self._check({"RIG_HOST": "localhost",
                                "RIG_HOME": str(guard_home),
                                "RIG_DIR": str(link)})
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("Strata directory", proc.stderr)

    def test_valid_check_passes_and_prints_path(self):
        proc = self._check({"RIG_HOST": "localhost", "RIG_DIR": self.SAFE_DIR})
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("OK: canonical RIG_DIR=", proc.stderr)
        self.assertEqual(proc.stdout.strip(), os.path.realpath(self.SAFE_DIR))

    def test_comfy_dir_whitespace_rejected(self):
        # COMFY_DIR ends up in remote targets — whitespace is refused
        proc = self._check({"RIG_HOST": "localhost",
                            "RIG_DIR": self.SAFE_DIR,
                            "COMFY_DIR": "/opt/my comfy"})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("COMFY_DIR=", proc.stderr)

    def test_custom_strata_dir_is_canonicalized_and_protected(self):
        with tempfile.TemporaryDirectory(prefix="rigweb-qa8-strata-") as tmp:
            strata = Path(tmp) / "checkout"
            (strata / "terminal").mkdir(parents=True)
            proc = self._check({"RIG_HOST": "localhost",
                                "RIG_DIR": str(strata / "terminal"),
                                "RIG_STRATA_DIR": str(strata)})
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("Strata directory", proc.stderr)

    def test_strata_inside_rig_dir_is_rejected(self):
        # rsync --delete deploys into RIG_DIR: a Strata tree under it would be
        # destroyed even though RIG_DIR itself is outside the checkout.
        proc = self._check(
            {"RIG_HOST": "localhost",
             "RIG_DIR": self.SAFE_DIR,
             "RIG_STRATA_DIR": self.SAFE_DIR + "/Strata"})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("contains the Strata directory", proc.stderr)

    def test_comfy_dir_must_be_absolute(self):
        proc = self._check({"RIG_HOST": "localhost",
                            "RIG_DIR": self.SAFE_DIR,
                            "COMFY_DIR": "relative/ComfyUI"})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("COMFY_DIR=", proc.stderr)
        self.assertIn("absolute", proc.stderr)

    def test_comfy_dir_inside_rig_dir_is_rejected(self):
        proc = self._check({"RIG_HOST": "localhost",
                            "RIG_DIR": self.SAFE_DIR,
                            "COMFY_DIR": self.SAFE_DIR + "/ComfyUI"})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("COMFY_DIR=", proc.stderr)
        self.assertIn("inside RIG_DIR", proc.stderr)

    def test_rig_dir_inside_comfy_dir_is_rejected(self):
        proc = self._check({"RIG_HOST": "localhost",
                            "RIG_DIR": self.SAFE_DIR,
                            "COMFY_DIR": "/home/rigweb-qa8"})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("COMFY_DIR=", proc.stderr)
        self.assertIn("inside COMFY_DIR", proc.stderr)

    def test_sibling_comfy_dir_is_accepted(self):
        proc = self._check({"RIG_HOST": "localhost",
                            "RIG_DIR": self.SAFE_DIR,
                            "COMFY_DIR": "/home/rigweb-qa8/ComfyUI"})
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(proc.stdout.strip(), os.path.realpath(self.SAFE_DIR))


class ShellGuardsTests(unittest.TestCase):
    """Textual pins for the gate-script fixes: the scripts are exercised by
    scripts/check.sh as a whole; these pin the shapes the audit round
    introduced so a refactor cannot silently drop them."""

    def test_gates_mktemp_failure_is_explicit(self):
        text = GATES_SH.read_text(encoding="utf-8")
        self.assertIn('_tmp=$(mktemp -d) || '
                      '{ echo "FAIL: mktemp -d failed" >&2; exit 1; }',
                      text)

    def test_check_sh_rsync_message_points_at_make_check(self):
        text = CHECK_SH.read_text(encoding="utf-8")
        self.assertIn("make check requires rsync", text)

    def test_free_port_single_source(self):
        # smoke.py and scripts/check.sh both delegate the bind-test to
        # _bootstrap.free_port — no second copy of the socket dance
        smoke = SMOKE_PY.read_text(encoding="utf-8")
        self.assertIn("from _bootstrap import free_port", smoke)
        self.assertNotIn("socket.socket(socket.AF_INET", smoke)
        check = CHECK_SH.read_text(encoding="utf-8")
        self.assertIn("from _bootstrap import free_port", check)

    def test_smoke_free_port_runs(self):
        # importing smoke.py is side-effect-free (main() runs only under
        # __main__); the delegated _free_port must return a real port
        proc = subprocess.run(
            [sys.executable, "-c",
             "import sys; sys.path.insert(0, 'server/tests'); "
             "import smoke; p = smoke._free_port(); "
             "assert isinstance(p, int) and 0 < p < 65536, p; "
             "print(p)"],
            cwd=str(REPO), capture_output=True, text=True, timeout=_TIMEOUT)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertTrue(proc.stdout.strip().isdigit(),
                        f"no port printed: {proc.stdout!r}")

    def test_gates_require_smoke_and_frontend_sse(self):
        text = GATES_SH.read_text(encoding="utf-8")
        self.assertIn("smoke.py", text)
        self.assertIn("sse.test.mjs", text)
        self.assertIn("node --test tests/*.test.mjs", text)
        self.assertIn("mandatory", text)
        self.assertNotIn("NOTE: server/tests/smoke.py is absent", text)

    def test_smoke_clean_env_isolates_comfy_mirror(self):
        proc = subprocess.run(
            [sys.executable, "-c",
             "import os, sys; sys.path.insert(0, 'server/tests'); "
             "import smoke; "
             "os.environ['RIGWEB_COMFY_PROGRESS']="
             "'/tmp/rigweb-comfy-progress.json'; "
             "env = smoke._clean_env(); "
             "print(env['RIGWEB_COMFY_PROGRESS'])"],
            cwd=str(REPO), capture_output=True, text=True, timeout=_TIMEOUT)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        path = proc.stdout.strip()
        self.assertNotEqual(path, "/tmp/rigweb-comfy-progress.json")
        self.assertIn("rigweb-smoke-comfy", path)

    def test_rig_smoke_is_host_isolated(self):
        text = _deploy_text()
        self.assertIn("RIG_WEB_SMOKE_ISOLATED=1", text)
        self.assertIn("RIG_WEB_TERM_ENABLED=0", text)
        self.assertIn("RIGWEB_COMFY_PROGRESS=", text)

    def test_harness_appprocess_sets_marker_stop_and_mirror(self):
        text = (TESTS_DIR / "harness.py").read_text(encoding="utf-8")
        self.assertIn('"RIG_WEB_STOP_SCRIPT": "rig-stop.sh"', text)
        self.assertIn('env["RIG_WEB_STOP_SCRIPT"] = "rig-stop.sh"', text)
        self.assertIn('env["RIGWEB_COMFY_PROGRESS"]', text)

    def test_run_qa_timeout_is_enforced(self):
        with tempfile.TemporaryDirectory(prefix="rigweb-qa8-timeout-") as tmp:
            root = Path(tmp)
            tests = root / "server" / "tests"
            tests.mkdir(parents=True)
            shutil.copy(RUN_QA_PY, tests / "run_qa.py")
            (tests / "test_qa_slow.py").write_text(
                "import time, unittest\n"
                "class Slow(unittest.TestCase):\n"
                "    def test_sleep(self):\n"
                "        time.sleep(5)\n",
                encoding="utf-8")
            proc = subprocess.run(
                [sys.executable, str(tests / "run_qa.py")],
                cwd=str(root),
                env=_base_env({"RIG_WEB_QA_TIMEOUT_SEC": "1"}),
                capture_output=True, text=True, timeout=30)
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("timed out after 1 s", proc.stdout + proc.stderr)


if __name__ == "__main__":
    unittest.main()