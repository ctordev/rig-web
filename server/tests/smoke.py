#!/usr/bin/env python3
"""Smoke test for the rig-web backend in fake mode (no pytest).

Starts server/app.py on a separate port with RIG_WEB_FAKE=1 and checks every
endpoint over HTTP via urllib. Prints OK/FAIL per check; exit code 0 only if
all pass.
"""
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

SERVER_DIR = Path(__file__).resolve().parent.parent

# usage_sandbox redirects collectors.usage to a throwaway SQLite journal.
# smoke stays standalone: harness and _bootstrap are stdlib-only, and running
# this file puts server/tests on sys.path by itself, so the import needs no
# path surgery.
from harness import usage_sandbox  # noqa: E402
from _bootstrap import free_port, write_marker_stop  # noqa: E402


def _free_port() -> int:
    # the single source of the free-port choice — _bootstrap.free_port
    # (free_port() in scripts/check.sh delegates to it as well)
    return free_port()


def _default_port() -> int:
    """SMOKE_PORT (or RIG_WEB_SMOKE_PORT) wins; without it a free ephemeral
    port is picked so a standalone run (`make test`) never collides with a dev
    backend on 8090 or with the check.sh backend (which passes SMOKE_PORT
    explicitly)."""
    for var in ("SMOKE_PORT", "RIG_WEB_SMOKE_PORT"):
        if os.environ.get(var):
            return int(os.environ[var])
    return _free_port()


PORT = _default_port()
BASE = f"http://127.0.0.1:{PORT}"

PASSED = 0
FAILED = 0


def report(name: str, ok: bool, detail: str = "") -> None:
    global PASSED, FAILED
    status = "OK  " if ok else "FAIL"
    if ok:
        PASSED += 1
    else:
        FAILED += 1
    print(f"[{status}] {name}" + (f" — {detail}" if detail else ""))


def http(method: str, path: str, body=None, headers=None, base=None):
    url = (base or BASE) + path
    data = json.dumps(body).encode() if body is not None else None
    hdrs = {"Content-Type": "application/json"}
    if headers is not None:
        hdrs.update(headers)
    req = urllib.request.Request(url, data=data, method=method, headers=hdrs)
    try:
        with urllib.request.urlopen(req, timeout=5) as resp:
            return resp.status, json.loads(resp.read().decode())
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode())
        except Exception:
            return e.code, None


def _isolated() -> bool:
    """RIG_WEB_SMOKE_ISOLATED=1: the deploy's rig smoke.

    It must not create web-terminal sessions, probe/mutate the real ComfyUI
    or touch the VPN stack. Local smoke runs leave it unset and keep the full
    coverage.
    """
    return os.environ.get("RIG_WEB_SMOKE_ISOLATED") == "1"


def _host_comfy_unit() -> bool:
    """A real comfyui.service on this host.

    The backend has no fake ComfyUI implementation: on a host with the unit,
    even a RIG_WEB_FAKE app would GET the real 127.0.0.1:8188 from
    comfy.status(). Smoke skips those checks instead of touching it.
    """
    return Path("/etc/systemd/system/comfyui.service").is_file()


def _comfy_checks_allowed() -> bool:
    return not _isolated() and not _host_comfy_unit()


def _isolated_comfy_path(base=None) -> str:
    """A mirror path the real ComfyUI never writes."""
    if base is not None:
        return os.path.join(str(base), "comfy-progress.json")
    return os.path.join(tempfile.gettempdir(),
                        f"rigweb-smoke-comfy-{os.getpid()}.json")


def _clean_env(comfy_progress=None) -> dict:
    """Environment for a spawned app instance: strip every caller-side
    RIG_WEB_* (and the ComfyUI progress mirror path) first — a developer
    shell exporting e.g. RIG_WEB_TICK_SEC=2 would otherwise leak into the
    spawned app and make the checks flaky. The checks then set exactly the
    variables they need. The ComfyUI mirror always gets an isolated path:
    the caller may choose it, otherwise a per-process path is used."""
    env = {k: v for k, v in os.environ.items()
           if not k.startswith("RIG_WEB_") and k != "RIGWEB_COMFY_PROGRESS"}
    env["RIGWEB_COMFY_PROGRESS"] = str(
        comfy_progress if comfy_progress is not None
        else _isolated_comfy_path())
    return env


def wait_ready(proc, timeout=20.0, base=None):
    base = base or BASE
    deadline = time.time() + timeout
    while time.time() < deadline:
        if proc.poll() is not None:
            raise RuntimeError(f"server exited early with code {proc.returncode}")
        try:
            with urllib.request.urlopen(base + "/api/state", timeout=2) as r:
                if r.status == 200:
                    return
        except Exception:
            time.sleep(0.3)
    raise RuntimeError("server did not become ready")


def check_state():
    status, body = http("GET", "/api/state")
    report("GET /api/state -> 200", status == 200, f"status={status}")
    if status != 200 or not isinstance(body, dict):
        return
    for key in ("ts", "cpu", "gpus", "mem", "disk", "net", "strata"):
        report(f"state has '{key}'", key in body)
    # the ComfyUI run progress rides the snapshot at the SSE cadence (the
    # ComfyUI tab's progress bar and chart read it from here)
    cprog = (body.get("comfy") or {}).get("progress")
    report("state has 'comfy.progress' (idle by default)",
           isinstance(cprog, dict) and cprog.get("state") == "idle",
           f"comfy={body.get('comfy')}")
    # the fallback is indistinguishable from a real idle state by value, so
    # guard the shape contract at the source: the collector's flat block must
    # feed the registry's extractor without a KeyError, and the snapshot must
    # carry that very block
    sys.path.insert(0, str(SERVER_DIR))
    try:
        import collectors
        from collectors import comfyui
        block = collectors._comfy(comfyui.collect())
        snap = collectors.collect_snapshot()
        report("comfyui collector shape feeds the extractor",
               snap.get("comfy") == block["comfy"],
               f"collector={block} snapshot={snap.get('comfy')}")
    except Exception as exc:
        report("comfyui collector shape feeds the extractor", False, repr(exc))
    cpu = body.get("cpu", {})
    report("cpu.load1/5/15 + cores_pct + temp_c",
           all(k in cpu for k in ("load1", "load5", "load15", "cores_pct", "temp_c")),
           f"temp_c={cpu.get('temp_c')}")
    gpus = body.get("gpus", [])
    # count/name checks are deliberately loose: the fake GPU list lives in
    # server/collectors/gpu.py (_fake) and may evolve — assert at least one
    # GPU and the fake V100 marker instead of the exact count
    report("gpus: fake V100 entries present",
           len(gpus) >= 1 and "V100" in str(gpus[0].get("name", "")),
           f"gpus={len(gpus)}")
    report("gpus: pcie rx/tx counters present",
           all("pcie_rx_mib_s" in g and "pcie_tx_mib_s" in g for g in gpus),
           f"gpu0 rx={gpus[0].get('pcie_rx_mib_s') if gpus else None}")
    report("gpus: pcie_counters marks whether a source exists",
           all(isinstance(g.get("pcie_counters"), bool) for g in gpus),
           f"flags={[g.get('pcie_counters') for g in gpus]}")
    report("gpus: every contract field present on every card",
           all({"idx", "name", "util_pct", "mem_used_mib", "mem_total_mib",
                "temp_c", "power_w", "power_limit", "pcie_rx_mib_s",
                "pcie_tx_mib_s"} <= set(g) for g in gpus),
           f"gpu0 keys={sorted(gpus[0]) if gpus else []}")
    # a software power cap shows up in enforced.power.limit, not always in
    # power.limit; the card's power bar must read against the cap in force
    try:
        sys.path.insert(0, str(SERVER_DIR))
        from collectors import gpu as gpu_mod
        capped = gpu_mod._parse_nvidia(
            "0, Tesla V100, 50, 1024, 32768, 45, 66.2, 300.0, 150.0")
        fallback = gpu_mod._parse_nvidia(
            "0, Tesla V100, 50, 1024, 32768, 45, 66.2, 300.0, [N/A]")
        report("gpus: enforced power limit wins over configured",
               bool(capped) and capped[0].get("power_limit") == 150,
               f"capped={capped}")
        report("gpus: configured limit is the fallback when enforced N/A",
               bool(fallback) and fallback[0].get("power_limit") == 300,
               f"fallback={fallback}")
    except Exception as exc:  # noqa: BLE001 - a failed check is reported
        report("gpus: power-limit parse", False, repr(exc))
    mem = body.get("mem", {})
    report("mem.total/used/avail/swap/hugepages",
           all(k in mem for k in ("total_gib", "used_gib", "avail_gib",
                                  "swap_used_gib", "hugepages_mib")))
    disk = body.get("disk", {})
    report("disk.read/write/io_pct/top",
           all(k in disk for k in ("read_mib_s", "write_mib_s", "io_pct", "top")))
    fss = disk.get("fs") or []
    root = next((f for f in fss if f.get("mount") == "/"), None) if isinstance(fss, list) else None
    report("disk.fs lists the real filesystems with capacity",
           isinstance(fss, list) and root is not None
           and (root.get("total_gib") or 0) > 0
           and (root.get("free_gib") or 0) >= 0
           and all({"mount", "device", "fstype", "total_gib", "used_gib",
                    "free_gib", "pct"} <= set(f) for f in fss),
           f"fs={fss[:2]}")
    net = body.get("net", {})
    report("net.rx/tx_mib_s", "rx_mib_s" in net and "tx_mib_s" in net)
    pr = body.get("procs") or {}
    top = pr.get("top") or []
    report("procs.top lists processes with cpu/mem, sorted by cpu",
           isinstance(top, list) and (pr.get("total") or 0) > 0 and len(top) > 0
           and all({"pid", "name", "cpu_pct", "mem_pct", "rss_mib", "cmd"} <= set(r)
                   for r in top[:5])
           and all(a["cpu_pct"] >= b["cpu_pct"] for a, b in zip(top, top[1:])),
           f"total={pr.get('total')} top={len(top)}")
    st = body.get("strata", {})
    eng = st.get("engine", {})
    report("strata.engine.up=true (fake)", eng.get("up") is True)
    report("strata.engine carries the contract fields",
           {"up", "model_id", "state", "context", "parallel", "port"} <= set(eng),
           f"keys={sorted(eng)}")
    report("strata.monitor present or null", "monitor" in st)
    # the /metrics `live` block rides along: it is the progress card's source for
    # a slot-less (parallel=0) model, whose telemetry requests have no counters
    mon = st.get("monitor")
    live = (mon or {}).get("live")
    report("monitor.live publishes the engine's progress counters",
           not mon or (isinstance(live, dict)
                       and {"state", "prompt_read", "prompt_total",
                            "generated", "max_tokens", "tok_s"} <= set(live)),
           f"keys={sorted(live)[:6] if isinstance(live, dict) else live}")


