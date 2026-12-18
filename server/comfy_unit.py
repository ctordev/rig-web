"""ComfyUI systemd unit: state, card pinning and the privileged rewrite.

``import comfy`` re-exports everything here. The facade owns ``UNIT_PATH``
(the tests patch it through ``comfy.UNIT_PATH``), so the unit functions
below reach it via a function-level ``import comfy`` and read it as
``comfy.UNIT_PATH`` — a single storage that stays live under the patches.
"""
import logging
import os
import re
import subprocess
import tempfile
import threading
import time
from pathlib import Path

UNIT = "comfyui"

_log = logging.getLogger("rig-web.comfy")

# A --cuda-device value: either the literal «all» or a list of card indices
# separated by commas and/or whitespace. The list form must be consumed
# whole by both the reader and the rewriter: «0, 1, 2, 3» with a partial
# match would leave a tail («--cuda-device all, 2, 3») in the unit.
_CUDA_LIST = r"\d[\d,]*(?:[ \t]+[\d,]+)*"
_CUDA_VALUE = rf"(?:{_CUDA_LIST}|all\b|\S+)"

# the whole set_devices operation (read -> edit -> backup -> write ->
# daemon-reload -> restart) is serialized, the same way vpn.py serializes
# its toggle: two concurrent POSTs would interleave their read-modify-write,
# the backup would capture the intermediate state, and one call's rollback
# would erase the other's change.
_device_lock = threading.Lock()


# --------------------------------------------------------------------- unit

def installed() -> bool:
    import comfy  # the facade owns UNIT_PATH (the tests patch it there)
    return comfy.UNIT_PATH.is_file()


def _unit_props() -> dict[str, str]:
    """systemctl show as a dict; {} when the unit cannot be queried."""
    props = ("ActiveState", "SubState", "Result", "NRestarts", "MainPID",
             "MemoryCurrent", "CPUUsageNSec", "TasksCurrent",
             "ExecMainStartTimestampMonotonic")
    try:
        r = subprocess.run(["systemctl", "show", UNIT,
                            *[f"--property={p}" for p in props]],
                           capture_output=True, text=True, timeout=5)
    except (OSError, subprocess.TimeoutExpired):
        return {}
    out: dict[str, str] = {}
    for line in (r.stdout or "").splitlines():
        key, _, value = line.partition("=")
        if key:
            out[key] = value
    return out


def _num(value: str | None) -> float | None:
    try:
        return float(value)  # type: ignore[arg-type]
    except (TypeError, ValueError):
        return None


def active() -> bool:
    return _unit_props().get("ActiveState") == "active"


def _uptime_sec(mono_us: str | None) -> float | None:
    """Seconds since the unit entered its active state."""
    mono = _num(mono_us)
    if not mono:
        return None
    try:
        with open("/proc/uptime", "r", encoding="ascii") as fh:
            boot = float(fh.read().split()[0])
    except (OSError, ValueError, IndexError):
        return None
    return max(0.0, boot - mono / 1_000_000)


def _unit_text() -> str | None:
    """The unit file text; None when it cannot be read. One read feeds every
    lookup of a status poll instead of re-reading the file per getter."""
    import comfy
    try:
        return comfy.UNIT_PATH.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return None


def unit_devices(text: str | None = None) -> list[int]:
    """The --cuda-device list the unit launches with ([] when not named or
    «all»: every visible card). ComfyUI accepts a comma-separated list —
    one instance then spreads a pipeline's parts across those cards (the
    node widgets offer gpu:0/gpu:1); parallel QUEUES still need instances.
    ``text`` carries an already-read unit file; None reads it now."""
    if text is None:
        text = _unit_text()
    if text is None:
        return []
    # tolerate commas and/or spaces inside the list («--cuda-device 0, 1, 2»
    # from a hand-edited unit); the value stops at the newline, never at a
    # space, and every index of a 3+ card list must be read.
    m = re.search(rf"--cuda-device[ =]({_CUDA_LIST})", text)
    if not m:
        return []
    return [int(x) for x in re.findall(r"\d+", m.group(1))]


def unit_default_device(text: str | None = None) -> int | None:
    """The --default-device the unit names (None when it does not).
    ``text`` carries an already-read unit file; None reads it now."""
    if text is None:
        text = _unit_text()
    if text is None:
        return None
    m = re.search(r"--default-device[ =](\d+)", text)
    return int(m.group(1)) if m else None


