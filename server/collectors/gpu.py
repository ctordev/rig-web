"""GPU collector: reads the GPUs physically present in the host.

Two vendors, two sources, both live — no model name or count is baked into
the code:

  NVIDIA  nvidia-smi --query-gpu (name, util, memory, temperature, power,
          power limit). Present only when the NVIDIA driver is loaded.
  AMD     the amdgpu sysfs interface under /sys/class/drm/cardN/device —
          gpu_busy_percent for utilisation, mem_info_vram_{used,total} for
          memory, and the card's hwmon for temperature and power. This is the
          same source btop reads and it works with no rocm-smi / radeontop.

When neither source yields a card the collector returns an empty list and the
UI shows "no GPUs"; it never invents cards. Synthetic values are produced only
in fake mode (RIG_WEB_FAKE=1), for development and the smoke test.
"""
import os
import re
import shutil
import subprocess
import threading
import time
from pathlib import Path

import config

# Resolved once at import; a None result is retried at use time — the
# driver/tool may appear long after the process started.
_NVIDIA_SMI = shutil.which("nvidia-smi")
_LSPCI = shutil.which("lspci")
# nvidia-smi costs a fork + NVML init per call (measured: ~25 ms wall, most
# of it in the child); the amdgpu sysfs walk is cheap but still hits several
# files per card. The hub asks at 2 Hz and the usage worker at 0.2 Hz — with-
# out a shared cache that is ~2.2 child processes per second, forever. A 1 s
# TTL collapses them to ~1/s; GPU power moves far slower than that. The lock
# guards only the cache slots: detection runs without it, so a hung
# nvidia-smi delays its own caller, not every GPU reader.
_GPU_LOCK = threading.Lock()
_GPU_CACHE_SEC = 1.0
_GPU_CACHE: dict = {"ts": 0.0, "data": None}

# A GPU model string is static per PCI slot: resolve the lspci name once.
_NAME_LOCK = threading.Lock()
_NAME_CACHE: dict = {}

_AMD_VENDOR = "0x1002"


def _read_int(path) -> int | None:
    """Read a sysfs integer file; None when absent or unreadable."""
    try:
        txt = Path(path).read_text().strip()
    except (OSError, ValueError):
        return None
    try:
        return int(txt)
    except ValueError:
        return None


def _amd_model_name(pci_slot: str) -> str:
    """Human model name for an AMD card. lspci knows it; sysfs does not."""
    global _LSPCI
    if not pci_slot:
        return "AMD GPU"
    with _NAME_LOCK:
        if pci_slot in _NAME_CACHE:
            return _NAME_CACHE[pci_slot]
    if _LSPCI is None:
        _LSPCI = shutil.which("lspci")  # may have been installed since import
    name = f"AMD GPU ({pci_slot})"
    if _LSPCI:
        try:
            out = subprocess.run([_LSPCI, "-s", pci_slot],
                                 capture_output=True, text=True, timeout=3)
            line = out.stdout.strip().splitlines()[0] if out.stdout.strip() else ""
        except Exception:
            line = ""
        # "06:00.0 VGA compatible controller: <Vendor>, Inc. [BRAND] Cezanne
        #  [Radeon Vega Series ...] (rev c8)" -> "Cezanne [Radeon Vega Series ...]"
        if "controller:" in line:
            desc = line.split("controller:", 1)[1].strip()
            desc = re.sub(r"^.*?\[[^\]]*\]\s*", "", desc)          # drop vendor [BRAND]
            desc = re.sub(r"\s*\(rev [0-9A-Fa-f]+\)\s*$", "", desc)  # drop "(rev c8)"
            if desc:
                name = desc
    with _NAME_LOCK:
        _NAME_CACHE[pci_slot] = name
    return name


def _collect_nvidia() -> list[dict]:
    """Cards reported by nvidia-smi (empty when the tool is absent)."""
    global _NVIDIA_SMI
    if _NVIDIA_SMI is None:
        # the driver may have been installed since import: retry the lookup
        # (cheap, and it only repeats while the binary stays missing)
        _NVIDIA_SMI = shutil.which("nvidia-smi")
    if _NVIDIA_SMI is None:
        return []
    out = subprocess.run(
        [_NVIDIA_SMI,
         "--query-gpu=index,name,utilization.gpu,memory.used,memory.total,"
         "temperature.gpu,power.draw,power.limit",
         "--format=csv,noheader,nounits"],
        # 2 s, not more: a wedged driver must not hold the sequential
        # snapshot pipeline hostage (a healthy call takes ~25 ms)
        capture_output=True, text=True, timeout=2,
    )
    if out.returncode != 0:
        return []

    def num(x, cast=float):
        # "[N/A]" (no sensor on this card) means unknown, not a zero
        try:
            return cast(x)
        except ValueError:
            return None

    gpus = []
    for line in out.stdout.strip().splitlines():
        parts = [p.strip() for p in line.split(",")]
        if len(parts) < 7:
            continue
        gpus.append({
            "idx": num(parts[0], int) or 0,
            "name": parts[1],
            "util_pct": num(parts[2]) or 0.0,
            "mem_used_mib": num(parts[3], int) or 0,
            "mem_total_mib": num(parts[4], int) or 0,
            "temp_c": num(parts[5], int),
            "power_w": num(parts[6]),
            "power_limit": num(parts[7]) if len(parts) > 7 else None,
        })
    return gpus


