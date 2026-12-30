#!/usr/bin/env bash
# check.sh — workstation integration check: release gates (scripts/gates.sh:
# QA suite + smoke + frontend unit tests) + backend in fake mode + all
# endpoints + SSE + frontend build, plus deploy.sh guard tests, rsync excludes
# (deploy/rsync-excludes.txt), bash -n/shellcheck.
# SC2317: cleanup is called via trap, shellcheck cannot see it.
# shellcheck disable=SC2317
set -euo pipefail
cd "$(dirname "$0")/.." || exit 1

FAIL=0
ok()  { printf "CHECK OK   %s\n" "$1"; }
bad() { printf "CHECK FAIL %s\n" "$1"; FAIL=1; }

if [ ! -f server/app.py ]; then bad "server/app.py not found"; exit 1; fi

# venv: the single bootstrap is scripts/ensure-venv.sh (the Makefile calls the
# same script; the rebuild criteria live in the venv stamp files — the
# interpreter signature (.rigweb-python) and the requirements.txt content hash
# (.rigweb-requirements))
PY=server/.venv/bin/python
if ! bash scripts/ensure-venv.sh; then
  bad "server/.venv (scripts/ensure-venv.sh)"
  exit 1
fi
[ -x "$PY" ] || { bad "no python in server/.venv"; exit 1; }

CHECK_DATA=$(mktemp -d)
BPID=
cleanup() {
  if [ -n "${BPID:-}" ]; then
    kill "$BPID" 2>/dev/null || true
    wait "$BPID" 2>/dev/null || true
  fi
  rm -rf "$CHECK_DATA"
}
trap cleanup EXIT

# ---------------------------------------------------------------- shell syntax
for f in deploy/deploy.sh scripts/check.sh scripts/deploy-conf.sh \
         scripts/ensure-venv.sh scripts/gates.sh scripts/relay_e2e.sh \
         scripts/deps-check.sh; do
  if bash -n "$f"; then ok "bash -n $f"; else bad "bash -n $f"; fi
done
if command -v shellcheck >/dev/null 2>&1; then
  if shellcheck -x deploy/deploy.sh scripts/check.sh scripts/deploy-conf.sh \
     scripts/ensure-venv.sh scripts/gates.sh scripts/relay_e2e.sh \
     scripts/deps-check.sh; then
    ok "shellcheck"
  else
    bad "shellcheck"
  fi
else
  echo "CHECK NOTE shellcheck not found — skipping (not an error)"
fi

# ------------------------------------------------- deploy RIG_DIR guard tests
# All checks run through --check with the local realpath and deploy.conf
# disabled: no real ssh/rsync/deploy is needed.
# _DEPLOY_CHECK_HOME replaces RIG_HOME for one dedicated check (symlink):
# see the comment at the test itself.
_deploy_check() {
  env RIG_DEPLOY_CONF= RIG_CHECK_LOCAL=1 RIG_HOST=localhost \
    RIG_USER=rigweb-check RIG_HOME="${_DEPLOY_CHECK_HOME:-/home/rigweb-check}" \
    RIG_WEB_PORT=8090 RIG_DIR="$1" \
    RIG_STRATA_DIR="${_DEPLOY_CHECK_STRATA_DIR:-}" \
    COMFY_DIR="${_DEPLOY_CHECK_COMFY_DIR:-}" \
    bash deploy/deploy.sh --check
}

_expect_guard_fail() {
  local name=$1 dir=$2 reason=${3:-} out rc
  if out=$(_deploy_check "$dir" 2>&1); then rc=0; else rc=$?; fi
  if [ "$rc" -ne 0 ] && printf '%s' "$out" | grep -q 'FAIL:' \
     && { [ -z "$reason" ] || printf '%s' "$out" | grep -qF "$reason"; }; then
    ok "deploy guard: $name"
  else
    bad "deploy guard: $name (rc=$rc, out=$out)"
  fi
}

if out=$(_deploy_check /home/rigweb-check/rig-web 2>&1); then
  if grep -qx '/home/rigweb-check/rig-web' <<<"$out"; then
    ok "deploy --check: canonical path"
  else
    bad "deploy --check: unexpected output: $out"
  fi
else
  bad "deploy --check: safe RIG_DIR rejected: $out"
