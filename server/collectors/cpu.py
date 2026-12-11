"""CPU collector: loadavg from /proc/loadavg + per-core percent via psutil."""
import time

import psutil

import config

from ._util import TTLCache

# hwmon chips that report the CPU package temperature, in preference order
# (AMD k10temp with Tctl/Tdie first, then Intel coretemp Package id, then the
# generic ones); a chip's unlabelled reading is the last resort.
# acpitz is deliberately NOT in the list: on this board class its "CPU zone"
# reports a fictional 27-30 °C from a dead sensor and used to win whenever
# k10temp was missing, so the dashboard showed a cool CPU under load.
_TEMP_CHIPS = ("k10temp", "zenpower", "coretemp", "cpu_thermal")
_TEMP_LABELS = ("Tctl", "Tctl/Tdie", "Tdie", "Package id 0", "Physical id 0")

# The rig is an EPYC 7413: 24 cores / 48 threads. Fake mode draws a grid of
# rig cores, not of whatever machine renders the UI (a 16-thread workstation
# made the fake dashboard look nothing like production).
_FAKE_CORES = 48

# sensors_temperatures() walks hwmon and can be comparatively expensive; the
# hub asks at 2 Hz while a temperature changes on a seconds scale. Cache the
# selected reading (including None) briefly, so a dead sensor is not re-probed
# on every tick.
_TEMP_CACHE_SEC = 1.5
_TEMP_CACHE = TTLCache(_TEMP_CACHE_SEC)
_TEMP_KEY = "cpu"
_MISSING = object()

if not config.FAKE:
    # psutil.cpu_percent(percpu=True) has no baseline on its very first call
    # in the process and returns 0.0 for every core (measured). Prime it here
    # and throw the result away, so the first real tick measures something.
    psutil.cpu_percent(percpu=True)


def _read_loadavg():
    with open("/proc/loadavg") as f:
        parts = f.read().split()
    return float(parts[0]), float(parts[1]), float(parts[2])


def _cpu_temp():
    """CPU package temperature in °C, or None when the host has no sensor."""
    cached = _TEMP_CACHE.get(_TEMP_KEY, _MISSING)
    if cached is not _MISSING:
        return cached
    try:
        chips = psutil.sensors_temperatures()
    except (AttributeError, OSError, RuntimeError):
        chips = None
    temp = None
    if chips is not None:
        for want_label in (True, False):
            for chip in _TEMP_CHIPS:
                for e in chips.get(chip) or []:
                    # `e.current` as a truth value dropped a legitimate 0.0 °C
                    if e.current is not None and (e.label in _TEMP_LABELS) == want_label:
                        temp = round(e.current, 1)
                        break
                if temp is not None:
                    break
            if temp is not None:
                break
    _TEMP_CACHE.set(_TEMP_KEY, temp)
    return temp


def _fake():
    import math
    t = time.time()
    base = 4.0 + 3.0 * math.sin(t / 17.0)
    cores = []
    for i in range(_FAKE_CORES):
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
    # three independent readings: one failing must not blank the other two.
    # The single try block around all of them turned a missing /proc/loadavg
    # or a dead hwmon into "no CPU at all": zero load and an empty core grid.
    try:
        load1, load5, load15 = _read_loadavg()
    except (OSError, ValueError, IndexError):
        load1 = load5 = load15 = 0.0
    try:
        cores = psutil.cpu_percent(percpu=True)
    except (AttributeError, OSError, RuntimeError):
        cores = []
    return {
        "load1": load1,
        "load5": load5,
        "load15": load15,
        "cores_pct": cores,
        "temp_c": _cpu_temp(),
    }
