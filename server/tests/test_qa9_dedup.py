#!/usr/bin/env python3
"""Dedup structure: each check pins one single-source invariant so a future
edit cannot silently re-introduce a second copy of the logic it replaced.

Stdlib unittest only; no network, no prod, no git writes.
"""
import json
import tempfile
import unittest
from pathlib import Path

import _bootstrap

_bootstrap.ensure_test_env()

from harness import TempStrata  # noqa: E402

import config  # noqa: E402
import model_settings  # noqa: E402
import strata  # noqa: E402

SERVER_DIR = _bootstrap.SERVER_DIR
ROOT = SERVER_DIR.parent


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8")


# ------------------------------------------------------------- marker stop
class MarkerStopSingleSourceTests(unittest.TestCase):
    """One marker-script text, every writer uses it, output byte-identical."""

    def test_write_marker_stop_contract(self):
        with tempfile.TemporaryDirectory(prefix="rig-web-qa9-dedup-") as tmp:
            stop = _bootstrap.write_marker_stop(tmp)
            self.assertEqual(stop.name, "rig-stop.sh")
            text = _read(stop)
            # the marker contract: append «stop:<args>» to markers/stops.log
            self.assertIn("stop:$*", text)
            self.assertIn("stops.log", text)
            self.assertTrue(stop.stat().st_mode & 0o111, "must be executable")

    def test_tempstrata_uses_the_same_source(self):
        with TempStrata() as ts:
            from_ts = _read(ts.root / "rig-stop.sh")
        with tempfile.TemporaryDirectory(prefix="rig-web-qa9-dedup-") as tmp:
            from_source = _read(_bootstrap.write_marker_stop(tmp))
        self.assertEqual(from_ts, from_source)

    def test_no_second_copy_of_the_script_text(self):
        # the marker printf lives in exactly one file of the test tree
        # (this file quotes the contract it verifies — excluded)
        needle = "stop:$*"
        me = Path(__file__).name
        hits = [p.name for p in sorted(_bootstrap.TESTS_DIR.glob("*.py"))
                if p.name != me and needle in _read(p)]
        self.assertEqual(hits, ["_bootstrap.py"])


# ----------------------------------------------------- smoke usage sandbox
class SmokeUsageSandboxTests(unittest.TestCase):
    """smoke reuses the QA suite's usage fixture instead of hand patches."""

    def setUp(self):
        self.smoke = _read(_bootstrap.TESTS_DIR / "smoke.py")

    def test_smoke_imports_the_harness_fixture(self):
        self.assertIn("from harness import usage_sandbox", self.smoke)

    def test_both_usage_checks_use_the_sandbox(self):
        # check_usage_ledger and check_stage_window
        self.assertEqual(self.smoke.count("with usage_sandbox("), 2)

    def test_no_manual_config_patch_remains(self):
        self.assertNotIn("orig_cfg", self.smoke)
        self.assertNotIn("config.DATA_DIR = Path(tmp)", self.smoke)


# ---------------------------------------------------------- venv bootstrap
class VenvBootstrapSingleSourceTests(unittest.TestCase):
    """The local venv bootstrap lives once, in scripts/ensure-venv.sh."""

    def test_script_exists_and_carries_the_shared_criterion(self):
        script = ROOT / "scripts" / "ensure-venv.sh"
        self.assertTrue(script.is_file())
        text = _read(script)
        # the rebuild criterion shared with the rig side of deploy.sh
        self.assertIn(".rigweb-python", text)

    def test_makefile_and_check_sh_delegate(self):
        makefile = _read(ROOT / "Makefile")
        check = _read(ROOT / "scripts" / "check.sh")
        self.assertIn("scripts/ensure-venv.sh", makefile)
        self.assertIn("scripts/ensure-venv.sh", check)
        # no second copy of the creation logic in the Makefile
        self.assertNotIn("-m venv", makefile)

    def test_deploy_sh_documents_the_shared_criterion(self):
        # the rig branch keeps its own staged rebuild but points at the
        # local single source and uses the same stamp
        deploy = _read(ROOT / "deploy" / "deploy.sh")
        self.assertIn("scripts/ensure-venv.sh", deploy)
        self.assertIn(".rigweb-python", deploy)


