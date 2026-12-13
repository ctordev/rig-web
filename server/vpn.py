"""WireGuard channel state and toggle for the dashboard button.

The backend runs on the rig with passwordless sudo, so the button drives
wg-quick locally for the interface named by RIG_WEB_VPN_IFACE (default wg0);
the config directory is RIG_WEB_VPN_CONF_DIR (default /etc/wireguard). The
button only exists where the interface is configured — a machine without
WireGuard shows no control rather than a dead one. `wg show` costs a sudo
spawn, so its answer is cached for a few seconds while the dashboard polls.

Channel state, not just interface state: a wg interface with a stale handshake
is configured and up but not carrying traffic, and the button says so.
"""
import json
import os
import subprocess
import threading
import time

import config

_LOCK = threading.Lock()
_TTL_SEC = 4.0
_CACHE: dict = {"ts": 0.0, "data": None}


def _conf_path() -> str:
    return os.path.join(config.VPN_CONF_DIR, config.VPN_IFACE + ".conf")


def configured() -> bool:
    """A wg-quick config for the interface exists: the button's precondition.

    /etc/wireguard is commonly root-only (700), where the backend user
    cannot stat inside at all — a plain isfile would then hide the button
    on a perfectly configured rig, so fall back to asking root."""
    path = _conf_path()
    if os.path.isfile(path):
        return True
    try:
        r = subprocess.run(["sudo", "-n", "test", "-f", path],
                           capture_output=True, timeout=5)
    except Exception:  # noqa: BLE001 - no sudo: no button, not an error
        return False
    return r.returncode == 0


def _show() -> dict | None:
    """`wg show <iface> json`; None when the interface is down or wg is
    unavailable (a missing interface and a down one answer the same way)."""
    try:
        r = subprocess.run(
            ["sudo", "-n", "wg", "show", config.VPN_IFACE, "json"],
            capture_output=True, text=True, timeout=5,
        )
    except Exception:  # noqa: BLE001 - a wedged sudo must not raise here
        return None
    if r.returncode != 0:
        return None
    try:
        data = json.loads(r.stdout)
    except ValueError:
        return None
    return data if isinstance(data, dict) else None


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
            peers = [p for p in (data.get("peers") or []) if isinstance(p, dict)]
            out["up"] = True
            ages = [time.time() - p["latest_handshake"] for p in peers
                    if isinstance(p.get("latest_handshake"), (int, float))
                    and p["latest_handshake"] > 0]
            out["handshake_age_s"] = round(min(ages), 1) if ages else None
            out["rx_mib"] = round(
                sum(p.get("transfer_rx") or 0 for p in peers) / 2**20, 1)
            out["tx_mib"] = round(
                sum(p.get("transfer_tx") or 0 for p in peers) / 2**20, 1)
            out["endpoint"] = next((p["endpoint"] for p in peers
                                    if p.get("endpoint")), None)
    with _LOCK:
        _CACHE.update(ts=time.monotonic(), data=out)
    return dict(out)


def set_up(up: bool) -> dict:
    """wg-quick up/down on the interface; returns the fresh status.
    Raises on a missing config or a failing wg-quick."""
    if not configured():
        raise RuntimeError(f"интерфейс {config.VPN_IFACE} не сконфигурирован")
    r = subprocess.run(
        ["sudo", "-n", "wg-quick", "up" if up else "down", config.VPN_IFACE],
        capture_output=True, text=True, timeout=30,
    )
    if r.returncode != 0:
        raise RuntimeError((r.stderr or r.stdout or "wg-quick failed").strip()[:300])
    with _LOCK:
        _CACHE.update(ts=0.0, data=None)
    return status()