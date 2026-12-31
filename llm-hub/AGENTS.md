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
- **Web UI** (owner decisions Q38/Q40): a React 18 + Vite 5 + TypeScript
  SPA at `hub/web/` (Node 18.13, pinned in the devcontainer), built to
  `hub/web/dist/` and embedded into the binary (`//go:embed dist`). The
  vanilla `assets/` UI is gone; the five legacy `.html` URLs
  301-redirect onto the SPA routes (the map lives in
  `internal/web/handler.go`). The app consumes the repo-root
  `web-common/` foundation (tokens, base recipes, theme, heat) by
  relative import — the devcontainer bind-mounts the repository root at
  `/workspace` for that reason. The UI is Russian-only (`lang="ru"`) and
  uses the canonical web-common token names (`--green/--amber/--red`,
  `--card/--card-2`, the named series hues) — never the old vanilla
  names. Charts are a uPlot rebuild per plan §12.2, not a charts.js
  port. QR provisioning uses the npm `qrcode` package (byte mode pinned,
  EC level L, versions 1–10 — the Android decoder contract, §13.10).
  The Go gates run `dev/web-build` first (a Makefile prerequisite): the
  binary cannot compile without `dist/`.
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
  `<tracker>-<topic>` when a ticket exists. Branching model (owner decision
  2026-12-31): `master` = verified working state, updated only via merge
  requests; `develop` = active development (may contain bugs), carries all
  unpushed work; `develop` merges into `master` periodically.
- **Russian text** (localization strings only): no CJK glyphs and no
  half-Latin letters inside Cyrillic words (the russian-hygiene skill).

## Structure

```
.devcontainer/    devcontainer (Go, make, git, Node 18.13, Android SDK)
Makefile          targets dev/build|test|test-relay|lint|vuln|fmt|
                  web-build|web-test|android-test|android-lint|apk|
                  shell (Go targets run from the module root hub/ and
                  run dev/web-build first — the binary embeds dist/;
                  the android targets DELEGATE to ../android/build.sh
                  — Q35)
docs/             PLAN.md, API.md, agents.md
deploy/           llm-hub.service, config example, CA scripts, deploy README
README.md         project README
hub/              the Go hub — module root (module llm-hub):
  cmd/llm-hub/      hub entry point
  internal/         config, upstream, router, proxy, usage, probes, api,
                    auth, events, web, relay (relay/: tunnel client + the
                    relaytest in-process reference relay)
  web/              the React SPA (src/, public/, tests/ — owner decision
                    Q38/Q40): vite build -> dist/, embedded via
                    web/embed.go; web-common/ at the repo root is
                    consumed by relative import
(../android/      the monitor app (io.llmhub.monitor) lives in the
 llm-hub-kiosk/)   repo-level unified Android tree — Q35; see
                   android/README.md)
```

## Fresh-clone order

1. Open the repo in the llm-hub devcontainer (the repository-root mount
   feeds the `web-common/` imports; the container carries Go, make, git
   and Node 18.13).
2. `make dev/web-build` — installs the web deps (`npm ci`, only when
   `package-lock.json` is newer than `node_modules`) and builds
   `hub/web/dist/`. Every Go gate runs this first on its own.
3. `make dev/test` / `make dev/lint` / `make dev/vuln` — the Go gates.
4. `make dev/web-test` — the SPA unit tests (`node --test`).
5. The Android targets delegate to `../android/build.sh` (Q35).
