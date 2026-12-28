"""The rig-side relay tunnel client (plan 2026-12-27, sections 2 and 6).

The rig holds ONE outgoing WebSocket to the public hub (RIG_WEB_RELAY_URL —
wss:// verified against RIG_WEB_RELAY_CA, or ws:// to a loopback host only;
config.py enforces both at import). Every `req` frame carries one kiosk-leg
request the hub whitelisted; the rig dispatches it IN-PROCESS through the
FULL ASGI stack (the global `app` of app.py — LocalNetOnly passes 127.0.0.1,
SameOriginWrites passes the loopback Host, RequireAuth sees the device
cookie) and answers with one `res` frame.

Defense in depth (D3): the hub's path whitelist is duplicated here as a
pure function — the table and the normalization rules are identical to
hub/src/whitelist.rs — so even a compromised hub cannot dispatch a route
outside the table through the tunnel. The parity fixture hub/whitelist.json
pins both implementations (server/tests/test_qa14_relay.py); the fixture is
a TEST asset only, the runtime never reads it.

No dependency on app.py (the import would be cyclic): the ASGI stack is
passed in through start(). Logs carry no bodies and no tokens — the tunnel
token travels in the hello frame only, never in a URL or a log line.
"""
import asyncio
import base64
import ipaddress
import json
import logging
import random
import ssl
from urllib.parse import urlsplit

import websockets

import config

_log = logging.getLogger("rig-web.relay")

# The hub defaults the rig mirrors (hub/src/config.rs): constants on purpose
# — no new env variable on the rig, and a divergence shows up as a parity
# failure, not as a silent runtime difference (plan §6.1).
MAX_REQUEST_BODY_KB = 1024   # mirror of RIGWEB_HUB_MAX_BODY_KB (default)
MAX_RESPONSE_MB = 8          # mirror of RIGWEB_HUB_MAX_RESPONSE_MB (default)
MAX_INFLIGHT = 8             # concurrent dispatch slots (the hub's cap)

_MAX_REQUEST_BODY = MAX_REQUEST_BODY_KB * 1024
_MAX_RESPONSE_BYTES = MAX_RESPONSE_MB * 1024 * 1024
# The WebSocket frame cap (plan §5.3): base64 is ≈ +4/3 of the response cap
# plus 64 KiB of JSON/headers slack — both sides set it explicitly, so a
# res frame at the cap cannot tear the tunnel down.
_MAX_FRAME_BYTES = MAX_RESPONSE_MB * 1024 * 1024 * 4 // 3 + 64 * 1024

_RECONNECT_MIN_SEC = 1.0
_RECONNECT_MAX_SEC = 60.0
_OPEN_TIMEOUT_SEC = 10.0
_PING_INTERVAL_SEC = 20.0
_PING_TIMEOUT_SEC = 20.0
_CLOSE_TIMEOUT_SEC = 2.0
# The hub times a dispatch out at 30 s (plan §5.3); the rig bounds its own
# dispatch and its res writes the same way — a late res for a timed-out id
# is ignored by the hub anyway.
_DISPATCH_TIMEOUT_SEC = 30.0
_RES_SEND_TIMEOUT_SEC = 30.0

# The scope extension carrying the validated peer IP to the audit lines
# (D9); anything that is not a plain IP address falls back to it.
_PEER_EXTENSION = "rigweb.relay_peer_ip"
_FALLBACK_PEER_IP = "127.0.0.1"

# ---------------------------------------------------------------------------
# The whitelist — the rig-side duplicate of hub/src/whitelist.rs (D3).
# ---------------------------------------------------------------------------

