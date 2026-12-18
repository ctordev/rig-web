"""Native engine stop — the rig-stop.sh steps, in-process.

``RIG_WEB_STOP_SCRIPT`` overrides it with an external script when set; the
empty default stops in-process.

The steps mirror rig-stop.sh — the order and the pauses matter (supervisor
first, then an early TERM of the serving process, then whoever holds the
engine ports, then the orphans, then the port-free wait):

  1) ``<STRATA_DIR>/bin/strata launch --stop`` — best effort (a missing
     supervisor or a failing call is not an error: the engine may never have
     been supervisor-launched);
  2) SIGTERM of «serve/server.py --engine strata», pause 2 s;
  3) per port (the engine port, then the vision port 8081): SIGTERM in up to
     6 one-second rounds, then SIGKILL of whoever still holds it;
  4) orphans (ENGINE_PATTERNS): a TERM round and a KILL round, pause 3 s;
  5) wait up to 30 s for the ports to free.

Safety: only the CURRENT user's processes are signalled (``pkill`` without
root behaves the same way), only those matching the patterns or holding the
ports, and never this process; a pid whose owner cannot be verified is left
alone. Returns ``ok=False`` when the ports are still held after the budget —
strata.py surfaces that through its failure reply.
"""
import logging
import os
import signal
import subprocess
import time
from pathlib import Path

import psutil

_log = logging.getLogger("rig-web.rigstop")

# cmdline substrings from rig-stop.sh, in its order. strata-hy4 is kept for
# parity with the script: the family is gone from the rig, the pattern is
# harmless.
ENGINE_PATTERNS = (
    "serve/server.py --engine strata",
    "engine-cuda12/strata --serve",
    "strata-hy4 --serve",
    "strata-vision --mmproj",
)
# the script's second port: the vision engine's (8081). The first port comes
# from config.ENGINE_PORT at the call site, not from here.
VISION_PORT = 8081

_SUPERVISOR_TIMEOUT_SEC = 15.0
_EARLY_TERM_PAUSE_SEC = 2.0
_PORT_TERM_ROUNDS = 6
_ORPHAN_PAUSE_SEC = 3.0
_PORT_FREE_WAIT_SEC = 30.0
_DEFAULT_BUDGET_SEC = 90.0

_SELF_PID = os.getpid()


def _own_uid() -> int:
    return os.getuid()


def _matches_owner(proc, uid: int) -> bool:
    """True only when the owner is verified to be ours. pkill without root
    signals the caller's processes and nothing else; a pid whose uid we
    cannot read is left alone (AccessDenied and friends)."""
    try:
        return proc.uids().real == uid
    except Exception:  # noqa: BLE001 - an unverifiable owner is not a target
        return False


def _matching_pids(patterns) -> list:
    """pids of current-user processes whose cmdline contains a pattern."""
    out = []
    uid = _own_uid()
    try:
        procs = psutil.process_iter(["pid", "cmdline"])
    except Exception:  # noqa: BLE001 - a broken scan must not crash the stop
        _log.exception("rigstop: process_iter failed; pattern steps skipped")
        return out
    for p in procs:
        try:
            pid = p.info.get("pid")
            if not pid or pid == _SELF_PID:
                continue
            cmd = " ".join(p.info.get("cmdline") or [])
            if not cmd or not any(pat in cmd for pat in patterns):
                continue
            if not _matches_owner(p, uid):
                continue
            out.append(pid)
        except (psutil.NoSuchProcess, psutil.AccessDenied, psutil.ZombieProcess):
            continue
    return out


def _port_holders(ports) -> dict:
    """{port: [pids]} of current-user LISTEN sockets on the given ports.

    Same visibility rules as `ss -tlnp` without root: foreign sockets carry
    no pid and are skipped, and a pid whose owner cannot be verified is not
    a target. This process never kills its own listener (a misconfigured
    ENGINE_PORT equal to our own bind port must not take rig-web down)."""
    holders = {int(p): [] for p in ports}
    uid = _own_uid()
    try:
        conns = psutil.net_connections(kind="inet")
    except Exception:  # noqa: BLE001 - same discipline as the script's ss
        _log.exception("rigstop: net_connections unavailable; port step skipped")
        return holders
    for c in conns:
        try:
            if not c.laddr or c.laddr.port not in holders:
                continue
            if "LISTEN" not in str(c.status).upper():
                continue
            pid = c.pid
            if not pid or pid == _SELF_PID:
                continue
            if not _matches_owner(psutil.Process(pid), uid):
                continue
            if pid not in holders[c.laddr.port]:
                holders[c.laddr.port].append(pid)
        except (psutil.NoSuchProcess, psutil.AccessDenied, OSError):
            continue
    return holders


