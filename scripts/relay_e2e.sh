#!/usr/bin/env bash
# relay_e2e.sh — the hermetic relay e2e gate (plan 2026-12-27 §9.3, decision
# D12): the FULL circuit — a local hub (the Rust subproject, built here and
# run in a resource-limited Docker container) + a fake rig-web with
# authorization ENABLED — over a real wss tunnel with a throwaway test CA.
# No internet, no production rig, no repository data: everything lives in a
# temporary directory that the cleanup trap removes.
#
# The seven checks (plan §9.3), all against the hub over curl --cacert:
#  1. request without X-Rigweb-Relay             -> 401
#  2. with the token, GET /api/kiosk/state       -> 200 + valid JSON
#  3. GET /api/state (not whitelisted)           -> 404
#  4. mutation WITH the cookie after a hub login -> 200 (cookie carried;
#     POST /api/auth/login is whitelisted, the rig sets the session cookie)
#  5. mutation WITHOUT the cookie via the tunnel -> 401 (the dispatch does
#     not bypass RequireAuth — the unit tests pin it in-process, this check
#     walks the full network path)
#  6. tunnel down (the fake rig is killed)       -> 503 "rig offline"
#  7. wrong TUNNEL_TOKEN on the rig side         -> the hub refuses (the rig
#     log carries the 4401 close), kiosk requests -> 503
#
# Requirements: openssl (the test CA via vps-hub/tools/gen-ca.sh), curl, the repo
# venv (the fake rig) — and either a reachable docker or the explicit opt-out
# RIG_WEB_E2E_NO_CONTAINER=1 (then the prebuilt vps-hub/target/release/rig-web-hub
# runs directly, WITHOUT the resource limits; a missing binary is a FAILURE).
# The build itself runs in the Docker rust:1 image with the named-volume
# caches rigweb-hub-cargo / rigweb-hub-target (the same volumes as
# vps-hub/deploy.sh), so on a warm machine the gate needs no network at all.
#
# The fake rig runs with authorization on (auth.json + a device account in a
# temporary DATA_DIR): without it the cookie scenario would test nothing —
# the login would answer 404 "authorization is disabled" and the mutation
# would pass without RequireAuth in the path.
#
# Exit code: 0 — all checks passed; 1 — any check failed or the setup broke
# (the gates.sh philosophy: missing/unusable is a FAILURE, never a silent
# skip). Output is in English (project code-language rule).
set -uo pipefail

HERE=$(cd "$(dirname "$0")/.." && pwd)
PY="$HERE/server/.venv/bin/python"

PASSED=0
FAILED=0
TOTAL=7

report() {
  # report <ok|fail> <name> [detail]
  if [ "$1" = ok ]; then
    PASSED=$((PASSED + 1))
    echo "OK   $2${3:+ — $3}"
  else
    FAILED=$((FAILED + 1))
    echo "FAIL $2${3:+ — $3}" >&2
  fi
}

die() {
  echo "FAIL: $*" >&2
  exit 1
}

# ---------------------------------------------------------------------------
# setup: required files and tools
# ---------------------------------------------------------------------------

[ -f "$HERE/vps-hub/Cargo.toml" ] ||
  die "vps-hub/Cargo.toml is missing — the relay e2e gate needs the hub subproject"
[ -f "$HERE/vps-hub/tools/gen-ca.sh" ] ||
  die "vps-hub/tools/gen-ca.sh is missing — the test CA generation needs it"
[ -f "$HERE/server/app.py" ] ||
  die "server/app.py is missing — the fake rig needs it"
[ -x "$PY" ] ||
  die "no server/.venv — run make venv (the fake rig runs on the repo venv)"
command -v openssl >/dev/null 2>&1 ||
  die "openssl is required (the test CA) — install it: apt install openssl / dnf install openssl"
command -v curl >/dev/null 2>&1 ||
  die "curl is required — install it: apt install curl / dnf install curl"

# docker decision: the hub builds and runs in containers (the §9.5 limits are
# the point of the exercise). Without a reachable docker the ONLY way through
# is the explicit opt-out; then the prebuilt binary runs directly.
HAVE_DOCKER=0
if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
  HAVE_DOCKER=1