fi
_expect_guard_fail "relative Strata" "Strata"
_expect_guard_fail "relative ." "."
_expect_guard_fail ".. segment" "/home/rigweb-check/rig-web/../Strata"
_expect_guard_fail "space" "/home/rigweb-check/rig web"
_expect_guard_fail "tab" $'/home/rigweb-check/rig\tweb'
_expect_guard_fail "root /" "/"
_expect_guard_fail "/home" "/home"
_expect_guard_fail "/home/<user>" "/home/rigweb-check"
_expect_guard_fail "Strata child" "/home/rigweb-check/Strata/child"
_expect_guard_fail "system /etc" "/etc/rig-web"
# symlink to Strata: both the target and the link itself live inside
# $_guard_home, and RIG_HOME is replaced with $_guard_home for this check.
# The point: the link path itself sits under /tmp (a system prefix), so if
# realpath -m did NOT resolve the symlink, the rejection reason would be
# "system prefix /tmp". Requiring the "Strata directory" reason in the output
# proves the symlink is really resolved and the path is reduced to the Strata
# directory (the Strata check in _forbidden_reason runs before the system
# prefixes).
_guard_home=$CHECK_DATA/guard-home
mkdir -p "$_guard_home/Strata"
_guard_link=$CHECK_DATA/rigweb-strata-link
if ln -s "$_guard_home/Strata" "$_guard_link" 2>/dev/null; then
  _DEPLOY_CHECK_HOME=$_guard_home
  _expect_guard_fail "symlink to Strata" "$_guard_link" "Strata directory"
  _DEPLOY_CHECK_HOME=
else
  bad "deploy guard: could not create the symlink for the check"
fi
# A non-default Strata checkout (RIG_WEB_STRATA_DIR mirrors it through
# RIG_STRATA_DIR) must be protected the same way as $RIG_HOME/Strata.
_DEPLOY_CHECK_STRATA_DIR=$CHECK_DATA/custom-strata
mkdir -p "$_DEPLOY_CHECK_STRATA_DIR"
_expect_guard_fail "custom Strata child" \
  "$_DEPLOY_CHECK_STRATA_DIR/child" "Strata directory"
_expect_guard_fail "custom Strata itself" \
  "$_DEPLOY_CHECK_STRATA_DIR" "Strata directory"
_DEPLOY_CHECK_STRATA_DIR=
# Reverse containment: RIG_DIR is the rsync --delete target, so a Strata tree
# inside it would be wiped even though RIG_DIR itself is outside Strata.
_DEPLOY_CHECK_STRATA_DIR=/home/rigweb-check/rig-web/Strata
_expect_guard_fail "Strata inside RIG_DIR" \
  "/home/rigweb-check/rig-web" "contains the Strata directory"
_DEPLOY_CHECK_STRATA_DIR=
# COMFY_DIR: absolute, canonical, and disjoint from RIG_DIR in both directions.
_DEPLOY_CHECK_COMFY_DIR=relative-comfy
_expect_guard_fail "relative COMFY_DIR" \
  "/home/rigweb-check/rig-web" "COMFY_DIR"
_DEPLOY_CHECK_COMFY_DIR=
_DEPLOY_CHECK_COMFY_DIR=/home/rigweb-check/rig-web/ComfyUI
_expect_guard_fail "COMFY_DIR inside RIG_DIR" \
  "/home/rigweb-check/rig-web" "COMFY_DIR"
_DEPLOY_CHECK_COMFY_DIR=
_DEPLOY_CHECK_COMFY_DIR=/home/rigweb-check
_expect_guard_fail "RIG_DIR inside COMFY_DIR" \
  "/home/rigweb-check/rig-web" "COMFY_DIR"
_DEPLOY_CHECK_COMFY_DIR=
if out=$(_DEPLOY_CHECK_COMFY_DIR=/home/rigweb-check/ComfyUI \
    _deploy_check /home/rigweb-check/rig-web 2>&1); then
  ok "deploy guard: sibling COMFY_DIR accepted"
else
  bad "deploy guard: sibling COMFY_DIR rejected: $out"
fi

# ------------------------------------------------------- rsync exclude tests
# The exclude patterns have a single source, deploy/rsync-excludes.txt — this
# test reads the same file deploy.sh hands to rsync --exclude-from, so check
# and deploy cannot drift apart. It validates a dry-run plan and an actual
# copy: root-anchored patterns must not carry top-level dirs, same-named
# nested dirs must survive; unanchored patterns exclude at any depth.
if ! command -v rsync >/dev/null 2>&1; then
  bad "rsync not found — make check requires rsync (deploy exclude validation)"