# The table — byte-identical to the `entries` array of hub/whitelist.json
# (the parity test pins both). `{id}` stands for exactly ONE non-empty
# segment. The token flag mirrors the hub table (the hub checks the relay
# token on its own leg); the rig enforces the path bound alone. The hub's
# LOCAL endpoints (/healthz, /ca) are served by the hub itself and never
# arrive through the tunnel — they are deliberately absent here: the rig
# answers 404 to anything outside this table.
ENTRIES = (
    ("GET", "/api/kiosk/state", True),
    ("GET", "/api/kiosk/history", True),
    ("GET", "/api/stats", True),
    ("GET", "/api/models", True),
    ("POST", "/api/models/{id}/start", True),
    ("POST", "/api/models/{id}/stop", True),
    ("POST", "/api/power", True),
    ("POST", "/api/auth/login", True),
    ("POST", "/api/auth/provision", False),
    # the release APK through the hub (user decision 2026-12-28): a phone
    # on any network downloads the staged kiosk APK without adb and without
    # a relay token — the artifact is public by design (the rig serves the
    # same GET openly on the LAN), the response cap bounds what flows.
    ("GET", "/api/kiosk/apk", False),
    # the self-update manifest through the hub (user decision 2026-12-28,
    # second round): a hub-mode kiosk polls the version at the hub origin —
    # without it the update check answers 404 through the hub and only
    # works on the LAN. Public information, no token (mirror of the hub
    # table above).
    ("GET", "/api/kiosk/version", False),
)

# The hub's refusals keep the reconnect backoff growing: 4400 protocol
# violation, 4401 invalid tunnel token (a configuration error), 4409 the
# tunnel was replaced by another one (a conflict — two rigs would
# ping-pong otherwise). Any other end of a session resets it.
_REFUSAL_CODES = frozenset({4400, 4401, 4409})


def _hex_value(byte: int) -> int | None:
    """The value of one hex-digit byte, None when it is not a hex digit."""
    if 0x30 <= byte <= 0x39:      # '0'-'9'
        return byte - 0x30
    if 0x61 <= byte <= 0x66:      # 'a'-'f'
        return byte - 0x61 + 10
    if 0x41 <= byte <= 0x46:      # 'A'-'F'
        return byte - 0x41 + 10
    return None


def _raw_path_refused(raw: bytes) -> bool:
    """Step 1 (hub mirror): a percent escape decoding to a slash, a
    backslash, a control byte or DEL is refused even before decoding; an
    invalid escape is NOT a refusal here — step 2 owns decode errors."""
    i = 0
    n = len(raw)
    while i < n:
        if raw[i] == 0x25:  # '%'
            if i + 2 < n:
                hi = _hex_value(raw[i + 1])
                lo = _hex_value(raw[i + 2])
                if hi is not None and lo is not None:
                    decoded = hi * 16 + lo
                    if (decoded in (0x2F, 0x5C) or decoded < 0x20
                            or decoded == 0x7F):
                        return True
            i += 3
            continue
        i += 1
    return False


def _percent_decode(raw: bytes) -> bytes | None:
    """Step 2 (hub mirror): one round of percent-decoding; None on an
    invalid escape (a lone '%', '%zz', a truncated tail)."""
    out = bytearray()
    i = 0
    n = len(raw)
    while i < n:
        if raw[i] == 0x25:  # '%'
            if i + 2 >= n:
                return None
            hi = _hex_value(raw[i + 1])
            lo = _hex_value(raw[i + 2])
            if hi is None or lo is None:
                return None
            out.append(hi * 16 + lo)
            i += 3
        else:
            out.append(raw[i])
            i += 1
    return bytes(out)


def _decoded_path_refused(decoded: bytes) -> str | None:
    """Step 3 (hub mirror): refuse control/DEL/non-ASCII bytes, '//' and
    ';' parameters and '..' segments in the DECODED path; the canonical
    string on success."""
    for byte in decoded:
        if byte < 0x20 or byte == 0x7F or byte > 0x7F:
            return None
    path = decoded.decode("ascii")
    if "//" in path or ";" in path:
        return None
    for segment in path.split("/"):
        if segment == "..":
            return None
    return path