def check_compact_nulls():
    """events._compact must keep a missing sensor reading None, not 0 — a
    card without a power sensor or a CPU without a temp sensor must not paint
    as "0 °C / 0 W"."""
    sys.path.insert(0, str(SERVER_DIR))
    import events
    snap = {"ts": 1.0,
            "cpu": {"load1": 0.0, "load5": 0.0, "load15": 0.0,
                    "cores_pct": [], "temp_c": None},
            "gpus": [{"idx": 0, "name": "X", "util_pct": None,
                      "mem_used_mib": None, "mem_total_mib": None,
                      "temp_c": None, "power_w": None, "power_limit": None,
                      "pcie_rx_mib_s": None, "pcie_tx_mib_s": None}],
            "mem": {}, "disk": {}, "net": {}, "strata": {}}
    rec = events._compact(snap)
    g = (rec.get("gpus") or [{}])[0]
    keys = ("util_pct", "mem_used_mib", "mem_total_mib", "temp_c", "power_w",
            "power_limit", "pcie_rx_mib_s", "pcie_tx_mib_s")
    report("history projection keeps null sensor readings (not zeroes)",
           all(g.get(k) is None for k in keys)
           and rec.get("cpu", {}).get("temp_c") is None,
           f"g={ {k: g.get(k) for k in keys[:3]} }")


def check_models():
    status, body = http("GET", "/api/models")
    report("GET /api/models -> 200", status == 200, f"status={status}")
    if status != 200 or not isinstance(body, dict):
        return
    items = body.get("items", [])
    # the expected list lives in server/fakes.py (_FAKE_MODELS) and may
    # evolve, so the smoke asserts structure, not exact contents (importing
    # server/strata.py here would also bind config.DATA_DIR before
    # check_usage_ledger can point it at a throwaway db)
    report("models: built-in fake items present", len(items) >= 1,
           f"items={len(items)}")
    # fake mode is self-consistent: /api/models mirrors the engine snapshot
    # the strata collector fakes (up, model_id), so current names a model
    # and exactly that item is running
    cur = body.get("current")
    report("models.current names the fake engine model",
           isinstance(cur, str) and cur != "", f"current={cur!r}")
    running = [it.get("id") for it in items if it.get("running")]
    report("models: exactly the current model running", running == [cur],
           f"current={cur!r} running={running!r}")
    ids = {it.get("id") for it in items}
    report("models: ids non-empty and unique",
           len(ids) == len(items) and all(isinstance(i, str) and i for i in ids),
           f"unique ids={len(ids)}")
    for it in items:
        for key in ("id", "name", "family", "starter", "config", "context", "parallel", "running"):
            if key not in it:
                report(f"model item has '{key}'", False, f"id={it.get('id')}")
                break
        else:
            continue
        break
    else:
        report("model items have all contract fields", True)


def check_starter_parser():
    """In-process unit check of the starter/config parsing in strata.py.

    The setup-generated starters quote every exec argument on its own
    ("--config" "path"), and the .strata builds spell the context flag
    --max-ctx; both spellings must parse, or context/parallel stay at 0."""
    sys.path.insert(0, str(SERVER_DIR))
    import strata as ctl
    forms = [
        ("bare", "exec x --config /opt/strata-m.json --port 8080",
         "/opt/strata-m.json"),
        ("equals", "exec x --config=/opt/strata-m.json",
         "/opt/strata-m.json"),
        ("quoted value", 'exec x --config "$D/strata-m.json" --port 8080',
         "$D/strata-m.json"),
        ("quoted flag (setup-generated)",
         'exec x "--engine" "strata" "--config" "$D/strata-m.json" "--port" "8080"',
         "$D/strata-m.json"),
    ]
    for label, text, want in forms:
        m = ctl._CONFIG_RE.search(text)
        report(f"starter parse: --config {label}",
               m is not None and m.group(1) == want,
               f"got={m.group(1)!r}" if m else "no match")
    tmp = tempfile.mkdtemp(prefix="rigweb-smoke-parse-")
    try:
        cfg = Path(tmp) / "strata-m.json"
        cfg.write_text(json.dumps({"model_name": "m", "parallel": 2,
                                   "args": ["--model", "/m/Ultra.strata",
                                            "--max-ctx", "262144"]}))
        got = ctl._parse_config(cfg)
        report("config parse: --max-ctx (the .strata spelling)",
               got["context"] == 262144 and got["parallel"] == 2,
               f"got={got}")
        cfg.write_text(json.dumps({"model_name": "m", "parallel": 16,
                                   "args": ["--max-context", "327680"]}))
        got = ctl._parse_config(cfg)
        report("config parse: --max-context (the GGUF spelling) still works",
               got["context"] == 327680 and got["parallel"] == 16,
               f"got={got}")
        cfg.write_text(json.dumps({"model_name": "ling-3.2-air-sq-96",
                                   "args": ["--model", "/m/Ling-3.2-Air-SQ-96.strata",
                                            "--ctx", "131072"]}))
        got = ctl._parse_config(cfg)
        report("config parse: --ctx (the Ling-3.2-Air spelling)",
               got["context"] == 131072,
               f"got={got}")
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def check_start_stop():
    # take the id from /api/models so the check survives fake-list changes;
    # the fallback reads the shared fake fixtures (server/fakes.py)
    sys.path.insert(0, str(SERVER_DIR))
    import fakes
    body = http("GET", "/api/models")[1]
    items = body.get("items") if isinstance(body, dict) else None
    mid = (items[0].get("id") if items and items[0].get("id")
           else fakes._FAKE_CURRENT)
    status, body = http("POST", f"/api/models/{mid}/start")
    report("POST start (fake) -> 202 {ok,fake}",
           status == 202 and isinstance(body, dict)
           and body.get("ok") is True and body.get("fake") is True,
           f"status={status} body={body}")
    status, body = http("POST", f"/api/models/{mid}/stop")
    report("POST stop (fake) -> 200 {ok,fake}",
           status == 200 and isinstance(body, dict)
           and body.get("ok") is True and body.get("fake") is True,
           f"status={status} body={body}")
    status, body = http("POST", "/api/models/no-such-model/start")
    report("POST start unknown -> 404", status == 404, f"status={status}")
    status, body = http("POST", "/api/models/no-such-model/stop")
    report("POST stop unknown -> 404", status == 404, f"status={status}")


def check_sse():
    try:
        req = urllib.request.Request(BASE + "/api/events")
        with urllib.request.urlopen(req, timeout=8) as resp:
            ctype = resp.headers.get("Content-Type", "")
            report("GET /api/events -> text/event-stream",
                   "text/event-stream" in ctype, f"ctype={ctype}")
            deadline = time.time() + 6
            seen = set()
            while time.time() < deadline and not {"snapshot", "models"} <= seen:
                line = resp.readline().decode("utf-8", "replace").strip()
                if line.startswith("event: "):
                    seen.add(line[len("event: "):])
            report("SSE delivers 'snapshot' event", "snapshot" in seen, f"seen={seen}")
            report("SSE seeds 'models' event for new subscriber",
                   "models" in seen, f"seen={seen}")
    except Exception as exc:
        report("GET /api/events", False, repr(exc))


def check_history():
    """GET /api/history — the server-side ring the charts are seeded from."""
    status, body = http("GET", "/api/history")
    report("GET /api/history -> 200", status == 200, f"status={status}")
    if status != 200 or not isinstance(body, dict):
        return
    pts = body.get("points")
    report("history: body is {'points': [...]}", isinstance(pts, list),
           f"type={type(pts).__name__}")
    if not isinstance(pts, list):
        return
    report("history: already filled by the hub", len(pts) >= 1, f"points={len(pts)}")
    fields = ("cpu", "gpus", "mem", "disk", "net", "strata", "comfy")
    report("history: every point carries ts + compact snapshot fields",
           all(isinstance(p, dict) and isinstance(p.get("ts"), (int, float))
               and set(fields) <= set(p) for p in pts),
           f"points={len(pts)}")
    # _compact projects every gpu field the charts read; the pcie counters
    # must survive the projection or the fresh-page charts stay empty
    report("history: gpus keep the pcie rx/tx projection fields",
           all("pcie_rx_mib_s" in g and "pcie_tx_mib_s" in g
               for p in pts if isinstance(p, dict)
               for g in (p.get("gpus") or [])),
           "rx/tx present on every gpu of every point")
    ts = [p.get("ts") for p in pts if isinstance(p, dict)]
    report("history: ts strictly ascending (oldest first)",
           all(b > a for a, b in zip(ts, ts[1:])), f"first={ts[:1]} last={ts[-1:]}")
    # the ring keeps growing while the hub collects: poll instead of a fixed
    # sleep, so a loaded box (or a slower-than-2 Hz tick) does not fail the
    # check spuriously
    deadline = time.time() + 10
    grew = False
    pts2 = []
    while time.time() < deadline:
        time.sleep(0.5)
        body2 = http("GET", "/api/history")[1]
        pts2 = (body2.get("points") if isinstance(body2, dict) else None) or []
        ts2 = [p.get("ts") for p in pts2 if isinstance(p, dict)]
        if len(pts2) > len(pts) or (bool(ts2) and bool(ts)
                                    and (ts2[-1] or 0) > (ts[-1] or 0)):
            grew = True
            break
    report("history: grows while the hub collects", grew,
           f"{len(pts)} -> {len(pts2)}")


def check_power():
    """POST /api/power in fake mode: answers, and never reaches sudo/reboot.

    The isolated rig smoke disables power actions in the child app, so it
    verifies the 403 guard instead of the fake success.
    """
    if _isolated():
        for action in ("reboot", "shutdown"):
            status, body = http("POST", "/api/power", {"action": action})
            report(f"POST /api/power {action} (isolated) -> 403",
                   status == 403 and isinstance(body, dict)
                   and body.get("ok") is False,
                   f"status={status} body={body}")
        return
    for action in ("reboot", "shutdown"):
        status, body = http("POST", "/api/power", {"action": action})
        report(f"POST /api/power {action} (fake) -> 200 {{ok,fake}}",
               status == 200 and isinstance(body, dict)
               and body.get("ok") is True and body.get("fake") is True,
               f"status={status} body={body}")
    status, body = http("POST", "/api/power", {"action": "no-such-action"})
    report("POST /api/power unknown action -> 400 {ok:false}",
           status == 400 and isinstance(body, dict) and body.get("ok") is False,
           f"status={status} body={body}")


