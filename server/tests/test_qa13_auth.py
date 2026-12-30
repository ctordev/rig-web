#!/usr/bin/env python3
"""Device-token authorization for the dangerous operations (plan 2026-12-25).

Covers the frozen decisions of the plan: the deny-by-default middleware
(every mutation route, the protected GET prefix and every WebSocket handshake
need a session cookie, except the named exemptions), the admin token
bootstrap without auth.json, the one-time pair codes with their 60 s TTL, the
kiosk provision codes with their 10 min TTL (2026-12-26 requirement: the
access-card QR feeds the kiosk app, the code exchanges for the account
secret once), instant device revocation, the login/pair rate limit (the 11th
failure in a minute IS the 429), the 0600 store (sha256 hashes AND
AES-256-GCM-encrypted secret copies — user decision 2026-12-26 — with the
reveal endpoint recovering the SAME secret and the pair-url endpoint minting
a fresh browser sign-in URL on demand), and the backward-compatible
disabled state. The admin-token comparison runs on UTF-8 bytes: a non-ASCII
cookie or token answers an honest 401 (and counts against the rate limiter)
instead of a 500. Plus the route-guard test: it walks
app.routes and pins that every mutation route is middleware-protected or in
the named exempt list — a new dangerous route can never pass unnoticed.

Everything runs in-process against the real middleware stack (the qa12
pattern); the store lives in the throwaway DATA_DIR of _bootstrap.
"""
import base64
import json
import os
import stat
import time
import unittest
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

import app as app_module  # noqa: E402
import auth  # noqa: E402
import config  # noqa: E402
import middleware  # noqa: E402
from fastapi.routing import APIRoute, APIWebSocketRoute  # noqa: E402
from harness import call_asgi, http_asgi, http_scope, ws_scope  # noqa: E402

ADMIN = "qa-admin-token-0123456789"
DEFAULT_PEER = ("127.0.0.1", 12345)

# The dangerous groups of plan section 1, as (method, path) — the parameterized
# set the acceptance criteria list. POST /api/term/sessions is deliberately
# absent: driving it in-process would fork a real shell (pty); its protection
# is proven by the route guard below and the /ws/term close-1008 test.
DANGEROUS = [
    ("POST", "/api/models/qa-model/start"),
    ("POST", "/api/models/qa-model/stop"),
    ("PUT", "/api/models/qa-model/settings"),
    ("POST", "/api/power"),
    ("POST", "/api/vpn/action"),
    ("POST", "/api/term/sessions/99999/kill"),
    ("POST", "/api/term/sessions/99999/restart"),
    ("PUT", "/api/settings"),
    ("PUT", "/api/stats/prices"),
    ("POST", "/api/stats/reset"),
    ("POST", "/api/comfy/action"),
    ("POST", "/api/comfy/device"),
    ("POST", "/api/comfy/stages/reset"),
    # the account administration itself
    ("POST", "/api/auth/logout"),
    ("POST", "/api/auth/tokens"),
    ("POST", "/api/auth/tokens/deadbeef/reveal"),
    ("POST", "/api/auth/tokens/deadbeef/pair-url"),
    ("DELETE", "/api/auth/tokens/deadbeef"),
]

# Valid bodies for the with-cookie pass (pydantic resolves before handlers):
# the routes without a body model ignore theirs.
BODY_FOR = {
    ("POST", "/api/power"): {"action": "reboot"},
    ("POST", "/api/vpn/action"): {"up": False},
    ("POST", "/api/comfy/action"): {"action": "bogus"},
    ("POST", "/api/comfy/device"): {"devices": [0]},
    ("POST", "/api/auth/tokens"): {"name": "qa-device"},
}


class AuthCase(unittest.TestCase):
    """A clean authorization state per test: no store, no encryption key,
    empty in-memory pair and provision codes and failure counters, admin
    token unset unless the test sets it."""

    def setUp(self):
        self.store = auth.auth_path()
        self.key = auth.auth_key_path()
        for path in (self.store, self.key,
                     self.store.with_name(self.store.name + ".tmp"),
                     self.key.with_name(self.key.name + ".tmp")):
            if path.exists():
                path.unlink()
        auth._PAIR_CODES.clear()
        auth._PROVISION_CODES.clear()
        auth._FAILURES.clear()

    def tearDown(self):
        for path in (self.store, self.key):
            if path.exists():
                path.unlink()

    # -- state helpers ------------------------------------------------------

    def use_admin(self, token: str = ADMIN) -> None:
        """Enable authorization through the emergency admin token (no store
        file involved). auth.py reads config.AUTH_ADMIN_TOKEN at call time."""
        patcher = mock.patch.object(config, "AUTH_ADMIN_TOKEN", token)
        patcher.start()
        self.addCleanup(patcher.stop)

    # -- ASGI helpers -------------------------------------------------------

    def request(self, method: str, path: str, *, cookie: str | None = None,
                payload=None, peer=DEFAULT_PEER, raw_body=None,
                ctype: str | None = "application/json"):
        headers = {}
        if ctype:
            headers["content-type"] = ctype
        if cookie:
            headers["cookie"] = f"{auth.COOKIE_NAME}={cookie}"
        scope = http_scope(path, method, peer=peer, headers=headers)
        if method == "GET":
            return http_asgi(app_module.app, scope)
        body = (raw_body if raw_body is not None
                else json.dumps(payload if payload is not None else {}).encode())
        return http_asgi(app_module.app, scope,
                         [{"type": "http.request", "body": body,
                           "more_body": False}])

    def get(self, path, **kw):
        return self.request("GET", path, **kw)

    def post(self, path, **kw):
        return self.request("POST", path, **kw)

    def put(self, path, **kw):
        return self.request("PUT", path, **kw)

    def delete(self, path, **kw):
        return self.request("DELETE", path, **kw)

    def login(self, token: str, peer=DEFAULT_PEER):
        return self.post("/api/auth/login", payload={"token": token}, peer=peer)

    @staticmethod
    def cookie_of(headers: dict) -> str:
        """The session cookie value from a set-cookie header."""
        raw = headers.get("set-cookie", "")
        self_note = raw.split(";", 1)[0]
        return self_note.split("=", 1)[1]

    def create_device(self, name: str = "phone"):
        """(account_id, secret) through the HTTP API with an admin session —
        the way a real deployment creates the first device."""
        self.use_admin()
        status, _headers, _body = self.login(ADMIN)
        self.assertEqual(status, 200)
        cookie = self.cookie_of(_headers)
        status, _h, body = self.post("/api/auth/tokens", cookie=cookie,
                                     payload={"name": name})
        self.assertEqual(status, 200, body)
        payload = json.loads(body)
        return payload["token"]["id"], payload["secret"], cookie


