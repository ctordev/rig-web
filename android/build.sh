#!/usr/bin/env bash
# Build the unified android/ tree (owner decision Q35: both kiosk apps
# and the shared common library) inside the devcontainer image; no host
# Android SDK required.
#
# Usage:
#   ./build.sh image             build the container image only
#   ./build.sh apk               debug APK          -> rig-web-kiosk/bin/kiosk-debug.apk
#   ./build.sh release           signed release APK -> rig-web-kiosk/bin/kiosk-release.apk
#   ./build.sh init-keystore     generate a local release keystore (once)
#   ./build.sh lint              gradle :rig-web-kiosk:app:lintDebug (NewApi gate: minSdk 19)
#   ./build.sh test              JVM unit tests (net parser) in the container
#   ./build.sh gates             the full gate set in ONE gradle invocation:
#                                all three modules' testDebugUnitTest +
#                                lint on all three modules + assembleDebug
#                                on both apps (README «Gates»)
#   ./build.sh gradle <args>     run an arbitrary Gradle task, e.g.
#                                ":llm-hub-kiosk:app:test" — the llm-hub
#                                Makefile's dev/android-* targets delegate
#                                through here.
#   ./build.sh deploy [debug|release]
#                         install the APK on the kiosk tablet over Wi-Fi (adb);
#                         needs KIOSK_ADB_TARGET=host:port of the tablet's
#                         adb-tcp endpoint. The tablet must have adb-tcp
#                         enabled: one-time "adb tcpip 5555" over USB, or
#                         the tablet boot script (shipped in the APK assets, installed on kiosk-mode entry)
#                         keeps it on across reboots when rooted.
#   ./build.sh shell             interactive shell inside the build container
#
# Engine: Docker only (decision recorded in android/rig-web-kiosk/docs/
# PLAN.md, phase 6 — historical). There is no podman fallback: if the
# daemon is unreachable, the script exits with an error instead of trying
# anything else.
set -eu

# Unified android/ tree (owner decision Q35): the image builds BOTH kiosk
# apps and the shared common library; the gradle targets below drive
# :rig-web-kiosk:app, the llm-hub Makefile delegates through the "gradle"
# target. The Gradle volume keeps its historical name to reuse the warm
# dependency cache.
IMAGE="${IMAGE:-android-builder}"
GRADLE_VOL="${GRADLE_VOL:-kiosk-gradle}"
ROOT="$(cd "$(dirname "$0")" && pwd)"
WORKSPACE="/workspace"
# The llm-hub monitor reads its versionName from the repository's
# llm-hub/VERSION at gradle configuration time (llm-hub-kiosk/app/
# build.gradle.kts resolves it as rootDir.parentFile/llm-hub/VERSION;
# rootDir is android/). The android tree is mounted at /workspace below,
# so rootDir.parentFile is / inside the container: bind-mount the sibling
# at its own root-level anchor, the same host-variable:container-anchor
# convention as android/ itself. The anchor does not shift /workspace, so
# every existing gradle target keeps working. Guarded: a stripped checkout
# without llm-hub/ skips the mount and gradle falls back to "0.1.0".
REPO_ROOT="$(cd "$ROOT/.." && pwd)"
LLM_HUB_DIR="$REPO_ROOT/llm-hub"
LLM_HUB_MOUNT=()
if [ -d "$LLM_HUB_DIR" ]; then
    LLM_HUB_MOUNT+=(-v "$LLM_HUB_DIR:/llm-hub")
