"""ComfyUI integration: the image daemon's status, metrics and control.

ComfyUI runs as its own systemd unit (comfyui.service) on its own port; it
fixes its CUDA device at launch and the GUI cannot move it, so switching the
card rewrites the unit's --cuda-device and restarts the unit — the one honest
way to move the daemon. The unit lives on the rig (deployed by hand, not by
rig-web's deploy): every call below degrades to "not installed" instead of
raising, and the UI hides its tab entirely when that is the answer.
"""
import json
import re
import subprocess
import urllib.request
from pathlib import Path

PORT = 8188
UNIT = "comfyui"
UNIT_PATH = Path("/etc/systemd/system/comfyui.service")


def installed() -> bool:
    return UNIT_PATH.is_file()


def active() -> bool:
    try:
        r = subprocess.run(["systemctl", "is-active", UNIT],
                           capture_output=True, text=True, timeout=5)
    except (OSError, subprocess.TimeoutExpired):
        return False
    return (r.stdout or "").strip() == "active"


def unit_devices() -> list[int]:
    """The --cuda-device list the unit launches with ([] when not named or
    «all»: every visible card). ComfyUI accepts a comma-separated list —
    one instance then spreads a pipeline's parts across those cards (the
    node widgets offer gpu:0/gpu:1); parallel QUEUES still need instances."""
    try:
        text = UNIT_PATH.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return []
    m = re.search(r"--cuda-device[ =]([\d,]+)", text)
    if not m:
        return []
    return [int(x) for x in m.group(1).split(",") if x.strip().isdigit()]


def unit_default_device() -> int | None:
    """The --default-device the unit names (None when it does not)."""
    try:
        text = UNIT_PATH.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return None
    m = re.search(r"--default-device[ =](\d+)", text)
    return int(m.group(1)) if m else None


def _http(path: str, timeout: float = 3.0):
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{PORT}{path}", timeout=timeout) as r:
            return json.loads(r.read().decode())
    except Exception:  # noqa: BLE001 - absent daemon: no metrics, not an error
        return None


def _gib(value) -> float | None:
    try:
        return round(float(value) / 2**30, 1)
    except (TypeError, ValueError):
        return None


def status() -> dict:
    """One poll for the tab: the unit, the versions and the queues."""
    if not installed():
        return {"installed": False, "active": False, "devices_cfg": [],
                "default_device": None, "devices": [], "queue_running": 0,
                "queue_pending": 0}
    stats = _http("/system_stats") if active() else None
    queue = _http("/queue") if active() else None
    system = (stats or {}).get("system") or {}
    devices = []
    for d in (stats or {}).get("devices") or []:
        devices.append({
            "name": str(d.get("name") or ""),
            "type": str(d.get("type") or ""),
            "vram_total_gib": _gib(d.get("vram_total")),
            "vram_free_gib": _gib(d.get("vram_free")),
        })
    return {
        "installed": True,
        "active": bool(stats is not None or active()),
        "devices_cfg": unit_devices(),
        "default_device": unit_default_device(),
        "version": system.get("comfyui_version") or "",
        "python": system.get("python_version") or "",
        "torch": system.get("pytorch_version") or "",
        "ram_total_gib": _gib(system.get("ram_total")),
        "ram_free_gib": _gib(system.get("ram_free")),
        "devices": devices,
        "queue_running": len((queue or {}).get("queue_running") or []),
        "queue_pending": len((queue or {}).get("queue_pending") or []),
    }


def _systemctl(*args: str, timeout: int = 30) -> subprocess.CompletedProcess:
    return subprocess.run(["sudo", "-n", "systemctl", *args],
                          capture_output=True, text=True, timeout=timeout)


def action(what: str) -> str:
    """start / stop / restart the unit; returns its state afterwards."""
    r = _systemctl(what, UNIT)
    if r.returncode != 0:
        raise RuntimeError((r.stderr or r.stdout or "systemctl failed").strip()[:300])
    return "active" if active() else "inactive"


def set_devices(devices: list[int], default: int | None = None) -> None:
    """Rewrite --cuda-device (a comma-separated list) in the unit and
    restart it onto those cards. --default-device is written too when a
    default among them is chosen, removed otherwise."""
    spec = ",".join(str(int(d)) for d in devices)
    text = UNIT_PATH.read_text(encoding="utf-8")
    if re.search(r"--cuda-device[ =][\d,]+", text):
        text = re.sub(r"--cuda-device[ =][\d,]+", f"--cuda-device {spec}", text)
    elif "main.py" in text:
        text = re.sub(r"(main\.py[^\n]*)", rf"\1 --cuda-device {spec}", text, count=1)
    else:
        raise RuntimeError("unit has no main.py ExecStart to extend")
    text = re.sub(r"\s*--default-device[ =]\d+", "", text)
    if default is not None:
        text = re.sub(r"(main\.py[^\n]*)", rf"\1 --default-device {int(default)}", text, count=1)
    tmp = Path("/tmp/comfyui.service.rigweb")
    tmp.write_text(text, encoding="utf-8")
    r = subprocess.run(["sudo", "-n", "cp", str(tmp), str(UNIT_PATH)],
                       capture_output=True, text=True, timeout=10)
    if r.returncode != 0:
        raise RuntimeError((r.stderr or "cannot write the unit").strip()[:300])
    _systemctl("daemon-reload")
    action("restart")
