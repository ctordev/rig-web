"""B15/N14 regression: the model start/stop audit lines must never carry a
raw control character.

A %0A in the URL path param survives uvicorn's percent-decoding and
Starlette routing on the DIRECT LAN path (the relay path refuses control
bytes much earlier — relay.py), so without sanitising, any LAN client could
forge extra journald lines through the audit log.

The forged request goes through the real ASGI app with the decoded path
uvicorn puts in scope["path"] for a %0A request. models_ctl stays real: the
test Strata dir is empty, so start/stop answers 404 "unknown model" with no
side effects.
"""
import asyncio
import json
import logging
import unittest
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

from harness import http_asgi, http_scope  # noqa: E402

import app as app_module  # noqa: E402
import auth  # noqa: E402
import comfy  # noqa: E402
import config  # noqa: E402
import relay  # noqa: E402

# what %0A decodes to inside the path param: a forged second audit line
_FORGED = "m1\naudit: model stop evil from 10.0.0.9: 200"
_CONTROL_CHARS = frozenset(chr(c) for c in range(0x20)) | {"\x7f"}
_UNSAFE_CHARS = _CONTROL_CHARS | {"\u0085", "\u2028", "\u2029", "\u202e"}
_ADMIN = "qa-admin-token-0123456789"


class _Collector(logging.Handler):
    """Collects the formatted message of every record of one logger."""

    def __init__(self):
        super().__init__()
        self.messages: list[str] = []

    def emit(self, record):
        self.messages.append(record.getMessage())


class AuditInjectionTests(unittest.TestCase):
    def setUp(self):
        self.collector = _Collector()
        app_module._log.addHandler(self.collector)
        self.addCleanup(app_module._log.removeHandler, self.collector)

    def _audit_messages(self, prefix: str) -> list[str]:
        return [m for m in self.collector.messages if m.startswith(prefix)]

    def _post(self, path: str):
        return http_asgi(app_module.app, http_scope(path, "POST"))

    def _assert_single_clean_line(self, prefix: str) -> None:
        lines = self._audit_messages(prefix)
        self.assertEqual(len(lines), 1,
                         f"expected exactly one {prefix!r} record, "
                         f"got {lines!r}")
        dirty = _CONTROL_CHARS & set(lines[0])
        self.assertFalse(dirty,
                         f"control characters reached the journal "
                         f"(forged line): {lines[0]!r}")

    def test_start_audit_line_has_no_forged_second_line(self):
        status, _headers, _body = self._post(f"/api/models/{_FORGED}/start")
        self.assertEqual(status, 404)  # empty test Strata: unknown model
        self._assert_single_clean_line("audit: model start")

    def test_stop_audit_line_has_no_forged_second_line(self):
        status, _headers, _body = self._post(f"/api/models/{_FORGED}/stop")
        self.assertEqual(status, 404)
        self._assert_single_clean_line("audit: model stop")

    def test_ordinary_model_id_renders_byte_identical(self):
        status, _headers, _body = self._post("/api/models/qwen3-8b/start")
        self.assertEqual(status, 404)
        lines = self._audit_messages("audit: model start")
        self.assertEqual(len(lines), 1)
        # the sanitizer must not quote/escape ordinary ids: the journal
        # format of a clean request stays byte-identical
        self.assertIn(" qwen3-8b from ", lines[0])

    def test_cr_and_del_are_stripped_too(self):
        status, _headers, _body = self._post("/api/models/m\r1\x7f/start")
        self.assertEqual(status, 404)
        self._assert_single_clean_line("audit: model start")

    def test_sanitizer_strips_c1_line_separators_and_bidi(self):
        # A3/N103: the single sanitizer drops Cc (incl. C1 U+0085), Cf
        # (bidi controls) and Zl/Zp (U+2028/U+2029)
        dirty = "a\u0085b\u2028c\u2029d\u202ee"
        self.assertEqual(app_module._audit_safe(dirty), "abcde")
        self.assertEqual(app_module._audit_safe("qwen3-8b.v1_x"),
                         "qwen3-8b.v1_x")

    def test_comfy_reset_forged_model_is_neutralized(self):
        payload = json.dumps({"model": "m1\r\naudit: forged\u2028\u202e"})
        scope = http_scope("/api/comfy/stages/reset", "POST", headers={
            "content-type": "application/json",
        })
        with mock.patch.object(comfy, "installed", return_value=True), \
                mock.patch.object(comfy, "reset_stage_times", return_value=0):
            status, _headers, _body = http_asgi(
                app_module.app, scope,
                [{"type": "http.request", "body": payload.encode(),
                  "more_body": False}])
        self.assertEqual(status, 200)
        lines = self._audit_messages("audit: comfy stages reset")
        self.assertEqual(len(lines), 1, lines)
        self.assertFalse(_UNSAFE_CHARS & set(lines[0]), repr(lines[0]))
        self.assertIn("model=m1audit: forged", lines[0])

    def test_account_name_with_control_chars_is_rejected(self):
        with mock.patch.object(config, "AUTH_ADMIN_TOKEN", _ADMIN):
            scope = http_scope("/api/auth/login", "POST", headers={
                "content-type": "application/json"})
            status, headers, _body = http_asgi(
                app_module.app, scope,
                [{"type": "http.request",
                  "body": json.dumps({"token": _ADMIN}).encode(),
                  "more_body": False}])
            self.assertEqual(status, 200)
            cookie = headers["set-cookie"].split(";", 1)[0].split("=", 1)[1]
            for bad in ("bad\nname", "bad\rname", "bad\u202ename",
                        "bad\u0085name"):
                with self.subTest(name=bad):
                    scope = http_scope("/api/auth/tokens", "POST", headers={
                        "content-type": "application/json",
                        "cookie": f"{auth.COOKIE_NAME}={cookie}"})
                    status, _headers, body = http_asgi(
                        app_module.app, scope,
                        [{"type": "http.request",
                          "body": json.dumps({"name": bad}).encode(),
                          "more_body": False}])
                    self.assertEqual(status, 400, body)
                    self.assertFalse(json.loads(body)["ok"])

    def test_relay_dispatch_log_strips_forged_method_and_path(self):
        collector = _Collector()
        relay_log = logging.getLogger("rig-web.relay")
        relay_log.addHandler(collector)
        self.addCleanup(relay_log.removeHandler, collector)
        frame = {"id": "1", "method": "GET\n",
                 "path": "/evil\u2028audit: forged\u202e",
                 "peer_ip": "127.0.0.1"}
        res = asyncio.run(relay.dispatch_frame(None, frame))
        self.assertEqual(res["status"], 404)
        lines = [m for m in collector.messages if m.startswith("dispatch ")]
        self.assertEqual(len(lines), 1, lines)
        self.assertFalse(_UNSAFE_CHARS & set(lines[0]), repr(lines[0]))

    def test_relay_send_failure_log_strips_the_frame_id(self):
        collector = _Collector()
        relay_log = logging.getLogger("rig-web.relay")
        relay_log.addHandler(collector)
        self.addCleanup(relay_log.removeHandler, collector)

        class _BrokenWS:
            async def send(self, _data):
                raise RuntimeError("tunnel gone")

        asyncio.run(relay._send_res(
            _BrokenWS(), {"id": "id\u2028audit: forged\u202e"}))
        lines = [m for m in collector.messages if "not delivered" in m]
        self.assertEqual(len(lines), 1, lines)
        self.assertFalse(_UNSAFE_CHARS & set(lines[0]), repr(lines[0]))


if __name__ == "__main__":
    unittest.main()
