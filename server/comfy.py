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


def unit_device() -> int | None:
    """The --cuda-device the unit launches with (None when not named)."""
    try:
        text = UNIT_PATH.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return None
    m = re.search(r"--cuda-device[ =](\d+)", text)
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
        return {"installed": False, "active": False, "device": None,
                "devices": [], "queue_running": 0, "queue_pending": 0}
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
        "device": unit_device(),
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


def set_device(index: int) -> None:
    """Rewrite --cuda-device in the unit and restart it onto that card."""
    text = UNIT_PATH.read_text(encoding="utf-8")
    if re.search(r"--cuda-device[ =]\d+", text):
        text = re.sub(r"--cuda-device[ =]\d+", f"--cuda-device {index}", text)
    elif "main.py" in text:
        text = re.sub(r"(main\.py[^\n]*)", rf"\1 --cuda-device {index}", text, count=1)
    else:
        raise RuntimeError("unit has no main.py ExecStart to extend")
    tmp = Path("/tmp/comfyui.service.rigweb")
    tmp.write_text(text, encoding="utf-8")
    r = subprocess.run(["sudo", "-n", "cp", str(tmp), str(UNIT_PATH)],
                       capture_output=True, text=True, timeout=10)
    if r.returncode != 0:
        raise RuntimeError((r.stderr or "cannot write the unit").strip()[:300])
    _systemctl("daemon-reload")
    action("restart")
