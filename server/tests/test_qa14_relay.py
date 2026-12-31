#!/usr/bin/env python3
"""The rig-side relay tunnel (plan 2026-12-27, sections 6.1 and 9.1).

Covers: the RIG_WEB_RELAY_* config fail-fast (fresh `import config`
subprocesses — config binds at import, the qa13 TLS pattern), the peer-IP
plumbing (D9: _client_host, the frame validation), the whitelist
duplicate parity against vps-hub/whitelist.json (D3, defense in depth), the
provisioning answer's relay_token field (D7), the GET /api/relay/status
shape (never a token), the dispatch through the FULL middleware stack (D8:
LocalNetOnly, SameOriginWrites, RequireAuth) and the settings masking of
the two relay tokens. Stdlib unittest only: run_qa.py runs every file via
`python -m unittest discover` — a pytest-style file would collect as zero
tests and the gate would pass empty.
"""
import anyio
import asyncio
import base64
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

import app as app_module  # noqa: E402
import auth  # noqa: E402
import config  # noqa: E402
import relay  # noqa: E402
import settings_api  # noqa: E402
import websockets  # noqa: E402
from _audit import _client_host  # noqa: E402
from harness import http_asgi, http_scope  # noqa: E402
from starlette.requests import Request  # noqa: E402

SERVER_DIR = Path(_bootstrap.SERVER_DIR)
# the parity fixture lives in the hub subproject — tests only, the runtime
# never reads it (the hub excludes /vps-hub/ from the rig rsync)
FIXTURE = SERVER_DIR.parent / "vps-hub" / "whitelist.json"
ADMIN = "qa14-admin-token-0123456789"
MASK = "********"


# ------------------------------------------------------------- config (D10/D11)
def _import_config(overrides: dict):
    """A fresh `import config` in a clean environment: the relay fail-fast
    observed exactly as the service meets it (the qa13 TLS pattern)."""
    env = {k: v for k, v in os.environ.items()
           if not k.startswith(("RIG_WEB_", "RIGWEB_"))}
    tmp = tempfile.mkdtemp(prefix="rig-web-qa14-cfg-")
    env.update({
        "PYTHONPATH": str(SERVER_DIR),
        "PYTHONDONTWRITEBYTECODE": "1",
        "RIG_WEB_FAKE": "1",
        "RIG_WEB_DATA_DIR": tmp,
    })
    env.update(overrides)
    try:
        return subprocess.run(
            [sys.executable, "-c",
             "import config; print(repr(config.RELAY_URL),"
             " repr(config.RELAY_TUNNEL_TOKEN),"
             " repr(config.RELAY_KIOSK_TOKEN), repr(config.RELAY_CA))"],
            env=env, capture_output=True, text=True, timeout=60)
    finally:
        import shutil
        shutil.rmtree(tmp, ignore_errors=True)


class RelayConfigTests(unittest.TestCase):
    """All four keys empty -> the relay is off and the app behaves as
    before (D10); any partial configuration -> SystemExit naming the
    variable; wss:// without the hub CA and non-loopback ws:// are refused
    (D11 — a silent system-trust fallback would defeat the own-CA rule)."""

    TOKENS = {"RIG_WEB_RELAY_TUNNEL_TOKEN": "t",
              "RIG_WEB_RELAY_KIOSK_TOKEN": "k"}

    def test_all_empty_relay_is_off(self):
        proc = _import_config({})
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(proc.stdout.split(), ["''", "''", "''", "''"])

    def test_url_without_tokens_names_them(self):
        proc = _import_config({
            "RIG_WEB_RELAY_URL": "wss://hub.example.test:8443/tunnel",
            "RIG_WEB_RELAY_CA": "/etc/rig-web/hub-ca.pem"})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("RIG_WEB_RELAY_TUNNEL_TOKEN", proc.stderr)
        self.assertIn("RIG_WEB_RELAY_KIOSK_TOKEN", proc.stderr)

    def test_tunnel_token_without_url_names_the_url(self):
        proc = _import_config({"RIG_WEB_RELAY_TUNNEL_TOKEN": "t"})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("RIG_WEB_RELAY_URL", proc.stderr)

    def test_kiosk_token_without_url_names_the_url(self):
        proc = _import_config({"RIG_WEB_RELAY_KIOSK_TOKEN": "k"})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("RIG_WEB_RELAY_URL", proc.stderr)

    def test_ca_without_url_is_meaningless(self):
        proc = _import_config({"RIG_WEB_RELAY_CA": "/etc/rig-web/hub-ca.pem"})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("RIG_WEB_RELAY_URL", proc.stderr)

    def test_wss_without_ca_is_refused(self):
        # a wss:// without the CA would silently fall back to the system
        # trust — the opposite of the own-CA rule (D1/D11)
        proc = _import_config({
            "RIG_WEB_RELAY_URL": "wss://hub.example.test:8443/tunnel",
            **self.TOKENS})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("RIG_WEB_RELAY_CA", proc.stderr)

    def test_ws_external_host_is_refused(self):
        proc = _import_config({
            "RIG_WEB_RELAY_URL": "ws://198.51.100.7:9000/tunnel",
            **self.TOKENS})
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("RIG_WEB_RELAY_URL", proc.stderr)

    def test_ws_loopback_is_ok(self):
        # development only: ws:// to loopback needs no CA (D11)
        for host in ("127.0.0.1", "[::1]", "localhost"):
            url = f"ws://{host}:9001/tunnel"
            with self.subTest(url=url):
                proc = _import_config({"RIG_WEB_RELAY_URL": url,
                                       **self.TOKENS})
                self.assertEqual(proc.returncode, 0, proc.stderr)
                self.assertIn(url, proc.stdout)

    def test_wss_with_ca_is_ok(self):
        proc = _import_config({
            "RIG_WEB_RELAY_URL": "wss://hub.example.test:8443/tunnel",
            "RIG_WEB_RELAY_CA": "/etc/rig-web/hub-ca.pem",
            **self.TOKENS})
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("wss://hub.example.test:8443/tunnel", proc.stdout)


