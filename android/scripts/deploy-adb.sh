#!/usr/bin/env bash
# deploy-adb.sh — deploy the llm-hub Android monitor over adb Wi-Fi (§13.9).
#
# The APK is built ONLY in the devcontainer (from llm-hub/: make dev/apk);
# this script installs the produced artifact onto a device over the
# network. Usage:
#
#   android/scripts/deploy-adb.sh <device> [apk-path]
#   LLM_HUB_ADB_DEVICE=<host:port> android/scripts/deploy-adb.sh
#
#   <device>    the device's adb endpoint as host:port (the device must
#               have adb-over-Wi-Fi enabled — "adb tcpip 5555" once over
#               USB, or the device's own wireless-adb setting)
#   [apk-path]  the APK to install; default: the newest of the release
#               and debug build outputs below
#
# Keystore contract (plan §13.9 / §4.2) — the release signing keys are
# referenced BY NAME ONLY; this script never reads keystore contents,
# never passes a password anywhere and never prints a secret:
#
#   LLM_HUB_KEYSTORE_FILE      path to the release keystore (outside the
#                              repository; build.sh forwards it into the
#                              build container when set)
#   LLM_HUB_KEYSTORE_PASSWORD  the keystore password
#   LLM_HUB_KEY_ALIAS          the signing key alias
#   LLM_HUB_KEY_PASSWORD       the signing key password
#
# With LLM_HUB_KEYSTORE_FILE unset, make dev/apk builds the DEBUG APK
# instead — a debug APK installs fine but is NOT usable for self-update
# (a different signing certificate fails the §13.8 check), which the
# warning below makes visible.
set -euo pipefail

usage() {
    sed -n '2,30p' "$0" | sed 's/^# \{0,1\}//'
    exit 2
}

case "${1:-}" in
    -h | --help) usage ;;
esac

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"

DEVICE="${1:-${LLM_HUB_ADB_DEVICE:-}}"
if [ -z "$DEVICE" ]; then
    echo "error: no device given (argument or LLM_HUB_ADB_DEVICE)." >&2
    echo "usage: $0 <host:port> [apk-path]" >&2
    exit 2
fi

RELEASE_APK="$ROOT/llm-hub-kiosk/app/build/outputs/apk/release/app-release.apk"
DEBUG_APK="$ROOT/llm-hub-kiosk/app/build/outputs/apk/debug/app-debug.apk"

APK="${2:-}"
if [ -z "$APK" ]; then
    if [ -f "$RELEASE_APK" ]; then
        APK="$RELEASE_APK"
    elif [ -f "$DEBUG_APK" ]; then
        APK="$DEBUG_APK"
    else
        echo "error: no APK found — build one first:" >&2
        echo "  cd llm-hub && script -qec \"make dev/apk\" /dev/null" >&2
        exit 1
    fi
fi
if [ ! -f "$APK" ]; then
    echo "error: APK not found: $APK" >&2
    exit 1
fi

# The debug artifact cannot carry the release signing: say so before
# installing (the §13.8 self-update check rejects it by design).
case "$APK" in
    */debug/*)
        echo "warning: installing a DEBUG APK — self-update (§13.8) will" >&2
        echo "         reject it (signing certificate differs from the release key)." >&2
        ;;
esac
if [ -z "${LLM_HUB_KEYSTORE_FILE:-}" ]; then
    echo "note: LLM_HUB_KEYSTORE_FILE is unset — make dev/apk built the" >&2
    echo "      debug APK; set the keystore env vars for a release build." >&2
fi

ADB="${ADB:-adb}"
if ! command -v "$ADB" >/dev/null 2>&1; then
    echo "error: adb binary not found: $ADB (set ADB to its path)" >&2
    exit 1
fi

echo "==> adb connect $DEVICE"
# connect is idempotent: an already-connected device answers
# "already connected"; a refused one exits non-zero under set -e.
"$ADB" connect "$DEVICE"

echo "==> installing $APK"
"$ADB" -s "$DEVICE" install -r "$APK"

echo "==> done: $DEVICE"
