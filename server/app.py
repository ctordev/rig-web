"""FastAPI entrypoint: API routes per TASK.md contract + static web/dist.

Run:  RIG_WEB_FAKE=1 RIG_WEB_PORT=18090 python server/app.py
"""
import asyncio
import json
import time
from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, PlainTextResponse, StreamingResponse
from fastapi.staticfiles import StaticFiles

import collectors
import config
import strata as models_ctl
from events import hub, history_points

SSE_HEADERS = {
    "Cache-Control": "no-cache",
    "Connection": "keep-alive",
    "X-Accel-Buffering": "no",
}


@asynccontextmanager
async def lifespan(app: FastAPI):
    hub.start(asyncio.get_running_loop())
    yield


app = FastAPI(title="rig-web", lifespan=lifespan)


# ---------------------------------------------------------------- api state
@app.get("/api/state")
def api_state():
    try:
        snap = collectors.collect_snapshot()
    except Exception as exc:  # degrade, never 500
        snap = {}
    return JSONResponse({"ts": time.time(), **snap})


# ------------------------------------------------------------------ history
@app.get("/api/history")
def api_history():
    """Chart history kept server-side: a fresh page opens with filled charts."""
    return {"points": history_points()}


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


# ------------------------------------------------------------------- SSE
@app.get("/api/events")
async def api_events(request: Request):
    q = hub.subscribe()

    async def gen():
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
if config.WEB_DIST.is_dir():
    app.mount("/", StaticFiles(directory=str(config.WEB_DIST), html=True),
              name="web")
else:
    @app.get("/")
    def index():
        return PlainTextResponse("frontend not built")


if __name__ == "__main__":
    import uvicorn

    # timeout_graceful_shutdown: open SSE streams never finish on their own —
    # without this a SIGTERM'd instance lingers forever holding a stale hub
    uvicorn.run(app, host=config.HOST, port=config.PORT, log_level="info",
                timeout_graceful_shutdown=3)
