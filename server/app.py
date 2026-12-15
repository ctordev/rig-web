"""FastAPI entrypoint: API routes per TASK.md contract + static web/dist.

Run:  RIG_WEB_FAKE=1 RIG_WEB_PORT=18090 RIG_WEB_DATA_DIR=.dev-data python server/app.py
"""
import asyncio
import copy
import fnmatch
import inspect
import ipaddress
import json
import logging
import math
import os
import shlex
import shutil
import socket
import subprocess
import tempfile
import threading
import time
from contextlib import asynccontextmanager
from pathlib import Path
from urllib.parse import urlsplit

import psutil

from fastapi import Depends, FastAPI, Query, Request, WebSocket
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import JSONResponse, PlainTextResponse, StreamingResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

import collectors
import comfy
import config
import engine_stream
import starter_args
import strata as models_ctl
import term
import vpn
from collectors import usage
from events import finite_json, hub, history_points

# The rig-web loggers' INFO lines (the start-time GPU detection, terminal
# sessions, collector failures) reach stderr and the journal: they carry no
# handler of their own, and the root logger's default WARNING dropped them
# silently. Scoped to the rig-web namespace so a library's INFO stays quiet.
_rig_log = logging.getLogger("rig-web")
if not _rig_log.handlers:
    _rig_handler = logging.StreamHandler()
    _rig_handler.setFormatter(
        logging.Formatter("%(asctime)s %(levelname)s %(name)s: %(message)s"))
    _rig_log.addHandler(_rig_handler)
    _rig_log.setLevel(logging.INFO)
    _rig_log.propagate = False

SSE_HEADERS = {
    "Cache-Control": "no-cache",
    "Connection": "keep-alive",
    "X-Accel-Buffering": "no",
}


@asynccontextmanager
async def lifespan(app: FastAPI):
    hub.start(asyncio.get_running_loop())
    usage.start_worker()   # request journal + energy integration
    _gpus()                # the settings form's GPU list, fixed at daemon start
    comfy_progress = comfy.start_progress()   # the ComfyUI run-progress reader
    # Автозапуск последней запущенной модели: журнал last_model.json +
    # состояние движка решают, запускать ли стартер (см. strata.resume_once).
    models_ctl.start_resume_thread()
    try:
        yield
    finally:
        comfy_progress.cancel()
        try:
            await asyncio.gather(comfy_progress, return_exceptions=True)
        except Exception:
            pass
        # WS3 добавляет stop_worker; до его появления и в старых сборках
        # завершение остаётся безопасным.  join потока не должен блокировать
        # event loop, поэтому синхронная функция уходит в threadpool.
        stop_usage = getattr(usage, "stop_worker", None)
        if callable(stop_usage):
            try:
                result = await run_in_threadpool(stop_usage)
                if inspect.isawaitable(result):
                    await result
            except Exception:
                _log.exception("usage worker stop failed")
        try:
            stop = getattr(hub, "stop", None)
            if stop is not None:
                stop()
        except Exception:
            pass
        try:
            engine_stream.stream.stop()
        except Exception:
            pass
        # Сироты фоновых job'ов при смерти сервера. KillMode=process: systemd
        # при рестарте не трогает cgroup, а закрытие pty-master шлёт SIGHUP
        # только foreground-группе — фоновые job'ы shell-сессий (`cmd &`)
        # переживали `systemctl restart`. close_all() идемпотентен и не
        # бросает; проходы по /proc блокирующие, поэтому в threadpool.
        try:
            await run_in_threadpool(term.close_all)
        except Exception:
            _log.exception("term close_all failed")


# Маршруты висят на ``api``; ``app`` ниже — уже обёрнутый ASGI-стек
# (мидлварьи + api), то есть точка входа для uvicorn.run и тестов. Раньше
# одно имя служило обоим, и после обёртки ``app`` переставал быть
# FastAPI-инстансом.
api = FastAPI(title="rig-web", lifespan=lifespan)

_log = logging.getLogger("rig-web.app")
_MODEL_LIST_ERR_SEC = 30.0
_model_list_err_ts = 0.0


def _client_host(request) -> str:
    """Peer host for the audit lines. Handlers that tests call directly have
    no ASGI scope behind them — «?» instead of an AttributeError."""
    client = getattr(request, "client", None)
    return client.host if client else "?"


def _log_model_list_failure(exc: BaseException) -> None:
    """Throttled: a broken starter dir or engine would otherwise log once per
    poll (2 Hz) and drown the journal."""
    global _model_list_err_ts
    now = time.time()
    if now - _model_list_err_ts >= _MODEL_LIST_ERR_SEC:
        _model_list_err_ts = now
        _log.exception("model list failed: %r", exc)


# ---------------------------------------------------------------- api state
def _fallback_blocks() -> dict:
    """Собрать fallback-блоки из общего источника коллекторов.

    ``collectors.fallbacks()`` — единый источник нейтральных блоков (и
    degraded-state, и registry-фолбэков), поэтому disk.fs/procs/comfy не
    могут исчезнуть из одной из двух веток.  Ветка по REGISTRY, которая
    подменяла тогда ещё отсутствовавшую фабрику, удалена как недостижимая.
    """
    source = collectors.fallbacks()
    base = {
        "cpu": {"load1": 0.0, "load5": 0.0, "load15": 0.0, "cores_pct": [],
                "temp_c": None},
        "gpus": [],
        "mem": {"total_gib": 0.0, "used_gib": 0.0, "avail_gib": 0.0,
                "swap_used_gib": 0.0, "hugepages_mib": None},
        "disk": {"read_mib_s": 0.0, "write_mib_s": 0.0, "io_pct": 0.0,
                 "top": [], "fs": []},
        "net": {"rx_mib_s": 0.0, "tx_mib_s": 0.0},
        "procs": {"top": [], "total": 0},
        "strata": {
            "engine": {"up": False, "known": False, "reason": "error",
                       "model_id": "", "state": "down",
                       "context": 0, "parallel": 0,
                       "port": config.ENGINE_PORT},
            "monitor": None,
        },
        "comfy": {"progress": {
            "state": "idle", "prompt_id": None, "node": None, "value": 0,
            "max": 0, "pct": None, "updated": 0.0, "link": "down",
            "node_class": None,
        }},
    }
    def _deep_merge(dst: dict, extra: dict) -> dict:
        for key, value in extra.items():
            if isinstance(value, dict) and isinstance(dst.get(key), dict):
                _deep_merge(dst[key], value)
            else:
                dst[key] = copy.deepcopy(value)
        return dst

    _deep_merge(base, source)
    engine = base.setdefault("strata", {}).setdefault("engine", {})
    engine.setdefault("known", False)
    engine.setdefault("reason", "error")
    return base


def _degraded_state() -> dict:
    """Contract-shaped empty snapshot for the cold-hub + failing-collectors
    fallback: the frontend reads state.strata.engine.up and the chart blocks
    unconditionally, so a bare {} was a degradation-contract break exactly
    when the box was hardest to reach."""
    return {"ts": time.time(), "build": config.BUILD, **_fallback_blocks()}


@api.get("/api/state")
def api_state():
    """The hub's newest snapshot — the same body as the SSE `snapshot` event,
    at most one tick (0.5 s) old. Collecting fresh here duplicated the whole
    collection on every poll (nvidia-smi fork, two /proc walks) and raced the
    hub on the collectors' shared state; during a model load the UI polls
    this every 2 s, doubling the work in the most IO-heavy phase. A fresh
    collect remains as the fallback for when the hub has produced nothing
    (startup race, test harness without the hub)."""
    snap = hub.last_snapshot()
    if snap is None:
        try:
            snap = {"ts": time.time(), **collectors.collect_snapshot()}
        except Exception:  # degrade, never 500 — but keep the contract shape
            snap = _degraded_state()
    else:
        # не мутируем общий объект hub: добавление build не должно менять
        # уже разосланный SSE-кадр
        snap = dict(snap)
    snap["build"] = config.BUILD
    return JSONResponse(finite_json(snap))


