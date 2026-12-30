"""FastAPI entrypoint: API routes + static web/dist.

Run:  RIG_WEB_FAKE=1 RIG_WEB_PORT=18090 RIG_WEB_DATA_DIR=.dev-data python server/app.py
"""
import asyncio
import hashlib
import json
import logging
import math
import threading
import time
from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import Depends, FastAPI, Query, Request, WebSocket
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import (FileResponse, JSONResponse, PlainTextResponse,
                               Response, StreamingResponse)
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

import auth
import collectors
import comfy
import config
import engine_stream
import events
import model_settings
import power
import relay
import settings_api
import strata as models_ctl
import term
import vpn
from _audit import _audit_safe, _client_host
from auth import _cookie_value
from collectors import usage
from collectors._util import BoundedQueue, Throttled
from events import (_stamp_loading, SseClientsMaxError,
                    current_means_30s, finite_json, hub,
                    history_points, kiosk_history, models_payload)
from kiosk_api import project
# The middleware stack lives in server/middleware.py; the names below are
# re-exported so existing imports and tests keep working.
from middleware import (  # noqa: F401
    AUTH_EXEMPT_PATHS,
    AUTH_PROTECTED_GET_PREFIXES,
    LocalNetOnly,
    RequireAuth,
    SameOriginWrites,
    SecurityHeaders,
    _allowed_hosts,
    _allowed_nets,
    _host_allowed,
    _host_and_port,
    _is_loopback_host,
    _normalize_ip,
    _static_allowed_hosts,
    auth_required,
)
# Name facades: the power and settings blocks live in their own modules, but
# their names stay in the app namespace — direct test calls (app.PowerRequest,
# app._editable_config) and the lifespan (app._gpus) keep working.
from model_settings import ModelSettingsBody, _editable_config, _gpus  # noqa: F401
from power import PowerRequest

# The rig-web loggers' INFO lines (the start-time GPU detection, terminal
# sessions, collector failures) need their own handler: the root logger's
# default WARNING would drop them. Scoped to the rig-web namespace so a
# library's INFO stays quiet.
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

# Direct-LAN request body cap (B17/N111): mirrors the relay path's 1 MiB
# frame-body cap. Every hand-read JSON body goes through _read_body — a
# declared Content-Length over the limit is refused before reading, and a
# streamed body stops as soon as it crosses the limit.
_MAX_REQUEST_BODY_BYTES = 1024 * 1024


class _RequestBodyTooLarge(Exception):
    """The request body exceeds _MAX_REQUEST_BODY_BYTES."""


async def _read_body(request: Request) -> bytes:
    declared = request.headers.get("content-length")
    if declared:
        try:
            if int(declared) > _MAX_REQUEST_BODY_BYTES:
                raise _RequestBodyTooLarge
        except ValueError:
            pass  # unparsable header: the streamed byte count still bounds it
    chunks: list[bytes] = []
    total = 0
    async for chunk in request.stream():
        total += len(chunk)
        if total > _MAX_REQUEST_BODY_BYTES:
            raise _RequestBodyTooLarge
        chunks.append(chunk)
    return b"".join(chunks)


def _body_too_large_response() -> JSONResponse:
    return JSONResponse({"ok": False, "error": "request body too large"},
                        status_code=413)


@asynccontextmanager
async def lifespan(fastapi_app: FastAPI):
    hub.start(asyncio.get_running_loop())
    usage.start_worker()   # request journal + energy integration
    # The relay tunnel (plan 2026-12-27): the argument is the GLOBAL `app`
    # — the FULL middleware stack — never `fastapi_app`: a bare FastAPI
    # would dispatch kiosk requests without LocalNetOnly /
    # SameOriginWrites / RequireAuth (plan §6.1). The lifespan runs after
    # the module import, so the global is bound by then.
    if config.RELAY_URL:
        relay.start(app)
    _gpus()                # the settings form's GPU list, fixed at daemon start
    comfy_progress = comfy.start_progress()   # the ComfyUI run-progress reader
    # Auto-start of the last model: the last_model.json journal plus the
    # engine state decide whether to run the starter (strata.resume_once).
    models_ctl.start_resume_thread()
    try:
        yield
    finally:
        # stop the tunnel first: no new dispatches while the workers below
        # shut down (relay.stop is a no-op when the relay never started)
        try:
            await relay.stop()
        except Exception:
            pass
        comfy_progress.cancel()
        try:
            await asyncio.gather(comfy_progress, return_exceptions=True)
        except Exception:
            pass
        # The usage worker stop joins a thread: the join must not block the
        # event loop, so the synchronous function goes to the threadpool.
        # stop_worker is an unconditional re-export of the journal facade —
        # a failure here is logged, shutdown continues.
        try:
            await run_in_threadpool(usage.stop_worker)
        except Exception:
            _log.exception("usage worker stop failed")
        try:
            # hub.stop joins the collector threads (up to 2 s each):
            # off the event loop, like the usage worker stop above
            await run_in_threadpool(hub.stop)
        except Exception:
            pass
        try:
            engine_stream.stream.stop()
        except Exception:
            pass
        # End the auto-start pass off the event loop: the facade signals the
        # resume stop event and joins the detached thread with a bound, so a
        # stuck pass delays the shutdown by at most its timeout — the bound
        # lives in stop_resume_thread, not here.
        try:
            await run_in_threadpool(models_ctl.stop_resume_thread)
        except Exception:
            pass
        # Background job orphans on server death. KillMode=process: systemd
        # leaves the cgroup alone on restart, and closing the pty master
        # sends SIGHUP only to the foreground group — background jobs
        # (`cmd &`) survive `systemctl restart`. close_all() is idempotent;
        # its /proc walks are blocking, hence the threadpool.
        try:
            await run_in_threadpool(term.close_all)
        except Exception:
            _log.exception("term close_all failed")


# Routes hang off ``api``; ``app`` below is the wrapped ASGI stack
# (middleware + api) — the entry point for uvicorn.run and the tests.
api = FastAPI(title="rig-web", lifespan=lifespan)

_log = logging.getLogger("rig-web.app")
_MODEL_LIST_ERR_SEC = 30.0
# One shared gate for the model-list failure log: the 30 s cadence lives in
# Throttled instead of a mutable global timestamp
_MODEL_LIST_ERR_GATE = Throttled(_MODEL_LIST_ERR_SEC)


def _log_model_list_failure(exc: BaseException) -> None:
    """Throttled: a broken starter dir or engine would otherwise log once per
    poll (2 Hz) and drown the journal."""
    if _MODEL_LIST_ERR_GATE.allow():
        _log.exception("model list failed: %r", exc)


# ---------------------------------------------------------------- api state
def _degraded_state() -> dict:
    """Contract-shaped empty snapshot for the cold-hub + failing-collectors
    fallback: the frontend reads state.strata.engine.up and the chart blocks
    unconditionally.  collectors.fallbacks() is the single source of the
    neutral blocks, so the degraded shape cannot drift from a live one."""
    return {"ts": time.time(), "build": config.BUILD, **collectors.fallbacks()}