elif command -v docker >/dev/null 2>&1; then
  echo "NOTE: docker is installed but the daemon is not reachable — start it (systemctl start docker) or use the opt-out below" >&2
fi

if [ "$HAVE_DOCKER" != 1 ] && [ "${RIG_WEB_E2E_NO_CONTAINER:-}" != 1 ]; then
  die "docker is required for the relay e2e gate (the hub builds and runs in a resource-limited container; plan §9.5). Install docker (apt install docker.io / dnf install docker, then systemctl enable --now docker) or opt out explicitly: RIG_WEB_E2E_NO_CONTAINER=1 runs the prebuilt vps-hub/target/release/rig-web-hub directly, without the limits"
fi

# ---------------------------------------------------------------------------
# temporary world: CA, certificates, hub binary + env, fake rig data, logs
# ---------------------------------------------------------------------------

TMP=$(mktemp -d "${TMPDIR:-/tmp}/rig-web-relay-e2e-XXXXXX") ||
  die "mktemp -d failed"

RIG_PID=
HUB_PID=
HUB_CID=
BODY_FILE="$TMP/last-body"
COOKIE_JAR="$TMP/cookie.jar"
LOGIN_BODY="$TMP/login.json"
CA_FILE="$TMP/certs/ca.pem"
TUNNEL_TOKEN="e2e-tunnel-token"   # throwaway values, never real secrets
KIOSK_TOKEN="e2e-kiosk-token"

cleanup() {
  # kill the fake rig first (it writes into $TMP), then the hub container,
  # then the temporary world itself
  if [ -n "$RIG_PID" ] && kill -0 "$RIG_PID" 2>/dev/null; then
    kill "$RIG_PID" 2>/dev/null || true
    wait "$RIG_PID" 2>/dev/null || true
  fi
  if [ -n "$HUB_PID" ] && kill -0 "$HUB_PID" 2>/dev/null; then
    kill "$HUB_PID" 2>/dev/null || true
  fi
  if [ -n "$HUB_CID" ]; then
    docker kill "$HUB_CID" >/dev/null 2>&1 || true
  fi
  rm -rf "$TMP"
}
trap cleanup EXIT

free_port() {
  "$PY" - <<'EOF'
import socket
with socket.socket() as s:
    s.bind(("127.0.0.1", 0))
    print(s.getsockname()[1])
EOF
}

HUB_PORT=$(free_port) || die "no free port for the hub"
RIG_PORT=$(free_port) || die "no free port for the fake rig"
ENGINE_PORT=$(free_port) || die "no free port for the fake engine slot"
RIG_DATA="$TMP/rig-data"
mkdir -p "$RIG_DATA" "$TMP/rig-logs" "$TMP/bin"

echo "== relay e2e setup (temp dir: $TMP)"
echo "   hub port: $HUB_PORT, fake rig port: $RIG_PORT"

# ---------------------------------------------------------------------------
# 1. the throwaway test CA + the leaf on 127.0.0.1 (vps-hub/tools/gen-ca.sh:
#    the same generator the deploy uses, pointed at the temporary directory)
# ---------------------------------------------------------------------------

echo "== generating the test CA + leaf (127.0.0.1)"
bash "$HERE/vps-hub/tools/gen-ca.sh" --certs-dir "$TMP/certs" --host 127.0.0.1 \
  >/dev/null || die "the test CA generation failed"
for _f in "$CA_FILE" "$TMP/certs/cert.pem" "$TMP/certs/key.pem"; do
  [ -f "$_f" ] || die "the certificate material is incomplete: $_f is missing"
done

# ---------------------------------------------------------------------------
# 2. the hub binary: Docker rust:1 with the named-volume caches (the gate is
#    network-free on a warm machine) or the prebuilt binary under the opt-out
# ---------------------------------------------------------------------------

