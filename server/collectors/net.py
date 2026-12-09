"""Network collector: /proc/net/dev deltas -> rx/tx MiB/s summed over interfaces."""
import math
import time

import config

_PREV = {"ts": 0.0, "rx": 0, "tx": 0}
# Virtual plumbing: container veths, docker/libvirt bridges and VM taps carry
# the very same frames the physical NIC already counts, so summing them
# alongside the real interfaces would double the traffic on a container host
_SKIP = ("lo", "veth", "br-", "docker", "virbr", "tap", "tun", "cni", "kube")


def _read_netdev():
    rx = tx = 0
    with open("/proc/net/dev") as f:
        for line in f.readlines()[2:]:
            iface, _, rest = line.partition(":")
            iface = iface.strip()
            if iface.startswith(_SKIP) or ":" in iface:
                continue
            parts = rest.split()
            if len(parts) < 9:
                continue
            rx += int(parts[0])
            tx += int(parts[8])
    return rx, tx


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
        now = time.monotonic()
        rx, tx = _read_netdev()
        result = {"rx_mib_s": 0.0, "tx_mib_s": 0.0}
        if _PREV["ts"]:
            dt = now - _PREV["ts"]
            if dt > 0:
                result["rx_mib_s"] = round(max(0.0, (rx - _PREV["rx"]) / dt / 1048576.0), 2)
                result["tx_mib_s"] = round(max(0.0, (tx - _PREV["tx"]) / dt / 1048576.0), 2)
        _PREV.update(ts=now, rx=rx, tx=tx)
        return result
    except Exception:
        # no reading: 0 rate, and _PREV is left untouched so the next tick
        # measures from the last good sample; real mode never returns fake
        return {"rx_mib_s": 0.0, "tx_mib_s": 0.0}
