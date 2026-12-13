"""WireGuard channel state and toggle for the dashboard button.

The backend runs on the rig with passwordless sudo, so the button drives
wg-quick locally for the interface named by RIG_WEB_VPN_IFACE (default wg0);
the config directory is RIG_WEB_VPN_CONF_DIR (default /etc/wireguard). The
button only exists where the interface is configured — a machine without
WireGuard shows no control rather than a dead one.

Every sudo invocation leaves a line in the journal (sudo logs itself), so
the status poll is throttled two ways: the payload is cached for _TTL_SEC
and `configured()` for _CONF_TTL_SEC, no matter how many tabs ask. The
state is read from the PLAIN `wg show` text — this rig's wg-tools
(v1.0.20250521) refuses the `json` argument outright.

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

_LOCK = threading.Lock()
_TTL_SEC = 15.0        # status cache; also caps the sudo spawns per minute
_CONF_TTL_SEC = 60.0   # configured() changes on a human timescale
_CACHE: dict = {"ts": 0.0, "data": None}
_CONF_CACHE: dict = {"ts": 0.0, "val": None}

_UNITS = {"B": 1.0, "KiB": 2**10, "MiB": 2**20, "GiB": 2**30}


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


def configured() -> bool:
    """A wg-quick config for the interface exists: the button's precondition.

    /etc/wireguard is commonly root-only (700), where the backend user
    cannot stat inside at all — a plain isfile would then hide the button
    on a perfectly configured rig, so fall back to asking root. The sudo
    fallback logs itself in the journal, hence the cache."""
    path = _conf_path()
    if os.path.isfile(path):
        return True
    now = time.monotonic()
    with _LOCK:
        if (_CONF_CACHE["val"] is not None
                and now - _CONF_CACHE["ts"] < _CONF_TTL_SEC):
            return bool(_CONF_CACHE["val"])
    try:
        r = subprocess.run(["sudo", "-n", "test", "-f", path],
                           capture_output=True, timeout=5)
        val = r.returncode == 0
    except Exception:  # noqa: BLE001 - no sudo: no button, not an error
        val = False
    with _LOCK:
        _CONF_CACHE.update(ts=now, val=val)
    return val


def _show() -> dict | None:
    """Plain `wg show <iface>`, parsed; None when the interface is down or
    wg is unavailable (a missing interface and a down one answer the same
    way). This wg-tools build has no `json` argument, hence the text."""
    try:
        r = subprocess.run(
            ["sudo", "-n", "wg", "show", config.VPN_IFACE],
            capture_output=True, text=True, timeout=5,
        )
    except Exception:  # noqa: BLE001 - a wedged sudo must not raise here
        return None
    if r.returncode != 0:
        return None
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
        elif s.startswith("latest handshakes:"):
            try:
                cur["latest_handshake"] = float(s.split(":", 1)[1])
            except ValueError:
                pass
        elif s.startswith("endpoint:"):
            cur["endpoint"] = s.split(":", 1)[1].strip()
        elif s.startswith("transfer:"):
            rest = s.split(":", 1)[1].strip()
            rx, _, tx = rest.partition(" received,")
            cur["transfer_rx"] = _mib(rx.strip())
            cur["transfer_tx"] = _mib(tx.strip().removesuffix(" sent").strip())
    if iface is None:
        return None
    return {"interface": iface, "peers": peers}


def status() -> dict:
    """The channel state the button renders; cached for _TTL_SEC."""
    with _LOCK:
        if _CACHE["data"] is not None and time.monotonic() - _CACHE["ts"] < _TTL_SEC:
            return dict(_CACHE["data"])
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
        data = _show()
        if data is not None:
            peers = data["peers"]
            out["up"] = True
            ages = [time.time() - p["latest_handshake"] for p in peers
                    if isinstance(p.get("latest_handshake"), (int, float))
                    and p["latest_handshake"] > 0]
            out["handshake_age_s"] = round(min(ages), 1) if ages else None
            rx = [p["transfer_rx"] for p in peers
                  if isinstance(p.get("transfer_rx"), (int, float))]
            tx = [p["transfer_tx"] for p in peers
                  if isinstance(p.get("transfer_tx"), (int, float))]
            out["rx_mib"] = round(sum(rx), 1) if rx else None
            out["tx_mib"] = round(sum(tx), 1) if tx else None
            out["endpoint"] = next((p["endpoint"] for p in peers
                                    if p.get("endpoint")), None)
    with _LOCK:
        _CACHE.update(ts=time.monotonic(), data=out)
    return dict(out)


def set_up(up: bool) -> dict:
    """wg-quick up/down on the interface; returns the fresh status.

    Idempotent: up over an already-up interface (or down over a down one)
    is a success with the current status — wg-quick itself would fail with
    «already exists» / «does not exist», and a failed toggle in the UI
    reads as a broken button."""
    if not configured():
        raise RuntimeError(f"интерфейс {config.VPN_IFACE} не сконфигурирован")
    already = _show() is not None
    if (up and already) or (not up and not already):
        with _LOCK:
            _CACHE.update(ts=0.0, data=None)
        return status()
    r = subprocess.run(
        ["sudo", "-n", "wg-quick", "up" if up else "down", config.VPN_IFACE],
        capture_output=True, text=True, timeout=30,
    )
    if r.returncode != 0:
        raise RuntimeError((r.stderr or r.stdout or "wg-quick failed").strip()[:300])
    with _LOCK:
        _CACHE.update(ts=0.0, data=None)
    return status()