def normalize_path(raw: str) -> str | None:
    """Steps 1-4 of the hub normalization (hub/src/whitelist.rs): None =
    refuse (the caller answers 404); the value is the canonical path.
    Idempotent for an already normalized path — the hub forwards the
    normalized form, and the rig runs the same rules over what it receives
    (plan D3)."""
    if not raw.startswith("/"):
        return None
    try:
        raw_bytes = raw.encode("utf-8")
    except UnicodeEncodeError:
        return None  # lone surrogates and the like: never a path
    if _raw_path_refused(raw_bytes):
        return None
    decoded = _percent_decode(raw_bytes)
    if decoded is None:
        return None
    path = _decoded_path_refused(decoded)
    if path is None:
        return None
    # step 4: a trailing slash is not significant (the root keeps its slash)
    if len(path) > 1 and path.endswith("/"):
        path = path.rstrip("/")
    return path


def _pattern_matches(pattern: str, path: str) -> bool:
    """Step 5 (hub mirror): exact match, or '{id}' standing for exactly ONE
    non-empty segment. Case sensitive."""
    if "{" not in pattern:
        return pattern == path
    pat_segments = pattern.split("/")
    path_segments = path.split("/")
    if len(pat_segments) != len(path_segments):
        return False
    for pat, seg in zip(pat_segments, path_segments):
        if pat == "{id}":
            if not seg:
                return False
            continue
        if pat != seg:
            return False
    return True


def classify(method: str, raw_path: str):
    """The rig-side whitelist decision (the D3 duplicate): (normalized_path,
    token_required) when the method+path pair is whitelisted, None when it
    must be refused with 404. Even a compromised hub cannot dispatch outside
    this table through the tunnel."""
    normalized = normalize_path(raw_path)
    if normalized is None:
        return None
    for entry_method, entry_pattern, token_required in ENTRIES:
        if (method == entry_method
                and _pattern_matches(entry_pattern, normalized)):
            return normalized, token_required
    return None


# ---------------------------------------------------------------------------
# The req frame -> ASGI scope translation
# ---------------------------------------------------------------------------

def validated_peer_ip(raw) -> str:
    """The peer IP from a req frame, validated before it reaches the audit
    log (D9): anything that is not a plain IP address — control characters,
    newlines, non-addresses — falls back to 127.0.0.1. The audit journal
    only ever sees an address, never an injection attempt.

    Residual risk (the «compromised hub» model): the frame's peer_ip only
    passes format validation, never authenticity — a compromised hub could
    rotate addresses to sidestep the per-IP rate limiter in auth.py. It
    still gets no further than the rig's whitelist (classify above): the
    blast radius stays inside the tunnel, which is why this is recorded as
    an accepted residual risk, not a defect."""
    if not isinstance(raw, str):
        return _FALLBACK_PEER_IP
    try:
        ipaddress.ip_address(raw)
    except ValueError:
        return _FALLBACK_PEER_IP
    return raw


# The passthrough trio only (plan §5.3): the kiosk's X-Rigweb-Relay is
# stripped by the hub and never travels; a forged Host/Origin never does.
_ALLOWED_REQUEST_HEADERS = frozenset({"cookie", "content-type", "accept"})


def _frame_headers(frame: dict) -> list:
    """The request headers a req frame may carry: only the passthrough trio;
    everything else is dropped. A value carrying control characters is
    dropped too (never a header-value injection)."""
    out = []
    headers = frame.get("headers")
    if not isinstance(headers, dict):
        return out
    for key, value in headers.items():
        if not isinstance(key, str) or not isinstance(value, str):
            continue
        name = key.strip().lower()
        if name not in _ALLOWED_REQUEST_HEADERS:
            continue
        if any(ch < " " or ch == "\x7f" for ch in value):
            continue
        try:
            out.append((name.encode("latin-1"), value.encode("latin-1")))
        except UnicodeEncodeError:
            continue
    return out


class _BodyTooLarge(Exception):
    """The req body exceeded the mirrored hub cap: the answer is 413."""


class _BadBody(Exception):
    """The req body field is not valid base64: the answer is 400."""


