"""Network collector: /proc/net/dev deltas -> rx/tx MiB/s summed over interfaces.

Only physical interfaces are counted. Virtual plumbing — container veths,
docker/libvirt bridges, VM taps, wireguard/vpn devices — carries the very same
frames the physical NIC already counts, so summing it alongside the real NIC
doubles the traffic on a container/VPN host. The primary signal is sysfs
(`/sys/class/net/<if>/device` exists only for a device-backed NIC); the prefix
filter stays as the fallback for a host where that link is unavailable.
"""
import math
import os
import re
import time

import config

_SYSFS_NET = "/sys/class/net"

# `_PREV` is shared state: two collectors never run concurrently, because
# collectors.collect_snapshot() holds one lock around the whole tick.
_PREV = {"ts": 0.0, "rx": 0, "tx": 0}

# Fallback filter, prefix matched: `br0` is a bridge (a literal "br-" never
# matched it), `bond0` aggregates slaves that are already counted, `wg0` is a
# tunnel over the physical NIC, `vnet9` is a VM tap, `tap*`/`tun*` are tunnels.
_SKIP = re.compile(
    r"^(?:lo|veth|br[-0-9]|docker|virbr|tap|tun|vnet|wg\d+|bond|vpn|cni|kube|"
    r"ifb|dummy|nb-)")

# Shortest interval two samples may be divided by: two calls a few
# microseconds apart turn a small counter delta into a huge rate, and a zero dt
# divides by zero. Below the floor the rate stays 0 and the baseline is kept,
# so the next tick measures over the real gap.
_MIN_DT = 0.05


def _is_physical(iface: str) -> bool:
    """Device-backed NIC (PCI/USB parent in sysfs); bridges and tunnels have none."""
    return os.path.exists(os.path.join(_SYSFS_NET, iface, "device"))


def _read_netdev(path="/proc/net/dev"):
    """(rx_bytes, tx_bytes) summed over the interfaces worth counting."""
    rows = []
    with open(path) as f:
        for line in f.readlines()[2:]:
            iface, _, rest = line.partition(":")
            iface = iface.strip()
            if not iface:
                continue
            parts = rest.split()
            # rx bytes = field 10 of the kernel line (index 0 after the colon),
            # tx bytes = field 18; a short/wrapped line is not a counter
            if len(parts) < 9:
                continue
            try:
                rows.append((iface, int(parts[0]), int(parts[8])))
            except ValueError:
                continue
    # the name filter always applies: on a hybrid host (physical NIC plus
    # docker/vnet/tap bridges with a device link) the sysfs check alone would
    # sum container traffic into the link
    physical = [row for row in rows
                if _is_physical(row[0]) and not _SKIP.match(row[0])]
    # no device link at all (container, unmounted sysfs): fall back to the
    # name filter, which is then the only signal left
    kept = physical or [row for row in rows if not _SKIP.match(row[0])]
    return sum(r for _, r, _ in kept), sum(t for _, _, t in kept)


def _fake():
    t = time.time()
    return {
        "rx_mib_s": round(0.5 + 2.0 * (0.5 + 0.5 * math.sin(t / 11.0)), 2),
        "tx_mib_s": round(0.2 + 0.8 * (0.5 + 0.5 * math.sin(t / 17.0)), 2),
    }


def collect() -> dict:
    if config.FAKE:
        return _fake()  # synthetic: dev/CI only
    try:
        rx, tx = _read_netdev()
    except (OSError, ValueError):
        # no reading: 0 rate, and _PREV is left untouched so the next tick
        # measures from the last good sample
        return {"rx_mib_s": 0.0, "tx_mib_s": 0.0}
    now = time.monotonic()
    if not _PREV["ts"]:
        # first sample: establish the baseline, no rate yet. Without this
        # branch _PREV["ts"] stays 0.0 forever and every tick returns early
        # below — the real-mode net block would read zero traffic for the
        # lifetime of the service (the smoke runs in fake mode and missed it)
        _PREV.update(ts=now, rx=rx, tx=tx)
        return {"rx_mib_s": 0.0, "tx_mib_s": 0.0}
    dt = now - _PREV["ts"]
    if dt < _MIN_DT:
        # duplicate tick: no delta, and the baseline stays where it was so
        # the next tick averages over the gap
        return {"rx_mib_s": 0.0, "tx_mib_s": 0.0}
    result = {
        "rx_mib_s": round(max(0.0, (rx - _PREV["rx"]) / dt / 1048576.0), 2),
        "tx_mib_s": round(max(0.0, (tx - _PREV["tx"]) / dt / 1048576.0), 2),
    }
    _PREV.update(ts=now, rx=rx, tx=tx)
    return result