HUB_BIN="$TMP/bin/rig-web-hub"
if [ "$HAVE_DOCKER" = 1 ]; then
  echo "== building the hub binary (docker rust:1, cargo build --release)"
  docker image inspect rust:1 >/dev/null 2>&1 || {
    echo "   pulling rust:1 (first run only)"
    docker pull rust:1 >/dev/null || die "the rust:1 image is unavailable and could not be pulled"
  }
  # named volumes start root-owned; the build runs as our uid — fix the
  # ownership once (the same mirror as vps-hub/deploy.sh)
  for _pair in rigweb-hub-cargo:/usr/local/cargo rigweb-hub-target:/target; do
    if ! docker run --rm --user "$(id -u):$(id -g)" -v "$_pair" rust:1 \
        test -w "${_pair#*:}" >/dev/null 2>&1; then
      docker run --rm -v "$_pair" rust:1 \
        chown -R "$(id -u):$(id -g)" "${_pair#*:}" >/dev/null ||
        die "cannot make the docker volume $_pair writable"
    fi
  done
  docker run --rm \
    -v "$HERE/vps-hub:/src" -w /src \
    -v rigweb-hub-cargo:/usr/local/cargo \
    -v rigweb-hub-target:/target \
    -e CARGO_TARGET_DIR=/target \
    --user "$(id -u):$(id -g)" \
    -e CARGO_TERM_COLOR=never \
    rust:1 cargo build --release ||
    die "the hub build failed (cargo build --release in rust:1)"
  # the build output lives in the target NAMED VOLUME (it never syncs back to
  # a host anchor) — extract the binary into the temporary world
  docker run --rm --user "$(id -u):$(id -g)" \
    -v rigweb-hub-target:/target -v "$TMP/bin:/out" rust:1 \
    install -m 0755 /target/release/rig-web-hub /out/rig-web-hub ||
    die "the release binary is not in the rigweb-hub-target volume"
else
  echo "== hub binary: the opt-out path (RIG_WEB_E2E_NO_CONTAINER=1, no limits)"
  HUB_BIN="$HERE/vps-hub/target/release/rig-web-hub"
  [ -x "$HUB_BIN" ] ||
    die "RIG_WEB_E2E_NO_CONTAINER=1 but $HUB_BIN is missing — build it first (vps-hub/deploy.sh or a docker cargo build --release)"
fi

# the hub runtime configuration. The container variant carries the container
# paths (/certs/...) and travels as --env-file — the tokens never reach argv;
# the direct variant exports the host paths.
{
  echo "RIGWEB_HUB_HOST=127.0.0.1"
  echo "RIGWEB_HUB_PORT=$HUB_PORT"
  echo "RIGWEB_HUB_TUNNEL_TOKEN=$TUNNEL_TOKEN"
  echo "RIGWEB_HUB_KIOSK_TOKEN=$KIOSK_TOKEN"
  if [ "$HAVE_DOCKER" = 1 ]; then
    echo "RIGWEB_HUB_TLS_CERT=/certs/cert.pem"
    echo "RIGWEB_HUB_TLS_KEY=/certs/key.pem"
    echo "RIGWEB_HUB_CA_FILE=/certs/ca.pem"
  else
    echo "RIGWEB_HUB_TLS_CERT=$TMP/certs/cert.pem"
    echo "RIGWEB_HUB_TLS_KEY=$TMP/certs/key.pem"
    echo "RIGWEB_HUB_CA_FILE=$CA_FILE"
  fi
} > "$TMP/hub.env"
chmod 600 "$TMP/hub.env"

# ---------------------------------------------------------------------------
# 3. the hub: a resource-limited container (the §9.5 limits mirror the systemd
#    unit) when docker is available, the bare binary under the opt-out
# ---------------------------------------------------------------------------

hub_url() { printf 'https://127.0.0.1:%s%s' "$HUB_PORT" "$1"; }

echo "== starting the hub ($([ "$HAVE_DOCKER" = 1 ] && echo "container: --memory=128m --cpus=0.5 --pids-limit=64" || echo "bare binary"))"
if [ "$HAVE_DOCKER" = 1 ]; then
  HUB_CID=$(docker run -d --rm \
    --memory=128m --cpus=0.5 --pids-limit=64 \
    --user "$(id -u):$(id -g)" \
    -p "127.0.0.1:$HUB_PORT:$HUB_PORT" \
    -v "$TMP/certs:/certs:ro" \
    -v "$TMP/bin:/hub-bin:ro" \
    --env-file "$TMP/hub.env" \
    --entrypoint /hub-bin/rig-web-hub \
    rust:1) || die "the hub container did not start"