# ------------------------------------------------------------- peer IP (D9)
class ClientHostTests(unittest.TestCase):
    """_client_host (the audit lines and the rate limits): the relay peer
    from the scope extensions wins; a same-named HTTP header is never
    consulted; the direct-call contract («?» without a scope) stays."""

    def test_without_extensions_the_tcp_peer(self):
        scope = http_scope("/api/power", "POST", peer=("203.0.113.9", 1))
        self.assertEqual(_client_host(Request(scope)), "203.0.113.9")

    def test_extensions_win(self):
        scope = http_scope("/api/power", "POST", peer=("127.0.0.1", 1))
        scope["extensions"] = {"rigweb.relay_peer_ip": "203.0.113.7"}
        self.assertEqual(_client_host(Request(scope)), "203.0.113.7")

    def test_spoofed_header_ignored(self):
        # a forged header named like the extension never reaches the rate
        # limits or the audit: only scope["extensions"] is the source
        scope = http_scope(
            "/api/power", "POST", peer=("192.0.2.5", 1234),
            headers={"rigweb.relay_peer_ip": "203.0.113.7"})
        self.assertEqual(_client_host(Request(scope)), "192.0.2.5")
        scope["extensions"] = {"rigweb.relay_peer_ip": "203.0.113.9"}
        self.assertEqual(_client_host(Request(scope)), "203.0.113.9")

    def test_no_client_is_a_question_mark(self):
        scope = http_scope("/api/power", "POST")
        del scope["client"]
        self.assertEqual(_client_host(Request(scope)), "?")

    def test_direct_call_without_scope(self):
        class Bare:
            pass

        self.assertEqual(_client_host(Bare()), "?")


class PeerIpValidationTests(unittest.TestCase):
    """validated_peer_ip (D9): only a plain IP address passes; everything
    else — control characters, newlines, non-addresses — falls back to
    127.0.0.1, so the audit log never sees an injection attempt."""

    def test_valid_addresses_pass_through(self):
        for ip in ("203.0.113.7", "127.0.0.1", "::1", "2001:db8::1"):
            self.assertEqual(relay.validated_peer_ip(ip), ip)

    def test_garbage_falls_back(self):
        for garbage in ("", "not-an-ip", "127.0.0.1\n",
                        "127.0.0.1\r\nX-Injected: 1", "127.0.0.1\x00",
                        "203.0.113", "999.1.1.1", "0177.0.0.1",
                        "127.0.0.1; rm -rf /", None, 42, ["127.0.0.1"]):
            with self.subTest(garbage=repr(garbage)):
                self.assertEqual(relay.validated_peer_ip(garbage),
                                 "127.0.0.1")