# ------------------------------------------------------------------ history
@api.get("/api/history")
def api_history():
    """Chart history kept server-side: a fresh page opens with filled charts."""
    return JSONResponse({"points": finite_json(history_points())})


# ---------------------------------------------------------------- statistics
def _opt_float(value: str | None) -> float | None:
    """Epoch seconds from a query string, None when the value is garbage.

    Parsed by hand on purpose: a `float` type in the route signature made
    FastAPI answer 422 before usage.get_stats could see the value, while
    TASK.md promises a fallback to week for broken from/to."""
    try:
        parsed = float(value)  # type: ignore[arg-type]
    except (TypeError, ValueError, OverflowError):
        return None
    return parsed if math.isfinite(parsed) else None


@api.get("/api/stats")
def api_stats(window: str = "week",
              from_ts: str | None = Query(None, alias="from"),
              to_ts: str | None = Query(None, alias="to")):
    """Usage & cost journal (collectors/usage.py): totals, time buckets and
    a per-model breakdown. window: day|week|month|all|custom; for custom the
    range comes from `from`/`to` (epoch seconds), the bucket follows the
    span (hours up to 2 days, days beyond). Garbage or missing range falls
    back to week (usage.get_stats decides: None parses as float -> error)."""
    try:
        return JSONResponse(usage.get_stats(window, _opt_float(from_ts),
                                            _opt_float(to_ts)))
    except Exception as exc:  # a broken db is a real server error, say so
        return JSONResponse({"error": f"stats unavailable: {exc}"}, status_code=500)


class PricesPatch(BaseModel):
    label: str | None = None
    price_in_usd: float | None = None
    price_cached_usd: float | None = None
    price_out_usd: float | None = None
    cached_factor: float | None = None   # legacy: rewrites price_cached_usd
    usd_rub: float | None = None
    tariff_rub_kwh: float | None = None


@api.get("/api/stats/prices")
def api_stats_prices():
    return JSONResponse(usage.get_prices())


@api.put("/api/stats/prices")
def api_stats_prices_put(req: PricesPatch):
    try:
        return JSONResponse(usage.set_prices(req.model_dump(exclude_none=True)))
    except Exception as exc:
        return JSONResponse({"error": f"не удалось сохранить цены: {exc}"}, status_code=400)


@api.post("/api/stats/reset")
async def api_stats_reset(request: Request):
    """Wipe the journal; the price settings stay. With {"model": "..."} only
    that model's requests are deleted (energy is whole-rig and stays).

    The body is read by hand: FastAPI's optional BaseModel accepted a request
    with NO body at all, and a body-less POST is exactly what a cross-site
    HTML form produces (`<form action="http://rig:8090/api/stats/reset"
    method=post>` needs no fields and no preflight) — the journal was wiped
    by a single click on a foreign page. Requiring JSON also forces a
    preflight from a browser. An empty body is still taken as {} for local
    scripts (curl -X POST -H 'Content-Type: application/json')."""
    ctype = (request.headers.get("content-type") or "").split(";")[0].strip().lower()
    if ctype != "application/json":
        return JSONResponse({"ok": False,
                             "error": "нужен Content-Type: application/json"},
                            status_code=415)
    raw = await request.body()
    model = None
    if raw.strip():
        try:
            payload = json.loads(raw)
        except ValueError:
            return JSONResponse({"ok": False, "error": "тело не JSON"},
                                status_code=400)
        if payload is not None and not isinstance(payload, dict):
            return JSONResponse({"ok": False, "error": "ожидался объект {...}"},
                                status_code=400)
        if isinstance(payload, dict):
            model = payload.get("model")
            if model is not None and not isinstance(model, str):
                return JSONResponse({"ok": False, "error": "model должен быть строкой"},
                                    status_code=400)
    try:
        # usage.reset walks the starter dir, may poll the engine and rebuilds
        # the rollups: blocking work that must not freeze the event loop
        # (SSE clients included) — threadpool, as /ws/log runs find_model
        result = await run_in_threadpool(usage.reset, model)
    except Exception as exc:
        return JSONResponse({"error": f"сброс не удался: {exc}"}, status_code=500)
    # 2026-12-11: ручной POST /api/stats/reset стёр 3535 запросов журнала без
    # следа о том, кто и что удалил — теперь деструктивные операции попадают
    # в журнал rig-web с хостом и числом строк
    _log.info("audit: stats reset (%s) from %s: deleted=%s",
              "full" if model is None else f"model={model!r}",
              _client_host(request), result.get("deleted"))
    return JSONResponse(result)


# ------------------------------------------------------------------ models
@api.get("/api/models")
def api_models():
    try:
        return JSONResponse(models_ctl.list_models())
    except Exception as exc:
        # a broken list must not look like "no models" without a trace
        _log_model_list_failure(exc)
        return JSONResponse({"current": "", "items": []})


def _action_response(result: dict, default_code: int):
    code = result.pop("code", default_code)
    return JSONResponse(result, status_code=code)


def _model_action(fn, model_id: str, default_code: int):
    """Run a start/stop action, turning any surprise into a JSON 500.

    The action shells out to the starter scripts (setsid/nohup, engine
    probes) — an unexpected OSError/Timeout there used to leave the client
    with a bare traceback page instead of {ok:false,error}."""
    try:
        return _action_response(fn(model_id), default_code)
    except Exception as exc:
        return JSONResponse({"ok": False, "error": f"действие не выполнено: {exc}"},
                            status_code=500)


def _audit_outcome(resp: JSONResponse) -> str:
    """«202» / «409 <error>»: how an action ended, for the audit line."""
    try:
        payload = json.loads(resp.body)
    except ValueError:
        return str(resp.status_code)
    error = payload.get("error") if isinstance(payload, dict) else None
    return f"{resp.status_code} {error}" if error else str(resp.status_code)


@api.post("/api/models/{model_id}/start")
def api_model_start(model_id: str, request: Request = None):
    resp = _model_action(models_ctl.start_model, model_id, 202)
    _log.info("audit: model start %s from %s: %s",
              model_id, _client_host(request), _audit_outcome(resp))
    return resp


@api.post("/api/models/{model_id}/stop")
def api_model_stop(model_id: str, request: Request = None):
    resp = _model_action(models_ctl.stop_model, model_id, 200)
    _log.info("audit: model stop %s from %s: %s",
              model_id, _client_host(request), _audit_outcome(resp))
    return resp


# -------------------------------------------------------------- engine log
_LOG_MAX_BYTES = 262_144  # per poll: cap the delta so the UI never chokes


# ------------------------------------------------- engine output stream (WS)
def _resolve_engine_log(item: dict) -> Path | None:
    """Where the live terminal output of this model goes: the UI-created file
    or the terminal-dir tee of a by-hand launch; newest mtime wins. When
    neither exists yet, prefer the UI path if the model is running now (the
    file appears with the first output line)."""
    candidates = [config.log_path_for(item["id"])]
    if item.get("config"):
        stem = Path(item["config"]).stem  # strata-<name>.json -> strata-<name>.log
        candidates.append(config.STRATA_DIR / f"{stem}.log")
    def _mtime(p: Path) -> float:
        try:
            return p.stat().st_mtime
        except OSError:
            # vanished between is_file() and stat(): sort last, don't crash
            return -1.0

    existing = [p for p in candidates if p.is_file()]
    if existing:
        return max(existing, key=_mtime)
    return candidates[0] if item.get("running") else None


