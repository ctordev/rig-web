# Devcontainer image for llm-hub: Go toolchain, Android SDK, govulncheck.
# All builds, tests, lint, the vulnerability scan and the APK build happen
# inside this container — never on the host.
FROM golang:1.24-bookworm

# Base tooling: make, git, JDK 17 (Android/Gradle), unzip, wget, CA certs.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        make \
        git \
        openjdk-17-jdk-headless \
        unzip \
        wget \
        ca-certificates \
    && rm -rf /var/lib/apt/lists/*

# Android SDK command-line tools under /opt/android-sdk. The pinned zip is
# the latest commandlinetools-linux release listed in the dl.google.com
# repository manifest (verified 2026-12-29). Licenses are accepted at build
# time; platform 34 and build-tools 34.0.0 are installed.
ENV ANDROID_HOME=/opt/android-sdk
ENV ANDROID_SDK_ROOT=/opt/android-sdk
RUN mkdir -p /opt/android-sdk/cmdline-tools \
    && wget -q -O /tmp/cmdline-tools.zip \
        https://dl.google.com/android/repository/commandlinetools-linux-17093898_latest.zip \
    && unzip -q /tmp/cmdline-tools.zip -d /opt/android-sdk/cmdline-tools \
    && mv /opt/android-sdk/cmdline-tools/cmdline-tools /opt/android-sdk/cmdline-tools/latest \
    && rm /tmp/cmdline-tools.zip \
    && yes | /opt/android-sdk/cmdline-tools/latest/bin/sdkmanager --licenses >/dev/null \
    && /opt/android-sdk/cmdline-tools/latest/bin/sdkmanager \
        "platforms;android-34" \
        "build-tools;34.0.0"

# govulncheck — the dev/vuln gate requires it (plan §4.2). govulncheck
# v1.11.0 requires go >= 1.26 while the image toolchain is go 1.24
# (GOTOOLCHAIN=local), so the install step switches the toolchain
# temporarily; the downloaded toolchain is removed from the module cache
# afterwards to keep the image lean (the project itself stays on go 1.24).
RUN GOTOOLCHAIN=auto go install golang.org/x/vuln/cmd/govulncheck@v1.11.0 \
    && rm -rf "$(go env GOMODCACHE)"/golang.org/toolchain*
ENV PATH="/go/bin:${PATH}"

# The repository is bind-mounted at /workspace owned by a different uid on
# the host; allow git to operate on it inside the container.
RUN git config --global --add safe.directory /workspace

WORKDIR /workspace