# ------------------------------------------------- backward compatibility
class DisabledTests(AuthCase):
    """No admin token, no auth.json: authorization is DISABLED and the app
    behaves exactly as before — every existing test relies on this."""

    def test_status_reports_disabled(self):
        status, _headers, body = self.get("/api/auth/status")
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body),
                         {"enabled": False, "authed": False, "name": None})

    def test_mutations_pass_without_a_session(self):
        # the documented fake-mode outcomes: the middleware lets everything
        # through untouched (a 401 here would be the regression)
        status, _h, body = self.post("/api/comfy/action",
                                     payload={"action": "bogus"})
        self.assertEqual(status, 400, body)
        status, _h, body = self.post("/api/power", payload={"action": "reboot"})
        self.assertEqual(status, 403, body)  # POWER_ENABLED=0 in the QA env
        status, _h, body = self.post("/api/stats/reset")
        self.assertEqual(status, 200, body)

    def test_auth_routes_answer_404_when_disabled(self):
        for method, path in (("POST", "/api/auth/login"),
                             ("POST", "/api/auth/pair"),
                             ("POST", "/api/auth/provision"),
                             ("POST", "/api/auth/logout"),
                             ("GET", "/api/auth/tokens"),
                             ("POST", "/api/auth/tokens"),
                             ("POST", "/api/auth/tokens/x/reveal"),
                             ("POST", "/api/auth/tokens/x/pair-url"),
                             ("DELETE", "/api/auth/tokens/x")):
            with self.subTest(method=method, path=path):
                status, _headers, body = self.request(
                    method, path,
                    payload={"token": "x"} if method != "GET" else None)
                self.assertEqual(status, 404, body)
                self.assertEqual(json.loads(body),
                                 {"ok": False,
                                  "error": "authorization is disabled"})

    def test_middleware_passes_through_when_disabled(self):
        seen = []

        async def sentinel(scope, receive, send):
            seen.append(scope)

        wrapped = middleware.RequireAuth(sentinel)
        call_asgi(wrapped, http_scope("/api/power", "POST"))
        self.assertEqual(len(seen), 1, "disabled: the request must pass")
        self.use_admin()
        call_asgi(wrapped, http_scope("/api/power", "POST"))
        self.assertEqual(len(seen), 1, "enabled: the sentinel must not see it")


# ------------------------------------------------- admin token bootstrap
class AdminTokenTests(AuthCase):
    """The emergency admin token works without any store file: the cookie
    carries the token itself (stateless check, survives restarts)."""

    def test_admin_login_sets_the_session_cookie(self):
        self.use_admin()
        self.assertFalse(self.store.exists())  # enabled without a store
        self.assertTrue(auth.enabled())
        status, headers, body = self.login(ADMIN)
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body), {"ok": True, "name": "admin"})
        cookie = headers.get("set-cookie", "")
        self.assertIn(f"{auth.COOKIE_NAME}={ADMIN}", cookie)
        self.assertIn("HttpOnly", cookie)
        self.assertIn("SameSite=strict", cookie)
        self.assertIn("Path=/", cookie)
        self.assertIn("Max-Age=2592000", cookie)  # 30 days default
        self.assertNotRegex(cookie, r"(?i)\bsecure\b")  # http: no Secure

    def test_wrong_token_is_401(self):
        self.use_admin()
        status, _headers, body = self.login("wrong-token")
        self.assertEqual(status, 401)
        self.assertEqual(json.loads(body), {"ok": False,
                                            "error": "invalid token"})

    def test_session_days_sets_the_max_age(self):
        self.use_admin()
        with mock.patch.object(config, "AUTH_SESSION_DAYS", 7):
            status, headers, _body = self.login(ADMIN)
        self.assertEqual(status, 200)
        self.assertIn("Max-Age=604800", headers.get("set-cookie", ""))

    def test_status_reflects_the_session(self):
        self.use_admin()
        status, _h, body = self.get("/api/auth/status")
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body),
                         {"enabled": True, "authed": False, "name": None})
        status, _h, body = self.get("/api/auth/status", cookie=ADMIN)
        self.assertEqual(json.loads(body),
                         {"enabled": True, "authed": True, "name": "admin"})

    def test_corrupt_store_fails_closed_but_admin_still_works(self):
        self.store.write_text("not json{{{", encoding="utf-8")
        self.use_admin()
        self.assertTrue(auth.enabled())  # the file exists: enabled
        self.assertEqual(auth.list_accounts(), [])  # no account is trusted
        status, headers, _body = self.login(ADMIN)
        self.assertEqual(status, 200)
        status, _h, body = self.post("/api/comfy/action",
                                     cookie=self.cookie_of(headers),
                                     payload={"action": "bogus"})
        self.assertEqual(status, 400, body)  # the admin session works


# ------------------------------------------------- dangerous route matrix
class DangerousRouteTests(AuthCase):
    """The plan section 1 groups: 401 without a cookie, working with it."""

    def test_every_dangerous_route_401_without_a_cookie(self):
        self.use_admin()
        for method, path in DANGEROUS:
            with self.subTest(method=method, path=path):
                status, _headers, body = self.request(
                    method, path, payload=BODY_FOR.get((method, path)))
                self.assertEqual(status, 401, body)
                self.assertEqual(json.loads(body),
                                 {"ok": False,
                                  "error": "authentication required"})

    def test_every_dangerous_route_works_with_the_cookie(self):
        self.use_admin()
        _s, headers, _b = self.login(ADMIN)
        cookie = self.cookie_of(headers)
        for method, path in DANGEROUS:
            with self.subTest(method=method, path=path):
                status, _headers, body = self.request(
                    method, path, cookie=cookie,
                    payload=BODY_FOR.get((method, path)))
                # the middleware passed: the handler answered with its own
                # logic (400/403/404/502 in fake mode), never 401
                self.assertNotEqual(status, 401, body)

    def test_documented_fake_mode_outcomes(self):
        # the exact codes the isolated-instance self-check asserts too
        self.use_admin()
        _s, headers, _b = self.login(ADMIN)
        cookie = self.cookie_of(headers)
        status, _h, _b = self.post("/api/comfy/action", cookie=cookie,
                                   payload={"action": "bogus"})
        self.assertEqual(status, 400)
        status, _h, _b = self.post("/api/power", cookie=cookie,
                                   payload={"action": "reboot"})
        self.assertEqual(status, 403)
        status, _h, _b = self.post("/api/term/sessions/99999/kill",
                                   cookie=cookie)
        self.assertEqual(status, 404)
        status, _h, body = self.post("/api/stats/reset", cookie=cookie)
        self.assertEqual(status, 200, body)
        status, _h, body = self.put("/api/settings", cookie=cookie,
                                    payload={})
        self.assertEqual(status, 200, body)  # empty values: a no-op

    def test_ws_term_closes_1008_before_accept(self):
        self.use_admin()
        messages = call_asgi(app_module.app, ws_scope("/ws/term"))
        self.assertEqual(messages[0], {"type": "websocket.close",
                                       "code": 1008})

    def test_open_reads_stay_open(self):
        # reading is open within the LAN even with authorization on
        # (plan decision 1); /api/events (SSE) and the static UI are covered
        # by the isolated-instance self-check and the smoke suite
        self.use_admin()
        for path in ("/api/state", "/api/models", "/api/stats",
                     "/api/settings", "/api/kiosk/state", "/api/auth/status",
                     "/api/term/sessions"):
            with self.subTest(path=path):
                status, _headers, _body = self.get(path)
                self.assertEqual(status, 200, path)
        messages = call_asgi(app_module.app, ws_scope("/ws/log"))
        self.assertEqual(messages[0].get("type"), "websocket.accept")