# ------------------------------------------------------------------- cards
# nvidia-smi numbers cards in PCI order, but CUDA/torch enumerates them in its
# own order (on a mixed V100 + RTX rig the consumer card lands last), and
# ComfyUI's main.py rewrites CUDA_VISIBLE_DEVICES from a concrete --cuda-device
# as bare indices in that torch order — so an index written to --cuda-device
# does not mean the card the user picked in the UI. The unit therefore keeps
# --cuda-device «all» (ComfyUI then leaves CUDA_VISIBLE_DEVICES alone) and
# pins the chosen cards by UUID through that variable — unambiguous,
# order-independent; with no pin the daemon simply runs every card, out of the
# box. These helpers translate between the host (nvidia-smi) index space the
# UI speaks and the pinned list the unit carries.

_GPU_TTL_SEC = 30.0
# A failed launch (missing binary, wedged driver, timeout) is cached like a
# success — briefly: an unpinned unit's status() poll would otherwise pay
# the 5 s timeout on every poll while the driver is down (the same shape as
# the GPU collector's nvidia-smi backoff).
_GPU_FAIL_TTL_SEC = 5.0
_GPU: dict = {"info": {}, "ts": 0.0, "fail_ts": None}


def _smi_path() -> str:
    """The nvidia-smi binary: the shared path the GPU collector resolves
    (RIG_WEB_NVIDIA_SMI or its cached PATH probe); the bare name is the
    fallback when the collectors plane cannot answer."""
    try:
        from collectors.gpu import _smi_path as shared_smi_path
        path = shared_smi_path()
        if path:
            return path
    except Exception:  # noqa: BLE001 - a broken collector import must not
        pass            # take the unit plane down with it
    return "nvidia-smi"


def _gpu_info() -> dict[int, dict]:
    """host (nvidia-smi) index -> {"uuid", "name"}, cached briefly. Empty when
    nvidia-smi is unavailable, which simply disables pinning."""
    now = time.monotonic()
    if _GPU["info"] and now - _GPU["ts"] < _GPU_TTL_SEC:
        return _GPU["info"]
    if _GPU["fail_ts"] is not None \
            and now - _GPU["fail_ts"] < _GPU_FAIL_TTL_SEC:
        return _GPU["info"]
    try:
        out = subprocess.run(
            [_smi_path(), "--query-gpu=index,uuid,name", "--format=csv,noheader"],
            capture_output=True, text=True, timeout=5,
        )
    except Exception:  # noqa: BLE001 - a wedged driver must not raise here
        _GPU["fail_ts"] = now
        return _GPU["info"]
    found: dict[int, dict] = {}
    if out.returncode == 0:
        for line in out.stdout.splitlines():
            parts = [p.strip() for p in line.split(",", 2)]
            if len(parts) == 3 and parts[0].isdigit():
                found[int(parts[0])] = {"uuid": parts[1], "name": parts[2]}
    if found:
        _GPU["info"] = found
        _GPU["ts"] = now
        _GPU["fail_ts"] = None
    else:
        # A non-zero exit (or an unparseable answer) is a failure like a
        # timeout: back off instead of launching nvidia-smi on every poll.
        _GPU["fail_ts"] = now
    return found or _GPU["info"]


def _visible_uuids(text: str) -> list[str]:
    m = re.search(r"^\s*Environment=CUDA_VISIBLE_DEVICES=(\S+)\s*$", text, re.M)
    if not m:
        return []
    return [u.strip() for u in m.group(1).split(",") if u.strip()]


def unit_pinned_hosts() -> tuple[list[int], int | None]:
    """The chosen cards as host (nvidia-smi) indices in the order the daemon
    sees them (cuda:0..n-1), plus the default card's host index. A pinned unit
    answers from CUDA_VISIBLE_DEVICES; a legacy unit without the pin falls back
    to reading --cuda-device as host indices (the old, order-dependent
    behaviour) so nothing regresses before the next re-apply."""
    text = _unit_text()
    if text is None:
        return [], None
    uuids = _visible_uuids(text)
    if uuids:
        # A live pin whose UUIDs cannot be mapped (nvidia-smi down and the
        # cache empty) reports as "no cards chosen": devices_cfg is a
        # list[int] the UI matches against host GPU indices, so returning the
        # UUID strings would break the API contract — showing the pin
        # honestly needs a new API field (deferred as a feature).
        rev = {v["uuid"]: h for h, v in _gpu_info().items()}
        hosts = [rev[u] for u in uuids if u in rev]
        # no --default-device is written: ComfyUI defaults to cuda:0,
        # i.e. the first card of the pin list
        return hosts, (hosts[0] if hosts else None)
    # the one read feeds both legacy lookups — status() polls this every
    # second while the tab is open.
    return unit_devices(text), unit_default_device(text)


