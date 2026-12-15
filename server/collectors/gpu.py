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
import csv
import logging
import math
import re
import threading
import time
from pathlib import Path

import config

from ._util import read_int, run_tool, which_cached, which_forget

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
# Verified against the NVML docs (nvmlDeviceGetPcieThroughput): the unit is
# KB per second, so the /1024.0 below yields MiB/s — matching the rest of
# the card's MiB fields. Had the unit been 1000-byte KB, the values would
# be off by ≤2.4%, not by 1024×; the rig's busy-decode numbers (rx≈210 MiB/s)
# line up with the docs, so the divisor stays.
_NVML_LOCK = threading.Lock()
_NVML: dict = {"lib": None, "tried": False, "fail_at": 0.0}
# a failed nvmlInit is not necessarily permanent (driver reload, module
# unload): retry once a minute instead of keeping the pcie counters null for
# the whole uptime, the way the nvidia-smi path already recovers
_NVML_RETRY_SEC = 60.0


def _configure_nvml_api(lib) -> None:
    """Declare the ctypes signatures used by the PCIe path.

    Without argtypes/restype ctypes truncates the 64-bit device handle on
    some platforms, and a missing symbol raises AttributeError only when the
    call is made.  Configuration is best-effort: a fake/minimal library may
    expose plain Python callables, which do not accept these attributes.
    """
    try:
        lib.nvmlInit_v2.argtypes = []
        lib.nvmlInit_v2.restype = ctypes.c_int
    except (AttributeError, TypeError):
        pass
    try:
        fn = lib.nvmlDeviceGetHandleByIndex_v2
        fn.argtypes = [ctypes.c_uint, ctypes.POINTER(ctypes.c_void_p)]
        fn.restype = ctypes.c_int
    except (AttributeError, TypeError):
        pass
    try:
        fn = lib.nvmlDeviceGetPcieThroughput
        fn.argtypes = [ctypes.c_void_p, ctypes.c_uint,
                       ctypes.POINTER(ctypes.c_uint)]
        fn.restype = ctypes.c_int
    except (AttributeError, TypeError):
        pass


def _nvml():
    """Initialised libnvidia-ml.so.1, or None when it is unavailable.

    Only called on a host where nvidia-smi already listed cards, so the
    driver is there to be found; a probe that fails is retried after
    _NVML_RETRY_SEC rather than latched off forever.  Every failure mode —
    missing library, missing symbol, bad ctypes signature — returns None:
    PCIe enrichment must never be able to remove a card from the list.
    """
    with _NVML_LOCK:
        if _NVML["lib"] is not None:
            return _NVML["lib"]
        now = time.monotonic()
        if _NVML["tried"] and now - _NVML["fail_at"] < _NVML_RETRY_SEC:
            return None
        _NVML["tried"] = True
        _NVML["fail_at"] = now
        lib = None
        try:
            lib = ctypes.CDLL("libnvidia-ml.so.1")
            _configure_nvml_api(lib)
            if lib.nvmlInit_v2() != 0:
                lib = None
        except (OSError, AttributeError, TypeError):
            lib = None
        except Exception:  # noqa: BLE001 - ctypes can raise platform errors
            lib = None
        _NVML["lib"] = lib
        if lib is not None:
            _NVML["fail_at"] = 0.0
        return lib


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
_RSMI_LOCK = threading.Lock()
_RSMI_RETRY_SEC = 60.0
_RSMI: dict = {"lib": None, "tried": False, "fail_at": 0.0}


def _configure_rsmi_api(lib) -> None:
    """Declare the RSMI ctypes signatures used below (best effort)."""
    try:
        lib.rsmi_init.argtypes = [ctypes.c_uint64]
        lib.rsmi_init.restype = ctypes.c_int
    except (AttributeError, TypeError):
        pass
    try:
        lib.rsmi_num_monitor_devices.argtypes = [ctypes.POINTER(ctypes.c_uint32)]
        lib.rsmi_num_monitor_devices.restype = ctypes.c_int
    except (AttributeError, TypeError):
        pass
    try:
        lib.rsmi_dev_pci_id_get.argtypes = [ctypes.c_uint32,
                                            ctypes.POINTER(ctypes.c_uint64)]
        lib.rsmi_dev_pci_id_get.restype = ctypes.c_int
    except (AttributeError, TypeError):
        pass
    try:
        lib.rsmi_dev_pci_throughput_get.argtypes = [
            ctypes.c_uint32, ctypes.POINTER(ctypes.c_uint64),
            ctypes.POINTER(ctypes.c_uint64), ctypes.POINTER(ctypes.c_uint64)]
        lib.rsmi_dev_pci_throughput_get.restype = ctypes.c_int
    except (AttributeError, TypeError):
        pass