@api.get("/api/state")
def api_state():
    """The hub's newest snapshot — the same body as the SSE `snapshot` event,
    at most one tick (0.5 s) old; collecting fresh on every poll would
    duplicate the whole collection and race the hub. A fresh collect remains
    as the fallback for when the hub has produced nothing (startup race,
    tests without the hub)."""
    snap = hub.last_snapshot()
    if snap is None:
        try:
            snap = {"ts": time.time(), **collectors.collect_snapshot()}
        except Exception:  # degrade, never 500 — but keep the contract shape
            snap = _degraded_state()
        # the cold path builds the snapshot outside the hub: put the live
        # load guard on it as well
        _stamp_loading(snap)
    else:
        # do not mutate the hub's shared object: adding build must not change
        # an SSE frame already handed out
        snap = dict(snap)
    snap["build"] = config.BUILD
    return JSONResponse(finite_json(snap))


@api.get("/api/kiosk/state")
def api_kiosk_state():
    """Compact projection for the Android kiosk (contract: android/rig-web-kiosk/docs/API.md).

    The cold path mirrors api_state exactly — hub snapshot, fresh collect,
    degraded fallback, load-guard stamp — then projects to the kiosk-only
    shape; the collection itself is never repeated. Read-only, no auth
    changes: the existing middleware stack applies as-is."""
    snap = hub.last_snapshot()
    if snap is None:
        try:
            snap = {"ts": time.time(), **collectors.collect_snapshot()}
        except Exception:  # degrade, never 500 — but keep the contract shape
            snap = _degraded_state()
        # the cold path builds the snapshot outside the hub: put the live
        # load guard on it as well
        _stamp_loading(snap)
    else:
        # do not mutate the hub's shared object: adding build must not change
        # an SSE frame already handed out
        snap = dict(snap)
    snap["build"] = config.BUILD
    out = project(snap, config.POWER_ENABLED == "1")
    # the trailing 30 s means ride the rates block (user decision
    # 2026-12-20): the server owns the history ring, so it owns the means;
    # a degraded path without a rates block simply carries no means
    rates = out.get("rates")
    if isinstance(rates, dict):
        rates.update(current_means_30s())
    return JSONResponse(finite_json(out))


@api.get("/api/kiosk/history")
def api_kiosk_history(window_s: str | None = Query(None)):
    """The kiosk seed history: the chart ring without the dead core grid
    and with the trailing 30 s means baked in (contract: android/rig-web-kiosk/docs/API.md).

    Optional ``window_s`` (E-5 phase 3): the trailing window in seconds
    anchored at the newest ring point; missing, junk or non-positive
    falls back to the full ring — the default contract."""
    return JSONResponse(
        {"points": finite_json(kiosk_history(_opt_window(window_s)))})


# ------------------------------------------------------- kiosk self-update
@api.get("/api/kiosk/version")
def api_kiosk_version():
    """The kiosk self-update manifest (user decision 2026-12-20): the newest
    versionCode the rig holds. The tablet compares it against its own build
    and, when newer, pulls the APK from /api/kiosk/apk. A missing directory
    or manifest answers versionCode 0 — "no update" — never a 500."""
    manifest = config.KIOSK_RELEASE_DIR / config.KIOSK_MANIFEST_NAME
    try:
        data = json.loads(manifest.read_text())
        version = int(data.get("versionCode", 0))
        name = data.get("versionName", "")
    except Exception:
        version, name = 0, ""
    return JSONResponse({"versionCode": version, "versionName": name})


def _kiosk_apk_filename():
    """The download filename (user decision 2026-12-28): the staged
    manifest names it rig-web-kiosk-<version>.apk, so a browser or a phone
    save lands a human-readable name instead of kiosk-release.apk. The
    version part (versionName, else versionCode) is restricted to
    filename-safe characters: the manifest is staged by the deploy scripts,
    but a hand-edited or broken one must never inject header content. A
    missing or junk manifest falls back to the bare name."""
    version = ""
    try:
        data = json.loads((config.KIOSK_RELEASE_DIR
                           / config.KIOSK_MANIFEST_NAME).read_text())
        version = str(data.get("versionName")
                      or data.get("versionCode") or "")
    except Exception:
        pass
    version = "".join(c for c in version
                      if c.isascii() and (c.isalnum() or c in "._-"))
    return (f"rig-web-kiosk-{version}.apk" if version
            else "rig-web-kiosk.apk")


@api.get("/api/kiosk/apk")
def api_kiosk_apk():
    """The staged release APK; 404 while no release is staged. The download
    carries a Content-Disposition name (rig-web-kiosk-<version>.apk); the
    hub relays this header through — its response allowlist carries it."""
    apk = config.KIOSK_RELEASE_DIR / config.KIOSK_APK_NAME
    if not apk.is_file():
        return JSONResponse({"error": "no release staged"}, status_code=404)
    return FileResponse(apk,
                        media_type="application/vnd.android.package-archive",
                        headers={"Content-Disposition":
                                 f'attachment; '
                                 f'filename="{_kiosk_apk_filename()}"'})


# ------------------------------------------------------------------ history
@api.get("/api/history")
def api_history(window_s: str | None = Query(None)):
    """Chart history kept server-side: a fresh page opens with filled
    charts. Optional ``window_s`` (E-5 phase 3): the same trailing-window
    semantics as /api/kiosk/history; the web dashboard does not pass it —
    the default answers the full ring."""
    return JSONResponse(
        {"points": finite_json(history_points(_opt_window(window_s)))})


# ---------------------------------------------------------------- statistics
def _opt_float(value: str | None) -> float | None:
    """Epoch seconds from a query string, None when the value is garbage.

    Parsed by hand on purpose: a `float` type in the route signature would
    make FastAPI answer 422 instead of falling back to the week window for
    broken from/to."""
    try:
        parsed = float(value)  # type: ignore[arg-type]
    except (TypeError, ValueError, OverflowError):
        return None
    return parsed if math.isfinite(parsed) else None


def _opt_window(value: str | None) -> float | None:
    """window_s query parsing (E-5 phase 3, android/rig-web-kiosk/docs/API.md): positive
    finite floats only. Missing, junk, zero or negative falls back to
    None — the default contract is the full ring. Hand-parsed for the
    same reason as _opt_float: a float type in the route signature would
    make FastAPI answer 422 instead of the fallback."""
    parsed = _opt_float(value)
    if parsed is None or parsed <= 0.0:
        return None
    return parsed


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
        return JSONResponse({"error": f"failed to save prices: {exc}"}, status_code=400)


# ------------------------------------------------------------------ settings
# GET/PUT /api/settings: the settings section. The spec table, the value
# resolution and the persistence live in server/settings_api.py; these are
# the thin handlers (see the note on power above — why without
# include_router). Registered before the static mount at "/" on purpose.
@api.get("/api/settings")
def api_settings():
    return settings_api.settings_response()


@api.put("/api/settings")
async def api_settings_put(request: Request):
    """The body is read by hand, like api_stats_reset: a pydantic body would
    answer 422 in its own shape, breaking the {ok:false, error} convention
    and the contract's 400/415 codes."""
    ctype = (request.headers.get("content-type") or "").split(";")[0].strip().lower()
    if ctype != "application/json":
        return JSONResponse({"ok": False,
                             "error": "Content-Type: application/json required"},
                            status_code=415)
    try:
        raw = await _read_body(request)
    except _RequestBodyTooLarge:
        return _body_too_large_response()
    try:
        payload = json.loads(raw)
    except ValueError:
        return JSONResponse({"ok": False, "error": "body is not JSON"},
                            status_code=400)
    if not isinstance(payload, dict):
        # null/list/str/number are not a settings body
        return JSONResponse({"ok": False, "error": "expected a JSON object"},
                            status_code=400)
    values = payload.get("values")
    if values is None:
        # a missing values object is treated as the empty no-op; a
        # wrong-typed one is refused below
        values = {}
    if not isinstance(values, dict):
        return JSONResponse({"ok": False,
                             "error": "values must be a JSON object"},
                            status_code=400)
    for key, value in values.items():
        if not isinstance(value, str):
            # settings.json stores strings; a number would arrive unquoted
            # from a hand-rolled client — name the offending key
            return JSONResponse(
                {"ok": False,
                 "error": f"values must be an object of strings: {key} is not"},
                status_code=400)
    return settings_api.apply_settings(values, request)


