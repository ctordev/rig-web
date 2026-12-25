#!/usr/bin/env bash
# fetch-ca.sh — fetch the rig's TLS CA certificate into the kiosk APK's
# trust-anchor slot (plan 2026-12-25 §5/§6, kiosk batch A3).
#
# The rig serves its public CA at GET /api/tls/ca once TLS is configured
# (deploy.sh with RIG_WEB_TLS=1, plan §9 step 4); before that the
# endpoint answers 404 "TLS is not configured". The fetched PEM lands in
# app/src/main/res/raw/rigweb_ca.pem — the file
# res/xml/network_security_config.xml pins as @raw/rigweb_ca — and is
# gitignored (personal infrastructure, never committed).
#
# Usage:
#   ./fetch-ca.sh [rig-host]        (host, with or without a user@ prefix)
#
# Rig host resolution (first non-empty wins):
#   1. the CLI argument
#   2. $RIG_HOST
#   3. the RIG_HOST= line of deploy/deploy.conf (repo root; read-only)
# Port: $RIG_WEB_PORT, else deploy.conf's RIG_WEB_PORT=, else 8090.
#
# Ordering matters (plan §9 step 4): fetch-ca BEFORE rebuilding the APK,
# and the new APK installed on every device BEFORE the rig switches to
# https. After a successful fetch:
#   1. rebuild:  cd kiosk/android && ./build.sh apk
#      (the build must no longer print the placeholder warning);
#   2. install the new APK on the kiosk devices;
#   3. Android 4.4 tablet (API 19 ignores the network security config):
#      install the CA once via Settings → Security → Install from
#      storage (Настройки → Безопасность → Установить сертификат).
#      Modern Android trusts the CA through the APK itself.
set -eu

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$HERE/../.." && pwd)"
CONF="$REPO_ROOT/deploy/deploy.conf"
CA_RAW="$REPO_ROOT/kiosk/android/app/src/main/res/raw/rigweb_ca.pem"
ENDPOINT_PATH="/api/tls/ca"

_fail() {
    echo "FAIL: $*" >&2
    exit 1
}

# _conf_value <key> — read one KEY=value line from deploy/deploy.conf with
# deploy.sh's value semantics (quotes stripped; an unquoted value ends at
# " #"). Empty output when the file or the key is missing. The file is
# personal infrastructure: read-only here, never written.
_conf_value() {
    local key="$1" line name value
    [ -f "$CONF" ] || return 0
    while IFS= read -r line || [ -n "$line" ]; do
        case "$line" in ''|'#'*) continue ;; esac
        case "$line" in
            export\ *)
                line=${line#export}
                line="${line#"${line%%[![:space:]]*}"}"
                ;;
        esac
        case "$line" in
            *=*) ;;
            *) continue ;;
        esac
        name=${line%%=*}
        [ "$name" = "$key" ] || continue
        value=${line#*=}
        case "$value" in
            \"*) value=${value#\"}; value=${value%%\"*} ;;
            \'*) value=${value#\'}; value=${value%%\'*} ;;
            *)
                value=${value%%[[:space:]]#*}
                value=${value%"${value##*[![:space:]]}"}
                ;;
        esac
        printf '%s' "$value"
        return 0
    done < "$CONF"
}

# ---- rig host and port ----------------------------------------------------
host="${1:-${RIG_HOST:-}}"
[ -n "$host" ] || host="$(_conf_value RIG_HOST)"
[ -n "$host" ] || _fail "no rig host: pass it as the first argument, export RIG_HOST, or create deploy/deploy.conf (see deploy.conf.example)"
host="${host##*@}"   # user@host -> host: the CA endpoint is plain http/https

port="${RIG_WEB_PORT:-}"
[ -n "$port" ] || port="$(_conf_value RIG_WEB_PORT)"
[ -n "$port" ] || port=8090
case "$port" in
    ''|*[!0-9]*) _fail "RIG_WEB_PORT='$port' must be a number" ;;
esac

command -v curl >/dev/null 2>&1 || _fail "curl is required"

# ---- fetch ------------------------------------------------------------------
body="$(mktemp)"
trap 'rm -f "$body"' EXIT

# HTTP_CODE carries the last HTTP status, "000" on a transport failure
# (connection refused, TLS handshake mismatch, timeout).
HTTP_CODE=""
try_url() {
    local url="$1"
    shift
    HTTP_CODE="$(curl -s -o "$body" -w '%{http_code}' \
        --connect-timeout 5 --max-time 20 "$@" "$url" 2>/dev/null)" || HTTP_CODE="000"
    [ -n "$HTTP_CODE" ] || HTTP_CODE="000"
}

# http first: the rig answers plain http until plan §9 step 4 switches it.
# When the port already speaks https the plaintext request fails at the
# transport level and we retry with -k — the certificate being fetched IS
# the trust anchor, so verification cannot apply yet (chicken-and-egg;
# the endpoint serves a public certificate only).
try_url "http://$host:$port$ENDPOINT_PATH"
if [ "$HTTP_CODE" = "000" ]; then
    try_url "https://$host:$port$ENDPOINT_PATH" -k
fi

case "$HTTP_CODE" in
    200) ;;
    404)
        detail="$(head -c 200 "$body" | tr -d '\n')"
        _fail "TLS is not configured on the rig ($host:$port) — activate plan §9 step 4 first (deploy.sh with RIG_WEB_TLS=1). Server said: ${detail:-404 Not Found}"
        ;;
    000)
        _fail "cannot reach http(s)://$host:$port — is the rig up and the port correct?"
        ;;
    *)
        _fail "unexpected HTTP $HTTP_CODE from $host:$port$ENDPOINT_PATH: $(head -c 200 "$body")"
        ;;
esac

grep -q -- "-----BEGIN" "$body" \
    || _fail "the endpoint did not return a PEM certificate (first bytes: $(head -c 80 "$body"))"

mkdir -p "$(dirname "$CA_RAW")"
cp "$body" "$CA_RAW"
chmod 644 "$CA_RAW"

echo "OK: rig CA written to $CA_RAW"
echo
echo "Next steps (plan 2026-12-25 §9 step 4 ordering):"
echo "  1. rebuild the APK:  cd kiosk/android && ./build.sh apk"
echo "     — the placeholder warning must be gone (the file above is the real CA)"
echo "  2. install the new APK on every kiosk device BEFORE the rig switches to https"
echo "  3. Android 4.4 tablet (API 19): install the CA once via"
echo "     Settings → Security → Install from storage"
echo "     (Настройки → Безопасность → Установить сертификат)"
