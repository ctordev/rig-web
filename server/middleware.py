"""The ASGI middleware stack: network bound, authorization, same-origin,
security headers.

These classes are self-contained ASGI middleware that depend on no routes;
the routes stay in app.py, which re-exports the names here so existing
imports keep resolving them from the app namespace.
"""
import ipaddress
import socket
import time
from urllib.parse import urlsplit

import psutil

from fastapi.responses import JSONResponse, PlainTextResponse

import auth
import config

# ---------------------------------------------------------- access network
def _allowed_nets():
    nets = []
    for part in config.ALLOWED_NETS.split(","):
        part = part.strip()
        if part:
            try:
                nets.append(ipaddress.ip_network(part, strict=False))
            except ValueError:
                # fail fast, but name the variable and the bad value: a bare
                # ValueError at import time is an unreadable traceback in the
                # systemd restart loop
                raise SystemExit(
                    f"RIG_WEB_ALLOWED_NET: invalid CIDR: {part!r}") from None
    # loopback always allowed: health-checks and local tooling
    nets.append(ipaddress.ip_network("127.0.0.0/8"))
    nets.append(ipaddress.ip_network("::1/128"))
    return nets


def _normalize_ip(addr):
    """IPv4-mapped IPv6 (::ffff:127.0.0.1) -> plain IPv4.

    On a dual-stack socket a loopback client arrives in the mapped form and
    without normalization matches neither 127.0.0.0/8 nor ::1/128.
    """
    mapped = getattr(addr, "ipv4_mapped", None)
    return mapped if mapped is not None else addr


class LocalNetOnly:
    """ASGI middleware: reject peers outside the allowed LAN (plus loopback).

    A separate restriction layer, not the auth itself: the chain also
    carries RequireAuth (the deny-by-default session check on mutations),
    while this bound keeps the app reachable only from the local network
    (RIG_WEB_ALLOWED_NET) with or without authorization. Covers HTTP and
    WebSocket scopes; a WebSocket closed before accept becomes an HTTP 403
    on the handshake.
    """

    def __init__(self, app, nets):
        self.app = app
        self.nets = nets

    async def __call__(self, scope, receive, send):
        if scope["type"] in ("http", "websocket"):
            client = scope.get("client") or ("", 0)
            try:
                addr = _normalize_ip(ipaddress.ip_address(client[0]))
            except ValueError:
                addr = None
            if addr is None or not any(addr in net for net in self.nets):
                if scope["type"] == "websocket":
                    await send({"type": "websocket.close", "code": 1008})
                else:
                    resp = PlainTextResponse(
                        f"403: only local network ({config.ALLOWED_NETS})", status_code=403
                    )
                    await resp(scope, receive, send)
                return
        await self.app(scope, receive, send)


class SecurityHeaders:
    """Minimal anti-clickjacking headers on the API and the static files."""

    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope.get("type") != "http":
            await self.app(scope, receive, send)
            return

        async def send_with_headers(message):
            if message.get("type") == "http.response.start":
                headers = message.setdefault("headers", [])
                names = {k.lower() for k, _v in headers}
                if b"content-security-policy" not in names:
                    headers.append((b"content-security-policy",
                                    b"frame-ancestors 'none'"))
                if b"x-frame-options" not in names:
                    headers.append((b"x-frame-options", b"DENY"))
            await send(message)

        await self.app(scope, receive, send_with_headers)


# --------------------------------------------------- same-origin writes only
_MUTATING_METHODS = {"POST", "PUT", "PATCH", "DELETE"}
_SAFE_FETCH_SITES = {"same-origin", "none"}