@api.post("/api/stats/reset")
async def api_stats_reset(request: Request):
    """Wipe the journal; the price settings stay. With {"model": "..."} only
    that model's requests are deleted (energy is whole-rig and stays).

    The body is read by hand: FastAPI's optional BaseModel would accept a
    body-less POST, which is exactly what a cross-site HTML form produces;
    requiring JSON also forces a browser preflight. An empty body is still
    taken as {} for local scripts (curl -X POST -H 'Content-Type: application/json')."""
    ctype = (request.headers.get("content-type") or "").split(";")[0].strip().lower()
    if ctype != "application/json":
        return JSONResponse({"ok": False,
                             "error": "Content-Type: application/json required"},
                            status_code=415)
    try:
        raw = await _read_body(request)
    except _RequestBodyTooLarge:
        return _body_too_large_response()
    model = None
    if raw.strip():
        try:
            payload = json.loads(raw)
        except ValueError:
            return JSONResponse({"ok": False, "error": "body is not JSON"},
                                status_code=400)
        if not isinstance(payload, dict):
            # null/list/str/number are not a reset body: a bare `null` must
            # not fall through to the full-reset branch below
            return JSONResponse({"ok": False, "error": "expected a JSON object"},
                                status_code=400)
        model = payload.get("model")
        if model is not None and not isinstance(model, str):
            return JSONResponse({"ok": False, "error": "model must be a string"},
                                status_code=400)
    try:
        # usage.reset walks the starter dir, may poll the engine and rebuilds
        # the rollups: blocking work that must not freeze the event loop
        # (SSE clients included) — threadpool, as /ws/log runs find_model
        result = await run_in_threadpool(usage.reset, model)
    except Exception as exc:
        return JSONResponse({"error": f"reset failed: {exc}"}, status_code=500)
    # destructive operations land in the rig-web journal: who and how much
    _log.info("audit: stats reset (%s) from %s: deleted=%s",
              "full" if model is None else f"model={model!r}",
              _client_host(request), result.get("deleted"))
    return JSONResponse(result)


# ------------------------------------------------------------------ models
@api.get("/api/models")
def api_models():
    try:
        return JSONResponse(models_payload())
    except Exception as exc:
        # a broken list must not look like "no models" without a trace
        _log_model_list_failure(exc)
        # the degraded body keeps the TASK.md shape (200 + empty list, not a
        # 500), but an `error` marker tells the UI "the list could not be
        # read" apart from "there are no starters at all"; the marker is
        # present only on failure, so a successful body stays clean
        return JSONResponse({"current": "", "items": [], "speeds": [],
                             "error": str(exc)})


def _action_response(result: dict, default_code: int):
    code = result.pop("code", default_code)
    return JSONResponse(result, status_code=code)


def _model_action(fn, model_id: str, default_code: int):
    """Run a start/stop action, turning any surprise into a JSON 500.

    The action shells out to the starter scripts (setsid/nohup, engine
    probes) — an unexpected OSError/Timeout must not reach the client as a
    bare traceback instead of {ok:false,error}."""
    try:
        return _action_response(fn(model_id), default_code)
    except Exception as exc:
        return JSONResponse({"ok": False, "error": f"action failed: {exc}"},
                            status_code=500)


def _audit_outcome(resp: JSONResponse) -> str:
    """«202» / «409 <error>»: how an action ended, for the audit line."""
    try:
        payload = json.loads(resp.body)
    except ValueError:
        return str(resp.status_code)
    error = payload.get("error") if isinstance(payload, dict) else None
    return (f"{resp.status_code} {_audit_safe(str(error))}"
            if error else str(resp.status_code))


@api.post("/api/models/{model_id}/start")
def api_model_start(model_id: str, request: Request = None):
    resp = _model_action(models_ctl.start_model, model_id, 202)
    _log.info("audit: model start %s from %s: %s",
              _audit_safe(model_id), _client_host(request),
              _audit_outcome(resp))
    return resp


@api.post("/api/models/{model_id}/stop")
def api_model_stop(model_id: str, request: Request = None):
    resp = _model_action(models_ctl.stop_model, model_id, 200)
    _log.info("audit: model stop %s from %s: %s",
              _audit_safe(model_id), _client_host(request),
              _audit_outcome(resp))
    return resp


# -------------------------------------------------- engine log (REST tail)
_LOG_MAX_BYTES = 262_144  # per poll: cap the delta so the UI never chokes
# Replacement detection, two ways. Preferred: the response carries the file
# `ident` ("dev:ino") and the client echoes it back — per-client stateless,
# no shared state. Fallback for clients that do not send it: the last
# (dev, ino) seen per log path, so a replaced log file (rotation, a restart
# that recreates it) still invalidates the client's old offset — but a
# shared map lets one client's poll erase the replacement signal for
# another, hence the echo protocol above.
_LOG_FILE_IDENTS: dict[str, tuple[int, int]] = {}
_LOG_FILE_IDENTS_LOCK = threading.Lock()


# --------------------------------------------------- engine log file picking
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


# Content-generation token for the log delta protocol. `ident` stays the
# stable "dev:ino" file identity; `token` adds a fingerprint of the bytes
# already served (the last min(offset, 4096) bytes before the returned
# offset), so a client that echoes it can tell an append from a
# truncate+regrow of the SAME inode. The token is optional: old clients keep
# the ident-only semantics, and a response without a file may omit it.
_LOG_TOKEN_HEAD_BYTES = 4096
_LOG_TOKEN_FP_HEX = 16  # blake2b(digest_size=8)


def _log_token(path: Path, st, offset: int) -> str | None:
    """``dev:ino:offset:fingerprint`` for the bytes already served.

    The fingerprint covers the last min(offset, 4096) bytes before
    ``offset``. Appending after that point leaves it unchanged; any rewrite
    of the served range (including a truncate+regrow that keeps the file's
    banner) changes it. For offset=0 the range is empty, so the fingerprint
    is the hash of an empty byte string.
    """
    start = max(0, offset - _LOG_TOKEN_HEAD_BYTES)
    try:
        with path.open("rb") as fh:
            fh.seek(start)
            head = fh.read(offset - start)
    except OSError:
        return None
    fp = hashlib.blake2b(head, digest_size=8).hexdigest()
    return f"{st.st_dev}:{st.st_ino}:{offset}:{fp}"


def _parse_log_token(token: str):
    parts = token.split(":", 3)
    if len(parts) != 4:
        return None
    try:
        dev, ino, offset = int(parts[0]), int(parts[1]), int(parts[2])
    except ValueError:
        return None
    fp = parts[3]
    if offset < 0 or len(fp) != _LOG_TOKEN_FP_HEX:
        return None
    try:
        int(fp, 16)
    except ValueError:
        return None
    return dev, ino, offset, fp