fi
DEBUG_APK="$ROOT/rig-web-kiosk/app/build/outputs/apk/debug/app-debug.apk"
DEBUG_OUTPUT="$ROOT/rig-web-kiosk/bin/kiosk-debug.apk"
RELEASE_APK="$ROOT/rig-web-kiosk/app/build/outputs/apk/release/app-release.apk"
RELEASE_OUTPUT="$ROOT/rig-web-kiosk/bin/kiosk-release.apk"
# Release keystore lives OUTSIDE the repository; override the keystore file
# path with RIGWEB_KIOSK_KEYSTORE. The password/alias sidecar
# (keystore.properties) is written next to the keystore, mode 600, and is
# never committed. rig-web-kiosk/app/build.gradle.kts reads signing
# config from the RIGWEB_KIOSK_KEYSTORE_PROPS environment variable
# (absolute path to the properties file); storeFile inside it resolves
# relative to the properties file, so the same config works on the host
# and inside the build container. The rootProject.file("keystore.properties")
# fallback still resolves — the rootProject is android/ now (Q35).
KEYSTORE="${RIGWEB_KIOSK_KEYSTORE:-$HOME/.local/share/rigweb-kiosk/keystore.jks}"
KEYSTORE_DIR="$(dirname "$KEYSTORE")"
KEYSTORE_PROPS="$KEYSTORE_DIR/keystore.properties"
# The rig CA pinned into the APK (res/xml/network_security_config.xml ->
# @raw/rigweb_ca; plan 2026-12-25 §2.3, batch A3). The real certificate
# is personal infrastructure and never committed: rig-web-kiosk/tools/fetch-ca.sh
# writes it once the rig has TLS (plan §9 step 4). Until then every
# gradle target substitutes the committed placeholder — a self-signed
# dummy cert whose subject marks it — so a fresh clone builds (R1), and
# the warning below makes the substitution impossible to miss: an APK
# shipping the placeholder cannot trust the rig's CA (R4). The template
# lives next to the app (rig-web-kiosk/tools/, inside the mount) so the
# JVM gate test sees it too; the fetch scripts that write the real
# certificate are host-side tools in the same directory.
CA_RAW="$ROOT/rig-web-kiosk/app/src/main/res/raw/rigweb_ca.pem"
CA_PLACEHOLDER="$ROOT/rig-web-kiosk/tools/rigweb-ca-placeholder.pem"
# The HUB CA pinned into the APK as the SECOND trust anchor
# (network_security_config.xml -> @raw/rigweb_hub_ca; plan 2026-12-27
# "rig-web relay via the public hub" section 8.3). The same flow as
# the rig CA above: the real certificate is personal infrastructure and
# never committed — rig-web-kiosk/tools/fetch-hub-ca.sh writes it from the hub's
# GET /ca endpoint. Until then every gradle target substitutes the
# committed placeholder, and the warning below makes it impossible to
# miss: an APK shipping the placeholder CANNOT trust the hub's CA —
# the kiosk works through the hub only after the real certificate lands
# (LAN mode keeps working meanwhile).
HUB_CA_RAW="$ROOT/rig-web-kiosk/app/src/main/res/raw/rigweb_hub_ca.pem"
HUB_CA_PLACEHOLDER="$ROOT/rig-web-kiosk/tools/rigweb-hub-ca-placeholder.pem"

ensure_rigweb_ca() {
    # The real CA is in place only when the file exists AND is not the
    # placeholder: a previous build may have left the placeholder behind,
    # and every build shipping it must warn (R4 — never silently).
    if [ -f "$CA_RAW" ] && ! grep -q "BUILD PLACEHOLDER" "$CA_RAW"; then
        return 0
    fi
    [ -f "$CA_PLACEHOLDER" ] || {
        echo "error: $CA_PLACEHOLDER is missing — the repository is broken." >&2
        exit 1
    }
    mkdir -p "$(dirname "$CA_RAW")"
    cp "$CA_PLACEHOLDER" "$CA_RAW"
    echo
    echo "############################################################"
    echo "# WARNING: the APK trust anchor is the BUILD PLACEHOLDER"
    echo "# (rigweb_ca.pem). This APK CANNOT trust the rig's real CA:"
    echo "# run rig-web-kiosk/tools/fetch-ca.sh (the rig must have TLS: plan"
    echo "# §9 step 4) and rebuild before any https deployment. See"
    echo "# android/rig-web-kiosk/docs/API.md."
    echo "############################################################"
    echo
}