def _frame_body(frame: dict) -> bytes:
    """Decode the base64 request body of a req frame. The cap mirrors the
    hub default (MAX_REQUEST_BODY_KB) — a constant on purpose (plan §6.1)."""
    try:
        body = base64.b64decode(frame["body"], validate=True)
    except (ValueError, TypeError):
        raise _BadBody from None
    if len(body) > _MAX_REQUEST_BODY:
        raise _BodyTooLarge
    return body


def build_scope(method: str, path: str, query: str, headers: list,
                body: bytes, peer_ip: str) -> dict:
    """The ASGI scope of one dispatched request (plan §6.1). client is
    always 127.0.0.1 (LocalNetOnly passes the whole loopback) and the Host
    header is ALWAYS present — SameOriginWrites answers 403 "host header
    required" without it; the port is the rig's own config.PORT, never
    hardcoded. The peer IP lands in extensions only after validation
    (validated_peer_ip), so the audit log never sees frame garbage."""
    raw_headers = [(b"host", f"127.0.0.1:{config.PORT}".encode("ascii"))]
    raw_headers.extend(headers)
    try:
        query_bytes = query.encode("utf-8")
    except UnicodeEncodeError:
        query_bytes = b""
    return {
        "type": "http",
        "asgi": {"version": "3.0", "spec_version": "2.3"},
        "http_version": "1.1",
        "method": method,
        "scheme": "http",
        "path": path,
        "raw_path": path.encode("utf-8"),
        "query_string": query_bytes,
        "headers": raw_headers,
        "client": ("127.0.0.1", 0),
        "server": ("127.0.0.1", config.PORT),
        "root_path": "",
        "extensions": {_PEER_EXTENSION: peer_ip},
    }


class _ResponseTooLarge(Exception):
    """The response body exceeded the mirrored hub cap: the caller answers
    502 instead of sending (the memory guard of plan §6.1 — a bloated
    RIG_WEB_HISTORY_SEC must not stream a giant frame)."""


async def _call_asgi(asgi_app, method: str, path: str, query: str,
                     headers: list, body: bytes, peer_ip: str):
    """One in-process ASGI call through the FULL stack (D8) — the argument
    is the wrapped app (SecurityHeaders/.../FastAPI), never the bare
    FastAPI. Returns (status, headers, body); raises _ResponseTooLarge past
    the cap and RuntimeError when the app answered nothing."""
    scope = build_scope(method, path, query, headers, body, peer_ip)
    sent_request = False

    async def receive():
        # one-shot: the single http.request carries the frame body; after
        # that there are no more messages, so receive() BLOCKS on an event
        # that is never set (only the dispatch timeout / scope cancellation
        # ends it). Answering http.disconnect here would abort a streaming
        # response mid-flight: StreamingResponse/FileResponse poll receive()
        # concurrently with the body (their disconnect listener), so an
        # instant disconnect cancelled the stream before the first chunk —
        # the relay leg of the APK download came back 200-with-an-empty-body
        # (prod 2026-12-28, fixed here).
        nonlocal sent_request
        if not sent_request:
            sent_request = True
            return {"type": "http.request", "body": body,
                    "more_body": False}
        await asyncio.Event().wait()
        raise RuntimeError("unreachable")  # the wait never returns

    state = {"status": None, "headers": [], "chunks": [], "total": 0,
             "too_large": False}

    async def send(message):
        mtype = message.get("type")
        if mtype == "http.response.start":
            state["status"] = int(message["status"])
            state["headers"] = list(message.get("headers") or [])
        elif mtype == "http.response.body":
            chunk = message.get("body") or b""
            if chunk and not state["too_large"]:
                state["total"] += len(chunk)
                if state["total"] > _MAX_RESPONSE_BYTES:
                    state["too_large"] = True
                    # free the buffered prefix: the answer is 502 anyway
                    state["chunks"].clear()
                else:
                    state["chunks"].append(chunk)

    await asgi_app(scope, receive, send)
    if state["status"] is None:
        raise RuntimeError("the app answered no http.response.start")
    if state["too_large"]:
        raise _ResponseTooLarge
    return state["status"], state["headers"], b"".join(state["chunks"])