@api.get("/api/models/{model_id}/log")
def api_model_log(model_id: str, offset: int = -1, max_bytes: int = _LOG_MAX_BYTES):
    """Tail of the engine log for one model (REST snapshot; live streaming
    goes over /ws/log).

    Delta protocol: first call passes offset=-1 and gets the last `max_bytes`;
    then poll with the returned offset and append `text`.
    """
    item = models_ctl.find_model(model_id)
    if item is None:
        return JSONResponse({"error": "model not found"}, status_code=404)
    running = bool(item.get("running"))
    max_bytes = max(1024, min(int(max_bytes), _LOG_MAX_BYTES))
    path = _resolve_engine_log(item)
    if path is None or not path.is_file():
        return {"path": None, "size": 0, "offset": 0, "text": "", "running": running}
    try:
        size = path.stat().st_size
        # negative or stale offset (file replaced/truncated) -> jump to the tail
        start = max(0, size - max_bytes) if (offset < 0 or offset > size) else offset
        with path.open("rb") as fh:
            fh.seek(start)
            data = fh.read(max_bytes)
    except OSError:
        # the file vanished between the is_file() check and the open (/tmp
        # cleanup, a restart): an empty tail, not a 500 — the client's delta
        # loop simply continues from offset 0
        return {"path": str(path), "size": 0, "offset": 0, "text": "",
                "running": running}
    return {
        "path": str(path),
        "size": size,
        "offset": start + len(data),
        "text": data.decode("utf-8", "replace"),
        "running": running,
    }


# -------------------------------------------------- engine output stream (WS)
# hard cap on concurrent viewers: each session holds a tailer subscription and
# its own buffer; the UI opens one per model tab, so 4 is the working set and
# a leaked session can neither exhaust memory nor keep the tailers talking
# (RIG_WEB_MAX_LOG_SESSIONS)
_LOG_WS_MAX_SESSIONS = config.MAX_LOG_SESSIONS
# per-connection budget for QUEUED output. The old queue held 2048 CHUNKS and
# a chunk can be 400 KB (engine_stream.BACKLOG_BYTES) — up to ~800 MB pinned
# by one stalled tab. Bytes are what costs memory, so the budget counts them.
_LOG_WS_BUDGET_BYTES = 2 * 1024 * 1024
_log_ws_sessions = 0
_log_ws_lock = threading.Lock()


def _log_ws_acquire() -> bool:
    global _log_ws_sessions
    with _log_ws_lock:
        if _log_ws_sessions >= _LOG_WS_MAX_SESSIONS:
            return False
        _log_ws_sessions += 1
        return True


def _log_ws_release() -> None:
    global _log_ws_sessions
    with _log_ws_lock:
        _log_ws_sessions -= 1


@api.websocket("/ws/log")
async def ws_engine_log(ws: WebSocket):
    """Terminal output of one model, streamed live from its output file.

    Query: ?model=<id>. Protocol: first a text frame {"type":"meta","model",
    "path"} (path=null when the file does not exist yet — the client may
    reconnect later), then binary frames with raw output bytes for xterm.
    """
    model_id = (ws.query_params.get("model") or "").strip()
    await ws.accept()
    if not _log_ws_acquire():
        await ws.send_text(json.dumps(
            {"type": "error", "error": f"too many log streams (max {_LOG_WS_MAX_SESSIONS})"}))
        await ws.close(code=1013)
        return
    try:
        # find_model on a cold cache scans the starter dir and polls the engine
        # (timeout 1 s) — in the event loop that froze every other client
        item = await run_in_threadpool(models_ctl.find_model, model_id)
        if item is None:
            await ws.send_text(json.dumps({"type": "meta", "model": model_id, "path": None,
                                           "error": "model not found"}))
            await ws.close()
            return
        # _resolve_engine_log делает is_file()/stat() по кандидатам — файловый
        # IO, как и attach ниже, не должен держить event loop
        path = await run_in_threadpool(_resolve_engine_log, item)
        loop = asyncio.get_running_loop()
        queue: asyncio.Queue = asyncio.Queue()
        queued = 0  # bytes sitting in the queue (see _LOG_WS_BUDGET_BYTES)

        def offer(data: bytes) -> None:
            # a slow client loses the OLDEST frames until the queue fits the
            # budget; on reconnect it gets a fresh backlog anyway — the viewer
            # must never block the tailer thread. Runs on the loop, so `queued`
            # needs no lock.
            nonlocal queued
            queue.put_nowait(data)
            queued += len(data)
            while queued > _LOG_WS_BUDGET_BYTES and queue.qsize() > 1:
                try:
                    queued -= len(queue.get_nowait())
                except asyncio.QueueEmpty:
                    break

        def on_chunk(data: bytes) -> None:
            loop.call_soon_threadsafe(offer, data)

        # meta BEFORE subscribing: even if attach raises, the client receives a
        # frame and its reconnect loop (not a silent stuck socket) handles it
        await ws.send_text(json.dumps({"type": "meta", "model": model_id,
                                       "path": str(path) if path else None}))
        try:
            # attach reads up to 400 KB of backlog under the pump's lock:
            # blocking file IO must not hold the event loop
            backlog, detach = await run_in_threadpool(
                engine_stream.stream.attach, model_id, path, on_chunk)
        except Exception:
            await ws.close()
            return

        async def _pump() -> None:
            nonlocal queued
            if backlog:
                await ws.send_bytes(backlog)
            while True:
                data = await queue.get()
                queued -= len(data)
                await ws.send_bytes(data)

        async def _drain_input() -> None:
            # the socket has no client->server protocol, but it must still be
            # READ: a client that closes the tab on a quiet log sends nothing
            # and the writer never fails (no frame to send), so the old
            # write-only loop sat in queue.get() forever and the tailer
            # subscription was never released. receive() turns that close into
            # a websocket.disconnect frame right away.
            while True:
                msg = await ws.receive()
                if msg["type"] == "websocket.disconnect":
                    return

        writer = asyncio.create_task(_pump())
        reader = asyncio.create_task(_drain_input())
        try:
            # whichever side ends first (client gone, send failed) stops both
            await asyncio.wait({writer, reader},
                               return_when=asyncio.FIRST_COMPLETED)
        except Exception:
            pass
        finally:
            for task in (writer, reader):
                task.cancel()
            # awaited so no half-dead task outlives the handler
            await asyncio.gather(writer, reader, return_exceptions=True)
            detach()
            try:
                await ws.close()
            except Exception:
                pass
    finally:
        _log_ws_release()


# ------------------------------------------------------------------- power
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


@api.post("/api/power")
def api_power(req: PowerRequest, request: Request = None):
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


# ----------------------------------------------------------------- ComfyUI
# The image daemon is its own unit on its own port; these endpoints are the
# tab's poll and its controls. Everything degrades to «not installed» (the UI
# hides the tab entirely then), and the privileged actions go through the
# same passwordless sudo the power buttons use.
class ComfyAction(BaseModel):
    action: str


class ComfyDevice(BaseModel):
    devices: list[int]
    default: int | None = None


class ComfyStagesReset(BaseModel):
    model: str | None = None


def _comfy_absent() -> JSONResponse:
    """The one 404 the ComfyUI routes share: the daemon is not installed (the
    UI hides the tab then); degrade, never a traceback."""
    return JSONResponse({"ok": False, "error": "ComfyUI не установлен"},
                        status_code=404)


