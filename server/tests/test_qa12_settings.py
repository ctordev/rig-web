#!/usr/bin/env python3
"""The settings section backend (GET/PUT /api/settings).

Contract coverage (the frozen shape the frontend builds against): the GET
item shape and ordering, the spec-completeness invariant (every RIG_WEB_*/
RIGWEB_* variable in config.py/comfy.py has exactly one spec entry and no
entry is unknown), the saved > env > default source logic, the PUT
rejections (unknown/locked key, bad values, broken bodies, wrong
Content-Type), the runtime application (engine host/port re-freeze the
derived URLs), the settings.json persistence — including a fresh-process
import pick-up and the overlay pair guard (HISTORY_POINTS recompute) — and
the corrupt-overlay tolerance at startup. Stdlib
unittest only; every state the section touches is saved and restored.
"""
import json
import os
import re
import subprocess
import sys
import unittest
from pathlib import Path

import _bootstrap

_bootstrap.ensure_test_env()

import config  # noqa: E402
import settings_api  # noqa: E402
from harness import http_asgi, http_scope  # noqa: E402

import app as app_module  # noqa: E402

SERVER_DIR = Path(_bootstrap.SERVER_DIR)

# The frozen GET item contract.
ITEM_FIELDS = {"key", "category", "type", "value", "default", "source",
               "editable", "apply", "choices", "min", "max", "locked_reason"}
SOURCES = ("saved", "env", "default")
TYPES = ("str", "int", "float", "enum")
APPLIES = ("runtime", "restart", "static")
CATEGORIES = ("engine", "paths", "timing", "usage", "features", "security",
              "meta")


class SettingsCase(unittest.TestCase):
    """Saves and restores everything the section touches: the overlay file,
    the config attributes it can move and the process environment."""

    def setUp(self):
        self.overlay = settings_api.overlay_path()
        if self.overlay.exists():
            self.overlay.unlink()
        self._attr_names = sorted({attr for attr, _ in
                                   config._SETTINGS_RULES.values()})
        self._saved_state = {name: getattr(config, name)
                             for name in self._attr_names}
        self._saved_state.update({name: getattr(config, name) for name in
                                  ("STRATA_API", "STRATA_TELEMETRY",
                                   "STRATA_METRICS")})
        self._saved_env = dict(os.environ)

    def tearDown(self):
        self.overlay.unlink(missing_ok=True)
        for name, value in self._saved_state.items():
            setattr(config, name, value)
        os.environ.clear()
        os.environ.update(self._saved_env)

    # -- ASGI helpers: the real middleware stack, no network ----------------

    def get(self):
        scope = http_scope("/api/settings", host="localhost")
        status, _headers, raw = http_asgi(app_module.app, scope)
        return status, json.loads(raw)

    def put(self, values=None, *, body=None, ctype="application/json"):
        """PUT /api/settings; ``body`` overrides the encoded ``values``
        (broken-body tests), ``ctype=None`` sends no Content-Type at all."""
        if body is None:
            body = json.dumps({"values": values}).encode("utf-8")
        headers = {"content-type": ctype} if ctype else {}
        scope = http_scope("/api/settings", "PUT", host="localhost",
                           headers=headers)
        status, _headers, raw = http_asgi(
            app_module.app, scope,
            incoming=[{"type": "http.request", "body": body,
                       "more_body": False}])
        try:
            payload = json.loads(raw)
        except ValueError:
            payload = None
        return status, payload

    def item(self, key):
        status, body = self.get()
        self.assertEqual(status, 200)
        found = {it["key"]: it for it in body["items"]}
        self.assertIn(key, found)
        return found[key]