def _send(pids, sig) -> list:
    """Signal each pid; a process that vanished meanwhile is not an error."""
    sent = []
    for pid in pids:
        try:
            os.kill(pid, sig)
            sent.append(pid)
        except (ProcessLookupError, PermissionError, OSError):
            continue
    return sent


def _supervisor_stop(strata_dir) -> str | None:
    """``<STRATA_DIR>/bin/strata launch --stop`` — best effort, like the
    script (it redirects everything to /dev/null; we keep a warning line so
    a broken supervisor shows in the journal)."""
    binary = Path(strata_dir) / "bin" / "strata"
    if not binary.is_file():
        return None
    try:
        r = subprocess.run([str(binary), "launch", "--stop"],
                           capture_output=True, text=True,
                           timeout=_SUPERVISOR_TIMEOUT_SEC,
                           cwd=str(Path(strata_dir)))
    except (OSError, subprocess.TimeoutExpired) as exc:
        _log.warning("rigstop: supervisor stop failed: %s", exc)
        return None
    if r.returncode != 0:
        _log.warning("rigstop: supervisor stop rc=%s: %s",
                     r.returncode, (r.stderr or r.stdout or "").strip()[:200])
    return (r.stderr or r.stdout or "").strip()[:200] or None


def stop_engine(ports, strata_dir, *, deadline=None,
                _sleep=time.sleep) -> dict:
    """Run the five rig-stop.sh steps natively.

    ``ports`` — the ports whose listeners are killed (the engine port first,
    then the vision port); ``strata_dir`` — where ``bin/strata`` may live;
    ``deadline`` — a monotonic instant after which the run gives up and
    reports ``timeout=True`` (the caller re-checks the engine, as it does
    after a script timeout). Returns ``{"ok", "timeout", "detail", "killed"}``:
    ok=True means the ports ended up free (or nothing held them).
    """
    if deadline is None:
        deadline = time.monotonic() + _DEFAULT_BUDGET_SEC
    # dedupe, keep order: a misconfigured equal-port pair must not run twice
    ports = tuple(dict.fromkeys(int(p) for p in ports))
    killed: list = []
    detail_parts: list = []

    def _over() -> bool:
        return time.monotonic() >= deadline

    def _timed_out(step: str) -> dict:
        return {"ok": False, "timeout": True,
                "detail": f"deadline passed during: {step}",
                "killed": sorted(set(killed))}

    # 1) the supervisor's own instance, if it was launched that way
    note = _supervisor_stop(strata_dir)
    if note:
        detail_parts.append(f"supervisor: {note}")
    if _over():
        return _timed_out("supervisor stop")

    # 2) a server.py that is starting or serving (not necessarily listening)
    pids = _matching_pids(ENGINE_PATTERNS[:1])
    killed += _send(pids, signal.SIGTERM)
    _sleep(_EARLY_TERM_PAUSE_SEC)
    if _over():
        return _timed_out("early TERM of the serving process")

    # 3) whoever still holds the ports: TERM rounds, then KILL
    for port in ports:
        for _round in range(_PORT_TERM_ROUNDS):
            holders = _port_holders((port,))[port]
            if not holders:
                break
            killed += _send(holders, signal.SIGTERM)
            _sleep(1.0)
            if _over():
                return _timed_out(f"TERM rounds for port {port}")
        holders = _port_holders((port,))[port]
        if holders:
            killed += _send(holders, signal.SIGKILL)
            detail_parts.append(f"port {port}: KILL {holders}")

    # 4) orphan engine and vision processes of any model
    for sig in (signal.SIGTERM, signal.SIGKILL):
        pids = _matching_pids(ENGINE_PATTERNS)
        killed += _send(pids, sig)
        _sleep(_ORPHAN_PAUSE_SEC)
        if _over():
            return _timed_out(f"orphan {sig.name} round")

    # 5) wait for the ports to free (the script: up to 30 s)
    wait_until = min(deadline, time.monotonic() + _PORT_FREE_WAIT_SEC)
    held = ports
    remaining: dict = {}
    while held and time.monotonic() < wait_until:
        remaining = _port_holders(held)
        held = tuple(p for p in ports if remaining.get(p))
        if held:
            _sleep(1.0)
    if held and _over():
        # The deadline passed while waiting for the ports to free — that is a
        # timeout, not a refusal: the caller re-checks the engine and answers
        # per contract (success/503), not a bare 500 from the refusal branch.
        return _timed_out("port-free wait")
    if held:
        detail_parts.append("ports still held: " + ", ".join(
            f"{p} (pid {remaining.get(p)})" for p in held))

    result = {
        "ok": not held,
        "timeout": False,
        "detail": "; ".join(detail_parts),
        "killed": sorted(set(killed)),
    }
    _log.info("rigstop: done ok=%s killed=%s detail=%s",
              result["ok"], result["killed"] or "none", result["detail"] or "-")
    return result
