"""Device-token authorization for the dangerous operations (plan 2026-12-25).

Model (user decision, frozen): named device tokens (individually revocable),
QR login through one-time pair codes (TTL 60 s) for phones, kiosk
provisioning through one-time provision codes (TTL 10 min, exchanged for the
account secret by the kiosk app), and one emergency admin token via
``RIG_WEB_AUTH_ADMIN_TOKEN``. The session cookie carries the account secret
itself — a stateless check against the stored hash list — so a session
survives restarts and deploys; revoking a device kills its cookie at once.
Secrets are stored only as sha256 hashes in ``<DATA_DIR>/auth.json`` (0600,
rsync-excluded: the store survives every deploy). With neither an admin token
in the environment nor an auth.json file, authorization is DISABLED and the
app behaves exactly as before (backward compatibility).

The deny-by-default enforcement lives in the RequireAuth middleware
(server/middleware.py); this module is the storage and the credential
checking behind it. Secrets never appear in logs; the admin token is compared
with hmac.compare_digest, device secrets against sha256 hashes.
"""
from __future__ import annotations

import hashlib
import hmac
import json
import logging
import os
import secrets
import threading
import time
from pathlib import Path

import config

_log = logging.getLogger("rig-web.auth")

# The session cookie: carries the account secret (stateless check against the
# stored hashes), so a session survives restarts and deploys.
COOKIE_NAME = "rigweb_session"
# Name reported for a session opened with the emergency admin token.
ADMIN_NAME = "admin"

# Pair codes (QR login for phones): one-time, in memory, TTL 60 s. The entry
# carries the account secret for the ≤60 s until the exchange — the stored
# hash cannot recover it, and the cookie must carry the same secret a normal
# login would.
PAIR_TTL_SEC = 60.0

# Provision codes (kiosk provisioning): one-time, in memory, TTL 10 MINUTES.
# The kiosk app scans the access-card QR and exchanges the code for its
# secret (POST /api/auth/provision); the QR itself never carries the secret.
# The TTL is far longer than a pair code's 60 s on purpose: the user walks to
# the kiosk to scan it, and 60 s is too tight for that walk.
PROVISION_TTL_SEC = 600.0

# Login/pair rate limit: more than this many failures per window per IP ->
# 429 with a block of this many seconds.
RATE_WINDOW_SEC = 60.0
RATE_MAX_FAILURES = 10
RATE_BLOCK_SEC = 60.0

_LOCK = threading.Lock()
# {code: {"account_id": str, "secret": str, "expires": float}}
_PAIR_CODES: dict[str, dict] = {}
# same shape as _PAIR_CODES; the two stores never share entries
_PROVISION_CODES: dict[str, dict] = {}
# {ip: {"hits": [float], "blocked_until": float}}
_FAILURES: dict[str, dict] = {}
_corrupt_warned = False


# --------------------------------------------------------------- the store
def auth_path() -> Path:
    """The account store in DATA_DIR (rsync-excluded: it survives deploys)."""
    return config.DATA_DIR / "auth.json"


def enabled() -> bool:
    """Is authorization on? An admin token in the environment OR an existing
    auth.json file; neither -> disabled (the backward-compatible default)."""
    return bool(config.AUTH_ADMIN_TOKEN) or auth_path().exists()


def _load_locked() -> dict:
    """The raw store; a missing file is an empty store, a corrupt one is
    warned about ONCE and treated as empty (fail-closed: enabled() stays true
    because the file exists, but no account is trusted)."""
    global _corrupt_warned
    path = auth_path()
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError:
        return {"version": 1, "accounts": {}}
    except (OSError, ValueError) as exc:
        if not _corrupt_warned:
            _corrupt_warned = True
            _log.warning("auth store %s unreadable (%s) — treating it as "
                         "empty (fail-closed)", path, exc)
        return {"version": 1, "accounts": {}}
    if not isinstance(raw, dict) or not isinstance(raw.get("accounts"), dict):
        if not _corrupt_warned:
            _corrupt_warned = True
            _log.warning("auth store %s has an unexpected shape — treating "
                         "it as empty (fail-closed)", path)
        return {"version": 1, "accounts": {}}
    return raw


def _save_locked(data: dict) -> None:
    """Atomic 0600 write: a temp file in the same directory, os.replace, then
    an explicit chmod (the file may pre-exist with wrong permissions)."""
    path = auth_path()
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            json.dump(data, fh, indent=2, ensure_ascii=False)
            fh.write("\n")
        os.replace(tmp, path)
    finally:
        if tmp.exists():
            try:
                tmp.unlink()
            except OSError:
                pass
    os.chmod(path, 0o600)


def secret_sha256(secret: str) -> str:
    return hashlib.sha256(secret.encode("utf-8")).hexdigest()


def new_secret() -> str:
    return secrets.token_urlsafe(32)


def create_account(name: str) -> tuple[dict, str]:
    """Create a device account; returns (public account view, secret). The
    secret is shown ONCE — the store keeps only its sha256 hash."""
    secret = new_secret()
    with _LOCK:
        data = _load_locked()
        account = {
            "id": secrets.token_hex(8),
            "name": name,
            "secret_sha256": secret_sha256(secret),
            "created_at": time.time(),
            "last_used_at": None,
        }
        data["accounts"][account["id"]] = dict(account)
        _save_locked(data)
        return _public(account), secret


def _public(account: dict) -> dict:
    """The list view: id, name, created, last used — never the hash."""
    return {"id": account["id"], "name": account["name"],
            "created_at": account["created_at"],
            "last_used_at": account["last_used_at"]}


def list_accounts() -> list[dict]:
    with _LOCK:
        data = _load_locked()
    return [_public(a) for a in
            sorted(data["accounts"].values(),
                   key=lambda a: (a.get("created_at") or 0.0, a["id"]))]