# hop-by-hop and framing headers never travel in a res frame: the hub
# computes Content-Length itself and takes only its response allowlist
# (Content-Type, Set-Cookie, Content-Disposition — the kiosk APK download
# name) anyway (hub/src/kiosk.rs).
_HOP_BY_HOP_HEADERS = frozenset({
    "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
    "te", "trailer", "transfer-encoding", "upgrade", "content-length",
})


def _response_headers(raw_headers) -> dict:
    """The http.response.start headers as the flat name->value dict of a
    res frame (lowercased; hop-by-hop dropped; a repeated name keeps its
    first value — the rig sets exactly one cookie on login)."""
    out: dict[str, str] = {}
    for key, value in raw_headers:
        name = key.decode("latin-1").lower()
        if name in _HOP_BY_HOP_HEADERS or name in out:
            continue
        out[name] = value.decode("latin-1")
    return out


# The error bodies mirror the hub's JSON shape ({"ok": false, "error": ...},
# plan §5.4) with the hub's own messages where they exist.
_ERROR_NOT_FOUND = "not found"
_ERROR_REQUEST_TOO_LARGE = "request body too large"
_ERROR_BAD_BASE64 = "invalid base64 body"
_ERROR_TOO_MANY = "too many concurrent requests"
_ERROR_RIG_TIMEOUT = "rig timeout"
_ERROR_RESPONSE_TOO_LARGE = "response too large"
_ERROR_RIG_ERROR = "rig error"


def _error_res(req_id: str, status: int, error: str) -> dict:
    """An error res frame in the hub's JSON shape."""
    body = json.dumps({"ok": False, "error": error}).encode("utf-8")
    return {"t": "res", "id": req_id, "status": status,
            "headers": {"content-type": "application/json"},
            "body": base64.b64encode(body).decode("ascii")}


async def dispatch_frame(asgi_app, frame: dict) -> dict:
    """One req frame -> one res frame: the whole single-request pipeline
    (whitelist 404, body caps, peer validation, the in-process ASGI call
    with its dispatch timeout and response cap). Never raises — every
    failure ends in a res frame; the receive loop owns the socket write.
    ``frame`` must be the parsed dict (string fields validated by the
    caller, _parse_req)."""
    req_id = frame["id"]
    method = frame["method"]
    decision = classify(method, frame["path"])
    if decision is None:
        # defense in depth (D3): even a compromised hub cannot dispatch a
        # route outside the whitelist through the tunnel
        _log.info("dispatch %s %s peer=%s status=404 (not whitelisted)",
                  method, frame["path"], validated_peer_ip(frame["peer_ip"]))
        return _error_res(req_id, 404, _ERROR_NOT_FOUND)
    normalized, _token_required = decision
    try:
        body = _frame_body(frame)
    except _BodyTooLarge:
        return _error_res(req_id, 413, _ERROR_REQUEST_TOO_LARGE)
    except _BadBody:
        return _error_res(req_id, 400, _ERROR_BAD_BASE64)
    peer_ip = validated_peer_ip(frame["peer_ip"])
    try:
        status, raw_headers, resp_body = await asyncio.wait_for(
            _call_asgi(asgi_app, method, normalized, frame["query"],
                       _frame_headers(frame), body, peer_ip),
            timeout=_DISPATCH_TIMEOUT_SEC)
    except asyncio.TimeoutError:
        _log.error("dispatch %s %s peer=%s status=504 (timeout)",
                   method, normalized, peer_ip)
        return _error_res(req_id, 504, _ERROR_RIG_TIMEOUT)
    except asyncio.CancelledError:
        raise
    except _ResponseTooLarge:
        _log.error("dispatch %s %s peer=%s status=502 (response too large)",
                   method, normalized, peer_ip)
        return _error_res(req_id, 502, _ERROR_RESPONSE_TOO_LARGE)
    except Exception:
        # a dispatch exception answers 500 (plan §6.1): the failure reaches
        # the hub as a clean frame, never as a traceback
        _log.exception("dispatch %s %s peer=%s failed", method, normalized,
                       peer_ip)
        return _error_res(req_id, 500, _ERROR_RIG_ERROR)
    _log.info("dispatch %s %s peer=%s status=%d", method, normalized,
              peer_ip, status)
    return {"t": "res", "id": req_id, "status": status,
            "headers": _response_headers(raw_headers),
            "body": base64.b64encode(resp_body).decode("ascii")}