class GetShapeTests(SettingsCase):
    """GET /api/settings: the item shape, the types and the ordering."""

    def test_item_shape_and_types(self):
        status, body = self.get()
        self.assertEqual(status, 200)
        self.assertIsInstance(body["items"], list)
        self.assertTrue(body["items"])
        for it in body["items"]:
            self.assertEqual(set(it), ITEM_FIELDS, it.get("key"))
            # value/default are ALWAYS strings (as displayed)
            self.assertIsInstance(it["value"], str, it["key"])
            self.assertIsInstance(it["default"], str, it["key"])
            self.assertIn(it["source"], SOURCES, it["key"])
            self.assertIn(it["type"], TYPES, it["key"])
            self.assertIn(it["apply"], APPLIES, it["key"])
            self.assertIsInstance(it["editable"], bool, it["key"])
            choices = it["choices"]
            self.assertTrue(
                choices is None
                or (isinstance(choices, list)
                    and all(isinstance(c, str) for c in choices)), it["key"])
            for bound in (it["min"], it["max"]):
                self.assertTrue(bound is None
                                or isinstance(bound, (int, float)), it["key"])
            # locked_reason exactly when editable=false
            self.assertEqual(it["locked_reason"] is not None,
                             not it["editable"], it["key"])
            if not it["editable"]:
                # static is display-only and always locked
                self.assertEqual(it["apply"], "static", it["key"])
            else:
                self.assertIn(it["apply"], ("runtime", "restart"), it["key"])

    def test_items_ordered_by_category_then_key(self):
        status, body = self.get()
        self.assertEqual(status, 200)
        order = {name: i for i, name in enumerate(CATEGORIES)}
        pairs = [(order[it["category"]], it["key"]) for it in body["items"]]
        self.assertEqual(pairs, sorted(pairs))
        # all seven category ids appear
        self.assertEqual({it["category"] for it in body["items"]},
                         set(CATEGORIES))

    def test_spec_keys_unique_and_complete_set(self):
        keys = [s.key for s in settings_api.SPEC]
        self.assertEqual(len(keys), len(set(keys)))
        self.assertEqual(len(keys), len(settings_api.SPEC_BY_KEY))
        by_key = {it["key"] for it in self.get()[1]["items"]}
        self.assertEqual(by_key, set(keys))


class SpecCompletenessTests(unittest.TestCase):
    """Every RIG_WEB_*/RIGWEB_* variable the server reads has exactly one
    spec entry, and the spec knows nothing else."""

    _NAME = re.compile(r"\b(?:RIG_WEB_|RIGWEB_)[A-Z0-9_]+\b")

    def test_every_source_variable_has_one_spec_entry(self):
        sources = "\n".join([
            (SERVER_DIR / "config.py").read_text(encoding="utf-8"),
            (SERVER_DIR / "comfy.py").read_text(encoding="utf-8"),
        ])
        names = set(self._NAME.findall(sources))
        spec_keys = [s.key for s in settings_api.SPEC]
        self.assertEqual(len(spec_keys), len(set(spec_keys)),
                         "duplicate spec entries")
        self.assertEqual(names - set(spec_keys), set(),
                         "source variables without a spec entry")
        self.assertEqual(set(spec_keys) - names, set(),
                         "spec entries the sources do not know")

    def test_editable_set_matches_the_config_rules(self):
        # the validation registry and the spec must not drift: the editable
        # half of the spec IS the registry
        editable = {s.key for s in settings_api.SPEC if s.editable}
        self.assertEqual(editable, set(config._SETTINGS_RULES))
        locked = {s.key for s in settings_api.SPEC if not s.editable}
        self.assertEqual(locked, set(config._SETTINGS_LOCKED))