# ------------------------------------------------- pair codes (QR login)
class PairCodeTests(AuthCase):
    """One-time codes, 60 s TTL, the same cookie a login would set."""

    def test_pair_flow_end_to_end(self):
        account_id, secret, admin_cookie = self.create_device("phone")
        # the pair_url of the creation response carries the code in the
        # fragment; exchange it without any cookie
        status, _h, body = self.post("/api/auth/tokens",
                                     cookie=admin_cookie,
                                     payload={"name": "tablet"})
        self.assertEqual(status, 200)
        created = json.loads(body)
        code = created["pair_url"].split("#pair=", 1)[1]
        status, headers, body = self.post("/api/auth/pair",
                                          payload={"code": code})
        self.assertEqual(status, 200, body)
        self.assertEqual(json.loads(body), {"ok": True, "name": "tablet"})
        # the same cookie model as a login: it carries the account secret
        # of the paired account (the tablet, not the phone)
        self.assertEqual(self.cookie_of(headers), created["secret"])
        # the device session passes the protected routes
        status, _h, body = self.post("/api/comfy/action",
                                     cookie=created["secret"],
                                     payload={"action": "bogus"})
        self.assertEqual(status, 400, body)
        # one-time: a second exchange with the same code fails
        status, _h, body = self.post("/api/auth/pair", payload={"code": code})
        self.assertEqual(status, 401, body)

    def test_expired_and_unknown_codes_are_401(self):
        self.use_admin()
        account, secret = auth.create_account("phone")
        expired = auth.issue_pair_code(account["id"], secret, ttl=-1.0)
        status, _h, body = self.post("/api/auth/pair",
                                     payload={"code": expired})
        self.assertEqual(status, 401, body)
        status, _h, body = self.post("/api/auth/pair",
                                     payload={"code": "never-issued"})
        self.assertEqual(status, 401, body)
        status, _h, _body = self.post("/api/auth/pair", payload={})
        self.assertEqual(status, 400)  # missing code: a 400, not a failure

    def test_code_never_reaches_the_logs(self):
        # acceptance: the pair code (the URL-fragment secret) stays out of
        # the server logs
        self.use_admin()
        _s, headers, _body = self.login(ADMIN)
        admin_cookie = self.cookie_of(headers)
        status, _h, body = self.post("/api/auth/tokens", cookie=admin_cookie,
                                     payload={"name": "phone"})
        self.assertEqual(status, 200)
        code = json.loads(body)["pair_url"].split("#pair=", 1)[1]
        with self.assertLogs("rig-web.app", level="INFO") as captured:
            status, _h2, _body2 = self.post("/api/auth/pair",
                                            payload={"code": code})
        self.assertEqual(status, 200)
        text = "\n".join(captured.output)
        self.assertNotIn(code, text)

    def test_revoked_account_pair_codes_die_too(self):
        self.use_admin()
        account, secret = auth.create_account("phone")
        code = auth.issue_pair_code(account["id"], secret)
        auth.revoke_account(account["id"])
        status, _h, _body = self.post("/api/auth/pair", payload={"code": code})
        self.assertEqual(status, 401)


# ------------------------------------------------- provision codes (kiosk)
class ProvisionCodeTests(AuthCase):
    """Kiosk provisioning codes (requirement 2026-12-26): minted together
    with the pair code at account creation, TTL 10 min, one-time exchange
    for the account secret — the QR the kiosk app scans never carries the
    secret itself."""

    def test_code_minted_at_creation_with_the_ten_minute_ttl(self):
        self.use_admin()
        _s, headers, _b = self.login(ADMIN)
        admin_cookie = self.cookie_of(headers)
        status, _h, body = self.post("/api/auth/tokens", cookie=admin_cookie,
                                     payload={"name": "kiosk"})
        self.assertEqual(status, 200)
        created = json.loads(body)
        code = created["provision_code"]
        self.assertIsInstance(code, str)
        self.assertTrue(code)
        # a distinct code from the pair one (both minted at creation)
        self.assertNotEqual(code, created["pair_url"].split("#pair=", 1)[1])
        entry = auth._PROVISION_CODES.get(code)
        self.assertIsNotNone(entry)  # the in-memory store carries it ...
        self.assertEqual(entry["account_id"], created["token"]["id"])
        self.assertEqual(entry["secret"], created["secret"])
        # ... with the 10-minute TTL: the user walks to the kiosk to scan,
        # so a pair code's 60 s would be too tight
        self.assertEqual(auth.PROVISION_TTL_SEC, 600.0)
        self.assertAlmostEqual(entry["expires"] - time.monotonic(), 600.0,
                               delta=5.0)
        # the store file never carries the plaintext secret nor the codes
        # (the encrypted copy of the secret lives there, not the secret)
        raw = self.store.read_text(encoding="utf-8")
        self.assertNotIn(code, raw)
        self.assertNotIn(created["secret"], raw)

    def test_provision_flow_end_to_end(self):
        self.use_admin()
        _s, headers, _b = self.login(ADMIN)
        admin_cookie = self.cookie_of(headers)
        status, _h, body = self.post("/api/auth/tokens", cookie=admin_cookie,
                                     payload={"name": "kiosk"})
        self.assertEqual(status, 200)
        created = json.loads(body)
        # the exchange needs nothing but the code: no session cookie exists
        # on the kiosk side (the route is a named exemption)
        status, _h, body = self.post("/api/auth/provision",
                                     payload={"code": created["provision_code"]})
        self.assertEqual(status, 200, body)
        # the answer carries the account secret exactly once — the same
        # value the creation answer carried (the store keeps only its hash)
        # — plus the relay token field (plan D7, 2026-12-27): ALWAYS
        # present, null while the relay is off (the QA env carries no
        # RIG_WEB_RELAY_* values)
        self.assertEqual(json.loads(body),
                         {"secret": created["secret"], "name": "kiosk",
                          "relay_token": None})
        # one-time: a second exchange with the same code fails
        status, _h, body = self.post("/api/auth/provision",
                                     payload={"code": created["provision_code"]})
        self.assertEqual(status, 404, body)
        self.assertEqual(json.loads(body),
                         {"ok": False,
                          "error": "invalid or expired provision code"})

    def test_expired_and_unknown_codes_are_404(self):
        self.use_admin()
        account, secret = auth.create_account("kiosk")
        expired = auth.issue_provision_code(account["id"], secret, ttl=-1.0)
        status, _h, body = self.post("/api/auth/provision",
                                     payload={"code": expired})
        self.assertEqual(status, 404, body)
        status, _h, body = self.post("/api/auth/provision",
                                     payload={"code": "never-issued"})
        self.assertEqual(status, 404, body)
        status, _h, _body = self.post("/api/auth/provision", payload={})
        self.assertEqual(status, 400)  # missing code: a 400, not a failure

    def test_code_never_reaches_the_logs(self):
        # acceptance: the provision code stays out of the server logs at
        # BOTH ends — the create audit line and the exchange audit line
        self.use_admin()
        _s, headers, _body = self.login(ADMIN)
        admin_cookie = self.cookie_of(headers)
        with self.assertLogs("rig-web.app", level="INFO") as captured:
            status, _h, body = self.post("/api/auth/tokens",
                                         cookie=admin_cookie,
                                         payload={"name": "kiosk"})
            self.assertEqual(status, 200)
            created = json.loads(body)
            status, _h2, _body2 = self.post(
                "/api/auth/provision",
                payload={"code": created["provision_code"]})
            self.assertEqual(status, 200)
        text = "\n".join(captured.output)
        self.assertNotIn(created["provision_code"], text)
        self.assertNotIn(created["secret"], text)

    def test_revoked_account_provision_codes_die_too(self):
        self.use_admin()
        account, secret = auth.create_account("kiosk")
        code = auth.issue_provision_code(account["id"], secret)
        auth.revoke_account(account["id"])
        status, _h, _body = self.post("/api/auth/provision",
                                      payload={"code": code})
        self.assertEqual(status, 404)

    def test_code_stays_out_of_every_other_response(self):
        # the creation answer is the ONE place the code may appear; the
        # exchange answer carries the secret instead, and no other response
        # (the device list, the pair exchange, a login) repeats either
        self.use_admin()
        _s, headers, _b = self.login(ADMIN)
        admin_cookie = self.cookie_of(headers)
        status, _h, body = self.post("/api/auth/tokens", cookie=admin_cookie,
                                     payload={"name": "kiosk"})
        self.assertEqual(status, 200)
        created = json.loads(body)
        code = created["provision_code"]
        self.assertIn(code, body.decode())  # the create answer: yes ...
        status, _h, body = self.get("/api/auth/tokens", cookie=admin_cookie)
        self.assertEqual(status, 200)
        self.assertNotIn(code, body.decode())  # the device list: no
        status, _h, body = self.post("/api/auth/provision",
                                     payload={"code": code})
        self.assertEqual(status, 200)
        self.assertNotIn(code, body.decode())  # the exchange answer: no ...
        self.assertIn(created["secret"], body.decode())  # ... the secret: yes
        pair_code = created["pair_url"].split("#pair=", 1)[1]
        status, _h, body = self.post("/api/auth/pair",
                                     payload={"code": pair_code})
        self.assertEqual(status, 200)
        self.assertNotIn(code, body.decode())  # the pair exchange: no
        self.assertNotIn(pair_code, body.decode())