def _privileged_failed(exc: Exception) -> JSONResponse:
    """sudo/systemctl/wg-quick failure: the client gets the reason in the
    same {ok:false, error} shape the actions answer with, not a traceback."""
    return JSONResponse({"ok": False, "error": str(exc)}, status_code=502)


@api.get("/api/comfy/status")
def api_comfy_status():
    return comfy.status()


@api.post("/api/comfy/action")
def api_comfy_action(req: ComfyAction, request: Request = None):
    if req.action not in ("start", "stop", "restart"):
        return JSONResponse({"ok": False, "error": "start|stop|restart"}, status_code=400)
    if not comfy.installed():
        return _comfy_absent()
    try:
        state = comfy.action(req.action)
    except Exception as exc:  # noqa: BLE001 - sudo/systemctl failure: say why
        return _privileged_failed(exc)
    _log.info("audit: comfy %s from %s: state=%s",
              req.action, _client_host(request), state)
    return {"ok": True, "state": state}


@api.post("/api/comfy/device")
def api_comfy_device(req: ComfyDevice, request: Request = None):
    # пустой список разрешён: comfy.set_devices снимает пин — юнит работает
    # на всех картах «из коробки» (его докстринг), и кнопка «все карты —
    # применить» в UI шлёт именно []
    if any(not (0 <= d <= 15) for d in req.devices):
        return JSONResponse({"ok": False, "error": "карты: индексы 0 … 15"},
                            status_code=400)
    if len(set(req.devices)) != len(req.devices):
        return JSONResponse({"ok": False, "error": "карты не должны повторяться"},
                            status_code=400)
    if req.default is not None and req.default not in req.devices:
        return JSONResponse({"ok": False,
                             "error": "карта по умолчанию должна быть среди выбранных"},
                            status_code=400)
    if not comfy.installed():
        return _comfy_absent()
    try:
        comfy.set_devices(req.devices, req.default)
    except Exception as exc:  # noqa: BLE001
        return _privileged_failed(exc)
    _log.info("audit: comfy devices from %s: devices=%s default=%s",
              _client_host(request), req.devices, req.default)
    return {"ok": True, "devices": req.devices, "default": req.default}


@api.post("/api/comfy/stages/reset")
def api_comfy_stages_reset(req: ComfyStagesReset, request: Request = None):
    """Wipe the per-stage timing windows (one model, or all when omitted);
    fresh ComfyUI runs re-measure the stages from zero."""
    if not comfy.installed():
        return _comfy_absent()
    removed = comfy.reset_stage_times(req.model)
    if removed < 0:
        return JSONResponse({"ok": False, "error": "журнал недоступен"}, status_code=503)
    _log.info("audit: comfy stages reset from %s: model=%s removed=%s",
              _client_host(request), req.model or "all", removed)
    return {"ok": True, "removed": removed}


# ----------------------------------------------------------------------- VPN
@api.get("/api/vpn/status")
def api_vpn_status():
    """WireGuard channel state; cached server-side, polled by the dashboard.
    `configured` gates the button: a rig without a wg-quick config shows none."""
    return vpn.status()


class VpnAction(BaseModel):
    up: bool


@api.post("/api/vpn/action")
def api_vpn_action(req: VpnAction):
    """wg-quick up/down on the rig's interface; refuses where the interface
    is not configured (the button does not exist there either)."""
    try:
        return {"ok": True, "status": vpn.set_up(req.up)}
    except Exception as exc:  # noqa: BLE001 - wg-quick/sudo failure: say why
        return _privileged_failed(exc)


# ---------------------------------------------------------------- terminal
# A terminal is a SESSION on the server, not a websocket: the REST endpoints
# below are the registry (list/create/kill/restart), the websocket attaches a
# window to one session (?sid=N) or creates one when sid is omitted. Closing
# or switching a window never ends a session; only its shell exiting, a
# kill/restart call or the process itself does (server/term.py).
_TERM_DISABLED = {"ok": False, "error": "терминал отключён (RIG_WEB_TERM_ENABLED=0)"}


class TermDisabled(Exception):
    """Выключатель RIG_WEB_TERM_ENABLED=0. Handler ниже превращает его в тот
    же 403-ответ, что маршруты отдавали руками: HTTPException дал бы
    {"detail": ...}, а UI читает {"ok": false, "error": ...}."""


@api.exception_handler(TermDisabled)
async def _term_disabled_handler(request: Request, exc: TermDisabled):
    return JSONResponse(_TERM_DISABLED, status_code=403)


def _require_term_enabled() -> None:
    """Dependency REST-маршрутов терминала: 403, пока выключатель не «1».
    WebSocket-маршрут проверяет выключатель сам — он закрывается кодом 1008,
    а не HTTP-ответом, и зависимость туда не подходит."""
    if config.TERM_ENABLED != "1":
        raise TermDisabled()


@api.get("/api/term/sessions", dependencies=[Depends(_require_term_enabled)])
async def api_term_list():
    return {"sessions": term.list_sessions()}


@api.post("/api/term/sessions", dependencies=[Depends(_require_term_enabled)])
async def api_term_create(request: Request = None):
    try:
        # pty.fork + резолв шелла + потоки сессии — блокирующая работа, как
        # у kill/restart: не держим event loop
        sid = await run_in_threadpool(
            term.create_session, asyncio.get_running_loop())
    except term.TermLimitError as exc:
        return JSONResponse({"ok": False, "error": str(exc)}, status_code=429)
    except term.TermError as exc:
        return JSONResponse({"ok": False, "error": f"не удалось запустить shell: {exc}"},
                            status_code=500)
    # создание shell-сессии — самая чувствительная операция терминала: без
    # строки в журнале не увидеть, кто и когда открыл сессию (kill/restart
    # логируются, а «до» этого — нет)
    _log.info("audit: term create sid=%s from %s: ok", sid, _client_host(request))
    return {"ok": True, "id": sid}


@api.post("/api/term/sessions/{sid}/kill",
          dependencies=[Depends(_require_term_enabled)])
async def api_term_kill(sid: int, request: Request = None):
    # close() делает /proc sweep по всем job'ам сессии — не блокируем им
    # event loop (SSE/терминалы других окон)
    killed = await run_in_threadpool(term.kill_session, sid)
    if not killed:
        return JSONResponse({"ok": False, "error": f"сессия {sid} не найдена"},
                            status_code=404)
    _log.info("audit: term kill sid=%s from %s: ok", sid, _client_host(request))
    return {"ok": True}


@api.post("/api/term/sessions/{sid}/restart",
          dependencies=[Depends(_require_term_enabled)])
async def api_term_restart(sid: int, request: Request = None):
    # the kill half already ran when the replacement fails to start: answer
    # with the error and let the UI refresh the registry (the old session is
    # gone either way — that is what a restart of a hung shell means)
    try:
        # Атомарность проверки/удаления/резервирования — в term.restart_session;
        # вызов целиком уходит в threadpool вместе с /proc sweep.
        new_sid = await run_in_threadpool(
            term.restart_session, sid, asyncio.get_running_loop())
    except term.TermNotFound:
        return JSONResponse({"ok": False, "error": f"сессия {sid} не найдена"},
                            status_code=404)
    except term.TermLimitError as exc:
        return JSONResponse({"ok": False, "error": str(exc)}, status_code=429)
    except term.TermError as exc:
        return JSONResponse({"ok": False, "error": f"не удалось запустить shell: {exc}"},
                            status_code=500)
    _log.info("audit: term restart sid=%s from %s: new sid=%s",
              sid, _client_host(request), new_sid)
    return {"ok": True, "killed": sid, "id": new_sid}