class SourceTests(SettingsCase):
    """The value resolution: saved > env > code default."""

    def test_default_source_when_nothing_overrides(self):
        # the QA env does not pin this one (and a developer shell must not
        # leak into the assertion either)
        os.environ.pop("RIG_WEB_MAX_TERM_SESSIONS", None)
        it = self.item("RIG_WEB_MAX_TERM_SESSIONS")
        self.assertEqual(it["source"], "default")
        self.assertEqual(it["value"], "8")
        self.assertEqual(it["default"], "8")

    def test_env_source(self):
        # _bootstrap pins TICK_SEC in the environment
        self.assertEqual(os.environ["RIG_WEB_TICK_SEC"], "0.1")
        it = self.item("RIG_WEB_TICK_SEC")
        self.assertEqual(it["source"], "env")
        self.assertEqual(it["value"], "0.1")

    def test_saved_beats_env(self):
        self.overlay.write_text(json.dumps({"RIG_WEB_TICK_SEC": "0.25"}))
        it = self.item("RIG_WEB_TICK_SEC")
        self.assertEqual(it["source"], "saved")
        self.assertEqual(it["value"], "0.25")

    def test_invalid_saved_value_falls_through(self):
        # a hand-edited negative retention: the startup overlay skips it, so
        # the item must not claim it is the effective value
        self.overlay.write_text(json.dumps({"RIG_WEB_RETENTION_DAYS": "-5"}))
        it = self.item("RIG_WEB_RETENTION_DAYS")
        self.assertEqual(it["source"], "default")
        self.assertEqual(it["value"], "90")

    def test_path_defaults_show_resolved(self):
        it = self.item("RIG_WEB_STRATA_DIR")
        # the resolved code default: the home-based terminal path
        self.assertEqual(it["default"],
                         str(Path.home() / "Strata" / "terminal"))
        # the QA env points STRATA_DIR elsewhere: the item shows env then
        self.assertEqual(it["source"], "env")
        self.assertEqual(it["value"], os.environ["RIG_WEB_STRATA_DIR"])

    def test_comfy_progress_value_comes_from_the_environment(self):
        # not a config.py attribute: comfy.py reads os.environ at import;
        # the item must reflect the environment like any other key
        self.assertEqual(os.environ["RIGWEB_COMFY_PROGRESS"],
                         self.item("RIGWEB_COMFY_PROGRESS")["value"])
        self.assertEqual(self.item("RIGWEB_COMFY_PROGRESS")["source"], "env")


