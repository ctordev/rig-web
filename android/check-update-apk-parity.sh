#!/usr/bin/env bash
# Parity pin for the hand-rolled UpdateApkProvider pair (audit cycle-1
# B6): the rig-web kiosk (net/) and the llm-hub monitor (shell/) each
# carry their own copy of the install-hand-off ContentProvider. The
# copies differ only in AUTHORITY and the staged-name helper they read;
# the SECURITY contract is identical, and a fix to one copy must reach
# the other — nothing else pins it, so a silent drift would leave one
# app serving a wider file surface than the other.
#
# This check reads BOTH provider sources and BOTH manifests and fails
# when any of the four contract lines drifts in either copy:
#
#   1. manifest: the UpdateApkProvider <provider> element is
#      android:exported="false";
#   2. provider: openFile resolves ONLY the fixed staged name
#      (STAGED_APK_NAME.equals(uri.getLastPathSegment()));
#   3. provider: the staged APK is opened
#      ParcelFileDescriptor.MODE_READ_ONLY;
#   4. provider: everything else 404s — both openFile guards throw
#      FileNotFoundException (foreign name, missing file), and the
#      unused query/insert/delete/update paths keep serving nothing
#      (null/null/0/0).
#
# Wired into android/build.sh ("test" and "gradle" targets, host-side).
# A deliberate contract change must update BOTH copies and this check
# together. Exit 0 = parity, non-zero = drift.
set -eu

ROOT="$(cd "$(dirname "$0")" && pwd)"

RIG_PROVIDER="$ROOT/rig-web-kiosk/app/src/main/java/org/rigweb/kiosk/net/UpdateApkProvider.java"
HUB_PROVIDER="$ROOT/llm-hub-kiosk/app/src/main/java/io/llmhub/monitor/shell/UpdateApkProvider.java"
RIG_MANIFEST="$ROOT/rig-web-kiosk/app/src/main/AndroidManifest.xml"
HUB_MANIFEST="$ROOT/llm-hub-kiosk/app/src/main/AndroidManifest.xml"

status=0

fail() {
    echo "PARITY FAIL: $*" >&2
    status=1
}

ok() {
    echo "ok: $*"
}

# provider_block <manifest> — print the <provider .../> block whose
# android:name is the UpdateApkProvider (self-closing or closed with
# </provider>), so the exported check cannot be fooled by another
# component's exported attribute.
provider_block() {
    awk '
        /<provider([[:space:]>]|$)/ { block = ""; inblock = 1 }
        inblock {
            block = block $0 "\n"
            if ($0 ~ /\/>/ || $0 ~ /<\/provider>/) {
                if (index(block, "UpdateApkProvider")) {
                    printf "%s", block
                }
                inblock = 0
            }
        }
    ' "$1"
}

# method_body <file> <name> — print the body of the named public method
# (from the signature line through the method's closing brace).
method_body() {
    awk -v m="$2" '
        index($0, m "(") && $0 ~ /public/ { inmeth = 1 }
        inmeth {
            print
            if ($0 ~ /^[[:space:]]*\}[[:space:]]*$/) {
                inmeth = 0
            }
        }
    ' "$1"
}

check_copy() {
    local label="$1" provider="$2" manifest="$3"
    local block guards name ret

    # 1. manifest: exported=false on the provider element.
    block="$(provider_block "$manifest")"
    if [ -z "$block" ]; then
        fail "$label: no UpdateApkProvider <provider> block in $manifest"
    elif ! printf '%s\n' "$block" | grep -qF 'android:exported="false"'; then
        fail "$label: $manifest — the UpdateApkProvider is not android:exported=\"false\""
    else
        ok "$label: manifest provider is exported=false"
    fi

    # 2. fixed staged-name check in openFile.
    if grep -qF 'STAGED_APK_NAME.equals(uri.getLastPathSegment())' "$provider"; then
        ok "$label: openFile resolves only the fixed staged name"
    else
        fail "$label: $provider lost the fixed staged-name check (STAGED_APK_NAME.equals(uri.getLastPathSegment()))"
    fi

    # 3. MODE_READ_ONLY open.
    if grep -qF 'ParcelFileDescriptor.MODE_READ_ONLY' "$provider"; then
        ok "$label: the staged APK opens MODE_READ_ONLY"
    else
        fail "$label: $provider lost ParcelFileDescriptor.MODE_READ_ONLY"
    fi

    # 4. 404-on-everything-else: both openFile guards throw
    #    FileNotFoundException, and the unused mutator/query paths
    #    serve nothing.
    guards="$(grep -c 'throw new FileNotFoundException' "$provider" || true)"
    if [ "$guards" -ge 2 ]; then
        ok "$label: openFile 404s on a foreign name and on a missing file"
    else
        fail "$label: $provider lost a FileNotFoundException guard (found $guards, need 2)"
    fi

    for name in query insert delete update; do
        case "$name" in
            query|insert) ret='return null;' ;;
            *)            ret='return 0;' ;;
        esac
        if method_body "$provider" "$name" | grep -qF "$ret"; then
            ok "$label: $name() still serves nothing"
        else
            fail "$label: $provider $name() no longer serves nothing (expected $ret)"
        fi
    done
}

for f in "$RIG_PROVIDER" "$HUB_PROVIDER" "$RIG_MANIFEST" "$HUB_MANIFEST"; do
    if [ ! -f "$f" ]; then
        echo "PARITY FAIL: missing file: $f" >&2
        exit 1
    fi
done

check_copy "rig-web-kiosk " "$RIG_PROVIDER" "$RIG_MANIFEST"
check_copy "llm-hub-kiosk " "$HUB_PROVIDER" "$HUB_MANIFEST"

if [ "$status" -eq 0 ]; then
    echo "UpdateApkProvider parity: OK (both copies pin the four contract lines)"
else
    echo "UpdateApkProvider parity: DRIFT — a security fix reached only one copy;" >&2
    echo "apply it to both and keep this check green." >&2
fi
exit "$status"