# ------------------------------------------------- device administration
class DeviceAdminTests(AuthCase):
    """The token list, instant revocation and the store shape."""

    def test_list_has_no_secrets(self):
        _id, secret, admin_cookie = self.create_device("phone")
        status, _h, body = self.get("/api/auth/tokens", cookie=admin_cookie)
        self.assertEqual(status, 200)
        tokens = json.loads(body)["tokens"]
        self.assertEqual(len(tokens), 1)
        self.assertEqual(set(tokens[0]),
                         {"id", "name", "created_at", "last_used_at"})
        self.assertNotIn(secret, body.decode())
        self.assertNotIn(ADMIN, body.decode())

    def test_revoke_kills_the_cookie_immediately(self):
        account_id, secret, admin_cookie = self.create_device("phone")
        status, headers, _body = self.post("/api/auth/login",
                                           payload={"token": secret})
        self.assertEqual(status, 200)
        device_cookie = self.cookie_of(headers)
        status, _h, _body = self.post("/api/comfy/action", cookie=device_cookie,
                                      payload={"action": "bogus"})
        self.assertEqual(status, 400)  # works ...
        status, _h, body = self.delete(f"/api/auth/tokens/{account_id}",
                                       cookie=admin_cookie)
        self.assertEqual(status, 200, body)
        status, _h, body = self.post("/api/comfy/action", cookie=device_cookie,
                                     payload={"action": "bogus"})
        self.assertEqual(status, 401, body)  # ... dead after the revoke

    def test_self_revoke_is_refused(self):
        account_id, secret, _admin_cookie = self.create_device("phone")
        status, headers, _body = self.post("/api/auth/login",
                                           payload={"token": secret})
        self.assertEqual(status, 200)
        status, _h, body = self.delete(f"/api/auth/tokens/{account_id}",
                                       cookie=self.cookie_of(headers))
        self.assertEqual(status, 409)
        self.assertIn("cannot revoke", json.loads(body)["error"])

    def test_duplicate_cookie_uses_the_same_first_match_parser(self):
        # A5/N109: RequireAuth and the handler must parse duplicate cookies
        # identically (first match, raw latin-1). Cookie A belongs to the
        # caller: status reports A and self-revoke of A is refused.
        id_a, secret_a, _admin_cookie = self.create_device("phone-a")
        _id_b, secret_b, _ = self.create_device("phone-b")
        cookie_header = (f"{auth.COOKIE_NAME}={secret_a}; "
                         f"{auth.COOKIE_NAME}={secret_b}")
        scope = http_scope("/api/auth/status", "GET",
                           headers={"cookie": cookie_header})
        status, _headers, body = http_asgi(app_module.app, scope)
        self.assertEqual(status, 200)
        payload = json.loads(body)
        self.assertTrue(payload["authed"])
        self.assertEqual(payload["name"], "phone-a")

        scope = http_scope(f"/api/auth/tokens/{id_a}", "DELETE",
                           headers={"cookie": cookie_header})
        status, _headers, body = http_asgi(app_module.app, scope)
        self.assertEqual(status, 409, body)
        self.assertIn("cannot revoke", json.loads(body)["error"])

    def test_unknown_revoke_is_404(self):
        self.use_admin()
        _s, headers, _b = self.login(ADMIN)
        status, _h, body = self.delete("/api/auth/tokens/deadbeef",
                                       cookie=self.cookie_of(headers))
        self.assertEqual(status, 404)
        self.assertIn("not found", json.loads(body)["error"])

    def test_logout_clears_the_cookie(self):
        self.use_admin()
        _s, headers, _b = self.login(ADMIN)
        cookie = self.cookie_of(headers)
        status, headers, _body = self.post("/api/auth/logout", cookie=cookie)
        self.assertEqual(status, 200)
        cleared = headers.get("set-cookie", "")
        self.assertIn(f"{auth.COOKIE_NAME}=", cleared)
        self.assertIn("Max-Age=0", cleared)
        # and without a session logout itself needs one (not exempt)
        status, _h, body = self.post("/api/auth/logout")
        self.assertEqual(status, 401, body)

    def test_store_is_0600_and_never_carries_plaintext(self):
        self.use_admin()
        account, secret = auth.create_account("phone")
        mode = stat.S_IMODE(self.store.stat().st_mode)
        self.assertEqual(mode, 0o600)
        raw = self.store.read_text(encoding="utf-8")
        self.assertNotIn(secret, raw)  # never the plaintext
        data = json.loads(raw)
        stored = data["accounts"][account["id"]]
        self.assertEqual(stored["secret_sha256"], auth.secret_sha256(secret))
        self.assertNotIn("secret", stored)
        self.assertTrue(stored["secret_enc"])  # the encrypted copy is there
        self.assertEqual(stored["name"], "phone")

    def test_create_requires_a_name(self):
        self.use_admin()
        _s, headers, _b = self.login(ADMIN)
        cookie = self.cookie_of(headers)
        for bad in ({}, {"name": ""}, {"name": "   "}, {"name": 42},
                    {"name": "x" * 65}):
            with self.subTest(bad=bad):
                status, _h, body = self.post("/api/auth/tokens", cookie=cookie,
                                             payload=bad)
                self.assertEqual(status, 400, body)


