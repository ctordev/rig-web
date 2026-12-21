#!/usr/bin/env bash
# One-time host setup for running the rig-web kiosk app in an Android emulator.
#
# Installs the Android command-line tools, the emulator, platform-tools and an
# x86_64 system image under RIGWEB_KIOSK_EMULATOR_DIR (default:
# ~/.local/rigweb-kiosk-emulator), then creates an AVD named AVD_NAME (default:
# "kiosk") with a tablet-like device profile. Nothing inside the repository is
# modified. Safe to re-run: every step is skipped when already in place.
#
# KVM is required for acceptable speed. The emulator itself is a runtime only:
# builds still happen in the devcontainer via ./build.sh.
set -eu

SDK_DIR="${RIGWEB_KIOSK_EMULATOR_DIR:-$HOME/.local/rigweb-kiosk-emulator/android-sdk}"
AVD_NAME="${AVD_NAME:-kiosk}"
API_LEVEL="${API_LEVEL:-34}"
IMAGE="system-images;android-${API_LEVEL};default;x86_64"
CMDLINE_TOOLS_BUILD="${CMDLINE_TOOLS_BUILD:-11076708}"
# Tablet-like device profile. The default is a 7" 1024x600 tablet — the same
# size class and resolution as the target SM-T210 and the app's design space.
# Alternatives: "pixel_c", "10.1in WXGA (Tablet)", "pixel_5" (phone-sized).
AVD_DEVICE="${AVD_DEVICE:-7in WSVGA (Tablet)}"

if [ ! -w /dev/kvm ]; then
    echo "warning: /dev/kvm is not writable; the emulator will be very slow" >&2
fi

mkdir -p "$SDK_DIR"

# 1. Command-line tools
if [ ! -x "$SDK_DIR/cmdline-tools/latest/bin/sdkmanager" ]; then
    echo "==> downloading Android command-line tools"
    tmp="$(mktemp -d)"
    curl -fsSL -o "$tmp/cmdline-tools.zip" \
        "https://dl.google.com/android/repository/commandlinetools-linux-${CMDLINE_TOOLS_BUILD}_latest.zip"
    unzip -q "$tmp/cmdline-tools.zip" -d "$tmp"
    mkdir -p "$SDK_DIR/cmdline-tools"
    mv "$tmp/cmdline-tools" "$SDK_DIR/cmdline-tools/latest"
    rm -rf "$tmp"
fi

SDKMANAGER="$SDK_DIR/cmdline-tools/latest/bin/sdkmanager"
AVDMANAGER="$SDK_DIR/cmdline-tools/latest/bin/avdmanager"

# 2. Fail fast on an unknown device profile, before the big downloads below.
if ! "$AVDMANAGER" list device 2>/dev/null | grep -qF "\"$AVD_DEVICE\""; then
    echo "error: unknown device profile: $AVD_DEVICE" >&2
    echo "list available profiles with: $AVDMANAGER list device" >&2
    exit 1
fi

# 3. Packages (idempotent: sdkmanager skips what is already installed)
echo "==> installing emulator, platform-tools and system image"
yes | "$SDKMANAGER" --licenses >/dev/null
"$SDKMANAGER" "emulator" "platform-tools" "$IMAGE"

# 4. AVD
if ! "$AVDMANAGER" list avd 2>/dev/null | grep -qx "Name: $AVD_NAME"; then
    echo "==> creating AVD '$AVD_NAME' (device profile: $AVD_DEVICE)"
    echo no | "$AVDMANAGER" create avd -n "$AVD_NAME" -k "$IMAGE" -d "$AVD_DEVICE"
fi

cat <<EOF

Setup complete.

Start the emulator:
  $SDK_DIR/emulator/emulator -avd $AVD_NAME -no-audio &

Install the app (run from kiosk/android):
  $SDK_DIR/platform-tools/adb install -r bin/kiosk-debug.apk
EOF