def check_term_registry():
    """Web-terminal session registry (server/term.py): sessions live on the
    server and the REST endpoints create/list/kill/restart them. These are
    real pty shells on the box running the smoke test; every session made
    here is killed again below so none outlives the run. The isolated rig
    smoke skips them: no interactive shells on the production host."""
    if _isolated():
        report("terminal registry checks skipped (isolated smoke)", True)
        return
    status, body = http("GET", "/api/term/sessions")
    report("GET /api/term/sessions -> 200 {sessions:[…]}",
           status == 200 and isinstance(body, dict) and isinstance(body.get("sessions"), list),
           f"status={status} body={body}")

    status, body = http("POST", "/api/term/sessions")
    sid1 = body.get("id") if isinstance(body, dict) else None
    report("POST /api/term/sessions -> 200 {ok,id}",
           status == 200 and isinstance(body, dict)
           and body.get("ok") is True and isinstance(sid1, int),
           f"status={status} body={body}")
    if sid1 is None:
        return

    status, body = http("GET", "/api/term/sessions")
    ids = [s.get("id") for s in (body or {}).get("sessions", [])] if isinstance(body, dict) else []
    report("created session appears in the registry", sid1 in ids, f"ids={ids}")

    # several terminals: a second POST makes a second session
    status, body2 = http("POST", "/api/term/sessions")
    sid2 = body2.get("id") if isinstance(body2, dict) else None
    report("second POST creates a second session",
           status == 200 and isinstance(sid2, int) and sid2 != sid1,
           f"status={status} body={body2}")

    # restart: kills (the hung-process button) and starts a replacement
    if isinstance(sid2, int):
        status, body = http("POST", f"/api/term/sessions/{sid2}/restart")
        new_id = body.get("id") if isinstance(body, dict) else None
        report("POST restart -> 200 {ok,killed,id}",
               status == 200 and isinstance(body, dict) and body.get("ok") is True
               and body.get("killed") == sid2 and isinstance(new_id, int) and new_id != sid2,
               f"status={status} body={body}")
        if isinstance(new_id, int):
            sid2 = new_id

    status, body = http("POST", f"/api/term/sessions/{sid1}/kill")
    report("POST kill -> 200 {ok}",
           status == 200 and isinstance(body, dict) and body.get("ok") is True,
           f"status={status} body={body}")
    status, _ = http("POST", f"/api/term/sessions/{sid1}/kill")
    report("kill of a dead session -> 404", status == 404, f"status={status}")
    status, _ = http("POST", "/api/term/sessions/999999/restart")
    report("restart of a missing session -> 404", status == 404, f"status={status}")

    # cleanup: no shell may outlive the smoke run
    status, body = http("GET", "/api/term/sessions")
    for s in (body or {}).get("sessions", []) if isinstance(body, dict) else []:
        http("POST", f"/api/term/sessions/{s.get('id')}/kill")


def check_engine_down():
    """Core rule: engine down -> /api/state 200, engine.up=false.

    A second instance of the app in real (non-fake) mode, pointed at a closed
    engine port (9, nothing listens) and a nonexistent Strata dir: the
    collectors must report "engine stopped" instead of raising a 500 — that
    is exactly what a stopped 8080 looks like on the rig.

    A non-fake app also starts the ComfyUI progress reader, so on a host with
    the real unit (or in the isolated rig smoke) the whole check is skipped:
    it would open a WS to 127.0.0.1:8188 even though the status assertions
    are skipped.
    """
    if not _comfy_checks_allowed():
        report("engine down: skipped (isolated smoke or a real comfyui.service)",
               True)
        return
    port = _free_port()
    base = f"http://127.0.0.1:{port}"
    data_dir = tempfile.mkdtemp(prefix="rigweb-smoke-down-")
    stop_script = write_marker_stop(data_dir)
    env = _clean_env(_isolated_comfy_path(data_dir))
    env.update({
        "RIG_WEB_HOST": "127.0.0.1",
        "RIG_WEB_PORT": str(port),
        "RIG_WEB_DATA_DIR": data_dir,
        "RIG_WEB_LOG_DIR": data_dir,
        "RIG_WEB_ENGINE_PORT": "9",  # discard / closed: no engine here
        "RIG_WEB_STRATA_DIR": "/nonexistent-rig-web-smoke-down",
        "RIG_WEB_STOP_SCRIPT": str(stop_script),
        "RIG_WEB_GPU_BACKEND": "off",
        "RIG_WEB_POWER_ENABLED": "0",
    })
    proc = subprocess.Popen(
        [sys.executable, str(SERVER_DIR / "app.py")],
        cwd=str(SERVER_DIR), env=env,
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
    )
    try:
        wait_ready(proc, base=base)  # a 200 on /api/state is the ready signal
        status, body = http("GET", "/api/state", base=base)
        report("engine down: GET /api/state -> 200 (no 500)",
               status == 200 and isinstance(body, dict), f"status={status}")
        strata_blk = (body.get("strata") or {}) if isinstance(body, dict) else {}
        report("engine down: strata.engine.up is false",
               strata_blk.get("engine", {}).get("up") is False,
               f"engine={strata_blk.get('engine')}")
        report("engine down: strata.monitor is null", strata_blk.get("monitor") is None,
               f"monitor={type(strata_blk.get('monitor')).__name__}")
        status, _ = http("GET", "/api/models", base=base)
        report("engine down: GET /api/models -> 200 (no 500)", status == 200,
               f"status={status}")
        if _comfy_checks_allowed():
            status, body = http("GET", "/api/comfy/status", base=base)
            report("engine down: GET /api/comfy/status carries stage_times",
                   status == 200 and isinstance(body, dict)
                   and "stage_times" in body, f"status={status}")
        else:
            report("engine down: comfy status skipped (isolated smoke)", True)
    except Exception as exc:
        report("engine down: second instance", False, repr(exc))
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
        shutil.rmtree(data_dir, ignore_errors=True)