else
  _rs=$CHECK_DATA/rsync-src
  _rd=$CHECK_DATA/rsync-dst
  mkdir -p "$_rs/data" "$_rs/data-fake" "$_rs/.dev-data" "$_rs/.dev-data2" \
    "$_rs/server/data" "$_rs/sub/.dev-data" "$_rs/sub/.dev-data2" \
    "$_rs/nested/data-fake" \
    "$_rs/.git" "$_rs/node_modules" "$_rs/.venv" "$_rs/.venv.new" \
    "$_rs/.venv.old" "$_rs/__pycache__" \
    "$_rs/sub/__pycache__" "$_rs/deploy" "$_rs/nested/deploy" \
    "$_rs/nested" \
    "$_rs/keep" "$_rd"
  printf x > "$_rs/data/top.txt"
  printf x > "$_rs/data-fake/top.txt"
  printf x > "$_rs/.dev-data/top.txt"
  printf x > "$_rs/.dev-data2/top.txt"
  printf x > "$_rs/server/data/keep.txt"
  printf x > "$_rs/sub/.dev-data/keep.txt"
  printf x > "$_rs/sub/.dev-data2/keep.txt"
  printf x > "$_rs/nested/data-fake/keep.txt"
  printf x > "$_rs/.git/config"
  printf x > "$_rs/node_modules/pkg.js"
  printf x > "$_rs/.venv/pyvenv.cfg"
  printf x > "$_rs/.venv.new/pyvenv.cfg"
  printf x > "$_rs/.venv.old/pyvenv.cfg"
  printf x > "$_rs/__pycache__/mod.pyc"
  printf x > "$_rs/sub/__pycache__/mod.pyc"
  printf x > "$_rs/app.log"
  printf x > "$_rs/.env"
  printf x > "$_rs/nested/.env"
  printf x > "$_rs/deploy/deploy.conf"
  printf x > "$_rs/deploy/deploy.sh"
  printf x > "$_rs/nested/deploy/deploy.conf"
  printf x > "$_rs/keep/root.txt"

  # The patterns are read from THE SAME file deploy.sh uses.
  _rs_excludes=()
  while IFS= read -r _line || [ -n "$_line" ]; do
    case "$_line" in ''|'#'*) continue ;; esac
    _rs_excludes+=(--exclude "$_line")
  done < deploy/rsync-excludes.txt
  if [ "${#_rs_excludes[@]}" -eq 0 ]; then
    bad "deploy/rsync-excludes.txt is empty — nothing to validate"
  fi

  if _plan=$(rsync -ain --delete "${_rs_excludes[@]}" "$_rs/" "$_rd/" 2>&1); then
    if printf '%s\n' "$_plan" | grep -Eq '(^| )(data|data-fake|\.dev-data|\.dev-data2)/'; then
      bad "rsync dry-run: a top-level data dir reached the plan"
    else
      ok "rsync dry-run: /data/, /data-fake/, /.dev-data/, /.dev-data2/ excluded"
    fi
    if printf '%s\n' "$_plan" | grep -Fq 'server/data/keep.txt' \
       && printf '%s\n' "$_plan" | grep -Fq 'sub/.dev-data/keep.txt' \
       && printf '%s\n' "$_plan" | grep -Fq 'sub/.dev-data2/keep.txt' \
       && printf '%s\n' "$_plan" | grep -Fq 'nested/data-fake/keep.txt'; then
      ok "rsync dry-run: nested same-named dirs are not excluded"
    else
      bad "rsync dry-run: anchored exclude ate a nested dir"
    fi
  else
    bad "rsync dry-run: $_plan"
  fi

  # The actual copy verifies every pattern took effect: a pattern without a
  # leading / matches the END of ANY path (deploy/deploy.conf cuts itself out
  # of nested deploy/ dirs too), a pattern with a leading / matches only at
  # the transfer root (/data/ leaves server/data alone).
  if ! rsync -a --delete "${_rs_excludes[@]}" "$_rs/" "$_rd/"; then
    bad "rsync: the actual copy did not finish"
  fi
  _rs_ok=1
  for _p in data data-fake .dev-data .dev-data2 \
            .git node_modules .venv .venv.new .venv.old __pycache__ \
            sub/__pycache__ app.log .env nested/.env deploy/deploy.conf \
            nested/deploy/deploy.conf; do
    if [ -e "$_rd/$_p" ]; then
      bad "rsync: excluded path reached the copy: $_p"
      _rs_ok=0
    fi
  done
  for _p in server/data/keep.txt sub/.dev-data/keep.txt \
            sub/.dev-data2/keep.txt nested/data-fake/keep.txt \
            deploy/deploy.sh keep/root.txt; do
    if [ ! -e "$_rd/$_p" ]; then
      bad "rsync: required path missing from the copy: $_p"
      _rs_ok=0
    fi
  done
  if [ "$_rs_ok" = 1 ]; then
    ok "rsync: the copy matches deploy/rsync-excludes.txt (anchored + unanchored)"
  fi