def _token_matches(token: str, path: Path, st, offset: int) -> bool:
    """Does ``token`` still describe the bytes the client consumed?

    The token is valid only for the exact offset it was issued for, on the
    same dev/ino, with the file still at least that long. The fingerprint is
    recomputed over the same trailing range of the current file: equal means
    the served bytes are intact (an append is fine), different means they
    were replaced and the client must jump to the tail.
    """
    parsed = _parse_log_token(token)
    if parsed is None:
        return False
    dev, ino, token_offset, old_fp = parsed
    if dev != st.st_dev or ino != st.st_ino:
        return False
    if token_offset != offset or token_offset > st.st_size:
        return False
    start = max(0, token_offset - _LOG_TOKEN_HEAD_BYTES)
    try:
        with path.open("rb") as fh:
            fh.seek(start)
            head = fh.read(token_offset - start)
    except OSError:
        return False
    return hashlib.blake2b(head, digest_size=8).hexdigest() == old_fp


@api.get("/api/models/{model_id}/log")
def api_model_log(model_id: str, offset: int = -1,
                  max_bytes: int = _LOG_MAX_BYTES, ident: str = "",
                  token: str = ""):
    """Tail of the engine log for one model (REST snapshot; live streaming
    goes over /ws/log).

    Delta protocol: first call passes offset=-1 and gets the last `max_bytes`;
    then poll with the returned offset and append `text`. The response also
    carries the file `ident` ("dev:ino") and a content `token`: echo either
    back on the next poll. A stale ident means the file was replaced (new
    inode); a stale token additionally catches a truncate+regrow of the same
    inode, which ident alone cannot see. Clients that send neither keep the
    legacy server-side last-seen fallback.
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
        st = path.stat()
        ident_cur = f"{st.st_dev}:{st.st_ino}"
        if token:
            # The content token is the precise per-client signal: it also
            # catches a truncate+regrow of the same inode, which ident
            # cannot see. A malformed token, or one issued for another
            # offset, is treated as stale (safe tail).
            replaced = not _token_matches(token, path, st, offset)
        elif ident:
            # per-client stateless detection: compare what the client holds
            # against the current file; the shared map stays untouched
            replaced = ident != ident_cur
        else:
            with _LOG_FILE_IDENTS_LOCK:
                seen = _LOG_FILE_IDENTS.get(str(path))
                _LOG_FILE_IDENTS[str(path)] = ident_cur
            # a replaced file (new inode) invalidates the client's offset
            # even when the new file is bigger: jump to its tail instead of
            # serving the middle of a different file
            replaced = seen is not None and seen != ident_cur
        size = st.st_size
        # negative or stale offset (file replaced/truncated) -> jump to the tail
        start = (max(0, size - max_bytes)
                 if (offset < 0 or offset > size or replaced) else offset)
        with path.open("rb") as fh:
            fh.seek(start)
            data = fh.read(max_bytes)
    except OSError:
        # the file vanished between the is_file() check and the open (/tmp
        # cleanup, a restart): an empty tail, not a 500 — the client's delta
        # loop simply continues from offset 0
        return {"path": str(path), "size": 0, "offset": 0, "text": "",
                "running": running}
    # UTF-8 alignment of the served slice:
    # - the read may start mid-character (start = size - max_bytes): skip the
    #   leading continuation bytes so the text does not open with U+FFFD;
    # - the writer may be mid-character at EOF: drop the incomplete trailing
    #   sequence — the offset below stays before it, so the next poll picks
    #   the whole character up
    head = 0
    while head < len(data) and (data[head] & 0xC0) == 0x80:
        head += 1
    data = data[head:]
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError as exc:
        if exc.reason == "unexpected end of data":
            data = data[:exc.start]
        text = data.decode("utf-8", "replace")
    out_offset = start + head + len(data)
    response = {
        "path": str(path),
        "size": size,
        "offset": out_offset,
        "text": text,
        "running": running,
        "ident": ident_cur,
    }
    # Every file answer carries a token for the offset it returns, including
    # offset=0 (the empty-range fingerprint).
    token_cur = _log_token(path, st, out_offset)
    if token_cur is not None:
        response["token"] = token_cur
    return response


# -------------------------------------------------- engine output stream (WS)
# hard cap on concurrent viewers: each session holds a tailer subscription and
# its own buffer; the UI opens one per model tab, so 4 is the working set and
# a leaked session can neither exhaust memory nor keep the tailers talking
# (RIG_WEB_MAX_LOG_SESSIONS)
_LOG_WS_MAX_SESSIONS = config.MAX_LOG_SESSIONS
# per-connection budget for QUEUED output in bytes: a chunk can be 400 KB
# (engine_stream.BACKLOG_BYTES), so a chunk-count budget would pin up to
# ~800 MB in one stalled tab.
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
        # _resolve_engine_log does is_file()/stat() over the candidates —
        # file IO, like the attach below, must not hold the event loop
        path = await run_in_threadpool(_resolve_engine_log, item)
        loop = asyncio.get_running_loop()
        # byte-budgeted FIFO of the not-yet-sent frames: a slow client loses
        # the OLDEST chunks until the queue fits the budget — the viewer must
        # never block the tailer thread. keep_last: a lone oversized chunk
        # survives instead of evicting itself. offer() runs on the loop
        # (call_soon_threadsafe) and the pump on the same thread, so
        # BoundedQueue needs no lock; the Event only wakes the pump.
        queue = BoundedQueue(_LOG_WS_BUDGET_BYTES, keep_last=True)
        wake = asyncio.Event()
        drop_logged = False

        def offer(data: bytes) -> None:
            nonlocal drop_logged
            evicted = queue.push(data, len(data))
            if evicted and not drop_logged:
                drop_logged = True
                _log.warning("ws/log: client behind, dropped %d queued frame(s)",
                             evicted)
            wake.set()

        def on_chunk(data: bytes) -> None:
            loop.call_soon_threadsafe(offer, data)

        # meta BEFORE subscribing: even if attach raises, the client receives a
        # frame and its reconnect loop (not a silent stuck socket) handles it
        await ws.send_text(json.dumps({"type": "meta", "model": model_id,
                                       "path": str(path) if path else None}))
        # attach cannot be cancelled mid-flight: the threadpool thread finishes
        # it and registers on_chunk even when this handler task is cancelled
        # (uvicorn shutdown), and `except Exception` misses CancelledError.
        # The flag+box hands the detach to whichever side gets there first, so
        # the subscription never outlives the handler.
        attach_guard = threading.Lock()
        attach_state = {"detach": None, "abandoned": False}

        def _attach():
            backlog, sub_detach = engine_stream.stream.attach(
                model_id, path, on_chunk)
            with attach_guard:
                if attach_state["abandoned"]:
                    gone = True
                else:
                    attach_state["detach"] = sub_detach
                    gone = False
            if gone:
                sub_detach()  # the handler is already gone: do not leak the sub
            return backlog, sub_detach

        try:
            # attach reads up to 400 KB of backlog under the pump's lock:
            # blocking file IO must not hold the event loop
            backlog, detach = await run_in_threadpool(_attach)
        except Exception:
            # attach failed on its own (e.g. the pump could not start — the
            # engine_stream side unregisters a half-registered cb itself):
            # close and let the client's reconnect loop handle it
            await ws.close()
            return
        except BaseException:
            # CancelledError: mark the in-flight attach abandoned (it
            # self-detaches when it lands) and detach whatever already landed
            with attach_guard:
                attach_state["abandoned"] = True
                landed = attach_state["detach"]
            if landed is not None:
                landed()
            raise

        async def _pump() -> None:
            if backlog:
                await ws.send_bytes(backlog)
            while True:
                while len(queue) == 0:
                    wake.clear()
                    await wake.wait()
                data = queue.popleft()
                await ws.send_bytes(data)

        async def _drain_input() -> None:
            # the socket has no client->server protocol, but it must still be
            # READ: on a quiet log the writer never fails (no frame to send),
            # so only receive() turns a client close into a
            # websocket.disconnect frame right away.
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
# POST /api/power: the reboot/shutdown logic (commands, RIG_WEB_POWER_*
# overrides, sudo -n preflight, delayed start) lives in server/power.py;
# this is the thin handler (no include_router on purpose: FastAPI 0.165
# mounts routers lazily — _IncludedRouter in api.routes — and the route
# list must stay as it is).
@api.post("/api/power")
def api_power(req: PowerRequest, request: Request = None):
    # request defaults: tests call the handler directly without an ASGI scope
    return power.handle_power(req, request)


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
    return JSONResponse({"ok": False, "error": "ComfyUI is not installed"},
                        status_code=404)


def _privileged_failed(exc: Exception) -> JSONResponse:
    """sudo/systemctl/wg-quick failure: the client gets the reason in the
    same {ok:false, error} shape the actions answer with, not a traceback."""
    return JSONResponse({"ok": False, "error": str(exc)}, status_code=502)


@api.get("/api/comfy/status")
def api_comfy_status():
    if config.FAKE:
        # Fake mode is a synthetic rig: never read the real unit/HTTP of a
        # ComfyUI that may happen to be installed on the machine running
        # the dev server or the smoke.
        return comfy._not_installed()
    return comfy.status()


@api.post("/api/comfy/action")
def api_comfy_action(req: ComfyAction, request: Request = None):
    if req.action not in ("start", "stop", "restart"):
        return JSONResponse({"ok": False, "error": "start|stop|restart"}, status_code=400)
    if config.FAKE:
        # installed() is a plain stat; it preserves the local smoke contract
        # (404 without a unit) while making a real mutation impossible on a
        # machine that does have ComfyUI.
        if not comfy.installed():
            return _comfy_absent()
        _log.info("audit: comfy %s from %s: fake",
                  req.action, _client_host(request))
        return {"ok": True, "fake": True, "state": "fake"}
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
    # an empty list is allowed: comfy.set_devices removes the pin — the unit
    # runs on all cards out of the box (its docstring) — and the UI's "all
    # cards — apply" button sends exactly []
    if any(not (0 <= d <= 15) for d in req.devices):
        return JSONResponse({"ok": False, "error": "devices: indices must be 0-15"},
                            status_code=400)
    if len(set(req.devices)) != len(req.devices):
        return JSONResponse({"ok": False, "error": "devices must not repeat"},
                            status_code=400)
    if req.default is not None and req.default not in req.devices:
        return JSONResponse({"ok": False,
                             "error": "default device must be among the selected devices"},
                            status_code=400)
    if config.FAKE:
        if not comfy.installed():
            return _comfy_absent()
        _log.info("audit: comfy devices from %s: devices=%s default=%s (fake)",
                  _client_host(request), req.devices, req.default)
        return {"ok": True, "fake": True, "devices": req.devices,
                "default": req.default}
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
        return JSONResponse({"ok": False, "error": "journal unavailable"}, status_code=503)
    _log.info("audit: comfy stages reset from %s: model=%s removed=%s",
              _client_host(request), _audit_safe(req.model or "all"), removed)
    return {"ok": True, "removed": removed}


# ----------------------------------------------------------------------- VPN
@api.get("/api/vpn/status")
def api_vpn_status():
    """WireGuard channel state; cached server-side, polled by the dashboard.
    `configured` gates the button: a rig without a wg-quick config shows none.

    Fake mode is synthetic: no `wg show`/sudo probe of the host's real
    WireGuard state."""
    if config.FAKE:
        return vpn.fake_status(up=False, configured=vpn.configured())
    return vpn.status()


class VpnAction(BaseModel):
    up: bool


@api.post("/api/vpn/action")
def api_vpn_action(req: VpnAction, request: Request = None):
    """wg-quick up/down on the rig's interface; refuses where the interface
    is not configured (the button does not exist there either)."""
    if config.FAKE:
        # configured() is a read-only probe (stat, then sudo `test -f` at
        # worst): keep the not-configured 502 contract, but never run
        # wg-quick in fake mode.
        if not vpn.configured():
            return JSONResponse(
                {"ok": False,
                 "error": f"interface {config.VPN_IFACE} is not configured"},
                status_code=502)
        status = vpn.fake_status(up=req.up, configured=True)
        _log.info("audit: vpn %s from %s: fake",
                  "up" if req.up else "down", _client_host(request))
        return {"ok": True, "fake": True, "status": status}
    try:
        status = vpn.set_up(req.up)
    except Exception as exc:  # noqa: BLE001 - wg-quick/sudo failure: say why
        return _privileged_failed(exc)
    # as every other privileged action: who asked for it and what happened
    # (a failed wg-quick/sudo logs itself in the system journal)
    _log.info("audit: vpn %s from %s: ok",
              "up" if req.up else "down", _client_host(request))
    return {"ok": True, "status": status}


# --------------------------------------------------------------- authorization
# Device-token authorization for the dangerous operations (plan 2026-12-25,
# sections 2-3). The storage, the session model, the pair codes, the kiosk
# provision codes and the rate limiting live in server/auth.py; these are the
# thin handlers. The actual protection of the dangerous routes is the
# deny-by-default RequireAuth middleware — NOT a Depends on every route.
# Login bodies are read by hand like api_stats_reset: a pydantic body would
# answer 422 in its own shape, breaking the {ok:false, error} convention.
# Secrets (tokens, device secrets, pair codes, provision codes) are never
# logged.
_AUTH_MAX_NAME_LEN = 64


def _auth_disabled() -> JSONResponse:
    """404 for the auth endpoints while authorization is disabled (no admin
    token, no store): the feature is not configured, same pattern as
    GET /api/tls/ca without TLS."""
    return JSONResponse({"ok": False, "error": "authorization is disabled"},
                        status_code=404)


async def _auth_json_body(request: Request):
    """(payload dict, None) on success, (None, JSONResponse) on a non-JSON
    or non-object body — the project's 415/400 convention."""
    ctype = (request.headers.get("content-type") or "").split(";")[0].strip().lower()
    if ctype != "application/json":
        return None, JSONResponse(
            {"ok": False, "error": "Content-Type: application/json required"},
            status_code=415)
    try:
        raw = await _read_body(request)
    except _RequestBodyTooLarge:
        return None, _body_too_large_response()
    try:
        payload = json.loads(raw)
    except ValueError:
        return None, JSONResponse({"ok": False, "error": "body is not JSON"},
                                  status_code=400)
    if not isinstance(payload, dict):
        return None, JSONResponse({"ok": False, "error": "expected a JSON object"},
                                  status_code=400)
    return payload, None