def _rsmi():
    """Initialised librocm_smi64, or None when it is not installed.

    Guarded by a lock and a retry TTL, exactly like NVML: a transient init
    failure must not be latched for the whole process lifetime, and concurrent
    GPU readers must not race into multiple dlopen/init calls.
    """
    with _RSMI_LOCK:
        if _RSMI["lib"] is not None:
            return _RSMI["lib"]
        now = time.monotonic()
        if _RSMI["tried"] and now - _RSMI["fail_at"] < _RSMI_RETRY_SEC:
            return None
        _RSMI["tried"] = True
        _RSMI["fail_at"] = now
        found = None
        for name in ("/opt/rocm/lib/librocm_smi64.so", "librocm_smi64.so",
                     "librocm_smi64.so.5", "librocm_smi64.so.1",
                     "librocm_smi64.so.1.0"):
            try:
                lib = ctypes.CDLL(name)
                _configure_rsmi_api(lib)
                if lib.rsmi_init(ctypes.c_uint64(0)) == 0:
                    found = lib
                    break
            except (OSError, AttributeError, TypeError):
                continue
            except Exception:  # noqa: BLE001 - ctypes platform errors
                continue
        _RSMI["lib"] = found
        if found is not None:
            _RSMI["fail_at"] = 0.0
        else:
            _log.debug("librocm_smi64 not found: AMD PCIe throughput stays empty")
        return found


def _bdfid(slot: str) -> int | None:
    """`0000:81:00.0` -> RSMI's bdfid (domain<<32 | bus<<8 | dev<<3 | fn).

    Returns None for an unparseable slot; 0 is a valid bdfid and must not be
    confused with a failure (the old ``_bdfid(...) or -1`` did exactly that).
    """
    try:
        parts = str(slot).split(":")
        if len(parts) == 3:
            dom_s, bus_s, devfn = parts
        elif len(parts) == 2:  # domain omitted: "81:00.0"
            dom_s = "0"
            bus_s, devfn = parts
        else:
            return None
        dev_s, fn_s = devfn.split(".")
        dom, bus = int(dom_s, 16), int(bus_s, 16)
        dev, fn = int(dev_s, 16), int(fn_s, 16)
        if not (0 <= dom <= 0xFFFF and 0 <= bus <= 0xFF
                and 0 <= dev <= 0x1F and 0 <= fn <= 0x7):
            return None
        return (dom << 32) | (bus << 8) | (dev << 3) | fn
    except (ValueError, AttributeError, TypeError):
        return None


def _rsmi_throughput(lib, cards: list[dict]) -> None:
    """Fill pcie_rx/tx (MiB/s) on the AMD cards through RSMI, matched by BDF:
    RSMI numbers its devices in its own order, the sysfs slot is the common
    ground between the two.  Any RSMI failure leaves the cards intact."""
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
    except Exception:  # noqa: BLE001 - optional PCIe enrichment
        return
    for g in cards:
        bdfid = _bdfid(g.get("_slot") or "")
        if bdfid is None:
            continue
        dev = by_bdf.get(bdfid)
        if dev is None:
            continue
        sent = ctypes.c_uint64()
        recv = ctypes.c_uint64()
        try:
            if lib.rsmi_dev_pci_throughput_get(dev, ctypes.byref(sent),
                                               ctypes.byref(recv), None) == 0:
                g["pcie_tx_mib_s"] = round(sent.value / 2**20, 1)
                g["pcie_rx_mib_s"] = round(recv.value / 2**20, 1)
        except Exception:  # noqa: BLE001 - optional PCIe enrichment
            pass


