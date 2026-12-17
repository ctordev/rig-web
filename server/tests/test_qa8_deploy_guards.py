#!/usr/bin/env python3
"""QA-8: deploy.sh guard tests for the review fixes (B1, E1, E5а-в, E6, K40).

The tests never deploy and never touch the rig. They either extract the
functions from deploy.sh and run them in a bash subprocess against stub conf
files, or run `deploy.sh --check` — read-only by design — with
RIG_DEPLOY_CONF pointed at a stub and RIG_CHECK_LOCAL=1 (no ssh anywhere).

No server module is imported, so _bootstrap.ensure_test_env() is not needed.
"""
from __future__ import annotations

import fnmatch
import os
import re
import shlex
import subprocess
import tempfile
import unittest
from pathlib import Path

TESTS_DIR = Path(__file__).resolve().parent
REPO = TESTS_DIR.parent.parent
DEPLOY_SH = REPO / "deploy" / "deploy.sh"
UNIT_TEMPLATE = REPO / "deploy" / "rig-web.service"

_TIMEOUT = 60


def _deploy_text() -> str:
    return DEPLOY_SH.read_text(encoding="utf-8")


def _extract_func(text: str, name: str) -> str:
    """The body of `name() {` ... `}` — every top-level function in deploy.sh
    opens at column 0 and closes with a lone `}` line."""
    lines = text.splitlines()
    try:
        start = lines.index(f"{name}() {{")
    except ValueError:
        raise AssertionError(f"{name}() not found in deploy.sh") from None
    for i in range(start + 1, len(lines)):
        if lines[i] == "}":
            return "\n".join(lines[start:i + 1])
    raise AssertionError(f"unterminated function {name}() in deploy.sh")


def _extract_line(text: str, prefix: str) -> str:
    for line in text.splitlines():
        if line.startswith(prefix):
            return line
    raise AssertionError(f"no line starting with {prefix!r} in deploy.sh")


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


