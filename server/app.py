"""FastAPI entrypoint: API routes per TASK.md contract + static web/dist.

Run:  RIG_WEB_FAKE=1 RIG_WEB_PORT=18090 python server/app.py
"""
import asyncio
import ipaddress
import json
import subprocess
import time
from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import FastAPI, Query, Request, WebSocket
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import JSONResponse, PlainTextResponse, StreamingResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

import collectors
import config
import engine_stream
import strata as models_ctl
import term
from collectors import usage
from events import hub, history_points

SSE_HEADERS = {
    "Cache-Control": "no-cache",
    "Connection": "keep-alive",
    "X-Accel-Buffering": "no",
}


@asynccontextmanager
async def lifespan(app: FastAPI):
    hub.start(asyncio.get_running_loop())
    usage.start_worker()   # request journal + energy integration
    yield


app = FastAPI(title="rig-web", lifespan=lifespan)


# ---------------------------------------------------------------- api state
def _degraded_state() -> dict:
    """Contract-shaped empty snapshot for the cold-hub + failing-collectors
    fallback: the frontend reads state.strata.engine.up and the chart blocks
    unconditionally, so a bare {} was a degradation-contract break exactly
    when the box was hardest to reach."""
    return {
        "ts": time.time(),
        "cpu": {"load1": 0.0, "load5": 0.0, "load15": 0.0, "cores_pct": [],
                "temp_c": None},
        "gpus": [],
        "mem": {"total_gib": 0.0, "used_gib": 0.0, "avail_gib": 0.0,
                "swap_used_gib": 0.0, "hugepages_mib": 0.0},
        "disk": {"read_mib_s": 0.0, "write_mib_s": 0.0, "io_pct": 0.0,
                 "top": []},
        "net": {"rx_mib_s": 0.0, "tx_mib_s": 0.0},
        "strata": {
            "engine": {"up": False, "model_id": "", "state": "down",
                       "context": 0, "parallel": 0},
            "monitor": None,
        },
    }


@app.get("/api/state")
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
    return JSONResponse(snap)


# ------------------------------------------------------------------ history
@app.get("/api/history")
def api_history():
    """Chart history kept server-side: a fresh page opens with filled charts."""
    return {"points": history_points()}


# ---------------------------------------------------------------- statistics
@app.get("/api/stats")
def api_stats(window: str = "week",
              from_ts: float | None = Query(None, alias="from"),
              to_ts: float | None = Query(None, alias="to")):
    """Usage & cost journal (collectors/usage.py): totals, time buckets and
    a per-model breakdown. window: day|week|month|all|custom; for custom the
    range comes from `from`/`to` (epoch seconds), the bucket follows the
    span (hours up to 2 days, days beyond)."""
    try:
        return JSONResponse(usage.get_stats(window, from_ts, to_ts))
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


@app.get("/api/stats/prices")
def api_stats_prices():
    return JSONResponse(usage.get_prices())


@app.put("/api/stats/prices")
def api_stats_prices_put(req: PricesPatch):
    try:
        return JSONResponse(usage.set_prices(req.model_dump(exclude_none=True)))
    except Exception as exc:
        return JSONResponse({"error": f"не удалось сохранить цены: {exc}"}, status_code=400)


class ResetRequest(BaseModel):
    model: str | None = None


@app.post("/api/stats/reset")
def api_stats_reset(req: ResetRequest | None = None):
    """Wipe the journal; the price settings stay. With {"model": "..."} only
    that model's requests are deleted (energy is whole-rig and stays)."""
    try:
        return JSONResponse(usage.reset(req.model if req else None))
    except Exception as exc:
        return JSONResponse({"error": f"сброс не удался: {exc}"}, status_code=500)


# ------------------------------------------------------------------ models
@app.get("/api/models")
def api_models():
    try:
        return JSONResponse(models_ctl.list_models())
    except Exception:
        return JSONResponse({"current": "", "items": []})


def _action_response(result: dict, default_code: int):
    code = result.pop("code", default_code)
    return JSONResponse(result, status_code=code)


@app.post("/api/models/{model_id}/start")
def api_model_start(model_id: str):
    return _action_response(models_ctl.start_model(model_id), 202)


@app.post("/api/models/{model_id}/stop")
def api_model_stop(model_id: str):
    return _action_response(models_ctl.stop_model(model_id), 200)


# -------------------------------------------------------------- engine log
_LOG_MAX_BYTES = 262_144  # per poll: cap the delta so the UI never chokes


# ------------------------------------------------- engine output stream (WS)
def _resolve_engine_log(item: dict) -> Path | None:
    """Where the live terminal output of this model goes: the UI-created file
    or the terminal-dir tee of a by-hand launch; newest mtime wins. When
    neither exists yet, prefer the UI path if the model is running now (the
    file appears with the first output line)."""
    candidates = [config.LOG_DIR / f"rig-web-{item['id']}.log"]
    if item.get("config"):
        stem = Path(item["config"]).stem  # strata-<name>.json -> strata-<name>.log
        candidates.append(config.STRATA_DIR / f"{stem}.log")
    existing = [p for p in candidates if p.is_file()]
    if existing:
        return max(existing, key=lambda p: p.stat().st_mtime)
    return candidates[0] if item.get("running") else None