def _host_and_port(value: str) -> tuple[str, int | None]:
    """(lowercase host, explicit port) from an Origin URL or a Host header."""
    raw = (value or "").strip()
    if not raw:
        return "", None
    if "//" not in raw:  # a Host header carries no scheme
        raw = "//" + raw
    try:
        parts = urlsplit(raw)
        port = parts.port
        # Host carries no userinfo/path/query; otherwise "evil.com@localhost"
        # would parse as localhost and slip past the allowlist.
        if (parts.username is not None or parts.password is not None
                or parts.path not in ("", "/")
                or parts.query or parts.fragment):
            return "", None
    except ValueError:  # garbage like "host:port-here" matches nothing
        return "", None
    host = (parts.hostname or "").lower().rstrip(".")
    try:
        host = str(_normalize_ip(ipaddress.ip_address(host)))
    except ValueError:
        pass
    return host, port


def _is_loopback_host(host: str) -> bool:
    """Is this host name/address the local machine?"""
    if host == "localhost" or host.endswith(".localhost"):
        return True
    try:
        return _normalize_ip(ipaddress.ip_address(host)).is_loopback
    except ValueError:
        return False


def _iface_host(address: str | None) -> str | None:
    """Interface address as a Host header: no scope-id
    (fe80::1%eth0 -> fe80::1), IPv4-mapped -> plain IPv4, canonical case.
    None when the address does not parse (stays out of the allowlist)."""
    if not address:
        return None
    host = address.split("%", 1)[0]
    try:
        return str(_normalize_ip(ipaddress.ip_address(host)))
    except ValueError:
        return None


def _static_allowed_hosts() -> set:
    """Host names this machine answers on regardless of the network state."""
    hosts = {"localhost", "127.0.0.1", "::1"}
    if config.FAKE:
        # Starlette/FastAPI TestClient connects with Host: testserver; fake
        # mode is only used by local tests/development
        hosts.add("testserver")
    try:
        hosts.add(socket.gethostname().lower())
    except OSError:
        pass
    for raw in config.ALLOWED_HOSTS.split(","):
        h = raw.strip().lower()
        if h:
            hosts.add(h)
    return hosts


_STATIC_ALLOWED_HOSTS = _static_allowed_hosts()
# Interface addresses change under a running service (a LAN that came up
# after boot, DHCP), and one psutil hiccup at import must not leave every
# LAN-IP write a 403 for the life of the process. The dynamic half is
# rebuilt at most this often; a failed refresh keeps the last known set.
_IFACE_ALLOWED_HOSTS: tuple[float, frozenset] = (0.0, frozenset())
_IFACE_ALLOWED_TTL_SEC = 30.0


def _allowed_hosts() -> set:
    """The Host values this machine answers on. DNS rebinding sends
    Host == Origin == attacker.com from a page that resolved to the rig,
    which slips the Origin check above; a Host allowlist closes that hole."""
    global _IFACE_ALLOWED_HOSTS
    now = time.monotonic()
    stamp, addrs = _IFACE_ALLOWED_HOSTS
    if now - stamp > _IFACE_ALLOWED_TTL_SEC:
        try:
            # IPv4 AND IPv6 interface addresses: a dual-stack client reaches
            # us over its IPv6 address, so the Host allowlist must not be
            # narrower than the network check (LocalNetOnly passes both
            # families)
            fresh = set()
            for if_addrs in psutil.net_if_addrs().values():
                for a in if_addrs:
                    if a.family in (socket.AF_INET, socket.AF_INET6):
                        host = _iface_host(a.address)
                        if host:
                            fresh.add(host)
            _IFACE_ALLOWED_HOSTS = (now, frozenset(fresh))
            addrs = _IFACE_ALLOWED_HOSTS[1]
        except Exception:
            pass  # keep the last known addresses
    return _STATIC_ALLOWED_HOSTS | set(addrs)


def _host_allowed(host: str) -> bool:
    """Does this Host header pass the allowlist?

    Names come from _allowed_hosts() (hostname, interface addresses of both
    families, RIG_WEB_ALLOWED_HOSTS). IP addresses: the whole loopback
    127.0.0.0/8 and ::1 — LocalNetOnly passes the whole loopback and the
    Host allowlist must not be stricter than the network check."""
    if host.lower() in _allowed_hosts():
        return True
    try:
        addr = _normalize_ip(ipaddress.ip_address(host))
    except ValueError:
        return False
    return addr.is_loopback