class PutFailureTests(SettingsCase):
    """PUT /api/settings rejections: 400 naming the key, 415 for the wrong
    Content-Type, nothing persisted on failure."""

    def test_unknown_key(self):
        status, body = self.put({"RIG_WEB_NOT_A_SETTING": "1"})
        self.assertEqual(status, 400)
        self.assertFalse(body["ok"])
        self.assertIn("RIG_WEB_NOT_A_SETTING", body["error"])
        self.assertFalse(self.overlay.exists())

    def test_locked_key_repeats_the_reason(self):
        status, body = self.put({"RIG_WEB_POWER_REBOOT_CMD": "sudo reboot"})
        self.assertEqual(status, 400)
        self.assertFalse(body["ok"])
        self.assertIn("RIG_WEB_POWER_REBOOT_CMD", body["error"])
        spec = settings_api.SPEC_BY_KEY["RIG_WEB_POWER_REBOOT_CMD"]
        self.assertIn(spec.locked_reason, body["error"])
        self.assertFalse(self.overlay.exists())

    def test_bad_port(self):
        for raw in ("0", "70000", "abc", "-1", "80.5", ""):
            with self.subTest(raw=raw):
                status, body = self.put({"RIG_WEB_ENGINE_PORT": raw})
                self.assertEqual(status, 400, raw)
                self.assertIn("RIG_WEB_ENGINE_PORT", body["error"])

    def test_bad_enum(self):
        status, body = self.put({"RIG_WEB_GPU_BACKEND": "foo"})
        self.assertEqual(status, 400)
        self.assertIn("RIG_WEB_GPU_BACKEND", body["error"])

    def test_non_positive_float(self):
        for raw in ("0", "-2.5", "nan", "inf", "abc"):
            with self.subTest(raw=raw):
                status, body = self.put({"RIG_WEB_TICK_SEC": raw})
                self.assertEqual(status, 400, raw)
                self.assertIn("RIG_WEB_TICK_SEC", body["error"])

    def test_negative_int(self):
        for key, raw in (("RIG_WEB_RETENTION_DAYS", "-5"),
                         ("RIG_WEB_MAX_TERM_SESSIONS", "0")):
            with self.subTest(key=key):
                status, body = self.put({key: raw})
                self.assertEqual(status, 400, raw)
                self.assertIn(key, body["error"])

    def test_empty_text(self):
        for key in ("RIG_WEB_ENGINE_HOST", "RIG_WEB_LOG_DIR"):
            with self.subTest(key=key):
                status, body = self.put({key: "   "})
                self.assertEqual(status, 400)
                self.assertIn(key, body["error"])

    def test_broken_bodies(self):
        for body in (b"not json", b"[1, 2]", b'"text"', b"null", b"42"):
            with self.subTest(body=body):
                status, payload = self.put(body=body)
                self.assertEqual(status, 400, body)
                self.assertFalse(payload["ok"])

    def test_values_must_be_an_object_of_strings(self):
        for body in (b'{"values": [1]}', b'{"values": "x"}',
                     b'{"values": {"RIG_WEB_TICK_SEC": 0.1}}',
                     b'{"values": {"RIG_WEB_TICK_SEC": null}}'):
            with self.subTest(body=body):
                status, payload = self.put(body=body)
                self.assertEqual(status, 400, body)
                self.assertFalse(payload["ok"])

    def test_non_string_value_names_the_key(self):
        status, payload = self.put(
            body=b'{"values": {"RIG_WEB_TICK_SEC": 5}}')
        self.assertEqual(status, 400)
        self.assertIn("RIG_WEB_TICK_SEC", payload["error"])

    def test_wrong_content_type(self):
        status, _payload = self.put({"RIG_WEB_TICK_SEC": "1"},
                                    ctype="application/x-www-form-urlencoded")
        self.assertEqual(status, 415)
        status, _payload = self.put({"RIG_WEB_TICK_SEC": "1"}, ctype=None)
        self.assertEqual(status, 415)

    def test_all_or_nothing(self):
        # the invalid second key must not persist the valid first one
        before = config.TICK_SEC
        status, body = self.put({"RIG_WEB_TICK_SEC": "1.0",
                                 "RIG_WEB_ENGINE_PORT": "0"})
        self.assertEqual(status, 400)
        self.assertIn("RIG_WEB_ENGINE_PORT", body["error"])
        self.assertFalse(self.overlay.exists())
        self.assertEqual(config.TICK_SEC, before)


