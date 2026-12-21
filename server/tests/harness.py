"""Reusable fake-engine, fake-Strata, app-process and ASGI helpers.

Nothing here touches the production engine (8080), the live UI (8090), the
repository journal or ``~/Strata``.  Model starters only append marker files.
"""
from __future__ import annotations

import asyncio
import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from _bootstrap import SERVER_DIR, free_port, write_marker_stop


def wait_for(predicate, timeout: float = 5.0, interval: float = 0.02):
    """Poll ``predicate`` until truthy; return its last value."""
    deadline = time.monotonic() + timeout
    last = None
    while time.monotonic() < deadline:
        last = predicate()
        if last:
            return last
        time.sleep(interval)
    return last


def http_json(method: str, url: str, body=None, headers=None, timeout: float = 5.0):
    """Small urllib JSON client; HTTP errors become ``(status, body)``."""
    data = None if body is None else json.dumps(body).encode()
    hdrs = {"Accept": "application/json"}
    if data is not None:
        hdrs["Content-Type"] = "application/json"
    if headers:
        hdrs.update(headers)
    req = urllib.request.Request(url, data=data, method=method, headers=hdrs)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read()
            status = resp.status
    except urllib.error.HTTPError as exc:
        raw = exc.read()
        status = exc.code
    try:
        parsed = json.loads(raw.decode("utf-8")) if raw else None
    except (UnicodeDecodeError, ValueError):
        parsed = raw.decode("utf-8", "replace")
    return status, parsed


# ---------------------------------------------------------------- fake engine
class _EngineState:
    def __init__(self, mode: str):
        self.mode = mode
        self.lock = threading.Lock()
        self.routes: dict[str, dict] = {}
        self.requests: list[str] = []


class _EngineHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *_args):
        pass

    def do_GET(self):  # noqa: N802 - stdlib handler API
        state: _EngineState = self.server.state  # type: ignore[attr-defined]
        path = self.path.split("?", 1)[0]
        with state.lock:
            state.requests.append(self.path)
            route = dict(state.routes.get(path) or {})
            default_mode = state.mode
        mode = route.get("mode", default_mode)
        if route.get("delay"):
            time.sleep(float(route["delay"]))
        if mode == "silent":
            # Accept the connection, then leave the caller waiting past its
            # timeout; closing without a response reads as timeout/reset.
            time.sleep(float(route.get("silent_seconds", 2.0)))
            self.close_connection = True
            return
        if mode == "garbage":
            body = b'{"data": [this-is-not-json'
            status = int(route.get("status", 200))
            ctype = "application/json"
        elif mode in ("5xx", "http_5xx", "error"):
            body = b'{"error":"fake engine failure"}'
            status = int(route.get("status", 503))
            ctype = "application/json"
        else:
            payload = route.get("payload", {})
            if isinstance(payload, (dict, list)):
                body = json.dumps(payload).encode()
                ctype = "application/json"
            elif isinstance(payload, str):
                body = payload.encode()
                ctype = route.get("content_type", "text/plain")
            else:
                body = bytes(payload)
                ctype = route.get("content_type", "application/octet-stream")
            status = int(route.get("status", 200))
        try:
            self.send_response(status)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            pass


