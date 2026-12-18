"""WireGuard channel state and toggle for the dashboard button.

The backend runs on the rig with passwordless sudo, so the button drives
wg-quick locally for the interface named by RIG_WEB_VPN_IFACE (default wg0);
the config directory is RIG_WEB_VPN_CONF_DIR (default /etc/wireguard). The
button only exists where the interface is configured — a machine without
WireGuard shows no control rather than a dead one.

Every sudo invocation leaves a line in the journal (sudo logs itself), so
the status poll is throttled two ways: the payload is cached for _TTL_SEC
and `configured()` for _CONF_TTL_SEC, no matter how many tabs ask. Both
caches are single-flight — configured() via TTLCache.get_or_set, status()
via _BUILD_LOCK (see status): a wave of pollers meeting an expired entry
runs the probe once, the rest wait and reuse the result. The
state is read from the PLAIN `wg show` text — this rig's wg-tools
(v1.0.20250521) refuses the `json` argument outright. Handshake ages come
from the machine-readable `wg show <iface> latest-handshakes` dump
(<pubkey>\\t<unix-epoch>, stable for years); the plain view's human
durations («1 minute, 23 seconds ago», «Never») are only the fallback.

Channel state, not just interface state: a wg interface with a stale or
missing handshake is configured and up but not carrying traffic, and the
toggle says so.
"""
import os
import re
import subprocess
import threading
import time

import config
from collectors._util import TTLCache

# The whole toggle operation (read state -> wg-quick -> invalidate the cache
# -> build a fresh status) runs under this lock: without it two parallel
# toggles race for the state and the second wg-quick fails with "already
# exists".
_ACTION_LOCK = threading.Lock()
# Serializes status builds against status invalidation. TTLCache.invalidate
# drops the key's lock, so a build already in flight would land its value
# right after set_up invalidated — the next poll would then serve the
# pre-toggle state for a whole TTL. Every build write and every invalidation
# goes through this lock, so a stale build always finishes before the
# invalidation acquires it and its value is discarded. Not _ACTION_LOCK:
# set_up holds that one while calling status(), and reusing it would
# deadlock the toggle against itself.
_BUILD_LOCK = threading.Lock()
_TTL_SEC = 15.0        # status cache; also caps the sudo spawns per minute
_CONF_TTL_SEC = 60.0   # configured() changes on a human timescale


class _StampCache(TTLCache):
    """TTLCache with the small legacy dict surface.

    ``update(ts=0.0, ...)`` empties the cache and ``["ts"]`` reports when
    the entry was last stored — callers reset and read the stamp through
    these. ``set`` stamps after the value exists (get_or_set calls it only
    once the factory returned): the stamp must never predate the probe.
    """

    def __init__(self, ttl: float):
        super().__init__(ttl)
        self._last_ts = 0.0

    def set(self, key, value, ttl=None):
        result = super().set(key, value, ttl)
        self._last_ts = self._clock()
        return result

    def update(self, ts=0.0, **_ignored):
        """Legacy reset only: ``update(ts=0.0, val=None)`` empties the cache."""
        self.clear()
        self._last_ts = float(ts) if ts is not None else self._clock()

    def __getitem__(self, key):
        if key == "ts":
            return self._last_ts
        raise KeyError(key)


_CACHE = _StampCache(_TTL_SEC)
_CONF_CACHE = _StampCache(_CONF_TTL_SEC)
# one entry per cache: the last status build, the last configured() answer
_STATUS_KEY = "status"
_CONF_KEY = "configured"

_UNITS = {"B": 1.0, "KiB": 2**10, "MiB": 2**20, "GiB": 2**30}

# The interface name before it goes into wg/wg-quick: shell=False guards
# against injection, but a name starting with «-» wg parses as one of its
# own flags (`wg show -x`), and spaces/metacharacters wg refuses outright.
# Checked explicitly, with a clear error message.
_IFACE_RE = re.compile(r"[A-Za-z0-9_.-]+")


class VpnProbeError(RuntimeError):
    """The WireGuard state could not be determined.

    Distinct from a known-down interface (``_show()`` returns None): a
    missing wg binary, a wedged sudo, a timeout or output that no longer
    looks like `wg show` must never be read as "down" by a toggle, because
    an idempotent down over an unknown state would report success without
    doing anything.
    """