class SameOriginWrites:
    """ASGI middleware: refuse cross-site writes (CSRF / DNS rebinding).

    LocalNetOnly only proves the TCP peer is on the LAN, and the browser is
    the LAN's own client — a page fetched from anywhere can post to
    http://<rig-host>:8090 from that browser; a plain HTML form needs neither
    a preflight nor a body. Browsers label such requests, so for
    POST/PUT/PATCH/DELETE:

      * an `Origin` whose host differs from the request `Host` -> 403;
      * a `Sec-Fetch-Site` outside {same-origin, none} -> 403.

    Requests with no such headers (curl, smoke, local scripts) pass: they are
    not browsers, the peer check already covers them.

    A DNS-rebinding page reaches us under its OWN host name (Host and Origin
    match), so the Host allowlist enforced below — for every request, GET
    included — closes that hole.

    A loopback Origin is allowed on purpose: the Vite dev server (localhost:
    5173) proxies /api with changeOrigin=true, so Host is rewritten to the
    backend while the browser's Origin stays localhost — and no foreign page
    can borrow a loopback Origin.

    WebSocket handshakes get the same check: a browser sends Origin on a WS
    upgrade just like on a form post, and /ws/term is an interactive shell —
    the one endpoint that must not be reachable cross-site.
    """

    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        scope_type = scope.get("type")
        if scope_type not in ("http", "websocket"):
            await self.app(scope, receive, send)
            return
        headers = {}
        for key, value in scope.get("headers") or ():
            headers.setdefault(key.decode("latin-1").lower(),
                               value.decode("latin-1"))
        mutating = (scope_type == "http"
                    and scope.get("method", "GET").upper() in _MUTATING_METHODS)
        h_host, h_port = _host_and_port(headers.get("host", ""))
        error = None
        # The Host allowlist covers GET too: a DNS-rebinding page reads the
        # answers as well. HTTP/1.1 requires Host; a local health-check
        # passes when it uses a loopback Host (localhost/127.0.0.1/::1).
        if not h_host:
            error = "host header required"
        elif not _host_allowed(h_host):
            error = (f"host not allowed: {headers.get('host', '')!r} "
                     f"(DNS-rebinding guard)")
        if error is None and (mutating or scope_type == "websocket"):
            origin = headers.get("origin")
            if origin is not None:
                o_host, o_port = _host_and_port(origin)
                # an explicit port on both sides must agree; a missing one
                # (Host "rig" vs Origin "http://rig") is not a mismatch
                same = bool(o_host) and o_host == h_host and not (
                    o_port is not None and h_port is not None and o_port != h_port)
                # dev proxy: Vite (localhost:5173) forwards /api with
                # changeOrigin=true, so Host is the backend address while the
                # browser Origin stays localhost — and no foreign page can
                # borrow a loopback Origin
                dev_proxy = _is_loopback_host(o_host) and _is_loopback_host(h_host)
                if not (same or dev_proxy):
                    error = (f"cross-origin write refused: Origin {origin!r} "
                             f"!= Host {headers.get('host', '')!r}")
            site = headers.get("sec-fetch-site")
            if error is None and site is not None and site.lower() not in _SAFE_FETCH_SITES:
                error = f"cross-site write refused: Sec-Fetch-Site {site!r}"
        if error is not None:
            if scope_type == "websocket":
                # a WebSocket has no HTTP answer left at this point: a
                # JSONResponse here would be a 500. close before accept is
                # the correct handshake refusal.
                await send({"type": "websocket.close", "code": 1008})
            else:
                resp = JSONResponse({"ok": False, "error": error}, status_code=403)
                await resp(scope, receive, send)
            return
        await self.app(scope, receive, send)