# ---------------------------------------------------------------------------
# The tunnel session and the reconnect loop
# ---------------------------------------------------------------------------

class _ProtocolViolation(Exception):
    """A frame the hub's protocol never sends (plan §5.3): the tunnel
    closes and the reconnect loop takes it from there."""


_REQ_STRING_FIELDS = ("id", "method", "path", "query", "peer_ip", "body")


def _parse_req(raw) -> dict:
    """Parse one received frame into a req dict. Anything the hub never
    sends — non-JSON, a wrong frame type, a missing or non-string field —
    is a protocol violation: the tunnel closes."""
    try:
        frame = json.loads(raw)
    except (ValueError, TypeError):
        raise _ProtocolViolation("frame is not valid JSON") from None
    if not isinstance(frame, dict) or frame.get("t") != "req":
        raise _ProtocolViolation("expected a req frame")
    for name in _REQ_STRING_FIELDS:
        if not isinstance(frame.get(name), str):
            raise _ProtocolViolation(
                f"req field {name!r} missing or not a string")
    if not isinstance(frame.get("headers"), dict):
        raise _ProtocolViolation("req field 'headers' is not an object")
    return frame


async def _send_res(ws, res: dict) -> None:
    """Write one res frame with a timeout: the tunnel is gone or the write
    is stuck — the res can never arrive then, and the hub answers 503/504
    to the kiosk itself (plan §5.3). The frame body never reaches the log."""
    try:
        await asyncio.wait_for(ws.send(json.dumps(res)),
                               timeout=_RES_SEND_TIMEOUT_SEC)
    except asyncio.CancelledError:
        raise
    except Exception:
        _log.warning("relay: res %s not delivered (tunnel gone?)",
                     res.get("id"))


async def _dispatch_and_send(asgi_app, ws, frame: dict) -> None:
    """One req -> dispatch -> res cycle as a task: never raises (the task
    results are gathered at the session end anyway)."""
    res = await dispatch_frame(asgi_app, frame)
    await _send_res(ws, res)


def _close_code(exc) -> int | None:
    """The close code a ConnectionClosed exception carries (the code the
    PEER sent), None on a bare network failure."""
    rcvd = getattr(exc, "rcvd", None)
    return rcvd.code if rcvd is not None else None


def _describe_close(code: int | None) -> str:
    """The log text of a closed tunnel, by close code."""
    if code == 4400:
        return "protocol violation (4400)"
    if code == 4401:
        return ("invalid tunnel token (4401) — check "
                "RIG_WEB_RELAY_TUNNEL_TOKEN")
    if code == 4409:
        return "replaced by another tunnel (4409) — retrying"
    if code is None:
        return "connection lost"
    return f"closed with code {code}"


def _clip(exc: BaseException, limit: int = 200) -> str:
    """A bounded, single-line exception text for the log and the status.
    The tokens are never in exception texts (the hello frame carries the
    tunnel token, the URL carries none)."""
    return " ".join(str(exc).split())[:limit]


def _is_loopback(host: str) -> bool:
    """Is a URL host the local machine (the ws:// dev allowance, D11)?"""
    try:
        return ipaddress.ip_address(host).is_loopback
    except ValueError:
        return host == "localhost" or host.endswith(".localhost")