@app.get("/api/models/{model_id}/log")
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
@app.websocket("/ws/log")
async def ws_engine_log(ws: WebSocket):
    """Terminal output of one model, streamed live from its output file.

    Query: ?model=<id>. Protocol: first a text frame {"type":"meta","model",
    "path"} (path=null when the file does not exist yet — the client may
    reconnect later), then binary frames with raw output bytes for xterm.
    """
    model_id = (ws.query_params.get("model") or "").strip()
    await ws.accept()
    # find_model on a cold cache scans the starter dir and polls the engine
    # (timeout 1 s) — in the event loop that froze every other client
    item = await run_in_threadpool(models_ctl.find_model, model_id)
    if item is None:
        await ws.send_text(json.dumps({"type": "meta", "model": model_id, "path": None,
                                       "error": "model not found"}))
        await ws.close()
        return
    path = _resolve_engine_log(item)
    loop = asyncio.get_running_loop()
    queue: asyncio.Queue = asyncio.Queue(maxsize=2048)

    def offer(data: bytes) -> None:
        # a slow client loses the oldest chunks; on reconnect it gets a fresh
        # backlog anyway — the viewer must never block the tailer thread
        if queue.full():
            try:
                queue.get_nowait()
            except asyncio.QueueEmpty:
                pass
        queue.put_nowait(data)

    def on_chunk(data: bytes) -> None:
        loop.call_soon_threadsafe(offer, data)

    # meta BEFORE subscribing: even if attach raises, the client receives a
    # frame and its reconnect loop (not a silent stuck socket) handles it
    await ws.send_text(json.dumps({"type": "meta", "model": model_id,
                                   "path": str(path) if path else None}))
    try:
        backlog, detach = engine_stream.stream.attach(model_id, path, on_chunk)
    except Exception:
        await ws.close()
        return
    try:
        if backlog:
            await ws.send_bytes(backlog)
        while True:
            data = await queue.get()
            await ws.send_bytes(data)
    except Exception:
        pass
    finally:
        detach()
        try:
            await ws.close()
        except Exception:
            pass


# ------------------------------------------------------------------- power
POWER_CMDS = {
    "reboot": ["sudo", "-n", "/sbin/reboot"],
    "shutdown": ["sudo", "-n", "/sbin/shutdown", "-h", "now"],
}


class PowerRequest(BaseModel):
    action: str


@app.post("/api/power")
def api_power(req: PowerRequest):
    cmd = POWER_CMDS.get(req.action)
    if cmd is None:
        return JSONResponse({"ok": False, "error": f"neizvestno deystvie: {req.action}"}, status_code=400)
    if config.fake_flag():
        return JSONResponse({"ok": True, "fake": True, "action": req.action})
    # preflight: passwordless sudo must not prompt (the rig has NOPASSWD: ALL);
    # a timeout too — a hung sudo (NSS/LDAP stall) used to pin this thread
    try:
        pre = subprocess.run(["sudo", "-n", "true"], capture_output=True,
                             text=True, timeout=5)
    except subprocess.TimeoutExpired:
        return JSONResponse({"ok": False, "error": "sudo preflight timed out"},
                            status_code=502)
    if pre.returncode != 0:
        err = (pre.stderr or "").strip().replace("\n", " ")[:200]
        return JSONResponse({"ok": False, "error": f"sudo bez parolya nedostupen: {err}"}, status_code=502)
    # detached with a 1 s delay: the HTTP response must reach the client
    # before the network interface goes away
    subprocess.Popen(
        ["/bin/sh", "-c", f"sleep 1; {' '.join(cmd)}"],
        start_new_session=True,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    return JSONResponse({"ok": True, "action": req.action, "delay_s": 1})


# ---------------------------------------------------------------- terminal
@app.websocket("/ws/term")
async def ws_term(ws: WebSocket):
    await term.run_session(ws)


# ------------------------------------------------------------------- SSE
@app.get("/api/events")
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
    app.mount("/", NoCacheStaticFiles(directory=str(config.WEB_DIST), html=True),
              name="web")
else:
    @app.get("/")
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
                addr = ipaddress.ip_address(client[0])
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


app = LocalNetOnly(app, _allowed_nets())


if __name__ == "__main__":
    import uvicorn

    # timeout_graceful_shutdown: open SSE streams never finish on their own —
    # without this a SIGTERM'd instance lingers forever holding a stale hub
    uvicorn.run(app, host=config.HOST, port=config.PORT, log_level="info",
                timeout_graceful_shutdown=3)