# ------------------------------------------------- secret recovery (reveal)
class SecretRevealTests(AuthCase):
    """The show-secret flow (user decision 2026-12-26): encrypted storage
    instead of rotation — reveal recovers the SAME secret and mints a fresh
    one-time provision code; legacy accounts answer 409, a lost/corrupt key
    answers a clean 500, and the plaintext never touches the store."""

    def reveal(self, token_id: str, cookie: str):
        return self.post(f"/api/auth/tokens/{token_id}/reveal", cookie=cookie)

    def test_reveal_returns_the_same_secret_and_a_fresh_code(self):
        account_id, secret, admin_cookie = self.create_device("phone")
        status, _h, body = self.reveal(account_id, admin_cookie)
        self.assertEqual(status, 200, body)
        payload = json.loads(body)
        self.assertEqual(payload["secret"], secret)  # the SAME secret ...
        self.assertEqual(payload["name"], "phone")
        code = payload["provision_code"]
        self.assertIsInstance(code, str)
        self.assertTrue(code)
        # ... with a fresh one-time provision code on the 10-minute TTL ...
        entry = auth._PROVISION_CODES.get(code)
        self.assertIsNotNone(entry)
        self.assertEqual(entry["account_id"], account_id)
        self.assertAlmostEqual(entry["expires"] - time.monotonic(),
                               auth.PROVISION_TTL_SEC, delta=5.0)
        # ... and that code exchanges for the same secret exactly once
        # (the answer carries the relay token field like every provision
        # exchange — null while the relay is off, plan D7)
        status, _h, body = self.post("/api/auth/provision",
                                     payload={"code": code})
        self.assertEqual(status, 200, body)
        self.assertEqual(json.loads(body),
                         {"secret": secret, "name": "phone",
                          "relay_token": None})
        status, _h, body = self.post("/api/auth/provision",
                                     payload={"code": code})
        self.assertEqual(status, 404, body)  # one-time: consumed

    def test_reveal_twice_gives_the_same_secret_and_distinct_codes(self):
        account_id, _secret, admin_cookie = self.create_device("phone")
        status, _h, body = self.reveal(account_id, admin_cookie)
        self.assertEqual(status, 200, body)
        first = json.loads(body)
        status, _h, body = self.reveal(account_id, admin_cookie)
        self.assertEqual(status, 200, body)
        second = json.loads(body)
        # the live secret repeats on every open; the QR code never does
        self.assertEqual(first["secret"], second["secret"])
        self.assertNotEqual(first["provision_code"],
                            second["provision_code"])

    def test_key_file_is_0600_generated_once_and_never_leaves(self):
        self.use_admin()
        auth.create_account("one")
        key = auth.auth_key_path().read_bytes()
        self.assertEqual(len(key), auth.KEY_BYTES)
        self.assertEqual(stat.S_IMODE(self.key.stat().st_mode), 0o600)
        auth.create_account("two")
        # generated ONCE: a second create must not rotate or rewrite it
        self.assertEqual(auth.auth_key_path().read_bytes(), key)
        _s, headers, _b = self.login(ADMIN)
        cookie = self.cookie_of(headers)
        status, _h, body = self.post("/api/auth/tokens", cookie=cookie,
                                     payload={"name": "phone"})
        self.assertEqual(status, 200)
        account_id = json.loads(body)["token"]["id"]
        status, _h, body = self.reveal(account_id, cookie)
        self.assertEqual(status, 200)
        # the key never reaches any answer, in any encoding
        list_body = self.get("/api/auth/tokens", cookie=cookie)[2].decode()
        for text in (body.decode(), list_body):
            self.assertNotIn(base64.b64encode(key).decode("ascii"), text)
            self.assertNotIn(base64.urlsafe_b64encode(key).decode("ascii"),
                             text)
            self.assertNotIn(key.hex(), text)

    def test_store_never_carries_the_plaintext_secret(self):
        account_id, secret, admin_cookie = self.create_device("phone")
        self.reveal(account_id, admin_cookie)  # the answer carries it ...
        raw = self.store.read_text(encoding="utf-8")
        self.assertNotIn(secret, raw)          # ... the store never does
        data = json.loads(raw)
        self.assertNotIn("secret", data["accounts"][account_id])
        self.assertTrue(data["accounts"][account_id]["secret_enc"])

    def test_wrong_key_is_a_clean_error_without_a_leak(self):
        account_id, secret, admin_cookie = self.create_device("phone")
        self.key.write_bytes(b"k" * auth.KEY_BYTES)  # a key that fits nothing
        status, _h, body = self.reveal(account_id, admin_cookie)
        self.assertEqual(status, 500, body)
        self.assertEqual(json.loads(body),
                         {"ok": False,
                          "error": "secret could not be decrypted"})
        self.assertNotIn(secret, body.decode())
        # login keeps working through the hash — reveal is the only victim
        status, _h, body = self.post("/api/auth/login",
                                     payload={"token": secret})
        self.assertEqual(status, 200, body)

    def test_lost_key_file_is_a_clean_error(self):
        account_id, secret, admin_cookie = self.create_device("phone")
        self.key.unlink()
        status, _h, body = self.reveal(account_id, admin_cookie)
        self.assertEqual(status, 500, body)
        self.assertEqual(json.loads(body),
                         {"ok": False,
                          "error": "secret could not be decrypted"})
        self.assertNotIn(secret, body.decode())

    def test_tampered_blob_fails_the_integrity_check(self):
        account_id, secret, admin_cookie = self.create_device("phone")
        data = json.loads(self.store.read_text(encoding="utf-8"))
        blob = data["accounts"][account_id]["secret_enc"]
        raw = bytearray(base64.b64decode(blob))
        raw[-1] ^= 0xFF  # flip the last ciphertext/tag byte
        data["accounts"][account_id]["secret_enc"] = \
            base64.b64encode(bytes(raw)).decode("ascii")
        self.store.write_text(json.dumps(data), encoding="utf-8")
        status, _h, body = self.reveal(account_id, admin_cookie)
        self.assertEqual(status, 500, body)
        self.assertNotIn(secret, body.decode())

    def test_swapped_blob_fails_the_hash_check(self):
        # same key, both blobs valid GCM: moving B's encrypted copy into A
        # decrypts to B's secret — A's stored sha256 must catch the swap,
        # so a wrong secret is never returned
        self.use_admin()
        account_a, secret_a = auth.create_account("a")
        account_b, secret_b = auth.create_account("b")
        data = json.loads(self.store.read_text(encoding="utf-8"))
        data["accounts"][account_a["id"]]["secret_enc"] = \
            data["accounts"][account_b["id"]]["secret_enc"]
        self.store.write_text(json.dumps(data), encoding="utf-8")
        _s, headers, _b = self.login(ADMIN)
        cookie = self.cookie_of(headers)
        status, _h, body = self.reveal(account_a["id"], cookie)
        self.assertEqual(status, 500, body)
        self.assertNotIn(secret_a, body.decode())
        self.assertNotIn(secret_b, body.decode())

    def test_legacy_account_answers_409_and_still_logs_in(self):
        # a store entry from before encrypted storage: hash only, no secret_enc
        self.use_admin()
        account, secret = auth.create_account("old")
        data = json.loads(self.store.read_text(encoding="utf-8"))
        del data["accounts"][account["id"]]["secret_enc"]
        self.store.write_text(json.dumps(data), encoding="utf-8")
        _s, headers, _b = self.login(ADMIN)
        cookie = self.cookie_of(headers)
        status, _h, body = self.reveal(account["id"], cookie)
        self.assertEqual(status, 409, body)
        payload = json.loads(body)
        self.assertFalse(payload["ok"])
        self.assertIn("not recoverable", payload["error"])
        self.assertNotIn(secret, body.decode())
        # the legacy account still logs in through its hash
        status, _h, body = self.post("/api/auth/login",
                                     payload={"token": secret})
        self.assertEqual(status, 200, body)

    def test_unknown_id_is_404(self):
        self.use_admin()
        _s, headers, _b = self.login(ADMIN)
        status, _h, body = self.reveal("deadbeef", self.cookie_of(headers))
        self.assertEqual(status, 404)
        self.assertIn("not found", json.loads(body)["error"])

    def test_revoked_account_is_404_and_takes_its_secret_enc(self):
        account_id, _secret, admin_cookie = self.create_device("phone")
        blob = json.loads(self.store.read_text(encoding="utf-8")) \
            ["accounts"][account_id]["secret_enc"]
        status, _h, body = self.delete(f"/api/auth/tokens/{account_id}",
                                       cookie=admin_cookie)
        self.assertEqual(status, 200, body)
        raw = self.store.read_text(encoding="utf-8")
        self.assertNotIn(account_id, raw)  # the whole entry is gone ...
        self.assertNotIn(blob, raw)        # ... including the encrypted copy
        status, _h, body = self.reveal(account_id, admin_cookie)
        self.assertEqual(status, 404)

    def test_reveal_requires_a_session(self):
        self.use_admin()
        status, _h, body = self.post("/api/auth/tokens/whatever/reveal")
        self.assertEqual(status, 401)
        self.assertEqual(json.loads(body),
                         {"ok": False, "error": "authentication required"})


