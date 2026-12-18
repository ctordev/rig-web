#!/usr/bin/env bash
# gates.sh — the single entry point of the backend gates (QA suite + smoke);
# the gate list and its order live here only, so a new gate reaches all three
# callers: deploy.sh (a failure cancels the deploy before rsync), check.sh
# (marks the failure and continues) and the Makefile `test` target. The gate
# output is not captured: run_qa.py and smoke print their reports directly.
set -uo pipefail
HERE=$(cd "$(dirname "$0")/.." && pwd)
PY="$HERE/server/.venv/bin/python"

if [ ! -x "$PY" ]; then
  echo "FAIL: no server/.venv — run make venv" >&2
  exit 1
fi

rc=0

echo "== backend: QA suite (server/tests/run_qa.py)"
# run_qa.py isolates every file in its own process and raises the
# environment via _bootstrap — no outer env wrapper is needed.
if ! "$PY" "$HERE/server/tests/run_qa.py"; then
  echo "FAIL: QA checks failed" >&2
  rc=1
fi

if [ -f "$HERE/server/tests/smoke.py" ]; then
  echo "== backend: smoke (fake mode, temp dirs)"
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
else
  echo "NOTE: server/tests/smoke.py is absent — smoke did not run"
fi

exit "$rc"
