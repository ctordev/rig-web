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

from ._util import RateTracker, TTLCache

_SYSFS_NET = "/sys/class/net"

# Shortest interval two samples may be divided by: two calls a few
# microseconds apart turn a small counter delta into a huge rate, and a zero dt
# divides by zero. Below the floor the rate stays 0 and the baseline is kept,
# so the next tick measures over the real gap.
_MIN_DT = 0.05
# Per-interface baselines: the first sample of a new NIC only establishes its
# baseline, and a NIC that vanished is forgotten instead of producing a
# negative/huge delta when the aggregate is compared.
_RATE = RateTracker(min_dt=_MIN_DT)

# Fallback filter, prefix matched: `br0` is a bridge (a literal "br-" never
# matched it), `bond0` aggregates slaves that are already counted, `wg0` is a
# tunnel over the physical NIC, `vnet9` is a VM tap, `tap*`/`tun*` are tunnels.
_SKIP = re.compile(
    r"^(?:lo|veth|br[-0-9]|docker|virbr|tap|tun|vnet|wg\d+|bond|vpn|cni|kube|"
    r"ifb|dummy|nb-)")

# The physical-NIC classification is stable for minutes; sysfs is not walked
# twice a second.  The key includes the complete interface-name set, so a
# hotplug changes the key and is picked up immediately (as a baseline only).
_IFACE_CACHE_SEC = 45.0
_IFACE_CACHE = TTLCache(_IFACE_CACHE_SEC)
_MISSING = object()


def _is_physical(iface: str) -> bool:
    """Device-backed NIC (PCI/USB parent in sysfs); bridges and tunnels have none."""
    return os.path.exists(os.path.join(_SYSFS_NET, iface, "device"))


def _read_netdev_rows(path="/proc/net/dev") -> list[tuple[str, int, int]]:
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
    return rows


def _selected_ifaces(rows: list[tuple[str, int, int]], path: str) -> list[str]:
    """Names worth counting, with the physical-NIC classification cached."""
    all_names = tuple(sorted({iface for iface, _, _ in rows}))
    if not all_names:
        return []
    key = (path, all_names)
    cached = _IFACE_CACHE.get(key, _MISSING)
    if cached is not _MISSING:
        return list(cached)
    # the name filter always applies: on a hybrid host (physical NIC plus
    # docker/vnet/tap bridges with a device link) the sysfs check alone would
    # sum container traffic into the link
    physical = [iface for iface, _, _ in rows
                if _is_physical(iface) and not _SKIP.match(iface)]
    # no device link at all (container, unmounted sysfs): fall back to the
    # name filter, which is then the only signal left
    #
    # Portability note (known, left as is): a VLAN sub-interface (eth0.100)
    # ALSO carries a device link to the parent NIC and matches no _SKIP
    # prefix, so on a VLAN-tagged host the parent and its VLANs are counted
    # together and the link traffic is double-counted. The rig has no VLANs;
    # filtering "<iface>.<vlan-id>" by name would risk dropping legitimate
    # interface names, so the trade stays here until a real host needs it.
    kept = physical or [iface for iface, _, _ in rows if not _SKIP.match(iface)]
    _IFACE_CACHE.set(key, kept)
    return list(kept)


def _read_netdev_by_iface(path="/proc/net/dev") -> dict[str, tuple[int, int]]:
    """{iface: (rx_bytes, tx_bytes)} for the interfaces worth counting."""
    rows = _read_netdev_rows(path)
    selected = set(_selected_ifaces(rows, path))
    return {iface: (rx, tx) for iface, rx, tx in rows if iface in selected}


def _read_netdev(path="/proc/net/dev"):
    """(rx_bytes, tx_bytes) summed over the interfaces worth counting."""
    counters = _read_netdev_by_iface(path)
    return (sum(rx for rx, _ in counters.values()),
            sum(tx for _, tx in counters.values()))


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
        counters = _read_netdev_by_iface()
    except Exception:  # noqa: BLE001 - no reading, keep the last baseline
        # no reading: 0 rate, and the tracker is left untouched so the next
        # tick measures from the last good sample
        return {"rx_mib_s": 0.0, "tx_mib_s": 0.0}
    now = time.monotonic()
    try:
        rates = _RATE.update(counters, now=now)
    except Exception:  # noqa: BLE001 - malformed counters: no rate this tick
        return {"rx_mib_s": 0.0, "tx_mib_s": 0.0}
    if not rates:
        # first sample (or a duplicate tick): baselines only, no rate
        result = {"rx_mib_s": 0.0, "tx_mib_s": 0.0}
    else:
        # sum only keys that had a baseline: a hotplugged NIC contributes no
        # full-counter spike, and a removed one cannot subtract from the sum
        result = {
            "rx_mib_s": round(sum(max(0.0, v[0]) for v in rates.values()) / 1048576.0, 2),
            "tx_mib_s": round(sum(max(0.0, v[1]) for v in rates.values()) / 1048576.0, 2),
        }
    return result