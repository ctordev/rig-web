"""CPU collector: loadavg from /proc/loadavg + per-core percent via psutil."""
import time

import psutil

import config

# hwmon chips that report the CPU package temperature, in preference order
# (AMD k10temp with Tctl/Tdie first, then Intel coretemp Package id, then the
# generic ones); a chip's unlabelled reading is the last resort
_TEMP_CHIPS = ("k10temp", "zenpower", "coretemp", "cpu_thermal", "acpitz")
_TEMP_LABELS = ("Tctl", "Tctl/Tdie", "Tdie", "Package id 0", "Physical id 0")


def _read_loadavg():
    with open("/proc/loadavg") as f:
        parts = f.read().split()
    return float(parts[0]), float(parts[1]), float(parts[2])


def _cpu_temp():
    """CPU package temperature in °C, or None when the host has no sensor."""
    try:
        chips = psutil.sensors_temperatures()
    except (AttributeError, OSError, RuntimeError):
        return None
    for want_label in (True, False):
        for chip in _TEMP_CHIPS:
            for e in chips.get(chip) or []:
                if e.current and (e.label in _TEMP_LABELS) == want_label:
                    return round(e.current, 1)
    return None


def _fake():
    import math
    t = time.time()
    base = 4.0 + 3.0 * math.sin(t / 17.0)
    cores = []
    for i in range(psutil.cpu_count(logical=True) or 2):
        cores.append(round(max(0.0, base + 25.0 * math.sin(t / 5.0 + i * 0.7)), 1))
    return {
        "load1": round(2.5 + 1.5 * math.sin(t / 31.0), 2),
        "load5": round(2.0 + 1.2 * math.sin(t / 47.0), 2),
        "load15": round(1.7 + 0.9 * math.sin(t / 61.0), 2),
        "cores_pct": cores,
        "temp_c": round(44.0 + 6.0 * abs(math.sin(t / 23.0)), 1),
    }


def collect() -> dict:
    if config.FAKE:
        return _fake()  # synthetic: dev/CI only
    try:
        load1, load5, load15 = _read_loadavg()
        return {
            "load1": load1,
            "load5": load5,
            "load15": load15,
            "cores_pct": psutil.cpu_percent(percpu=True),
            "temp_c": _cpu_temp(),
        }
    except Exception:
        # no reading: neutral, never the synthetic profile
        return {"load1": 0.0, "load5": 0.0, "load15": 0.0,
                "cores_pct": [], "temp_c": None}
