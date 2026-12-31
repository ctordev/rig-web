# Makefile — llm-hub development targets (plan §4.2).
#
# Every target runs its command INSIDE the llm-hub-dev devcontainer via
# docker exec; nothing is built, tested or linted on the host. The first
# invocation builds the image (several minutes: apt + Android SDK +
# govulncheck + Node) and creates the container with the REPOSITORY ROOT
# bind-mounted at /workspace.
# The repo-root mount (owner decision Q40, W3) lets the web app at
# llm-hub/hub/web consume web-common/ at the repository root by relative
# imports; the Go module root is /workspace/llm-hub/hub and the Go
# targets run with that working directory. The Go gates run
# dev/web-build first (owner decision Q38/Q40): the binary embeds the
# built SPA (//go:embed dist), so the frontend must be built before
# `go build`/`go test` can compile.
#
# Non-interactive invocation from an agent (docker exec -it needs a pty):
#   script -qec "make dev/<target>" /dev/null
#
# The Android targets are the exception (owner decision Q35, 2026-12-29):
# the monitor project moved to the unified android/ tree at the
# repository root, so dev/android-test, dev/android-lint and dev/apk
# delegate to ../android/build.sh instead of running inside this
# container.

IMAGE         := llm-hub-dev:latest
CONTAINER     := llm-hub-dev
# Unified android/ build tree (owner decision Q35): the monitor app
# lives at ../android/llm-hub-kiosk; android/build.sh owns the build
# image, the Gradle cache volume and the gradle invocation.
ANDROID_BUILD := $(CURDIR)/../android/build.sh
# Repository root (the parent of llm-hub/): mounted at /workspace so
# the web build can import web-common/ from there.
REPO_ROOT     := $(CURDIR)/..
# Go module root inside the container (repo root at /workspace).
GO_WORKDIR    := /workspace/llm-hub/hub
WEB_WORKDIR   := /workspace/llm-hub/hub/web

# Version stamp (owner directive 2026-12-31): the version comes from
# the llm-hub/VERSION file — the single source of truth of the whole
# subproject (the Android kiosk reads the same file), so NO copy of the
# number lives in this Makefile; the commit comes from git. Both are
# empty-safe: a missing file or git simply omits its -X flag and the
# binary keeps the internal/version defaults ("dev", no commit).
HUB_VERSION := $(strip $(shell cat VERSION 2>/dev/null))
HUB_COMMIT  := $(strip $(shell git rev-parse --short HEAD 2>/dev/null))
GO_LDFLAGS  := $(if $(HUB_VERSION),-X llm-hub/internal/version.Version=$(HUB_VERSION),) \
               $(if $(HUB_COMMIT),-X llm-hub/internal/version.Commit=$(HUB_COMMIT),)

.PHONY: dev/build dev/test dev/test-relay dev/lint dev/vuln dev/fmt \
	dev/android-test dev/android-lint dev/apk dev/shell \
	dev/web-build dev/web-test \
	_bootstrap

# Bootstrap — prerequisite of every target:
# - build the image if absent;
# - create the container if absent (REPOSITORY ROOT bind-mounted at
#   /workspace); start it when stopped.
#
# No Gradle volume (owner cleanup order 2026-12-30): the android targets
# delegate to ../android/build.sh, which owns its own image and cache
# volume; inside this container nothing touches /root/.gradle (Go uses
# GOMODCACHE=/go/pkg/mod, npm uses /root/.npm).
_bootstrap:
	@if ! docker image inspect $(IMAGE) >/dev/null 2>&1; then \
		echo ">> building $(IMAGE) (first run takes several minutes)"; \
		docker build -t $(IMAGE) -f .devcontainer/Dockerfile .devcontainer; \
	fi
	@if ! docker ps -a --format '{{.Names}}' | grep -qx $(CONTAINER); then \
		echo ">> creating container $(CONTAINER)"; \
		docker run -d --name $(CONTAINER) \
			-v $(REPO_ROOT):/workspace -w /workspace \
			$(IMAGE) sleep infinity; \
	elif ! docker ps --format '{{.Names}}' | grep -qx $(CONTAINER); then \
		echo ">> starting container $(CONTAINER)"; \
		docker start $(CONTAINER) >/dev/null; \
	fi