def check_model_settings():
    """The model-settings form's API: the knobs are read out of the run
    config, the write touches only those keys (gpu list/roles and the arg
    flags), a second Main and out-of-range numbers are refused, and the
    previous config stays as .bak. A throwaway instance with its own
    starters directory."""
    port = _free_port()
    base = f"http://127.0.0.1:{port}"
    data_dir = tempfile.mkdtemp(prefix="rigweb-smoke-settings-")
    strata_dir = tempfile.mkdtemp(prefix="rigweb-smoke-settings-strata-")
    script = Path(strata_dir) / "run-smoke.sh"
    config = Path(strata_dir) / "strata-smoke.json"
    script.write_text("#!/bin/sh\nexec serve/server.py --config strata-smoke.json\n")
    config.write_text(json.dumps({
        "model_name": "smoke-model",
        "gpu": [1, 0],
        "gpu_roles": {"0": "main", "1": "helper"},
        "gpu_order": "as_given",
        "port": 8080,
        "args": ["--max-context", "1000", "--parallel", "2",
                 "--prefill", "100", "--kv", "int8"],
    }, indent=2) + "\n")
    # the ling32 family: the context flag is --ctx, the slot count lives
    # nowhere (the engine plans it) and a qwen4 knob flag would make it
    # refuse to start; the qwen4 family with a top-level "parallel" (the
    # setup wrote it there, not as an --parallel flag)
    ling_script = Path(strata_dir) / "run-ling.sh"
    ling_config = Path(strata_dir) / "strata-ling.json"
    ling_script.write_text("#!/bin/sh\nexec serve/server.py --config strata-ling.json\n")
    ling_config.write_text(json.dumps({
        "model_name": "ling-smoke",
        "gpu": [1],
        "port": 8080,
        "args": ["--model", "/m/ling.strata", "--ctx", "262144", "--graph"],
    }, indent=2) + "\n")
    q4_script = Path(strata_dir) / "run-q4.sh"
    q4_config = Path(strata_dir) / "strata-q4.json"
    q4_script.write_text("#!/bin/sh\nexec serve/server.py --config strata-q4.json\n")
    q4_config.write_text(json.dumps({
        "model_name": "q4-smoke",
        "gpu": [1, 0],
        "parallel": 16,
        "args": ["--max-context", "344064"],
    }, indent=2) + "\n")
    stop_script = write_marker_stop(strata_dir)
    env = _clean_env(_isolated_comfy_path(data_dir))
    env.update({
        "RIG_WEB_FAKE": "1",
        "RIG_WEB_HOST": "127.0.0.1",
        "RIG_WEB_PORT": str(port),
        "RIG_WEB_DATA_DIR": data_dir,
        "RIG_WEB_LOG_DIR": data_dir,
        "RIG_WEB_ENGINE_PORT": "9",  # never poll the dev box's real 8080
        "RIG_WEB_STRATA_DIR": strata_dir,
        "RIG_WEB_STOP_SCRIPT": str(stop_script),
        "RIG_WEB_GPU_BACKEND": "off",
        "RIG_WEB_POWER_ENABLED": "0",
    })
    proc = subprocess.Popen(
        [sys.executable, str(SERVER_DIR / "app.py")],
        cwd=str(SERVER_DIR), env=env,
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
    )
    try:
        wait_ready(proc, base=base)
        status, body = http("GET", "/api/models/smoke-model/settings", base=base)
        report("GET model settings reads the knobs out of the config",
               status == 200 and isinstance(body, dict)
               and body.get("context") == 1000 and body.get("parallel") == 2
               and body.get("prefill") == 100 and body.get("vram_reserve_mib") == 0,
               f"status={status} body={body}")
        roles = {g.get("index"): g.get("role") for g in (body or {}).get("gpus", [])} \
            if isinstance(body, dict) else {}
        report("settings: the config's cards carry their roles",
               roles.get(0) == "main" and roles.get(1) == "helper", f"roles={roles}")

        status, _ = http("PUT", "/api/models/smoke-model/settings", {
            "context": 2000, "parallel": 3, "prefill": 150, "vram_reserve_mib": 256,
            "gpus": [{"index": 0, "role": "main"}, {"index": 1, "role": "main"}],
        }, base=base)
        report("settings: two Main cards -> 400", status == 400, f"status={status}")

        status, body = http("PUT", "/api/models/smoke-model/settings", {
            "context": 2000, "parallel": 3, "prefill": 150, "vram_reserve_mib": 256,
            "gpus": [{"index": 0, "role": "main"}, {"index": 1, "role": "helper"},
                     {"index": 7, "role": "off"}],
        }, base=base)
        disk = json.loads(config.read_text())
        args = disk.get("args") or []
        def flag(name):
            try:
                i = args.index(name)
                return args[i + 1]
            except (ValueError, IndexError):
                return None
        report("settings: a valid save rewrites the knobs and keeps the rest",
               status == 200 and disk.get("gpu") == [1, 0]
               and disk.get("gpu_roles") == {"0": "main", "1": "helper"}
               and flag("--max-context") == "2000" and flag("--parallel") == "3"
               and flag("--prefill") == "150" and flag("--vram-reserve-mib") == "256"
               and flag("--kv") == "int8",
               f"status={status} gpu={disk.get('gpu')} roles={disk.get('gpu_roles')} args={args}")
        report("settings: save keeps the previous config as .bak",
               (Path(strata_dir) / "strata-smoke.json.bak").is_file())
        status, body = http("GET", "/api/models/smoke-model/settings", base=base)
        report("settings: the read reflects the save",
               status == 200 and isinstance(body, dict)
               and body.get("context") == 2000 and body.get("parallel") == 3
               and body.get("vram_reserve_mib") == 256, f"body={body}")
        status, _ = http("PUT", "/api/models/smoke-model/settings", {
            "context": 2000, "parallel": 0, "prefill": 150, "vram_reserve_mib": 256,
            "gpus": [{"index": 0, "role": "main"}, {"index": 1, "role": "helper"}],
        }, base=base)
        disk = json.loads(config.read_text())
        args2 = disk.get("args") or []
        report("settings: 0 clears the flag (the engine's own default)",
               status == 200 and "--parallel" not in args2 and "--max-context" in args2,
               f"status={status} args={args2}")
        status, _ = http("PUT", "/api/models/smoke-model/settings", {
            "context": 10_000_000, "parallel": 3, "prefill": 150, "vram_reserve_mib": 0,
            "gpus": [{"index": 0, "role": "main"}],
        }, base=base)
        report("settings: an out-of-range context -> 400, file untouched",
               status == 400 and json.loads(config.read_text()).get("gpu") == [1, 0],
               f"status={status}")
        # a hardware change: the old cards are gone and the new layout offers
        # another index — the form must let roles move onto it
        status, body = http("PUT", "/api/models/smoke-model/settings", {
            "context": 2000, "parallel": 3, "prefill": 150, "vram_reserve_mib": 256,
            "gpus": [{"index": 7, "role": "main"}],
        }, base=base)
        disk = json.loads(config.read_text())
        report("settings: roles reassign onto a new card index",
               status == 200 and disk.get("gpu") == [7]
               and disk.get("gpu_roles") == {"7": "main"},
               f"status={status} gpu={disk.get('gpu')} roles={disk.get('gpu_roles')}")
        status, body = http("GET", "/api/models/smoke-model/settings", base=base)
        roles2 = {g.get("index"): g.get("role")
                  for g in (body or {}).get("gpus", [])} if isinstance(body, dict) else {}
        report("settings: the reassigned card reads back",
               roles2.get(7) == "main" and roles2.get(0) in (None, "off"),
               f"roles={roles2}")

        # --- the ling32 family: --ctx reads back, the knob writes are
        # refused, the save keeps the family's own flag spelling ---
        status, body = http("GET", "/api/models/ling-smoke/settings", base=base)
        report("settings: ling reads the --ctx context and its family",
               status == 200 and isinstance(body, dict)
               and body.get("context") == 262144 and body.get("parallel") == 0
               and body.get("family") == "ling",
               f"status={status} body={body}")
        status, _ = http("PUT", "/api/models/ling-smoke/settings", {
            "context": 131072, "parallel": 0, "prefill": 0, "vram_reserve_mib": 0,
            "gpus": [{"index": 0, "role": "main"}, {"index": 1, "role": "off"}],
        }, base=base)
        disk = json.loads(ling_config.read_text())
        args = disk.get("args") or []
        report("settings: a ling save edits --ctx in place, no qwen4 flags",
               status == 200 and "--ctx" in args
               and args[args.index("--ctx") + 1] == "131072"
               and "--max-context" not in args and "--graph" in args
               and disk.get("gpu") == [0],
               f"status={status} args={args}")
        status, _ = http("PUT", "/api/models/ling-smoke/settings", {
            "context": 131072, "parallel": 4, "prefill": 0, "vram_reserve_mib": 0,
            "gpus": [{"index": 0, "role": "main"}],
        }, base=base)
        report("settings: a qwen4 knob flag on ling -> 400 (the engine "
               "refuses unknown options)",
               status == 400, f"status={status}")
        status, _ = http("PUT", "/api/models/ling-smoke/settings", {
            "context": 131072, "parallel": 0, "prefill": 0, "vram_reserve_mib": 0,
            "gpus": [{"index": 0, "role": "main"}, {"index": 1, "role": "helper"}],
        }, base=base)
        report("settings: two cards on for ling -> 400 (single-device engine)",
               status == 400, f"status={status}")

        # --- a top-level "parallel" (the qwen4 setup spelling): shown in
        # the form, edited where it lives, not as a new flag ---
        status, body = http("GET", "/api/models/q4-smoke/settings", base=base)
        report("settings: a top-level parallel reads back (the models list "
               "already shows it)",
               status == 200 and isinstance(body, dict)
               and body.get("parallel") == 16 and body.get("context") == 344064,
               f"status={status} body={body}")
        status, _ = http("PUT", "/api/models/q4-smoke/settings", {
            "context": 344064, "parallel": 8, "prefill": 0, "vram_reserve_mib": 0,
            "gpus": [{"index": 0, "role": "main"}, {"index": 1, "role": "helper"}],
        }, base=base)
        disk = json.loads(q4_config.read_text())
        args = disk.get("args") or []
        report("settings: the slot count is edited where it lives",
               status == 200 and disk.get("parallel") == 8
               and "--parallel" not in args
               and args[args.index("--max-context") + 1] == "344064",
               f"status={status} parallel={disk.get('parallel')} args={args}")
        status, _ = http("PUT", "/api/models/q4-smoke/settings", {
            "context": 344064, "parallel": 0, "prefill": 0, "vram_reserve_mib": 0,
            "gpus": [{"index": 0, "role": "main"}, {"index": 1, "role": "helper"}],
        }, base=base)
        disk = json.loads(q4_config.read_text())
        report("settings: 0 clears the top-level parallel (the engine's own "
               "default)",
               status == 200 and "parallel" not in disk,
               f"status={status} disk={disk.get('parallel')}")
    except Exception as exc:
        report("settings: second instance", False, repr(exc))
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
        shutil.rmtree(data_dir, ignore_errors=True)
        shutil.rmtree(strata_dir, ignore_errors=True)


def check_comfy():
    """ComfyUI integration. On a host without the unit: the not-installed
    shape and action refusal. A host WITH the unit is skipped entirely: the
    backend has no fake ComfyUI, so even a fake app would GET the real
    127.0.0.1:8188 — a smoke must never touch the live daemon."""
    if not _comfy_checks_allowed():
        report("comfy checks skipped: isolated smoke or a real comfyui.service",
               True)
        return
    status, body = http("GET", "/api/comfy/status")
    if not isinstance(body, dict):
        report("GET /api/comfy/status -> 200", status == 200, f"status={status} body={body}")
        return
    if body.get("installed"):
        report("GET /api/comfy/status -> 200 with the installed shape",
               status == 200 and isinstance(body.get("devices"), list)
               and isinstance(body.get("active"), bool)
               and isinstance(body.get("progress"), dict),
               f"status={status} state={body.get('state')}")
        report("comfy status carries the statistics blocks",
               isinstance(body.get("inventory"), dict)
               and isinstance(body.get("history"), dict)
               and isinstance(body.get("packages"), list)
               and isinstance(body.get("runs"), list)
               and isinstance(body.get("running"), list)
               and isinstance(body.get("pending"), list),
               f"keys={sorted(body)}")
        report("comfy status carries the run-progress block",
               isinstance(body.get("progress"), dict)
               and body["progress"].get("state") in ("idle", "running", "error", "interrupted"),
               f"progress={body.get('progress')}")
        report("comfy action/device checks skipped: never mutate the real unit",
               True)
        return
    report("GET /api/comfy/status -> 200 with the not-installed shape",
           status == 200 and body.get("installed") is False
           and body.get("active") is False
           and body.get("devices") == [] and body.get("queue_running") == 0,
           f"status={status} body={body}")
    # the statistics blocks stay present (empty) on a host without the unit:
    # the tab renders its cards on every host, not only where ComfyUI lives
    report("comfy status carries the statistics blocks",
           isinstance(body.get("inventory"), dict)
           and isinstance(body.get("history"), dict)
           and body.get("packages") == [] and body.get("runs") == []
           and body.get("running") == [] and body.get("pending") == [],
           f"keys={sorted(body)}")
    report("comfy status carries the run-progress block",
           isinstance(body.get("progress"), dict)
           and body["progress"].get("state") == "idle",
           f"progress={body.get('progress')}")
    status, body = http("POST", "/api/comfy/action", {"action": "restart"})
    report("POST /api/comfy/action without the unit -> 404",
           status == 404 and isinstance(body, dict) and body.get("ok") is False,
           f"status={status} body={body}")
    status, body = http("POST", "/api/comfy/action", {"action": "nuke"})
    report("POST /api/comfy/action unknown -> 400",
           status == 400 and isinstance(body, dict) and body.get("ok") is False,
           f"status={status} body={body}")
    status, body = http("POST", "/api/comfy/device", {"devices": [99]})
    report("POST /api/comfy/device bad index -> 400",
           status == 400 and isinstance(body, dict) and body.get("ok") is False,
           f"status={status} body={body}")
    # an empty list is a valid request (clearing the pin so the unit runs on
    # every card — see the comfy.set_devices docstring; the UI button "apply
    # to all cards" sends exactly []): it must pass validation and reach the
    # installed check — on a host without the unit that is 404, never a 400.
    status, body = http("POST", "/api/comfy/device", {"devices": []})
    report("POST /api/comfy/device empty list -> passes validation (404 without the unit)",
           status == 404 and isinstance(body, dict) and body.get("ok") is False,
           f"status={status} body={body}")
    status, body = http("POST", "/api/comfy/device", {"devices": [0, 1], "default": 2})
    report("POST /api/comfy/device default outside the list -> 400",
           status == 400 and isinstance(body, dict) and body.get("ok") is False,
           f"status={status} body={body}")