class PutSuccessTests(SettingsCase):
    """PUT /api/settings successes: runtime application, restart split,
    the no-op and the audit line."""

    def test_runtime_key_applies_now(self):
        port = _bootstrap.free_port()
        status, body = self.put({"RIG_WEB_ENGINE_PORT": str(port)})
        self.assertEqual(status, 200)
        self.assertTrue(body["ok"])
        self.assertIn("RIG_WEB_ENGINE_PORT", body["applied"])
        self.assertEqual(body["restart_required"], [])
        self.assertEqual(config.ENGINE_PORT, port)
        # the derived URLs re-freeze: the consumers read them per call
        for name in ("STRATA_API", "STRATA_TELEMETRY", "STRATA_METRICS"):
            self.assertIn(f":{port}/", getattr(config, name), name)
        # and the value persisted
        saved = json.loads(self.overlay.read_text())
        self.assertEqual(saved["RIG_WEB_ENGINE_PORT"], str(port))

    def test_engine_host_runtime(self):
        status, body = self.put({"RIG_WEB_ENGINE_HOST": "192.0.2.10"})
        self.assertEqual(status, 200)
        self.assertIn("RIG_WEB_ENGINE_HOST", body["applied"])
        self.assertEqual(config.ENGINE_HOST, "192.0.2.10")
        self.assertIn("http://192.0.2.10:", config.STRATA_API)
        self.assertIn("http://192.0.2.10:", config.STRATA_METRICS)

    def test_restart_key_persists_without_applying(self):
        status, body = self.put({"RIG_WEB_RETENTION_DAYS": "120"})
        self.assertEqual(status, 200)
        self.assertEqual(body["applied"], [])
        self.assertIn("RIG_WEB_RETENTION_DAYS", body["restart_required"])
        # captured at import elsewhere: the live attribute must NOT move
        self.assertEqual(config.RETENTION_DAYS, 90)
        saved = json.loads(self.overlay.read_text())
        self.assertEqual(saved["RIG_WEB_RETENTION_DAYS"], "120")

    def test_empty_values_is_a_noop(self):
        status, body = self.put({})
        self.assertEqual(status, 200)
        self.assertEqual(body, {"ok": True, "applied": [],
                                "restart_required": []})
        self.assertFalse(self.overlay.exists())

    def test_missing_values_key_is_a_noop(self):
        status, body = self.put(body=b"{}")
        self.assertEqual(status, 200)
        self.assertEqual(body["applied"], [])
        self.assertEqual(body["restart_required"], [])

    def test_mixed_keys_split_the_lists(self):
        status, body = self.put({"RIG_WEB_MAX_TERM_SESSIONS": "3",
                                 "RIG_WEB_RETENTION_DAYS": "30"})
        self.assertEqual(status, 200)
        self.assertEqual(body["applied"], ["RIG_WEB_MAX_TERM_SESSIONS"])
        self.assertEqual(body["restart_required"], ["RIG_WEB_RETENTION_DAYS"])
        self.assertEqual(config.MAX_TERM_SESSIONS, 3)

    def test_audit_line(self):
        with self.assertLogs("rig-web.app", level="INFO") as captured:
            status, _body = self.put({"RIG_WEB_MAX_TERM_SESSIONS": "3"})
        self.assertEqual(status, 200)
        self.assertTrue(any("audit: settings update" in line
                            for line in captured.output), captured.output)