else
  (
    set -a
    . "$TMP/hub.env"
    set +a
    exec "$HUB_BIN"
  ) >"$TMP/hub.log" 2>&1 &
  HUB_PID=$!
fi

_status() {
  # _status <url> [curl args...]: the HTTP status of one request (000 on a
  # connection failure); the response body lands in $BODY_FILE
  local url=$1
  shift
  curl -s -o "$BODY_FILE" -w '%{http_code}' --cacert "$CA_FILE" "$@" "$url" \
    2>/dev/null || true
}

wait_status() {
  # wait_status <want> <timeout_sec> <url> [curl args...]: poll until the
  # status matches (the body stays in $BODY_FILE); 0 on match, 1 on timeout
  local want=$1 t=$2 url=$3
  shift 3
  local deadline=$((SECONDS + t)) code
  while true; do
    code=$(_status "$url" "$@")
    [ "$code" = "$want" ] && return 0
    [ "$SECONDS" -lt "$deadline" ] || return 1
    sleep 0.5
  done
}

if ! wait_status 200 30 "$(hub_url /healthz)"; then
  echo "--- hub log ---" >&2
  if [ "$HAVE_DOCKER" = 1 ]; then
    docker logs "$HUB_CID" >&2 2>&1 || true
  else
    cat "$TMP/hub.log" >&2 2>/dev/null || true
  fi
  die "the hub did not answer /healthz within 30 s"
fi
echo "OK: the hub answers /healthz"

# ---------------------------------------------------------------------------
# 4. the fake rig with authorization enabled: auth.json + a device account in
#    the temporary DATA_DIR (the same mechanism the QA suite uses), then the
#    app itself with the relay pointed at the local hub
# ---------------------------------------------------------------------------

echo "== creating the device account (auth.json in $RIG_DATA)"
DEVICE_SECRET=$(RIG_WEB_DATA_DIR="$RIG_DATA" "$PY" - "$HERE/server" <<'PYEOF'
import sys
sys.path.insert(0, sys.argv[1])
import auth
_account, secret = auth.create_account("relay-e2e-device")
sys.stdout.write(secret)
PYEOF
) || die "the device account creation failed"
[ -n "$DEVICE_SECRET" ] || die "the device account creation printed no secret"
[ -f "$RIG_DATA/auth.json" ] || die "auth.json was not created in $RIG_DATA"
# the login body in a 0600 file: the secret never rides a curl argv (ps)
(umask 077; printf '{"token": "%s"}' "$DEVICE_SECRET" > "$LOGIN_BODY") ||
  die "cannot write the login body"

_start_rig() {
  # _start_rig <log-file> <tunnel-token>: the fake rig-web (RIG_WEB_FAKE=1,
  # isolated DATA_DIR, authorization on via the prepared auth.json) with the
  # tunnel pointed at the local hub over wss:// verified against the test CA
  local log=$1 tunnel_token=$2
  (
    cd "$HERE/server" || exit 1
    RIG_WEB_FAKE=1 \
    RIG_WEB_HOST=127.0.0.1 \
    RIG_WEB_PORT="$RIG_PORT" \
    RIG_WEB_DATA_DIR="$RIG_DATA" \
    RIG_WEB_LOG_DIR="$TMP/rig-logs" \
    RIG_WEB_STRATA_DIR=/nonexistent-rig-web-relay-e2e \
    RIG_WEB_ENGINE_HOST=127.0.0.1 \
    RIG_WEB_ENGINE_PORT="$ENGINE_PORT" \
    RIG_WEB_GPU_BACKEND=off \
    RIG_WEB_POWER_ENABLED=0 \
    RIG_WEB_TERM_ENABLED=0 \
    RIG_WEB_STOP_SCRIPT=rig-stop.sh \
    RIGWEB_COMFY_PROGRESS="$TMP/comfy-progress.json" \
    RIG_WEB_RELAY_URL="wss://127.0.0.1:$HUB_PORT/tunnel" \
    RIG_WEB_RELAY_CA="$CA_FILE" \
    RIG_WEB_RELAY_TUNNEL_TOKEN="$tunnel_token" \
    RIG_WEB_RELAY_KIOSK_TOKEN="$KIOSK_TOKEN" \
    exec "$PY" app.py
  ) >"$log" 2>&1 &
  RIG_PID=$!
}