def _session_cookie(resp: JSONResponse, secret: str) -> None:
    """The session cookie: HttpOnly + SameSite=Strict + Path=/, Max-Age from
    RIG_WEB_AUTH_SESSION_DAYS. Secure only under TLS (an http answer could
    never set it then; the dev/fake mode stays http)."""
    resp.set_cookie(key=auth.COOKIE_NAME, value=secret,
                    max_age=config.AUTH_SESSION_DAYS * 86400,
                    path="/", httponly=True, samesite="strict",
                    secure=config.TLS_ENABLED)


def _clear_session_cookie(resp: JSONResponse) -> None:
    resp.set_cookie(key=auth.COOKIE_NAME, value="", max_age=0, path="/",
                    httponly=True, samesite="strict",
                    secure=config.TLS_ENABLED)


def _request_session(request: Request) -> dict | None:
    """The session identity behind the request cookie, None when absent or
    invalid (the middleware already refused such requests on protected
    routes; the status endpoint answers authed:false instead)."""
    cookie = _cookie_value(request.scope, auth.COOKIE_NAME)
    if not cookie:
        return None
    return auth.session_identity(cookie)


@api.post("/api/auth/login")
async def api_auth_login(request: Request):
    """Exchange a credential (a device secret or the emergency admin token)
    for the session cookie. >10 failures per minute per IP -> 429."""
    if not auth.enabled():
        return _auth_disabled()
    ip = _client_host(request)
    if auth.rate_limited(ip):
        return JSONResponse(
            {"ok": False, "error": "too many failed attempts — try again later"},
            status_code=429)
    payload, err = await _auth_json_body(request)
    if err is not None:
        return err
    token = payload.get("token")
    if not isinstance(token, str) or not token:
        return JSONResponse({"ok": False,
                             "error": "token must be a non-empty string"},
                            status_code=400)
    identity = auth.session_identity(token)
    if identity is None:
        auth.record_failure(ip)
        # the failure that crosses the limit answers 429 itself (the
        # acceptance criterion: the 11th failed attempt in a minute is the
        # 429); later attempts — even with a correct credential — hit the
        # entry check above until the block expires
        blocked = auth.rate_limited(ip)
        _log.info("audit: login failed from %s%s", ip,
                  " (blocked)" if blocked else "")
        if blocked:
            return JSONResponse(
                {"ok": False,
                 "error": "too many failed attempts — try again later"},
                status_code=429)
        return JSONResponse({"ok": False, "error": "invalid token"},
                            status_code=401)
    auth.clear_failures(ip)
    if identity["kind"] == "device":
        auth.touch_last_used(identity["id"])
    _log.info("audit: login ok name=%s from %s",
              _audit_safe(identity["name"]), ip)
    resp = JSONResponse({"ok": True, "name": identity["name"]})
    _session_cookie(resp, token)
    return resp