class ConfLoadingTests(unittest.TestCase):
    """B1/K40: deploy.conf fills only what the environment leaves unset, and
    --check unsets everything the conf introduced (arbitrary names too)."""

    @classmethod
    def setUpClass(cls):
        text = _deploy_text()
        cls.conf_block = "\n".join([
            "_CONF_ADDED=()",
            _extract_func(text, "_load_deploy_conf"),
            _extract_func(text, "_restore_conf_env"),
        ])

    def _load(self, conf_text, *, env_overrides=None, restore=False,
              watch=(), conf_env="file"):
        """Run the conf loader in a bash subprocess; return (added, values).
        conf_env: file = stub file, devnull / empty = the two off switches."""
        with tempfile.TemporaryDirectory(prefix="rigweb-qa8-conf-") as tmp:
            if conf_env == "file":
                conf = Path(tmp) / "deploy.conf"
                conf.write_text(conf_text, encoding="utf-8")
                conf_line = f"RIG_DEPLOY_CONF={shlex.quote(str(conf))}"
            elif conf_env == "devnull":
                conf_line = "RIG_DEPLOY_CONF=/dev/null"
            elif conf_env == "empty":
                conf_line = "RIG_DEPLOY_CONF="
            else:
                conf_line = (f"RIG_DEPLOY_CONF="
                             f"{shlex.quote(str(Path(tmp) / 'nonexistent.conf'))}")
            watch_list = " ".join(shlex.quote(v) for v in watch)
            script = "\n".join([
                "set -euo pipefail",
                f"HERE={shlex.quote(str(REPO))}",
                conf_line,
                self.conf_block,
                "_load_deploy_conf",
                "_restore_conf_env" if restore else "true",
                'echo "ADDED=${_CONF_ADDED[*]-}"',
                f"for v in {watch_list}; do",
                '  if declare -p "$v" >/dev/null 2>&1; then',
                '    printf "%s=%s\\n" "$v" "${!v}"',
                "  else",
                '    printf "%s=<unset>\\n" "$v"',
                "  fi",
                "done",
            ]) + "\n"
            proc = _run_bash(script, env_overrides)
        self.assertEqual(proc.returncode, 0,
                         f"conf loader failed: {proc.stderr}")
        added: list[str] = []
        values: dict[str, str | None] = {}
        for line in proc.stdout.splitlines():
            if line.startswith("ADDED="):
                added = line[len("ADDED="):].split()
            else:
                name, _, val = line.partition("=")
                values[name] = None if val == "<unset>" else val
        return added, values

    def test_env_wins_over_conf(self):
        # B1: the exported variable survives; the conf fills the rest
        added, vals = self._load(
            "RIG_HOST=conf-host\nRIG_WEB_PORT=9090\n",
            env_overrides={"RIG_HOST": "env-host"},
            watch=("RIG_HOST", "RIG_WEB_PORT"))
        self.assertEqual(vals["RIG_HOST"], "env-host")
        self.assertEqual(vals["RIG_WEB_PORT"], "9090")
        self.assertNotIn("RIG_HOST", added)
        self.assertIn("RIG_WEB_PORT", added)

    def test_set_but_empty_env_counts_as_set(self):
        # RIG_HOST="" in the environment is still set: the conf must not
        # "fill" it (${!name+x} semantics)
        added, vals = self._load(
            "RIG_HOST=conf-host\n",
            env_overrides={"RIG_HOST": ""},
            watch=("RIG_HOST",))
        self.assertEqual(vals["RIG_HOST"], "")
        self.assertNotIn("RIG_HOST", added)

    def test_export_prefix_comments_and_garbage(self):
        added, vals = self._load(
            "# comment\n"
            "\n"
            "export RIG_USER=riguser\n"
            "  RIG_GROUP=riggroup\n"
            "not an assignment\n"
            "EOF\n"          # single word, no '=' — must not be eval'd
            "BAD-NAME=1\n",
            watch=("RIG_USER", "RIG_GROUP", "BAD-NAME"))
        self.assertEqual(vals["RIG_USER"], "riguser")
        self.assertEqual(vals["RIG_GROUP"], "riggroup")
        self.assertIsNone(vals["BAD-NAME"])
        self.assertNotIn("BAD-NAME", added)

    def test_quoted_values_keep_spaces(self):
        added, vals = self._load(
            'SSH_OPTS="-o BatchMode=yes -x y"\nQUOTED="a b"\n',
            watch=("SSH_OPTS", "QUOTED"))
        self.assertEqual(vals["SSH_OPTS"], "-o BatchMode=yes -x y")
        self.assertEqual(vals["QUOTED"], "a b")
        self.assertIn("QUOTED", added)

    def test_restore_unsets_conf_vars_only(self):
        # K40: --check must not inherit ANY variable from the machine file —
        # arbitrary names included — while environment variables stay
        added, vals = self._load(
            "RIG_HOST=conf-host\nARBITRARY_VAR=\"x y z\"\n",
            env_overrides={"RIG_WEB_PORT": "8090"},
            restore=True,
            watch=("RIG_HOST", "ARBITRARY_VAR", "RIG_WEB_PORT"))
        self.assertIsNone(vals["RIG_HOST"])
        self.assertIsNone(vals["ARBITRARY_VAR"])
        self.assertEqual(vals["RIG_WEB_PORT"], "8090")
        self.assertEqual(added, [])

    def test_off_switches_and_missing_file(self):
        for mode in ("devnull", "empty", "missing"):
            with self.subTest(conf_env=mode):
                added, vals = self._load(
                    "RIG_HOST=conf-host\n", conf_env=mode,
                    watch=("RIG_HOST",))
                self.assertEqual(added, [])
                self.assertIsNone(vals["RIG_HOST"])