# ---------------------------------------------------------- rsync excludes
class RsyncExcludesSingleSourceTests(unittest.TestCase):
    """One exclude list, read by deploy.sh and check.sh alike."""

    def setUp(self):
        self.deploy = _read(ROOT / "deploy" / "deploy.sh")
        self.check = _read(ROOT / "scripts" / "check.sh")

    def test_canonical_file_has_the_full_list(self):
        text = _read(ROOT / "deploy" / "rsync-excludes.txt")
        patterns = [l for l in text.splitlines()
                    if l.strip() and not l.lstrip().startswith("#")]
        for expected in (".git", "node_modules", ".venv", "__pycache__",
                         "*.log", "/data/", "/data-fake/", "/.dev-data/",
                         "/.dev-data2/", ".env", "deploy/deploy.conf"):
            self.assertIn(expected, patterns)

    def test_deploy_sh_reads_the_file(self):
        self.assertIn('--exclude-from="$HERE/deploy/rsync-excludes.txt"',
                      self.deploy)

    def test_check_sh_reads_the_same_file(self):
        self.assertIn("deploy/rsync-excludes.txt", self.check)

    def test_no_inline_pattern_chain_left(self):
        # the tar fallback keeps its own --exclude=NAME escapes; only the
        # inline --exclude chain must be gone
        self.assertNotIn("--exclude .git", self.deploy)
        self.assertNotIn("--exclude /data/", self.deploy)


# -------------------------------------------------------- gates entrypoint
class GatesSingleEntryPointTests(unittest.TestCase):
    """deploy.sh, check.sh and `make test` share scripts/gates.sh."""

    def setUp(self):
        self.deploy = _read(ROOT / "deploy" / "deploy.sh")
        self.check = _read(ROOT / "scripts" / "check.sh")
        self.makefile = _read(ROOT / "Makefile")

    def test_gates_script_runs_both_backend_gates(self):
        text = _read(ROOT / "scripts" / "gates.sh")
        self.assertIn("run_qa.py", text)
        self.assertIn("smoke.py", text)

    def test_all_three_callers_delegate(self):
        self.assertIn("scripts/gates.sh", self.deploy)
        self.assertIn("scripts/gates.sh", self.check)
        self.assertIn("scripts/gates.sh", self.makefile)

    def test_deploy_sh_has_no_inline_local_gate_blocks(self):
        # the rig-side post-deploy smoke (_rig_smoke) is a different thing;
        # what must be gone are the local venv invocations
        self.assertNotIn("run_qa", self.deploy)
        self.assertNotIn('"$HERE/server/tests/smoke.py"', self.deploy)