# ------------------------------------------------------- whitelist parity (D3)
class WhitelistParityTests(unittest.TestCase):
    """The rig-side duplicate of vps-hub/src/whitelist.rs must stay identical
    to the hub table: vps-hub/whitelist.json is the parity fixture BOTH sides
    pin (the Rust unit tests read it too). A req frame with a path outside
    the table must be refused even when the hub is compromised."""

    @classmethod
    def setUpClass(cls):
        cls.fixture = json.loads(FIXTURE.read_text(encoding="utf-8"))

    def test_fixture_shape(self):
        self.assertEqual(len(self.fixture["entries"]), 11)
        self.assertEqual(len(self.fixture["local"]), 2)
        self.assertEqual(len(self.fixture["vectors"]), 22)

    def test_table_matches_fixture_entries(self):
        self.assertEqual(len(relay.ENTRIES), len(self.fixture["entries"]))
        for (method, pattern, token), entry in zip(
                relay.ENTRIES, self.fixture["entries"]):
            self.assertEqual(method, entry["method"])
            self.assertEqual(pattern, entry["path"])
            self.assertEqual(token, entry["token"])

    def test_all_fixture_vectors(self):
        for vector in self.fixture["vectors"]:
            decision = relay.classify(vector["method"], vector["path"])
            expect = vector["expect"]
            with self.subTest(**vector):
                if expect in ("relay", "relay-no-token"):
                    self.assertIsNotNone(decision, vector)
                    normalized, token_required = decision
                    self.assertEqual(token_required, expect == "relay")
                    if "normalized" in vector:
                        self.assertEqual(normalized, vector["normalized"])
                else:
                    # "404" and "local": the rig refuses BOTH — the hub's
                    # local endpoints (/healthz, /ca) never arrive through
                    # the tunnel, the hub serves them itself
                    self.assertIsNone(decision, vector)

    def test_excluded_paths_are_404(self):
        for path in ("/api/state",
                     "/ws/log", "/api/tls/ca", "/api/settings",
                     "/healthz", "/ca"):
            with self.subTest(path=path):
                self.assertIsNone(relay.classify("GET", path))

    def test_apk_is_relaid_without_a_token(self):
        # the phone downloads the release APK through the hub with no relay
        # token (user decision 2026-12-28): the rig-side mirror must accept
        # it without a token, exactly like provisioning; the version
        # manifest rides along (second round, same decision) — without it
        # a hub-mode kiosk's update check would answer 404 through the hub
        decision = relay.classify("GET", "/api/kiosk/apk")
        self.assertIsNotNone(decision)
        normalized, token_required = decision
        self.assertEqual(normalized, "/api/kiosk/apk")
        self.assertFalse(token_required)
        self.assertIsNone(relay.classify("POST", "/api/kiosk/apk"))
        version = relay.classify("GET", "/api/kiosk/version")
        self.assertIsNotNone(version)
        self.assertEqual(version[0], "/api/kiosk/version")
        self.assertFalse(version[1])

    def test_method_must_match_exactly(self):
        # /api/models/x/start — POST only, a GET is a 404 (not a 405)
        self.assertIsNone(relay.classify("GET", "/api/models/m1/start"))
        self.assertIsNotNone(relay.classify("POST", "/api/models/m1/start"))
        # case sensitive on both sides
        self.assertIsNone(relay.classify("get", "/api/models"))
        self.assertIsNone(relay.classify("GET", "/API/MODELS"))

    def test_id_segment_is_one_non_empty_segment(self):
        self.assertIsNotNone(relay.classify("POST", "/api/models/abc-123/start"))
        # empty segment — refused by normalization (`//`)
        self.assertIsNone(relay.classify("POST", "/api/models//start"))
        # two segments where {id} stands — no match
        self.assertIsNone(relay.classify("POST", "/api/models/a/b/start"))
        # the literal {id} text IS a non-empty segment: the placeholder
        # matches it exactly like a regex [^/]+ would (the rig answers 404
        # for an unknown model id anyway)
        self.assertIsNotNone(relay.classify("POST", "/api/models/{id}/start"))

    def test_normalization_details(self):
        # the hub mirror, case for case (whitelist.rs::normalization_details)
        self.assertEqual(relay.normalize_path("/api/kiosk/state/"),
                         "/api/kiosk/state")
        self.assertEqual(relay.normalize_path("/"), "/")
        # double trailing slash — refused earlier by the `//` rule
        self.assertIsNone(relay.normalize_path("/api/kiosk/state//"))
        # encoded slash refused in the RAW form (both cases)
        self.assertIsNone(relay.normalize_path("/api/kiosk/%2Fstate"))
        self.assertIsNone(relay.normalize_path("/api/kiosk/%2fstate"))
        # NUL and control escapes refused in the RAW form
        self.assertIsNone(relay.normalize_path("/api/kiosk/state%00"))
        self.assertIsNone(relay.normalize_path("/api/kiosk/state%0A"))
        # backslash escape refused
        self.assertIsNone(relay.normalize_path("/api/kiosk%5Cstate"))
        # single decode only: %252F survives decoding as the text %2F and
        # then simply misses the exact match — it never becomes a real slash
        self.assertEqual(relay.normalize_path("/api/kiosk/%252Fstate"),
                         "/api/kiosk/%2Fstate")
        # invalid escapes are refused
        self.assertIsNone(relay.normalize_path("/api/kiosk/%zz"))
        self.assertIsNone(relay.normalize_path("/api/kiosk/%2"))
        self.assertIsNone(relay.normalize_path("/api/kiosk/%"))
        # decoded control bytes / non-ASCII refused
        self.assertIsNone(relay.normalize_path("/api/kiosk/%00state"))
        self.assertIsNone(relay.normalize_path("/api/kiosk/%C0%80"))
        # `;` parameters refused
        self.assertIsNone(relay.normalize_path("/api/kiosk/state;x=1"))
        # `..` segments refused, both raw and encoded
        self.assertIsNone(relay.normalize_path("/api/kiosk/../state"))
        self.assertIsNone(relay.normalize_path("/api/kiosk/%2e%2e/state"))
        # `//` refused
        self.assertIsNone(relay.normalize_path("/api//kiosk/state"))
        # a path not starting with '/' is refused
        self.assertIsNone(relay.normalize_path("api/kiosk/state"))
        # a dot-segment that is NOT `..` is harmless
        self.assertEqual(relay.normalize_path("/api/./kiosk/state"),
                         "/api/./kiosk/state")