# `wg show <iface>` exits non-zero both for a genuinely absent/down interface
# and for a probe that never reached it. These messages mean the former; an
# empty or different stderr is a probe failure.
_DOWN_MARKERS = (
    "not running",
    "does not exist",
    "no such device",
    "no such interface",
    "cannot find device",
    "is not up",
)


def _down_detail(detail: str) -> bool:
    low = detail.lower()
    return any(marker in low for marker in _DOWN_MARKERS)


def _checked_iface() -> str:
    """config.VPN_IFACE, validated before it goes into a subprocess.

    Only [A-Za-z0-9_.-]+ is allowed and the name must not start with «-».
    The error carries a clear message: set_up delivers it to the UI (502),
    while the status poll degrades silently to "not configured" on an
    invalid name (the button does not appear for such a name anyway)."""
    iface = config.VPN_IFACE
    if not _IFACE_RE.fullmatch(iface) or iface.startswith("-"):
        raise RuntimeError(
            f"invalid VPN interface name {iface!r}: allowed characters are "
            f"A-Z a-z 0-9 _ . - and the name must not start with '-'")
    return iface


def _conf_path() -> str:
    return os.path.join(config.VPN_CONF_DIR, config.VPN_IFACE + ".conf")


def _mib(token: str) -> float | None:
    """«5.06 KiB» -> MiB float; None on anything unexpected."""
    parts = token.split()
    if len(parts) != 2:
        return None
    try:
        return float(parts[0].replace(",", "")) * _UNITS.get(parts[1], 1.0) / 2**20
    except ValueError:
        return None


# Components of the human-readable plain-view duration: wg prints them
# comma-separated («1 minute, 23 seconds ago») and drops zero components.
_HS_COMPONENT_RE = re.compile(r"(\d+)\s+(second|minute|hour|day)s?\b",
                              re.IGNORECASE)
_HS_UNIT_SEC = {"second": 1.0, "minute": 60.0, "hour": 3600.0, "day": 86400.0}


def _parse_handshake_age(text: str) -> float | None:
    """Human-readable plain-view duration -> age in seconds.

    «1 minute, 23 seconds ago» -> 83.0; «Never» (a peer without a
    handshake) and unrecognized text -> None. Fallback path: the primary
    one is the dump mode with unix epochs (_latest_handshakes_dump)."""
    t = text.strip().rstrip(".")
    if not t or t.lower().startswith("never"):
        return None
    total = 0.0
    found = False
    for m in _HS_COMPONENT_RE.finditer(t):
        total += int(m.group(1)) * _HS_UNIT_SEC[m.group(2).lower()]
        found = True
    return total if found else None


def _parse_handshakes_dump(text: str) -> dict[str, int] | None:
    """Output of `wg show <iface> latest-handshakes` -> {public_key: epoch}.

    Format: `<public-key>\\t<unix-epoch>` per line; 0 (or a missing peer)
    means "never". Broken lines are skipped. Output with text and zero
    parsed lines is not "no peers" but the wrong format (a wg-tools
    change): None, and the caller falls back to the plain parsing. Empty
    output (no peer at all) is {}: no handshakes."""
    out: dict[str, int] = {}
    seen_text = False
    for line in text.splitlines():
        if line.strip():
            seen_text = True
        parts = line.split()
        if len(parts) < 2:
            continue
        try:
            out[parts[0]] = int(parts[1])
        except ValueError:
            continue
    if not out and seen_text:
        return None
    return out


def _latest_handshakes_dump() -> dict[str, int] | None:
    """Handshake dump mode: `<public-key>\\t<unix-epoch>` per peer.

    This output has been stable for years and does not depend on the
    plain view's human-readable formatting — the primary source for
    handshake_age_s. None when the interface is down or wg is unavailable:
    the caller falls back to the plain parsing."""
    try:
        name = _checked_iface()
    except RuntimeError:
        return None
    try:
        r = subprocess.run(
            ["sudo", "-n", "wg", "show", name, "latest-handshakes"],
            capture_output=True, text=True, timeout=5,
        )
    except Exception:  # noqa: BLE001 - a wedged sudo must not raise here
        return None
    if r.returncode != 0:
        return None
    return _parse_handshakes_dump(r.stdout)


