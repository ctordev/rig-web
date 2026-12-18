"""POST /api/power: the rig's reboot/shutdown.

All the block's logic (default commands, RIG_WEB_POWER_* override parsing,
sudo -n preflight, delayed start, audit line) lives here in handle_power;
app.py keeps the thin api_power handler (include_router is deliberately not
used: FastAPI 0.165 puts a lazy _IncludedRouter stub in app.routes instead
of the concrete routes). The module does not import app (no cyclic import).
"""
import logging
import shlex
import subprocess
import threading

from fastapi import Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel

import config
from _audit import _client_host

# The logger name is deliberately "rig-web.app": the journal's audit lines
# must not change their shape because of where the block lives.
_log = logging.getLogger("rig-web.app")

# The defaults elevate through passwordless sudo (the rig's NOPASSWD rule);
# RIG_WEB_POWER_REBOOT_CMD / RIG_WEB_POWER_SHUTDOWN_CMD replace either one
# wholesale (a shell-quoted command string), and RIG_WEB_POWER_ENABLED=0
# answers 403 — for a machine where the power tab must not exist at all.
_DEFAULT_POWER_CMDS = {
    "reboot": ["sudo", "-n", "/sbin/reboot"],
    "shutdown": ["sudo", "-n", "/sbin/shutdown", "-h", "now"],
}


def _split_power_cmd(name: str, raw: str) -> list[str]:
    if not raw.strip():
        return []
    try:
        return shlex.split(raw)
    except ValueError as exc:
        # an unbalanced quote and the like: wrap it so the answer names the
        # variable instead of a bare ValueError
        raise ValueError(f"{name}: {exc}") from None


def _action_power_cmd(action: str) -> tuple[list[str], str]:
    """(argv, shell line for /bin/sh -c) for one power action.

    Only the selected action's override is parsed: a broken
    RIG_WEB_POWER_SHUTDOWN_CMD must not break reboot.  An override is a
    shell command line, so shlex.split here is validation only (an
    unbalanced quote raises ValueError naming the variable); execution
    uses the original string, because rebuilding it through shlex.join
    would lose shell semantics (quoting, pipes).  A whitespace-only
    override keeps the default instead of running "sleep 1; " — a shell
    syntax error answered back as ok:true."""
    if action == "reboot":
        var, raw = "RIG_WEB_POWER_REBOOT_CMD", config.POWER_REBOOT_CMD
    else:
        var, raw = "RIG_WEB_POWER_SHUTDOWN_CMD", config.POWER_SHUTDOWN_CMD
    argv = _split_power_cmd(var, raw)
    if argv:
        return argv, raw.strip()
    default = _DEFAULT_POWER_CMDS[action]
    return list(default), shlex.join(default)


class PowerRequest(BaseModel):
    action: str


def handle_power(req: PowerRequest, request: Request = None):
    # request defaults: tests call the handler directly without an ASGI scope
    if config.POWER_ENABLED != "1":
        return JSONResponse(
            {"ok": False, "error": "power actions disabled (RIG_WEB_POWER_ENABLED=0)"},
            status_code=403)
    if req.action not in _DEFAULT_POWER_CMDS:
        return JSONResponse({"ok": False, "error": f"unknown action: {req.action}"},
                            status_code=400)
    try:
        argv, shell_line = _action_power_cmd(req.action)
    except ValueError as exc:
        return JSONResponse(
            {"ok": False, "error": f"invalid power command: {exc}"},
            status_code=502)
    if config.fake_flag():
        return JSONResponse({"ok": True, "fake": True, "action": req.action})
    # preflight only when the command itself elevates: an explicit
    # RIG_WEB_POWER_*_CMD may run as root or through another mechanism, and a
    # sudo probe would veto it for the wrong reason. Passwordless sudo must
    # not prompt (the rig has NOPASSWD: ALL); a timeout too — a hung sudo
    # (NSS/LDAP stall) must not pin this thread
    if argv and argv[0] == "sudo":
        try:
            pre = subprocess.run(["sudo", "-n", "true"], capture_output=True,
                                 text=True, timeout=5)
        except subprocess.TimeoutExpired:
            return JSONResponse({"ok": False, "error": "sudo preflight timed out"},
                                status_code=502)
        except OSError as exc:  # no sudo binary at all
            return JSONResponse({"ok": False, "error": f"passwordless sudo unavailable: {exc}"},
                                status_code=502)
        if pre.returncode != 0:
            err = (pre.stderr or "").strip().replace("\n", " ")[:200]
            return JSONResponse({"ok": False, "error": f"passwordless sudo unavailable: {err}"}, status_code=502)
    # detached with a 1 s delay: the HTTP response must reach the client
    # before the network interface goes away
    try:
        proc = subprocess.Popen(
            ["/bin/sh", "-c", f"sleep 1; {shell_line}"],
            start_new_session=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
    except OSError as exc:  # fork failed / no /bin/sh: say so, no traceback
        return JSONResponse({"ok": False, "error": f"failed to start: {exc}"},
                            status_code=502)
    # Nobody waits for the detached child in the foreground, so without a
    # reap it stays a zombie until the service exits; a daemon thread per
    # request collects its exit status
    threading.Thread(target=proc.wait, daemon=True).start()
    _log.info("audit: power %s from %s: scheduled (delay 1s)",
              req.action, _client_host(request))
    return JSONResponse({"ok": True, "action": req.action, "delay_s": 1})