fi

# ------------------------------------------------- release gates (QA + smoke)
# The single entry point is scripts/gates.sh (deploy.sh and make test call it
# too): QA suite + smoke in a hermetic env (temp data dir and ComfyUI progress
# mirror) + the frontend unit tests. A failure must produce bad + FAIL=1, not
# an instant exit: set -e does not fire inside an if condition.
if bash scripts/gates.sh; then
  ok "release gates (QA + smoke + frontend unit tests, scripts/gates.sh)"
else
  bad "release gates (QA + smoke + frontend unit tests, scripts/gates.sh)"
fi

# ------------------------------------------------------------- fake backend
# A free port via the bind-test (CHECK_PORT overrides the choice — needed for
# debugging). The bind-test itself is the shared _bootstrap.free_port (the
# single source for smoke.py and the QA suite); here it is only a wrapper for
# the shell call. The smoke port is picked inside scripts/gates.sh
# (SMOKE_PORT stays unset).
free_port() {
  "$PY" -c 'import sys
sys.path.insert(0, "server/tests")
from _bootstrap import free_port
print(free_port())'
}
PORT=${CHECK_PORT:-$(free_port)}
LOG=$CHECK_DATA/server.log

# RIG_WEB_STRATA_DIR points at a nonexistent dir: on a machine with a real
# ~/Strata the model list would come from foreign files and the check would
# stop being hermetic. RIG_WEB_BUILD=check verifies the build identity.
RIG_WEB_FAKE=1 RIG_WEB_HOST=127.0.0.1 RIG_WEB_PORT=$PORT \
RIG_WEB_DATA_DIR=$CHECK_DATA RIG_WEB_STRATA_DIR=/nonexistent-rig-web-check \
RIGWEB_COMFY_PROGRESS=$CHECK_DATA/comfy-progress.json \
RIG_WEB_BUILD=check \
  "$PY" server/app.py > "$LOG" 2>&1 &
BPID=$!

_ready=0
# Readiness budget 100×0.25 s = 25 s — a margin over the QA harness
# (harness.py) startup_timeout=20, otherwise a slow machine fails the startup
# spuriously.
for _ in $(seq 1 100); do
  if curl -sf -m 2 "http://127.0.0.1:$PORT/api/state" > /dev/null 2>&1; then
    _ready=1
    break
  fi
  if ! kill -0 "$BPID" 2>/dev/null; then break; fi
  sleep 0.25
done
if [ "$_ready" = 1 ]; then
  ok "fake backend is up"
else
  bad "fake backend did not start"
  tail -n 40 "$LOG" 2>/dev/null || true
  exit 1
fi

# GET /api/state — Python parses the JSON, the values are checked, not grep '"ok"'.
if state=$(curl -sf -m 5 "http://127.0.0.1:$PORT/api/state"); then
  if ! _state_report=$(printf '%s' "$state" | "$PY" -c '
import json
import math
import sys

try:
    data = json.load(sys.stdin)
except Exception as exc:
    print("FAIL\tJSON /api/state\t%s" % exc)
    raise SystemExit(0)
if not isinstance(data, dict):
    print("FAIL\tJSON /api/state\texpected an object")
    raise SystemExit(0)

checks = []
def check(name, cond, detail=""):
    checks.append((name, bool(cond), detail))

for key in ("ts", "cpu", "gpus", "mem", "disk", "net", "strata"):
    check("state." + key, key in data)

ts = data.get("ts")
check("state.ts is finite", isinstance(ts, (int, float)) and not isinstance(ts, bool)
      and math.isfinite(ts), repr(ts))
strata = data.get("strata")
check("state.strata is an object", isinstance(strata, dict))
engine = strata.get("engine") if isinstance(strata, dict) else None
check("strata.engine is an object", isinstance(engine, dict))
if isinstance(engine, dict):
    check("engine.up is True (fake)", engine.get("up") is True, repr(engine.get("up")))
    check("engine.known is True", engine.get("known") is True, repr(engine.get("known")))
check("state.build == check", data.get("build") == "check", repr(data.get("build")))

for name, passed, detail in checks:
    print(("OK" if passed else "FAIL") + "\t" + name + ("\t" + detail if detail else ""))
'); then
    _state_report=$'FAIL\tJSON /api/state\tPython could not parse the answer'
  fi
  while IFS=$'\t' read -r _st _name _detail; do
    case "$_st" in
      OK) ok "$_name" ;;
      FAIL) bad "$_name${_detail:+: $_detail}" ;;
    esac
  done <<< "$_state_report"