def _connect_options() -> dict:
    """The websockets.connect options (plan §5.3/§6.1): the explicit frame
    cap, the keepalive pings and the TLS context for wss://. ws:// carries
    no ssl context at all, and a non-loopback ws:// host is refused here
    too (D11 — config.py pins it at import; never let it through at
    runtime either)."""
    url = config.RELAY_URL
    parts = urlsplit(url)
    scheme = parts.scheme.lower()
    options = {
        "open_timeout": _OPEN_TIMEOUT_SEC,
        "ping_interval": _PING_INTERVAL_SEC,
        "ping_timeout": _PING_TIMEOUT_SEC,
        "close_timeout": _CLOSE_TIMEOUT_SEC,
        "max_size": _MAX_FRAME_BYTES,
    }
    if scheme == "wss":
        # the hub certificate is verified against the hub CA — the only
        # trust anchor (a wss:// without the CA never reaches this point:
        # config.py refuses it at import)
        options["ssl"] = ssl.create_default_context(cafile=config.RELAY_CA)
    elif scheme != "ws" or not _is_loopback(parts.hostname or ""):
        raise ValueError(
            f"RIG_WEB_RELAY_URL: ws:// is only allowed for loopback hosts "
            f"and wss:// needs RIG_WEB_RELAY_CA — got {url!r}")
    return options


def _set_state(connected: bool, error: str | None) -> None:
    """The tunnel state behind GET /api/relay/status (the event loop owns
    the writes; the readers are the request handlers of the same loop)."""
    global _connected, _last_error
    _connected = connected
    _last_error = error


_task: asyncio.Task | None = None
_connected = False
_last_error: str | None = None


async def _tunnel_once(asgi_app) -> tuple[bool, int | None]:
    """One tunnel connection attempt: connect, hello (the very first frame,
    plan §5.3), then req -> dispatch -> res until the peer closes or the
    network fails. Returns (established, close_code): established separates
    a failed connect (the backoff keeps growing) from a session that ran;
    the close code separates the hub's refusals (4400/4401/4409) from an
    ordinary drop."""
    global _connected, _last_error
    try:
        async with websockets.connect(config.RELAY_URL,
                                      **_connect_options()) as ws:
            await ws.send(json.dumps({"t": "hello",
                                      "token": config.RELAY_TUNNEL_TOKEN}))
            _connected = True
            _last_error = None
            _log.info("relay: tunnel connected")
            inflight: set[asyncio.Task] = set()
            try:
                while True:
                    try:
                        raw = await ws.recv()
                    except websockets.exceptions.ConnectionClosed as exc:
                        code = _close_code(exc)
                        if code in _REFUSAL_CODES:
                            # a configuration error or a conflict: logged as
                            # an error, the retry continues (plan §6.1)
                            _set_state(False, f"tunnel refused: "
                                              f"{_describe_close(code)}")
                            _log.error("relay: tunnel failed: %s",
                                       _describe_close(code))
                        else:
                            # an ordinary drop resets the state too: the
                            # status must not keep claiming connected
                            # while the socket is closed
                            _set_state(False, f"tunnel closed: "
                                              f"{_describe_close(code)}")
                            _log.info("relay: tunnel closed: %s",
                                      _describe_close(code))
                        return True, code
                    frame = _parse_req(raw)
                    if len(inflight) >= MAX_INFLIGHT:
                        # the hub caps its own concurrency at 8; a frame
                        # beyond that comes from a misbehaving peer
                        await _send_res(ws, _error_res(frame["id"], 429,
                                                       _ERROR_TOO_MANY))
                        continue
                    task = asyncio.create_task(
                        _dispatch_and_send(asgi_app, ws, frame))
                    inflight.add(task)
                    task.add_done_callback(inflight.discard)
            finally:
                # the tunnel is gone: every in-flight dispatch is orphaned
                # (their res can never arrive — the hub answers 503 itself,
                # plan §5.3); cancel them all before the socket closes
                for task in inflight:
                    task.cancel()
                if inflight:
                    await asyncio.gather(*inflight,
                                        return_exceptions=True)
    except asyncio.CancelledError:
        raise
    except Exception as exc:
        text = f"tunnel failed: {_clip(exc)}"
        _set_state(False, text)
        _log.warning("relay: %s", text)
        return False, None