# The Go gates: dev/web-build first — the hub binary embeds dist/
# (web/embed.go), so the SPA must be built before go build/go test can
# compile (owner decision Q38/Q40). dev/build additionally stamps the
# version (GO_LDFLAGS above: the llm-hub/VERSION file + the git commit)
# into the binary.
dev/build: _bootstrap dev/web-build
	docker exec -it -w $(GO_WORKDIR) $(CONTAINER) \
		bash -c 'CGO_ENABLED=0 go build -trimpath -ldflags "$(GO_LDFLAGS)" -o bin/llm-hub ./cmd/llm-hub'

dev/test: _bootstrap dev/web-build
	docker exec -it -w $(GO_WORKDIR) $(CONTAINER) go test -race ./...

dev/test-relay: _bootstrap dev/web-build
	docker exec -it -w $(GO_WORKDIR) $(CONTAINER) \
		go test -race -run 'TestRelayE2E' ./internal/relay/

dev/lint: _bootstrap dev/web-build
	docker exec -it -w $(GO_WORKDIR) $(CONTAINER) bash -c \
		'out=$$(gofmt -l .); if [ -n "$$out" ]; then echo "gofmt -l printed (files need formatting):"; echo "$$out"; exit 1; fi; go vet ./...'

dev/vuln: _bootstrap dev/web-build
	docker exec -it -w $(GO_WORKDIR) $(CONTAINER) govulncheck ./...

dev/fmt: _bootstrap
	docker exec -it -w $(GO_WORKDIR) $(CONTAINER) gofmt -w .

# Web targets (owner decision Q38/Q40): the React app at hub/web builds
# with the container's Node 18.13. npm ci runs only when node_modules is
# missing or older than the lock (the gates.sh criterion); the lock is
# the contract — never npm install.
dev/web-build: _bootstrap
	docker exec -it -w $(WEB_WORKDIR) $(CONTAINER) bash -c \
		'[ -d node_modules ] && [ package-lock.json -nt node_modules ] || npm ci --no-audit --no-fund; \
		 npm run build'

dev/web-test: _bootstrap
	docker exec -it -w $(WEB_WORKDIR) $(CONTAINER) npm test --silent

# Android targets — DELEGATE to the unified android/ build tree at the
# repository root (owner decision Q35): ../android/build.sh builds the
# android build image and runs the gradle tasks over the whole tree.
# They keep working from llm-hub/ with the pty wrapping:
#   script -qec "make dev/android-test" /dev/null

dev/android-test:
	$(ANDROID_BUILD) gradle :llm-hub-kiosk:app:test

dev/android-lint:
	$(ANDROID_BUILD) gradle :llm-hub-kiosk:app:lint

# Signing env vars (plan §4.2, §13.9) are forwarded into the build
# container by build.sh only when set; with LLM_HUB_KEYSTORE_FILE unset
# the target builds assembleDebug instead and prints that the artifact
# is not usable for self-update.
dev/apk:
	@if [ -z "$$LLM_HUB_KEYSTORE_FILE" ]; then \
		echo "NOTE: LLM_HUB_KEYSTORE_FILE is unset — building assembleDebug instead of assembleRelease."; \
		echo "NOTE: a debug APK is NOT usable for self-update (different signing certificate)."; \
		$(ANDROID_BUILD) gradle :llm-hub-kiosk:app:assembleDebug; \
	else \
		$(ANDROID_BUILD) gradle :llm-hub-kiosk:app:assembleRelease; \
	fi

dev/shell: _bootstrap
	docker exec -it -w /workspace $(CONTAINER) bash