# --------------------------------------------- browser pair URL (reveal dialog)
class TokenPairUrlTests(AuthCase):
    """The «URL для браузера» row of the reveal dialog (user request
    2026-12-26): the endpoint recovers the stored secret through the same
    path reveal uses and mints a FRESH one-time pair URL — a browser that
    opens it signs in as the device through the ordinary pair flow."""

    def pair_url(self, token_id: str, cookie: str):
        return self.post(f"/api/auth/tokens/{token_id}/pair-url", cookie=cookie)

    def test_pair_url_logs_a_browser_in_and_is_one_time(self):
        account_id, secret, admin_cookie = self.create_device("phone")
        status, _h, body = self.pair_url(account_id, admin_cookie)
        self.assertEqual(status, 200, body)
        payload = json.loads(body)
        self.assertTrue(payload["ok"])
        pair_url = payload["pair_url"]
        self.assertIn("#pair=", pair_url)
        code = pair_url.split("#pair=", 1)[1]
        self.assertTrue(code)
        # a fresh one-time pair entry on the 60 s TTL ...
        entry = auth._PAIR_CODES.get(code)
        self.assertIsNotNone(entry)
        self.assertEqual(entry["account_id"], account_id)
        self.assertEqual(entry["secret"], secret)
        self.assertAlmostEqual(entry["expires"] - time.monotonic(),
                               auth.PAIR_TTL_SEC, delta=5.0)
        # ... which actually logs a browser in: the exchange sets the same
        # cookie a login would, carrying the device secret
        status, headers, body = self.post("/api/auth/pair",
                                          payload={"code": code})
        self.assertEqual(status, 200, body)
        self.assertEqual(json.loads(body), {"ok": True, "name": "phone"})
        self.assertEqual(self.cookie_of(headers), secret)
        # one-time: a second exchange with the same code fails
        status, _h, body = self.post("/api/auth/pair", payload={"code": code})
        self.assertEqual(status, 401, body)

    def test_every_press_mints_a_distinct_url(self):
        account_id, _secret, admin_cookie = self.create_device("phone")
        _s, _h, body = self.pair_url(account_id, admin_cookie)
        first = json.loads(body)["pair_url"]
        _s, _h, body = self.pair_url(account_id, admin_cookie)
        second = json.loads(body)["pair_url"]
        self.assertNotEqual(first, second)  # fresh code, fresh URL

    def test_unknown_id_is_404(self):
        self.use_admin()
        _s, headers, _b = self.login(ADMIN)
        status, _h, body = self.pair_url("deadbeef", self.cookie_of(headers))
        self.assertEqual(status, 404)
        self.assertIn("not found", json.loads(body)["error"])

    def test_revoked_account_is_404(self):
        account_id, _secret, admin_cookie = self.create_device("phone")
        status, _h, _b = self.delete(f"/api/auth/tokens/{account_id}",
                                     cookie=admin_cookie)
        self.assertEqual(status, 200)
        status, _h, _b = self.pair_url(account_id, admin_cookie)
        self.assertEqual(status, 404)

    def test_legacy_account_answers_409_like_reveal(self):
        # a store entry from before encrypted storage: hash only, no
        # secret_enc — the same checks and texts as the reveal endpoint
        self.use_admin()
        account, secret = auth.create_account("old")
        data = json.loads(self.store.read_text(encoding="utf-8"))
        del data["accounts"][account["id"]]["secret_enc"]
        self.store.write_text(json.dumps(data), encoding="utf-8")
        _s, headers, _b = self.login(ADMIN)
        status, _h, body = self.pair_url(account["id"],
                                         self.cookie_of(headers))
        self.assertEqual(status, 409, body)
        payload = json.loads(body)
        self.assertFalse(payload["ok"])
        self.assertIn("not recoverable", payload["error"])
        self.assertNotIn(secret, body.decode())

    def test_broken_store_is_a_clean_500_without_a_leak(self):
        account_id, secret, admin_cookie = self.create_device("phone")
        self.key.write_bytes(b"k" * auth.KEY_BYTES)  # a key that fits nothing
        status, _h, body = self.pair_url(account_id, admin_cookie)
        self.assertEqual(status, 500, body)
        self.assertEqual(json.loads(body),
                         {"ok": False,
                          "error": "secret could not be decrypted"})
        self.assertNotIn(secret, body.decode())

    def test_pair_url_requires_a_session(self):
        self.use_admin()
        status, _h, body = self.post("/api/auth/tokens/whatever/pair-url")
        self.assertEqual(status, 401)
        self.assertEqual(json.loads(body),
                         {"ok": False, "error": "authentication required"})

    def test_code_and_secret_never_reach_the_logs(self):
        # acceptance: the audit line carries name/id/IP only — the fresh
        # pair code and the recovered secret stay out of the server logs
        account_id, secret, admin_cookie = self.create_device("phone")
        with self.assertLogs("rig-web.app", level="INFO") as captured:
            status, _h, body = self.pair_url(account_id, admin_cookie)
            self.assertEqual(status, 200)
            pair_url = json.loads(body)["pair_url"]
        text = "\n".join(captured.output)
        self.assertNotIn(pair_url.split("#pair=", 1)[1], text)
        self.assertNotIn(secret, text)


