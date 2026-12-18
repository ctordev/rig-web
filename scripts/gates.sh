#!/usr/bin/env bash
# gates.sh — the single entry point of the release gates (QA suite, smoke and
# the frontend unit tests); the gate list and its order live here only, so a
# new gate reaches all three callers: deploy.sh (a failure cancels the deploy
# before rsync), check.sh and the Makefile `test` target. The gate output is
# not captured: the runners print their reports directly.
#
# The required files are part of the repository: a missing smoke.py or
# web/tests/*.test.mjs is a FAILURE, never a silent "basic coverage" pass.
set -uo pipefail
HERE=$(cd "$(dirname "$0")/.." && pwd)
PY="$HERE/server/.venv/bin/python"

if [ ! -x "$PY" ]; then
  echo "FAIL: no server/.venv — run make venv" >&2
  exit 1
fi

rc=0

echo "== backend: QA suite (server/tests/run_qa.py)"
# run_qa.py isolates every file in its own process and raises the environment
# via _bootstrap — no outer env wrapper is needed. A per-file timeout
# (RIG_WEB_QA_TIMEOUT_SEC, default 300) keeps a hung test from blocking a
# deploy forever.
if [ ! -f "$HERE/server/tests/run_qa.py" ]; then
  echo "FAIL: server/tests/run_qa.py is missing" >&2
  rc=1
elif ! "$PY" "$HERE/server/tests/run_qa.py"; then
  echo "FAIL: QA checks failed" >&2
  rc=1
fi

echo "== backend: smoke (fake mode, temp dirs)"
if [ ! -f "$HERE/server/tests/smoke.py" ]; then
  echo "FAIL: server/tests/smoke.py is missing — the smoke gate is mandatory" >&2
  rc=1
else
  # Hermetic: journal and ComfyUI progress mirror go to a temp dir — otherwise
  # the smoke fake could read the live /tmp/rigweb-comfy-progress.json or touch
  # the shared data/. The smoke app port is picked by itself (no SMOKE_PORT).
  # RIG_WEB_FAKE/STRATA_DIR/GPU_BACKEND are for the smoke process itself: its
  # check_state() builds the collectors in this same process (config reads
  # os.environ at import), and without these variables it would poll the real
  # engine on 8080 and the real ~/Strata. smoke.main() duplicates this set
  # into os.environ — direct smoke.py runs are hermetic too.
  _tmp=$(mktemp -d) || { echo "FAIL: mktemp -d failed" >&2; exit 1; }
  trap 'rm -rf "$_tmp"' EXIT
  if ! RIG_WEB_FAKE=1 \
      RIG_WEB_DATA_DIR="$_tmp/smoke-data" \
      RIG_WEB_STRATA_DIR=/nonexistent-rig-web-deploy-smoke \
      RIG_WEB_GPU_BACKEND=off \
      RIGWEB_COMFY_PROGRESS="$_tmp/comfy-progress.json" \
      "$PY" "$HERE/server/tests/smoke.py"; then
    echo "FAIL: smoke checks failed" >&2
    rc=1
  fi
fi

echo "== frontend: unit tests (web/tests/*.test.mjs)"
_fe_tests=("$HERE"/web/tests/*.test.mjs)
if [ ! -e "${_fe_tests[0]}" ]; then
  echo "FAIL: web/tests/*.test.mjs is missing — the frontend unit-test gate is mandatory" >&2
  rc=1
elif [ ! -f "$HERE/web/tests/sse.test.mjs" ]; then
  echo "FAIL: web/tests/sse.test.mjs is missing — the frontend unit-test gate is mandatory" >&2
  rc=1
elif ! command -v node >/dev/null 2>&1; then
  echo "FAIL: node is required for the frontend unit-test gate" >&2
  rc=1
elif ! command -v npm >/dev/null 2>&1; then
  echo "FAIL: npm is required for the frontend unit-test gate" >&2
  rc=1
else
  _fe_ok=1
  # The SSE test bundles web/src/sse.ts with esbuild (a devDependency): make
  # sure node_modules matches package-lock.json first. This is the same
  # criterion scripts/check.sh uses for its web build.
  if [ ! -d "$HERE/web/node_modules" ] \
     || [ "$HERE/web/package-lock.json" -nt "$HERE/web/node_modules" ]; then
    if ! (cd "$HERE/web" && npm ci); then
      echo "FAIL: npm ci (frontend unit-test gate prerequisites)" >&2
      _fe_ok=0
    fi
  fi
  if [ "$_fe_ok" = 1 ] && [ ! -d "$HERE/web/node_modules/esbuild" ]; then
    echo "FAIL: web/node_modules/esbuild is missing after npm ci" >&2
    _fe_ok=0
  fi
  if [ "$_fe_ok" = 1 ]; then
    # Run the whole suite: every web/tests/*.test.mjs, not only the SSE one.
    if ! (cd "$HERE/web" && node --test tests/*.test.mjs); then
      echo "FAIL: frontend unit tests" >&2
      _fe_ok=0
    fi
  fi
  [ "$_fe_ok" = 1 ] || rc=1
fi

exit "$rc"