@api.websocket("/ws/term")
async def ws_term(ws: WebSocket):
    # the shell runs as the service user (NOPASSWD sudo on the rig): a
    # deployment that does not trust its LAN switches it off; closing before
    # accept rejects the upgrade instead of opening a session to shut it
    if config.TERM_ENABLED != "1":
        await ws.close(code=1008, reason="terminal disabled")
        return
    # sid attaches to an existing session (a late window replays its ring);
    # a missing sid creates one. Parsed here rather than as a typed query
    # param so garbage gets an error frame in the terminal instead of a bare
    # 1008 close
    raw_sid = ws.query_params.get("sid")
    sid: int | None = None
    if raw_sid is not None:
        try:
            sid = int(raw_sid)
        except ValueError:
            await ws.accept()
            await ws.send_text(json.dumps(
                {"type": "error", "error": f"неверный sid: {raw_sid!r}"}))
            await ws.close()
            return
    _log.info("term ws open from %s (sid=%s)", ws.client.host if ws.client else "?", sid)
    await term.run_session(ws, sid)


# ---------------------------------------------------------- model settings
# The starter knobs live in the run config's JSON: the GPU list and roles and
# the context/parallel/prefill/VRAM-reserve arguments. The editor is a FORM
# over exactly those — the rest of the config (paths, vision, kv, mtp…) stays
# as the engine's setup wrote it, and nothing is written unless every value
# passes the checks the engine would apply at start.
_ARG_FLAGS = {
    # --max-context (GGUF builds), --max-ctx (.strata) and --ctx (the ling32
    # engine) are the same knob: read and replace whichever is present
    "context": ("--max-context", "--max-ctx", "--ctx"),
    "parallel": ("--parallel",),
    "prefill": ("--prefill",),
    "vram_reserve_mib": ("--vram-reserve-mib",),
}
# The ling32 engine takes --ctx and knows none of the qwen4 knob flags:
# --parallel / --prefill / --vram-reserve-mib in its args would make it
# refuse to start ("unknown option"). It is also single-device: a helper
# card beside the Main would land first in the visibility list and take the
# whole engine, so exactly one card may be on.
_LING_FAMILY = "ling"
_LING_CTX_FLAGS = ("--ctx", "--max-ctx", "--max-context")
_SETTINGS_MAX_CONTEXT = 4 * 1024 * 1024
# read-modify-write конфига одной модели: два параллельных PUT не должны
# потерять изменения друг друга или оставить половину JSON
_SETTINGS_WRITE_LOCK = threading.Lock()


def _write_config_atomic(path: Path, text: str) -> None:
    """Атомарно записать конфиг, сохранив mode исходника."""
    mode = path.stat().st_mode & 0o7777
    fd, tmp_name = tempfile.mkstemp(prefix=f".{path.name}.", suffix=".tmp",
                                    dir=str(path.parent))
    try:
        os.fchmod(fd, mode)
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            fd = -1
            fh.write(text)
            fh.flush()
            os.fsync(fh.fileno())
        os.replace(tmp_name, path)
    except Exception:
        if fd >= 0:
            try:
                os.close(fd)
            except OSError:
                pass
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise


def _model_row(model_id: str) -> dict | None:
    # кэш list_models(): этот путь дёргается на каждый GET/PUT settings, а
    # сканирование starters + опрос движка на каждый запрос не нужны
    for row in models_ctl.list_models().get("items", []):
        if model_id in (row.get("id"), row.get("name")):
            return row
    return None


def _editable_config(name: str) -> Path | None:
    if not name or len(name) > 128 or name.startswith("."):
        return None
    if not all(ch.isalnum() or ch in "._-" for ch in name):
        return None
    if not fnmatch.fnmatch(name, "strata-*.json"):
        return None
    directory = Path(config.STRATA_DIR)
    path = directory / name
    if path.parent != directory or path.is_symlink() or not path.is_file():
        return None
    return path


# The GPUs of this rig, taken ONCE when the daemon starts (the same moment
# the run configs are first read into the model list). A hardware change —
# cards swapped, indices shifted — is followed by a daemon restart, and the
# form then shows the new list against the old configs, so roles can be
# reassigned instead of a stale list being silently kept.
_GPUS_AT_START: list[dict] | None = None


def _gpus() -> list[dict]:
    """GPU indices and names for the settings form, fixed at daemon start.

    The list comes from the GPU collector — the same vendor-agnostic
    detection the dashboard uses (NVIDIA through nvidia-smi, AMD through the
    amdgpu sysfs interface, fake cards in fake mode), so a Radeon-only or a
    mixed host configures its roles exactly like a V100 one. It is taken
    ONCE, when the daemon starts, together with the first read of the run
    configs: a hardware change (a card swapped, indices shifted) is followed
    by a daemon restart, and the form then shows the new list against the
    old configs so the roles can be reassigned instead of a stale list being
    kept. The indices are the collector's (NVIDIA: nvidia-smi numbers, the
    same CUDA_VISIBLE_DEVICES uses; AMD: the sysfs card order, a pure-AMD
    rig's HIP order — a mixed rig needs the AMD part checked by hand)."""
    global _GPUS_AT_START
    if _GPUS_AT_START is None:
        try:
            live = collectors.gpu.collect().get("gpus") or []
        except Exception:  # noqa: BLE001 - a dead driver must not kill the form
            live = []
        out = []
        for g in live:
            try:
                idx = int(g.get("idx"))
            except (TypeError, ValueError):
                continue
            out.append({"idx": idx, "name": str(g.get("name") or f"GPU {idx}")})
        _GPUS_AT_START = out
        _log.info("settings: GPUs at start: %s",
                  ", ".join(f"{g['idx']} {g['name']}" for g in out) or "none")
    return _GPUS_AT_START


def _config_args(raw: dict) -> list:
    return starter_args.normalize_args(raw.get("args") or [])


def _config_gpus(raw: dict) -> list[int]:
    gpus = raw.get("gpu")
    if isinstance(gpus, int) and not isinstance(gpus, bool):
        return [gpus]
    out = []
    if isinstance(gpus, (list, tuple)):
        for x in gpus:
            try:
                out.append(int(x))
            except (TypeError, ValueError):
                continue
    return out


def _arg_get(args: list, key: str) -> int | None:
    return starter_args.arg_get(args, _ARG_FLAGS[key])


def _arg_drop(args: list, key: str) -> list:
    """0 in the form means the engine default — remove the flag entirely."""
    return starter_args.arg_drop(args, _ARG_FLAGS[key])


def _arg_set(args: list, key: str, value: int,
             flags: tuple[str, ...] | None = None) -> list:
    """Replace (or append) the flag's value; 0 clears it (engine default).

    ``flags`` overrides the spelling table: arg_set keeps a spelling that is
    already in the args and appends ``flags[0]``, so a per-family tuple picks
    the canonical form of a flag that is not there yet."""
    return starter_args.arg_set(args, flags or _ARG_FLAGS[key], value)


def _cfg_int(raw: dict, *keys: str) -> int | None:
    """The first integer of the config's top-level fields (setup wrote some
    knobs there: the qwen4 "parallel"), None when there is none."""
    for k in keys:
        v = raw.get(k)
        if isinstance(v, bool) or v is None:
            continue
        try:
            return int(v)
        except (TypeError, ValueError):
            continue
    return None