# ------------------------------------------------------------------- control

def _systemctl(*args: str, timeout: int = 30) -> subprocess.CompletedProcess:
    return subprocess.run(["sudo", "-n", "systemctl", *args],
                          capture_output=True, text=True, timeout=timeout)


def action(what: str) -> str:
    """start / stop / restart the unit; returns its state afterwards."""
    r = _systemctl(what, UNIT)
    if r.returncode != 0:
        raise RuntimeError((r.stderr or r.stdout or "systemctl failed").strip()[:300])
    return "active" if active() else "inactive"


def _backup_unit(bak: Path) -> bool:
    """Copy the unit to its ``.rigweb-bak`` backup before set_devices
    rewrites it.

    The rewrite goes through a privileged cp; without the previous text
    saved next to the file, a failed daemon-reload/restart would leave the
    daemon on a configuration nobody can restore by hand. Best effort: a
    failed backup only costs the rollback, never the change itself.
    """
    import comfy
    try:
        r = subprocess.run(["sudo", "-n", "cp", "--", str(comfy.UNIT_PATH), str(bak)],
                           capture_output=True, text=True, timeout=10)
    except (OSError, subprocess.TimeoutExpired):
        _log.warning("comfy: unit backup failed: cannot run sudo cp")
        return False
    if r.returncode != 0:
        _log.warning("comfy: unit backup failed: %s",
                     (r.stderr or r.stdout or "cp failed").strip()[:200])
        return False
    return True


def _rollback_unit(bak: Path, backed_up: bool, *,
                   bring_back: bool = False) -> str:
    """Restore the unit from the backup, reload systemd and — when the
    failed change left the daemon down (bring_back) — retry its restart.

    Returns a human-readable status for the caller's error message: a
    restored unit vs a half-written one, and whether the daemon is back up.
    The daemon-reload and the retry restart are best effort — the file
    restore already happened; a failing systemd must not mask the original
    failure.
    """
    import comfy
    if not backed_up or not bak.is_file():
        return "no unit backup: rollback impossible"
    try:
        r = subprocess.run(["sudo", "-n", "cp", "--", str(bak), str(comfy.UNIT_PATH)],
                           capture_output=True, text=True, timeout=10)
        if r.returncode != 0:
            return ("rollback failed: "
                    + (r.stderr or r.stdout or "cp failed").strip()[:200])
    except (OSError, subprocess.TimeoutExpired) as exc:
        return f"rollback failed: {exc}"
    try:
        _systemctl("daemon-reload")
    except Exception:  # noqa: BLE001 - the restore itself already happened
        pass
    if not bring_back:
        # The daemon never went down (the change failed before the restart):
        # it keeps running the previous configuration.
        return ("unit restored from backup, "
                "ComfyUI still runs on the previous card configuration")
    # the failed restart left the daemon down — restoring the file alone
    # would not bring it back. Retry best effort and report the actual
    # outcome: an honest «still down» beats a false «running».
    try:
        state = action("restart")
    except Exception as exc:  # noqa: BLE001 - the retry failed too
        return ("unit restored from backup, but ComfyUI did not come up "
                f"after the retried restart ({exc}) — manual intervention "
                "needed")
    if state == "active":
        return ("unit restored from backup, ComfyUI restarted on the "
                "previous card configuration")
    return ("unit restored from backup, but ComfyUI is not active after the "
            f"retried restart (state: {state}) — manual intervention needed")


