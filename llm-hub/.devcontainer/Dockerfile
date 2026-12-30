# Devcontainer image for llm-hub: Go toolchain, Android SDK, govulncheck.
# All builds, tests, lint, the vulnerability scan and the APK build happen
# inside this container — never on the host.
FROM golang:1.26-bookworm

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

# govulncheck — the dev/vuln gate requires it (plan §4.2). v1.11.0
# requires go >= 1.26, which this image provides.
RUN go install golang.org/x/vuln/cmd/govulncheck@v1.11.0
ENV PATH="/go/bin:${PATH}"

# Node 18.13 — the rig-web web stack requirement (owner decision Q38).
# Exact pin via the official tarball (NodeSource would install the latest
# 18.x); the sha256 is the one nodejs.org publishes for this exact file.
# The .tar.gz variant: tar's xz backend is absent from the base image and
# adding xz-utils would invalidate the cached Android SDK layer. bookworm
# glibc 2.36 >= node 18's 2.28 requirement. npm registry access happens
# at BUILD time only (npm ci + the web build); the built dist is fully
# self-contained (plan §18.6 / DoD offline rule preserved).
RUN wget -q -O /tmp/node.tar.gz \
        https://nodejs.org/dist/v18.13.0/node-v18.13.0-linux-x64.tar.gz \
    && echo "2d2881cf860624b9fa9866670a65708c747d458213bdccaa8e7266b105d404ad  /tmp/node.tar.gz" \
         | sha256sum -c - \
    && tar -xzf /tmp/node.tar.gz -C /usr/local --strip-components=1 \
    && rm /tmp/node.tar.gz \
    && node --version && npm --version

# The repository is bind-mounted at /workspace owned by a different uid on
# the host; allow git to operate on it inside the container.
RUN git config --global --add safe.directory /workspace

WORKDIR /workspace