# ------------------------------------------------------------ authorization
# The named exemptions of the deny-by-default rule below (plan 2026-12-25,
# section 3.2). Every other mutation route (POST/PUT/PATCH/DELETE), every GET
# under AUTH_PROTECTED_GET_PREFIXES and every WebSocket handshake needs a
# valid session cookie once authorization is enabled. Each exemption states
# WHY it is open; the route-guard test (server/tests/test_qa13_auth.py) pins
# this set against app.routes, so a new exemption or a renamed route is a
# conscious, commented decision — a new dangerous route can never pass
# unnoticed.
AUTH_EXEMPT_PATHS = frozenset({
    # login exchange: the credential itself is the request body — no session
    # exists yet, so there is no cookie to check
    "/api/auth/login",
    # QR pair exchange: same shape — the one-time pair code IS the credential
    "/api/auth/pair",
    # kiosk provision exchange: same shape — the one-time provision code IS
    # the credential, carried in the request body (the kiosk has no session)
    "/api/auth/provision",
    # read-only engine log stream: reading stays open within the LAN (user
    # decision 2026-12-25: only dangerous operations require authorization)
    "/ws/log",
})
# GET routes under this prefix need a session although GET is otherwise open:
# the device list and its creation/revoke are account administration.
AUTH_PROTECTED_GET_PREFIXES = ("/api/auth/tokens",)


def auth_required(path: str, method: str = "") -> bool:
    """Does this route need a session cookie (deny-by-default)?

    ``method`` empty means a WebSocket handshake. Safe methods (GET/HEAD/
    OPTIONS) are open except under the protected prefix; everything else is
    protected unless named in AUTH_EXEMPT_PATHS."""
    if path in AUTH_EXEMPT_PATHS:
        return False
    if not method:
        return True  # a WebSocket handshake: deny by default
    method = method.upper()
    # HEAD counts as GET under the protected prefix: same resource, same
    # information leak (the status oracle); a HEAD-only probe must not slip
    # past the session check the docstring promises. OPTIONS joins the safe
    # branch for the same promise: without a session it answers 401 instead
    # of the router's 405 (the app has no CORS; nothing depends on OPTIONS).
    if method in ("GET", "HEAD", "OPTIONS"):
        return path.startswith(AUTH_PROTECTED_GET_PREFIXES)
    return method in _MUTATING_METHODS


def _cookie_value(scope: dict, name: str) -> str | None:
    """The value of one cookie from the raw request headers, None when the
    cookie or the header is absent."""
    for key, value in scope.get("headers") or ():
        if key.decode("latin-1").lower() != "cookie":
            continue
        for part in value.decode("latin-1").split(";"):
            part = part.strip()
            if part.startswith(name + "="):
                return part[len(name) + 1:]
    return None


class RequireAuth:
    """ASGI middleware: deny-by-default session check (plan 2026-12-25).

    When authorization is enabled (an admin token in the environment or an
    auth.json store — see server/auth.py), every mutation route, every GET
    under the protected prefix and every WebSocket handshake needs a valid
    session cookie, except the named AUTH_EXEMPT_PATHS. No/invalid cookie:
    HTTP 401 {"ok": false, "error": "authentication required"}; a WebSocket
    is closed with 1008 BEFORE accept (the LocalNetOnly pattern — a
    JSONResponse there would be a 500). With authorization disabled (no
    admin token, no store) everything passes untouched: the backward-
    compatible default every existing test relies on.
    """

    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        scope_type = scope.get("type")
        if scope_type not in ("http", "websocket"):
            await self.app(scope, receive, send)
            return
        if not auth.enabled():
            await self.app(scope, receive, send)
            return
        path = scope.get("path", "")
        method = scope.get("method", "") if scope_type == "http" else ""
        if not auth_required(path, method):
            await self.app(scope, receive, send)
            return
        cookie = _cookie_value(scope, auth.COOKIE_NAME)
        if cookie is not None and auth.session_identity(cookie) is not None:
            await self.app(scope, receive, send)
            return
        if scope_type == "websocket":
            await send({"type": "websocket.close", "code": 1008})
        else:
            resp = JSONResponse(
                {"ok": False, "error": "authentication required"},
                status_code=401)
            await resp(scope, receive, send)