def _pcie_counters(lib, cards: list[dict]) -> None:
    """Add pcie_rx_mib_s / pcie_tx_mib_s to each NVIDIA card in place.

    rx = host -> GPU (the engine streams experts from RAM over the link),
    tx = GPU -> host. Best effort per card: a card that does not answer NVML
    keeps nulls, and so does the whole list when NVML is unavailable —
    rx=215917, tx=31396 KB/s is what a busy decode looks like on a V100
    (rx dominates: the expert cache streams over the link).

    The handle lookup uses nvmlDeviceGetHandleByIndex_v2 with explicit ctypes
    signatures; a missing symbol or a bad call is contained per card.
    """
    for g in cards:
        rx = tx = None
        vendor_idx = g.get("vendor_idx")
        if lib is not None and vendor_idx is not None:
            try:
                # the ctypes signatures are configured once, when the library
                # is loaded (_nvml) — not per card, every tick
                handle = ctypes.c_void_p()
                get_handle = lib.nvmlDeviceGetHandleByIndex_v2
                if get_handle(int(vendor_idx), ctypes.byref(handle)) == 0:
                    def counter(kind: int) -> float | None:
                        val = ctypes.c_uint()
                        if lib.nvmlDeviceGetPcieThroughput(
                                handle, kind, ctypes.byref(val)) != 0:
                            return None
                        return round(val.value / 1024.0, 1)
                    rx = counter(1)  # NVML_PCIE_UTIL_RX_BYTES
                    tx = counter(0)  # NVML_PCIE_UTIL_TX_BYTES
            except Exception:  # noqa: BLE001 - optional PCIe enrichment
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
# an explicit path wins (RIG_WEB_LSPCI); empty = find on PATH.  A path that
# fails to produce a name is not a successful lookup and is not latched.
_LSPCI = config.LSPCI or None

# nvidia-smi is the one collector that can wedge: a driver hiccup makes it
# exit non-zero, a wedged one hangs until the timeout expires. Both used to
# read as "no cards", so the GPU cards vanished on exactly the ticks the rig
# is watched under load, and a hang re-paid its 2 s timeout every tick inside
# the sequential snapshot pipeline. So a failure keeps the last good answer
# for a grace window and blocks the next launch for a backoff period.  The
# topology (idx/name/vendor_idx) is kept indefinitely; after the grace window
# only the dynamic readings become null.
_NV_LOCK = threading.Lock()
_NV_GRACE_SEC = 10.0   # serve the last good card list this long after a failure
_NV_BACKOFF_SEC = 5.0  # ... and re-launch nvidia-smi no sooner than this
_NV_LOG_SEC = 30.0     # failure log throttle
_NV: dict = {"good": [], "good_ts": 0.0, "fail_ts": 0.0,
             "logged": float("-inf")}

_AMD_VENDOR = "0x1002"


def _lspci_path() -> str | None:
    global _LSPCI
    if config.LSPCI:
        return config.LSPCI
    if _LSPCI:
        return _LSPCI
    found = which_cached("lspci", ttl=60.0)
    if found:
        _LSPCI = found
    return found


def _amd_model_name(pci_slot: str) -> str:
    """Human model name for an AMD card. lspci knows it; sysfs does not.

    Only a successful, parseable lspci answer is cached.  A missing binary or
    a failed invocation returns the generic name for this tick and is retried
    on the next card scan instead of being frozen for the process lifetime.
    """
    global _LSPCI
    if not pci_slot:
        return "AMD GPU"
    with _NAME_LOCK:
        if pci_slot in _NAME_CACHE:
            return _NAME_CACHE[pci_slot]
    path = _lspci_path()
    fallback = f"AMD GPU ({pci_slot})"
    if not path:
        return fallback
    out = run_tool([path, "-s", pci_slot], timeout=3)
    if out is None or out.returncode != 0:
        if not config.LSPCI:
            _LSPCI = None
        return fallback
    line = out.stdout.strip().splitlines()[0] if out.stdout.strip() else ""
    name = ""
    # "06:00.0 VGA compatible controller: <Vendor>, Inc. [BRAND] Cezanne
    #  [Radeon Vega Series ...] (rev c8)" -> "Cezanne [Radeon Vega Series ...]"
    if "controller:" in line:
        desc = line.split("controller:", 1)[1].strip()
        desc = re.sub(r"^.*?\[[^\]]*\]\s*", "", desc)          # drop vendor [BRAND]
        desc = re.sub(r"\s*\(rev [0-9A-Fa-f]+\)\s*$", "", desc)  # drop "(rev c8)"
        name = desc.strip()
    if not name:
        return fallback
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
        _SMI["path"] = which_cached("nvidia-smi", ttl=_SMI_WHICH_SEC)
    return _SMI["path"]