@api.get("/api/models/{model_id}/settings")
def api_model_settings(model_id: str):
    row = _model_row(model_id)
    path = _editable_config((row or {}).get("config") or "")
    if row is None or path is None:
        return JSONResponse({"ok": False, "error": "модель или её конфиг не найдены"},
                            status_code=404)
    try:
        raw = json.loads(path.read_text(encoding="utf-8-sig"))
    except (OSError, ValueError) as exc:
        return JSONResponse({"ok": False, "error": f"не прочитать конфиг: {exc}"},
                            status_code=500)
    if not isinstance(raw, dict):
        raw = {}
    roles = raw.get("gpu_roles")
    roles = ({str(k): v for k, v in roles.items() if isinstance(v, str)}
             if isinstance(roles, dict) else {})
    order = _config_gpus(raw)
    role_of: dict[int, str] = {}
    for pos, idx in enumerate(order):
        role = roles.get(str(idx))
        if role not in ("main", "helper", "off"):
            # a legacy hand-edited list defines the order: the engine's last
            # card is Main there
            role = "main" if pos == len(order) - 1 else "helper"
        role_of[idx] = role
    cards = raw.get("gpu_cards")
    cards = cards if isinstance(cards, dict) else {}
    live = _gpus()
    seen = set()
    items = []
    for g in live:
        idx = g["idx"]
        seen.add(idx)
        items.append({"index": idx,
                      "name": g["name"] or str(cards.get(str(idx)) or f"GPU {idx}"),
                      "role": role_of.get(idx, "off")})
    # a card the config names but the collector did not answer for keeps its
    # row: hiding it would silently drop it from the next save
    for idx in order:
        if idx not in seen:
            items.append({"index": idx,
                          "name": str(cards.get(str(idx)) or f"GPU {idx}"),
                          "role": role_of.get(idx, "off")})
    args = _config_args(raw)
    # the qwen4 setup wrote the slot count as a top-level "parallel", not as
    # an --parallel flag: the form must show it (the models list already does)
    par = _arg_get(args, "parallel")
    if par is None:
        par = _cfg_int(raw, "parallel", "n_parallel")
    return {"ok": True, "id": model_id, "starter": row.get("starter"),
            "config": path.name,
            "family": row.get("family") or "",
            "context": _arg_get(args, "context") or 0,
            "parallel": par or 0,
            "prefill": _arg_get(args, "prefill") or 0,
            "vram_reserve_mib": _arg_get(args, "vram_reserve_mib") or 0,
            "gpus": items}


class SettingsGpu(BaseModel):
    index: int
    role: str


class ModelSettingsBody(BaseModel):
    # the form sends only filled fields: an omitted numeric field leaves the
    # config key untouched. Before, an empty field travelled as 0 and silently
    # overwrote the stored value (0 = the engine's default), losing the user's
    # previous setting without a trace.
    context: int | None = None
    parallel: int | None = None
    prefill: int | None = None
    vram_reserve_mib: int | None = None
    gpus: list[SettingsGpu]


@api.put("/api/models/{model_id}/settings")
def api_model_settings_write(model_id: str, req: ModelSettingsBody):
    row = _model_row(model_id)
    path = _editable_config((row or {}).get("config") or "")
    if row is None or path is None:
        return JSONResponse({"ok": False, "error": "модель или её конфиг не найдены"},
                            status_code=404)
    allowed_roles = ("main", "helper", "off")
    bad_roles = sorted({g.role for g in req.gpus if g.role not in allowed_roles})
    if bad_roles:
        return JSONResponse(
            {"ok": False, "error": f"неизвестная роль GPU: {', '.join(bad_roles)}"
                                  f" (допустимо: main, helper, off)"},
            status_code=400)
    if len({g.index for g in req.gpus}) != len(req.gpus):
        return JSONResponse({"ok": False, "error": "GPU не должны повторяться"},
                            status_code=400)
    role_of = {g.index: g.role for g in req.gpus}
    mains = [i for i, r in role_of.items() if r == "main"]
    if len(mains) != 1:
        return JSONResponse({"ok": False, "error": "ровно одна карта должна быть «main»"},
                            status_code=400)
    family = (row.get("family") or "").strip()
    is_ling = family == _LING_FAMILY
    on_cards = [i for i, r in role_of.items() if r != "off"]
    if is_ling and len(on_cards) > 1:
        return JSONResponse(
            {"ok": False, "error": "движок ling32 однодевайсный: включите ровно "
                                  "одну карту (main) — вторая всё равно не "
                                  "используется, но забирает видимость первой"},
            status_code=400)
    if is_ling and (req.parallel or req.prefill or req.vram_reserve_mib):
        unknown = [name for name, v in (
            ("--parallel", req.parallel), ("--prefill", req.prefill),
            ("--vram-reserve-mib", req.vram_reserve_mib)) if v]
        # None-поля выше отброшены (if v), проверка не меняется: 0/None —
        # «значение не задано», для ling32 запрещено любое ненулевое
        return JSONResponse(
            {"ok": False, "error": "движок ling32 не знает флаг "
                                  f"{' '.join(unknown)} (пул экспертов и слоты "
                                  "он планирует сам): поле не для этой модели"},
            status_code=400)
    if req.context is not None and not (0 <= req.context <= _SETTINGS_MAX_CONTEXT):
        return JSONResponse({"ok": False, "error": "контекст: 0 … 4 194 304 (0 — умолчание)"},
                            status_code=400)
    if req.parallel is not None and not (0 <= req.parallel <= 256):
        return JSONResponse({"ok": False, "error": "слотов: 0 … 256 (0 — умолчание)"},
                            status_code=400)
    # the prefill-vs-context cross-check needs both fields: an omitted context
    # leaves prefill bounded by the absolute range only
    if req.prefill is not None and (
            not (0 <= req.prefill <= _SETTINGS_MAX_CONTEXT)
            or (req.context is not None and req.context > 0
                and req.prefill > req.context)):
        return JSONResponse({"ok": False, "error": "prefill: 0 … контекст (0 — умолчание)"},
                            status_code=400)
    if req.vram_reserve_mib is not None and not (0 <= req.vram_reserve_mib <= 65536):
        return JSONResponse({"ok": False, "error": "VRAM reserve: 0 … 65536 МиБ"},
                            status_code=400)
    with _SETTINGS_WRITE_LOCK:
        try:
            raw = json.loads(path.read_text(encoding="utf-8-sig"))
        except (OSError, ValueError) as exc:
            return JSONResponse({"ok": False, "error": f"не прочитать конфиг: {exc}"},
                                status_code=500)
        if not isinstance(raw, dict):
            return JSONResponse({"ok": False, "error": "конфиг не объект JSON"},
                                status_code=500)
        # helpers first, Main last: the engine reads the visibility order that
        # way (the same rule its own roles-to-list builder uses)
        order = sorted(i for i, r in role_of.items() if r == "helper") + mains
        names = {}
        for g in _gpus():
            names[g["idx"]] = g["name"]
        raw["gpu"] = order
        raw["gpu_roles"] = {str(i): role_of[i] for i in order}
        raw["gpu_order"] = "as_given"
        raw["gpu_cards"] = {str(i): (names.get(i) or f"GPU {i}") for i in order}
        args = _config_args(raw)
        # the ling32 engine spells the context flag --ctx and refuses the
        # flag names it does not know, so a fresh --max-context append must
        # not land in its args
        # an omitted field (None) leaves its config key untouched — the form
        # sends only what the user actually filled in
        if req.context is not None:
            args = _arg_set(args, "context", req.context,
                            flags=_LING_CTX_FLAGS if is_ling else None)
        # parallel: a flag when the args carry one, the top-level field when
        # the setup wrote it there (the qwen4 "parallel": the launcher reads
        # both, the flag wins — so edit it where it lives)
        if req.parallel is not None:
            if starter_args.arg_get(args, _ARG_FLAGS["parallel"]) is not None:
                args = _arg_set(args, "parallel", req.parallel)
            elif any(k in raw for k in ("parallel", "n_parallel")):
                key = "parallel" if "parallel" in raw else "n_parallel"
                if req.parallel > 0:
                    raw[key] = req.parallel
                else:
                    raw.pop(key, None)  # 0 = the engine's own default
            elif req.parallel > 0:
                args = _arg_set(args, "parallel", req.parallel)
        if req.prefill is not None:
            args = _arg_set(args, "prefill", req.prefill)
        if req.vram_reserve_mib is not None:
            args = _arg_set(args, "vram_reserve_mib", req.vram_reserve_mib)
        raw["args"] = args
        text = json.dumps(raw, indent=2, ensure_ascii=False) + "\n"
        try:
            shutil.copy2(path, path.with_name(path.name + ".bak"))
            _write_config_atomic(path, text)
        except OSError as exc:
            return JSONResponse({"ok": False, "error": f"не записать: {exc}"},
                                status_code=500)
    return {"ok": True, "id": model_id, "config": path.name}