async def _tunnel_loop(asgi_app) -> None:
    """The reconnect loop: exponential backoff 1 -> 60 s plus jitter (up to
    +50%), reset after a session that really ran. Never raises:
    cancellation is the only way out (the lifespan's stop())."""
    attempt = 0
    while True:
        established, code = await _tunnel_once(asgi_app)
        if established and code not in _REFUSAL_CODES:
            attempt = 0  # a real session ran: the next failure starts at 1 s
        delay = min(_RECONNECT_MAX_SEC,
                    _RECONNECT_MIN_SEC * (2 ** attempt))
        attempt += 1
        await asyncio.sleep(delay + random.uniform(0, delay * 0.5))


def start(asgi_app):
    """Spawn the tunnel task on the running loop; returns it for the
    shutdown (stop() cancels it). The argument MUST be the FULL ASGI stack
    (the global `app` of app.py — LocalNetOnly/RequireAuth/SameOriginWrites
    included); a bare FastAPI would dispatch without the authorization
    (plan §6.1, the lifespan-shadowing trap). Idempotent: a second lifespan
    (a dev reload) must not spawn a second tunnel (the same guard as
    events.Hub.start)."""
    global _task
    if _task is not None and not _task.done():
        return _task
    _task = asyncio.get_running_loop().create_task(
        _tunnel_loop(asgi_app), name="rig-web-relay")
    return _task


async def stop() -> None:
    """Cancel the tunnel task and close the socket; safe when the relay was
    never started (the lifespan calls it unconditionally)."""
    global _task
    task, _task = _task, None
    _set_state(False, None)
    if task is None:
        return
    task.cancel()
    try:
        await task
    except asyncio.CancelledError:
        pass
    except Exception:
        _log.exception("relay: tunnel task failed during shutdown")


# ---------------------------------------------------------------------------
# The status route payload
# ---------------------------------------------------------------------------

def _url_hostport(url: str) -> str | None:
    """host:port of the tunnel URL without the token, the path or the
    scheme: the status route renders the address and nothing more."""
    parts = urlsplit(url)
    host = parts.hostname
    if not host:
        return None
    if ":" in host:  # an IPv6 literal: brackets on the way out
        host = f"[{host}]"
    try:
        port = parts.port
    except ValueError:
        port = None
    return f"{host}:{port}" if port else host


def _public_url(url: str) -> str | None:
    """The hub origin for the second provisioning QR (plan §6.3): wss://
    becomes https:// with the path dropped (wss://host:8443/tunnel ->
    https://host:8443); a dev ws:// has no public origin -> None (the kiosk
    QR format would reject an http origin anyway)."""
    parts = urlsplit(url)
    if parts.scheme.lower() != "wss":
        return None
    host = parts.hostname
    if not host:
        return None
    netloc = f"[{host}]" if ":" in host else host
    try:
        port = parts.port
    except ValueError:
        port = None
    if port:
        netloc = f"{netloc}:{port}"
    return f"https://{netloc}"


def status_payload() -> dict:
    """The GET /api/relay/status body (plan §6.3): the tunnel state for the
    UI. Never carries a token — url is host:port only; the kiosk token
    travels solely through the provisioning answer. The relay off (no
    RIG_WEB_RELAY_URL) answers the fully disabled shape (D10)."""
    if not config.RELAY_URL:
        return {"enabled": False, "url": None, "connected": False,
                "last_error": None, "public_url": None}
    return {
        "enabled": True,
        "url": _url_hostport(config.RELAY_URL),
        "connected": _connected,
        "last_error": _last_error,
        "public_url": _public_url(config.RELAY_URL),
    }
