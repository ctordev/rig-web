# Makefile — llm-hub development targets (plan §4.2).
#
# Every target runs its command INSIDE the llm-hub-dev devcontainer via
# docker exec; nothing is built, tested or linted on the host. The first
# invocation builds the image (several minutes: apt + Android SDK +
# govulncheck) and creates the container with the llm-hub/ root (hub/)
# bind-mounted at /workspace plus a named volume for the Gradle cache.
# The Go module root is /workspace/hub; the Go targets run with that
# working directory.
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
GRADLE_VOLUME := llm-hub-gradle
# Unified android/ build tree (owner decision Q35): the monitor app
# lives at ../android/llm-hub-kiosk; android/build.sh owns the build
# image, the Gradle cache volume and the gradle invocation.
ANDROID_BUILD := $(CURDIR)/../android/build.sh

.PHONY: dev/build dev/test dev/test-relay dev/lint dev/vuln dev/fmt \
	dev/android-test dev/android-lint dev/apk dev/shell \
	_bootstrap

# Bootstrap — prerequisite of every target:
# - build the image if absent;
# - create the container if absent (repo bind-mounted at /workspace,
#   named volume for /root/.gradle); start it when stopped.
_bootstrap:
	@if ! docker image inspect $(IMAGE) >/dev/null 2>&1; then \
		echo ">> building $(IMAGE) (first run takes several minutes)"; \
		docker build -t $(IMAGE) -f .devcontainer/Dockerfile .devcontainer; \
	fi
	@if ! docker ps -a --format '{{.Names}}' | grep -qx $(CONTAINER); then \
		echo ">> creating container $(CONTAINER)"; \
		docker run -d --name $(CONTAINER) \
			-v $(CURDIR):/workspace -w /workspace \
			-v $(GRADLE_VOLUME):/root/.gradle \
			$(IMAGE) sleep infinity; \
	elif ! docker ps --format '{{.Names}}' | grep -qx $(CONTAINER); then \
		echo ">> starting container $(CONTAINER)"; \
		docker start $(CONTAINER) >/dev/null; \
	fi

dev/build: _bootstrap
	docker exec -it -w /workspace/hub $(CONTAINER) \
		bash -c 'CGO_ENABLED=0 go build -trimpath -o bin/llm-hub ./cmd/llm-hub'

dev/test: _bootstrap
	docker exec -it -w /workspace/hub $(CONTAINER) go test -race ./...

dev/test-relay: _bootstrap
	docker exec -it -w /workspace/hub $(CONTAINER) \
		go test -race -run 'TestRelayE2E' ./internal/relay/

dev/lint: _bootstrap
	docker exec -it -w /workspace/hub $(CONTAINER) bash -c \
		'out=$$(gofmt -l .); if [ -n "$$out" ]; then echo "gofmt -l printed (files need formatting):"; echo "$$out"; exit 1; fi; go vet ./...'

dev/vuln: _bootstrap
	docker exec -it -w /workspace/hub $(CONTAINER) govulncheck ./...

dev/fmt: _bootstrap
	docker exec -it -w /workspace/hub $(CONTAINER) gofmt -w .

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