def check_stats():
    status, body = http("GET", "/api/stats?window=day")
    report("GET /api/stats?window=day -> 200", status == 200, f"status={status}")
    if status != 200 or not isinstance(body, dict):
        return
    for key in ("window", "bucket_sec", "totals", "buckets", "by_model", "prices"):
        report(f"stats has '{key}'", key in body)
    # the inactive marker: every by_model/speeds row carries a boolean `active`
    # (the fake-mode journal may still be empty this early — vacuous pass then;
    # the value semantics are checked in check_usage_ledger below)
    bm0 = body.get("by_model") or []
    report("stats: by_model rows carry the active flag",
           all(isinstance(r.get("active"), bool) for r in bm0), f"by_model={bm0[:1]}")
    sp0 = body.get("speeds") or []
    report("stats: speeds rows carry the active flag",
           all(isinstance(r.get("active"), bool) for r in sp0), f"speeds={sp0[:1]}")
    report("stats: day buckets are hourly", body.get("bucket_sec") == 3600)
    totals = body.get("totals", {})
    report("stats totals has cost/energy fields",
           all(k in totals for k in ("api_cost_usd", "api_cost_rub", "energy_wh", "energy_rub", "measured_sec")))
    report("stats totals splits fresh/reused",
           all(k in totals for k in ("fresh", "reused")))
    status, body = http("GET", "/api/stats?window=bogus")
    report("stats: unknown window falls back to week",
           status == 200 and isinstance(body, dict) and body.get("window") == "week")
    now = time.time()
    status, body = http("GET", "/api/stats?window=custom")
    report("stats: custom without range falls back to week",
           status == 200 and isinstance(body, dict) and body.get("window") == "week")
    # a float-typed signature: broken from/to must fall back to week, never
    # answer 422
    status, body = http("GET", "/api/stats?window=custom&from=abc&to=def")
    report("stats: broken custom from/to falls back to week",
           status == 200 and isinstance(body, dict) and body.get("window") == "week",
           f"status={status} body={body.get('window') if isinstance(body, dict) else body}")
    status, body = http("GET", f"/api/stats?window=custom&from={now - 5 * 3600:.0f}&to={now:.0f}")
    report("stats: custom 5 h -> hourly buckets",
           status == 200 and body.get("window") == "custom" and body.get("bucket_sec") == 3600,
           f"bucket={body.get('bucket_sec') if isinstance(body, dict) else body}")
    status, body = http("GET", f"/api/stats?window=custom&from={now - 10 * 86400:.0f}&to={now:.0f}")
    report("stats: custom 10 d -> daily buckets",
           status == 200 and body.get("bucket_sec") == 86400 and len(body.get("buckets", [])) >= 10)
    orig = http("GET", "/api/stats/prices")[1]
    status, body = http("PUT", "/api/stats/prices", {"price_in_usd": 0.42, "price_cached_usd": 5000})
    report("PUT prices applies + clamps cached price",
           status == 200 and abs(body.get("price_in_usd", 0) - 0.42) < 1e-9
           and body.get("price_cached_usd") == 1000.0, f"body={body}")
    status, body = http("PUT", "/api/stats/prices", {"cached_factor": 0.5})
    report("PUT prices: legacy cached_factor rewrites the cached price",
           status == 200 and abs(body.get("price_cached_usd", 0) - 0.21) < 1e-9, f"body={body}")
    http("PUT", "/api/stats/prices", orig)  # restore what the check read
    status, body = http("POST", "/api/stats/reset", {"model": "no-such-model"})
    report("POST reset(model) -> ok, deletes only that model",
           status == 200 and body.get("ok") is True and body.get("model") == "no-such-model"
           and body.get("deleted", {}).get("requests") == 0, f"body={body}")
    status, body = http("POST", "/api/stats/reset", {})
    report("POST /api/stats/reset -> ok+deleted",
           status == 200 and body.get("ok") is True and "deleted" in body, f"body={body}")


def check_settings():
    """GET/PUT /api/settings: the section's shape, the rejections and the
    persistence. The app runs on the throwaway DATA_DIR, so the settings.json
    the checks write is discarded with it — the isolated rig smoke never
    touches the production journal's directory."""
    status, body = http("GET", "/api/settings")
    report("GET /api/settings -> 200",
           status == 200 and isinstance(body, dict), f"status={status}")
    if status != 200 or not isinstance(body, dict):
        return
    items = body.get("items")
    report("settings: items is a non-empty list",
           isinstance(items, list) and bool(items),
           f"items={type(items).__name__}")
    if not isinstance(items, list) or not items:
        return
    fields = {"key", "category", "type", "value", "default", "source",
              "editable", "apply", "choices", "min", "max", "locked_reason"}
    report("settings: every item carries the full contract shape",
           all(isinstance(it, dict) and fields <= set(it) for it in items))
    report("settings: value/default are strings, source/type/apply known",
           all(isinstance(it.get("value"), str)
               and isinstance(it.get("default"), str)
               and it.get("source") in ("saved", "env", "default")
               and it.get("type") in ("str", "int", "float", "enum")
               and it.get("apply") in ("runtime", "restart", "static")
               for it in items))
    report("settings: locked items carry a reason, editable ones never",
           all((it.get("locked_reason") is not None) == (not it.get("editable"))
               for it in items))
    status, body = http("PUT", "/api/settings",
                        {"values": {"RIG_WEB_POWER_REBOOT_CMD": "sudo x"}})
    report("PUT settings locked key -> 400",
           status == 400 and isinstance(body, dict) and body.get("ok") is False,
           f"status={status} body={body}")
    status, body = http("PUT", "/api/settings",
                        {"values": {"RIG_WEB_NOT_A_SETTING": "1"}})
    report("PUT settings unknown key -> 400",
           status == 400 and isinstance(body, dict) and body.get("ok") is False,
           f"status={status} body={body}")
    status, body = http("PUT", "/api/settings",
                        {"values": {"RIG_WEB_ENGINE_PORT": "0"}})
    report("PUT settings bad port -> 400",
           status == 400 and isinstance(body, dict) and body.get("ok") is False,
           f"status={status} body={body}")
    status, body = http("PUT", "/api/settings", {"values": {}})
    report("PUT settings empty values -> 200 no-op",
           status == 200 and isinstance(body, dict) and body.get("ok") is True
           and body.get("applied") == [] and body.get("restart_required") == [],
           f"status={status} body={body}")
    # a runtime key round-trip: the value persists into the throwaway
    # DATA_DIR and the next GET shows it as saved
    logs = os.path.join(tempfile.gettempdir(),
                        f"rigweb-smoke-settings-{os.getpid()}")
    before = next((it for it in items
                   if isinstance(it, dict) and it.get("key") == "RIG_WEB_LOG_DIR"),
                  {})
    original = before.get("value", "")
    status, body = http("PUT", "/api/settings",
                        {"values": {"RIG_WEB_LOG_DIR": logs}})
    report("PUT settings runtime key -> 200 + applied",
           status == 200 and isinstance(body, dict) and body.get("ok") is True
           and "RIG_WEB_LOG_DIR" in (body.get("applied") or []),
           f"status={status} body={body}")
    status, body = http("GET", "/api/settings")
    item = next((it for it in (body.get("items") or [])
                 if isinstance(it, dict) and it.get("key") == "RIG_WEB_LOG_DIR"),
                None)
    report("settings: saved value visible via GET (source saved)",
           status == 200 and isinstance(item, dict)
           and item.get("source") == "saved" and item.get("value") == logs,
           f"item={item}")
    if original:
        # restore what the check read (the prices checks do the same)
        http("PUT", "/api/settings", {"values": {"RIG_WEB_LOG_DIR": original}})


def check_write_protection():
    """Mutating routes must not be drivable from a foreign page.

    A cross-site HTML form posts with no body and no preflight, so the server
    requires JSON on reset (415 otherwise) and refuses an Origin that does not
    match Host or a cross-site Sec-Fetch-Site; header-less local callers
    (this smoke, curl) keep working.
    """
    status, body = http("POST", "/api/stats/reset", {"model": None},
                        headers={"Origin": "http://evil.example"})
    report("reset with foreign Origin -> 403 json",
           status == 403 and isinstance(body, dict) and body.get("ok") is False,
           f"status={status} body={body}")
    status, body = http("POST", "/api/stats/reset", {"model": None},
                        headers={"Sec-Fetch-Site": "cross-site"})
    report("reset with Sec-Fetch-Site: cross-site -> 403",
           status == 403 and isinstance(body, dict) and body.get("ok") is False,
           f"status={status} body={body}")
    status, body = http("POST", "/api/stats/reset", {"model": None},
                        headers={"Origin": BASE, "Sec-Fetch-Site": "same-origin"})
    report("reset with same-origin Origin/Sec-Fetch-Site -> 200",
           status == 200 and isinstance(body, dict) and body.get("ok") is True,
           f"status={status} body={body}")
    status, body = http("POST", "/api/stats/reset", {"model": None},
                        headers={"Content-Type": "application/x-www-form-urlencoded"})
    report("reset as a form post (no JSON) -> 415",
           status == 415 and isinstance(body, dict) and body.get("ok") is False,
           f"status={status} body={body}")
    status, body = http("POST", "/api/stats/reset", None)
    report("reset with an empty JSON body -> 200 ({} is assumed)",
           status == 200 and isinstance(body, dict) and body.get("ok") is True,
           f"status={status} body={body}")
    # the DNS-rebinding guard must keep this machine's own LAN addresses (an
    # interface that came up after the service started, or a psutil hiccup at
    # import): without them every UI button 403s when the page is opened by
    # IP instead of by hostname
    import psutil  # noqa: E402  (the app's own dependency)
    import socket as _socket
    lan = [a.address for ifs in psutil.net_if_addrs().values() for a in ifs
           if a.family == _socket.AF_INET and not a.address.startswith("127.")]
    if lan:
        host = f"{lan[0]}:{PORT}"
        status, body = http("POST", "/api/stats/reset", {"model": None},
                            headers={"Host": host})
        report("reset with Host = this machine's LAN address -> 200",
               status == 200 and isinstance(body, dict) and body.get("ok") is True,
               f"host={host} status={status} body={body}")
    else:
        report("reset with Host = this machine's LAN address -> 200 "
               "(skipped: no non-loopback IPv4)", True)


def check_root():
    try:
        with urllib.request.urlopen(BASE + "/", timeout=5) as resp:
            text = resp.read().decode("utf-8", "replace")
            report("GET / -> 200 (stub or built frontend)", resp.status == 200,
                   f"body[:40]={text[:40]!r}")
    except Exception as exc:
        report("GET /", False, repr(exc))