class UnitRenderTests(unittest.TestCase):
    """E5а/б: the rendered unit's ExecStart and the nohup fallback must match
    the pkill pattern and the _remote_process_ok case patterns, and every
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
        # _pkill_pattern built exactly the way deploy.sh builds it
        pat_script = "\n".join([
            "set -euo pipefail",
            f"RIG_DIR={shlex.quote(cls.RIG_DIR)}",
            _extract_func(text, "_ere_escape"),
            _extract_line(text, "_dir_re=$(_ere_escape"),
            _extract_line(text, '_pkill_pattern='),
            'printf "%s\\n" "$_pkill_pattern"',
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
        # E5б: every @NAME@ in the template must have a sed line in
        # _render_unit, or the unit installs with a literal placeholder
        tpl = UNIT_TEMPLATE.read_text(encoding="utf-8")
        placeholders = set(re.findall(r"@[A-Z][A-Z0-9_]*@", tpl))
        sed_names = {"@" + n + "@" for n in
                     re.findall(r"s\|@([A-Z][A-Z0-9_]*)@\|",
                                _extract_func(_deploy_text(), "_render_unit"))}
        self.assertTrue(placeholders, "template has no placeholders?")
        self.assertLessEqual(placeholders, sed_names)

    def test_execstart_matches_pkill_pattern(self):
        # E5а: systemd execs through /usr/bin/env, which disappears from
        # cmdline after exec — the live process cmdline is what the cleanup
        # step must recognize (and what E1's cgroup filter must spare)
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
        # E5а: the health probe's case globs must recognize both launch
        # shapes of THIS deploy and ignore other checkouts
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


class CheckModeTests(unittest.TestCase):
    """E5в/B1/K40/E6 end-to-end through `deploy.sh --check` (read-only)."""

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
            })
            env.update(env_overrides)
            return subprocess.run(["bash", str(DEPLOY_SH), "--check"],
                                  env=env, capture_output=True, text=True,
                                  timeout=_TIMEOUT)

    def _safe_dir(self) -> str:
        """A deploy-dir-looking path that must never exist: --check only
        realpath's it, never creates anything. Deliberately not repo-
        relative — a checkout under a forbidden prefix (e.g. a worktree
        under /tmp) would make --check reject the path before the
        behaviour under test. Two segments under $HOME pass the guard
        everywhere: not the /home/<user> home-root ban, no system prefix."""
        return str(Path.home() / "rig-web-qa8" / "nonexistent")

    def test_env_port_beats_conf_port(self):
        # B1 observable through --check: the env value reaches validation
        # even in check mode; the conf value must not have replaced it
        proc = self._check(
            {"RIG_HOST": "localhost", "RIG_DIR": self._safe_dir(),
             "RIG_WEB_PORT": "abc"},
            conf_text="RIG_WEB_PORT=8090\n")
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("RIG_WEB_PORT='abc'", proc.stderr)

    def test_check_fails_fast_without_host(self):
        # E6: no built-in default — an unset RIG_HOST stops with a pointer
        proc = self._check({})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("RIG_HOST не задан", proc.stderr)

    def test_check_fails_fast_without_dir(self):
        proc = self._check({"RIG_HOST": "localhost"})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("RIG_DIR не задан", proc.stderr)

    def test_conf_rig_dir_does_not_leak_into_check(self):
        # K40: the machine file's RIG_DIR must not feed --check — a guard
        # run without an explicit RIG_DIR fails instead of inheriting it
        proc = self._check({"RIG_HOST": "localhost"},
                           conf_text="RIG_DIR=/home/rigrig/leak\n")
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("RIG_DIR не задан", proc.stderr)

    def test_valid_check_passes_and_prints_path(self):
        rig_dir = self._safe_dir()
        proc = self._check({"RIG_HOST": "localhost", "RIG_DIR": rig_dir})
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("OK: канонический RIG_DIR=", proc.stderr)
        self.assertEqual(proc.stdout.strip(), os.path.realpath(rig_dir))

    def test_comfy_dir_whitespace_rejected(self):
        # K45: COMFY_DIR ends up in remote targets — whitespace is refused
        proc = self._check({"RIG_HOST": "localhost",
                            "RIG_DIR": self._safe_dir(),
                            "COMFY_DIR": "/opt/my comfy"})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("COMFY_DIR=", proc.stderr)


if __name__ == "__main__":
    unittest.main()
