#!/usr/bin/env bash
# gates.sh — the single entry point of the backend gates (QA suite + smoke).
# Three callers, one place for a new gate:
#   - deploy.sh (deploy mode): a failure cancels the deploy before rsync;
#   - scripts/check.sh: marks the failure and continues the other checks;
#   - the Makefile `test` target.
# The gate list and its order live here only — a gate added in one place
# reaches all three callers.
#
# The gate output is not captured: run_qa.py and smoke print their reports
# directly.
set -uo pipefail
HERE=$(cd "$(dirname "$0")/.." && pwd)
PY="$HERE/server/.venv/bin/python"

if [ ! -x "$PY" ]; then
  echo "FAIL: нет server/.venv — выполни make venv" >&2
  exit 1
fi

rc=0

echo "== backend: QA-набор (server/tests/run_qa.py)"
# run_qa.py isolates every file in its own process and raises the
# environment via _bootstrap — no outer env wrapper is needed.
if ! "$PY" "$HERE/server/tests/run_qa.py"; then
  echo "FAIL: QA-проверки не прошли" >&2
  rc=1
fi

if [ -f "$HERE/server/tests/smoke.py" ]; then
  echo "== backend: smoke (fake-режим, временные каталоги)"
  # Hermetic like check.sh used to be: the journal and the ComfyUI progress
  # mirror go to a temp dir — otherwise the smoke fake mode could read the
  # live /tmp/rigweb-comfy-progress.json, and in-process checks could touch
  # the shared data/. The smoke app port is picked by itself (no SMOKE_PORT).
  _tmp=$(mktemp -d)
  trap 'rm -rf "$_tmp"' EXIT
  if ! RIG_WEB_DATA_DIR="$_tmp/smoke-data" \
      RIGWEB_COMFY_PROGRESS="$_tmp/comfy-progress.json" \
      "$PY" "$HERE/server/tests/smoke.py"; then
    echo "FAIL: smoke-проверки не прошли" >&2
    rc=1
  fi
else
  echo "NOTE: server/tests/smoke.py отсутствует — smoke не запускался"
fi

exit "$rc"