def check_usage_ledger():
    """In-process unit check of the journal aggregation (collectors/usage.py)
    against a throwaway db: synthetic requests must land in the right buckets
    with the right fields."""
    # usage_sandbox redirects config.DATA_DIR / USAGE_DB / STRATA_DIR at a
    # throwaway dir (STRATA_DIR nonexistent so the starter scan never touches
    # the host's ~/Strata); the in-memory dedup/reset state is isolated and
    # restored.
    with usage_sandbox("/nonexistent-rig-web-smoke") as (usage, _root):
        now = time.time()
        # b and c carry the slots the telemetry showed them on: the journaled
        # slot is the engine's own answer for the execution path, no overlap
        # reasoning needed (they do overlap here, so the split is the same)
        usage._record_requests("m-test", [
            {"id": "a", "time": now - 7000, "prompt_tokens": 1000, "reused": 800,
             "output_tokens": 100, "decode_ms": 5000, "finish": "stop"},
            # b/c decode intervals in absolute time: b reads its prompt for 2 s
            # (admission now-60 -> decode [now-58, now-50]), c decodes
            # [now-54, now-48]; they overlap, so the union counts it once and the
            # total speed (700/10) must exceed the per-stream one (100/5)
            {"id": "b", "time": now - 60, "prompt_tokens": 2000, "reused": 0,
             "output_tokens": 200, "decode_ms": 8000, "prompt_ms": 2000,
             "finish": "stop"},
            {"id": "c", "time": now - 55, "prompt_tokens": 500, "reused": 0,
             "output_tokens": 500, "decode_ms": 6000, "prompt_ms": 1000,
             "finish": "stop"},
            # a cancelled request carries placeholder phase timings (the engine
            # stopped counting when the client went away): it must not touch the
            # speed window even though it stays in the journal
            {"id": "d", "time": now - 30, "prompt_tokens": 100, "reused": 0,
             "output_tokens": 999, "decode_ms": 5000, "prompt_ms": 999000,
             "finish": "cancel"},
        ], {"b": 3, "c": 4})
        d = usage.get_stats("day")
        bs = [b for b in d["buckets"] if b["requests"]]
        report("usage ledger: 4 synthetic requests land in hourly buckets",
               len(bs) >= 1 and sum(b["requests"] for b in bs) == 4, f"bs={bs}")
        report("usage ledger: bucket sums match totals (no field shift)",
               sum(b["requests"] for b in bs) == d["totals"]["requests"]
               and sum(b["prompt"] for b in bs) == d["totals"]["prompt_tokens"]
               and sum(b["output"] for b in bs) == d["totals"]["output_tokens"],
               f"buckets={[b['requests'] for b in bs]}, {[b['output'] for b in bs]}")
        report("usage ledger: fresh/reused split per bucket",
               any(b["reused"] == 800 and b["fresh"] == 200 for b in bs)
               and any(b["reused"] == 0 and b["fresh"] >= 2000 for b in bs), f"bs={bs}")
        sp = {x["model"]: x for x in d.get("speeds", [])}
        # requests counts the uses inside the path windows (1 solo + 2 slot),
        # not the rows fetched — the cancelled 4th one belongs to no window
        report("usage ledger: GEN-path solo speed and slot-path total speed",
               sp.get("m-test", {}).get("requests") == 3
               and sp.get("m-test", {}).get("solo_requests") == 1
               and sp.get("m-test", {}).get("multi_requests") == 2
               and abs(sp.get("m-test", {}).get("tps_stream", 0) - 20) < 0.3
               and abs(sp.get("m-test", {}).get("tps", 0) - 70) < 0.3,
               f"speeds={d.get('speeds')}")
        with usage._db_lock, usage._db() as con:
            slots = dict(con.execute(
                "SELECT id, slot FROM requests WHERE model='m-test'").fetchall())
        report("usage ledger: the slot a request ran on is journaled",
               slots.get("b") == 3 and slots.get("c") == 4 and slots.get("a") is None,
               f"slots={slots}")
        # the window has no cuts: every slot-path use in the 1000-use pool
        # counts — p+q overlap into one 15 s run ([now-100,now-90] ∪ [now-95,now-85]),
        # r ran alone on a slot (a second 6 s run); the union counts each run
        # once: 900 tok / 21 s ≈ 42.9 t/s
        usage._record_requests("m-test2", [
            {"id": "p", "time": now - 100, "prompt_tokens": 10, "reused": 0,
             "output_tokens": 100, "decode_ms": 10000, "finish": "stop"},
            {"id": "q", "time": now - 95, "prompt_tokens": 10, "reused": 0,
             "output_tokens": 200, "decode_ms": 10000, "finish": "stop"},
            {"id": "r", "time": now - 50, "prompt_tokens": 10, "reused": 0,
             "output_tokens": 600, "decode_ms": 6000, "finish": "stop"},
        ], {"r": 9})
        sp2 = {x["model"]: x for x in usage.get_stats("day").get("speeds", [])}
        report("usage ledger: the slot path unions every run in the window",
               sp2.get("m-test2", {}).get("multi_requests") == 3
               and sp2.get("m-test2", {}).get("solo_requests") == 0
               and abs(sp2.get("m-test2", {}).get("tps", 0) - 900 / 21) < 0.3,
               f"speeds={sp2}")
        # the window is per path: the GEN figure covers the model's newest 1000
        # GEN uses, not the newest 1000 uses of the model — 1500 solo uses 20 s
        # apart (no overlap), the oldest 500 emitting only 10 tokens: windowed
        # (newest 1000 × 100 tok / 1000 s) = 100 t/s, unwindowed it would be
        # (1000·100 + 500·10) / 1500 s = 70 t/s
        base = now - 40000
        usage._record_requests("m-win", [
            {"id": f"w{i}", "time": base + i * 20.0, "prompt_tokens": 10,
             "reused": 0, "output_tokens": 10 if i < 500 else 100,
             "decode_ms": 1000, "finish": "stop"}
            for i in range(1500)])
        spw = {x["model"]: x for x in usage.get_stats("day").get("speeds", [])}
        report("usage ledger: each path keeps its own window of the last 1000 uses",
               spw.get("m-win", {}).get("solo_requests") == 1000
               and spw.get("m-win", {}).get("multi_requests") == 0
               and spw.get("m-win", {}).get("requests") == 1000
               and abs(spw.get("m-win", {}).get("tps_stream", 0) - 100) < 0.3,
               f"m-win={spw.get('m-win')}")
        # the inactive marker: `active` is decided by the starter list, so the
        # check patches the map instead of depending on the host's Strata dir
        orig_par = usage._parallel_map
        usage._parallel_map = lambda: {"swift-1.5-iq3_s": 1}
        try:
            usage._record_requests("swift-1.5-iq3_s", [
                {"id": "s1", "time": now - 10, "prompt_tokens": 10, "reused": 0,
                 "output_tokens": 10, "decode_ms": 1000, "finish": "stop"},
            ])
            d3 = usage.get_stats("day")
            act = {r["model"]: r.get("active") for r in d3["by_model"]}
            report("usage ledger: active=false for a model outside the starter list",
                   act.get("m-test") is False and act.get("swift-1.5-iq3_s") is True,
                   f"active={act}")
            act_sp = {x["model"]: x.get("active") for x in d3.get("speeds", [])}
            report("usage ledger: speeds carry the same active flag",
                   all(isinstance(v, bool) for v in act_sp.values())
                   and act_sp.get("m-win") is False and act_sp.get("swift-1.5-iq3_s") is True,
                   f"speeds={d3.get('speeds')}")
        finally:
            usage._parallel_map = orig_par
        # the hour rollups must mirror the raw journal (they are what get_stats reads)
        with usage._db_lock, usage._db() as con:
            raw = con.execute("SELECT COUNT(*), SUM(output_tokens), SUM(prompt_tokens)"
                              " FROM requests").fetchone()
            agg = con.execute("SELECT SUM(requests), SUM(output), SUM(prompt)"
                              " FROM agg_hour").fetchone()
            agg_m = con.execute("SELECT SUM(requests), SUM(output) FROM agg_model").fetchone()
        report("usage ledger: hour rollups mirror the raw journal",
               tuple(agg) == raw and tuple(agg_m) == raw[0:1] + raw[1:2],
               f"raw={raw} agg_hour={agg} agg_model={agg_m}")
        usage.reset("m-test2")
        usage.reset("m-test")  # per-model resets rebuild the rollups
        usage.reset("m-win")
        usage.reset("swift-1.5-iq3_s")
        d2 = usage.get_stats("all")
        report("usage ledger: per-model reset clears the rollups",
               d2["totals"]["requests"] == 0 and d2["by_model"] == []
               and not any(x["model"] == "m-test" for x in d2.get("speeds", [])),
               f"totals={d2['totals']['requests']} models={len(d2['by_model'])}")