def _collect_amd() -> list[dict]:
    """amdgpu cards from sysfs, ordered by their card number (stable)."""
    gpus = []
    for card in sorted(Path("/sys/class/drm").glob("card[0-9]*")):
        # only the device nodes (card0, card1, …): renderD128 and the display
        # connectors (card0-DP-1) have a device that may resolve back to the
        # card and would double-count it
        if not re.fullmatch(r"card\d+", card.name):
            continue
        dev = card / "device"
        try:
            vendor = (dev / "vendor").read_text().strip().lower()
        except OSError:
            continue
        if vendor != _AMD_VENDOR:
            continue  # only AMD; NVIDIA comes from nvidia-smi

        util = _read_int(dev / "gpu_busy_percent")
        used = _read_int(dev / "mem_info_vram_used")
        total = _read_int(dev / "mem_info_vram_total")

        temp = power = cap = None
        for hwmon in sorted((dev / "hwmon").glob("hwmon[0-9]*")):
            if temp is None:
                t = _read_int(hwmon / "temp1_input")
                if t is not None:
                    temp = round(t / 1000.0)
            if power is None:
                for f in ("power1_average", "power1_input"):
                    p = _read_int(hwmon / f)
                    if p is not None:
                        power = round(p / 1_000_000.0, 1)
                        break
            if cap is None:
                c = _read_int(hwmon / "power1_cap")
                if c is not None and 0 < c < 1_000_000_000:
                    cap = round(c / 1_000_000.0)

        slot = ""
        uev = dev / "uevent"
        try:
            for kv in uev.read_text().splitlines():
                if kv.startswith("PCI_SLOT_NAME="):
                    slot = kv.split("=", 1)[1]
                    break
        except OSError:
            pass

        gpus.append({
            "idx": 0,  # renumbered by the caller across vendors
            "name": _amd_model_name(slot),
            # absent sysfs files mean "no sensor", not a zero reading; the
            # frontend and the SSE history projection both render that as
            # a gap/«—», not as a number
            "util_pct": float(util) if util is not None else None,
            "mem_used_mib": used // 1_048_576 if used is not None else None,
            "mem_total_mib": total // 1_048_576 if total is not None else None,
            "temp_c": temp,
            "power_w": power,
            "power_limit": cap,
        })
    return gpus


def _detect() -> dict:
    """All physical GPUs, NVIDIA first then AMD, renumbered 0..N-1."""
    gpus: list[dict] = []
    for source in (_collect_nvidia, _collect_amd):
        try:
            gpus += source()
        except Exception:
            # one backend failing must not hide the cards the other found
            pass
    for i, g in enumerate(gpus):
        g["idx"] = i
    return {"gpus": gpus}


def _fake():
    import math
    t = time.time()
    gpus = []
    for i in range(2):
        util = 50.0 + 40.0 * math.sin(t / 9.0 + i * 1.3)
        mem_used = 16000 + 8000 * (0.5 + 0.5 * math.sin(t / 23.0 + i))
        gpus.append({
            "idx": i,
            "name": "V100-SXM2-32GB",
            "util_pct": round(max(0.0, util), 1),
            "mem_used_mib": int(mem_used),
            "mem_total_mib": 32768,
            "temp_c": int(65 + 12 * math.sin(t / 37.0 + i)),
            "power_w": round(180.0 + 90.0 * (0.5 + 0.5 * math.sin(t / 13.0 + i)), 1),
            "power_limit": 300,
        })
    return {"gpus": gpus}


def collect() -> dict:
    if config.FAKE:
        return _fake()
    now = time.monotonic()
    with _GPU_LOCK:
        data = _GPU_CACHE["data"]
        if data is not None and now - _GPU_CACHE["ts"] < _GPU_CACHE_SEC:
            return data
    # detection outside the lock: a slow/hung nvidia-smi blocks only the
    # caller that missed the cache; concurrent misses pay a duplicate
    # subprocess for the ~25 ms it takes to settle
    data = _detect()
    with _GPU_LOCK:
        if now < _GPU_CACHE["ts"]:
            # a concurrent refresh already stored newer data: keep it
            return _GPU_CACHE["data"]
        # a fresh object each refresh: callers may hold the previous one
        # (an SSE frame being serialized) while this call replaces it
        _GPU_CACHE.update(ts=time.monotonic(), data=data)
        return data
