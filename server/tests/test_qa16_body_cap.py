"""B17/N111 regression: direct-LAN request bodies are capped at 1 MiB.

The three hand-read body sites (PUT /api/settings, POST /api/stats/reset and
the auth JSON helper behind login/pair/provision) used to call
``await request.body()`` unconditionally, buffering the whole body in memory.
The cap mirrors the relay path: a Content-Length over the limit is refused
before reading, and a streamed body stops as soon as it crosses the limit —
both answer 413 in the project's JSON error shape. Ordinary JSON bodies keep
working unchanged.
"""
import json
import unittest
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

import config  # noqa: E402
from harness import http_asgi, http_scope  # noqa: E402

import app as app_module  # noqa: E402

MAX_BODY = 1024 * 1024
PAYLOAD_PREFIX = b'{"values": {}}'


def _oversized(prefix: bytes) -> bytes:
    return prefix + b" " * (MAX_BODY + 1 - len(prefix))


class BodyCapTests(unittest.TestCase):
    def _request(self, method: str, path: str, body: bytes = b"",
                 headers: dict[str, str] | None = None,
                 chunks: list[bytes] | None = None):
        hdrs = {"content-type": "application/json"}
        if headers:
            hdrs.update(headers)
        scope = http_scope(path, method, headers=hdrs)
        if chunks is not None:
            incoming = [
                {"type": "http.request", "body": chunk,
                 "more_body": i < len(chunks) - 1}
                for i, chunk in enumerate(chunks)
            ]
        else:
            incoming = [{"type": "http.request", "body": body,
                         "more_body": False}]
        return http_asgi(app_module.app, scope, incoming)

    def test_settings_put_rejects_an_oversized_body(self):
        status, _headers, body = self._request(
            "PUT", "/api/settings", _oversized(PAYLOAD_PREFIX),
            headers={"content-length": str(len(_oversized(PAYLOAD_PREFIX)))})
        self.assertEqual(status, 413, body)
        payload = json.loads(body)
        self.assertFalse(payload.get("ok"))
        self.assertIn("too large", payload.get("error", ""))

    def test_settings_put_rejects_a_chunked_body_over_the_cap(self):
        chunk = b" " * (256 * 1024)
        chunks = [PAYLOAD_PREFIX] + [chunk] * 4  # > 1 MiB in four chunks
        status, _headers, body = self._request(
            "PUT", "/api/settings", chunks=chunks)
        self.assertEqual(status, 413, body)
        self.assertIn("too large", json.loads(body).get("error", ""))

    def test_settings_put_rejects_a_declared_content_length_over_the_cap(self):
        status, _headers, body = self._request(
            "PUT", "/api/settings", b'{"values": {}}',
            headers={"content-length": str(MAX_BODY + 1)})
        self.assertEqual(status, 413, body)

    def test_stats_reset_rejects_an_oversized_body(self):
        status, _headers, body = self._request(
            "POST", "/api/stats/reset", _oversized(b"{"))
        self.assertEqual(status, 413, body)
        self.assertIn("too large", json.loads(body).get("error", ""))

    def test_auth_json_body_rejects_an_oversized_body(self):
        with mock.patch.object(config, "AUTH_ADMIN_TOKEN", "qa-admin-token"):
            status, _headers, body = self._request(
                "POST", "/api/auth/login", _oversized(b'{"token": "x"}'))
        self.assertEqual(status, 413, body)
        self.assertIn("too large", json.loads(body).get("error", ""))

    def test_normal_json_body_still_works(self):
        status, _headers, body = self._request(
            "PUT", "/api/settings", b'{"values": {}}')
        self.assertEqual(status, 200, body)
        self.assertEqual(json.loads(body), {"ok": True, "applied": [],
                                            "restart_required": []})


if __name__ == "__main__":
    unittest.main()