# ------------------------------------------------- provisioning (D7) + status
class ProvisionRelayTokenTests(unittest.TestCase):
    """The provisioning answer ALWAYS carries relay_token (D7): the string
    when the relay is configured, null when it is off (the kiosk erases its
    stored copy); secret and name do not change."""

    def setUp(self):
        self.store = auth.auth_path()
        self.key = auth.auth_key_path()
        self._clean_store_files()
        auth._PAIR_CODES.clear()
        auth._PROVISION_CODES.clear()
        auth._FAILURES.clear()
        # the provision route answers _auth_disabled() without a session or
        # the admin token: enable authorization the qa13 way (auth.py reads
        # the config attribute at call time)
        patcher = mock.patch.object(config, "AUTH_ADMIN_TOKEN", ADMIN)
        patcher.start()
        self.addCleanup(patcher.stop)

    def tearDown(self):
        self._clean_store_files()

    def _clean_store_files(self):
        for path in (self.store, self.key,
                     self.store.with_name(self.store.name + ".tmp"),
                     self.key.with_name(self.key.name + ".tmp")):
            path.unlink(missing_ok=True)

    def _exchange(self):
        """One provision exchange through the full stack; returns the
        parsed answer."""
        account, secret = auth.create_account("kiosk")
        code = auth.issue_provision_code(account["id"], secret)
        scope = http_scope("/api/auth/provision", "POST",
                           headers={"content-type": "application/json"})
        body = json.dumps({"code": code}).encode()
        status, _headers, raw = http_asgi(
            app_module.app, scope,
            [{"type": "http.request", "body": body, "more_body": False}])
        self.assertEqual(status, 200, raw)
        return json.loads(raw)

    def test_relay_configured_carries_the_token(self):
        with mock.patch.object(config, "RELAY_KIOSK_TOKEN",
                               "qa14-kiosk-token"):
            answer = self._exchange()
        self.assertEqual(answer["relay_token"], "qa14-kiosk-token")

    def test_relay_off_carries_null(self):
        with mock.patch.object(config, "RELAY_KIOSK_TOKEN", ""):
            answer = self._exchange()
        self.assertIsNone(answer["relay_token"])

    def test_secret_and_name_unchanged(self):
        account, secret = auth.create_account("kiosk")
        code = auth.issue_provision_code(account["id"], secret)
        scope = http_scope("/api/auth/provision", "POST",
                           headers={"content-type": "application/json"})
        body = json.dumps({"code": code}).encode()
        with mock.patch.object(config, "RELAY_KIOSK_TOKEN", "qa14-kiosk"):
            _status, _headers, raw = http_asgi(
                app_module.app, scope,
                [{"type": "http.request", "body": body,
                  "more_body": False}])
        answer = json.loads(raw)
        self.assertEqual(answer["secret"], secret)
        self.assertEqual(answer["name"], "kiosk")