# ------------------------------------------------- rate limiting
class RateLimitTests(AuthCase):
    """>10 failures per minute per IP: the 11th failure IS the 429, and the
    block lasts 60 s even for a correct credential."""

    IP = ("127.0.0.2", 5555)  # loopback is always allowed; a distinct IP
    # keeps the per-IP counter separate from the default test peer

    def test_login_rate_limit(self):
        self.use_admin()
        for i in range(10):
            status, _h, _b = self.login("wrong", peer=self.IP)
            self.assertEqual(status, 401, f"failure {i + 1}")
        status, _h, body = self.login("wrong", peer=self.IP)
        self.assertEqual(status, 429, body)  # the 11th failure: 429
        status, _h, body = self.login(ADMIN, peer=self.IP)
        self.assertEqual(status, 429, body)  # blocked even with the truth
        # another IP is untouched
        status, _h, _b = self.login(ADMIN)
        self.assertEqual(status, 200)

    def test_pair_rate_limit(self):
        self.use_admin()
        for _ in range(10):
            status, _h, _b = self.post("/api/auth/pair",
                                       payload={"code": "bad"}, peer=self.IP)
            self.assertEqual(status, 401)
        status, _h, body = self.post("/api/auth/pair",
                                     payload={"code": "bad"}, peer=self.IP)
        self.assertEqual(status, 429, body)

    def test_provision_rate_limit(self):
        # same protection as pair: the failures count per IP and the 11th
        # answers 429 (an unknown code answers 404 on the provision endpoint)
        self.use_admin()
        for _ in range(10):
            status, _h, _b = self.post("/api/auth/provision",
                                       payload={"code": "bad"}, peer=self.IP)
            self.assertEqual(status, 404)
        status, _h, body = self.post("/api/auth/provision",
                                     payload={"code": "bad"}, peer=self.IP)
        self.assertEqual(status, 429, body)

    def test_success_clears_the_counter(self):
        self.use_admin()
        for _ in range(5):
            self.login("wrong", peer=self.IP)
        status, _h, _b = self.login(ADMIN, peer=self.IP)
        self.assertEqual(status, 200)  # the success clears the misses ...
        for _ in range(10):
            status, _h, _b = self.login("wrong", peer=self.IP)
            self.assertEqual(status, 401)  # ... so 10 fresh misses stay 401

    def test_failure_dict_stays_bounded(self):
        # the tracker is bounded: thousands of distinct failing IPs cannot
        # grow the dict without limit; the oldest entries are evicted first,
        # the newest entry survives
        count = auth.RATE_MAX_TRACKED_IPS + 512
        ips = [f"10.{i >> 8}.{i & 0xff}.1" for i in range(count)]
        for ip in ips:
            auth.record_failure(ip)
        self.assertLessEqual(len(auth._FAILURES), auth.RATE_MAX_TRACKED_IPS)
        self.assertNotIn(ips[0], auth._FAILURES)   # the oldest was evicted
        self.assertIn(ips[-1], auth._FAILURES)     # the newest survived
        # the limiter still works after the flood: a fresh IP blocks at 11
        fresh = "10.255.255.2"
        for _ in range(11):
            auth.record_failure(fresh)
        self.assertTrue(auth.rate_limited(fresh))


# ------------------------------------------------- non-ASCII credentials
class NonAsciiCredentialTests(AuthCase):
    """The admin-token comparison runs on UTF-8 bytes: hmac.compare_digest
    rejects non-ASCII strings with a TypeError, while the client side can
    always produce them (a cookie decoded as latin-1 from raw bytes
    ≥ 0x80) and the env side may carry them too. Non-ASCII input must be a
    mismatch — an honest 401 that still counts against the rate limiter —
    never a 500; ASCII semantics are unchanged."""

    # non-ASCII on both sides of the comparison (latin-1-encodable: the
    # wire bytes survive the latin-1 round trip of the cookie header)
    NON_ASCII = "t\u00f6ken-\u00ff"
    # a non-ASCII cookie value as the harness sends it (latin-1 bytes)
    COOKIE = "s\u00e9cret-\u00ff"

    def test_unit_non_ascii_token_against_ascii_expected(self):
        # the presented side non-ASCII, the expected side ASCII: a clean
        # mismatch, no TypeError (the old code raised here)
        self.use_admin()  # ASCII expected
        self.assertFalse(auth.is_admin_token(self.NON_ASCII))

    def test_unit_non_ascii_expected_matches(self):
        with mock.patch.object(config, "AUTH_ADMIN_TOKEN", self.NON_ASCII):
            self.assertTrue(auth.is_admin_token(self.NON_ASCII))
            self.assertFalse(auth.is_admin_token("wrong-\u00ff"))

    def test_middleware_non_ascii_cookie_is_401_not_500(self):
        # a protected route with a non-ASCII cookie: the middleware must
        # answer 401 (the predicate protects the route, the response refuses)
        self.use_admin()
        for path, method in (("/api/auth/tokens", "GET"),
                             ("/api/power", "POST")):
            with self.subTest(path=path, method=method):
                self.assertTrue(middleware.auth_required(path, method))
                status, _h, body = self.request(method, path,
                                                cookie=self.COOKIE)
                self.assertEqual(status, 401, body)
                self.assertEqual(json.loads(body),
                                 {"ok": False,
                                  "error": "authentication required"})

    def test_login_non_ascii_token_is_401_and_counts(self):
        # the login path: 401, not 500, and the failure reaches
        # record_failure — a non-ASCII token cannot bypass the limiter
        self.use_admin()
        status, _h, body = self.login(self.NON_ASCII)
        self.assertEqual(status, 401, body)
        self.assertEqual(json.loads(body),
                         {"ok": False, "error": "invalid token"})
        entry = auth._FAILURES.get("127.0.0.1")
        self.assertIsNotNone(entry)
        self.assertEqual(len(entry["hits"]), 1)

    def test_status_non_ascii_cookie_is_not_authed(self):
        # the status endpoint answers authed:false instead of a 500
        self.use_admin()
        status, _h, body = self.get("/api/auth/status", cookie=self.COOKIE)
        self.assertEqual(status, 200, body)
        data = json.loads(body)
        self.assertTrue(data["enabled"])
        self.assertFalse(data["authed"])
        self.assertIsNone(data["name"])

    def test_non_ascii_env_token_both_directions(self):
        # the env direction: a non-ASCII admin token must not crash the
        # logins — a matching one succeeds (cookie issued), a wrong one is
        # refused, and the middleware authenticates a matching cookie.
        # The issued value itself rides the stdlib cookie serializer (it
        # escapes non-ASCII values there); the issuance is what is pinned.
        self.use_admin(self.NON_ASCII)
        status, headers, body = self.login(self.NON_ASCII)
        self.assertEqual(status, 200, body)
        self.assertIn("set-cookie", headers)
        status, _h, body = self.login("wrong-\u00ff")
        self.assertEqual(status, 401, body)
        status, _h, body = self.get("/api/auth/tokens", cookie=self.NON_ASCII)
        self.assertEqual(status, 200, body)
        status, _h, body = self.get("/api/auth/status", cookie=self.COOKIE)
        self.assertEqual(status, 200, body)
        self.assertFalse(json.loads(body)["authed"])