echo "== starting the fake rig (fake mode, authorization on, relay on)"
_start_rig "$TMP/rig1.log" "$TUNNEL_TOKEN"

if ! wait_status 200 30 "http://127.0.0.1:$RIG_PORT/api/state"; then
  echo "--- fake rig log ---" >&2
  cat "$TMP/rig1.log" >&2 2>/dev/null || true
  die "the fake rig did not become ready within 30 s"
fi

echo "== waiting for the tunnel (GET /api/relay/status)"
_deadline=$((SECONDS + 30))
_tunnel_up=0
while true; do
  _code=$(_status "http://127.0.0.1:$RIG_PORT/api/relay/status")
  if [ "$_code" = 200 ] && \
     grep -Eq '"connected"[[:space:]]*:[[:space:]]*true' "$BODY_FILE"; then
    _tunnel_up=1
    break
  fi
  [ "$SECONDS" -lt "$_deadline" ] || break
  sleep 0.5
done
if [ "$_tunnel_up" != 1 ]; then
  echo "--- fake rig log ---" >&2
  cat "$TMP/rig1.log" >&2 2>/dev/null || true
  die "the tunnel did not come up within 30 s (last_error: $(cat "$BODY_FILE" 2>/dev/null))"
fi
echo "OK: the tunnel is connected"

# ---------------------------------------------------------------------------
# the seven checks (plan §9.3)
# ---------------------------------------------------------------------------

echo "== relay e2e checks"

# 1. a whitelisted path WITHOUT X-Rigweb-Relay -> 401 (the token gate)
_code=$(_status "$(hub_url /api/kiosk/state)")
if [ "$_code" = 401 ]; then
  report ok "1. hub request without X-Rigweb-Relay -> 401"
else
  report fail "1. hub request without X-Rigweb-Relay" "expected 401, got ${_code}"
fi

# 2. with the token, GET /api/kiosk/state -> 200 + valid JSON
_code=$(_status "$(hub_url /api/kiosk/state)" \
  -H "X-Rigweb-Relay: $KIOSK_TOKEN")
if [ "$_code" = 200 ] && \
   "$PY" -c 'import json,sys; json.load(open(sys.argv[1]))' "$BODY_FILE" \
     >/dev/null 2>&1; then
  report ok "2. GET /api/kiosk/state with the token -> 200 + valid JSON"
else
  report fail "2. GET /api/kiosk/state with the token" \
    "expected 200 + JSON, got ${_code}"
fi

# 3. a path outside the whitelist -> 404 (the hub answers it itself)
_code=$(_status "$(hub_url /api/state)" \
  -H "X-Rigweb-Relay: $KIOSK_TOKEN")
if [ "$_code" = 404 ]; then
  report ok "3. GET /api/state (not whitelisted) -> 404"
else
  report fail "3. GET /api/state (not whitelisted)" "expected 404, got ${_code}"
fi

# 4. the login through the hub carries the cookie; a mutation WITH the cookie
#    succeeds (the cookie carried through the tunnel, RequireAuth satisfied)
_code=$(_status "$(hub_url /api/auth/login)" \
  -H "X-Rigweb-Relay: $KIOSK_TOKEN" \
  -H 'content-type: application/json' \
  -c "$COOKIE_JAR" -d @"$LOGIN_BODY")
if [ "$_code" != 200 ] || ! grep -q rigweb_session "$COOKIE_JAR" 2>/dev/null; then
  report fail "4. login through the hub + mutation with the cookie" \
    "the login did not set the session cookie (HTTP ${_code})"
