#!/usr/bin/env python3
"""Smoke test for the rig-web backend in fake mode (no pytest).

Starts server/app.py on a separate port with RIG_WEB_FAKE=1 and checks every
endpoint over HTTP via urllib. Prints OK/FAIL per check; exit code 0 only if
all pass.
"""
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

SERVER_DIR = Path(__file__).resolve().parent.parent
PORT = int(os.environ.get("SMOKE_PORT", "18099"))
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


def http(method: str, path: str, body=None):
    url = BASE + path
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method,
                                 headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=5) as resp:
            return resp.status, json.loads(resp.read().decode())
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode())
        except Exception:
            return e.code, None


def wait_ready(proc, timeout=20.0):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if proc.poll() is not None:
            raise RuntimeError(f"server exited early with code {proc.returncode}")
        try:
            with urllib.request.urlopen(BASE + "/api/state", timeout=2) as r:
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
    cpu = body.get("cpu", {})
    report("cpu.load1/5/15 + cores_pct",
           all(k in cpu for k in ("load1", "load5", "load15", "cores_pct")))
    gpus = body.get("gpus", [])
    report("gpus: 2x V100 fake", len(gpus) == 2 and "V100" in str(gpus[0].get("name", "")),
           f"gpus={len(gpus)}")
    mem = body.get("mem", {})
    report("mem.total/used/avail/swap/hugepages",
           all(k in mem for k in ("total_gib", "used_gib", "avail_gib",
                                  "swap_used_gib", "hugepages_mib")))
    disk = body.get("disk", {})
    report("disk.read/write/io_pct/top",
           all(k in disk for k in ("read_mib_s", "write_mib_s", "io_pct", "top")))
    net = body.get("net", {})
    report("net.rx/tx_mib_s", "rx_mib_s" in net and "tx_mib_s" in net)
    st = body.get("strata", {})
    eng = st.get("engine", {})
    report("strata.engine.up=true (fake)", eng.get("up") is True)
    report("strata.monitor present or null", "monitor" in st)


def check_models():
    status, body = http("GET", "/api/models")
    report("GET /api/models -> 200", status == 200, f"status={status}")
    if status != 200 or not isinstance(body, dict):
        return
    items = body.get("items", [])
    report("models: 9 built-in items (fake, no Strata dir)", len(items) == 9,
           f"items={len(items)}")
    report("models.current == ''", body.get("current") == "")
    report("models: all running=false", all(not it.get("running") for it in items))
    ids = {it.get("id") for it in items}
    for want in ("qwen4-35b-a3b-ud-q4_k_xl-p16-256k", "hy4-flash-sq-96",
                 "swift-1.5-iq3_s", "qwen3.8-flash-next-unsloth-ud-q4_k_xl"):
        report(f"models contains '{want}'", want in ids)
    for it in items:
        for key in ("id", "name", "starter", "config", "context", "parallel", "running"):
            if key not in it:
                report(f"model item has '{key}'", False, f"id={it.get('id')}")
                break
        else:
            continue
        break
    else:
        report("model items have all contract fields", True)


def check_start_stop():
    mid = "qwen4-35b-a3b-ud-q4_k_xl-p16-256k"
    status, body = http("POST", f"/api/models/{mid}/start")
    report("POST start (fake) -> 202 {ok,fake}",
           status == 202 and body == {"ok": True, "fake": True},
           f"status={status} body={body}")
    status, body = http("POST", f"/api/models/{mid}/stop")
    report("POST stop (fake) -> 200 {ok,fake}",
           status == 200 and body == {"ok": True, "fake": True},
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


def check_stats():
    status, body = http("GET", "/api/stats?window=day")
    report("GET /api/stats?window=day -> 200", status == 200, f"status={status}")
    if status != 200 or not isinstance(body, dict):
        return
    for key in ("window", "bucket_sec", "totals", "buckets", "by_model", "prices"):
        report(f"stats has '{key}'", key in body)
    report("stats: day buckets are hourly", body.get("bucket_sec") == 3600)
    totals = body.get("totals", {})
    report("stats totals has cost/energy fields",
           all(k in totals for k in ("api_cost_usd", "api_cost_rub", "energy_wh", "energy_rub")))
    status, body = http("GET", "/api/stats?window=bogus")
    report("stats: unknown window falls back to week",
           status == 200 and isinstance(body, dict) and body.get("window") == "week")
    orig = http("GET", "/api/stats/prices")[1]
    status, body = http("PUT", "/api/stats/prices", {"price_in_usd": 0.42, "cached_factor": 2})
    report("PUT prices applies + clamps to 1.0",
           status == 200 and abs(body.get("price_in_usd", 0) - 0.42) < 1e-9
           and body.get("cached_factor") == 1.0, f"body={body}")
    http("PUT", "/api/stats/prices", orig)  # restore what the check read
    status, body = http("POST", "/api/stats/reset", {"model": "нет-такой-модели"})
    report("POST reset(model) -> ok, deletes only that model",
           status == 200 and body.get("ok") is True and body.get("model") == "нет-такой-модели"
           and body.get("deleted", {}).get("requests") == 0, f"body={body}")
    status, body = http("POST", "/api/stats/reset")
    report("POST /api/stats/reset -> ok+deleted",
           status == 200 and body.get("ok") is True and "deleted" in body, f"body={body}")


def check_root():
    try:
        with urllib.request.urlopen(BASE + "/", timeout=5) as resp:
            text = resp.read().decode("utf-8", "replace")
            report("GET / -> 200 (stub or built frontend)", resp.status == 200,
                   f"body[:40]={text[:40]!r}")
    except Exception as exc:
        report("GET /", False, repr(exc))


def main():
    env = dict(os.environ)
    env.update({"RIG_WEB_FAKE": "1", "RIG_WEB_PORT": str(PORT),
                "RIG_WEB_HOST": "127.0.0.1"})
    # force a nonexistent Strata dir so the built-in fake list is deterministic
    env["RIG_WEB_STRATA_DIR"] = "/nonexistent-rig-web-smoke"
    proc = subprocess.Popen(
        [sys.executable, str(SERVER_DIR / "app.py")],
        cwd=str(SERVER_DIR), env=env,
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
    )
    try:
        wait_ready(proc)
        check_state()
        check_models()
        check_start_stop()
        check_stats()
        check_sse()
        check_root()
    except Exception as exc:
        report("smoke run", False, repr(exc))
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
    print(f"\n{PASSED} passed, {FAILED} failed")
    sys.exit(1 if FAILED else 0)


if __name__ == "__main__":
    main()