class RelayStatusTests(unittest.TestCase):
    """GET /api/relay/status: the shape of plan §6.3, public_url only for
    wss://, and NEVER a token anywhere in the payload."""

    def _get(self):
        scope = http_scope("/api/relay/status", host="localhost")
        status, _headers, raw = http_asgi(app_module.app, scope)
        self.assertEqual(status, 200)
        return json.loads(raw)

    def test_disabled_shape(self):
        with mock.patch.object(config, "RELAY_URL", ""):
            payload = self._get()
        self.assertEqual(payload, {"enabled": False, "url": None,
                                   "connected": False, "last_error": None,
                                   "public_url": None})

    def test_enabled_wss(self):
        with mock.patch.object(config, "RELAY_URL",
                               "wss://hub.example.test:8443/tunnel"):
            payload = self._get()
        self.assertEqual(payload, {
            "enabled": True, "url": "hub.example.test:8443",
            "connected": False, "last_error": None,
            "public_url": "https://hub.example.test:8443"})

    def test_enabled_ws_loopback_has_no_public_url(self):
        # a dev ws:// has no public origin: the second QR is not drawn
        with mock.patch.object(config, "RELAY_URL",
                               "ws://127.0.0.1:9001/tunnel"):
            payload = self._get()
        self.assertEqual(payload["url"], "127.0.0.1:9001")
        self.assertIsNone(payload["public_url"])

    def test_reflects_the_tunnel_state(self):
        with mock.patch.object(config, "RELAY_URL",
                               "wss://hub.example.test:8443/tunnel"), \
                mock.patch.object(relay, "_connected", True), \
                mock.patch.object(relay, "_last_error", "tunnel refused"):
            payload = self._get()
        self.assertTrue(payload["connected"])
        self.assertEqual(payload["last_error"], "tunnel refused")

    def test_tokens_never_leak(self):
        with mock.patch.object(config, "RELAY_URL",
                               "wss://hub.example.test:8443/tunnel"), \
                mock.patch.object(config, "RELAY_TUNNEL_TOKEN",
                                  "qa14-secret-tunnel-token"), \
                mock.patch.object(config, "RELAY_KIOSK_TOKEN",
                                  "qa14-secret-kiosk-token"):
            scope = http_scope("/api/relay/status", host="localhost")
            _status, _headers, raw = http_asgi(app_module.app, scope)
        self.assertNotIn(b"qa14-secret-tunnel-token", raw)
        self.assertNotIn(b"qa14-secret-kiosk-token", raw)
        payload = json.loads(raw)
        # url is host:port only — no scheme, no path, no token
        self.assertEqual(payload["url"], "hub.example.test:8443")