ensure_hubweb_ca() {
    # Strict mirror of ensure_rigweb_ca for the hub CA: the real hub CA
    # is in place only when the file exists AND is not the placeholder —
    # a previous build may have left the placeholder behind, and every
    # build shipping it must warn.
    if [ -f "$HUB_CA_RAW" ] && ! grep -q "BUILD PLACEHOLDER" "$HUB_CA_RAW"; then
        return 0
    fi
    [ -f "$HUB_CA_PLACEHOLDER" ] || {
        echo "error: $HUB_CA_PLACEHOLDER is missing — the repository is broken." >&2
        exit 1
    }
    mkdir -p "$(dirname "$HUB_CA_RAW")"
    cp "$HUB_CA_PLACEHOLDER" "$HUB_CA_RAW"
    echo
    echo "############################################################"
    echo "# WARNING: the hub trust anchor is the BUILD PLACEHOLDER"
    echo "# (rigweb_hub_ca.pem). This APK CANNOT trust the hub's real"
    echo "# CA — it works through the hub only after"
    echo "# rig-web-kiosk/tools/fetch-hub-ca.sh writes the real certificate"
    echo "# (LAN mode keeps working meanwhile). See android/rig-web-kiosk/docs/API.md."
    echo "############################################################"
    echo
}
# Deploy over Wi-Fi (adb). KIOSK_ADB_TARGET (host:port of the tablet's adb-tcp
# endpoint) is REQUIRED and deliberately has no default: the tablet address is
# personal infrastructure and lives only in the environment, never in the repo.
ADB="${KIOSK_ADB:-adb}"
ADB_TARGET="${KIOSK_ADB_TARGET:-}"
KIOSK_PKG="org.rigweb.kiosk"
KIOSK_ACTIVITY="$KIOSK_PKG/.KioskActivity"

require_docker() {
    if ! command -v docker >/dev/null 2>&1; then
        echo "error: docker is not installed; this project builds with Docker only." >&2
        exit 1
    fi
    if ! docker info >/dev/null 2>&1; then
        echo "error: cannot reach the docker daemon; is it running?" >&2
        echo "Start the docker daemon and retry; there is no fallback engine." >&2
        exit 1
    fi
}

build_image() {
    docker build -f "$ROOT/.devcontainer/Dockerfile" -t "$IMAGE" "$ROOT"
}

run_in_image() {
    local tty=()
    if [ "${FORCE_TTY:-0}" = "1" ]; then
        tty=(-it)
    fi
    # llm-hub monitor release signing (plan §13.9): the LLM_HUB_KEYSTORE_*
    # variables are forwarded when set — the android/ tree hosts both
    # apps (Q35), so the shared build script carries both signing flows;
    # the kiosk targets never set them. The -e form carries the NAME
    # only: docker reads the value from the caller's environment, so a
    # password never reaches docker's argv (/proc/<pid>/cmdline).
    local keystore_env=()
    local v
    for v in LLM_HUB_KEYSTORE_FILE LLM_HUB_KEYSTORE_PASSWORD \
             LLM_HUB_KEY_ALIAS LLM_HUB_KEY_PASSWORD; do
        [ -n "${!v:-}" ] && keystore_env+=(-e "$v")
    done
    docker run --rm "${tty[@]}" "${keystore_env[@]}" \
        -v "$ROOT:$WORKSPACE" \
        "${LLM_HUB_MOUNT[@]}" \
        -v "$GRADLE_VOL:/root/.gradle" \
        -v "$HOME/.android:/root/.android" \
        -w "$WORKSPACE" \
        "$IMAGE" "$@"
}

require_keystore() {
    if [ ! -f "$KEYSTORE_PROPS" ]; then
        echo "error: release keystore config not found: $KEYSTORE_PROPS" >&2
        echo "run './build.sh init-keystore' first, or set RIGWEB_KIOSK_KEYSTORE." >&2
        exit 1
    fi
}

require_adb() {
    if [ -z "$ADB_TARGET" ]; then
        echo "error: KIOSK_ADB_TARGET is not set." >&2
        echo "It must be the tablet's adb-tcp endpoint as host:port, e.g.:" >&2
        echo "  KIOSK_ADB_TARGET=<tablet-ip>:5555 $0 deploy" >&2
        echo "Enable adb-tcp on the tablet once over USB: adb tcpip 5555" >&2
        echo "(the tablet boot script (assets/kiosk/99rigweb-kiosk) keeps it on across reboots when rooted)." >&2
        exit 1
    fi
    if ! command -v "$ADB" >/dev/null 2>&1; then
        echo "error: adb binary not found: $ADB (set KIOSK_ADB to its path)" >&2
        exit 1
    fi
}

