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
import ctypes
import logging
import re
import shutil
import subprocess
import threading
import time
from pathlib import Path

import config

_log = logging.getLogger("rig-web.gpu")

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

# The binary path is re-probed at most once a minute, not on every tick: the
# driver may be loaded (or PATH fixed) long after import, but while it stays
# missing a `which` twice a second is pure noise on the snapshot pipeline.
_SMI_WHICH_SEC = 60.0
_SMI: dict = {"path": None, "checked": float("-inf")}

# PCIe link throughput (rx/tx) comes from NVML in-process: nvidia-smi
# --query-gpu has no throughput field, and a dmon call would be a second
# fork on every tick. ctypes keeps the venv dependency-free — the pynvml
# package wraps the same calls. Counter ids from nvml.h:
# NVML_PCIE_UTIL_TX_BYTES = 0, NVML_PCIE_UTIL_RX_BYTES = 1; the answer is
# KB/s. Consumer cards may not support the counters: that reads as a null
# field, not as zero (the same rule as a missing temperature sensor).
_NVML_LOCK = threading.Lock()
_NVML: dict = {"lib": None, "tried": False, "fail_at": 0.0}
# a failed nvmlInit is not necessarily permanent (driver reload, module
# unload): retry once a minute instead of keeping the pcie counters null for
# the whole uptime, the way the nvidia-smi path already recovers
_NVML_RETRY_SEC = 60.0


def _nvml():
    """Initialised libnvidia-ml.so.1, or None when it is unavailable.

    Only called on a host where nvidia-smi already listed cards, so the
    driver is there to be found; a probe that fails is retried after
    _NVML_RETRY_SEC rather than latched off forever.
    """
    with _NVML_LOCK:
        if _NVML["lib"] is not None:
            return _NVML["lib"]
        now = time.monotonic()
        if _NVML["tried"] and now - _NVML["fail_at"] < _NVML_RETRY_SEC:
            return None
        _NVML["tried"] = True
        _NVML["fail_at"] = now
        try:
            lib = ctypes.CDLL("libnvidia-ml.so.1")
            if lib.nvmlInit_v2() == 0:
                _NVML["lib"] = lib
        except OSError:
            _NVML["lib"] = None
        return _NVML["lib"]


# A card's PCIe throughput source exists when its counters answered at least
# once (NVML for NVIDIA, RSMI for AMD). Sticky on purpose: a busy driver can
# miss one read, but the CHART must not blink in and out — once a card
# answered, the chart stays. A card that never answers keeps False and its
# PCIe charts are hidden in the UI (a missing source is not an empty reading,
# which is what the user asked for).
_PCIE_OK: dict[str, bool] = {}

# RSMI (librocm_smi64) is the AMD source of PCIe traffic — the one btop uses
# (rsmi_dev_pci_throughput_get returns bytes/s sent and received; the CLI
# tools only print the link state). Optional: a rig without the package keeps
# nulls and the UI hides the charts. Sonames are btop's candidate list.
_RSMI: dict = {"lib": None, "tried": False}


def _rsmi():
    """Initialised librocm_smi64, or None when it is not installed."""
    if _RSMI["tried"]:
        return _RSMI["lib"]
    _RSMI["tried"] = True
    for name in ("/opt/rocm/lib/librocm_smi64.so", "librocm_smi64.so",
                 "librocm_smi64.so.5", "librocm_smi64.so.1",
                 "librocm_smi64.so.1.0"):
        try:
            lib = ctypes.CDLL(name)
            if lib.rsmi_init(ctypes.c_uint64(0)) == 0:
                _RSMI["lib"] = lib
                break
        except (OSError, AttributeError):
            continue
    if _RSMI["lib"] is None:
        _log.debug("librocm_smi64 not found: AMD PCIe throughput stays empty")
    return _RSMI["lib"]


def _bdfid(slot: str) -> int | None:
    """`0000:81:00.0` -> RSMI's bdfid (domain<<32 | bus<<8 | dev<<3 | fn)."""
    try:
        dom, rest = slot.split(":")
        bus, devfn = rest.split(":")
        dev, fn = devfn.split(".")
        return (int(dom, 16) << 32) | (int(bus, 16) << 8) | (int(dev, 16) << 3) | int(fn, 16)
    except (ValueError, AttributeError):
        return None