# ------------------------------------------------------------ dispatch (D8)
class DispatchScopeTests(unittest.TestCase):
    """The dispatch runs through the FULL middleware stack (D8): the scope
    the relay builds passes LocalNetOnly (127.0.0.1), SameOriginWrites (the
    always-present loopback Host) and keeps RequireAuth intact."""

    @staticmethod
    def _frame(**over):
        frame = {"t": "req", "id": "qa14-id-1", "method": "GET",
                 "path": "/api/kiosk/state", "query": "",
                 "peer_ip": "203.0.113.7", "headers": {}, "body": ""}
        frame.update(over)
        return frame

    def test_build_scope_always_carries_host_peer_and_server(self):
        scope = relay.build_scope("GET", "/api/models", "a=1", [], b"",
                                  "203.0.113.7")
        headers = dict(scope["headers"])
        # the Host header is ALWAYS present (SameOriginWrites answers 403
        # "host header required" without it) and carries the rig's own port
        self.assertEqual(headers[b"host"],
                         f"127.0.0.1:{config.PORT}".encode())
        self.assertEqual(scope["client"], ("127.0.0.1", 0))
        self.assertEqual(scope["server"], ("127.0.0.1", config.PORT))
        self.assertEqual(scope["extensions"]["rigweb.relay_peer_ip"],
                         "203.0.113.7")
        self.assertEqual(scope["query_string"], b"a=1")

    def test_only_passthrough_headers_travel(self):
        frame_headers = {
            "cookie": "rigweb_session=x",
            "content-type": "application/json",
            "accept": "*/*",
            # everything else is dropped — the kiosk's relay header the hub
            # strips, and a forged Host/Origin never travels
            "x-rigweb-relay": "leak",
            "host": "evil.example",
            "origin": "http://evil.example",
            "x-forwarded-for": "1.2.3.4",
        }
        headers = relay._frame_headers({"headers": frame_headers})
        self.assertEqual({k for k, _ in headers},
                         {b"cookie", b"content-type", b"accept"})
        scope = relay.build_scope("GET", "/x", "", headers, b"", "127.0.0.1")
        hosts = [v for k, v in scope["headers"] if k == b"host"]
        self.assertEqual(hosts, [f"127.0.0.1:{config.PORT}".encode()])

    def test_missing_host_header_is_403(self):
        # the reason build_scope always adds the Host: without it
        # SameOriginWrites answers 403 "host header required"
        scope = http_scope("/api/kiosk/state", host=None)
        status, _headers, body = http_asgi(app_module.app, scope)
        self.assertEqual(status, 403)
        self.assertIn("host header required", body.decode())

    def test_whitelisted_get_answers_through_the_full_stack(self):
        # client 127.0.0.1 passes LocalNetOnly and the loopback Host passes
        # SameOriginWrites: the whitelisted read answers 200
        res = asyncio.run(relay.dispatch_frame(app_module.app,
                                               self._frame()))
        self.assertEqual(res["status"], 200)
        self.assertEqual(res["id"], "qa14-id-1")
        json.loads(base64.b64decode(res["body"]))  # a real JSON payload

    def test_stats_query_travels_separate_from_the_path(self):
        # the stats window travels in the QUERY, never in the whitelisted
        # path: the req frame carries path and query as separate fields,
        # classify() sees the bare path only, and the app receives the
        # query untouched (build_scope -> query_string)
        res = asyncio.run(relay.dispatch_frame(
            app_module.app,
            self._frame(path="/api/stats", query="window=week")))
        self.assertEqual(res["status"], 200)
        json.loads(base64.b64decode(res["body"]))  # a real JSON payload

    def test_apk_dispatch_carries_the_download_filename(self):
        # user decision 2026-12-28: the rig side of the relay forwards
        # Content-Disposition into the res frame (the hub allowlist carries
        # it to the client); a staged fake release under a temp dir keeps
        # the production data/ out of the test
        payload = b"PK\x03\x04-fake-apk"
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / config.KIOSK_APK_NAME).write_bytes(payload)
            (root / config.KIOSK_MANIFEST_NAME).write_text(json.dumps({
                "versionCode": 55, "versionName": "0.8.5"}))
            with mock.patch.object(config, "KIOSK_RELEASE_DIR", root):
                res = asyncio.run(relay.dispatch_frame(
                    app_module.app, self._frame(path="/api/kiosk/apk")))
        self.assertEqual(res["status"], 200)
        self.assertEqual(base64.b64decode(res["body"]), payload)
        self.assertEqual(res["headers"].get("content-disposition"),
                         'attachment; filename="rig-web-kiosk-0.8.5.apk"')

    def test_mutation_without_cookie_is_401(self):
        # authorization is intact: RequireAuth refuses before the handler
        with mock.patch.object(config, "AUTH_ADMIN_TOKEN", ADMIN):
            res = asyncio.run(relay.dispatch_frame(
                app_module.app,
                self._frame(method="POST", path="/api/power",
                            headers={"content-type": "application/json"},
                            body=base64.b64encode(
                                b'{"action": "reboot"}').decode())))
        self.assertEqual(res["status"], 401)
        self.assertEqual(json.loads(base64.b64decode(res["body"])),
                         {"ok": False, "error": "authentication required"})

    def test_mutation_with_device_cookie_reaches_the_handler(self):
        with mock.patch.object(config, "AUTH_ADMIN_TOKEN", ADMIN), \
                mock.patch.object(config, "POWER_ENABLED", "1"):
            # login through the tunnel dispatch: the answer sets the cookie
            login = asyncio.run(relay.dispatch_frame(
                app_module.app,
                self._frame(method="POST", path="/api/auth/login",
                            headers={"content-type": "application/json"},
                            body=base64.b64encode(
                                json.dumps({"token": ADMIN}).encode()
                            ).decode())))
            self.assertEqual(login["status"], 200)
            # exactly ONE cookie on login (the hub forwards a single line,
            # plan §5.4)
            self.assertIn("set-cookie", login["headers"])
            cookie = login["headers"]["set-cookie"].split(";", 1)[0]
            self.assertTrue(cookie.startswith(auth.COOKIE_NAME + "="))
            # the same mutation with the device cookie reaches the handler:
            # fake mode answers 200 before any command execution
            power = asyncio.run(relay.dispatch_frame(
                app_module.app,
                self._frame(method="POST", path="/api/power",
                            headers={"content-type": "application/json",
                                     "cookie": cookie},
                            body=base64.b64encode(
                                b'{"action": "reboot"}').decode())))
        self.assertEqual(power["status"], 200)
        payload = json.loads(base64.b64decode(power["body"]))
        self.assertTrue(payload["ok"])
        self.assertTrue(payload.get("fake"))

    def test_off_table_path_never_reaches_the_app(self):
        # defense in depth (D3): even through the dispatcher, a path outside
        # the whitelist answers 404 without touching the app
        called = []

        async def sentinel(scope, receive, send):
            called.append(scope)

        res = asyncio.run(relay.dispatch_frame(
            sentinel, self._frame(path="/api/state")))
        self.assertEqual(res["status"], 404)
        self.assertEqual(called, [])
        self.assertEqual(json.loads(base64.b64decode(res["body"])),
                         {"ok": False, "error": "not found"})

    def test_body_cap_and_bad_base64(self):
        called = []

        async def sentinel(scope, receive, send):
            called.append(scope)

        huge = base64.b64encode(
            b"x" * (relay.MAX_REQUEST_BODY_KB * 1024 + 1)).decode()
        res = asyncio.run(relay.dispatch_frame(
            sentinel, self._frame(method="POST", path="/api/power",
                                  body=huge)))
        self.assertEqual(res["status"], 413)
        self.assertEqual(called, [])
        res = asyncio.run(relay.dispatch_frame(
            sentinel, self._frame(body="not base64!!")))
        self.assertEqual(res["status"], 400)
        self.assertEqual(called, [])

    def test_peer_ip_validation_lands_in_the_scope(self):
        scopes = []

        async def sentinel(scope, receive, send):
            scopes.append(scope)
            await send({"type": "http.response.start", "status": 200,
                        "headers": [(b"content-type",
                                     b"application/json")]})
            await send({"type": "http.response.body", "body": b"{}"})

        peers = (("203.0.113.7", "203.0.113.7"),
                 ("203.0.113.7\n", "127.0.0.1"),
                 ("evil\x00", "127.0.0.1"),
                 ("not-an-ip", "127.0.0.1"))
        for peer, _expected in peers:
            res = asyncio.run(relay.dispatch_frame(
                sentinel, self._frame(peer_ip=peer)))
            self.assertEqual(res["status"], 200)
        self.assertEqual(
            [s["extensions"]["rigweb.relay_peer_ip"] for s in scopes],
            ["203.0.113.7", "127.0.0.1", "127.0.0.1", "127.0.0.1"])

    def test_dispatch_exception_answers_500(self):
        async def exploding(scope, receive, send):
            raise RuntimeError("boom")

        res = asyncio.run(relay.dispatch_frame(exploding, self._frame()))
        self.assertEqual(res["status"], 500)
        self.assertEqual(json.loads(base64.b64decode(res["body"])),
                         {"ok": False, "error": "rig error"})

    def test_response_cap_answers_502(self):
        # the memory guard: a body above the mirrored cap answers 502
        # instead of a giant frame (plan §6.1)
        async def giant(scope, receive, send):
            await send({"type": "http.response.start", "status": 200,
                        "headers": []})
            await send({"type": "http.response.body",
                        "body": b"x" * (relay.MAX_RESPONSE_MB * 1024 * 1024
                                        + 1)})

        res = asyncio.run(relay.dispatch_frame(giant, self._frame()))
        self.assertEqual(res["status"], 502)
        self.assertEqual(json.loads(base64.b64decode(res["body"])),
                         {"ok": False, "error": "response too large"})

    def test_streaming_response_is_not_cut_by_the_relay_receive(self):
        # regression (prod 2026-12-28): the APK leg through the hub came
        # back 200-with-an-empty-body. StreamingResponse/FileResponse run
        # their disconnect listener concurrently with the body: it polls
        # receive() until http.disconnect, and the relay's one-shot receive
        # answered http.disconnect immediately — the stream was cancelled
        # before the first chunk (only http.response.start went out). The
        # fake app below mirrors that exact shape (anyio task group, the
        # listener as the main task, the stream in the background).
        chunks = [b"PK-fake", b"-apk-", b"-bytes"]

        async def streaming(scope, receive, send):
            async with anyio.create_task_group() as task_group:

                async def wrap(func):
                    await func()
                    task_group.cancel_scope.cancel()

                async def stream():
                    await send({"type": "http.response.start",
                                "status": 200,
                                "headers": [(b"content-type",
                                             b"application/vnd.android."
                                             b"package-archive")]})
                    for chunk in chunks:
                        await send({"type": "http.response.body",
                                    "body": chunk, "more_body": True})
                    await send({"type": "http.response.body", "body": b"",
                                "more_body": False})

                async def listener():
                    while True:
                        message = await receive()
                        if message["type"] == "http.disconnect":
                            return

                task_group.start_soon(wrap, stream)
                await wrap(listener)

        res = asyncio.run(relay.dispatch_frame(streaming, self._frame()))
        self.assertEqual(res["status"], 200)
        # the whole body arrived: every chunk survived the relay receive
        self.assertEqual(base64.b64decode(res["body"]), b"".join(chunks))