# ------------------------------------------------------- settings contract
class SettingsContractK13Tests(unittest.TestCase):
    """model_settings answers with dicts; failures carry the HTTP code."""

    def setUp(self):
        self._old_dir = config.STRATA_DIR
        self._old_cache = dict(strata._LIST_CACHE)
        self.addCleanup(self._restore)
        self.ts = TempStrata()
        self.addCleanup(self.ts.close)
        self.ts.add_model("alpha", context=1000)
        config.STRATA_DIR = self.ts.root
        strata._LIST_CACHE.update(ts=0.0, data=None)

    def _restore(self):
        config.STRATA_DIR = self._old_dir
        strata._LIST_CACHE.update(**self._old_cache)

    def _body(self, role: str = "main"):
        return model_settings.ModelSettingsBody(
            context=None, parallel=None, prefill=None, vram_reserve_mib=None,
            gpus=[model_settings.SettingsGpu(index=0, role=role)])

    def test_module_builds_no_http_responses(self):
        src = _read(SERVER_DIR / "model_settings.py")
        self.assertNotIn("JSONResponse(", src)
        self.assertNotIn("from fastapi", src)

    def test_app_handlers_wrap_via_action_response(self):
        src = _read(SERVER_DIR / "app.py")
        self.assertIn(
            "_action_response(model_settings.read_settings(model_id), 200)",
            src)
        self.assertIn(
            "_action_response(model_settings.write_settings(model_id, req), 200)",
            src)

    def test_validation_failure_is_a_dict_carrying_the_code(self):
        resp = model_settings.write_settings("alpha", self._body(role="bogus"))
        self.assertIsInstance(resp, dict, resp)
        self.assertFalse(resp.get("ok"))
        self.assertEqual(resp.get("code"), 400)
        # the legacy HTTP face for direct callers
        self.assertEqual(getattr(resp, "status_code", 200), 400)
        self.assertIn("unknown GPU role", resp.body.decode("utf-8"))

    def test_missing_model_is_a_404_dict_on_both_paths(self):
        for resp in (model_settings.write_settings("nope", self._body()),
                     model_settings.read_settings("nope")):
            self.assertIsInstance(resp, dict, resp)
            self.assertFalse(resp.get("ok"))
            self.assertEqual(resp.get("code"), 404)
            self.assertEqual(getattr(resp, "status_code", 200), 404)

    def test_read_settings_falls_back_to_top_level_context(self):
        # a config with a top-level context (setup wrote it there, not into
        # an args flag): the form must show the real value, not 0 —
        # otherwise saving would overwrite the top-level field with zero
        (self.ts.root / "strata-alpha.json").write_text(json.dumps({
            "model_name": "alpha",
            "gpu": [0],
            "max_context_length": 8192,
            "args": [],
        }), encoding="utf-8")
        strata._LIST_CACHE.update(ts=0.0, data=None)
        resp = model_settings.read_settings("alpha")
        self.assertTrue(resp.get("ok"), resp)
        self.assertEqual(resp.get("context"), 8192,
                         "the form did not see the top-level context")
        self.assertEqual(resp.get("parallel"), 0)
        self.assertEqual(resp.get("prefill"), 0)

    def test_read_settings_agrees_with_the_models_list(self):
        # the model list and the form read the knobs from one parse: the
        # top-level config context is the same in GET /api/models and in the
        # form
        (self.ts.root / "strata-alpha.json").write_text(json.dumps({
            "model_name": "alpha",
            "gpu": [0],
            "context_length": 2048,
            "args": ["--parallel", "3"],
        }), encoding="utf-8")
        strata._LIST_CACHE.update(ts=0.0, data=None)
        row = next(it for it in strata.list_models()["items"]
                   if it["id"] == "alpha")
        resp = model_settings.read_settings("alpha")
        self.assertTrue(resp.get("ok"), resp)
        self.assertEqual(resp.get("context"), row["context"])
        self.assertEqual(resp.get("parallel"), row["parallel"])
        self.assertEqual((resp.get("context"), resp.get("parallel")),
                         (2048, 3))


# ------------------------------------------- shared run-knob parse
class SharedConfigParseSingleSourceTests(unittest.TestCase):
    """One parse of the run knobs (starter_args.parse_config) — both the
    model list and the settings form use it; per-side parsing of the config
    JSON does not come back."""

    def test_parse_config_lives_in_starter_args(self):
        src = _read(SERVER_DIR / "starter_args.py")
        self.assertIn("def parse_config(", src)
        # the context-flag spelling table lives once too, here
        self.assertIn('"--max-context", "--max-ctx", "--ctx"', src)

    def test_scan_and_settings_use_the_shared_parse(self):
        for name in ("strata_scan.py", "model_settings.py"):
            src = _read(SERVER_DIR / name)
            self.assertIn("starter_args.parse_config", src,
                          f"{name} parsed the run knobs on its own again")

    def test_no_second_copy_of_the_top_level_fallback(self):
        # the top-level fallback fields (max_context_length/context_length)
        # are mentioned only in starter_args — a second module reading them
        # means the parse spread out again
        for name in ("strata_scan.py", "model_settings.py"):
            src = _read(SERVER_DIR / name)
            self.assertNotIn("max_context_length", src,
                             f"{name}: duplicate top-level fallback")
            self.assertNotIn("context_length", src,
                             f"{name}: duplicate top-level fallback")


if __name__ == "__main__":
    unittest.main(verbosity=2)