@api.post("/api/auth/pair")
async def api_auth_pair(request: Request):
    """Exchange a one-time QR pair code (TTL 60 s) for the same session
    cookie a login would set. >10 failures per minute per IP -> 429."""
    if not auth.enabled():
        return _auth_disabled()
    ip = _client_host(request)
    if auth.rate_limited(ip):
        return JSONResponse(
            {"ok": False, "error": "too many failed attempts — try again later"},
            status_code=429)
    payload, err = await _auth_json_body(request)
    if err is not None:
        return err
    code = payload.get("code")
    if not isinstance(code, str) or not code:
        return JSONResponse({"ok": False,
                             "error": "code must be a non-empty string"},
                            status_code=400)
    entry = auth.consume_pair_code(code)
    account = (auth.get_account(entry["account_id"])
               if entry is not None else None)
    if account is None:
        # unknown, expired, or revoked between issue and exchange; like the
        # login endpoint, the failure that crosses the limit answers 429
        # itself and later attempts hit the entry check until the block
        # expires
        auth.record_failure(ip)
        blocked = auth.rate_limited(ip)
        _log.info("audit: pair failed from %s%s", ip,
                  " (blocked)" if blocked else "")
        if blocked:
            return JSONResponse(
                {"ok": False,
                 "error": "too many failed attempts — try again later"},
                status_code=429)
        return JSONResponse({"ok": False,
                             "error": "invalid or expired pair code"},
                            status_code=401)
    auth.clear_failures(ip)
    auth.touch_last_used(account["id"])
    _log.info("audit: pair login name=%s from %s",
              _audit_safe(account["name"]), ip)
    resp = JSONResponse({"ok": True, "name": account["name"]})
    _session_cookie(resp, entry["secret"])
    return resp


@api.post("/api/auth/provision")
async def api_auth_provision(request: Request):
    """Exchange a one-time kiosk provision code (TTL 10 min) for the device
    account's secret: the kiosk app scans an access-card QR (base URL + code,
    never the secret) and configures itself without manual typing. The code
    rides the create answer and every reveal answer (the entry carries the
    secret meanwhile); the exchange answers that same secret the creation
    answer carried. >10 failures per minute per IP -> 429, like login/pair."""
    if not auth.enabled():
        return _auth_disabled()
    ip = _client_host(request)
    if auth.rate_limited(ip):
        return JSONResponse(
            {"ok": False, "error": "too many failed attempts — try again later"},
            status_code=429)
    payload, err = await _auth_json_body(request)
    if err is not None:
        return err
    code = payload.get("code")
    if not isinstance(code, str) or not code:
        return JSONResponse({"ok": False,
                             "error": "code must be a non-empty string"},
                            status_code=400)
    entry = auth.consume_provision_code(code)
    account = (auth.get_account(entry["account_id"])
               if entry is not None else None)
    if account is None:
        # unknown, expired, consumed (one-time) or revoked between issue and
        # exchange; the failure counts against the per-IP limit like the pair
        # endpoint's, and the one that crosses it answers 429 itself
        auth.record_failure(ip)
        blocked = auth.rate_limited(ip)
        _log.info("audit: provision failed from %s%s", ip,
                  " (blocked)" if blocked else "")
        if blocked:
            return JSONResponse(
                {"ok": False,
                 "error": "too many failed attempts — try again later"},
                status_code=429)
        return JSONResponse({"ok": False,
                             "error": "invalid or expired provision code"},
                            status_code=404)
    auth.clear_failures(ip)
    _log.info("audit: provision name=%s from %s",
              _audit_safe(account["name"]), ip)
    # the relay token rides the provisioning answer (plan D7): the field is
    # ALWAYS present — null means the relay is off and the kiosk erases its
    # stored copy; the secret itself never rides a QR
    return {"secret": entry["secret"], "name": account["name"],
            "relay_token": config.RELAY_KIOSK_TOKEN or None}


@api.post("/api/auth/logout")
async def api_auth_logout(request: Request):
    """Kill the session cookie. Protected like every other mutation: without
    a session there is nothing to log out of."""
    if not auth.enabled():
        return _auth_disabled()
    identity = _request_session(request)
    _log.info("audit: logout name=%s from %s",
              _audit_safe(identity["name"]) if identity else "?",
              _client_host(request))
    resp = JSONResponse({"ok": True})
    _clear_session_cookie(resp)
    return resp


@api.get("/api/auth/status")
def api_auth_status(request: Request):
    """The UI reads this to decide whether to show the login modal:
    {enabled, authed, name}."""
    enabled = auth.enabled()
    authed = False
    name = None
    if enabled:
        identity = _request_session(request)
        if identity is not None:
            authed = True
            name = identity["name"]
    return {"enabled": enabled, "authed": authed, "name": name}