# ------------------------------------------------- tunnel session state
class TunnelSessionStateTests(unittest.TestCase):
    """A tunnel session that ends in an ORDINARY close must reset the
    module state: relay._connected back to False and relay._last_error
    to a descriptive text. Otherwise, once the hub drops or the network
    blinks, GET /api/relay/status keeps reporting connected:true while
    the socket is closed — the status chip lies exactly at the moment of
    the accident. The refusal codes and a failed connect reset the state
    on their own; an ordinary close must reset it too. A real websockets
    server on the loopback closes the session with a normal code, so the
    branch exercised is the real one (D11 allows ws:// on loopback)."""

    def test_ordinary_close_resets_the_state(self):
        async def scenario():
            async def handler(ws):
                # read the hello frame, then close normally (code 1000)
                await ws.recv()
                await ws.close()

            async with websockets.serve(handler, "127.0.0.1", 0) as server:
                port = server.sockets[0].getsockname()[1]
                with mock.patch.object(config, "RELAY_URL",
                                       f"ws://127.0.0.1:{port}/tunnel"), \
                        mock.patch.object(config, "RELAY_TUNNEL_TOKEN",
                                           "qa14-tunnel-token"), \
                        mock.patch.object(relay, "_connected", False), \
                        mock.patch.object(relay, "_last_error", None):

                    async def asgi(scope, receive, send):
                        pass  # no req frame arrives: nothing is dispatched

                    established, code = await asyncio.wait_for(
                        relay._tunnel_once(asgi), timeout=15)

                    # the session really ran and ended in an ordinary
                    # close (not a refusal, not a failed connect) ...
                    self.assertTrue(established)
                    self.assertNotIn(code, relay._REFUSAL_CODES)
                    # ... and left the state reset, not connected:true
                    self.assertFalse(relay._connected)
                    self.assertTrue(relay._last_error)

        asyncio.run(scenario())