class PersistenceTests(SettingsCase):
    """settings.json: the merge, the fresh-process pick-up at import and
    the corrupt-overlay tolerance."""

    def _fresh_config(self, attrs=("RETENTION_DAYS", "MAX_TERM_SESSIONS",
                                   "PORT")):
        """A fresh `import config` in a subprocess against this DATA_DIR:
        the startup overlay path exactly as the service meets it. ``attrs``
        names the config attributes the child prints, in order."""
        env = dict(os.environ)
        env["RIG_WEB_DATA_DIR"] = str(config.DATA_DIR)
        env["PYTHONDONTWRITEBYTECODE"] = "1"
        printed = ", ".join(f"config.{name}" for name in attrs)
        return subprocess.run(
            [sys.executable, "-c", f"import config; print({printed})"],
            cwd=str(SERVER_DIR), env=env, capture_output=True, timeout=60)

    def test_saved_value_visible_via_get(self):
        status, _body = self.put({"RIG_WEB_RETENTION_DAYS": "120"})
        self.assertEqual(status, 200)
        it = self.item("RIG_WEB_RETENTION_DAYS")
        self.assertEqual(it["source"], "saved")
        self.assertEqual(it["value"], "120")

    def test_merge_preserves_unrelated_entries(self):
        # a previous save (and any hand entry) survives the next PUT
        self.overlay.write_text(json.dumps({"RIG_WEB_GPU_BACKEND": "amd"}))
        status, _body = self.put({"RIG_WEB_TICK_SEC": "1.0"})
        self.assertEqual(status, 200)
        saved = json.loads(self.overlay.read_text())
        self.assertEqual(saved, {"RIG_WEB_GPU_BACKEND": "amd",
                                 "RIG_WEB_TICK_SEC": "1.0"})

    def test_fresh_process_picks_the_saved_value_at_import(self):
        self.overlay.write_text(json.dumps({
            "RIG_WEB_RETENTION_DAYS": "120",
            "RIG_WEB_MAX_TERM_SESSIONS": "3",
        }))
        proc = self._fresh_config()
        self.assertEqual(proc.returncode, 0, proc.stderr.decode())
        expected = ["120", "3", os.environ["RIG_WEB_PORT"]]
        self.assertEqual(proc.stdout.decode().split(), expected)

    def test_corrupt_overlay_does_not_break_import(self):
        for text in ("not json{{{", "[1, 2]", '"text"'):
            with self.subTest(text=text):
                self.overlay.write_text(text)
                proc = self._fresh_config()
                # the service starts; the overlay is skipped with a warning
                self.assertEqual(proc.returncode, 0, proc.stderr.decode())
                expected = ["90", "8", os.environ["RIG_WEB_PORT"]]
                self.assertEqual(proc.stdout.decode().split(), expected)
                self.assertIn(b"settings overlay", proc.stderr)

    def test_invalid_and_locked_entries_are_skipped_with_a_warning(self):
        self.overlay.write_text(json.dumps({
            "RIG_WEB_RETENTION_DAYS": "-5",    # invalid: skipped
            "RIG_WEB_MAX_TERM_SESSIONS": "3",  # valid: applied
            "RIG_WEB_PORT": "1234",            # locked: skipped
        }))
        proc = self._fresh_config()
        self.assertEqual(proc.returncode, 0, proc.stderr.decode())
        out = proc.stdout.decode().split()
        self.assertEqual(out, ["90", "3", os.environ["RIG_WEB_PORT"]])
        err = proc.stderr.decode()
        self.assertIn("RIG_WEB_RETENTION_DAYS", err)
        self.assertIn("RIG_WEB_PORT", err)

    def test_overlay_reload_warns_and_keeps_values(self):
        # the in-process twin of the startup path: re-running the loader
        # over a broken file warns by name and moves nothing
        self.overlay.write_text(json.dumps({
            "RIG_WEB_RETENTION_DAYS": "-5",
            "RIG_WEB_NOPE_X": "1",
        }))
        before = config.RETENTION_DAYS
        with self.assertLogs("rig-web.config", level="WARNING") as captured:
            config.load_settings_overlay()
        self.assertEqual(config.RETENTION_DAYS, before)
        text = "\n".join(captured.output)
        self.assertIn("RIG_WEB_RETENTION_DAYS", text)
        self.assertIn("RIG_WEB_NOPE_X", text)

    def test_overlay_pair_recomputes_history_points(self):
        # a valid pair lands AND the ring size follows it: events.py
        # captures HISTORY_POINTS at import for the deque maxlen, so a
        # stale value would tick at the new period over the old ring
        self.overlay.write_text(json.dumps({
            "RIG_WEB_TICK_SEC": "1",
            "RIG_WEB_HISTORY_SEC": "3600",
        }))
        proc = self._fresh_config(("TICK_SEC", "HISTORY_SEC",
                                   "HISTORY_POINTS"))
        self.assertEqual(proc.returncode, 0, proc.stderr.decode())
        # the QA env pins 0.1/20 (200 points): the stale answer is 200
        self.assertEqual(proc.stdout.decode().split(),
                         ["1.0", "3600.0", "3600"])

    def test_overlay_pathological_pair_is_skipped_with_a_warning(self):
        # 1200 / 0.001 = 1.2M points: above the ring guard, which the
        # overlay path must enforce exactly like the import and the PUT —
        # otherwise a hand-edited file would size a huge ring or strand
        # HISTORY_POINTS against the new tick
        self.overlay.write_text(json.dumps({
            "RIG_WEB_TICK_SEC": "0.001",
            "RIG_WEB_HISTORY_SEC": "1200",
        }))
        proc = self._fresh_config(("TICK_SEC", "HISTORY_SEC",
                                   "HISTORY_POINTS"))
        self.assertEqual(proc.returncode, 0, proc.stderr.decode())
        # BOTH keys skipped: the attributes keep the env values and the
        # ring size stays consistent with them (the expected value mirrors
        # the config formula exactly)
        tick = float(os.environ["RIG_WEB_TICK_SEC"])
        history = float(os.environ["RIG_WEB_HISTORY_SEC"])
        self.assertEqual(proc.stdout.decode().split(),
                         [os.environ["RIG_WEB_TICK_SEC"],
                          f"{history:.1f}", str(max(1, int(history / tick)))])
        err = proc.stderr.decode()
        self.assertIn("RIG_WEB_TICK_SEC", err)
        self.assertIn("RIG_WEB_HISTORY_SEC", err)
        self.assertIn("too many history points", err)

    def test_overlay_single_pair_key_recomputes_against_the_current_value(self):
        # only TICK_SEC in the file: it lands and the ring size is
        # recomputed against the HISTORY_SEC still in effect (the QA env
        # pins 20 s -> 20 / 2 = 10 points)
        self.overlay.write_text(json.dumps({"RIG_WEB_TICK_SEC": "2"}))
        proc = self._fresh_config(("TICK_SEC", "HISTORY_SEC",
                                   "HISTORY_POINTS"))
        self.assertEqual(proc.returncode, 0, proc.stderr.decode())
        self.assertEqual(os.environ["RIG_WEB_HISTORY_SEC"], "20")
        self.assertEqual(proc.stdout.decode().split(), ["2.0", "20.0", "10"])