# one line of --format=csv,noheader,nounits:
#   <index>,<name>,<util %>,<mem used>,<mem total>,<temp>,<power>,<power limit>,
#   <enforced power limit>
# csv.reader handles the only free-text field (a quoted name may contain a
# comma).  A row is accepted only with exactly the queried number of columns
# and a wholly valid numeric tail; a half-parsed line is a failed reading,
# not a card with zeros. The 8-column variant (no enforced.power.limit) keeps
# the same strictness — see _query_nvidia's fallback.
_NV_COLUMNS = 9
_NV_COLUMNS_NO_ENFORCED = 8
_NV_NA = {"n/a", "[n/a]", "not supported", "[not supported]",
          "unknown", "[unknown]"}


def _nv_number(token: str, *, integer: bool = False,
               allow_na: bool = True) -> tuple[bool, int | float | None]:
    """(valid, value).  An explicit N/A sensor is valid but reads as None."""
    text = token.strip()
    if allow_na and text.lower() in _NV_NA:
        return True, None
    try:
        value = float(text)
    except (TypeError, ValueError):
        return False, None
    if not math.isfinite(value):
        return False, None
    return True, int(value) if integer else value


def _parse_nvidia(text: str, columns: int = _NV_COLUMNS) -> list[dict]:
    gpus = []
    if not isinstance(text, str):
        return gpus
    try:
        rows = csv.reader(text.splitlines(), skipinitialspace=True, strict=True)
        for fields in rows:
            if not fields or all(not f.strip() for f in fields):
                continue
            if len(fields) != columns:
                continue  # not a card row (or an unquoted comma in the name)
            fields = [f.strip() for f in fields]
            ok_idx, vendor_idx = _nv_number(fields[0], integer=True,
                                            allow_na=False)
            if not ok_idx or vendor_idx is None:
                continue
            parsed = []
            valid = True
            for pos in range(2, columns):
                ok, value = _nv_number(fields[pos], integer=pos in (3, 4, 5))
                if not ok:
                    valid = False
                    break
                parsed.append(value)
            if not valid:
                continue
            if columns >= _NV_COLUMNS:
                # the cap in force beats the configured limit: a software
                # power cap (and any board/driver clamp) shows up in
                # enforced.power.limit, so the card's power bar reads
                # against the watts the card may actually draw
                power_limit = (parsed[6] if parsed[6] is not None
                               else parsed[5])
            else:
                # 8-column fallback: no enforced.power.limit field on this
                # driver, the configured limit is all there is
                power_limit = parsed[5]
            gpus.append({
                "idx": 0,  # renumbered across vendors by _detect
                "vendor_idx": vendor_idx,
                "name": fields[1],
                "util_pct": parsed[0],
                "mem_used_mib": parsed[1],
                "mem_total_mib": parsed[2],
                "temp_c": parsed[3],
                "power_w": parsed[4],
                "power_limit": power_limit,
            })
    except csv.Error:
        # a malformed CSV row must not discard cards parsed before it; the
        # query layer treats an empty parse of a non-empty answer as a failure
        return gpus
    return gpus


# the two --query-gpu field lists: the full 9-field query, and the 8-field
# fallback for a driver that does not know enforced.power.limit
_NV_QUERY_FIELDS = (
    "index,name,utilization.gpu,memory.used,memory.total,"
    "temperature.gpu,power.draw,power.limit,enforced.power.limit")
_NV_QUERY_FIELDS_NO_ENFORCED = (
    "index,name,utilization.gpu,memory.used,memory.total,"
    "temperature.gpu,power.draw,power.limit")