def check_progress_mirror():
    """comfy.poll_progress_file must fold the custom node's mirror file into
    the progress state: ComfyUI addresses execution events to the prompt's
    submitter only, so the mirror (deploy/comfyui-progress-node) is the only
    step-progress source rig-web has. In-process, on a temp file."""
    sys.path.insert(0, str(SERVER_DIR))
    import comfy
    with tempfile.TemporaryDirectory() as td:
        path = os.path.join(td, "progress.json")
        old = (comfy._PROGRESS_FILE, comfy._mirror_mtime_ns, comfy._mirror_seq)
        comfy._PROGRESS_FILE = path

        def write(seq, typ, data):
            with open(path, "w", encoding="utf-8") as f:
                json.dump({"seq": seq, "type": typ, "data": data}, f)
            time.sleep(0.005)  # the mtime guard must see a newer file

        try:
            write(1, "execution_start", {"prompt_id": "p1"})
            comfy.poll_progress_file()
            snap = comfy.progress_snapshot()
            report("progress mirror folds execution_start",
                   snap["state"] == "running" and snap["prompt_id"] == "p1",
                   f"state={snap}")
            write(2, "progress", {"value": 5, "max": 20, "node": "7"})
            comfy.poll_progress_file()
            snap = comfy.progress_snapshot()
            report("progress mirror folds step progress",
                   snap["pct"] == 25 and snap["value"] == 5 and snap["max"] == 20,
                   f"state={snap}")
            # 0.48 replaced `progress` with the combined `progress_state`
            write(3, "progress_state",
                  {"prompt_id": "p1",
                   "nodes": {"7": {"value": 5, "max": 20},
                             "9": {"value": 3, "max": 10}}})
            comfy.poll_progress_file()
            snap = comfy.progress_snapshot()
            report("progress mirror folds progress_state (nodes summed)",
                   snap["value"] == 8 and snap["max"] == 30 and snap["pct"] == 27
                   and snap["prompt_id"] == "p1",
                   f"state={snap}")
            # the stage: the node's class through the per-prompt map that
            # status() keeps from the queue's prompt graphs
            with comfy._nodes_lock:
                comfy._NODE_CLASSES["p1"] = {"76:3": "KSampler",
                                             "76:37": "UNETLoader"}
            write(4, "executing", {"node": "76:37", "prompt_id": "p1"})
            comfy.poll_progress_file()
            snap = comfy.progress_snapshot()
            report("progress snapshot carries the node's class (stage)",
                   snap["node_class"] == "UNETLoader", f"state={snap}")
            # the writer process restarted: its counter began again, and a
            # high-water mark from the old process would ignore every event
            # of the new run
            write(2, "executing", {"node": "76:8", "prompt_id": "p2"})
            comfy.poll_progress_file()
            snap = comfy.progress_snapshot()
            report("progress mirror accepts a restarted writer (seq reset)",
                   snap["state"] == "running" and snap["node"] == "76:8"
                   and snap["prompt_id"] == "p2",
                   f"state={snap}")
            write(5, "execution_success", {})
            comfy.poll_progress_file()
            report("progress mirror folds execution_success into idle",
                   comfy.progress_snapshot()["state"] == "idle")
            # the stage log: a class change closes the previous interval, a
            # terminal event the last one; stage_times() quotes the merges,
            # keyed per model (the run's model rides along)
            with comfy._nodes_lock:
                comfy._NODE_CLASSES["p3"] = {"76:37": "UNETLoader",
                                             "76:3": "KSampler"}
                comfy._RUN_MODELS["p3"] = "qwenimage.safetensors"
            write(6, "execution_start", {"prompt_id": "p3"})
            comfy.poll_progress_file()
            write(7, "executing", {"node": "76:37", "prompt_id": "p3"})
            comfy.poll_progress_file()
            time.sleep(0.05)
            write(8, "executing", {"node": "76:3", "prompt_id": "p3"})
            comfy.poll_progress_file()
            time.sleep(0.05)
            write(9, "execution_success", {"prompt_id": "p3"})
            comfy.poll_progress_file()
            times = {t["stage"]: t for t in comfy.stage_times()}
            report("stage log times each operation",
                   {"UNETLoader", "KSampler"} <= set(times)
                   and all(t["runs"] >= 1
                           and t["model"] == "qwenimage.safetensors"
                           for t in times.values()),
                   f"times={times}")
            # the rows list in the order the engine ran the stages
            order = [t["stage"] for t in comfy.stage_times()]
            report("stage rows list in execution order",
                   order.index("UNETLoader") < order.index("KSampler"),
                   f"order={order}")
            # ring format (the node mirrors the last N events, not just the
            # newest): a batch drains in one poll — ring members at or below
            # the high-water mark are skipped, the state converges on the
            # newest event of the ring
            with open(path, "w", encoding="utf-8") as f:
                json.dump({"seq": 12, "events": [
                    {"seq": 5, "type": "executing",
                     "data": {"node": "76:1", "prompt_id": "p1"}},
                    {"seq": 10, "type": "execution_start",
                     "data": {"prompt_id": "p4"}},
                    {"seq": 11, "type": "executing",
                     "data": {"node": "76:9", "prompt_id": "p4"}},
                    {"seq": 12, "type": "progress",
                     "data": {"value": 5, "max": 10, "node": "76:9",
                              "prompt_id": "p4"}},
                ]}, f)
            time.sleep(0.005)  # the mtime guard must see a newer file
            comfy.poll_progress_file()
            snap = comfy.progress_snapshot()
            report("mirror ring drains a batch, state on the newest event",
                   snap["state"] == "running" and snap["node"] == "76:9"
                   and snap["pct"] == 50 and snap["prompt_id"] == "p4",
                   f"state={snap}")
            # a batch with two class transitions logs BOTH stages: every
            # event is folded with its own timestamp, a loader that finishes
            # between two poll ticks included. The batch must arrive as one
            # ring file (the single-event writer below replaces the file, so
            # it can never carry a batch); the durations must come from the
            # events' own ts, not the poll's clock — the two events are half
            # a second apart on paper and arrive in the same tick.
            with comfy._nodes_lock:
                comfy._NODE_CLASSES["p5"] = {"76:37": "UNETLoader",
                                             "76:3": "KSampler"}
            t0 = time.time()
            with open(path, "w", encoding="utf-8") as f:
                json.dump({"seq": 14, "events": [
                    {"seq": 13, "type": "executing", "ts": t0,
                     "data": {"node": "76:37", "prompt_id": "p5"}},
                    {"seq": 14, "type": "executing", "ts": t0 + 0.5,
                     "data": {"node": "76:3", "prompt_id": "p5"}},
                ]}, f)
            time.sleep(0.005)  # the mtime guard must see a newer file
            comfy.poll_progress_file()
            write(15, "execution_success", {"prompt_id": "p5"})
            comfy.poll_progress_file()
            rows5 = {(t["model"], t["stage"]): t for t in comfy.stage_times()}
            report("stage batch logs every transition, not just the last",
                   rows5.get(("—", "UNETLoader"), {}).get("runs", 0) >= 1
                   and rows5.get(("—", "KSampler"), {}).get("runs", 0) >= 1
                   and rows5.get(("—", "UNETLoader"), {})
                   .get("avg_sec", 0) >= 0.4,
                   f"rows={ {k: (v['runs'], v['avg_sec']) for k, v in rows5.items()} }")
            # flush_stages() persists the focused model under the same
            # `global` declaration as the stage aggregates: reading
            # _LAST_MODEL_SAVED without it raises UnboundLocalError on every
            # status() poll once a run has been seen. The journal calls are
            # faked: the check is the scoping, not sqlite.
            from collectors import usage as usage_mod
            meta_box: dict = {}
            stage_box: list = []
            usage_names = ("load_comfy_stage_times", "load_meta",
                           "save_comfy_stage_times", "save_meta")
            old_usage = {n: getattr(usage_mod, n) for n in usage_names}
            old_state = (comfy._LAST_MODEL, comfy._LAST_MODEL_SAVED,
                         comfy._STAGE_LOADED, comfy._STAGE_BASE,
                         comfy._STAGE_SAVED)
            usage_mod.load_comfy_stage_times = lambda: []
            usage_mod.load_meta = lambda key: meta_box.get(key)
            usage_mod.save_comfy_stage_times = lambda rows: stage_box.extend(rows)
            usage_mod.save_meta = lambda key, value: meta_box.update({key: value})
            comfy._LAST_MODEL = "qwenimage.safetensors"
            comfy._LAST_MODEL_SAVED = None
            comfy._STAGE_LOADED = False
            comfy._STAGE_BASE = {}
            comfy._STAGE_SAVED = []
            try:
                comfy.flush_stages()
                report("flush_stages persists the focused model (no scoping error)",
                       meta_box.get("comfy_last_model") == "qwenimage.safetensors"
                       and comfy._LAST_MODEL_SAVED == "qwenimage.safetensors",
                       f"meta={meta_box}")
            except Exception as exc:
                report("flush_stages persists the focused model (no scoping error)",
                       False, repr(exc))
            finally:
                for n, fn in old_usage.items():
                    setattr(usage_mod, n, fn)
                (comfy._LAST_MODEL, comfy._LAST_MODEL_SAVED,
                 comfy._STAGE_LOADED, comfy._STAGE_BASE,
                 comfy._STAGE_SAVED) = old_state
        finally:
            (comfy._PROGRESS_FILE, comfy._mirror_mtime_ns,
             comfy._mirror_seq) = old
            with comfy._nodes_lock:
                comfy._NODE_CLASSES.clear()
                comfy._RUN_MODELS.clear()
            comfy._PROMPT_SEEN.clear()
            comfy._STAGE_OPEN.clear()
            comfy._STAGE_LOG.clear()


def check_stage_window():
    """The stage estimates average a rolling window of the last ≤25
    durations (the "N×" badge keeps counting every measurement ever seen);
    a legacy aggregate seeds the window with its lifetime average;
    reset_stage_times wipes one model or all, journal included. In-process on
    a throwaway db, the real journal functions."""
    import comfy
    old_state = (comfy._STAGE_BASE, comfy._STAGE_LOADED, comfy._STAGE_SAVED,
                 comfy._LAST_MODEL, comfy._LAST_MODEL_SAVED)
    comfy._STAGE_BASE, comfy._STAGE_LOADED = {}, False
    comfy._STAGE_SAVED = []
    comfy._STAGE_LOG.clear()
    try:
        # usage_sandbox redirects config.DATA_DIR / USAGE_DB / STRATA_DIR at
        # a temp dir (STRATA_DIR nonexistent so the starter scan never
        # touches the host's ~/Strata). comfy.py lazily imports the real
        # collectors.usage, which reads config.USAGE_DB dynamically, so the
        # comfy stage calls and the usage reads below share one database.
        with usage_sandbox("/nonexistent-rig-web-smoke") as (usage, _root):
            now = time.time()
            # 30 runs of one stage: the window keeps the last 25, "runs" 30
            for i in range(1, 31):
                comfy._STAGE_LOG.append({"prompt_id": f"w{i}", "model": "m1",
                                         "stage": "KSampler",
                                         "start": now + i, "end": now + i,
                                         "dur": float(i)})
            comfy._STAGE_LOG.append({"prompt_id": "v1", "model": "m2",
                                     "stage": "VAEDecode",
                                     "start": now, "end": now, "dur": 1.0})
            comfy._STAGE_LOG.append({"prompt_id": "v2", "model": "m2",
                                     "stage": "VAEDecode",
                                     "start": now, "end": now, "dur": 3.0})
            comfy.flush_stages()
            rows = {(r["model"], r["stage"]): r
                    for r in usage.load_comfy_stage_times()}
            k = rows.get(("m1", "KSampler"), {})
            report("stage window caps at 25, runs counts every measurement",
                   k.get("runs") == 30 and len(k.get("samples") or []) == 25,
                   f"runs={k.get('runs')} samples={len(k.get('samples') or [])}")
            st = {(r["model"], r["stage"]): r for r in comfy.stage_times()}
            avg1 = st.get(("m1", "KSampler"), {}).get("avg_sec")
            avg2 = st.get(("m2", "VAEDecode"), {}).get("avg_sec")
            report("stage estimate averages the window, not the lifetime",
                   avg1 is not None and abs(avg1 - 18.0) < 0.05   # mean of 6..30
                   and avg2 is not None and abs(avg2 - 2.0) < 0.05,
                   f"avg={ {kk: v['avg_sec'] for kk, v in st.items()} }")
            # a legacy aggregate (no per-run samples) seeds with its average
            seed = comfy._stage_base_from_rows([
                {"model": "mL", "stage": "KSampler", "runs": 4,
                 "total_sec": 40.0, "last_sec": 11.0, "first": 5.0,
                 "samples": None}])
            report("legacy aggregate seeds the window with its average",
                   seed[("mL", "KSampler")]["samples"] == [10.0],
                   f"seed={seed[('mL', 'KSampler')]}")
            # reset of one model spares the others, journal included
            comfy._STAGE_BASE, comfy._STAGE_LOADED = {}, False
            comfy._STAGE_SAVED = []
            comfy.flush_stages()   # lazy-load the journal the flush above wrote
            comfy.reset_stage_times("m2")
            left = {(r["model"], r["stage"]) for r in usage.load_comfy_stage_times()}
            report("stage reset wipes one model, journal included",
                   ("m1", "KSampler") in left
                   and not any(m == "m2" for m, _ in left)
                   and not any(kk[0] == "m2" for kk in comfy._STAGE_BASE),
                   f"left={sorted(left)}")
            comfy.reset_stage_times(None)
            report("stage reset without a model clears everything",
                   not usage.load_comfy_stage_times()
                   and not comfy.stage_times() and not comfy._STAGE_BASE,
                   f"base={comfy._STAGE_BASE}")
    finally:
        (comfy._STAGE_BASE, comfy._STAGE_LOADED, comfy._STAGE_SAVED,
         comfy._LAST_MODEL, comfy._LAST_MODEL_SAVED) = old_state
        comfy._STAGE_LOG.clear()