def set_devices(devices: list[int], default: int | None = None) -> None:
    """Pin the chosen cards (host indices) by UUID in the unit and restart.

    --cuda-device stays «all» (ComfyUI's main.py rewrites CUDA_VISIBLE_DEVICES
    from a concrete --cuda-device as bare indices in torch's own enumeration
    order, which defeats any external pin), so the UUID pin in
    Environment=CUDA_VISIBLE_DEVICES is the single source of truth: torch sees
    exactly those cards as cuda:0..n-1 regardless of its enumeration order,
    and the default is the first pinned card. An empty selection removes the
    pin — the unit then runs every card, out of the box. Removing a pin that
    was never set is a no-op on the file: the regex simply matches nothing and
    the unit still converges to «all cards» (the restart happens either way,
    so the change stays idempotent).

    The whole operation is serialized by ``_device_lock``."""
    with _device_lock:
        import comfy
        try:
            text = comfy.UNIT_PATH.read_text(encoding="utf-8")
        except UnicodeDecodeError as exc:
            # The readers above parse with errors="replace" because they only
            # read; this text is written back, so replacement characters would
            # corrupt the unit — refuse instead (app.py answers 502 with it).
            raise RuntimeError(
                f"cannot edit the unit: it is not valid UTF-8 ({exc})") from exc
        # the --cuda-device addition must land on the ExecStart line that runs
        # main.py only: a bare "main.py" search also matches a comment above it
        # and would corrupt the unit. No such line — nothing to extend, say so.
        exec_re = re.compile(r"^\s*ExecStart=.*main\.py.*$", re.M)
        # the value may be «all» or a comma/space-separated index list
        # («--cuda-device 0, 1, 2, 3» from a hand-edited unit); the pattern
        # must cover the whole list, or the rewrite would leave its tail
        # («all, 2, 3») behind.
        cuda_re = re.compile(rf"--cuda-device[ =]{_CUDA_VALUE}")
        if cuda_re.search(text):
            text = cuda_re.sub("--cuda-device all", text)
        elif exec_re.search(text):
            text = exec_re.sub(r"\g<0> --cuda-device all", text, count=1)
        else:
            raise RuntimeError("unit has no main.py ExecStart to extend")
        text = re.sub(r"\s*--default-device[ =]\d+", "", text)
        env_re = re.compile(r"^\s*Environment=CUDA_VISIBLE_DEVICES=[^\n]*\n?", re.M)
        if devices:
            umap = _gpu_info()
            missing = [int(d) for d in devices if int(d) not in umap]
            if missing:
                raise RuntimeError(f"no UUID for cards {missing}; "
                                   "cannot pin them")
            # ComfyUI defaults to cuda:0, i.e. the first visible card, so the
            # default is ordered first in the pin list.
            order = ([default] + [d for d in devices if d != default]) \
                if default is not None and default in devices else list(devices)
            line = "Environment=CUDA_VISIBLE_DEVICES=" + \
                ",".join(umap[int(d)]["uuid"] for d in order) + "\n"
            if env_re.search(text):
                text = env_re.sub(line, text, count=1)
            else:
                text = re.sub(r"(^ExecStart=[^\n]*\n)", rf"\1{line}",
                              text, count=1, flags=re.M)
        else:
            text = env_re.sub("", text, count=1)
        # keep the previous unit text next to the file before overwriting it, so
        # a failed daemon-reload/restart below can roll back instead of leaving
        # the daemon on a configuration nobody can restore by hand.
        bak = comfy.UNIT_PATH.parent / (comfy.UNIT_PATH.name + ".rigweb-bak")
        backed_up = _backup_unit(bak)
        # mkstemp gives an unpredictable 0600 path, so the privileged copy
        # cannot be redirected through a pre-created symlink.
        fd, tmp = tempfile.mkstemp(prefix="rigweb-comfyui-", suffix=".service")
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as fh:
                fh.write(text)
            r = subprocess.run(["sudo", "-n", "cp", "--", tmp, str(comfy.UNIT_PATH)],
                               capture_output=True, text=True, timeout=10)
        finally:
            try:
                os.unlink(tmp)
            except OSError:
                pass
        if r.returncode != 0:
            raise RuntimeError((r.stderr or "cannot write the unit").strip()[:300])
        # a failed daemon-reload would restart the daemon on a half-loaded
        # configuration with the old unit text already gone: check it and
        # roll the file back when it fails.
        try:
            r = _systemctl("daemon-reload")
            detail = "" if r.returncode == 0 else \
                (r.stderr or r.stdout or "daemon-reload failed").strip()[:300]
        except Exception as exc:  # noqa: BLE001 - a sudo/systemd error is a reload failure
            detail = f"daemon-reload failed: {exc}"
        if detail:
            # The daemon never went down here (the restart below is what
            # brings it up), so the rollback does not retry a restart.
            raise RuntimeError(
                f"comfyui: {detail}; {_rollback_unit(bak, backed_up)}")
        try:
            state = action("restart")
        except Exception as exc:  # noqa: BLE001 - any restart failure rolls back
            # the failed restart left the daemon down — the rollback must
            # bring it back (best effort) and say what actually happened.
            raise RuntimeError(
                f"comfyui: restart failed ({exc}); "
                f"{_rollback_unit(bak, backed_up, bring_back=True)}") from exc
        if state != "active":
            # systemctl accepted the restart (rc=0) but the daemon did not
            # come up: reporting success would hide a down ComfyUI behind a
            # changed unit — the same rollback as a failed restart.
            raise RuntimeError(
                f"comfyui: restart finished with the daemon {state}; "
                f"{_rollback_unit(bak, backed_up, bring_back=True)}")
