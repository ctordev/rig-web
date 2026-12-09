"""GPU collector: nvidia-smi query (fake mode: synthetic 2x V100)."""
import math
import os
import shutil
import subprocess
import threading
import time

import config

_NVIDIA_SMI = shutil.which("nvidia-smi")
# nvidia-smi costs a fork + NVML init per call (measured: ~25 ms wall, most
# of it in the child). The hub asks at 2 Hz and the usage worker at 0.2 Hz —
# without a shared cache that is ~2.2 child processes per second, forever.
# A 1 s TTL collapses them to ~1/s; GPU power moves far slower than that.
_GPU_LOCK = threading.Lock()
_GPU_CACHE_SEC = 1.0
_GPU_CACHE: dict = {"ts": 0.0, "data": None}


def _fake():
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
    if config.FAKE or _NVIDIA_SMI is None or not os.path.exists("/proc/driver/nvidia"):
        return _fake()
    with _GPU_LOCK:
        now = time.monotonic()
        if _GPU_CACHE["data"] is not None and now - _GPU_CACHE["ts"] < _GPU_CACHE_SEC:
            return _GPU_CACHE["data"]
        try:
            out = subprocess.run(
                [_NVIDIA_SMI,
                 "--query-gpu=index,name,utilization.gpu,memory.used,memory.total,"
                 "temperature.gpu,power.draw,power.limit",
                 "--format=csv,noheader,nounits"],
                capture_output=True, text=True, timeout=5,
            )
            if out.returncode != 0:
                return _fake()
            gpus = []
            for line in out.stdout.strip().splitlines():
                parts = [p.strip() for p in line.split(",")]
                if len(parts) < 7:
                    continue
                def num(x, cast=float):
                    try:
                        return cast(x)
                    except ValueError:
                        return 0
                gpus.append({
                    "idx": num(parts[0], int),
                    "name": parts[1],
                    "util_pct": num(parts[2]),
                    "mem_used_mib": num(parts[3], int),
                    "mem_total_mib": num(parts[4], int),
                    "temp_c": num(parts[5], int),
                    "power_w": num(parts[6]),
                    "power_limit": num(parts[7]) if len(parts) > 7 else 0,
                })
            data = {"gpus": gpus}
        except Exception:
            return _fake()
        # a fresh object each refresh: callers may hold the previous one
        # (an SSE frame being serialized) while this call replaces it
        _GPU_CACHE["ts"] = now
        _GPU_CACHE["data"] = data
        return data
