# llm-hub — rules for agents

## What this is

A standalone project (no shared modules and no imports from hub
internals; the single exception is the one-way dependency of the Android
monitor on the repo-level `android/common` library — owner decision Q35,
2026-12-29):
a local LLM hub — an OpenAI-compatible proxy with configurable gateways
(including a local rig), health monitoring with failover, usage statistics, a
web UI, an Android monitor app, and remote monitor access through a shared
external relay operated by the owner outside this repository (the hub keeps an
outbound tunnel; this project owns the `/api/monitor/*` namespace on it).
Work plan: `docs/PLAN.md`.

The Android monitor, the monitor API contract and the relay protocol are
self-contained contracts kept separable from hub internals, so the monitor
part can be extracted and embedded into another project later (plan §1.3).
Extraction now carries `android/common` along with the monitor (the
dependency is one-way: common knows nothing about the monitor).

## Rules

- **Neutral naming**: the project is `llm-hub`. No company names, brands or
  corporate domains appear in code, tests, configuration examples or
  documentation; examples use only `gateway-a`, `gateway-b`, `local-rig`.
  Real addresses and gateway names are set by the user in their own
  configuration.
- **Stack**: Go server (static binary, `CGO_ENABLED=0`), SQLite via
  `modernc.org/sqlite` (no cgo), embedded web via `embed`, hub port 8095,
  systemd unit `llm-hub.service` only — the shared relay is external
  infrastructure outside this repository, never built or deployed from it.
  The Go module root is `hub/` (module path `llm-hub`); the Android
  monitor lives in the repo-level unified `android/` tree
  (`android/llm-hub-kiosk/`, batch 4A; moved there by owner decision Q35)
  and builds through `../android/build.sh`.
- **Performance**: the proxy hot path makes no allocations per chunk
  (`sync.Pool`, incremental JSON scanner, asynchronous journal); there are no
  mutexes on the request path; the latency budget is §6 of the plan
  (p50 ≤ 1 ms / p99 ≤ 5 ms per request, chunk transit ≤ 100 µs).
- **Builds — only in the devcontainer** (`.devcontainer/`): builds, tests,
  lint, the vulnerability scan and the APK build happen inside the
  container; never build on the host. Non-interactive invocation from an
  agent: `script -qec "make dev/<target>" /dev/null`.
- **Secrets**: gateway keys, the admin token, the monitor token (also the
  relay's shared client-leg credential), proxy/class tokens and the relay
  tunnel token live in separate 0600 files outside the repository;
  the admin and monitor tokens may alternatively come from the environment
  (`LLM_HUB_ADMIN_TOKEN`, `LLM_HUB_MONITOR_TOKEN`). Never in logs, never in
  API responses (mask them), never in the repository; the APK signing
  keystore stays outside the repository.
- **Repository language is English**: code, comments, docstrings, error
  texts, logs, API messages, all documentation (`docs/PLAN.md`, README, this
  file), commit messages and subagent reports are in English (owner decision
  2026-12-28: the plan is executed by simple models, and English is more
  reliable for them). Russian survives only inside product UI strings
  (web/Android localization dictionaries) and in conversation with the
  owner.
- **Secure by default**: every mutation requires the admin token; the
  Android monitor only reads. Verification runs against fake gateways and
  separate instances; live gateways and production are never mutated.
- **Development runs as an agent cycle** (§16 of the plan): the orchestrator
  plans and accepts, scouts research (read-only), the implementer is the
  sole writer of a batch, the verifier runs the gates on the final tree, the
  releaser commits the agreed file set; only the human pushes. The findings
  registry and iteration reports stay outside the repository.
- **Git**: only the human pushes; commits carry trailers (`Assisted-by:`,
  `Signed-off-by:`) per the git-policy skill; the task branch is
  `<tracker>-<topic>` when a ticket exists.
- **Russian text** (localization strings only): no CJK glyphs and no
  half-Latin letters inside Cyrillic words (the russian-hygiene skill).

## Structure (planned)

```
.devcontainer/    devcontainer (Go, make, git, Android SDK)
Makefile          targets dev/build|test|test-relay|lint|vuln|fmt|
                  android-test|android-lint|apk|shell (Go targets run
                  from the module root hub/; the android targets
                  DELEGATE to ../android/build.sh — Q35)
docs/             PLAN.md, API.md, agents.md
deploy/           llm-hub.service, config example, CA scripts, deploy README
README.md         project README
hub/              the Go hub — module root (module llm-hub):
  cmd/llm-hub/      hub entry point
  internal/         config, upstream, router, proxy, usage, probes, api,
                    auth, events, web, relay (relay/: tunnel client + the
                    relaytest in-process reference relay)
  web/              static asset sources + web/embed.go (embedded into the binary)
(../android/      the monitor app (io.llmhub.monitor) lives in the
 llm-hub-kiosk/)   repo-level unified Android tree — Q35; see
                   android/README.md)
```