case "${1:-apk}" in
    image)
        require_docker
        build_image
        ;;
    apk)
        "$ROOT/check-update-apk-parity.sh"
        require_docker
        build_image
        ensure_rigweb_ca
        ensure_hubweb_ca
        run_in_image ./gradlew :rig-web-kiosk:app:assembleDebug
        mkdir -p "$ROOT/bin"
        cp "$DEBUG_APK" "$DEBUG_OUTPUT"
        echo
        echo "APK: rig-web-kiosk/bin/kiosk-debug.apk"
        ;;
    release)
        "$ROOT/check-update-apk-parity.sh"
        require_docker
        require_keystore
        build_image
        ensure_rigweb_ca
        ensure_hubweb_ca
        docker run --rm \
            -v "$ROOT:$WORKSPACE" \
            "${LLM_HUB_MOUNT[@]}" \
            -v "$GRADLE_VOL:/root/.gradle" \
            -v "$KEYSTORE_DIR:/keystore:ro" \
            -e "RIGWEB_KIOSK_KEYSTORE_PROPS=/keystore/keystore.properties" \
            -w "$WORKSPACE" \
            "$IMAGE" ./gradlew :rig-web-kiosk:app:assembleRelease
        mkdir -p "$ROOT/bin"
        cp "$RELEASE_APK" "$RELEASE_OUTPUT"
        echo
        echo "APK: rig-web-kiosk/bin/kiosk-release.apk"
        ;;
    init-keystore)
        require_docker
        if [ -f "$KEYSTORE" ] || [ -f "$KEYSTORE_PROPS" ]; then
            echo "error: keystore already exists ($KEYSTORE / $KEYSTORE_PROPS); refusing to overwrite." >&2
            exit 1
        fi
        build_image
        mkdir -p "$KEYSTORE_DIR"
        password=$(head -c 48 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 32)
        # Run keytool as the calling user so the keystore is not root-owned.
        # $password is generated here, NOT in the caller's environment, so
        # a bare "-e KS_PASS" would forward nothing: the value rides in via
        # a command-prefix assignment on the docker client's environment and
        # the -e flag carries the NAME only — the password never reaches
        # docker's argv (/proc/<pid>/cmdline). Inside the container keytool
        # reads it from the environment too (-storepass:env / -keypass:env),
        # keeping it out of keytool's own argv.
        # umask 077 inside the container makes the keystore 0600 from creation;
        # the outer chmod 600 stays as belt-and-braces.
        KS_PASS="$password" docker run --rm --user "$(id -u):$(id -g)" \
            -e KS_PASS \
            -e KS_NAME="$(basename "$KEYSTORE")" \
            -v "$KEYSTORE_DIR:/keystore" \
            "$IMAGE" \
            sh -c 'umask 077; exec keytool -genkeypair -keystore "/keystore/$KS_NAME" -keyalg RSA -keysize 2048 -validity 10000 -alias kiosk -storepass:env KS_PASS -keypass:env KS_PASS -dname "CN=rig-web kiosk"'
        chmod 600 "$KEYSTORE"
        (
            umask 077
            cat > "$KEYSTORE_PROPS" <<EOF
storeFile=$(basename "$KEYSTORE")
storePassword=$password
keyAlias=kiosk
keyPassword=$password
EOF
        )
        echo "created:"
        echo "  $KEYSTORE (mode 600)"
        echo "  $KEYSTORE_PROPS (mode 600, outside the repository)"
        ;;
    lint)
        require_docker
        build_image
        ensure_rigweb_ca
        ensure_hubweb_ca
        run_in_image ./gradlew :rig-web-kiosk:app:lintDebug
        echo
        echo "Lint report: rig-web-kiosk/app/build/reports/lint-results-debug.html"
        echo "(NewApi gate: any API above minSdk 19 fails the build)"
        ;;
    test)
        # JVM unit tests (net layer: SnapshotParser etc.) — pure Java, no
        # emulator; the debug variant is the gate target.
        # Host-side parity pin first: a drifted UpdateApkProvider copy
        # must fail the gate before any image build.
        "$ROOT/check-update-apk-parity.sh"
        require_docker
        build_image
        ensure_rigweb_ca
        ensure_hubweb_ca
        run_in_image ./gradlew :rig-web-kiosk:app:testDebugUnitTest
        echo
        echo "Test report: rig-web-kiosk/app/build/reports/tests/testDebugUnitTest/index.html"
        ;;
    gates)
        # The full gate set (README «Gates») in ONE gradle invocation:
        # all three modules' JVM unit tests + lint on all three modules
        # (:common included — app-lint does not fully analyze library
        # sources, so the NewApi gate must run on :common itself) +
        # assembleDebug on both apps.
        # Host-side parity pin first (see the "test" target).
        "$ROOT/check-update-apk-parity.sh"
        require_docker
        build_image
        ensure_rigweb_ca
        ensure_hubweb_ca
        run_in_image ./gradlew \
            :common:testDebugUnitTest \
            :rig-web-kiosk:app:testDebugUnitTest \
            :llm-hub-kiosk:app:testDebugUnitTest \
            :common:lintDebug \
            :rig-web-kiosk:app:lintDebug \
            :llm-hub-kiosk:app:lintDebug \
            :rig-web-kiosk:app:assembleDebug \
            :llm-hub-kiosk:app:assembleDebug
        echo
        echo "Test reports:  <module>/app/build/reports/tests/testDebugUnitTest/index.html"
        echo "Lint reports:  <module>/app/build/reports/lint-results-debug.html"
        echo "(NewApi gate: any API above minSdk 19 fails the lint runs)"
        ;;
    gradle)
        # Pass-through for ANY gradle task of the unified build — the
        # llm-hub Makefile's dev/android-test, dev/android-lint and
        # dev/apk delegate through here (owner decision Q35): e.g.
        # ./build.sh gradle :llm-hub-kiosk:app:testDebugUnitTest
        # Host-side parity pin first (see the "test" target).
        "$ROOT/check-update-apk-parity.sh"
        require_docker
        shift
        build_image
        ensure_rigweb_ca
        ensure_hubweb_ca
        run_in_image ./gradlew "$@"
        ;;
    deploy)
        require_adb
        mode="${2:-debug}"
        case "$mode" in
            debug)
                APK="$DEBUG_OUTPUT"
                BUILT="$DEBUG_APK"
                ;;
            release)
                APK="$RELEASE_OUTPUT"
                BUILT="$RELEASE_APK"
                ;;
            *)
                echo "usage: $0 deploy [debug|release]" >&2
                exit 2
                ;;
        esac
        # bin/ can drift from the gradle output: a bare
        # "./build.sh gradle assembleDebug" updates app/build/outputs but
        # not bin/, and deploy installs bin/. Sync bin/ from the gradle
        # output (the source of truth) instead of silently shipping a
        # stale artifact (acceptance finding C-1).
        if [ ! -f "$BUILT" ]; then
            if [ ! -f "$APK" ]; then
                echo "==> no APK found; building it first"
                if [ "$mode" = "debug" ]; then
                    "$ROOT/build.sh" apk
                else
                    "$ROOT/build.sh" release
                fi
            else
                echo "warning: $BUILT not found; cannot verify freshness of" >&2
                echo "warning: $(basename "$APK") against the gradle output;" >&2
                echo "warning: installing it as-is" >&2
            fi
        elif [ ! -f "$APK" ] || ! cmp -s "$APK" "$BUILT"; then
            echo "==> syncing $(basename "$APK") from the gradle output"
            mkdir -p "$(dirname "$APK")"
            cp "$BUILT" "$APK"
        fi
        echo "==> connecting to $ADB_TARGET"
        for attempt in 1 2 3 4 5; do
            "$ADB" connect "$ADB_TARGET" >/dev/null 2>&1 || true
            if [ "$("$ADB" -s "$ADB_TARGET" get-state 2>/dev/null)" = "device" ]; then
                break
            fi
            if [ "$attempt" = 5 ]; then
                echo "error: cannot connect to $ADB_TARGET via adb." >&2
                echo "check adb-tcp on the tablet (adb tcpip 5555 over USB);" >&2
                echo "if the tablet shows an authorization prompt, accept the adb key." >&2
                exit 1
            fi
            sleep 2
        done
        echo "==> installing $(basename "$APK")"
        if ! "$ADB" -s "$ADB_TARGET" install -r "$APK"; then
            echo "error: adb install failed; a common cause is a signature" >&2
            echo "mismatch after switching between debug and release. Clean" >&2
            echo "reinstall: $ADB -s $ADB_TARGET uninstall $KIOSK_PKG" >&2
            exit 1
        fi
        echo "==> restarting the app on the tablet"
        "$ADB" -s "$ADB_TARGET" shell am force-stop "$KIOSK_PKG"
        # Ignore errors here: the device may drop the connection after install.
        "$ADB" -s "$ADB_TARGET" shell am start -n "$KIOSK_ACTIVITY" || true
        echo
        echo "Deployed: $mode APK on $ADB_TARGET"
        ;;
    shell)
        require_docker
        build_image
        FORCE_TTY=1 run_in_image bash
        ;;
    *)
        echo "usage: $0 [image|apk|release|init-keystore|lint|test|gates|gradle <args>|deploy [debug|release]|shell]" >&2
        exit 2
        ;;
esac
