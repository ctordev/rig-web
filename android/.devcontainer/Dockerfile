# Build image for the unified android/ tree (owner decision Q35):
# JDK 17 + Android SDK 34 for both kiosk apps and the shared common
# library. Everything needed to build lives here; the host only needs
# Docker.
FROM eclipse-temurin:17-jammy

ARG CMDLINE_TOOLS_BUILD=11076708
ARG SDK_PLATFORM=android-34
ARG SDK_BUILD_TOOLS=34.0.0

# GRADLE_USER_HOME points at /root/.gradle so the named volume "kiosk-gradle"
# (see .devcontainer/devcontainer.json and build.sh) persists the cache.
ENV DEBIAN_FRONTEND=noninteractive \
    ANDROID_HOME=/opt/android-sdk \
    ANDROID_SDK_ROOT=/opt/android-sdk \
    GRADLE_USER_HOME=/root/.gradle

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl unzip ca-certificates \
    && rm -rf /var/lib/apt/lists/*

# Android command-line tools
RUN mkdir -p "$ANDROID_HOME/cmdline-tools" \
    && curl -fsSL -o /tmp/cmdline-tools.zip \
        "https://dl.google.com/android/repository/commandlinetools-linux-${CMDLINE_TOOLS_BUILD}_latest.zip" \
    && unzip -q /tmp/cmdline-tools.zip -d "$ANDROID_HOME/cmdline-tools" \
    && mv "$ANDROID_HOME/cmdline-tools/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest" \
    && rm /tmp/cmdline-tools.zip

# SDK packages; licenses are accepted once, at image build time
RUN yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --licenses >/dev/null \
    && "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" \
        "platform-tools" \
        "platforms;$SDK_PLATFORM" \
        "build-tools;$SDK_BUILD_TOOLS"

WORKDIR /workspace
CMD ["bash"]