def get_account(account_id: str) -> dict | None:
    with _LOCK:
        data = _load_locked()
    account = data["accounts"].get(account_id)
    return dict(account) if isinstance(account, dict) else None


def revoke_account(account_id: str) -> bool:
    """Delete one account (instant revocation: its cookie stops verifying).
    True when the account existed."""
    with _LOCK:
        data = _load_locked()
        if account_id not in data["accounts"]:
            return False
        del data["accounts"][account_id]
        _save_locked(data)
        # pair/provision codes issued for the revoked account must not
        # exchange either
        for code in [c for c, e in _PAIR_CODES.items()
                     if e.get("account_id") == account_id]:
            del _PAIR_CODES[code]
        for code in [c for c, e in _PROVISION_CODES.items()
                     if e.get("account_id") == account_id]:
            del _PROVISION_CODES[code]
        return True


def touch_last_used(account_id: str) -> None:
    with _LOCK:
        data = _load_locked()
        account = data["accounts"].get(account_id)
        if isinstance(account, dict):
            account["last_used_at"] = time.time()
            _save_locked(data)


# ------------------------------------------------------- credential checks
def is_admin_token(token: str) -> bool:
    """The emergency admin token (constant-time compare; empty env means
    there is no admin credential)."""
    expected = config.AUTH_ADMIN_TOKEN
    return bool(expected) and hmac.compare_digest(token, expected)


def find_device(secret: str) -> dict | None:
    """The account whose stored hash matches ``secret`` (constant-time per
    account). None when no account carries it."""
    presented = secret_sha256(secret)
    with _LOCK:
        data = _load_locked()
        accounts = list(data["accounts"].values())
    for account in accounts:
        stored = str(account.get("secret_sha256") or "")
        if stored and hmac.compare_digest(presented, stored):
            return dict(account)
    return None


def session_identity(cookie_value: str) -> dict | None:
    """Who does this session credential belong to? ``{"kind", "id", "name"}``
    for a device account or the admin token, None for anything else. One code
    path for the middleware (cookie) and the login endpoint (typed token)."""
    if not cookie_value:
        return None
    if is_admin_token(cookie_value):
        return {"kind": "admin", "id": None, "name": ADMIN_NAME}
    account = find_device(cookie_value)
    if account is None:
        return None
    return {"kind": "device", "id": account["id"], "name": account["name"]}


# ------------------------------------------------------------- pair codes
def issue_pair_code(account_id: str, secret: str,
                    ttl: float = PAIR_TTL_SEC) -> str:
    """A one-time QR pair code for a freshly created account (TTL 60 s)."""
    code = secrets.token_urlsafe(18)
    with _LOCK:
        _purge_pair_codes(time.monotonic())
        _PAIR_CODES[code] = {"account_id": account_id, "secret": secret,
                             "expires": time.monotonic() + ttl}
    return code


def consume_pair_code(code: str) -> dict | None:
    """Pop a pair code: None when unknown or expired. One-time by contract —
    a second exchange with the same code fails."""
    if not code:
        return None
    with _LOCK:
        _purge_pair_codes(time.monotonic())
        entry = _PAIR_CODES.pop(code, None)
    if entry is None or entry["expires"] <= time.monotonic():
        return None
    return entry


def _purge_pair_codes(now: float) -> None:
    for code in [c for c, e in _PAIR_CODES.items() if e["expires"] <= now]:
        del _PAIR_CODES[code]


# --------------------------------------------------------- provision codes
def issue_provision_code(account_id: str, secret: str,
                         ttl: float = PROVISION_TTL_SEC) -> str:
    """A one-time kiosk provision code for a freshly created account (TTL
    10 min — the user walks to the kiosk to scan the QR). High-entropy
    random; the code itself is never logged and never persisted."""
    code = secrets.token_urlsafe(18)
    with _LOCK:
        _purge_provision_codes(time.monotonic())
        _PROVISION_CODES[code] = {"account_id": account_id, "secret": secret,
                                  "expires": time.monotonic() + ttl}
    return code


def consume_provision_code(code: str) -> dict | None:
    """Pop a provision code: None when unknown or expired. One-time by
    contract — a second exchange with the same code fails."""
    if not code:
        return None
    with _LOCK:
        _purge_provision_codes(time.monotonic())
        entry = _PROVISION_CODES.pop(code, None)
    if entry is None or entry["expires"] <= time.monotonic():
        return None
    return entry


def _purge_provision_codes(now: float) -> None:
    for code in [c for c, e in _PROVISION_CODES.items() if e["expires"] <= now]:
        del _PROVISION_CODES[code]


# ------------------------------------------------------------- rate limit
def rate_limited(ip: str) -> bool:
    """Is this IP inside a failure block?"""
    with _LOCK:
        entry = _FAILURES.get(ip)
        return bool(entry) and entry["blocked_until"] > time.monotonic()


def record_failure(ip: str) -> None:
    """One failed credential attempt; the >10th inside the window blocks the
    IP for RATE_BLOCK_SEC."""
    now = time.monotonic()
    with _LOCK:
        entry = _FAILURES.setdefault(ip, {"hits": [], "blocked_until": 0.0})
        entry["hits"] = [t for t in entry["hits"] if now - t <= RATE_WINDOW_SEC]
        entry["hits"].append(now)
        if len(entry["hits"]) > RATE_MAX_FAILURES:
            entry["blocked_until"] = now + RATE_BLOCK_SEC


def clear_failures(ip: str) -> None:
    """A successful credential clears the counter (the window would expire
    anyway; clearing keeps a legitimate user from inheriting old misses)."""
    with _LOCK:
        _FAILURES.pop(ip, None)