else
  bad "GET /api/state"
fi

# GET /api/models + start/stop in fake mode
models=$(curl -sf -m 5 "http://127.0.0.1:$PORT/api/models") || bad "GET /api/models"
first_id=
if [ -n "${models:-}" ]; then
  if first_id=$(printf '%s' "$models" | "$PY" -c '
import json
import sys

try:
    data = json.load(sys.stdin)
except Exception:
    raise SystemExit(1)
if not isinstance(data, dict) or not isinstance(data.get("items"), list):
    raise SystemExit(1)
if not isinstance(data.get("current"), str):
    raise SystemExit(1)
items = data["items"]
if not items or not isinstance(items[0], dict):
    raise SystemExit(1)
mid = items[0].get("id")
if not isinstance(mid, str) or not mid:
    raise SystemExit(1)
print(mid)
'); then
    ok "models: items[0].id = $first_id"
  else
    bad "models: no items[0].id"
  fi
else
  bad "models: empty answer"
fi

_action_check() {
  local name=$1 url=$2 expected_code=$3 outfile=$4 code
  if code=$(curl -sS -m 5 -X POST -o "$outfile" -w '%{http_code}' "$url"); then
    if _action_detail=$("$PY" -c '
import json
import sys

path, code, expected = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
try:
    with open(path, encoding="utf-8") as fh:
        data = json.load(fh)
except Exception as exc:
    print("not JSON: %s" % exc)
    raise SystemExit(1)
if not isinstance(data, dict) or data.get("ok") is not True:
    print("expected ok is True, got %r" % (data,))
    raise SystemExit(1)
if code != expected:
    print("HTTP %s, expected %s" % (code, expected))
    raise SystemExit(1)
' "$outfile" "$code" "$expected_code"); then
      ok "$name"
    else
      bad "$name${_action_detail:+: $_action_detail}"
    fi
  else
    bad "$name: curl"
  fi
}

if [ -n "${first_id:-}" ]; then
  _action_check "POST start: ok is True" \
    "http://127.0.0.1:$PORT/api/models/$first_id/start" 202 "$CHECK_DATA/start.json"
  _action_check "POST stop: ok is True" \
    "http://127.0.0.1:$PORT/api/models/$first_id/stop" 200 "$CHECK_DATA/stop.json"
fi

# SSE (the subscriber seed comes first: the snapshot is expected within the
# first 8 KB)
sse=$({ curl -s -m 4 -N "http://127.0.0.1:$PORT/api/events" || true; } | head -c 8000)
if printf '%s' "$sse" | grep -q "event: snapshot"; then
  ok "SSE snapshot"
else
  bad "SSE: no event: snapshot"
fi

# frontend
if [ -d web ]; then
  # npm ci also when package-lock.json is newer than node_modules — otherwise
  # a stale node_modules would pass the check after a lock change.
  if (cd web && if [ ! -d node_modules ] || [ package-lock.json -nt node_modules ]; then npm ci; fi && npm run build); then
    ok "web build"
  else
    bad "web build"
  fi
  if [ -f web/dist/index.html ]; then
    ok "dist/index.html"
  else
    bad "dist/index.html missing"
  fi
else
  bad "web/ directory not found"
fi

# QA, smoke and the frontend SSE channel tests run in scripts/gates.sh (the
# single gate entry point shared with deploy.sh and `make test`); smoke.py
# and web/tests/sse.test.mjs are mandatory there, so a missing file fails
# instead of silently degrading coverage.
kill "$BPID" 2>/dev/null || true
wait "$BPID" 2>/dev/null || true
BPID=

if [ $FAIL -ne 0 ]; then
  # the log lives in $CHECK_DATA and the trap deletes it — show the tail now
  # instead of leaving garbage in /tmp
  echo "== tail of $LOG"
  tail -n 40 "$LOG" 2>/dev/null || true
  echo "CHECK FAIL — there are failures (see above)"
else
  echo "CHECK OK — backend, frontend, QA suite, smoke, frontend unit tests, deploy guards and rsync excludes"
fi
exit "$FAIL"