def _show() -> dict | None:
    """Plain `wg show <iface>`, parsed; None when the interface is known
    down, VpnProbeError when its state cannot be determined.

    This wg-tools build has no `json` argument, hence the text. A non-zero
    exit is classified: wg's "interface is not running"/"No such device"
    answers are a known down state, while a missing wg binary, a sudo/timeout
    failure, an unexpected exit or output without an ``interface:`` line is a
    probe failure — the caller must not treat it as down.

    Handshakes here are only the fallback: the plain output carries a
    human-readable duration, parsed by _parse_handshake_age; the primary
    source (unix epochs) is the dump mode in _latest_handshakes_dump()."""
    try:
        name = _checked_iface()
    except RuntimeError:
        return None  # invalid name: nothing to poll, the status degrades
    try:
        r = subprocess.run(
            ["sudo", "-n", "wg", "show", name],
            capture_output=True, text=True, timeout=5,
        )
    except Exception as exc:  # noqa: BLE001 - a wedged sudo/wg is a probe failure
        raise VpnProbeError(f"wg show {name} failed: {exc}") from exc
    if r.returncode != 0:
        detail = (r.stderr or r.stdout or "").strip()
        if _down_detail(detail):
            return None
        raise VpnProbeError(
            f"wg show {name} failed (exit {r.returncode}): "
            f"{detail[:300] or 'no output'}")
    peers: list[dict] = []
    cur: dict | None = None
    iface = None
    for line in r.stdout.splitlines():
        s = line.strip()
        if s.startswith("interface:"):
            iface = s.split(":", 1)[1].strip()
        elif s.startswith("peer:"):
            cur = {"public_key": s.split(":", 1)[1].strip()}
            peers.append(cur)
        elif cur is None:
            continue
        elif s.startswith("latest handshake:"):
            cur["handshake_age_s"] = _parse_handshake_age(
                s.split(":", 1)[1].strip())
        elif s.startswith("endpoint:"):
            cur["endpoint"] = s.split(":", 1)[1].strip()
        elif s.startswith("transfer:"):
            rest = s.split(":", 1)[1].strip()
            rx, _, tx = rest.partition(" received,")
            cur["transfer_rx"] = _mib(rx.strip())
            cur["transfer_tx"] = _mib(tx.strip().removesuffix(" sent").strip())
    if iface is None:
        raise VpnProbeError(
            f"wg show {name}: output has no interface line")
    return {"interface": iface, "peers": peers}


def _probe_configured(path: str) -> bool:
    """The cached configured() factory: sudo `test -f` on the conf path.

    A spawn failure is a False like any other failure — and it is cached
    for the ttl."""
    try:
        r = subprocess.run(["sudo", "-n", "test", "-f", path],
                           capture_output=True, timeout=5)
        return r.returncode == 0
    except Exception:  # noqa: BLE001 - no sudo: no button, not an error
        return False


def configured() -> bool:
    """A wg-quick config for the interface exists: the button's precondition.

    /etc/wireguard is commonly root-only (700), where the backend user
    cannot stat inside at all — a plain isfile would then hide the button
    on a perfectly configured rig, so fall back to asking root. The sudo
    fallback logs itself in the journal, hence the cache."""
    path = _conf_path()
    if os.path.isfile(path):
        return True
    # Single-flight: a wave of pollers meeting the expired cache runs the
    # sudo probe once — the rest wait on the key's lock instead of spawning
    # their own. The stamp lands after the probe: get_or_set stores only
    # once the factory returned. The ttl is read from the module global on
    # every call, so the knob stays patchable.
    return bool(_CONF_CACHE.get_or_set(
        _CONF_KEY, lambda: _probe_configured(path), ttl=_CONF_TTL_SEC))


def status() -> dict:
    """The channel state the button renders; cached for _TTL_SEC.

    Serialized under _BUILD_LOCK rather than TTLCache.get_or_set: invalidate
    drops the per-key lock, so a get_or_set build already in flight would
    land its (pre-toggle) value right after set_up invalidated the entry, and
    the next poll would serve that stale state for a whole TTL. The lock plus
    the re-check below keep the single-flight property (a wave of cold-cache
    pollers runs the build once; the rest re-check and reuse it) while making
    an invalidation wait for the in-flight build instead of racing it. The ttl
    is read from the module global on every call so the knob stays patchable.
    Callers get their own copy."""
    hit = _CACHE.get(_STATUS_KEY)
    if hit is not None:
        return dict(hit)
    with _BUILD_LOCK:
        hit = _CACHE.get(_STATUS_KEY)
        if hit is not None:
            return dict(hit)
        out = _build_status()
        _CACHE.set(_STATUS_KEY, out, ttl=_TTL_SEC)
        return dict(out)