def _rsmi_throughput(lib, cards: list[dict]) -> None:
    """Fill pcie_rx/tx (MiB/s) on the AMD cards through RSMI, matched by BDF:
    RSMI numbers its devices in its own order, the sysfs slot is the common
    ground between the two."""
    if lib is None:
        return
    by_bdf: dict[int, int] = {}
    try:
        n = ctypes.c_uint32()
        if lib.rsmi_num_monitor_devices(ctypes.byref(n)) != 0:
            return
        for i in range(n.value):
            bdf = ctypes.c_uint64()
            if lib.rsmi_dev_pci_id_get(i, ctypes.byref(bdf)) == 0:
                by_bdf[bdf.value] = i
    except (OSError, AttributeError):
        return
    for g in cards:
        dev = by_bdf.get(_bdfid(g.get("_slot") or "") or -1)
        if dev is None:
            continue
        sent = ctypes.c_uint64()
        recv = ctypes.c_uint64()
        try:
            if lib.rsmi_dev_pci_throughput_get(dev, ctypes.byref(sent),
                                               ctypes.byref(recv), None) == 0:
                g["pcie_tx_mib_s"] = round(sent.value / 2**20, 1)
                g["pcie_rx_mib_s"] = round(recv.value / 2**20, 1)
        except (OSError, AttributeError):
            pass


def _pcie_counters(lib, cards: list[dict]) -> None:
    """Add pcie_rx_mib_s / pcie_tx_mib_s to each NVIDIA card in place.

    rx = host -> GPU (the engine streams experts from RAM over the link),
    tx = GPU -> host. Best effort per card: a card that does not answer NVML
    keeps nulls, and so does the whole list when NVML is unavailable —
    rx=215917, tx=31396 KB/s is what a busy decode looks like on a V100
    (rx dominates: the expert cache streams over the link).
    """
    for g in cards:
        rx = tx = None
        vendor_idx = g.get("vendor_idx")
        if lib is not None and vendor_idx is not None:
            try:
                handle = ctypes.c_void_p()
                if lib.nvmlDeviceGetHandleByIndex(vendor_idx, ctypes.byref(handle)) == 0:
                    def counter(kind: int) -> float | None:
                        val = ctypes.c_uint()
                        if lib.nvmlDeviceGetPcieThroughput(handle, kind, ctypes.byref(val)) != 0:
                            return None
                        return round(val.value / 1024.0, 1)
                    rx = counter(1)  # NVML_PCIE_UTIL_RX_BYTES
                    tx = counter(0)  # NVML_PCIE_UTIL_TX_BYTES
            except Exception:
                rx = tx = None
        key = f"nv:{vendor_idx}"
        if rx is not None or tx is not None:
            _PCIE_OK[key] = True
        g["pcie_counters"] = _PCIE_OK.get(key, False)
        g["pcie_rx_mib_s"] = rx
        g["pcie_tx_mib_s"] = tx


# A GPU model string is static per PCI slot: resolve the lspci name once.
_NAME_LOCK = threading.Lock()
_NAME_CACHE: dict = {}
# an explicit path wins (RIG_WEB_LSPCI); empty = find on PATH
_LSPCI = config.LSPCI or shutil.which("lspci")

# nvidia-smi is the one collector that can wedge: a driver hiccup makes it
# exit non-zero, a wedged one hangs until the timeout expires. Both used to
# read as "no cards", so the GPU cards vanished on exactly the ticks the rig
# is watched under load, and a hang re-paid its 2 s timeout every tick inside
# the sequential snapshot pipeline. So a failure keeps the last good answer
# for a grace window and blocks the next launch for a backoff period.
_NV_LOCK = threading.Lock()
_NV_GRACE_SEC = 10.0   # serve the last good card list this long after a failure
_NV_BACKOFF_SEC = 5.0  # ... and re-launch nvidia-smi no sooner than this
_NV_LOG_SEC = 30.0     # failure log throttle
_NV: dict = {"good": [], "good_ts": 0.0, "fail_ts": 0.0, "logged": 0.0}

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
        _LSPCI = config.LSPCI or shutil.which("lspci")  # may have been installed since import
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


def _smi_path():
    """nvidia-smi path, cached; a miss is re-probed once a minute."""
    if config.NVIDIA_SMI:
        return config.NVIDIA_SMI  # explicit path: no probing, no caching
    if _SMI["path"]:
        return _SMI["path"]
    now = time.monotonic()
    if now - _SMI["checked"] >= _SMI_WHICH_SEC:
        _SMI["checked"] = now
        _SMI["path"] = shutil.which("nvidia-smi")
    return _SMI["path"]