def _query_nvidia() -> tuple[list[dict] | None, str]:
    """One nvidia-smi call, with one 8-field retry on a failed 9-field query.

    Returns (cards, "") on success (an empty list means "no NVIDIA card"),
    (None, reason) when the call itself failed — non-zero exit, timeout, a
    spawn error, or a non-empty answer with no parseable card row.  A missing
    binary is reported separately: it is not a successful empty answer and
    must not erase the topology of cards seen before.
    """
    try:
        path = _smi_path()
    except Exception:  # noqa: BLE001 - a broken PATH probe is "not found"
        path = None
    if path is None:
        return None, "missing"

    def _run(fields: str):
        return run_tool(
            [path, f"--query-gpu={fields}", "--format=csv,noheader,nounits"],
            # 2 s, not more: a wedged driver must not hold the sequential
            # snapshot pipeline hostage (a healthy call takes ~25 ms)
            timeout=2,
        )

    out = _run(_NV_QUERY_FIELDS)
    if out is None:
        # the binary may have vanished or become unrunnable: drop both cache
        # layers so the next attempt really re-probes PATH instead of
        # hammering a dead path for the rest of the TTL
        _SMI["path"] = None
        _SMI["checked"] = float("-inf")
        which_forget("nvidia-smi")
        return None, "timeout/spawn"
    columns = _NV_COLUMNS
    # A driver without enforced.power.limit rejects the whole 9-field query
    # (non-zero exit, or an empty answer): every card would then fall to
    # null topology after the grace window and stay there. Retry ONCE without
    # the ninth field — same timeout, same parsing strictness; the configured
    # power limit is the cap when there is no enforced field to prefer.
    if out.returncode != 0 or not (isinstance(out.stdout, str)
                                   and out.stdout.strip()):
        out2 = _run(_NV_QUERY_FIELDS_NO_ENFORCED)
        if out2 is None:
            _SMI["path"] = None
            _SMI["checked"] = float("-inf")
            which_forget("nvidia-smi")
            return None, "timeout/spawn"
        if out2.returncode != 0:
            return None, f"exit {out2.returncode}"
        out = out2
        columns = _NV_COLUMNS_NO_ENFORCED
    try:
        stdout = out.stdout
        if not isinstance(stdout, str):
            return None, "parse: non-text output"
        cards = _parse_nvidia(stdout, columns)
    except Exception as exc:  # a parser bug is a failed reading, not a crash
        return None, f"parse: {exc}"
    if not cards and stdout.strip():
        return None, "parse: no valid card rows"
    return cards, ""


def _nvidia_failed(now: float, why: str) -> None:
    """Arm the backoff and log the failure, throttled."""
    # 0.0 is the "no failure" sentinel; a real failure at a zero-based fake
    # clock uses a tiny negative stamp so backoff still works there
    fail_ts = now if now != 0.0 else -1e-9
    with _NV_LOCK:
        _NV["fail_ts"] = fail_ts
        logged = _NV["logged"]
        if logged is not None and now - logged < _NV_LOG_SEC:
            return
        _NV["logged"] = now
    _log.warning(
        "nvidia-smi: %s — serving the last good reading for up to %.0f s and "
        "re-launching at most every %.0f s", why, _NV_GRACE_SEC, _NV_BACKOFF_SEC)


_NV_DYNAMIC = ("util_pct", "mem_used_mib", "mem_total_mib", "temp_c",
               "power_w", "power_limit", "pcie_rx_mib_s", "pcie_tx_mib_s")


def _topology_only(card: dict) -> dict:
    """Static card identity with every dynamic reading null after grace."""
    out = dict(card)
    for key in _NV_DYNAMIC:
        out[key] = None
    vendor_idx = out.get("vendor_idx")
    out["pcie_counters"] = _PCIE_OK.get(f"nv:{vendor_idx}", False)
    return out


def _nvidia_last_good(now: float) -> list[dict]:
    """Last successful cards: full readings during grace, topology afterwards.

    The topology is intentionally never aged out.  Only a successful empty
    nvidia-smi answer proves that the cards are gone; a driver/tool failure
    must not make the GPU list vanish from the dashboard.
    """
    with _NV_LOCK:
        cards = [dict(g) for g in _NV["good"]]
        ts = _NV["good_ts"]
    if not cards:
        return []
    if now - ts <= _NV_GRACE_SEC:
        # copies: _detect() renumbers `idx` in place, and the cache has to keep
        # what nvidia-smi actually answered
        return cards
    return [_topology_only(g) for g in cards]


