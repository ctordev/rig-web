"""POST /api/power: reboot/shutdown рига (R3: вынос из app.py).

Чистый рефакторинг, поведение не меняется: вся логика блока (дефолтные
команды, разбор RIG_WEB_POWER_* оверрайдов, preflight sudo -n, запуск с
задержкой, audit-строка) живёт здесь в handle_power; app.py оставляет
тонкий хендлер api_power, зарегистрированный тем же декоратором @api.post,
поэтому список маршрутов и OpenAPI-схема прежние.  Маршрут не подключается
через include_router намеренно: FastAPI 0.165 кладёт в app.routes ленивую
заглушку _IncludedRouter вместо конкретных маршрутов.  Модуль не импортирует
app (циклических импортов нет).
"""
import logging
import shlex
import subprocess

from fastapi import Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel

import config
from _audit import _client_host

# Имя логгера намеренно «rig-web.app»: audit-строки журнала не должны менять
# вид после выноса блока в модуль (ноль изменения поведения).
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
        # незакрытая кавычка и т.п.: раньше ValueError улетал в 500 без JSON
        raise ValueError(f"{name}: {exc}") from None


def _power_cmds() -> dict[str, list[str]]:
    cmds = dict(_DEFAULT_POWER_CMDS)
    # a whitespace-only override shlex.split()s to [] and Popen would run
    # "sleep 1; " — a shell syntax error answered back as ok:true; an override
    # that splits to nothing keeps the default instead
    reboot = _split_power_cmd("RIG_WEB_POWER_REBOOT_CMD",
                              config.POWER_REBOOT_CMD)
    shutdown = _split_power_cmd("RIG_WEB_POWER_SHUTDOWN_CMD",
                                config.POWER_SHUTDOWN_CMD)
    if reboot:
        cmds["reboot"] = reboot
    if shutdown:
        cmds["shutdown"] = shutdown
    return cmds


class PowerRequest(BaseModel):
    action: str


def handle_power(req: PowerRequest, request: Request = None):
    # request с дефолтом: qa4 дёргает обработчик напрямую без ASGI-скоупа
    if config.POWER_ENABLED != "1":
        return JSONResponse(
            {"ok": False, "error": "действия питания отключены (RIG_WEB_POWER_ENABLED=0)"},
            status_code=403)
    if req.action not in _DEFAULT_POWER_CMDS:
        return JSONResponse({"ok": False, "error": f"неизвестное действие: {req.action}"},
                            status_code=400)
    try:
        cmd = _power_cmds().get(req.action)
    except ValueError as exc:
        return JSONResponse(
            {"ok": False, "error": f"некорректная команда питания: {exc}"},
            status_code=502)
    if cmd is None:
        return JSONResponse({"ok": False, "error": f"неизвестное действие: {req.action}"},
                            status_code=400)
    if config.fake_flag():
        return JSONResponse({"ok": True, "fake": True, "action": req.action})
    # preflight only when the command itself elevates: an explicit
    # RIG_WEB_POWER_*_CMD may run as root or through another mechanism, and
    # a sudo probe would veto it for the wrong reason. Passwordless sudo
    # must not prompt (the rig has NOPASSWD: ALL); a timeout too — a hung
    # sudo (NSS/LDAP stall) used to pin this thread
    if cmd and cmd[0] == "sudo":
        try:
            pre = subprocess.run(["sudo", "-n", "true"], capture_output=True,
                                 text=True, timeout=5)
        except subprocess.TimeoutExpired:
            return JSONResponse({"ok": False, "error": "sudo preflight timed out"},
                                status_code=502)
        except OSError as exc:  # no sudo binary at all
            return JSONResponse({"ok": False, "error": f"sudo без пароля недоступен: {exc}"},
                                status_code=502)
        if pre.returncode != 0:
            err = (pre.stderr or "").strip().replace("\n", " ")[:200]
            return JSONResponse({"ok": False, "error": f"sudo без пароля недоступен: {err}"}, status_code=502)
    # detached with a 1 s delay: the HTTP response must reach the client
    # before the network interface goes away
    try:
        subprocess.Popen(
            ["/bin/sh", "-c", f"sleep 1; {shlex.join(cmd)}"],
            start_new_session=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
    except OSError as exc:  # fork failed / no /bin/sh: say so, no traceback
        return JSONResponse({"ok": False, "error": f"не удалось запустить: {exc}"},
                            status_code=502)
    _log.info("audit: power %s from %s: scheduled (delay 1s)",
              req.action, _client_host(request))
    return JSONResponse({"ok": True, "action": req.action, "delay_s": 1})