# one line of --format=csv,noheader,nounits:
#   <index>,<name>,<util %>,<mem used>,<mem total>,<temp>,<power>,<power limit>
# The name is the only free-text field: it may contain a comma, and nvidia-smi
# may quote it. The numeric tail has a fixed width, so it is split off from the
# right — a plain split(",") shifted every field after a comma in the name.
_NV_NUMERIC = 6


def _parse_nvidia(text: str) -> list[dict]:
    def num(x, cast=float):
        # "[N/A]" / "[Not Supported]" (no sensor on this card) means unknown —
        # a null in the contract — not a zero: `num(x) or 0.0` used to write
        # "0 %, 0 MiB used", and the charts drew an idle, empty card
        try:
            return cast(x)
        except (TypeError, ValueError):
            return None

    gpus = []
    for line in text.strip().splitlines():
        if not line.strip():
            continue
        head, _, tail = line.partition(",")
        fields = tail.rsplit(",", _NV_NUMERIC)
        if len(fields) != _NV_NUMERIC + 1:
            continue  # not a card row
        fields = [f.strip().strip('"') for f in fields]
        gpus.append({
            "idx": 0,  # renumbered across vendors by _detect
            "vendor_idx": num(head.strip(), int),
            "name": fields[0],
            "util_pct": num(fields[1]),
            "mem_used_mib": num(fields[2], int),
            "mem_total_mib": num(fields[3], int),
            "temp_c": num(fields[4], int),
            "power_w": num(fields[5]),
            "power_limit": num(fields[6]),
        })
    return gpus


def _query_nvidia() -> tuple[list[dict] | None, str]:
    """One nvidia-smi call.

    Returns (cards, "") on success (an empty list means "no NVIDIA card"),
    (None, reason) when the call itself failed — non-zero exit, timeout or a
    spawn error. The two are different: only a failure earns the backoff.
    """
    path = _smi_path()
    if path is None:
        return [], ""
    try:
        out = subprocess.run(
            [path,
             "--query-gpu=index,name,utilization.gpu,memory.used,memory.total,"
             "temperature.gpu,power.draw,power.limit",
             "--format=csv,noheader,nounits"],
            # 2 s, not more: a wedged driver must not hold the sequential
            # snapshot pipeline hostage (a healthy call takes ~25 ms)
            capture_output=True, text=True, timeout=2,
        )
    except subprocess.TimeoutExpired:
        return None, "timeout"
    except OSError as exc:
        # the binary vanished or became unrunnable: drop the resolved path so
        # the next attempt re-probes it instead of hammering a dead path
        _SMI["path"] = None
        _SMI["checked"] = float("-inf")
        return None, f"spawn: {exc}"
    if out.returncode != 0:
        return None, f"exit {out.returncode}"
    try:
        return _parse_nvidia(out.stdout), ""
    except Exception as exc:  # a parser bug is a failed reading, not a crash
        return None, f"parse: {exc}"


def _nvidia_failed(now: float, why: str) -> None:
    """Arm the backoff and log the failure, throttled."""
    with _NV_LOCK:
        _NV["fail_ts"] = now
        if now - _NV["logged"] < _NV_LOG_SEC:
            return
        _NV["logged"] = now
    _log.warning(
        "nvidia-smi: %s — serving the last good reading for up to %.0f s and "
        "re-launching at most every %.0f s", why, _NV_GRACE_SEC, _NV_BACKOFF_SEC)


def _nvidia_last_good(now: float) -> list[dict]:
    """The last successful card list while it is still within the grace window."""
    with _NV_LOCK:
        cards, ts = _NV["good"], _NV["good_ts"]
    if cards and now - ts <= _NV_GRACE_SEC:
        # copies: _detect() renumbers `idx` in place, and the cache has to keep
        # what nvidia-smi actually answered
        return [dict(g) for g in cards]
    return []


def _collect_nvidia(now: float) -> list[dict]:
    """Cards reported by nvidia-smi (empty when the tool is absent)."""
    with _NV_LOCK:
        fail_ts = _NV["fail_ts"]
    if fail_ts and now - fail_ts < _NV_BACKOFF_SEC:
        # backoff: no fork this tick, the previous reading is still good
        return _nvidia_last_good(now)
    cards, why = _query_nvidia()
    if cards is None:
        _nvidia_failed(now, why)
        return _nvidia_last_good(now)
    if cards:
        # enrich before the good-cache update, so the grace window keeps
        # serving the counters too
        _pcie_counters(_nvml(), cards)
        with _NV_LOCK:
            _NV.update(fail_ts=0.0, good=cards, good_ts=time.monotonic())
        return [dict(g) for g in cards]
    # a working nvidia-smi that lists nothing: no NVIDIA card on this host
    with _NV_LOCK:
        _NV.update(fail_ts=0.0, good=[], good_ts=0.0)
    return []