def check_engine_offtick():
    """The hub tick must never do engine I/O inline: the /v1/models poll
    lives on its own thread, so a silent engine (model load) cannot stall
    the 2 Hz cadence. In-process: warm both caches, hang the poller, and
    collect() must still return instantly from the cache."""
    sys.path.insert(0, str(SERVER_DIR))
    import config
    import collectors.strata as cs
    orig = (config.FAKE, dict(cs._ENGINE_CACHE), dict(cs._MONITOR_CACHE),
            cs._poll_engine_fresh)
    try:
        config.FAKE = ""   # the fake branch answers without any cache
        cs._poll_engine_fresh = lambda: (time.sleep(2.0), {
            "up": False, "known": True, "reason": "timeout", "model_id": "",
            "state": "down", "context": 0, "parallel": 0,
            "port": config.ENGINE_PORT})[1]
        cs._ENGINE_CACHE.update(
            ts=time.monotonic(),
            data=orig[1].get("data") or {
                "up": True, "known": True, "reason": "ok", "model_id": "m",
                "state": "loaded", "context": 8192, "parallel": 2,
                "port": config.ENGINE_PORT})
        # not cold (stamp set) but payload-less: the monitor read stays
        # cache-only and None, exactly like a stale telemetry worker
        cs._MONITOR_CACHE.update(ts=time.monotonic(), data=None, live=None)
        t0 = time.monotonic()
        blk = cs.collect()["strata"]
        dt = time.monotonic() - t0
        # the threshold stays far below the 2 s inline-poll hang the check
        # exists for, but is loose enough not to trip on a loaded box
        report("hub tick takes the engine block from the cache, no inline HTTP",
               dt < 0.5 and isinstance(blk.get("engine"), dict),
               f"dt={dt * 1000:.1f} ms engine={blk.get('engine')}")
        # the loading guard rides on every engine block (null when no load
        # is in flight): the UI's pending row is drawn from it, so the key
        # must never go missing — a degraded/fake block included
        report("engine block always carries the loading key",
               isinstance(blk.get("engine"), dict) and "loading" in blk["engine"],
               f"engine keys: {sorted((blk.get('engine') or {}).keys())}")
    finally:
        config.FAKE, cs._poll_engine_fresh = orig[0], orig[3]
        cs._ENGINE_CACHE.clear()
        cs._ENGINE_CACHE.update(orig[1])
        cs._MONITOR_CACHE.clear()
        cs._MONITOR_CACHE.update(orig[2])


def check_vpn():
    """VPN toggle guard: a throwaway instance pointing at an empty wg conf
    dir and an interface that does not exist there. The dashboard must
    see "not configured" (GET 200, configured=false — no button there), and
    an action against it must degrade to 502 {ok:false, error} like every
    other privileged failure — never a traceback, and never a wg-quick call
    aimed at the real wg0 (the iface here is smoke-none, the conf dir is
    empty; configured()'s sudo fallback only stats the missing path).
    """
    port = _free_port()
    base = f"http://127.0.0.1:{port}"
    data_dir = tempfile.mkdtemp(prefix="rigweb-smoke-vpn-")
    conf_dir = tempfile.mkdtemp(prefix="rigweb-smoke-vpn-conf-")
    stop_script = write_marker_stop(data_dir)
    env = _clean_env(_isolated_comfy_path(data_dir))
    env.update({
        "RIG_WEB_FAKE": "1",
        "RIG_WEB_HOST": "127.0.0.1",
        "RIG_WEB_PORT": str(port),
        "RIG_WEB_DATA_DIR": data_dir,
        "RIG_WEB_LOG_DIR": data_dir,
        "RIG_WEB_VPN_IFACE": "smoke-none",
        "RIG_WEB_VPN_CONF_DIR": conf_dir,
        "RIG_WEB_ENGINE_PORT": "9",  # never poll a real engine
        "RIG_WEB_STRATA_DIR": "/nonexistent-rig-web-smoke-vpn",
        "RIG_WEB_STOP_SCRIPT": str(stop_script),
        "RIG_WEB_GPU_BACKEND": "off",
        "RIG_WEB_POWER_ENABLED": "0",
    })
    proc = subprocess.Popen(
        [sys.executable, str(SERVER_DIR / "app.py")],
        cwd=str(SERVER_DIR), env=env,
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
    )
    try:
        wait_ready(proc, base=base)
        status, body = http("GET", "/api/vpn/status", base=base)
        report("vpn: GET /api/vpn/status -> 200 with configured=false",
               status == 200 and isinstance(body, dict)
               and body.get("configured") is False
               and body.get("iface") == "smoke-none",
               f"status={status} body={body}")
        status, body = http("POST", "/api/vpn/action", {"up": True}, base=base)
        report("vpn: action on unconfigured iface -> 502 {ok:false, error}",
               status == 502 and isinstance(body, dict)
               and body.get("ok") is False and bool(body.get("error")),
               f"status={status} body={body}")
    except Exception as exc:
        report("vpn: throwaway instance", False, repr(exc))
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
        shutil.rmtree(data_dir, ignore_errors=True)
        shutil.rmtree(conf_dir, ignore_errors=True)


def check_json_finite():
    """json.loads accepts NaN/Infinity literals, so every other check would
    pass on a body no browser can parse; scan the raw text of the endpoints
    the dashboard lives on."""
    bad = []
    for path in ("/api/state", "/api/models"):
        with urllib.request.urlopen(BASE + path, timeout=5) as resp:
            text = resp.read().decode()
        if re.search(r"(?<![A-Za-z_\"])(NaN|-?Infinity)(?![A-Za-z_\"])", text):
            bad.append(path)
    report("REST bodies free of NaN/Infinity literals", not bad,
           "non-finite literal in " + ", ".join(bad) if bad else "clean")


def main():
    # throwaway data dir for the server: the stats checks below PUT prices and
    # POST /api/stats/reset — without this they would write into (and wipe)
    # the repository's shared data/usage.db
    data_dir = tempfile.mkdtemp(prefix="rigweb-smoke-")
    # Hermeticity of the smoke process itself: check_state() and the other
    # checks build the collectors in this same process, and config reads
    # os.environ at import (the imports live inside the check functions, i.e.
    # after these lines). Without forcing this, a direct smoke.py run without
    # an environment would poll the real engine on 8080, look at the real
    # ~/Strata and write into the repository data/. The child app.py process
    # is not affected: _clean_env() strips RIG_WEB_* and passes it its own
    # set below.
    os.environ["RIG_WEB_FAKE"] = "1"
    os.environ["RIG_WEB_GPU_BACKEND"] = "off"
    os.environ["RIG_WEB_STRATA_DIR"] = "/nonexistent-rig-web-smoke"
    os.environ["RIG_WEB_DATA_DIR"] = data_dir
    os.environ["RIGWEB_COMFY_PROGRESS"] = _isolated_comfy_path(data_dir)
    if _isolated():
        os.environ["RIG_WEB_TERM_ENABLED"] = "0"
        os.environ["RIG_WEB_POWER_ENABLED"] = "0"
    stop_script = write_marker_stop(data_dir)
    env = _clean_env(os.environ["RIGWEB_COMFY_PROGRESS"])
    env.update({"RIG_WEB_FAKE": "1", "RIG_WEB_PORT": str(PORT),
                "RIG_WEB_HOST": "127.0.0.1",
                "RIG_WEB_DATA_DIR": data_dir,
                "RIG_WEB_LOG_DIR": data_dir,
                "RIG_WEB_STOP_SCRIPT": str(stop_script),
                "RIG_WEB_GPU_BACKEND": "off"})
    # force a nonexistent Strata dir so the built-in fake list is deterministic
    env["RIG_WEB_STRATA_DIR"] = "/nonexistent-rig-web-smoke"
    if _isolated():
        env["RIG_WEB_TERM_ENABLED"] = "0"
        env["RIG_WEB_POWER_ENABLED"] = "0"
    proc = subprocess.Popen(
        [sys.executable, str(SERVER_DIR / "app.py")],
        cwd=str(SERVER_DIR), env=env,
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
    )
    try:
        wait_ready(proc)
        check_state()
        check_json_finite()
        check_models()
        check_starter_parser()
        check_start_stop()
        check_history()
        check_compact_nulls()
        check_power()
        if _isolated():
            report("terminal registry checks skipped (isolated smoke)", True)
        else:
            check_term_registry()
        check_stats()
        check_settings()
        check_write_protection()
        check_usage_ledger()
        check_sse()
        check_root()
        check_model_settings()
        check_comfy()
        check_progress_mirror()
        check_stage_window()
        # last: these start throwaway app instances of their own
        check_engine_down()
        check_engine_offtick()
        if _isolated():
            report("vpn checks skipped (isolated smoke)", True)
        else:
            check_vpn()
    except Exception as exc:
        report("smoke run", False, repr(exc))
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
        shutil.rmtree(data_dir, ignore_errors=True)
    print(f"\n{PASSED} passed, {FAILED} failed")
    sys.exit(1 if FAILED else 0)


if __name__ == "__main__":
    main()
