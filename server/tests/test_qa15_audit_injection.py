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
import logging
import unittest

import _bootstrap

_bootstrap.ensure_test_env()

from harness import http_asgi, http_scope  # noqa: E402

import app as app_module  # noqa: E402

# what %0A decodes to inside the path param: a forged second audit line
_FORGED = "m1\naudit: model stop evil from 10.0.0.9: 200"
_CONTROL_CHARS = frozenset(chr(c) for c in range(0x20)) | {"\x7f"}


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


if __name__ == "__main__":
    unittest.main()