else
  # the model id comes from the whitelisted list itself (robust against fake
  # fixture changes); stop is the whitelisted mutation answering 200 in fake
  # mode without touching anything real
  _code=$(_status "$(hub_url /api/models)" \
    -H "X-Rigweb-Relay: $KIOSK_TOKEN")
  MODEL_ID=$("$PY" -c \
    'import json,sys; print(json.load(open(sys.argv[1]))["items"][0]["id"])' \
    "$BODY_FILE" 2>/dev/null) || MODEL_ID=
  if [ -z "$MODEL_ID" ]; then
    report fail "4. login through the hub + mutation with the cookie" \
      "no model id in the /api/models answer"
  else
    _code=$(_status "$(hub_url "/api/models/$MODEL_ID/stop")" \
      -H "X-Rigweb-Relay: $KIOSK_TOKEN" \
      -b "$COOKIE_JAR" -X POST)
    if [ "$_code" = 200 ]; then
      report ok "4. mutation with the cookie after the hub login -> 200 (cookie carried)"
    else
      report fail "4. mutation with the cookie after the hub login" \
        "expected 200, got ${_code}"
    fi
  fi
fi

# 5. the SAME mutation WITHOUT the cookie -> 401: the dispatch goes through
#    the full rig stack and RequireAuth is intact (plan §6.1, D8)
_code=$(_status "$(hub_url /api/models/e2e-model/stop)" \
  -H "X-Rigweb-Relay: $KIOSK_TOKEN" -X POST)
if [ "$_code" = 401 ]; then
  report ok "5. mutation without the cookie via the tunnel -> 401 (RequireAuth intact)"
else
  report fail "5. mutation without the cookie via the tunnel" \
    "expected 401, got ${_code}"
fi

# 6. kill the fake rig -> the tunnel is down -> the hub answers 503
#    "rig offline" (the slot was cleared when the WebSocket closed)
kill "$RIG_PID" 2>/dev/null || true
wait "$RIG_PID" 2>/dev/null || true
RIG_PID=
if wait_status 503 20 "$(hub_url /api/kiosk/state)" \
     -H "X-Rigweb-Relay: $KIOSK_TOKEN"; then
  if grep -q 'rig offline' "$BODY_FILE"; then
    report ok "6. tunnel down (rig killed) -> 503 \"rig offline\""
  else
    report fail "6. tunnel down (rig killed)" \
      "503 but the body has no \"rig offline\": $(head -c 200 "$BODY_FILE")"
  fi
else
  report fail "6. tunnel down (rig killed)" \
    "expected 503, got $(_status "$(hub_url /api/kiosk/state)" -H "X-Rigweb-Relay: $KIOSK_TOKEN")"
fi

# 7. a rig with the WRONG tunnel token is refused by the hub (4401 close,
#    visible in the rig log); the tunnel slot stays empty -> the kiosk leg
#    keeps answering 503
echo "== starting the fake rig with a wrong tunnel token (check 7)"
_start_rig "$TMP/rig2.log" "e2e-wrong-tunnel-token"
_deadline=$((SECONDS + 30))
_refused=0
while true; do
  if grep -Eq '4401' "$TMP/rig2.log" 2>/dev/null; then
    _refused=1
    break
  fi
  [ "$SECONDS" -lt "$_deadline" ] || break
  sleep 0.5
done
if [ "$_refused" != 1 ]; then
  report fail "7. wrong tunnel token refused (4401), kiosk -> 503" \
    "the rig log carries no 4401 within 30 s"
else
  if wait_status 503 10 "$(hub_url /api/kiosk/state)" \
       -H "X-Rigweb-Relay: $KIOSK_TOKEN"; then
    report ok "7. wrong tunnel token refused (4401), kiosk requests -> 503"
  else
    report fail "7. wrong tunnel token refused (4401), kiosk requests -> 503" \
      "expected 503, got $(_status "$(hub_url /api/kiosk/state)" -H "X-Rigweb-Relay: $KIOSK_TOKEN")"
  fi
fi

# ---------------------------------------------------------------------------
# summary
# ---------------------------------------------------------------------------

echo
if [ "$FAILED" -eq 0 ]; then
  echo "OK: relay e2e — $PASSED/$TOTAL checks passed"
  exit 0
fi
echo "FAIL: relay e2e — $FAILED of $TOTAL checks failed" >&2
exit 1