# ------------------------------------------------------------------- SSE
@api.get("/api/events")
async def api_events(request: Request):
    async def gen():
        # subscribe INSIDE the generator, so subscribe/unsubscribe are
        # symmetric: a client that vanishes before the first iteration
        # never runs the finally (aclose of an unstarted generator does
        # not execute it) and its queue sat in the hub forever, filling
        # up on every tick
        q = hub.subscribe()
        try:
            yield b": connected\n\n"
            while True:
                if await request.is_disconnected():
                    break
                try:
                    payload = await asyncio.wait_for(q.get(), timeout=15.0)
                except asyncio.TimeoutError:
                    yield b": ping\n\n"  # keep-alive comment
                    continue
                yield payload.encode("utf-8")
        finally:
            hub.unsubscribe(q)

    return StreamingResponse(gen(), media_type="text/event-stream",
                             headers=SSE_HEADERS)


# --------------------------------------------------------------- frontend
class NoCacheStaticFiles(StaticFiles):
    """Everything the mount serves revalidates on every navigation.

    index.html is what binds the hashed asset bundle together, and the hashed
    assets are what it points at. When either is cached heuristically without
    revalidation, a stale or corrupted file sticks for good: once a zero-byte
    asset (a power-event truncation) served a black screen while curl saw the
    full file, because the browser kept the truncated body under the unchanged
    hash name. Revalidating a handful of small files per navigation is nothing
    on a LAN app; a conditional GET that comes back 304 costs one round trip.
    """

    async def get_response(self, path: str, scope):  # type: ignore[override]
        resp = await super().get_response(path, scope)
        resp.headers["Cache-Control"] = "no-cache"
        return resp


if config.WEB_DIST.is_dir():
    api.mount("/", NoCacheStaticFiles(directory=str(config.WEB_DIST), html=True),
              name="web")
else:
    @api.get("/")
    def index():
        return PlainTextResponse("frontend not built")


# ---------------------------------------------------------- access network
def _allowed_nets():
    nets = []
    for part in config.ALLOWED_NETS.split(","):
        part = part.strip()
        if part:
            try:
                nets.append(ipaddress.ip_network(part, strict=False))
            except ValueError:
                # fail fast, but name the variable and the bad value — a
                # bare ValueError at import time was an unreadable traceback
                # in the systemd restart loop
                raise SystemExit(
                    f"RIG_WEB_ALLOWED_NET: invalid CIDR: {part!r}") from None
    # loopback always allowed: health-checks and local tooling
    nets.append(ipaddress.ip_network("127.0.0.0/8"))
    nets.append(ipaddress.ip_network("::1/128"))
    return nets


def _normalize_ip(addr):
    """IPv4-mapped IPv6 (::ffff:127.0.0.1) -> обычный IPv4.

    На dual-stack сокете клиент loopback приходит именно в mapped-форме и без
    нормализации не попадает ни в 127.0.0.0/8, ни в ::1/128.
    """
    mapped = getattr(addr, "ipv4_mapped", None)
    return mapped if mapped is not None else addr


class LocalNetOnly:
    """ASGI middleware: reject peers outside the allowed LAN (plus loopback).

    The rig-web UI carries no auth, so by default it stays open only to the
    local network (RIG_WEB_ALLOWED_NET). Covers HTTP and WebSocket scopes;
    a WebSocket closed before accept becomes an HTTP 403 on the handshake.
    """

    def __init__(self, app, nets):
        self.app = app
        self.nets = nets

    async def __call__(self, scope, receive, send):
        if scope["type"] in ("http", "websocket"):
            client = scope.get("client") or ("", 0)
            try:
                addr = _normalize_ip(ipaddress.ip_address(client[0]))
            except ValueError:
                addr = None
            if addr is None or not any(addr in net for net in self.nets):
                if scope["type"] == "websocket":
                    await send({"type": "websocket.close", "code": 1008})
                else:
                    resp = PlainTextResponse(
                        f"403: only local network ({config.ALLOWED_NETS})", status_code=403
                    )
                    await resp(scope, receive, send)
                return
        await self.app(scope, receive, send)


class SecurityHeaders:
    """Минимальные anti-clickjacking заголовки на API и статике."""

    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope.get("type") != "http":
            await self.app(scope, receive, send)
            return

        async def send_with_headers(message):
            if message.get("type") == "http.response.start":
                headers = message.setdefault("headers", [])
                names = {k.lower() for k, _v in headers}
                if b"content-security-policy" not in names:
                    headers.append((b"content-security-policy",
                                    b"frame-ancestors 'none'"))
                if b"x-frame-options" not in names:
                    headers.append((b"x-frame-options", b"DENY"))
            await send(message)

        await self.app(scope, receive, send_with_headers)


# --------------------------------------------------- same-origin writes only
_MUTATING_METHODS = {"POST", "PUT", "PATCH", "DELETE"}
_SAFE_FETCH_SITES = {"same-origin", "none"}


def _host_and_port(value: str) -> tuple[str, int | None]:
    """(lowercase host, explicit port) from an Origin URL or a Host header."""
    raw = (value or "").strip()
    if not raw:
        return "", None
    if "//" not in raw:  # a Host header carries no scheme
        raw = "//" + raw
    try:
        parts = urlsplit(raw)
        port = parts.port
        # Host не содержит userinfo/path/query; иначе "evil.com@localhost"
        # разбирался бы как localhost и обходил allowlist.
        if (parts.username is not None or parts.password is not None
                or parts.path not in ("", "/")
                or parts.query or parts.fragment):
            return "", None
    except ValueError:  # garbage like "host:port-here" matches nothing
        return "", None
    host = (parts.hostname or "").lower().rstrip(".")
    try:
        host = str(_normalize_ip(ipaddress.ip_address(host)))
    except ValueError:
        pass
    return host, port


def _is_loopback_host(host: str) -> bool:
    """Is this host name/address the local machine?"""
    if host == "localhost" or host.endswith(".localhost"):
        return True
    try:
        return _normalize_ip(ipaddress.ip_address(host)).is_loopback
    except ValueError:
        return False


def _static_allowed_hosts() -> set:
    """Host names this machine answers on regardless of the network state."""
    hosts = {"localhost", "127.0.0.1", "::1"}
    if config.FAKE:
        # Starlette/FastAPI TestClient ходит с Host: testserver; fake mode
        # используется только в локальных тестах/разработке
        hosts.add("testserver")
    try:
        hosts.add(socket.gethostname().lower())
    except OSError:
        pass
    for raw in os.environ.get("RIG_WEB_ALLOWED_HOSTS", "").split(","):
        h = raw.strip().lower()
        if h:
            hosts.add(h)
    return hosts