def _invalidate_status() -> None:
    """Drop the cached status, waiting for any in-flight build first.

    Called from set_up right after wg-quick: taking _BUILD_LOCK guarantees a
    concurrent status() build has already finished (and its value is about to
    be discarded) rather than landing a stale pre-toggle value after this
    invalidation."""
    with _BUILD_LOCK:
        _CACHE.invalidate(_STATUS_KEY)


def _build_status(strict: bool = False) -> dict:
    """The uncached status build — the get_or_set factory.

    ``strict`` is for the toggle's post-action read: a probe failure raises
    instead of degrading to the down-looking payload, so set_up never reports
    success while the resulting state is unknown. The regular poll keeps the
    graceful degrade (the UI must not 500 when wg/sudo breaks)."""
    out = {
        "configured": configured(),
        "iface": config.VPN_IFACE,
        "up": False,
        "handshake_age_s": None,
        "rx_mib": None,
        "tx_mib": None,
        "endpoint": None,
    }
    if out["configured"]:
        try:
            data = _show()
        except VpnProbeError:
            if strict:
                raise
            data = None
        if data is not None:
            peers = data["peers"]
            out["up"] = True
            # the primary handshake source is the dump mode (unix epochs,
            # a format stable for years); the plain peer age is the fallback.
            dump = _latest_handshakes_dump()
            if dump is not None:
                ages = [max(0.0, time.time() - epoch)
                        for epoch in dump.values() if epoch > 0]
            else:
                ages = [p["handshake_age_s"] for p in peers
                        if isinstance(p.get("handshake_age_s"), (int, float))]
            out["handshake_age_s"] = round(min(ages), 1) if ages else None
            rx = [p["transfer_rx"] for p in peers
                  if isinstance(p.get("transfer_rx"), (int, float))]
            tx = [p["transfer_tx"] for p in peers
                  if isinstance(p.get("transfer_tx"), (int, float))]
            out["rx_mib"] = round(sum(rx), 1) if rx else None
            out["tx_mib"] = round(sum(tx), 1) if tx else None
            out["endpoint"] = next((p["endpoint"] for p in peers
                                    if p.get("endpoint")), None)
    return out


def _status_after_action() -> dict:
    """Fresh status for a completed toggle, cached and strict.

    The cache is replaced under _BUILD_LOCK so a concurrent poll cannot serve
    the pre-toggle state; a probe failure propagates instead of returning a
    down-looking payload the app would wrap as a successful toggle."""
    with _BUILD_LOCK:
        _CACHE.invalidate(_STATUS_KEY)
        out = _build_status(strict=True)
        _CACHE.set(_STATUS_KEY, out, ttl=_TTL_SEC)
        return dict(out)


def fake_status(up: bool = False, configured: bool = True) -> dict:
    """Synthetic status for fake mode: no wg/wg-quick call is made.

    The shape is the regular status payload, so the API contract and the UI
    stay identical; only the values are synthetic."""
    return {
        "configured": bool(configured),
        "iface": config.VPN_IFACE,
        "up": bool(up),
        "handshake_age_s": None,
        "rx_mib": None,
        "tx_mib": None,
        "endpoint": None,
    }


def set_up(up: bool) -> dict:
    """wg-quick up/down on the interface; returns the fresh status.

    Idempotent: up over an already-up interface (or down over a down one)
    is a success with the current status — wg-quick itself would fail with
    «already exists» / «does not exist», and a failed toggle in the UI
    reads as a broken button.

    The whole operation runs under _ACTION_LOCK: the cache alone does not
    exclude parallelism (single-flight deduplicates only a miss of one
    key)."""
    iface = _checked_iface()
    with _ACTION_LOCK:
        if not configured():
            raise RuntimeError(f"interface {iface} is not configured")
        # Unknown state is not down: a probe failure aborts the toggle, so a
        # down request cannot return an idempotent "success" without ever
        # reaching wg-quick.
        already = _show() is not None
        if (up and already) or (not up and not already):
            return _status_after_action()
        r = subprocess.run(
            ["sudo", "-n", "wg-quick", "up" if up else "down", iface],
            capture_output=True, text=True, timeout=30,
        )
        if r.returncode != 0:
            raise RuntimeError((r.stderr or r.stdout or "wg-quick failed").strip()[:300])
        return _status_after_action()