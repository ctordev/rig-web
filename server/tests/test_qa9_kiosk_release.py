#!/usr/bin/env python3
"""The kiosk self-update release endpoints (user decision 2026-12-20).

GET /api/kiosk/version and GET /api/kiosk/apk serve the staged kiosk APK
from the release directory (config.KIOSK_RELEASE_DIR). The tablet pulls the
newer APK from the rig; the install itself happens outside the app (root
boot script), so these endpoints are pure file serving: a missing directory
or manifest must answer "no update", never a 500. Stdlib unittest only.
"""
import json
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

import config  # noqa: E402
from harness import http_asgi, http_scope  # noqa: E402

import app as app_module  # noqa: E402


class ReleaseEndpointTests(unittest.TestCase):

    def _get(self, path):
        return http_asgi(app_module.app, http_scope(path, host="localhost"))

    def test_version_without_a_release_dir_is_no_update(self):
        with mock.patch.object(config, "KIOSK_RELEASE_DIR",
                               Path("/nonexistent-rigweb-dir")):
            status, _headers, body = self._get("/api/kiosk/version")
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body), {"versionCode": 0,
                                            "versionName": ""})

    def test_version_reads_the_staged_manifest(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / config.KIOSK_MANIFEST_NAME).write_text(json.dumps({
                "versionCode": 7, "versionName": "1.7"}))
            with mock.patch.object(config, "KIOSK_RELEASE_DIR", root):
                status, _headers, body = self._get("/api/kiosk/version")
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body), {"versionCode": 7,
                                            "versionName": "1.7"})

    def test_version_with_a_garbage_manifest_is_no_update(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / config.KIOSK_MANIFEST_NAME).write_text("{not json")
            with mock.patch.object(config, "KIOSK_RELEASE_DIR", root):
                status, _headers, body = self._get("/api/kiosk/version")
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body), {"versionCode": 0,
                                            "versionName": ""})

    def test_apk_404_when_nothing_is_staged(self):
        with mock.patch.object(config, "KIOSK_RELEASE_DIR",
                               Path("/nonexistent-rigweb-dir")):
            status, _headers, _body = self._get("/api/kiosk/apk")
        self.assertEqual(status, 404)

    def test_apk_serves_the_staged_bytes(self):
        payload = b"PK\x03\x04-fake-apk-bytes"
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / config.KIOSK_APK_NAME).write_bytes(payload)
            with mock.patch.object(config, "KIOSK_RELEASE_DIR", root):
                status, headers, body = self._get("/api/kiosk/apk")
        self.assertEqual(status, 200)
        self.assertEqual(body, payload)
        # the android package mime keeps adb/pm tooling happy
        self.assertIn("application/vnd.android.package-archive",
                      headers.get("content-type", ""))

    def test_apk_download_filename_names_the_release(self):
        # user decision 2026-12-28: the download carries a readable name,
        # the version from the staged manifest (versionName wins)
        payload = b"PK\x03\x04-fake-apk-bytes"
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / config.KIOSK_APK_NAME).write_bytes(payload)
            (root / config.KIOSK_MANIFEST_NAME).write_text(json.dumps({
                "versionCode": 55, "versionName": "0.8.5"}))
            with mock.patch.object(config, "KIOSK_RELEASE_DIR", root):
                status, headers, _body = self._get("/api/kiosk/apk")
        self.assertEqual(status, 200)
        self.assertEqual(headers.get("content-disposition"),
                         'attachment; filename="rig-web-kiosk-0.8.5.apk"')

    def test_apk_download_filename_falls_back_to_the_version_code(self):
        payload = b"PK\x03\x04-fake-apk-bytes"
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / config.KIOSK_APK_NAME).write_bytes(payload)
            (root / config.KIOSK_MANIFEST_NAME).write_text(json.dumps({
                "versionCode": 55}))
            with mock.patch.object(config, "KIOSK_RELEASE_DIR", root):
                _status, headers, _body = self._get("/api/kiosk/apk")
        self.assertEqual(headers.get("content-disposition"),
                         'attachment; filename="rig-web-kiosk-55.apk"')

    def test_apk_download_filename_falls_back_without_a_manifest(self):
        # the APK still serves under the bare name — never a 500
        payload = b"PK\x03\x04-fake-apk-bytes"
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / config.KIOSK_APK_NAME).write_bytes(payload)
            (root / config.KIOSK_MANIFEST_NAME).write_text("{not json")
            with mock.patch.object(config, "KIOSK_RELEASE_DIR", root):
                status, headers, body = self._get("/api/kiosk/apk")
        self.assertEqual(status, 200)
        self.assertEqual(body, payload)
        self.assertEqual(headers.get("content-disposition"),
                         'attachment; filename="rig-web-kiosk.apk"')

    def test_apk_download_filename_falls_back_on_non_ascii_version(self):
        # B18/N112: a non-ASCII alnum run (Cyrillic/CJK is not latin-1
        # encodable) used to flow into the Content-Disposition header and
        # 500; only ASCII filename-safe characters may pass
        payload = b"PK\x03\x04-fake-apk-bytes"
        for name in ("версия", "版本"):
            with self.subTest(versionName=name):
                with tempfile.TemporaryDirectory() as tmp:
                    root = Path(tmp)
                    (root / config.KIOSK_APK_NAME).write_bytes(payload)
                    (root / config.KIOSK_MANIFEST_NAME).write_text(
                        json.dumps({"versionCode": 9, "versionName": name}))
                    with mock.patch.object(config, "KIOSK_RELEASE_DIR", root):
                        status, headers, body = self._get("/api/kiosk/apk")
                self.assertEqual(status, 200)
                self.assertEqual(body, payload)
                self.assertEqual(
                    headers.get("content-disposition"),
                    'attachment; filename="rig-web-kiosk.apk"')

    def test_apk_download_filename_strips_header_breaking_characters(self):
        # a hand-edited manifest must not inject into the header: the
        # version part keeps only filename-safe characters
        payload = b"PK\x03\x04-fake-apk-bytes"
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / config.KIOSK_APK_NAME).write_bytes(payload)
            (root / config.KIOSK_MANIFEST_NAME).write_text(
                '{"versionName": "0.8.5\\r\\nInjected: yes"}')
            with mock.patch.object(config, "KIOSK_RELEASE_DIR", root):
                status, headers, _body = self._get("/api/kiosk/apk")
        self.assertEqual(status, 200)
        value = headers.get("content-disposition")
        self.assertNotIn("\r", value)
        self.assertNotIn("\n", value)
        self.assertEqual(value.count('"'), 2,
                         "only the two delimiters: %r" % value)
        self.assertTrue(value.endswith('.apk"'), value)

    def test_routes_are_registered_read_only(self):
        routes = {r.path: r for r in app_module.api.routes
                  if getattr(r, "path", None) in ("/api/kiosk/version",
                                                  "/api/kiosk/apk")}
        self.assertEqual(set(routes),
                         {"/api/kiosk/version", "/api/kiosk/apk"})
        for route in routes.values():
            self.assertEqual(route.methods, {"GET"})


if __name__ == "__main__":
    unittest.main(verbosity=2)