@api.get("/api/auth/tokens")
def api_auth_tokens():
    """The device list (id, name, created, last used) — never secrets.
    Session-protected (the middleware guards the whole prefix)."""
    if not auth.enabled():
        return _auth_disabled()
    return {"tokens": auth.list_accounts()}


@api.post("/api/auth/tokens")
async def api_auth_token_create(request: Request):
    """Create a device account: the secret is returned ONCE in the answer,
    together with the pair_url (QR target, one-time code, TTL 60 s) and the
    provision_code (kiosk provisioning, one-time code, TTL 10 min). The store
    keeps the secret as a sha256 hash AND an AES-256-GCM-encrypted copy — the
    reveal endpoint below recovers the same value later."""
    if not auth.enabled():
        return _auth_disabled()
    payload, err = await _auth_json_body(request)
    if err is not None:
        return err
    name = payload.get("name")
    if not isinstance(name, str) or not name.strip() \
            or len(name.strip()) > _AUTH_MAX_NAME_LEN:
        return JSONResponse(
            {"ok": False,
             "error": f"name must be a non-empty string "
                      f"(<= {_AUTH_MAX_NAME_LEN} characters)"},
            status_code=400)
    if _audit_safe(name) != name:
        # control characters, line separators and bidi controls would let a
        # device name forge audit lines; reject at the source
        return JSONResponse(
            {"ok": False,
             "error": "name must be a single-line printable string "
                      "(no control characters)"},
            status_code=400)
    name = name.strip()
    account, secret = auth.create_account(name)
    code = auth.issue_pair_code(account["id"], secret)
    pair_url = f"{request.base_url}#pair={code}"
    provision_code = auth.issue_provision_code(account["id"], secret)
    identity = _request_session(request)
    _log.info("audit: token create name=%s id=%s from %s",
              _audit_safe(name), account["id"], _client_host(request))
    return {"ok": True, "token": account, "secret": secret,
            "pair_url": pair_url,
            "provision_code": provision_code,
            "created_by": identity["name"] if identity else "?"}


def _recover_account_secret(token_id: str, action: str):
    """The shared secret-recovery path of the reveal and pair-url endpoints:
    ``((account, secret), None)`` when the encrypted copy verifies, or
    ``(None, response)`` carrying the answer the endpoint must return —
    404 unknown/revoked, 409 legacy account (hash only, the secret is gone
    for good), 500 broken store (the message stays generic and log-safe by
    construction, server/auth.py; never a wrong secret). The GCM
    verification itself lives once, in auth.account_secret."""
    account = auth.get_account(token_id)
    if account is None:
        # revoked or never existed: like the other token endpoints
        return None, JSONResponse({"ok": False, "error": "token not found"},
                                  status_code=404)
    try:
        secret = auth.account_secret(account)
    except auth.LegacySecretError:
        # created before encrypted storage: only the hash exists, login keeps
        # working through it, the secret itself is gone for good
        return None, JSONResponse(
            {"ok": False,
             "error": "secret is not recoverable for this account "
                      "(created before encrypted secret storage)"},
            status_code=409)
    except auth.SecretDecryptError as exc:
        _log.warning("token %s failed id=%s: %s", action,
                     _audit_safe(token_id), exc)
        return None, JSONResponse({"ok": False,
                                   "error": "secret could not be decrypted"},
                                  status_code=500)
    return (account, secret), None


@api.post("/api/auth/tokens/{token_id}/reveal")
async def api_auth_token_reveal(token_id: str, request: Request):
    """Recover the secret of an EXISTING device (user decision 2026-12-26:
    encrypted storage instead of rotation) and mint a FRESH one-time
    provision code (TTL 10 min) so the dialog QR is scannable immediately.
    Requires a session — the middleware protects this mutation by default and
    the exempt list stays unchanged. A legacy account (hash only, no
    secret_enc) answers 409: its secret cannot be recovered; a lost/corrupt
    key or a tampered store answers 500 with a clean error — never a wrong
    secret. The secret and the fresh code never reach the log."""
    if not auth.enabled():
        return _auth_disabled()
    recovered, err = _recover_account_secret(token_id, "reveal")
    if err is not None:
        return err
    account, secret = recovered
    provision_code = auth.issue_provision_code(account["id"], secret)
    _log.info("audit: token reveal name=%s id=%s from %s",
              _audit_safe(account["name"]), _audit_safe(token_id),
              _client_host(request))
    return {"secret": secret, "name": account["name"],
            "provision_code": provision_code}


@api.post("/api/auth/tokens/{token_id}/pair-url")
async def api_auth_token_pair_url(token_id: str, request: Request):
    """Mint a FRESH browser pair URL for an EXISTING device (user request
    2026-12-26: the «Доступ» reveal dialog grows a «URL для браузера» row —
    the quoted labels are verbatim Russian UI strings, kept by design).
    The URL carries a one-time pair code (TTL 60 s): a browser that opens it
    signs in as this device through the same pair flow the creation answer's
    pair_url feeds. Same recovery contract as reveal — 404 unknown/revoked,
    409 legacy account, 500 broken store — via the shared helper, never a
    duplicate GCM path. The route is a mutation, so RequireAuth protects it
    by default and the exempt list stays unchanged. The code is never logged
    and never persisted."""
    if not auth.enabled():
        return _auth_disabled()
    recovered, err = _recover_account_secret(token_id, "pair-url")
    if err is not None:
        return err
    account, secret = recovered
    code = auth.issue_pair_code(account["id"], secret)
    _log.info("audit: token pair-url name=%s id=%s from %s",
              _audit_safe(account["name"]), _audit_safe(token_id),
              _client_host(request))
    return {"ok": True, "pair_url": f"{request.base_url}#pair={code}"}


@api.delete("/api/auth/tokens/{token_id}")
async def api_auth_token_delete(token_id: str, request: Request):
    """Revoke one device: its cookie stops verifying immediately. Revoking
    the account of the session doing the revoke is refused (409) — a session
    must not lock itself out."""
    if not auth.enabled():
        return _auth_disabled()
    identity = _request_session(request)
    if identity is not None and identity["kind"] == "device" \
            and identity["id"] == token_id:
        return JSONResponse(
            {"ok": False,
             "error": "cannot revoke the session you are using"},
            status_code=409)
    if not auth.revoke_account(token_id):
        return JSONResponse({"ok": False, "error": "token not found"},
                            status_code=404)
    _log.info("audit: token revoke id=%s from %s", _audit_safe(token_id),
              _client_host(request))
    return {"ok": True}


# ------------------------------------------------------------------- TLS CA
@api.get("/api/tls/ca")
def api_tls_ca():
    """The public CA certificate (not a secret) for device trust install —
    the login modal links here. 404 while TLS is not configured (or the CA
    file is missing): the endpoint exists only where https is set up."""
    if not config.TLS_ENABLED:
        return JSONResponse({"ok": False, "error": "TLS is not configured"},
                            status_code=404)
    # the CA sits next to the leaf certificate (deploy.sh generates both in
    # <rig-dir>/data/tls/); derive the path instead of another variable
    ca_path = Path(config.TLS_CERT).parent / "ca.pem"
    try:
        pem = ca_path.read_bytes()
    except OSError:
        return JSONResponse({"ok": False, "error": "CA certificate not found"},
                            status_code=404)
    return Response(content=pem, media_type="application/x-pem-file",
                    headers={"Content-Disposition":
                             'attachment; filename="rigweb_ca.pem"'})