# ------------------------------------------------------ settings masking
class RelaySettingsMaskingTests(unittest.TestCase):
    """The two relay tokens are masked in GET /api/settings; the URL and
    the CA path are not secrets; all four keys are locked spec entries."""

    RELAY_KEYS = ("RIG_WEB_RELAY_URL", "RIG_WEB_RELAY_TUNNEL_TOKEN",
                  "RIG_WEB_RELAY_KIOSK_TOKEN", "RIG_WEB_RELAY_CA")
    ENV = {"RIG_WEB_RELAY_TUNNEL_TOKEN": "qa14-secret-tunnel",
           "RIG_WEB_RELAY_KIOSK_TOKEN": "qa14-secret-kiosk",
           "RIG_WEB_RELAY_URL": "wss://hub.example.test:8443/tunnel",
           "RIG_WEB_RELAY_CA": "/etc/rig-web/hub-ca.pem"}

    def test_tokens_masked_url_visible(self):
        saved = {k: os.environ.get(k) for k in self.ENV}
        os.environ.update(self.ENV)
        try:
            scope = http_scope("/api/settings", host="localhost")
            status, _headers, raw = http_asgi(app_module.app, scope)
        finally:
            for key, value in saved.items():
                if value is None:
                    os.environ.pop(key, None)
                else:
                    os.environ[key] = value
        self.assertEqual(status, 200)
        items = {it["key"]: it for it in json.loads(raw)["items"]}
        for key in self.RELAY_KEYS:
            self.assertIn(key, items)
        self.assertEqual(items["RIG_WEB_RELAY_TUNNEL_TOKEN"]["value"], MASK)
        self.assertEqual(items["RIG_WEB_RELAY_KIOSK_TOKEN"]["value"], MASK)
        self.assertEqual(items["RIG_WEB_RELAY_TUNNEL_TOKEN"]["source"],
                         "env")
        # the URL and the CA path are not secrets — they render as they are
        self.assertEqual(items["RIG_WEB_RELAY_URL"]["value"],
                         self.ENV["RIG_WEB_RELAY_URL"])
        self.assertEqual(items["RIG_WEB_RELAY_CA"]["value"],
                         self.ENV["RIG_WEB_RELAY_CA"])
        # the raw payload never carries the token values
        self.assertNotIn(b"qa14-secret-tunnel", raw)
        self.assertNotIn(b"qa14-secret-kiosk", raw)

    def test_locked_spec_entries(self):
        for key in self.RELAY_KEYS:
            with self.subTest(key=key):
                spec = settings_api.SPEC_BY_KEY[key]
                self.assertFalse(spec.editable)
                self.assertEqual(spec.apply, "static")
                self.assertTrue(spec.locked_reason)
                self.assertIn(key, config._SETTINGS_LOCKED)

    def test_put_rejects_locked_relay_keys(self):
        scope = http_scope("/api/settings", "PUT", host="localhost",
                           headers={"content-type": "application/json"})
        body = json.dumps({"values": {
            "RIG_WEB_RELAY_TUNNEL_TOKEN": "qa14-replacement"}}).encode()
        status, _headers, raw = http_asgi(
            app_module.app, scope,
            [{"type": "http.request", "body": body, "more_body": False}])
        self.assertEqual(status, 400)
        payload = json.loads(raw)
        self.assertFalse(payload["ok"])
        self.assertIn("RIG_WEB_RELAY_TUNNEL_TOKEN", payload["error"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