class FakeEngine:
    """Configurable loopback engine on an ephemeral port.

    Modes: ``ok``, ``silent`` (accepted but no answer), ``garbage`` (HTTP 200
    with broken JSON), ``5xx``.  A mode may be set globally or per endpoint.
    """

    def __init__(self, mode: str = "ok"):
        self.state = _EngineState(mode)
        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), _EngineHandler)
        self.httpd.daemon_threads = True
        self.httpd.block_on_close = False
        self.httpd.state = self.state  # type: ignore[attr-defined]
        self.thread = threading.Thread(target=self.httpd.serve_forever,
                                       name="qa-fake-engine", daemon=True)
        self.set_models()
        self.set_telemetry()
        self.set_metrics()

    @property
    def port(self) -> int:
        return int(self.httpd.server_address[1])

    @property
    def base(self) -> str:
        return f"http://127.0.0.1:{self.port}"

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *_exc):
        self.close()

    def close(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        if self.thread.is_alive():
            self.thread.join(timeout=2)

    def set_mode(self, mode: str, path: str | None = None):
        with self.state.lock:
            if path is None:
                self.state.mode = mode
            else:
                self.state.routes.setdefault(path, {})["mode"] = mode

    def set_route(self, path: str, *, payload=None, mode: str | None = None,
                  status: int | None = None, delay: float | None = None,
                  content_type: str | None = None):
        with self.state.lock:
            route = self.state.routes.setdefault(path, {})
            if payload is not None:
                route["payload"] = payload
            if mode is not None:
                route["mode"] = mode
            if status is not None:
                route["status"] = status
            if delay is not None:
                route["delay"] = delay
            if content_type is not None:
                route["content_type"] = content_type

    def set_models(self, models=None, *, mode: str | None = None):
        if models is None:
            models = [{
                "id": "fake-engine-model",
                "status": {"value": "loaded"},
                "max_context_length": 8192,
                "n_parallel": 2,
            }]
        payload = models if isinstance(models, dict) else {"data": models}
        self.set_route("/v1/models", payload=payload, mode=mode)

    def set_telemetry(self, payload=None, *, mode: str | None = None):
        if payload is None:
            payload = {
                "schema_version": 1,
                "instance": {"state": "running"},
                "model": {"id": "fake-engine-model", "context": 8192,
                          "parallel": 2},
                "work": {"slots": [], "requests": [], "queued": 0,
                         "waiting": 0},
            }
        self.set_route("/v1/telemetry", payload=payload, mode=mode)

    def set_metrics(self, payload=None, *, mode: str | None = None):
        if payload is None:
            payload = {"time": time.time(), "requests": [], "live": {
                "state": "idle", "phase": "idle", "queued": 0, "running": 0,
                "prompt_read": 0, "prompt_total": 0, "generated": 0,
                "max_tokens": 0, "tok_s": 0.0,
            }}
        self.set_route("/metrics", payload=payload, mode=mode)

    def requests(self, path: str | None = None) -> list[str]:
        with self.state.lock:
            items = list(self.state.requests)
        return [r for r in items if path is None or r.split("?", 1)[0] == path]


# --------------------------------------------------------------- fake Strata
class TempStrata:
    """Temporary starter directory; scripts write markers, never an engine."""

    def __init__(self, root: str | Path | None = None):
        self._tmp = None if root is not None else tempfile.TemporaryDirectory(
            prefix="rig-web-qa-strata-")
        self.root = Path(root) if root is not None else Path(self._tmp.name)  # type: ignore[union-attr]
        self.root.mkdir(parents=True, exist_ok=True)
        self.markers = self.root / "markers"
        self.markers.mkdir(exist_ok=True)
        self._write_stop()

    def close(self):
        if self._tmp is not None:
            self._tmp.cleanup()

    def __enter__(self):
        return self

    def __exit__(self, *_exc):
        self.close()

    def _write_stop(self):
        # the marker script text lives in _bootstrap (single source)
        write_marker_stop(self.root)

    def add_model(self, model_id: str = "alpha", *,
                  starter: str | None = None,
                  config_name: str | None = None,
                  args=None, parallel: int = 2, context: int = 4096,
                  gpu=(0,), extra: dict | None = None) -> dict:
        stem = model_id.replace("/", "_")
        starter = starter or f"run-{stem}.sh"
        config_name = config_name or f"strata-{stem}.json"
        if args is None:
            args = ["--max-context", str(context), "--parallel", str(parallel)]
        cfg = {
            "model_name": model_id,
            "parallel": parallel,
            "gpu": list(gpu),
            "gpu_roles": {str(i): ("main" if n == len(gpu) - 1 else "helper")
                          for n, i in enumerate(gpu)},
            "gpu_order": "as_given",
            "args": args,
        }
        if extra:
            cfg.update(extra)
        (self.root / config_name).write_text(
            json.dumps(cfg, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        script = self.root / starter
        script.write_text(
            "#!/usr/bin/env bash\n"
            "set -eu\n"
            "# --config \"$here/" + config_name + "\" (parsed by rig-web; "
            "the fake starter never starts an engine)\n"
            "here=\"$(cd \"$(dirname \"$0\")\" && pwd)\"\n"
            "mkdir -p \"$here/markers\"\n"
            f"printf '%s\\n' \"start:{model_id}:$*\" >> \"$here/markers/starts.log\"\n"
            "exit 0\n",
            encoding="utf-8",
        )
        script.chmod(0o755)
        return {"id": model_id, "starter": starter, "config": config_name,
                "script": script, "config_path": self.root / config_name}

    def starts(self) -> list[str]:
        path = self.markers / "starts.log"
        return path.read_text(errors="replace").splitlines() if path.exists() else []

    def stops(self) -> list[str]:
        path = self.markers / "stops.log"
        return path.read_text(errors="replace").splitlines() if path.exists() else []


# -------------------------------------------------------------- app process
class AppProcess:
    """Run ``server/app.py`` in a throwaway environment on a free port.

    stdout/stderr go to a file: an undrained PIPE deadlocks once uvicorn
    logs enough.
    """

    def __init__(self, *, fake: bool = True, strata: TempStrata | None = None,
                 engine_port: int | None = None, extra_env: dict | None = None,
                 startup_timeout: float = 20.0):
        self._tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa-app-")
        self.tmp = Path(self._tmp.name)
        self.data_dir = self.tmp / "data"
        self.log_dir = self.tmp / "logs"
        self.data_dir.mkdir()
        self.log_dir.mkdir()
        self.strata = strata or TempStrata(self.tmp / "strata")
        self.port = free_port()
        self.base = f"http://127.0.0.1:{self.port}"
        self.log_path = self.tmp / "app.stdout.log"
        self._log = self.log_path.open("wb")
        self.proc: subprocess.Popen | None = None
        self.startup_timeout = startup_timeout

        env = {k: v for k, v in os.environ.items()
               if not k.startswith("RIG_WEB_") and k != "RIGWEB_COMFY_PROGRESS"}
        env.update({
            "RIG_WEB_HOST": "127.0.0.1",
            "RIG_WEB_PORT": str(self.port),
            "RIG_WEB_DATA_DIR": str(self.data_dir),
            "RIG_WEB_LOG_DIR": str(self.log_dir),
            "RIG_WEB_STRATA_DIR": str(self.strata.root),
            "RIG_WEB_ENGINE_HOST": "127.0.0.1",
            "RIG_WEB_ENGINE_PORT": str(engine_port if engine_port is not None
                                       else free_port()),
            "RIG_WEB_GPU_BACKEND": "off",
            "RIG_WEB_POWER_ENABLED": "0",
            "RIG_WEB_TICK_SEC": "0.1",
            "RIG_WEB_HISTORY_SEC": "20",
            "RIG_WEB_MODELS_POLL_SEC": "0.2",
            "RIG_WEB_STOP_TIMEOUT_SEC": "3",
            "RIG_WEB_STARTING_TTL_SEC": "10",
            # TempStrata writes this marker stop script; without the explicit
            # variable the app would use its native stop path and could signal
            # real engine processes on a rig (the suite runs there as a gate).
            "RIG_WEB_STOP_SCRIPT": "rig-stop.sh",
            "RIGWEB_COMFY_PROGRESS": str(self.tmp / "comfy-progress.json"),
            "PYTHONDONTWRITEBYTECODE": "1",
            "PYTHONPATH": os.pathsep.join(
                [str(SERVER_DIR), os.environ.get("PYTHONPATH", "")]).rstrip(os.pathsep),
        })
        if fake:
            env["RIG_WEB_FAKE"] = "1"
        else:
            env.pop("RIG_WEB_FAKE", None)
        if extra_env:
            env.update({str(k): str(v) for k, v in extra_env.items()})
        # Safety invariants: a caller must not be able to point the app at the
        # native stop path or at the live ComfyUI mirror. The temp strata
        # always carries the marker rig-stop.sh (TempStrata).
        env["RIG_WEB_STOP_SCRIPT"] = "rig-stop.sh"
        env["RIGWEB_COMFY_PROGRESS"] = str(self.tmp / "comfy-progress.json")
        self.env = env

    def start(self):
        self.proc = subprocess.Popen(
            [sys.executable, str(SERVER_DIR / "app.py")],
            cwd=str(SERVER_DIR), env=self.env,
            stdin=subprocess.DEVNULL, stdout=self._log,
            stderr=subprocess.STDOUT, start_new_session=True,
        )
        try:
            wait_for(self._ready, timeout=self.startup_timeout, interval=0.05)
            if not self._ready_ok:
                raise RuntimeError("app did not become ready\n" + self.read_log())
        except Exception:
            self.close()
            raise
        return self

    _ready_ok = False

    def _ready(self):
        if self.proc is None:
            return False
        if self.proc.poll() is not None:
            raise RuntimeError(
                f"app exited with {self.proc.returncode}\n{self.read_log()}")
        try:
            with urllib.request.urlopen(self.base + "/api/state", timeout=1) as resp:
                if resp.status == 200:
                    self._ready_ok = True
                    return True
        except Exception:
            return False
        return False

    def request(self, method: str, path: str, body=None, headers=None,
                timeout: float = 5.0):
        return http_json(method, self.base + path, body, headers, timeout)

    def get(self, path: str, **kwargs):
        return self.request("GET", path, **kwargs)

    def post(self, path: str, body=None, **kwargs):
        return self.request("POST", path, body, **kwargs)

    def put(self, path: str, body=None, **kwargs):
        return self.request("PUT", path, body, **kwargs)

    def read_log(self) -> str:
        try:
            self._log.flush()
            return self.log_path.read_text(errors="replace")
        except OSError:
            return ""

    def stop(self):
        proc, self.proc = self.proc, None
        if proc is not None and proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=5)
        try:
            self._log.close()
        except OSError:
            pass

    def close(self):
        self.stop()
        self._tmp.cleanup()

    def __enter__(self):
        return self.start()

    def __exit__(self, *_exc):
        self.close()


# -------------------------------------------------------------- ASGI helpers
def http_scope(path: str = "/", method: str = "GET", *,
               peer=("127.0.0.1", 12345), host: str | None = "localhost",
               headers: dict[str, str] | None = None,
               query_string: bytes = b"") -> dict:
    hdrs = {}
    if host is not None:
        hdrs["host"] = host
    if headers:
        hdrs.update(headers)
    raw_headers = [(k.lower().encode("latin-1"), str(v).encode("latin-1"))
                   for k, v in hdrs.items()]
    return {
        # spec_version 2.4: starlette's FileResponse only streams the body
        # without watching receive() for http.disconnect from 2.4 up (the
        # synthetic receive() below reports disconnect immediately, which
        # would truncate streamed responses); real servers agree.
        "type": "http", "asgi": {"version": "3.0", "spec_version": "2.4"},
        "http_version": "1.1", "method": method, "scheme": "http",
        "path": path, "raw_path": path.encode(), "query_string": query_string,
        "root_path": "", "headers": raw_headers, "client": peer,
        "server": ("127.0.0.1", 8090),
    }


def ws_scope(path: str = "/ws/test", *, peer=("127.0.0.1", 12345),
             host: str | None = "localhost",
             headers: dict[str, str] | None = None,
             query_string: bytes = b"") -> dict:
    hdrs = {}
    if host is not None:
        hdrs["host"] = host
    if headers:
        hdrs.update(headers)
    return {
        "type": "websocket", "asgi": {"version": "3.0", "spec_version": "2.3"},
        "http_version": "1.1", "scheme": "ws", "path": path,
        "raw_path": path.encode(), "query_string": query_string,
        "root_path": "", "headers": [
            (k.lower().encode("latin-1"), str(v).encode("latin-1"))
            for k, v in hdrs.items()
        ],
        "client": peer, "server": ("127.0.0.1", 8090),
        "subprotocols": [],
    }


async def collect_asgi(app, scope: dict, incoming: list[dict] | None = None):
    """Call an ASGI app with a custom scope and collect every sent message."""
    sent: list[dict] = []
    incoming = list(incoming or [])
    if scope["type"] == "http":
        # a caller-supplied http.request (a POST body) wins; only
        # synthesize the empty-body message when the caller sent none
        if not any(m.get("type") == "http.request" for m in incoming):
            incoming.insert(0, {"type": "http.request", "body": b"",
                                "more_body": False})
    else:
        incoming.insert(0, {"type": "websocket.connect"})

    async def receive():
        if incoming:
            return incoming.pop(0)
        return {"type": "websocket.disconnect", "code": 1000} \
            if scope["type"] == "websocket" else {"type": "http.disconnect"}

    async def send(message):
        sent.append(message)

    await app(scope, receive, send)
    return sent


def call_asgi(app, scope: dict, incoming: list[dict] | None = None):
    return asyncio.run(collect_asgi(app, scope, incoming))


def http_asgi(app, scope: dict, incoming: list[dict] | None = None):
    """Return ``(status, headers, body)`` from an in-process HTTP ASGI call."""
    messages = call_asgi(app, scope, incoming)
    start = next((m for m in messages
                  if m.get("type") == "http.response.start"), None)
    if start is None:
        raise AssertionError(f"no http.response.start in {messages!r}")
    body = b"".join(m.get("body", b"") for m in messages
                    if m.get("type") == "http.response.body")
    headers = {k.decode("latin-1"): v.decode("latin-1")
               for k, v in start.get("headers", [])}
    return int(start["status"]), headers, body


# ---------------------------------------------------------------- usage db
_USAGE_SEQ = 0


def _load_usage_isolated():
    """Load collectors/usage.py without executing collectors/__init__.py.

    Unrelated collector imports (GPU detection) must not leak in; the two
    package-relative imports usage.py needs are supplied as stubs.
    """
    global _USAGE_SEQ
    import importlib.util
    import types

    _USAGE_SEQ += 1
    pkg_name = f"_rig_web_qa_collectors_{_USAGE_SEQ}"
    pkg = types.ModuleType(pkg_name)
    pkg.__path__ = [str(SERVER_DIR / "collectors")]  # type: ignore[attr-defined]
    gpu = types.ModuleType(pkg_name + ".gpu")
    gpu.collect = lambda: {"gpus": []}  # type: ignore[attr-defined]
    strata_col = types.ModuleType(pkg_name + ".strata")
    strata_col._SLOT_MAP = {}  # type: ignore[attr-defined]
    strata_col._SLOT_MAP_LOCK = threading.Lock()  # type: ignore[attr-defined]
    strata_col.slot_map = lambda: {}  # type: ignore[attr-defined]
    pkg.gpu = gpu  # type: ignore[attr-defined]
    pkg.strata = strata_col  # type: ignore[attr-defined]
    sys.modules[pkg_name] = pkg
    sys.modules[pkg_name + ".gpu"] = gpu
    sys.modules[pkg_name + ".strata"] = strata_col
    name = pkg_name + ".usage"
    spec = importlib.util.spec_from_file_location(
        name, SERVER_DIR / "collectors" / "usage.py")
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    try:
        spec.loader.exec_module(module)  # type: ignore[union-attr]
    except Exception:
        for key in (name, pkg_name + ".gpu", pkg_name + ".strata", pkg_name):
            sys.modules.pop(key, None)
        raise
    return module, pkg_name


def _cleanup_temp_dir(tmp: tempfile.TemporaryDirectory) -> None:
    """Best-effort TemporaryDirectory cleanup.

    Errno 39 (Directory not empty) hits when a straggling writer (a sqlite
    WAL checkpoint, a ledger worker that outlived the sandbox) recreates a
    file mid-removal, or when the fs renames still-open files away. Retry a
    few times; a directory that still will not go away is left in place with
    a warning — raising here would mask the test outcome and skip whatever
    cleanup the caller's finally block does after this call."""
    for attempt in range(5):
        try:
            tmp.cleanup()
            return
        except OSError:
            if attempt == 4:
                print(f"warning: {tmp.name} not removed, leaving it in place",
                      file=sys.stderr)
                return
            time.sleep(0.05 * (attempt + 1))


@contextmanager
def usage_sandbox(strata_dir: str | Path | None = None):
    """Redirect ``collectors.usage`` to a temporary SQLite journal.

    ``config.USAGE_DB`` is bound at import time, so patching only the
    environment is not enough; in-memory dedup/reset state is restored too.
    """
    import config

    usage, pkg_name = _load_usage_isolated()
    # Production code under test may have already imported the real module;
    # its schema-ready flag is process-global and must not leak across
    # temporary databases.
    real_usage = sys.modules.get("collectors.usage")
    if real_usage is not None:
        real_usage._SCHEMA_READY = False
    tmp = tempfile.TemporaryDirectory(prefix="rig-web-qa-usage-")
    root = Path(tmp.name)
    old = {
        "DATA_DIR": config.DATA_DIR,
        "USAGE_DB": config.USAGE_DB,
        "STRATA_DIR": config.STRATA_DIR,
    }
    config.DATA_DIR = root
    config.USAGE_DB = root / "usage.db"
    config.STRATA_DIR = Path(strata_dir) if strata_dir is not None \
        else root / "no-starters"
    usage._SCHEMA_READY = False
    for name in ("_SEEN_IDS", "_SEEN_SET", "_RESET_IDS"):
        obj = getattr(usage, name, None)
        if hasattr(obj, "clear"):
            obj.clear()
    if hasattr(usage, "_PAR_MAP"):
        usage._PAR_MAP.update(ts=None, map={})
    try:
        yield usage, root
    finally:
        # config and module namespace first, temp dir last: a failed dir
        # removal must not skip the state restoration above
        try:
            for key, value in old.items():
                setattr(config, key, value)
            usage._SCHEMA_READY = False
            for name in ("_SEEN_IDS", "_SEEN_SET", "_RESET_IDS"):
                obj = getattr(usage, name, None)
                if hasattr(obj, "clear"):
                    obj.clear()
            if real_usage is not None:
                real_usage._SCHEMA_READY = False
            for suffix in (".usage", ".gpu", ".strata", ""):
                sys.modules.pop(pkg_name + suffix, None)
        finally:
            _cleanup_temp_dir(tmp)