def _collect_amd() -> list[dict]:
    """amdgpu cards from sysfs, ordered by their card number (stable)."""
    gpus = []
    # by the card NUMBER, not lexicographically: ten or more cards would
    # otherwise sort card10 before card2 and the renumbered idx would stop
    # matching the physical slot order
    for card in sorted(Path("/sys/class/drm").glob("card[0-9]*"),
                       key=lambda p: int(re.match(r"card(\d+)", p.name).group(1))):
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
        # a card whose hwmon dir cannot be scanned (permissions, an exotic
        # driver) must not take the whole AMD backend down: _detect catches
        # per source, and one bad card would otherwise hide every good one
        try:
            hwmons = sorted((dev / "hwmon").glob("hwmon[0-9]*"))
        except OSError:
            hwmons = []
        for hwmon in hwmons:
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

        def _gen(speed: str | None) -> int | None:
            try:
                gt = float((speed or "").split()[0])
            except (ValueError, IndexError):
                return None
            return {2.5: 1, 5.0: 2, 8.0: 3, 16.0: 4, 32.0: 5}.get(gt)

        def _read(path) -> str | None:
            try:
                return path.read_text().strip()
            except OSError:
                return None

        def _int(path) -> int | None:
            v = _read(path)
            try:
                return int(v) if v is not None else None
            except ValueError:
                return None

        gpus.append({
            "idx": 0,  # renumbered by the caller across vendors
            "name": _amd_model_name(slot),
            # the link state amdgpu does expose (sysfs), whatever the
            # throughput answer is
            "pcie_gen": _gen(_read(dev / "current_link_speed")),
            "pcie_width": _int(dev / "current_link_width"),
            "pcie_gen_max": _gen(_read(dev / "max_link_speed")),
            "pcie_width_max": _int(dev / "max_link_width"),
            "_slot": slot,  # the RSMI match key; stripped before the return
            # amdgpu sysfs has no PCIe link counters: null (no reading), not
            # a missing field — the live card and its history projection must
            # agree by shape
            "pcie_rx_mib_s": None,
            "pcie_tx_mib_s": None,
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
    if gpus:
        _rsmi_throughput(_rsmi(), gpus)
    for g in gpus:
        key = f"amd:{g.get('_slot') or ''}"
        if g.get("pcie_rx_mib_s") is not None or g.get("pcie_tx_mib_s") is not None:
            _PCIE_OK[key] = True
        g["pcie_counters"] = _PCIE_OK.get(key, False)
        g.pop("_slot", None)
    return gpus


def _detect(now: float) -> dict:
    """All physical GPUs, NVIDIA first then AMD, renumbered 0..N-1."""
    backend = config.GPU_BACKEND
    if backend == "off":
        return {"gpus": []}
    gpus: list[dict] = []
    for vendor, source in (("nvidia", lambda: _collect_nvidia(now)),
                           ("amd", _collect_amd)):
        if backend != "auto" and backend != vendor:
            continue  # RIG_WEB_GPU_BACKEND pins one vendor
        try:
            gpus += source()
        except Exception:
            # one backend failing must not hide the cards the other found
            _log.exception("gpu: %s backend failed", vendor)
    for i, g in enumerate(gpus):
        g["idx"] = i
        # vendor_idx is an internal NVML descriptor index, consumed by
        # _pcie_counters during collection; it is not in the API contract and
        # the history projection does not carry it — leaking it would make
        # live snapshots and history incompatible by shape
        g.pop("vendor_idx", None)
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
            # a busy decode: rx (host -> GPU, expert streaming) dominates,
            # tx (KV / sampled tokens back) stays an order lower
            "pcie_rx_mib_s": round(120.0 + 100.0 * (0.5 + 0.5 * math.sin(t / 7.0 + i)), 1),
            "pcie_tx_mib_s": round(18.0 + 14.0 * (0.5 + 0.5 * math.sin(t / 5.0 + 1.7 * i)), 1),
            "pcie_counters": True,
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
    data = _detect(now)
    with _GPU_LOCK:
        if now < _GPU_CACHE["ts"]:
            # a concurrent refresh already stored newer data: keep it
            return _GPU_CACHE["data"]
        # a fresh object each refresh: callers may hold the previous one
        # (an SSE frame being serialized) while this call replaces it
        _GPU_CACHE.update(ts=time.monotonic(), data=data)
        return data