_STATIC_ALLOWED_HOSTS = _static_allowed_hosts()
# Interface addresses change under a running service (a LAN that came up
# after boot, DHCP), and one psutil hiccup at import must not leave every
# LAN-IP write a 403 for the life of the process — the router refused the
# UI's own buttons from http://<lan-ip>:8090 after such a start. The
# dynamic half is rebuilt at most this often; a failed refresh keeps the
# last known set.
_IFACE_ALLOWED_HOSTS: tuple[float, frozenset] = (0.0, frozenset())
_IFACE_ALLOWED_TTL_SEC = 30.0


def _allowed_hosts() -> set:
    """The Host values this machine answers on. DNS rebinding sends
    Host == Origin == attacker.com from a page that resolved to the rig,
    which slips the Origin check above; a Host allowlist closes that hole."""
    global _IFACE_ALLOWED_HOSTS
    now = time.monotonic()
    stamp, addrs = _IFACE_ALLOWED_HOSTS
    if now - stamp > _IFACE_ALLOWED_TTL_SEC:
        try:
            fresh = frozenset(
                a.address
                for if_addrs in psutil.net_if_addrs().values()
                for a in if_addrs
                if a.family == socket.AF_INET
            )
            _IFACE_ALLOWED_HOSTS = (now, fresh)
            addrs = fresh
        except Exception:
            pass  # keep the last known addresses
    return _STATIC_ALLOWED_HOSTS | set(addrs)


class SameOriginWrites:
    """ASGI middleware: refuse cross-site writes (CSRF / DNS rebinding).

    LocalNetOnly only proves the TCP peer is on the LAN, and the browser is
    the LAN's own client — a page fetched from anywhere can post to
    http://192.168.1.6:8090 from that browser. A plain HTML form needs
    neither a preflight nor a body: `POST /api/stats/reset` with no fields
    wiped the journal, start/stop killed the model. Browsers label such
    requests, so for POST/PUT/PATCH/DELETE:

      * an `Origin` whose host differs from the request `Host` -> 403;
      * a `Sec-Fetch-Site` outside {same-origin, none} -> 403.

    No such headers at all (curl, smoke, local scripts) pass: they are not
    browsers, the peer check already covers them, and requiring an Origin
    would break every script in the repo.

    A DNS-rebinding page reaches us under its OWN host name (Host and Origin
    match), so this layer alone does not stop rebinding — it stops cross-site
    forms and XHR, whose Origin names the foreign page. Blocking rebinding
    needs a Host allowlist, which is out of scope here; the LAN bound stays as
    LocalNetOnly sets it.

    A loopback Origin is allowed on purpose: the Vite dev server (localhost:
    5173) proxies /api with changeOrigin=true, so Host is rewritten to the
    backend while the browser's Origin stays localhost — and no foreign page
    can borrow a loopback Origin.

    WebSocket handshakes get the same check: a browser sends Origin on a WS
    upgrade just like on a form post, and /ws/term is an interactive shell —
    the one endpoint that must not be reachable cross-site.
    """

    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        scope_type = scope.get("type")
        if scope_type not in ("http", "websocket"):
            await self.app(scope, receive, send)
            return
        headers = {}
        for key, value in scope.get("headers") or ():
            headers.setdefault(key.decode("latin-1").lower(),
                               value.decode("latin-1"))
        mutating = (scope_type == "http"
                    and scope.get("method", "GET").upper() in _MUTATING_METHODS)
        h_host, h_port = _host_and_port(headers.get("host", ""))
        error = None
        # Host allowlist действует и на GET: DNS-rebinding читает ответы
        # тоже.  HTTP/1.1 требует Host; локальный health-check проходит, если
        # использует loopback-Host (localhost/127.0.0.1/::1).
        if not h_host:
            error = "host header required"
        elif h_host.lower() not in _allowed_hosts():
            error = (f"host not allowed: {headers.get('host', '')!r} "
                     f"(DNS-rebinding guard)")
        if error is None and (mutating or scope_type == "websocket"):
            origin = headers.get("origin")
            if origin is not None:
                o_host, o_port = _host_and_port(origin)
                # an explicit port on both sides must agree; a missing one
                # (Host "rig" vs Origin "http://rig") is not a mismatch
                same = bool(o_host) and o_host == h_host and not (
                    o_port is not None and h_port is not None and o_port != h_port)
                # dev proxy: Vite (localhost:5173) forwards /api with
                # changeOrigin=true, so Host is the backend address while the
                # browser Origin stays localhost — and no foreign page can
                # borrow a loopback Origin
                dev_proxy = _is_loopback_host(o_host) and _is_loopback_host(h_host)
                if not (same or dev_proxy):
                    error = (f"cross-origin write refused: Origin {origin!r} "
                             f"!= Host {headers.get('host', '')!r}")
            site = headers.get("sec-fetch-site")
            if error is None and site is not None and site.lower() not in _SAFE_FETCH_SITES:
                error = f"cross-site write refused: Sec-Fetch-Site {site!r}"
        if error is not None:
            if scope_type == "websocket":
                # WebSocket уже не HTTP-ответ: JSONResponse здесь давал 500.
                # close до accept — корректный отказ handshake.
                await send({"type": "websocket.close", "code": 1008})
            else:
                resp = JSONResponse({"ok": False, "error": error}, status_code=403)
                await resp(scope, receive, send)
            return
        await self.app(scope, receive, send)


# ASGI-точка входа: сеть -> same-origin -> security-заголовки -> FastAPI.
# Это имя (а не ``api``) использует uvicorn.run и тесты.
app = SecurityHeaders(SameOriginWrites(LocalNetOnly(api, _allowed_nets())))

# uvicorn's default logging config plus one filter (poll_filter.PollFilter):
# the dashboard polls a few status endpoints every few seconds per open tab,
# and each hit would otherwise journal itself (access line + rsyslog mirror).
# Poll access lines are dropped; their errors and everything else stay.
_LOG_CONFIG = {
    "version": 1,
    "disable_existing_loggers": False,
    "formatters": {
        "default": {"()": "uvicorn.logging.DefaultFormatter",
                    "fmt": "%(levelprefix)s %(message)s",
                    "use_colors": None},
        "access": {"()": "uvicorn.logging.AccessFormatter",
                   "fmt": ('%(levelprefix)s %(client_addr)s - '
                           '"%(request_line)s" %(status_code)s')},
    },
    "handlers": {
        "default": {"formatter": "default",
                    "class": "logging.StreamHandler",
                    "stream": "ext://sys.stderr"},
        "access": {"formatter": "access",
                   "class": "logging.StreamHandler",
                   "stream": "ext://sys.stderr"},
    },
    "filters": {"polls": {"()": "poll_filter.PollFilter"}},
    "loggers": {
        "uvicorn": {"handlers": ["default"], "level": "INFO"},
        "uvicorn.error": {"level": "INFO"},
        "uvicorn.access": {"handlers": ["access"], "level": "INFO",
                           "propagate": False, "filters": ["polls"]},
    },
}


if __name__ == "__main__":
    import uvicorn

    # timeout_graceful_shutdown: open SSE streams never finish on their own —
    # without this a SIGTERM'd instance lingers forever holding a stale hub
    uvicorn.run(app, host=config.HOST, port=config.PORT, log_level="info",
                timeout_graceful_shutdown=3, proxy_headers=False,
                log_config=_LOG_CONFIG)