# ------------------------------------------------- exempt list + guard
class ExemptAndGuardTests(AuthCase):
    """The named exemptions are a frozen, commented set; the route guard
    walks app.routes so a new mutation route can never slip through."""

    def test_exempt_list_is_pinned(self):
        self.assertEqual(
            middleware.AUTH_EXEMPT_PATHS,
            frozenset({"/api/auth/login",     # the credential IS the body
                       "/api/auth/pair",      # the pair code IS the credential
                       "/api/auth/provision",  # the provision code IS the credential
                       "/ws/log"}))           # read-only engine log stream
        self.assertEqual(middleware.AUTH_PROTECTED_GET_PREFIXES,
                         ("/api/auth/tokens",))

    def test_auth_required_predicate(self):
        f = middleware.auth_required
        self.assertTrue(f("/api/power", "POST"))
        self.assertTrue(f("/api/settings", "PUT"))
        self.assertTrue(f("/api/auth/tokens", "GET"))    # protected prefix
        self.assertTrue(f("/ws/term"))                    # WS: deny by default
        self.assertFalse(f("/api/auth/login", "POST"))
        self.assertFalse(f("/api/auth/pair", "POST"))
        self.assertFalse(f("/api/auth/provision", "POST"))
        self.assertFalse(f("/ws/log"))
        self.assertFalse(f("/api/state", "GET"))
        self.assertFalse(f("/api/state", "HEAD"))
        self.assertTrue(f("/api/auth/tokens", "HEAD"))     # protected prefix
        self.assertFalse(f("/api/state", "OPTIONS"))
        self.assertTrue(f("/api/auth/tokens", "OPTIONS"))  # protected prefix

    def test_head_under_protected_prefix_401_without_a_session(self):
        # HEAD counts as GET under the protected prefix: a HEAD-only probe
        # must not become a status oracle for the device list
        self.use_admin()
        status, _h, body = self.request("HEAD", "/api/auth/tokens")
        self.assertEqual(status, 401, body)
        self.assertEqual(json.loads(body),
                         {"ok": False, "error": "authentication required"})

    def test_options_under_protected_prefix_401_without_a_session(self):
        # OPTIONS joins the safe branch the docstring promised: without a
        # session it answers 401 instead of the router's 405
        self.use_admin()
        status, _h, body = self.request("OPTIONS", "/api/auth/tokens")
        self.assertEqual(status, 401, body)
        self.assertEqual(json.loads(body),
                         {"ok": False, "error": "authentication required"})

    def test_route_guard_covers_every_mutation_route(self):
        # walk the real route table: every mutation route and every WebSocket
        # route must be middleware-protected or in the named exempt list —
        # a new dangerous route can never pass unnoticed (plan section 7)
        protected: list[tuple[str, str]] = []
        exempt: list[tuple[str, str]] = []
        for route in app_module.api.routes:
            if isinstance(route, APIWebSocketRoute):
                entry = ("WS", route.path)
                self.assertTrue(
                    middleware.auth_required(route.path)
                    or route.path in middleware.AUTH_EXEMPT_PATHS,
                    f"unprotected WebSocket route: {route.path}")
            elif isinstance(route, APIRoute):
                mutated = False
                for method in sorted(route.methods or ()):
                    if method not in ("POST", "PUT", "PATCH", "DELETE"):
                        continue
                    mutated = True
                    entry = (method, route.path)
                    ok = (True
                          if route.path in middleware.AUTH_EXEMPT_PATHS
                          else middleware.auth_required(route.path, method))
                    self.assertTrue(
                        ok, f"mutation route escaped the middleware: "
                            f"{method} {route.path}")
                if not mutated:
                    continue  # a read-only route: open by design
            else:
                continue  # Mount (static files) and friends
            (exempt if route.path in middleware.AUTH_EXEMPT_PATHS
             else protected).append(entry)
        # the guard sees a substantial table, including the known dangerous
        # ones (a renamed route must show up here, not vanish)
        self.assertGreaterEqual(len(protected), 15)
        self.assertIn(("POST", "/api/power"), protected)
        self.assertIn(("PUT", "/api/settings"), protected)
        self.assertIn(("POST", "/api/stats/reset"), protected)
        self.assertIn(("DELETE", "/api/auth/tokens/{token_id}"), protected)
        # the reveal and the browser pair-url mutations are protected too:
        # the exempt list stays frozen
        self.assertIn(("POST", "/api/auth/tokens/{token_id}/reveal"),
                      protected)
        self.assertIn(("POST", "/api/auth/tokens/{token_id}/pair-url"),
                      protected)
        self.assertIn(("WS", "/ws/term"), protected)
        # the exempt entries are exactly the frozen ones, and each one
        # maps to a real route — nothing stale, nothing extra
        self.assertEqual(set(exempt), {
            ("POST", "/api/auth/login"),
            ("POST", "/api/auth/pair"),
            ("POST", "/api/auth/provision"),
            ("WS", "/ws/log")})


# ------------------------------------------------- settings section wiring
class SettingsIntegrationTests(AuthCase):
    """The four new config variables are deployment-level spec entries:
    locked (PUT answers 400 with the reason), static, and the admin token
    value is masked — the settings section is open within the LAN, so the
    credential must never render there (plan 2026-12-25 secrets rule)."""

    NEW_KEYS = ("RIG_WEB_AUTH_ADMIN_TOKEN", "RIG_WEB_AUTH_SESSION_DAYS",
                "RIG_WEB_TLS_CERT", "RIG_WEB_TLS_KEY")

    def test_new_keys_are_locked_spec_entries(self):
        status, _h, body = self.get("/api/settings")
        self.assertEqual(status, 200)
        items = {it["key"]: it for it in json.loads(body)["items"]}
        expected_types = {"RIG_WEB_AUTH_ADMIN_TOKEN": "str",
                          "RIG_WEB_AUTH_SESSION_DAYS": "int",
                          "RIG_WEB_TLS_CERT": "str",
                          "RIG_WEB_TLS_KEY": "str"}
        for key in self.NEW_KEYS:
            with self.subTest(key=key):
                self.assertIn(key, items)
                it = items[key]
                self.assertFalse(it["editable"])
                self.assertEqual(it["apply"], "static")
                self.assertTrue(it["locked_reason"])
                self.assertEqual(it["type"], expected_types[key])

    def test_put_new_keys_is_rejected_as_locked(self):
        # authorization disabled: the PUT itself is open, but the locked
        # keys are refused by the handler and nothing persists
        for key in self.NEW_KEYS:
            with self.subTest(key=key):
                status, _h, body = self.put("/api/settings",
                                            payload={"values": {key: "x"}})
                self.assertEqual(status, 400, body)
                self.assertIn(key, json.loads(body)["error"])

    def test_admin_token_is_masked_in_get_settings(self):
        self.use_admin()
        with mock.patch.dict(os.environ, {"RIG_WEB_AUTH_ADMIN_TOKEN": ADMIN}):
            status, _h, body = self.get("/api/settings")  # open GET
        self.assertEqual(status, 200)
        self.assertNotIn(ADMIN, body.decode())  # never leaves the process
        items = {it["key"]: it for it in json.loads(body)["items"]}
        it = items["RIG_WEB_AUTH_ADMIN_TOKEN"]
        self.assertEqual(it["value"], "********")
        self.assertEqual(it["source"], "env")  # the source still says set
        # an untouched neighbour keeps its plain default
        self.assertEqual(items["RIG_WEB_TLS_CERT"]["value"], "")

    def test_put_new_keys_with_a_session_is_locked_too(self):
        # with authorization on the mutation needs the session; with it the
        # locked rejection is the handler's, not the middleware's
        self.use_admin()
        _s, headers, _b = self.login(ADMIN)
        cookie = self.cookie_of(headers)
        status, _h, body = self.put("/api/settings", cookie=cookie,
                                    payload={"values":
                                             {"RIG_WEB_TLS_KEY": "/x"}})
        self.assertEqual(status, 400, body)
        self.assertIn("RIG_WEB_TLS_KEY", json.loads(body)["error"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
