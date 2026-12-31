#!/usr/bin/env bash
# gates.sh — the single entry point of the release gates (QA suite, smoke,
# the frontend unit tests, the hub unit tests and the relay e2e); the gate
# list and its order live here only, so a new gate reaches all three callers:
# deploy.sh (a failure cancels the deploy before rsync), check.sh and the
# Makefile `test` target. The gate output is not captured: the runners print
# their reports directly.
#
# The required files are part of the repository: a missing smoke.py,
# web/tests/*.test.mjs, vps-hub/Cargo.toml or scripts/relay_e2e.sh is a FAILURE,
# never a silent "basic coverage" pass.
set -uo pipefail
HERE=$(cd "$(dirname "$0")/.." && pwd)
PY="$HERE/server/.venv/bin/python"

if [ ! -x "$PY" ]; then
  echo "FAIL: no server/.venv — run make venv" >&2
  exit 1
fi

rc=0

# version_ge <got> <want>: compare dotted numbers (missing/empty = older).
# Same implementation as scripts/deps-check.sh — kept inline because sourcing
# that script would run the whole dependency audit. The MSRV VALUE itself is
# not duplicated here: it is parsed from vps-hub/deploy.sh (see the hub gate).
version_ge() {
  [ -n "$1" ] || return 1
  local g w
  local -a gv wv
  IFS=. read -r -a gv <<< "$1"
  IFS=. read -r -a wv <<< "$2"
  for i in 0 1 2 3; do
    g=${gv[$i]:-0}
    w=${wv[$i]:-0}
    # strip any non-digit suffix (e.g. "13-1") for the comparison
    g=${g%%[!0-9]*}
    w=${w%%[!0-9]*}
    g=${g:-0}
    w=${w:-0}
    if [ "$g" -gt "$w" ]; then return 0; fi
    if [ "$g" -lt "$w" ]; then return 1; fi
  done
  return 0
}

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

# ---------------------------------------------------------------------------
# The hub subproject gates (plan 2026-12-27 §5.7/D12): the unit tests and the
# hermetic relay e2e. Accumulating pattern — one failure does not silence the
# rest of the report (the venv guard above exits immediately: without the
# venv NOTHING can run, these two CAN).
# ---------------------------------------------------------------------------

echo "== hub: unit tests (cargo test)"
# The station's system rustc (1.70, no rustup) is too old for the MSRV of the
# pinned crates, so the Docker rust:1 image is the primary path — the same
# mirror as vps-hub/deploy.sh (named-volume caches rigweb-hub-cargo /
# rigweb-hub-target keep the gate network-free on a warm machine). A missing
# vps-hub/Cargo.toml is a FAILURE, never a silent skip.
#
# The mount anchor MUST stay /src in every invocation (vps-hub/deploy.sh, this
# gate, scripts/relay_e2e.sh): the hub's tests read their fixtures via
# env!("CARGO_MANIFEST_DIR"), which is baked in at COMPILE time, and cargo
# does not rebuild an artifact when the manifest PATH changes — a target
# volume carried over from a different anchor makes the tests look for
# whitelist.json at a nonexistent path. If the anchor ever changes, wipe the
# rigweb-hub-target volume once (docker run --rm -v rigweb-hub-target:/target
# rust:1 sh -c 'rm -rf /target/* /target/.[!.]*').
#
# The hub crates' MSRV has ONE source: RUST_MSRV_MINOR in vps-hub/deploy.sh (the
# hub deploy script's own tool check reads it from there). Parse it instead of
# hardcoding the number in this gate — a bump lands in vps-hub/deploy.sh only.
# Parse contract: a line "RUST_MSRV_MINOR=<digits>" (optional trailing
# whitespace); anything else fails the gate loudly below, never a silent skip.
_hub_msrv_minor=$(sed -n 's/^RUST_MSRV_MINOR=\([0-9]\{1,\}\)[[:space:]]*$/\1/p' \
  "$HERE/vps-hub/deploy.sh" 2>/dev/null | head -n1)

if [ ! -f "$HERE/vps-hub/Cargo.toml" ]; then
  echo "FAIL: vps-hub/Cargo.toml is missing — the hub unit-test gate is mandatory" >&2
  rc=1
elif [ -z "$_hub_msrv_minor" ]; then
  echo "FAIL: RUST_MSRV_MINOR is missing from vps-hub/deploy.sh — the hub crates' MSRV has one source there; the toolchain check cannot run" >&2
  rc=1
elif command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
  docker image inspect rust:1 >/dev/null 2>&1 || docker pull rust:1
  # named volumes start root-owned; the build runs as our uid — fix the
  # ownership once, then the test is a cheap no-op (mirror of vps-hub/deploy.sh)
  for _vol_pair in rigweb-hub-cargo:/usr/local/cargo rigweb-hub-target:/target; do
    if ! docker run --rm --user "$(id -u):$(id -g)" -v "$_vol_pair" rust:1 \
        test -w "${_vol_pair#*:}" >/dev/null 2>&1; then
      docker run --rm -v "$_vol_pair" rust:1 \
        chown -R "$(id -u):$(id -g)" "${_vol_pair#*:}" >/dev/null
    fi
  done
  if ! docker run --rm \
      -v "$HERE/vps-hub:/src" -w /src \
      -v rigweb-hub-cargo:/usr/local/cargo \
      -v rigweb-hub-target:/target \
      -e CARGO_TARGET_DIR=/target \
      --user "$(id -u):$(id -g)" \
      -e CARGO_TERM_COLOR=never \
      rust:1 cargo test; then
    echo "FAIL: hub unit tests (cargo test)" >&2
    rc=1
  fi
elif command -v cargo >/dev/null 2>&1 && command -v rustc >/dev/null 2>&1 &&
     version_ge "$(rustc --version 2>/dev/null | awk '{print $2}')" \
       "1.$_hub_msrv_minor"; then
  if ! (cd "$HERE/vps-hub" && cargo test); then
    echo "FAIL: hub unit tests (cargo test)" >&2
    rc=1
  fi
else
  echo "FAIL: neither a reachable docker nor a cargo/rustc new enough for the hub crates (MSRV 1.$_hub_msrv_minor) — install docker (apt install docker.io / dnf install docker, then systemctl enable --now docker) or a current Rust toolchain" >&2
  rc=1
fi

echo "== relay: hermetic e2e (scripts/relay_e2e.sh)"
# The full circuit (local hub + fake rig-web with authorization over a real
# wss tunnel, plan §9.3): a missing script is a FAILURE, never a skip.
if [ ! -f "$HERE/scripts/relay_e2e.sh" ]; then
  echo "FAIL: scripts/relay_e2e.sh is missing — the relay e2e gate is mandatory" >&2
  rc=1
elif ! bash "$HERE/scripts/relay_e2e.sh"; then
  echo "FAIL: relay e2e checks failed" >&2
  rc=1
fi

exit "$rc"