class HistoryGuardTests(SettingsCase):
    """The cross-key ring guard (config.py: HISTORY_SEC/TICK_SEC must stay
    finite and <= 1_000_000 points) answers 400 through the API."""

    def test_tick_below_the_ring_bound_is_rejected(self):
        # the QA env pins HISTORY_SEC=20: 20 / 1e-6 = 2e7 points
        self.assertEqual(config.HISTORY_SEC, 20.0)
        status, body = self.put({"RIG_WEB_TICK_SEC": "0.000001"})
        self.assertEqual(status, 400)
        self.assertIn("RIG_WEB_HISTORY_SEC", body["error"])
        self.assertIn("RIG_WEB_TICK_SEC", body["error"])
        # nothing persisted, nothing applied
        self.assertFalse(self.overlay.exists())
        self.assertEqual(config.TICK_SEC, 0.1)

    def test_history_above_the_ring_bound_is_rejected(self):
        # exact integers: 1000001 / 1 = 1000001 points > the bound
        status, body = self.put({"RIG_WEB_HISTORY_SEC": "1000001",
                                 "RIG_WEB_TICK_SEC": "1"})
        self.assertEqual(status, 400)
        self.assertIn("RIG_WEB_HISTORY_SEC", body["error"])
        self.assertFalse(self.overlay.exists())

    def test_exact_boundary_passes(self):
        # 1000000 / 1 = exactly 1_000_000 points: within the bound
        status, body = self.put({"RIG_WEB_HISTORY_SEC": "1000000",
                                 "RIG_WEB_TICK_SEC": "1"})
        self.assertEqual(status, 200)
        self.assertEqual(body["restart_required"],
                         ["RIG_WEB_HISTORY_SEC", "RIG_WEB_TICK_SEC"])

    def test_sane_pair_passes(self):
        status, body = self.put({"RIG_WEB_TICK_SEC": "0.5"})
        self.assertEqual(status, 200)
        # 20 / 0.5 = 40 points: within the bound; TICK_SEC is a restart key
        self.assertEqual(body["applied"], [])
        self.assertEqual(body["restart_required"], ["RIG_WEB_TICK_SEC"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