# ---------------------------------------------------------------- relay status
@api.get("/api/relay/status")
def api_relay_status():
    """The tunnel state for the UI (plan 2026-12-27 §6.3): a LAN-open read
    like the other GETs. Never carries a token — url is host:port only;
    the kiosk token travels solely through the provisioning answer."""
    return relay.status_payload()


# ---------------------------------------------------------------- terminal
# A terminal is a SESSION on the server, not a websocket: the REST endpoints
# below are the registry (list/create/kill/restart), the websocket attaches a
# window to one session (?sid=N) or creates one when sid is omitted. Closing
# or switching a window never ends a session; only its shell exiting, a
# kill/restart call or the process itself does (server/term.py).
_TERM_DISABLED = {"ok": False, "error": "terminal disabled (RIG_WEB_TERM_ENABLED=0)"}


class TermDisabled(Exception):
    """The RIG_WEB_TERM_ENABLED=0 switch. The handler below turns it into a
    403: HTTPException would answer {"detail": ...}, and the UI reads
    {"ok": false, "error": ...}."""


@api.exception_handler(TermDisabled)
async def _term_disabled_handler(request: Request, exc: TermDisabled):
    return JSONResponse(_TERM_DISABLED, status_code=403)


def _require_term_enabled() -> None:
    """Dependency of the terminal REST routes: 403 until the switch is "1".
    The WebSocket route checks the switch itself — it closes with code 1008
    instead of an HTTP answer, so a dependency does not fit there."""
    if config.TERM_ENABLED != "1":
        raise TermDisabled()


@api.get("/api/term/sessions", dependencies=[Depends(_require_term_enabled)])
async def api_term_list():
    return {"sessions": term.list_sessions()}


@api.post("/api/term/sessions", dependencies=[Depends(_require_term_enabled)])
async def api_term_create(request: Request = None):
    try:
        # pty.fork + shell resolution + session threads — blocking work, as
        # in kill/restart: do not hold the event loop
        sid = await run_in_threadpool(
            term.create_session, asyncio.get_running_loop())
    except term.TermLimitError as exc:
        return JSONResponse({"ok": False, "error": str(exc)}, status_code=429)
    except term.TermError as exc:
        return JSONResponse({"ok": False, "error": f"failed to start shell: {exc}"},
                            status_code=500)
    # creating a shell session is the terminal's most sensitive operation:
    # without a journal line, who opened a session and when stays invisible
    _log.info("audit: term create sid=%s from %s: ok", sid, _client_host(request))
    return {"ok": True, "id": sid}


@api.post("/api/term/sessions/{sid}/kill",
          dependencies=[Depends(_require_term_enabled)])
async def api_term_kill(sid: int, request: Request = None):
    # close() sweeps /proc over all of the session's jobs — do not block the
    # event loop with it (other windows' SSE/terminals)
    killed = await run_in_threadpool(term.kill_session, sid)
    if not killed:
        return JSONResponse({"ok": False, "error": f"session {sid} not found"},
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
        # check/remove/reserve atomicity lives in term.restart_session; the
        # whole call goes to the threadpool together with the /proc sweep.
        new_sid = await run_in_threadpool(
            term.restart_session, sid, asyncio.get_running_loop())
    except term.TermNotFound:
        return JSONResponse({"ok": False, "error": f"session {sid} not found"},
                            status_code=404)
    except term.TermLimitError as exc:
        return JSONResponse({"ok": False, "error": str(exc)}, status_code=429)
    except term.TermError as exc:
        return JSONResponse({"ok": False, "error": f"failed to start shell: {exc}"},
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
                {"type": "error", "error": f"invalid sid: {raw_sid!r}"}))
            await ws.close()
            return
    _log.info("term ws open from %s (sid=%s)", ws.client.host if ws.client else "?", sid)
    await term.run_session(ws, sid)


# ---------------------------------------------------------- model settings
# GET/PUT /api/models/{id}/settings: the form's read and write live in
# server/model_settings.py; these are the thin handlers (see the note on
# power above — why without include_router). The functions answer dicts: an
# error carries its HTTP code under "code" (strata_ctl convention), and
# _action_response wraps them.
@api.get("/api/models/{model_id}/settings")
def api_model_settings(model_id: str):
    return _action_response(model_settings.read_settings(model_id), 200)


@api.put("/api/models/{model_id}/settings")
def api_model_settings_write(model_id: str, req: ModelSettingsBody):
    return _action_response(model_settings.write_settings(model_id, req), 200)


# ------------------------------------------------------------------- SSE
@api.get("/api/events")
async def api_events(request: Request):
    # B17/N17: the cap must be answered BEFORE the stream starts — once a
    # StreamingResponse is on the wire its status is fixed, so a full hub
    # refuses here with the llm-hub shape (503 sse_clients_max).
    # subscribe() re-checks under the hub lock for the race between this
    # check and the generator's first iteration.
    if hub.subscriber_count() >= events.SSE_CLIENTS_MAX:
        return JSONResponse(
            {"error": "sse_clients_max",
             "message": "too many concurrent SSE clients"},
            status_code=503)

    async def gen():
        # subscribe INSIDE the generator, so subscribe/unsubscribe are
        # symmetric: a client that vanishes before the first iteration never
        # runs the finally (aclose of an unstarted generator does not
        # execute it) and its queue would stay in the hub forever
        try:
            q = hub.subscribe()
        except SseClientsMaxError:
            # lost the last slot to a concurrent subscriber after the
            # pre-check above: end the stream instead of exceeding the cap
            return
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

    index.html binds the hashed asset bundle together; without revalidation a
    stale or truncated file sticks for good under the unchanged hash name.
    Revalidating a handful of small files per navigation is nothing on a LAN
    app; a conditional GET that comes back 304 costs one round trip.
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


# The ASGI middleware stack (LocalNetOnly / RequireAuth / SameOriginWrites /
# SecurityHeaders and their helpers) lives in server/middleware.py; app.py
# re-exports the names (see the import block) so existing imports keep
# working.

# ASGI entry point: network -> authorization -> same-origin -> security
# headers -> FastAPI. This name (not ``api``) is what uvicorn.run and the
# tests use.
app = SecurityHeaders(SameOriginWrites(
    RequireAuth(LocalNetOnly(api, _allowed_nets()))))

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


def _uvicorn_tls_kwargs() -> dict:
    """ssl_certfile/ssl_keyfile for uvicorn.run when TLS is configured.

    uvicorn 0.55.0 (pinned in requirements.txt) supports native TLS — no new
    dependency. Split out of __main__ so a test can verify the argument
    assembly without a real TLS socket."""
    if not config.TLS_ENABLED:
        return {}
    return {"ssl_certfile": config.TLS_CERT, "ssl_keyfile": config.TLS_KEY}


if __name__ == "__main__":
    import uvicorn

    # timeout_graceful_shutdown: open SSE streams never finish on their own —
    # without this a SIGTERM'd instance lingers forever holding a stale hub
    uvicorn.run(app, host=config.HOST, port=config.PORT, log_level="info",
                timeout_graceful_shutdown=3, proxy_headers=False,
                log_config=_LOG_CONFIG, **_uvicorn_tls_kwargs())