def _collect_nvidia(now: float) -> list[dict]:
    """Cards reported by nvidia-smi (empty when no NVIDIA card is present)."""
    with _NV_LOCK:
        fail_ts = _NV["fail_ts"]
    if fail_ts not in (None, 0.0) and now - fail_ts < _NV_BACKOFF_SEC:
        # backoff: no fork this tick, the previous reading is still good
        return _nvidia_last_good(now)
    try:
        cards, why = _query_nvidia()
    except Exception as exc:  # noqa: BLE001 - a broken probe is a failed reading
        cards, why = None, f"query: {exc}"
    if cards is not None and (not isinstance(cards, list)
                              or any(not isinstance(g, dict) for g in cards)):
        cards, why = None, "query: malformed card list"
    if cards is None:
        if why != "missing":
            _nvidia_failed(now, why)
        return _nvidia_last_good(now)
    if cards:
        # stable topology indices: nvidia-smi numbers its own cards from 0
        # and _detect puts NVIDIA first, so this is also the final host idx
        for i, g in enumerate(cards):
            g["idx"] = i
        # enrich before the good-cache update, so the grace window keeps
        # serving the counters too.  Both the NVML init and the per-card PCIe
        # calls are optional: neither may remove a card from this list.
        try:
            nvml = _nvml()
        except Exception:  # noqa: BLE001 - monkeypatched/broken ctypes
            nvml = None
        try:
            _pcie_counters(nvml, cards)
        except Exception:  # noqa: BLE001 - enrichment is best-effort
            for g in cards:
                g.setdefault("pcie_rx_mib_s", None)
                g.setdefault("pcie_tx_mib_s", None)
                g.setdefault("pcie_counters", False)
        with _NV_LOCK:
            _NV.update(fail_ts=0.0, good=[dict(g) for g in cards],
                       good_ts=time.monotonic())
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

        util = read_int(dev / "gpu_busy_percent")
        used = read_int(dev / "mem_info_vram_used")
        total = read_int(dev / "mem_info_vram_total")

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
                t = read_int(hwmon / "temp1_input")
                if t is not None:
                    temp = round(t / 1000.0)
            if power is None:
                for f in ("power1_average", "power1_input"):
                    p = read_int(hwmon / f)
                    if p is not None:
                        power = round(p / 1_000_000.0, 1)
                        break
            if cap is None:
                c = read_int(hwmon / "power1_cap")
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

        gpus.append({
            "idx": 0,  # renumbered by the caller across vendors
            "name": _amd_model_name(slot),
            # the link state amdgpu does expose (sysfs), whatever the
            # throughput answer is
            "pcie_gen": _gen(_read(dev / "current_link_speed")),
            "pcie_width": read_int(dev / "current_link_width"),
            "pcie_gen_max": _gen(_read(dev / "max_link_speed")),
            "pcie_width_max": read_int(dev / "max_link_width"),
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
        try:
            _rsmi_throughput(_rsmi(), gpus)
        except Exception:  # noqa: BLE001 - RSMI is optional enrichment
            pass
    for g in gpus:
        key = f"amd:{g.get('_slot') or ''}"
        if g.get("pcie_rx_mib_s") is not None or g.get("pcie_tx_mib_s") is not None:
            _PCIE_OK[key] = True
        g["pcie_counters"] = _PCIE_OK.get(key, False)
        g.pop("_slot", None)
    return gpus


_DETECT_LOG_SEC = 30.0
_DETECT_LOG_LOCK = threading.Lock()
_DETECT_LOG_AT = float("-inf")


def _log_detect_failure(vendor: str) -> None:
    """One traceback per backend per interval, not one per collection tick."""
    global _DETECT_LOG_AT
    now = time.monotonic()
    with _DETECT_LOG_LOCK:
        if (_DETECT_LOG_AT is not None
                and now - _DETECT_LOG_AT < _DETECT_LOG_SEC):
            return
        _DETECT_LOG_AT = now
    _log.exception("gpu: %s backend failed", vendor)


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
            _log_detect_failure(vendor)
    for i, g in enumerate(gpus):
        g["idx"] = i
        # vendor_idx is an internal NVML descriptor index, consumed by
        # _pcie_counters during collection; it is not in the API contract and
        # the history projection does not carry it — leaking it would make
        # live snapshots and history incompatible by shape
        g.pop("vendor_idx", None)
    return {"gpus": gpus}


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
