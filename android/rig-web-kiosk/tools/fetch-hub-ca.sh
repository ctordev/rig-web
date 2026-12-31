#!/usr/bin/env bash
# fetch-hub-ca.sh — fetch the HUB's TLS CA certificate into the kiosk
# APK's second trust-anchor slot (plan 2026-12-27 "rig-web relay via
# the public hub", sections 5.5/8.3). Mirror of fetch-ca.sh (the rig
# CA): the hub serves its public CA at GET /ca; the fetched PEM lands
# in app/src/main/res/raw/rigweb_hub_ca.pem — the file
# res/xml/network_security_config.xml pins as @raw/rigweb_hub_ca — and
# is gitignored (personal infrastructure, never committed).
#
# Usage:
#   ./fetch-hub-ca.sh [hub-url]    (e.g. https://vps.example:8443)
#
# Hub address resolution (first non-empty wins):
#   1. the CLI argument
#   2. $RIGWEB_HUB_URL
# There is NO deploy.conf fallback: the hub is not the rig —
# deploy/deploy.conf carries no hub variables, and the address must be
# explicit.
#
# First contact: the certificate being fetched IS the trust anchor, so
# TLS verification cannot apply yet (the same chicken-and-egg fetch-ca.
# sh solves with its https -k retry). The script prints the sha256
# fingerprint of the fetched PEM — COMPARE IT BY HAND with the hub CA
# fingerprint the hub deploy prints (vps-hub/deploy.sh prints it on
# every run) before trusting an APK built with it.
#
# After a successful fetch:
#   1. rebuild:  cd android && ./build.sh apk
#      (the build must no longer print the hub placeholder warning);
#   2. install the new APK on every kiosk device;
#   3. Android 4.4 tablet (API 19 ignores the network security config):
#      install the CA once via Settings → Security → Install from
#      storage (Настройки → Безопасность → Установить сертификат).
#      Modern Android trusts the CA through the APK itself.
set -eu

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$HERE/../../.." && pwd)"
CA_RAW="$REPO_ROOT/android/rig-web-kiosk/app/src/main/res/raw/rigweb_hub_ca.pem"
ENDPOINT_PATH="/ca"

_fail() {
    echo "FAIL: $*" >&2
    exit 1
}

# ---- hub address -----------------------------------------------------------
hub_url="${1:-${RIGWEB_HUB_URL:-}}"
[ -n "$hub_url" ] || _fail "no hub address: pass it as the first argument or export RIGWEB_HUB_URL (e.g. https://vps.example:8443)"

# https only: the hub leg exists to validate its certificate against
# this CA — an http address would defeat the point (and the rig script
# may retry http because the pre-TLS rig answers plain http; the hub
# does not).
case "$hub_url" in
    https://*) ;;
    *) _fail "the hub URL must be https://... (got '$hub_url')" ;;
esac
hub_url="${hub_url%/}"   # a trailing slash would double up in /ca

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

# Verified attempt first: when the system (or a previously installed CA)
# already trusts the hub certificate, verification applies. When the
# handshake fails — the normal first-contact case, the certificate being
# fetched IS the anchor — retry with -k (fetch-ca.sh's https fallback
# shape). The fingerprint printed below is the manual verification.
try_url "$hub_url$ENDPOINT_PATH"
if [ "$HTTP_CODE" = "000" ]; then
    try_url "$hub_url$ENDPOINT_PATH" -k
fi

case "$HTTP_CODE" in
    200) ;;
    000)
        _fail "cannot reach $hub_url$ENDPOINT_PATH — is the hub up and the address correct?"
        ;;
    *)
        _fail "unexpected HTTP $HTTP_CODE from $hub_url$ENDPOINT_PATH: $(head -c 200 "$body")"
        ;;
esac

# PEM validity gate: the endpoint must return a certificate block.
grep -q -- "-----BEGIN" "$body" \
    || _fail "the endpoint did not return a PEM certificate (first bytes: $(head -c 80 "$body"))"

mkdir -p "$(dirname "$CA_RAW")"
cp "$body" "$CA_RAW"
chmod 644 "$CA_RAW"

# First contact: the fingerprint for the manual verification — compare
# it with the hub CA fingerprint printed by the hub deploy
# (vps-hub/deploy.sh prints it on every run) before trusting an APK
# built with it.
fingerprint="$(sha256sum "$CA_RAW" | cut -d' ' -f1)"

echo "OK: hub CA written to $CA_RAW"
echo "sha256 fingerprint: $fingerprint"
echo
echo "Compare the fingerprint with the hub deploy output (first contact"
echo "— verify by hand) before trusting this CA."
echo
echo "Next steps:"
echo "  1. rebuild the APK:  cd android && ./build.sh apk"
echo "     — the hub placeholder warning must be gone (the file above is the real CA)"
echo "  2. install the new APK on every kiosk device"
echo "  3. Android 4.4 tablet (API 19): install the CA once via"
echo "     Settings → Security → Install from storage"
echo "     (Настройки → Безопасность → Установить сертификат)"
