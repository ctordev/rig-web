# llm-hub — implementation plan (for a multi-agent session)

## 1. Overview

### 1.1 Purpose and boundaries

llm-hub is a local LLM hub: a service that accepts OpenAI-compatible requests on
the local host, routes them to configurable external and local gateways
(including a local rig), collects metrics and usage statistics, and serves them
to a web UI and an Android monitor app. Remote monitor access runs through a
shared external relay operated by the owner outside this repository: the hub
keeps an outbound tunnel to it, with no inbound ports opened on the LAN (§11).

- The project is standalone: its own repository, its own code, no shared modules
  and no imports from other projects.
- The project name is neutral — `llm-hub`. No company names, brands or corporate
  domains appear in the name, code, documentation or examples; configuration
  examples use only the placeholder gateway ids `gateway-a`, `gateway-b` and
  `local-rig`. Real addresses and gateway names are set by the user in their
  own configuration.
- Gateways and models are defined by the user's configuration; the list and the
  addresses are never hard-coded. The hub does not read the agent CLI's
  configuration.
- Working directory: `~/work/llm-hub` (git repository).

### 1.2 Top-level picture

```
client (OpenAI API) ──HTTPS──► llm-hub :8095 (TLS 1.2+)
                                ├─ GET  /v1/models            merged model list
                                ├─ POST /v1/chat/completions   proxy + SSE
                                ├─ router: health, aliases, failover
                                ├─ usage: SQLite journal + aggregates + prices
                                ├─ probes: background light requests
                                ├─ management/stats API (/api/*) + embedded web
                                └─ relay client: outbound WSS tunnel (§11)
gateways (openai-compatible, rig) ◄──HTTPS / http (rig only)── llm-hub
Android monitor ──HTTPS──► read-only monitor API (/api/monitor/*)
                   ├─ direct profile: LAN base URL
                   └─ relay profile: shared external relay origin (§11 bridges to hub)
```

Transport rules: the server's inbound surface (proxy, API, web, monitor) is
HTTPS-only with a certificate from the hub's own CA; no open HTTP listener
exists by default. The debug-only `plain_listen` port serves exactly one
unauthenticated endpoint, `GET /healthz`, and rejects every other path with
403 (§5). Outbound connections to gateways are HTTPS, except an explicitly
configured `http://` rig in the local network.

### 1.3 Extractability

The Android monitor, the monitor API contract and the relay protocol are
self-contained contracts with no dependencies on hub internals. The repository
layout keeps `android/`, `docs/API.md` and the relay protocol contract (§11)
separable, so the monitor part can be extracted and embedded into another
project later. This is a standing design constraint on the layout and the
contracts, not a near-term task.

### 1.4 Glossary

| Term | Definition |
|---|---|
| Gateway | A configured upstream LLM endpoint: `kind=openai` (OpenAI-compatible `/v1`) or `kind=rig` (local rig with an extra `/api/state` check). Has a base URL and a key. |
| Model | A model served by a gateway. The hub addresses it as `gateway/model`. |
| Alias | A hub-level model id presented to clients as one ordinary model; it hides balancing, health and failover behind a single name. |
| Chain | The ordered list of `gateway/model` elements of an alias; the candidate set for balancing and failover. |
| Tier | An ordinary alias (`smart`, `balanced`, `fast`) used as the model for a class of agent work. |
| Agent class | A label for a class of agent callers (e.g. `scout`); resolved from headers, proxy tokens or the `user` field, then mapped to a tier. |
| Session | A sequence of `chat/completions` requests from one dialog, pinned to one gateway. |
| Session key | The value a pin is keyed by: `X-Session-Id` header, `user` field, or a hash of the dialog prefix (§7). |
| Pin | The binding of a session key to a gateway/model, with TTL and LRU limits. Affinity wins over strategy. |
| Probe | A background minimal request sent to a model to measure availability and speed; recorded with `source=probe` and never mixed into user statistics. |
| Health | Per-gateway and per-model status: `up`, `degraded`, `down`, `misconfigured` (§8). |
| Ring | The in-memory fixed-size circular buffer of chart points behind `/api/history` and `/api/monitor/history`. |
| Point | One sampled row of the ring: a timestamp plus per-model and per-gateway series values. |
| Series | A named value over time, per model or per gateway. Per-model series are exactly `inflight`, `active_sessions`, `tok_s_agg` (§9). |
| Seed | The initial ring contents a client re-reads from `/api/history` (or `/api/monitor/history`) after an SSE (re)connect. |
| Viewport | The time window of a chart; its right edge trails the newest data point by VIEW_DELAY (§12, §13). |
| Relay | The owner-operated shared public service that fronts several dashboard backends and bridges monitor HTTPS requests to this hub through its outbound WSS tunnel; routing between backends happens inside the relay by request path; this project owns the `/api/monitor/*` namespace there (§11). |
| Client leg / tunnel leg | The two sides of the relay: HTTPS to the monitor app (client leg) and WSS to the hub (tunnel leg). |
| Namespace | The URL path prefix a backend owns on the shared relay; this project's namespace is `/api/monitor/`. |
| DATA_DIR | The hub's writable state directory (default `/var/lib/llm-hub`, env `LLM_HUB_DATA_DIR`). |

## 2. Decisions

Fixed before implementation; a change to any row requires an owner decision.

| Question | Decision |
|---|---|
| Server language | Go, static binary (`CGO_ENABLED=0`) |
| Build | Only in the devcontainer (`.devcontainer/`); never on the host |
| Versioning | The whole llm-hub subproject carries ONE version — `llm-hub/VERSION` (semver) is the single source of truth: the binary stamps it via ldflags at build time (plus the git commit), the monitor API reports it on `/api/status` and `/api/monitor/state`, the self-update manifest's `version_name` reads it, and the kiosk APK's `versionName` is read from the same file at Gradle configuration time (owner directive 2026-12-31) |
| Storage | SQLite via `modernc.org/sqlite` (no cgo), file in `DATA_DIR` |
| HTTP | `net/http` + own streaming proxy (SSE via `Flusher`) |
| Transport | HTTPS (TLS 1.2+) for the server, web, API and proxy; own CA; no plaintext listener except the debug-only `plain_listen` that serves `GET /healthz` and nothing else (§5) |
| Web | Embedded static assets (`embed`), HTML + JS + canvas charts with a live SSE dashboard; no CDN, no Node |
| Dashboard | Per-model load (in-flight requests, active agent sessions) + aggregate generation speed of each active model; chart blocks 16:9 |
| Clients | The agent CLI and any OpenAI-compatible client: `/v1/models` reflects routability — models of enabled gateways plus aliases as ordinary models; external gateways hidden while `external_enabled=false`; class tokens see only permitted gateways; health does not affect listing (§6) |
| Monitor auth | Single design: read-only monitor token from `monitor_token_file` (§5), sent as `Authorization: Bearer`; provisioned to Android via QR containing the server base URL + monitor token; no accounts, no login, no cookies for the monitor (§10, §13) |
| Web auth | Login page accepts the admin token; the server sets a session cookie (HttpOnly, Secure, SameSite=Strict; sessions persist in SQLite and survive restarts; TTL from `session_ttl_s`, default 0 = no forced expiry — revocation is the only kill switch); every mutating `/api` request requires the cookie AND the `X-Hub-UI: 1` header AND a matching Origin/Referer; SSE `/api/events` authorizes via the same cookie; pprof stays admin-token-only (§10) |
| Fail-closed | No admin token configured → all mutations return 503; no monitor token → `/api/monitor/*` returns 503; proxy `/v1/*` works without admin tokens as designed (§10) |
| Audit | Every mutation writes a row into the SQLite table `audit_log` (`ts`, `actor`, `ip`, `method`, `path`, `diff`); `actor` is a credential identifier, never a token value (§9, §10) |
| Agent routing | All four mechanisms at once — tier aliases, class tokens, headers, registry; the active set and their order are chosen by settings (§7) |
| Paid and external models | `paid`/`external` flags, budgets, `allow_classes`, badges in the UI, and a global external kill-switch (§7) |
| Toolcall policy | Tracking and blocking of tool calls from the LLM stream: scope and pattern rules, `off`/`observe`/`enforce` modes, limits, kill-switch (§6) |
| Performance | Hub latency budget: p50 ≤ 1 ms / p99 ≤ 5 ms per request, SSE chunk transit ≤ 100 µs, zero allocations per chunk; asynchronous journal (§6) |
| Development | Agent cycle: orchestrator → scouts → implementers → verifier → releaser (§16) |
| Android | Separate monitor app with the full feature set (§13); `io.llmhub.monitor` |
| Remote access | Shared external relay: an owner-operated public service outside this repository fronts several dashboard backends; routing between backends happens inside the relay's API layer by request path; this project owns the `/api/monitor/*` namespace there; the hub keeps one outbound WSS tunnel to it; the monitor talks ordinary HTTPS to the relay origin; no inbound ports opened on the LAN; ONE provisioning QR serves both kiosk types; `enabled=false` by default (§11) |
| Extractability | The Android monitor, the monitor API contract and the relay protocol are self-contained; `android/`, `docs/API.md` and the relay spec stay separable (§1.3) |
| Port | Hub 8095 (configurable `listen`, default `0.0.0.0:8095`, firewall recommendation in §14); systemd unit `llm-hub.service` (the shared relay is external infrastructure, §14) |
| Manual primary gateway | Per-alias field `primary_gateway`, edited from web settings; the Android monitor is read-only |
| Streaming | SSE proxied as a stream; failover only before the first token |
| Balancing | Strategies `priority` (default), `round_robin`, `least_inflight`, `weighted`, `fastest`; accounts for health, saturation and session pins (§7) |
| Sessions | Dialog-to-gateway affinity: `X-Session-Id` → `user` → dialog prefix hash; TTL + LRU; only the hash is stored (§7) |
| Probes | Configurable: interval, `max_tokens`, daily token cap, on/off; staggered evenly across the interval; never mixed with real requests in user statistics (§8) |
| Model discovery | Each enabled gateway polled `GET <base_url>/models` every `models_refresh_s`; in-memory cache with `fetched_at`; on failure keep the last list marked stale (§8) |
| Health statuses | `up`, `degraded`, `down`, `misconfigured`; `degraded` = probe succeeds but real-request failure rate ≥ threshold over a trailing window; stays routable, sorts after `up` (§8) |
| Keys and tokens | 0600 files outside the repository; admin and monitor tokens may come from env (`LLM_HUB_ADMIN_TOKEN`, `LLM_HUB_MONITOR_TOKEN`); masked in API; never logged; compared constant-time (§5, §10) |

## 3. Architecture

### 3.1 Components

```
              ┌──────────────────────── llm-hub (internal/) ───────────────────────┐
              │                                                                      │
 clients ──►  │  api ──► auth        web (embedded static)      events (SSE hub)   │
 (OpenAI      │  │                                                   ▲                │
 protocol)    │  ├──► proxy (/v1/models, /v1/chat/completions)     │                │
              │  │        │                                           │                │
              │  │        ├──► router ──► upstream ──► gateways      │                │
              │  │        │        ▲                                 │                │
              │  │        │        └── probes (staggered)            │                │
              │  │        └──► usage (journal, aggregates, prices,   │                │
              │  │                    audit_log)  ◄──────────────────┘                │
              │  │                                                                     │
              │  └──► relay (tunnel client, §11) ──WSS──► shared external relay     │
              └───────────────────────────────────────────────────────────────────────┘
 Android monitor ──HTTPS──► /api/monitor/*  (direct: LAN base URL)
                    └──────HTTPS──► shared relay origin ──tunnel──► same /api/monitor/*
```

- The `api` layer terminates TLS, authenticates (via `auth`), serves the
  management/statistics REST API, the monitor read-only contract and the SSE
  hubs (`events`), and dispatches `/v1/*` to `proxy`.
- `proxy` consults `router` for every request; `router` tracks health
  (fed by `probes`, `upstream` and real-request outcomes), resolves aliases and
  agent classes, balances, and holds session pins.
- `usage` writes the journal, aggregates, prices and the audit log
  asynchronously; it never blocks a response (§6.5).
- `relay` is the hub-side tunnel client: it connects out to the shared
  external relay, dispatches tunnel frames to the hub's own HTTP router
  in-process and enforces the fixed tunnel whitelist before dispatch
  (§11).

### 3.2 Layers (`internal/`)

- `config` — reading, validation, atomic write, hot reload (mtime change +
  `SIGHUP`), keys and tokens from files/env.
- `upstream` — gateway clients: `openai` (compatible `/v1`) and `rig` (extra
  `/api/state` check: engine up, model loaded); model discovery (§8).
- `router` — health state of gateways and models, live-variant selection for
  aliases, failover, return to primary, manual primary, balancing (strategies,
  in-flight, saturation) and session pins (keys, TTL, LRU).
- `proxy` — `/v1/models`, `/v1/chat/completions`, streaming SSE parsing,
  TTFT/speed/token measurement, journaling, toolcall inspection (§6.4).
- `usage` — SQLite journal, hourly/daily aggregates, windows, prices, speeds,
  reset, `audit_log` (§9).
- `probes` — active per-model probes, staggered schedule, daily token budget
  (§8).
- `auth` — credentials: admin token, monitor token, proxy/class tokens, web
  session cookies; constant-time comparison, masking, fail-closed behavior,
  auth throttling (§10).
- `api` — management REST, statistics, monitor read-only contract, SSE hubs,
  pprof endpoints (admin token only).
- `events` — the SSE hub of named events (ring points, gateway statuses, route
  switches, tool calls) for the web dashboard and the monitor.
- `web` — serving the embedded static assets (settings and statistics pages);
  embed layout in §4.
- `relay` — the hub-side tunnel client (§11); the `relaytest` subpackage is
  the in-process reference relay used by the e2e gate (§11.8).

### 3.3 Transport

Inbound: everything (proxy, API, web, monitor) is HTTPS-only, TLS 1.2+, with a
certificate from the hub's own CA (§14). The only exception is the optional
debug `plain_listen` port restricted to `GET /healthz` (§5). Outbound: gateways
are reached over HTTPS, except an explicitly configured `http://` rig in the
local network. The relay tunnel is WSS (TLS 1.2+) to the shared external
relay (§11).

## 4. Repository layout and toolchain

### 4.1 Layout

```
llm-hub/
  .devcontainer/            Dockerfile, devcontainer.json (Go, make, git, Android SDK)
  Makefile                  targets: dev/build, dev/test, dev/test-relay,
                            dev/lint, dev/vuln, dev/fmt, dev/android-test, dev/android-lint,
                            dev/apk, dev/shell
  docs/                     PLAN.md (this file), API.md (monitor contract,
                            created in batch 3A), agents.md (agent map, batch 5A)
  deploy/                   llm-hub.service, config example,
                            CA/certificate scripts, deploy README (§14)
  README.md                 root README — a separate file, not inside docs/
  hub/                      the Go hub — the module root (module llm-hub);
                            every cmd/, internal/ and web/ path in this plan
                            is relative to it
    go.mod  go.sum          pinned dependencies (§17.1)
    cmd/llm-hub/main.go     hub entry point
    internal/
      config/    upstream/   router/
      proxy/     usage/      probes/
      api/       auth/       events/
      web/       relay/      (relay/: tunnel client + relaytest reference relay)
    web/                    static asset sources + web/embed.go (package web,
                            //go:embed over the built assets, §12)
  android/                  separate Gradle monitor project (exact layout in §13)
```

Notes:
- Two code subdirectories (owner decision 2026-12-29, Q32): the Go hub
  lives entirely under `hub/` (its module root — the Go module path stays
  `llm-hub`, so import strings such as `llm-hub/internal/config` are
  unaffected by the move) and the Android monitor lives entirely under
  `android/` (§13, created in batch 4A). The Makefile, `.devcontainer/`,
  `docs/`, `deploy/` and the README stay at the `llm-hub/` root; the
  devcontainer bind-mounts the whole `llm-hub/` directory, so both
  subprojects build in the same container (Android SDK included, §4.3).
  All `cmd/`, `internal/` and `web/` paths elsewhere in this plan are
  relative to the `hub/` module root.
- `internal/events/` appears both here and in the layer list (§3.2); the two
  lists are identical and must stay identical.
- The embed layout is fixed: `web/embed.go` is a Go file with `package web`
  containing `//go:embed` directives over the built static files
  (`web/assets/`); `internal/web` imports package `web` and serves it via
  `http.FS`. No other embed pattern is allowed (a `//go:embed` directive
  cannot reference parent directories, which is why the Go file lives inside
  `web/` itself).
- `docs/` contains `PLAN.md`, `API.md` and `agents.md`; the root `README.md` is
  a separate file outside `docs/`.
- Extractability (§1.3): `android/`, `docs/API.md` and the relay specification
  (§11) are kept separable from hub internals.

### 4.2 Makefile targets

All targets run inside the devcontainer. The Go targets (`dev/build`, `dev/test`, `dev/test-relay`, `dev/lint`, `dev/vuln`, `dev/fmt`) run with the working directory at the module root (`/workspace/hub`); the Android targets run from the workspace root and address the project with `-p android`. Exact commands (relative to each target's working directory):

| Target | Command | Purpose |
|---|---|---|
| `dev/build` | `CGO_ENABLED=0 go build -trimpath -o bin/llm-hub ./cmd/llm-hub` | static hub binary |
| `dev/test` | `go test -race ./...` | all Go tests with the race detector |
| `dev/test-relay` | `go test -race -run 'TestRelayE2E' ./internal/relay/` | hermetic relay e2e gate against the relaytest reference relay: the real tunnel client + the in-process relay with two backends (§11.8, §15.8) |
| `dev/lint` | `gofmt -l .` (must print nothing) + `go vet ./...` | lint |
| `dev/vuln` | `govulncheck ./...` | vulnerability scan; a required gate |
| `dev/fmt` | `gofmt -w .` | format |
| `dev/android-test` | `gradle -p android test` | Android JVM tests |
| `dev/android-lint` | `gradle -p android lint` | Android lint; the `NewApi` check must not fire |
| `dev/apk` | `gradle -p android assembleRelease` | release APK; signing comes from env vars `LLM_HUB_KEYSTORE_FILE`, `LLM_HUB_KEYSTORE_PASSWORD`, `LLM_HUB_KEY_ALIAS`, `LLM_HUB_KEY_PASSWORD` (see §13); when `LLM_HUB_KEYSTORE_FILE` is unset the target builds `assembleDebug` instead and prints a notice that the artifact is not usable for self-update |
| `dev/shell` | interactive shell in the container | development |

The single race-testing wording everywhere is `go test -race ./...` in the
container; there are no cgo packages, so no qualifier is needed.

### 4.3 Devcontainer rules

- All builds, tests, lint, the vulnerability scan and the APK build happen
  inside the container; the host is never used.
- Non-interactive invocation from an agent:
  `script -qec "make dev/<target>" /dev/null`.
- Go dependencies are pinned in `go.mod`/`go.sum`; vendoring is not required,
  but the build in the container must work without network access after
  `go mod download`.
- The Android SDK lives in the same devcontainer; if the image grows too
  heavy, a separate `android-build` container with the same "container only"
  rule is acceptable (§20).

## 5. Configuration

### 5.1 Locations and environment

- `DATA_DIR` — hub writable state (default `/var/lib/llm-hub`, env
  `LLM_HUB_DATA_DIR`). Mode 0700. Contains `usage.db` (mode 0600) and the
  monitor APK when configured.
- Config file — `config.json`, mode 0600, written atomically
  (temp file + rename). Path resolution order: `-config <path>` command-line
  flag, then env `LLM_HUB_CONFIG`, then default `/etc/llm-hub/config.json`.
- Environment variables for secrets (consulted only when the corresponding
  `*_file` field is absent in the config):
  - `LLM_HUB_ADMIN_TOKEN` — the admin token (when `admin_token_file` is
    absent or null).
  - `LLM_HUB_MONITOR_TOKEN` — the monitor token (when `monitor_token_file` is
    absent or null).
- Gateway API keys are file-based only in v1 (`api_key_file` per gateway);
  there is no env override for them.

### 5.2 Field reference

Every field: name, JSON type, default, unit, effect. Fields not present in the
file take the default.

#### Top level

| Field | Type | Default | Unit | Effect |
|---|---|---|---|---|
| `listen` | string | `"0.0.0.0:8095"` | — | Address of the main TLS listener (`host:port`). Configure to a LAN-facing address or `127.0.0.1` as needed; firewall recommendation in §14 |
| `admin_token_file` | string \| null | null | — | 0600 file with the admin token. Null and no `LLM_HUB_ADMIN_TOKEN` → fail-closed mutations (§10) |
| `monitor_token_file` | string \| null | null | — | 0600 file with the read-only monitor token. Null and no `LLM_HUB_MONITOR_TOKEN` → `/api/monitor/*` returns 503 (§10) |
| `sessions_max` | integer | 10000 | sessions | Max entries in the session pin table (LRU bound) |
| `session_ttl_s` | integer | 0 | seconds | Web session TTL (§10.2): 0 = no forced expiry (the session lives in `sessions.db` until revoked — owner directive 2026-12-31); positive = expiry after that many seconds; negative is a validation error |
| `max_concurrent_requests` | integer | 256 | requests | Global in-flight limit for `/v1/chat/completions`; exceeded → 429 |
| `admin_ips` | array of strings | `[]` | — | When non-empty, requests carrying or issuing admin credentials are accepted only from these IPs/CIDRs; empty = any |
| `tls` | object | see below | — | TLS settings |
| `gateways` | array | `[]` | — | Upstream gateways |
| `aliases` | array | `[]` | — | Model aliases |
| `agent_routing` | object | see below | — | Agent routing |
| `proxy_tokens` | array | `[]` | — | Proxy tokens (one `token_file` per entry) |
| `policy` | object | see below | — | Paid/external policy, budgets |
| `tool_policy` | object | see below | — | Toolcall policy |
| `health` | object | see below | — | Probes, health, model discovery |
| `prices` | object | `{}` | — | Prices per million tokens, keyed by `gateway/model` |
| `monitor` | object | see below | — | Monitor app self-update |
| `limits` | object | see below | — | DoS and resource limits |
| `relay` | object | see below | — | Remote access relay (§11) |

#### `tls`

| Field | Type | Default | Unit | Effect |
|---|---|---|---|---|
| `enabled` | boolean | true | — | `false` = plain HTTP on `listen` (local debugging only; startup warning). Default is TLS |
| `cert_file` | string | `""` | — | Server certificate; required when `enabled` |
| `key_file` | string | `""` | — | Server private key; required when `enabled` |
| `min_version` | string | `"1.2"` | — | Minimum TLS version: `"1.2"` or `"1.3"`; below 1.2 is rejected |
| `plain_listen` | string \| null | null | — | Optional separate debug HTTP listener (e.g. `127.0.0.1:8096`). Serves exactly `GET /healthz` unauthenticated; every other path → 403 with an explanatory body. Never used for authenticated traffic |

#### `gateways[]`

| Field | Type | Default | Unit | Effect |
|---|---|---|---|---|
| `id` | string | required | — | Unique gateway id (`gateway-a`, `gateway-b`, `local-rig` in examples) |
| `name` | string | `""` | — | Display name; empty = use `id` |
| `kind` | string | `"openai"` | — | `"openai"` or `"rig"` |
| `base_url` | string | required | — | Gateway base URL; scheme `http` or `https` only (§5.4) |
| `api_key_file` | string \| null | null | — | 0600 file with the gateway key; null = send no key |
| `paid` | boolean | false | — | Gateway is subject to budgets (§7.5) |
| `external` | boolean | false | — | Gateway is outside the perimeter; marked in journal/stats/UI; hidden from `/v1/models` while `external_enabled=false` (§6.1) |
| `enabled` | boolean | true | — | Gateway participates in discovery, probing and routing |
| `timeout_s` | number | 120 | s | Total upstream request timeout |
| `connect_timeout_s` | number | 5 | s | Connection establishment timeout |
| `max_inflight` | integer \| null | null | requests | Saturation threshold for this gateway; null = unlimited |
| `weight` | integer | 1 | — | Weight for the `weighted` strategy; applies when > 0 |
| `allow_classes` | array \| null | null | — | Agent classes allowed to route here; null/absent = no restriction. Requests with no resolved agent class bypass this check (§7.4) |
| `allow_model_start` | boolean | false | — | RESERVED, not implemented in v1: if the rig model is not loaded, that gateway/model is unavailable; the hub never starts models (§8.4) |

#### `aliases[]`

| Field | Type | Default | Unit | Effect |
|---|---|---|---|---|
| `id` | string | required | — | Unique alias id; presented in `/v1/models` as a model |
| `strategy` | string | `"priority"` | — | `priority`, `round_robin`, `least_inflight`, `weighted`, `fastest` (§7.3) |
| `chain` | array of strings | required | — | Ordered `"gateway/model"` elements; the candidate set |
| `primary_gateway` | string \| null | null | — | Manual primary gateway for this alias: a gateway id present in `chain`; new pins prefer it (§7.3). Edited from web settings |
| `session.affinity` | string | `"auto"` | — | `"auto"` = compute the session key; `"off"` = never pin |
| `session.ttl_idle_s` | number | 1800 | s | Pin idle TTL |
| `session.ttl_max_s` | number | 86400 | s | Pin total-age TTL |

#### `agent_routing`

| Field | Type | Default | Effect |
|---|---|---|---|
| `resolvers` | array | `["header_class","header_tier","token_class","user_agent"]` | Ordered active resolvers (§7.4); empty array disables agent routing |
| `class_default_alias` | object | `{}` | Map agent class → tier alias id |
| `agent_registry` | object | `{}` | Map agent name (`user` field) → tier alias id |

#### `proxy_tokens[]`

| Field | Type | Default | Effect |
|---|---|---|---|
| `id` | string | required | Unique token id; used as the audit actor for its requests |
| `token_file` | string | required | 0600 file with the token value |
| `class` | string \| null | null | Agent class of this token; null = no class |

#### `policy`

| Field | Type | Default | Effect |
|---|---|---|---|
| `external_enabled` | boolean | true | `false` = kill-switch: external gateways are instantly excluded from routing and hidden from `/v1/models` |
| `on_exhausted` | string | `"fallback"` | `"fallback"` (next eligible chain element) or `"reject"` (refuse with `budget_exhausted`, §7.5) |
| `budgets[].scope` | string | required | Gateway id the budget applies to |
| `budgets[].daily_tokens` | integer \| null | null | Daily token cap (local day); null = unlimited |
| `budgets[].monthly_cost_usd` | number \| null | null | Monthly cost cap in USD (local month, from prices); null = unlimited |
| `allow_classes` | object | `{}` | Map gateway id → array of allowed agent classes (the policy-level form of `gateways[].allow_classes`). Precedence: a per-gateway `gateways[].allow_classes`, when set, overrides the policy list for that gateway; unset → inherit the policy list for that gateway; neither set → no restriction |

#### `tool_policy`

Absent block = the feature is off. Present block:

| Field | Type | Default | Effect |
|---|---|---|---|
| `mode` | string | `"observe"` | `off` (pass-through, no analysis), `observe` (track only), `enforce` (apply rules) |
| `on_blocked` | string | `"abort"` | Action on a blocked `deny`: `abort` (break the stream with a clear error), `finish` (end the stream with `finish_reason: stop` and a textual note), `strip` (drop the tool_call from the stream; the client may see an incomplete assembly — use deliberately) |
| `unknown_tool` | string | `"deny"` | Model called a tool absent from the request `tools` (hallucination): `deny` or `allow` |
| `limits.per_request` | integer \| null | null | Max tool calls per request |
| `limits.per_session_hour` | integer \| null | null | Max tool calls per session per hour |
| `limits.repeat_streak` | integer \| null | null | Loop detection: same tool N times in a row → block |
| `rules[]` | array of objects | `[]` | Ordered rules, first match wins: `{scope, tools, action}`; scope `*`, `gateway:<id>`, `model:<id>`, `alias:<id>`, `class:<name>`; tools: exact name, `prefix*`, `*suffix`, `*`; action `allow`, `deny`, `filter_request` |

#### `health`

| Field | Type | Default | Unit | Effect |
|---|---|---|---|---|
| `probes_enabled` | boolean | true | — | Per-model probes on/off |
| `probe_interval_s` | number | 60 | s | Probe cycle for every model of every enabled gateway; probes are staggered evenly across the interval (§8.2) |
| `probe_max_tokens` | integer | 16 | tokens | `max_tokens` of a probe request |
| `probe_daily_token_cap` | integer | 20000 | tokens/day | Daily probe token budget; when exhausted, probes stop until the next local day |
| `fail_threshold` | integer | 2 | failures | Consecutive probe failures → `down` |
| `recover_threshold` | integer | 2 | successes | Consecutive probe successes → `up` |
| `retry_statuses` | array | `[429,500,502,503,504]` | — | Upstream statuses that count as failure for health and allow failover |
| `models_refresh_s` | number | 60 | s | Model discovery polling interval (§8.1) |
| `degraded_error_rate_pct` | number | 25 | % | Real-request failure rate at/above which a probe-healthy gateway is `degraded` |
| `degraded_window_s` | number | 300 | s | Trailing window for the failure rate |

#### `prices`

Object keyed by `"gateway/model"`: `{"in_per_m": number, "out_per_m": number,
"cache_per_m": number}` — USD per million tokens (input, output, cached);
missing entry = 0. Managed at runtime via `GET/PUT /api/stats/prices` (§10).

#### `monitor`

| Field | Type | Default | Effect |
|---|---|---|---|
| `apk_path` | string \| null | null | Path to the monitor APK served for self-update (§13). Null = `/api/monitor/version` and `/api/monitor/apk` return 404 with an explanatory body. There is no upload endpoint; the file is placed by the operator |

#### `limits`

| Field | Type | Default | Unit | Effect |
|---|---|---|---|---|
| `max_body_bytes` | integer | 10485760 | bytes | Max request body; exceeded → 413. Enforced on EVERY request body — `/v1/chat/completions` and every `/api/*` endpoint, `POST /api/login` included — via `http.MaxBytesReader` in the api middleware (§17.9 step 2) |
| `read_header_timeout_s` | number | 10 | s | Time allowed to read request headers (slowloris defense) |
| `idle_timeout_s` | number | 120 | s | Idle timeout of keep-alive connections |
| `stream_max_duration_s` | number | 1800 | s | Max duration of one streaming response; exceeded → the hub cancels the upstream and closes the client stream |
| `stream_max_bytes` | integer | 268435456 | bytes | Max bytes proxied from one upstream response; exceeded → cancel and close |
| `sse_clients_max` | integer | 64 | clients | Max concurrent SSE connections (`/api/events` + `/api/monitor/events` combined); a new one beyond the cap → 503 |
| `auth_throttle.attempts_per_minute` | integer | 10 | attempts | Failed auth attempts per source IP per trailing 60 s window; at/above the threshold → 429 on the login and admin scopes only |
| `auth_throttle.retry_after_s` | integer | 60 | s | `Retry-After` value on throttle 429 |

#### `relay` (§11)

| Field | Type | Default | Unit | Effect |
|---|---|---|---|---|
| `enabled` | boolean | false | — | `false` = the relay feature is fully off |
| `url` | string | `""` | — | `wss://host:port/tunnel`; `ws://` is allowed only for loopback development URLs (validated at startup) |
| `tunnel_token_file` | string | `""` | — | 0600 file with the tunnel token (hub → relay authentication; the ONLY credential sent on the tunnel) |
| `ca_file` | string | `""` | — | CA that signs the relay certificate; the hub pins it. Required for non-loopback URLs; silent fallback to system trust is forbidden |
| `heartbeat_s` | number | 15 | s | Ping/pong interval on the tunnel; 2 missed pongs → reconnect |
| `backoff_min_s` | number | 1 | s | Reconnect backoff start |
| `backoff_max_s` | number | 60 | s | Reconnect backoff cap |
| `client_header` | string | `"X-Hub-Relay"` | — | Reference name of the relay's client-leg header, carried in the provisioning QR (§11.5). Informational at the hub: the hub never checks it — the client-leg credential belongs to the relay |

### 5.3 Example configuration

The example is internally consistent: every chain element references a gateway
defined above it, every alias id appears once, and the `/v1/models` example in
§6.1 lists exactly these models and aliases.

```json
{
  "listen": "0.0.0.0:8095",
  "admin_token_file": "/etc/llm-hub/keys/admin.token",
  "monitor_token_file": "/etc/llm-hub/keys/monitor.token",
  "sessions_max": 10000,
  "session_ttl_s": 0,
  "max_concurrent_requests": 256,
  "admin_ips": [],
  "tls": {
    "enabled": true,
    "cert_file": "/etc/llm-hub/tls/server.crt",
    "key_file": "/etc/llm-hub/tls/server.key",
    "min_version": "1.2",
    "plain_listen": null
  },
  "gateways": [
    {
      "id": "gateway-a",
      "name": "Gateway A",
      "kind": "openai",
      "base_url": "https://gateway-a.example.invalid/v1",
      "api_key_file": "/etc/llm-hub/keys/gateway-a.key",
      "paid": true,
      "external": true,
      "enabled": true,
      "timeout_s": 120,
      "connect_timeout_s": 5,
      "max_inflight": 8,
      "weight": 100
    },
    {
      "id": "gateway-b",
      "name": "Gateway B",
      "kind": "openai",
      "base_url": "https://gateway-b.example.invalid/v1",
      "api_key_file": "/etc/llm-hub/keys/gateway-b.key",
      "paid": true,
      "external": true,
      "enabled": true,
      "timeout_s": 120,
      "connect_timeout_s": 5,
      "max_inflight": 8,
      "weight": 50
    },
    {
      "id": "local-rig",
      "name": "Local rig",
      "kind": "rig",
      "base_url": "http://192.0.2.10:8080/v1",
      "api_key_file": "/etc/llm-hub/keys/local-rig.key",
      "enabled": true,
      "timeout_s": 120,
      "connect_timeout_s": 5,
      "max_inflight": 2,
      "weight": 1
    }
  ],
  "aliases": [
    {
      "id": "smart",
      "chain": ["gateway-a/model-pro", "gateway-b/model-pro"],
      "primary_gateway": "gateway-a"
    },
    {
      "id": "balanced",
      "chain": ["gateway-a/model-flash", "gateway-b/model-flash"]
    },
    {
      "id": "fast",
      "chain": ["local-rig/model-small"]
    },
    {
      "id": "flash-2",
      "strategy": "priority",
      "chain": [
        "gateway-a/model-flash-2",
        "gateway-b/model-flash-2-alt"
      ],
      "session": {
        "affinity": "auto",
        "ttl_idle_s": 1800,
        "ttl_max_s": 86400
      }
    }
  ],
  "agent_routing": {
    "resolvers": ["header_class", "header_tier", "token_class", "user_agent"],
    "class_default_alias": {
      "scout": "smart",
      "rework": "balanced",
      "verify": "balanced",
      "release": "fast"
    },
    "agent_registry": {
      "explore": "smart",
      "general": "balanced"
    }
  },
  "proxy_tokens": [
    {
      "id": "default",
      "token_file": "/etc/llm-hub/keys/proxy.token",
      "class": null
    },
    {
      "id": "scout",
      "token_file": "/etc/llm-hub/keys/scout.token",
      "class": "scout"
    }
  ],
  "policy": {
    "external_enabled": true,
    "on_exhausted": "fallback",
    "budgets": [
      {
        "scope": "gateway-a",
        "daily_tokens": 2000000,
        "monthly_cost_usd": 50.0
      }
    ],
    "allow_classes": {
      "gateway-a": ["scout"]
    }
  },
  "tool_policy": {
    "mode": "enforce",
    "on_blocked": "abort",
    "unknown_tool": "deny",
    "limits": {
      "per_request": 50,
      "per_session_hour": 500,
      "repeat_streak": 5
    },
    "rules": [
      {"scope": "gateway:gateway-a", "tools": ["*"], "action": "filter_request"},
      {"scope": "class:scout", "tools": ["tracker_*", "ssh_*", "browser_*"], "action": "deny"},
      {"scope": "*", "tools": ["delete*", "*delete", "rm*"], "action": "deny"}
    ]
  },
  "health": {
    "probes_enabled": true,
    "probe_interval_s": 60,
    "probe_max_tokens": 16,
    "probe_daily_token_cap": 20000,
    "fail_threshold": 2,
    "recover_threshold": 2,
    "retry_statuses": [429, 500, 502, 503, 504],
    "models_refresh_s": 60,
    "degraded_error_rate_pct": 25,
    "degraded_window_s": 300
  },
  "prices": {
    "gateway-a/model-pro": {"in_per_m": 3.0, "out_per_m": 15.0, "cache_per_m": 0.3},
    "gateway-a/model-flash": {"in_per_m": 0.35, "out_per_m": 1.4, "cache_per_m": 0.03},
    "gateway-a/model-flash-2": {"in_per_m": 0.27, "out_per_m": 1.1, "cache_per_m": 0.02},
    "gateway-b/model-pro": {"in_per_m": 2.5, "out_per_m": 12.0, "cache_per_m": 0.25},
    "gateway-b/model-flash": {"in_per_m": 0.3, "out_per_m": 1.2, "cache_per_m": 0.03},
    "gateway-b/model-flash-2-alt": {"in_per_m": 0.27, "out_per_m": 1.1, "cache_per_m": 0.02},
    "local-rig/model-small": {"in_per_m": 0.0, "out_per_m": 0.0, "cache_per_m": 0.0}
  },
  "monitor": {
    "apk_path": "/var/lib/llm-hub/llm-hub-monitor.apk"
  },
  "limits": {
    "max_body_bytes": 10485760,
    "read_header_timeout_s": 10,
    "idle_timeout_s": 120,
    "stream_max_duration_s": 1800,
    "stream_max_bytes": 268435456,
    "sse_clients_max": 64,
    "auth_throttle": {
      "attempts_per_minute": 10,
      "retry_after_s": 60
    }
  },
  "relay": {
    "enabled": false,
    "url": "wss://relay.example.invalid/tunnel",
    "tunnel_token_file": "/etc/llm-hub/keys/relay-tunnel.key",
    "ca_file": "/etc/llm-hub/keys/relay-ca.pem",
    "heartbeat_s": 15,
    "backoff_min_s": 1,
    "backoff_max_s": 60,
    "client_header": "X-Hub-Relay"
  }
}
```

### 5.4 Validation (at load, after every reload)

- The config is admin-trusted input: it is written by the owner or through the
  admin-authenticated API. It is not attacker input, but it is still validated
  to fail fast on owner mistakes.
- Uniqueness: gateway `id`s, alias `id`s and proxy-token `id`s are unique.
- `base_url`: scheme is `http` or `https` (no other schemes — SSRF surface);
  host is non-empty. A violation is a startup error.
- Key and token files: each `api_key_file`, `admin_token_file`,
  `monitor_token_file`, `proxy_tokens[].token_file` and relay token file must
  exist and be readable when set; a missing gateway key file marks that
  gateway `misconfigured` (the server keeps running). A missing or unreadable
  `admin_token_file`/`monitor_token_file`/`proxy_tokens[].token_file` (set in
  the config but absent on disk, after the §5.1 env fallback) is a startup
  error — fail fast on explicitly configured secrets. When `admin_token_file`
  is absent and `LLM_HUB_ADMIN_TOKEN` is unset, the server runs in the
  fail-closed mode of §10.1 (not an error); the same applies to the monitor
  token.
- TLS: when `enabled`, `cert_file`/`key_file` must exist and parse, otherwise
  the server does not start (clear error). `min_version` ≥ 1.2. `plain_listen`
  is allowed only as an explicit debug setting; a startup warning is logged.
- Aliases: every chain element must reference an existing gateway — a chain
  element with an unknown gateway prefix is a startup error. A chain element
  whose model is not in the discovered model list of that gateway produces a
  warning (the model may simply be undiscovered yet); the alias stays
  functional for its other elements.
- `primary_gateway` must be an existing gateway id that appears in the alias
  `chain` (startup error otherwise).
- `agent_routing`: resolver names come from the allowed set
  (`header_class`, `header_tier`, `token_class`, `user_agent`); every tier in
  `class_default_alias` and `agent_registry` must exist among alias ids; every
  `proxy_tokens[].class` must be a key of `class_default_alias` or null.
- `policy`: budget `scope` values reference existing gateways;
  `allow_classes` keys reference existing gateways; `on_exhausted` is
  `fallback` or `reject`.
- `tool_policy`: `mode` ∈ `off|observe|enforce`; `on_blocked` ∈
  `abort|finish|strip`; `unknown_tool` ∈ `deny|allow`; rule scopes
  (`gateway:`, `model:`, `alias:`, `class:`) reference existing entities;
  tool patterns must parse (exact, `prefix*`, `*suffix`, `*`).
- `relay`: the block is absent or `{"enabled": false}` → valid, relay off.
  If `url` or `tunnel_token_file` is set, BOTH must be set — a partially
  filled block (a url without a tunnel token file, or the reverse) is a
  startup error (fail fast), even when `enabled=false`. `client_header`
  and the numeric fields have defaults and do not participate in the
  completeness rule. When `enabled=true`: `url` scheme is `wss://` (or
  `ws://` only for loopback hosts `127.0.0.1`, `localhost`, `::1`), and
  `ca_file` must be set unless the URL is loopback.
- `admin_ips` entries are valid IP addresses or CIDRs.
- `monitor.apk_path`: when set, a missing or unreadable file at request time →
  the self-update endpoints return 404 with an explanatory body (no startup
  failure).

### 5.5 Reload and secret handling

- Hot reload: the config is re-read when the file mtime changes or on
  `SIGHUP`; model discovery refreshes on every reload (§8.1).
- A broken config is never applied: the previous working version stays, the
  error is logged and returned by the API.
- Changes made through the REST API are written atomically to the file and
  take effect immediately (no restart).
- Certificate reload: the TLS pair is reloaded when `cert_file`/`key_file`
  change on disk, without a restart.
- Keys and tokens are read into memory, never returned by the API (mask of
  the form `sk-…abcd`), never written to logs or to the journal, and never
  compared with plain `==`: all token comparisons hash both sides with SHA-256
  and use `crypto/subtle.ConstantTimeCompare` (§10). Token rotation
  procedures live in the deploy documentation (§14).

## 6. Proxy pipeline

### 6.1 Endpoints

#### `GET /v1/models`

Auth: any configured proxy token or the admin token; when no token is
configured at all (no `admin_token_file`/env and no `proxy_tokens`), the
endpoint answers without authentication (documented local mode).

The list reflects routability, not raw configuration:

- Models of enabled gateways, as `gateway/model`, `owned_by` = gateway id,
  `context_length` when the gateway provides it. Health does not affect
  listing: `up`, `degraded`, `down` and `misconfigured` gateways all stay
  listed.
- External gateways are hidden while `policy.external_enabled=false`.
- A request authorized by a class token (`proxy_tokens` entry with a `class`)
  sees only gateways whose `allow_classes` permits that class or that have no
  `allow_classes`.
- Aliases are always listed as ordinary models (`owned_by` = `llm-hub`); an
  alias is a single model id that hides balancing, health and affinity behind
  it.

Example response, consistent with the §5.3 configuration:

```json
{"object": "list", "data": [
  {"id": "gateway-a/model-pro", "object": "model", "owned_by": "gateway-a", "context_length": 1048576},
  {"id": "gateway-a/model-flash", "object": "model", "owned_by": "gateway-a", "context_length": 1048576},
  {"id": "gateway-a/model-flash-2", "object": "model", "owned_by": "gateway-a", "context_length": 131072},
  {"id": "gateway-b/model-pro", "object": "model", "owned_by": "gateway-b", "context_length": 524288},
  {"id": "gateway-b/model-flash", "object": "model", "owned_by": "gateway-b", "context_length": 524288},
  {"id": "gateway-b/model-flash-2-alt", "object": "model", "owned_by": "gateway-b"},
  {"id": "local-rig/model-small", "object": "model", "owned_by": "local-rig"},
  {"id": "smart", "object": "model", "owned_by": "llm-hub"},
  {"id": "balanced", "object": "model", "owned_by": "llm-hub"},
  {"id": "fast", "object": "model", "owned_by": "llm-hub"},
  {"id": "flash-2", "object": "model", "owned_by": "llm-hub"}
]}
```

#### `POST /v1/chat/completions`

Auth: same rule as `/v1/models`. Model resolution by the `model` field:

- `"gateway/model"` — strictly through the named gateway, no switching: the
  request goes to that gateway or fails with its error.
- An explicit model (a `gateway/model` id or an exact alias id) always wins:
  agent routing never redirects it (§7.4).
- An alias — selection by the alias `strategy` and the session pin (§7); the
  default `priority` picks the first eligible variant of the chain.
- Paid and external models follow §7.5: budgets for `paid` gateways, marks
  and the global kill-switch for `external` gateways, `allow_classes`
  admission per request.
- Unknown model or alias name → 404 with `{"error": "unknown_model",
  "message": "..."}`. Malformed request structure (not valid JSON for the
  OpenAI chat shape, missing `model`, `messages` not a list) → 400 with
  `{"error": "malformed_request", "message": "..."}`.

Error envelope for all `/v1/*` rejections: `{"error": "<code>", "message":
"<human-readable text>"}` with codes `unknown_model` (404),
`malformed_request` (400), `body_too_large` (413), `budget_exhausted` (429,
no `Retry-After`), `saturated` (429, `Retry-After: 1`), `upstream_error`
(502 — used when every eligible variant failed before the first token and
no upstream produced a response; when an upstream did answer, its status
code and body are proxied unchanged instead).

Body handling:

- The request body is read into memory once (needed for the session hash and
  failover retries) and reused along the chain; it is never re-read.
- Bodies larger than `limits.max_body_bytes` → 413 `body_too_large`.
- By default the body is proxied to the upstream unmodified.
- When a `filter_request` toolcall rule matches (§6.4), the body is rebuilt
  once before the upstream call: matching tools are removed from the `tools`
  list and `Content-Length` is recalculated. The rebuild happens per request,
  never per chunk, and only when a rule actually matches.

Header handling: request headers are proxied unmodified except the
`Authorization` header, which is replaced with the selected gateway's key (or
removed when the gateway has no key), and hop-by-hop headers, which are
dropped per HTTP semantics. The response, including the SSE stream, is
proxied as-is with an immediate `Flush` on every chunk.

In-flight metrics collected while streaming: time to first token (TTFT),
total time, `usage` from the response (or an estimate from SSE chunks when
the gateway sends none — marked as an estimate in the API/UI), tokens per
second; the per-model in-flight and emitted-token counters feed the dashboard
series (§9).

Resource limits applied on this endpoint (§5.2 `limits`): body size (413),
`read_header_timeout_s`, `idle_timeout_s`, `stream_max_duration_s` and
`stream_max_bytes` (cancel upstream, close client stream), and the global
`max_concurrent_requests` semaphore (exceeded → 429 `saturated` with
`Retry-After: 1`).

### 6.2 Failover

- Retry on the next eligible chain variant happens only for errors before the
  first token: connection error, timeout, stream break, or an upstream status
  in `health.retry_statuses`.
- After the stream has started, switching is forbidden (a retry would
  duplicate generation).
- Return to the primary variant is automatic via health hysteresis
  (`recover_threshold`, §8.3), plus the manual per-alias
  `aliases.primary_gateway` from web settings (§7.3).
- The journal records the chosen gateway/model, the alias, the failover flag
  and the failed origin (§9).

### 6.3 Health and the rig gateway

- Gateway and model statuses are `up`, `degraded`, `down`, `misconfigured`
  (§8.3). `degraded` remains eligible for routing but sorts after `up` in the
  `priority` strategy.
- `kind=rig` gateways get an additional `/api/state` check: engine up, model
  loaded. A rig model is routable only when the engine is up and that model is
  the loaded one.
- The hub never starts models on the rig. `allow_model_start` is a reserved
  flag, not implemented in v1: when the rig model is not loaded, that
  gateway/model is simply unavailable, and no start attempt is made.

### 6.4 Toolcall policy

The response stream is already parsed for metrics; the same incremental scan
assembles `tool_calls` (the tool name arrives before the arguments; arguments
arrive across chunks). Control lives in the `tool_policy` block (§5.2) and at
runtime in `GET/PUT /api/toolpolicy` (§10).

Tracking (all modes except `off`):

- Assembly of every tool_call from stream chunks (id, name, arguments).
- Journal: called tools and blocked attempts (name, rule, reason) (§9).
- Statistics `GET /api/toolcalls`: calls and blocks by tool, model, gateway
  and agent class; top tools over a window (§9).
- Live `toolcall` event in `/api/events` (with the blocked flag) — the
  dashboard shows tool calls per minute, blocks and top tools.

Rules and modes:

- `mode`: `off` (pass-through, no analysis), `observe` (tracking only),
  `enforce` (apply rules).
- Rules apply by first match; scope: `*`, `gateway:`, `model:`, `alias:`,
  `class:`; tool name patterns: exact, `prefix*`, `*suffix`, `*`.
- Actions: `allow`, `deny` (block at the response), `filter_request` (remove
  the tool from the request `tools` — the model never sees it and the
  description never leaves the perimeter).
- `on_blocked` for `deny`: `abort` (break the stream with a clear error —
  default), `finish` (end the stream with `finish_reason: stop` and a textual
  note), `strip` (drop the tool_call from the stream; deliberate use only:
  the client may receive an incomplete argument assembly).
- Limits: `per_request`, `per_session_hour`, `repeat_streak` (loop detection:
  the same tool N times in a row).
- `unknown_tool`: the model called a tool absent from the request `tools`
  (hallucination) — `deny` or `allow`.
- Kill-switch: rule `{"scope": "*", "tools": ["*"], "action": "deny"}` (or
  `filter_request` for `*`) instantly stops all tool calls; it is editable
  through `PUT /api/toolpolicy` from the web settings page.

Scenarios (acceptance material for §15):

1. Perimeter: an external gateway receives requests already stripped of
   internal tool descriptions (`filter_request`), and any tool it still calls
   is blocked — internal tool descriptions never leave the perimeter.
2. Agent classes: scouts are denied mutation tools (tracker writes, ssh,
   browser), the implementer is allowed, the releaser may commit but not
   push.
3. Looping: an agent calls one tool 5 times in a row with no progress —
   blocked with a clear error and a journaled event.
4. Paid budget: per-session/hour tool-call limits stop tool loops before the
   money budget burns.
5. Learning: a week in `observe` — statistics only; the tool top list builds
   an allowlist; then `enforce` is switched on.
6. Hybrid: dangerous patterns (`delete*`, `*delete`, `rm*`) are always
   `deny`; the rest is `allow`.
7. Emergency stop: `enforce` + `deny *` kills all tool calls with one
   settings change.

### 6.5 Performance budget

The hub sits in the generation chain and must not be noticeable. Targets:

- Overhead per request (excluding upstream time): p50 ≤ 1 ms, p99 ≤ 5 ms.
- SSE chunk transit: ≤ 100 µs; zero allocations per chunk in the steady state
  (pools).
- TTFB: the hub adds at most one flush to the upstream's first byte.
- Memory: RSS ≤ 100 MB at ~100 parallel streams; idle CPU below one percent
  of a core.

Means:

- The request body is read into memory once (session hash, failover retry),
  with a size limit; it is reused along the chain.
- SSE proxy: streaming copy with immediate `Flush` and an incremental
  line-oriented scanner; a full unmarshal of chunks on the hot path is
  forbidden — the light scanner extracts only the needed fields
  (`tool_calls`, `usage`, `finish_reason`).
- `sync.Pool` for buffers, scanners and JSON builders; atomic in-flight and
  token counters; no mutexes on the request path.
- Config and routing tables are immutable snapshots under an
  `atomic.Pointer`, atomically swapped on reload: a request reads a ready
  table and computes nothing at reload time.
- `http.Client` with connection reuse (keep-alive, tuned `Transport`,
  per-host limits).
- The journal and history rings are asynchronous: the request hands the
  record to a channel, a background worker batches into SQLite; when the
  channel is full the record is dropped with a counter, but the response is
  never blocked.
- A global request semaphore protects memory (`limits.max_concurrent_requests`).
- Runtime metrics (goroutines, heap, GC pauses) and hub overhead (time to the
  upstream's first byte minus the client's) are exposed in `/api/status`.
- pprof endpoints are served only under the admin token.

Verification: Go benchmarks of the hot path (chunk transit, scanner, session
hash, tool_call assembly, journal transaction) run in the gates; an e2e run
against fake gateways measures p50/p99 overhead with a regression tolerance
(§15).

## 7. Sessions, balancing, agent routing, budgets

### 7.1 Session identification

A dialog (several consecutive `chat/completions` calls from one client) is
pinned to one gateway so that the middle of a conversation does not migrate
between models. The session key is computed in priority order:

1. `X-Session-Id` header — explicit. Normalization: trim ASCII whitespace,
   truncate to 128 bytes without splitting a UTF-8 sequence, case preserved.
2. The `user` field of the request body (OpenAI-compatible), when set.
3. Prefix heuristic: SHA-256 of the alias id plus a serialization of the
   first message of all messages except the last user message (role +
   text, at most 16 KiB) — consecutive requests of one dialog share the
   opener, so they derive the same key.
4. No prefix (a single message) — the key is taken from the full body; the
   session is marked `ephemeral`: a statistics-only record with no pin, that
   expires 600 s after its last request.
5. `session.affinity: "off"` on the alias — no key is computed at all.

Only the hash is stored: message content is never logged and never stays in
memory past the key computation. The key chain is implemented by the router
(`router.SessionKey`, Appendix A A.5); the proxy extracts the raw inputs
(headers, `user` field, message serialization) and calls it.

### 7.2 Pin table (in memory)

`key → {alias, gateway/model, first_ts, last_ts, requests, tokens}`:

- LRU bounded by `sessions_max` (default 10000) plus TTLs: idle
  `ttl_idle_s` (default 1800) or total age `ttl_max_s` (default 86400) — the
  pin is dropped and the next request is balanced anew.
- Server restart resets the pins (sessions rebalance).
- Manual pin reset from web settings: `DELETE /api/sessions/{id}` (§10).
- Ephemeral sessions (7.1 item 4) never create pins; they appear in
  `/api/sessions` with `ephemeral: true` and expire after 600 s.

### 7.3 Gateway selection (balancing)

For every request to an alias:

1. Candidates are the chain elements; `down` and `misconfigured` elements are
   dropped (health from §8), as are saturated ones (`inflight >=
   max_inflight`, when set). `degraded` elements stay eligible.
2. If the session is pinned and its gateway is healthy (`up` or `degraded`)
   and not saturated, the pin is followed: affinity beats strategy.
3. Otherwise the alias `strategy` decides:
   - `priority` (default) — the first eligible element in chain order;
     elements with status `up` sort before elements with status `degraded`
     (within the same status, chain order).
   - `round_robin` — a carousel pointer over the eligible elements.
   - `least_inflight` — the minimum current in-flight count (tie: chain
     order).
   - `weighted` — smooth weighted round-robin (the classic smooth WRR
     algorithm):
     ```
     state per gateway g: weight w[g] (> 0, default 1), current_weight cw[g] = 0
     on each selection over the eligible set E (in chain order):
       1. for every g in E:            cw[g] += w[g]
       2. best = argmax(cw[g]) over E;  tie -> the earliest in chain order
       3.                               cw[best] -= sum(w[g] for g in E)
       4. return best
     ```
   - `fastest` — the maximum EWMA of tok/s with a 60 s half-life. Per
     gateway, keep `ewma` (tok/s) and `last_update` (time). On each completed
     request (real or probe) with observed speed `x` (tok/s) at time `t`:
     ```
     dt = t - last_update
     ewma += (x - ewma) * (1 - 2^(-dt/60))
     last_update = t
     ```
     Pick the maximum `ewma`; tie → chain order. Gateways with no completed
     request yet sort after those with data (chain order among themselves).
4. The pin is updated with the selected gateway; the selection reason
   (`affinity`, `strategy:<name>`, `failover`) is written to the journal.
5. Failover (before the first token) excludes the failed gateway for this
   request; the pin moves to the actual executor.
6. The manual `primary_gateway` acts on new pins only; existing pins live out
   their TTL or until their gateway turns unhealthy (a smooth migration
   without a spike).
7. Saturation: when no element is eligible, respond 429 with
   `Retry-After: 1` and body `{"error": "saturated", "message": "..."}`. There
   is no internal queue in the first version — an honest refusal is better
   than a silent timeout. Budget-exhausted rejects are distinct: body
   `{"error": "budget_exhausted", "message": "..."}` with no `Retry-After`
   (§7.5).

### 7.4 In-flight, visibility, agent routing

In-flight counters per gateway and per model (increment on start, decrement
on completion or error): per gateway they drive `least_inflight` and
saturation; per model they drive the load series (§9). Both are exposed in
`/api/status` and `/api/monitor/state` and shown on dashboards.

Active sessions: `GET /api/sessions` returns masked hash prefixes, alias,
gateway/model, age, request count, token count, agent class and the ephemeral
flag — read-only; pin resets require admin.

Agent routing: models differ in capability, and different agent types need
different tiers. All four mechanisms are implemented at once; which are active
and in which order is configuration (`agent_routing.resolvers`). Tiers are
ordinary aliases (`smart`, `balanced`, `fast`) with their own chains and
balancing; they appear in `/v1/models` as ordinary models, so agent rules can
reference them directly.

Resolvers (list order = priority; any can be removed; an empty list disables
routing):

1. `header_class` — header `X-Hub-Agent-Class: <class>`; the class is looked
   up in the `class_default_alias` map (class → tier).
2. `header_tier` — header `X-Hub-Tier: <tier>`; the tier is an alias id,
   used directly.
3. `token_class` — the proxy token resolves to a class (`proxy_tokens`:
   token → class), then the same class → tier map applies.
4. `user_agent` — the `user` field of the body as an agent name; looked up in
   `agent_registry` (agent → tier).

Resolution rules:

- An explicit model (`gateway/model` or an exact alias id) always wins — a
  deliberate client choice is never redirected.
- A resolver that hits substitutes the tier alias; from there the normal flow
  (balancing, affinity, failover) applies.
- The resolved agent class is written to the journal (`agent_class`) and
  carried on the session — per-agent-class statistics work out of the box.
- An unknown class, tier or agent name falls back silently to the model as
  requested (with a journal note); the request never fails on routing.
- Class tokens are proxy-level secrets: 0600 files, masked in the API,
  managed via `/api/routing/tokens`.
- `allow_classes` of a gateway is checked before routing into it: a request
  whose resolved agent class is not in the list skips that gateway. A request
  with no resolved class bypasses the check (always allowed).
- Recommended default map (in `docs/agents.md` and the agent CLI rules):
  scouts → `smart`, implementers and the verifier → `balanced`, the releaser
  and simple tasks → `fast`.

### 7.5 Budgets for paid gateways and the external rule

- A paid gateway (`paid: true`) runs under the budgets of `policy`: a daily
  token cap and a monthly cost cap (computed from prices). The counters live
  in SQLite and reset by local day/month.
- Budget exhaustion follows `on_exhausted`: `fallback` (the next eligible
  chain element) or `reject` (refuse with body `{"error":
  "budget_exhausted", ...}` and no `Retry-After`). The event is journaled;
  remainders are visible in `/api/status` and on dashboards.
- An external gateway (`external: true`): every journal row is marked;
  statistics and the UI show the external traffic share and cost;
  `external_enabled: false` is the emergency kill-switch — external gateways
  are instantly excluded from all routing and hidden from `/v1/models`
  (§6.1).

## 8. Probes, health, model discovery

### 8.1 Model discovery

The source of "all models of all gateways" for `/v1/models`, for probe
scheduling and for per-model series:

- Every enabled gateway is polled `GET <base_url>/models` every
  `health.models_refresh_s` (default 60).
- The result is an in-memory cache per gateway: the list of model ids (plus
  `context_length` when provided) with a `fetched_at` timestamp.
- On failure, the last list is kept and marked `stale`; the stale flag is
  exposed in `/api/status` and on dashboards.
- A refresh also happens on every config reload.
- The hub's `/v1/models` is the union of gateway models (as
  `gateway/model`) plus aliases, filtered by the routability rules of §6.1.
- For `kind=rig`, discovery uses the same `GET /models` poll, and the
  `/api/state` check (§8.4) decides which rig model is currently routable.

### 8.2 Probes

- A background worker sends, every `health.probe_interval_s`, one minimal
  chat request to each model of each enabled gateway, with `max_tokens` =
  `health.probe_max_tokens`.
- Scheduling: per-model probes are staggered evenly across the probe interval
  — no burst at the interval start. Probe cost is exactly one request per
  interval per model.
- Quota: probes obey `probes_enabled` and the daily token cap
  `probe_daily_token_cap` (a counter in SQLite, reset by local date); when
  exhausted, no probes are sent until the next local day.
- Probe records are marked `source=probe`; they never enter user statistic
  totals; probe availability and speed are visible separately
  (`include_probes=1` debug flag, §9).

### 8.3 Health statuses

Per gateway and per model; the statuses are `up`, `degraded`, `down`,
`misconfigured`.

- `up` — the probe succeeds.
- `down` — `fail_threshold` (default 2) consecutive probe failures.
- `misconfigured` — config validation failed for this gateway (missing key
  file, invalid `base_url`); the server keeps running and the gateway is
  excluded from routing.
- `degraded` — the probe succeeds, but the trailing-window real-request
  failure rate is at or above `degraded_error_rate_pct` (default 25%) over
  `degraded_window_s` (default 300 s).
  - Real-request failures are: upstream 5xx, upstream 429, and network
    errors. Other 4xx are ignored (client-side errors).
  - The gateway leaves `degraded` when the same rate falls below the
    threshold in the trailing window.
  - `degraded` stays eligible for routing but sorts after `up` in the
    `priority` strategy (§7.3).

Transitions:

| From | To | Condition |
|---|---|---|
| any | `down` | `fail_threshold` consecutive probe failures |
| `down` | `up` | `recover_threshold` consecutive probe successes |
| `up` | `degraded` | probe succeeds and real-request failure rate ≥ threshold in the window |
| `degraded` | `up` | probe succeeds and the rate < threshold in the window |
| any | `misconfigured` | config validation failure for this gateway |
| `misconfigured` | `up` | config fixed and reloaded, probe succeeds |

### 8.4 The rig gateway

- `kind=rig` gateways are probed the same way, plus a check of the rig's
  `/api/state` endpoint (host root of the configured `base_url`): the
  engine must be up and the model must be loaded.
- A rig model is routable only when it is the loaded model; if the model is
  not loaded, that gateway/model is unavailable.
- The hub never starts models on the rig: `allow_model_start` is a reserved
  flag, not implemented in v1 (§6.3).

## 9. Statistics

### 9.1 Storage

SQLite at `DATA_DIR/usage.db` (mode 0600 inside the 0700 `DATA_DIR`). Tables:

- `requests` — one row per request attempt: surrogate `id`
  (`INTEGER PRIMARY KEY`, opaque row identification), `ts`, `gateway`,
  `model`, `alias`, `source` (`real` | `probe`), `status`, `error`,
  `prompt_tokens`, `completion_tokens`, `cached_tokens`,
  `tokens_estimated` (INTEGER 0/1: the token counts came from chunk
  estimation, not the upstream `usage`, §6.1), `ttft_ms`, `total_ms`,
  `tok_s`, `failover_from`, `session` (masked hash prefix), `reason`
  (`affinity` | `strategy:<name>` | `failover`), `agent_class`
  (nullable), `paid`, `external` (boolean gateway marks),
  `tool_calls` (tool names), `tool_blocked` (stored as
  `tool|rule|reason`, split on the first two pipes: §6.4/B.12 require
  name+rule+reason; batch 2B follows this format — parser
  `parseToolBlocked` in `record.go`).
- `agg_hour`, `agg_day` — aggregates per (gateway, model, hour/day):
  requests, errors, summed/averaged TTFT and tok/s. The token measure
  is kept as its three components (`prompt_tokens`, `completion_tokens`,
  `cached_tokens`) because prices differ per component — a single
  summed column could not reproduce the per-type cost; `tokens` on the
  wire is prompt+completion (cached is a subset of prompt, counted
  once). Aggregates cover `source=real` records only — the fixed
  aggregate column set has no source dimension, so `include_probes=1`
  merges the bounded raw probe rows (§8.2 caps the probe volume) from
  `requests` directly at query time.
- `prices` — per million tokens: input, output, cache.
- `audit_log` — one row per mutation: `ts`, `actor`, `ip`, `method`, `path`,
  `diff` (§10.3). `actor` is a credential identifier, never a token value.
- `meta` — service counters (including the daily probe token spend).
- Session aggregates (window): top dialogs by requests/tokens/cost — over
  masked hash prefixes, no content.

### 9.2 Series and the ring

- The ring is an in-memory fixed-size circular buffer of points; the server
  appends one point every ~2 s (history retention) and the sampler also
  publishes a live point every 500 ms without appending (owner request
  2026-12-31). One point carries: `ts`, per-model values and
  per-gateway values. Points are compact; `/api/history` and
  `/api/monitor/history` are the single source for web and monitor charts.
- Per-model series — three per model plus one optional field:
  - `inflight` — in-flight requests on that model;
  - `active_sessions` — distinct sessions with at least one in-flight request
    on that model;
  - `tok_s_agg` — aggregate generation speed: the model's CURRENT aggregate
    throughput (owner semantics 2026-12-31) — the sum of the speeds of all
    parallel connections through the model, measured live as Δestimated
    completion tokens / Δt over the latest read window (~1 s; while a stream
    runs the estimate is (content + tool-argument + reasoning chars) / 4
    scaled by the per-model calibration coefficient — SPEED-CAL learns the
    reported/estimated ratio with reasoning included on both sides; the
    first completed request's usage sample seeds it, so one completed
    request per model converges it; later samples blend with EMA α=0.3,
    samples outside
    [0.5, 4.0] are ignored, and before any completion it is 1.0; the exact
    upstream `usage` applies only at completion). The published value is
    the time-aware EWMA of that raw rate (τ = 2 s, owner directive
    2026-12-31 RATE-SMOOTH): the blend weight derives from Δt
    (cadence-independent — the 500 ms live ticks and the 2 s ring ticks
    converge identically), a step change ramps over ~5 s instead of
    jumping, the first measured window seeds it directly (a restart shows
    the measured rate at once), and an idle model decays exponentially
    toward 0. Fallback for models without
    live entries (e.g. right after a restart): the completion tokens of that
    model over a sliding ~10 s window divided by the window.
  - `rig_tok_s` (optional, batch T-M, owner directive 2026-12-31) — the
    rig-side answer rate of the model the rig currently serves: the hub
    polls each enabled `kind: "rig"` gateway's `state_url` (the existing
    `state_url`/`state_ca_file` pair — no new config) at 1 s, smooths
    `strata.monitor.rates.answer_tok_s` per gateway with an EWMA α=0.3
    (RATE-SMOOTH: the gray line calms consistently with the amber
    publish-side smoothing),
    holds it between polls and drops it after 5 s without a valid sample
    (engine down / loading / rig unreachable). It joins the row by exact
    `gateway/model` key (aliases never join) and is ABSENT — never 0 — on
    every other row; the web draws a gap.
- Per-gateway series: `tok_s` (the live sum of the gateway's models' rates;
  fallback: rolling mean of the completed requests' `tok_s` over 60 s),
  `ttft_ms`, `req_min` (requests per minute), `err_min` (errors per minute)
  — the latter three commit-driven. Only the ring sampler advances the
  Δ/Δt rate windows: the status and monitor readers report the last
  published rates (the card and the chart read from one source). The
  rig line (T-M) rides the same points without adding a consumer:
  buildPoint copies a pointer from the poller's published snapshot into
  the matching model row.
- Token counts come from the upstream `usage` when present, otherwise from
  chunk estimation (marked as an estimate).
- Ring series are computed over `source=real` records only — probe traffic
  never enters the ring (§8.2).

### 9.3 API

- `GET /api/stats?window=today|yesterday|week|month|all&from=&to=` — totals,
  time series, breakdown by model and gateway, errors, failovers, cost (when
  prices are set). `from`/`to` are RFC3339 timestamps; all timestamps in
  every API response are RFC3339.
- `GET /api/stats/speeds` — current speeds per model.
- Agent-class breakdown (`agent_class`): requests, tokens, cost, average
  speed per window; sessions carry the class.
- Paid and external: cost and tokens for paid gateways per window, budget
  remainders (day/month), the share and cost of external traffic.
- `GET /api/toolcalls?window=...&from=&to=` — tool calls and blocks: by
  tool, model, gateway, agent class; top lists; block reasons. The same
  window parameters as `/api/stats`: `from`/`to` are RFC3339 bounds applied
  after the named window, the covered range half-open `[from, to)`.
- `GET /api/history?window_s=...` — ring points for dashboard charts.
- `GET/PUT /api/stats/prices` — read/write prices (admin). This is the
  canonical prices endpoint; `/api/settings` does not manage prices.
- `POST /api/stats/reset` — journal reset (admin, audited).
- Probes are excluded from user totals; the debug flag `include_probes=1`
  includes them.

## 10. API, authentication, audit

### 10.1 Authentication model

Three scopes, one rule set:

| Scope | Endpoints | Credential |
|---|---|---|
| Proxy | `/v1/*` | Any `proxy_tokens` entry or the admin token (`Authorization: Bearer`). When no token is configured at all, `/v1/*` answers without authentication (documented local mode) |
| Admin | `/api/*` except `/api/monitor/*` and `/api/login` | The web session cookie (§10.2) or `Authorization: Bearer <admin token>` |
| Monitor | `/api/monitor/*` | `Authorization: Bearer <monitor token>` — read-only, no accounts, no login, no cookies |

Rules:

- Fail-closed: when no admin token is configured (no file, no env), every
  mutating `/api` request returns 503 with `{"error": "no_admin_token",
  "message": "..."}`; when no monitor token is configured, `/api/monitor/*`
  returns 503 with `{"error": "no_monitor_token", "message": "..."}`. The
  proxy `/v1/*` works without admin tokens as designed.
- All token comparisons: SHA-256 of both sides compared with
  `crypto/subtle.ConstantTimeCompare`.
- Auth throttling: at or above `limits.auth_throttle.attempts_per_minute`
  failed authentication attempts (401 outcomes) from one source IP within a
  trailing 60 s window, further attempts from that IP receive 429 with
  `Retry-After: <limits.auth_throttle.retry_after_s>` (default 60). The
  block applies to the login and admin scopes only (owner decision
  2026-12-31): the public reads and the monitor reads are never blocked
  by it, and an admin request carrying no credential at all answers 401
  without consuming the budget — only a failed login or a credential that
  fails verification records. The
  source IP is the tunnel context value for tunneled traffic (§11.2),
  else the TCP peer; the hub never reads `X-Hub-Client-Ip` from the
  network — the middleware strips it on every listener (§17.9 step 2).
- `admin_ips`: when non-empty, every request that carries or issues admin
  credentials (the admin Bearer token, `POST /api/login`, web session cookie
  requests, pprof) is rejected with 403 unless the peer IP matches an entry.
- Tokens are never logged, never returned in clear (mask `sk-…abcd`), never
  placed in URLs.
- pprof endpoints (`/debug/pprof/*`) accept the admin token only — not the
  web session cookie.

### 10.2 Web authentication and CSRF

- `POST /api/login` — request body `{"admin_token": "<token>"}` over TLS; no
  other auth required. On success: `204 No Content` plus `Set-Cookie:
  hub_session=<id>; Path=/; HttpOnly; Secure; SameSite=Strict;
  Max-Age=<TTL>`. The cookie `Max-Age` follows `session_ttl_s` (§5.2): a
  positive value becomes the Max-Age in seconds; the default 0 means no
  forced expiry (owner directive 2026-12-31) and the cookie carries a long
  fixed Max-Age (315360000 s, ten years) so it survives browser restarts —
  the server row never expires and revocation (logout) is the only kill
  switch. Wrong token: `401 {"error": "invalid_credentials"}` (counted
  by the auth throttle). Sessions are persisted to SQLite (`sessions.db`
  in the data dir) and survive hub restarts.
- Every mutating `/api` request (POST/PUT/DELETE except `/api/login`)
  requires ALL of:
  1. a valid `hub_session` cookie;
  2. the header `X-Hub-UI: 1`;
  3. an `Origin` or `Referer` header matching the request host.
  A missing or mismatched element → `403 {"error": "csrf_rejected"}`.
  Requests with the admin Bearer token satisfy mutations without the cookie
  and the header (CLI use).
- Read endpoints (`GET /api/*`) accept the session cookie or the admin
  Bearer token; no `X-Hub-UI` requirement.
- SSE `/api/events` authorizes via the same cookie (a same-origin
  EventSource sends it); the admin Bearer token is also accepted for
  debugging.
- `POST /api/logout` — authenticated like other web endpoints (the session
  cookie via the full §10.2 mutation triple, or the admin Bearer token).
  On success: `204 No Content` and `Set-Cookie: hub_session=; Path=/;
  HttpOnly; Secure; SameSite=Strict; Max-Age=0` — the session is dropped
  server-side and the cookie is cleared. Logout mutates nothing else and
  is not audited (§10.3).
- `POST /api/sessions/revoke` — the revocation kill switch for the web
  sessions: admin scope (the session cookie via the full mutation triple,
  or the admin Bearer token). Revokes every persisted web session EXCEPT
  the caller's own (a Bearer caller carries no session, so every web
  session goes); the caller's session survives. Response: `204 No
  Content`; audited (§10.3). With `session_ttl_s = 0` (no forced expiry)
  this is the only admin-side kill switch: rotating the admin token does
  NOT kill existing sessions.

### 10.3 Audit

Every mutation (every POST/PUT/DELETE under `/api/*` except `/api/login`,
`/api/logout` and `POST /api/gateways/{id}/test` — an operator-triggered
probe with no state change: its result surfaces in the gateway status and
is not a mutation) writes one row into `audit_log`: `ts` (unix seconds in
SQLite, RFC3339 in API responses), `actor` (`"admin"` for admin-token
requests, `"web"` for web session requests — never a token value), `ip`
(resolved client IP, §10.1), `method`, `path`, and `diff` — a compact
JSON object of the changed fields with their before/after values (for
deletes and resets: the affected id). Audit rows are written
synchronously with the config change and are never dropped by the
async journal path. The newest rows are readable via `GET /api/audit`
(admin).

### 10.4 Management and statistics endpoints

Every endpoint below: `GET` is read (session cookie or admin token);
`POST`/`PUT`/`DELETE` are mutations (§10.2 rules, audited; `/api/logout`
and `POST /api/gateways/{id}/test` excepted from audit, §10.3). Field
lists are normative; full JSON schemas live
in Appendix B and in `docs/API.md` (the monitor-facing subset, created in
batch 3A). Write-side tolerance of masked fields: the `POST`/`PUT`
request structs declare the response-only `api_key_masked` (gateways) and
`token_masked` (routing tokens) with their JSON tags, so the strict
`DisallowUnknownFields` decoder (§17.2 step 2) accepts them; the handlers
never read them — accepted and ignored on write. The settings UI may
round-trip a displayed object unchanged. Every request body below is
capped by `limits.max_body_bytes` through `http.MaxBytesReader` in the
middleware (`POST /api/login` included; exceeded → 413
`body_too_large`, §5.2, §17.9 step 2).

| Method and path | Purpose | Request fields | Response fields |
|---|---|---|---|
| `POST /api/login` | web login | `admin_token` | 204 + cookie |
| `POST /api/logout` | web logout (§10.2) | — | 204 + cleared cookie |
| `GET /api/gateways` | list gateways | — | array of gateway objects as in §5.2, keys masked |
| `POST /api/gateways` | create gateway | gateway object (§5.2, incl. `id`) | created object |
| `PUT /api/gateways/{id}` | replace gateway | gateway object without `id` | updated object |
| `DELETE /api/gateways/{id}` | delete gateway | — | 204 |
| `POST /api/gateways/{id}/test` | one immediate probe of the gateway | — | `ok` (bool), `latency_ms` (number), `error` (string or null) |
| `GET /api/aliases` | list aliases | — | array of alias objects (§5.2) |
| `POST /api/aliases` | create alias | alias object | created object |
| `PUT /api/aliases/{id}` | replace alias (incl. `primary_gateway`) | alias object without `id` | updated object |
| `DELETE /api/aliases/{id}` | delete alias | — | 204 |
| `GET /api/settings` | read `health` + `limits` blocks | — | `{health, limits}` |
| `PUT /api/settings` | write `health` + `limits` blocks | `{health, limits}` | updated values |
| `GET /api/status` | state snapshot | — | `server_time`; per gateway: `id`, `name`, `kind`, `status`, `inflight`, `tok_s`, `ttft_ms`, `paid`, `external`, budget remainders, discovery `stale` flags; per model: `id`, `gateway`, `status`, `inflight`, `active_sessions`, `tok_s_agg`; current routes and recent switches; runtime metrics (goroutines, heap, GC pauses, hub overhead); relay summary (`enabled`, `connected`) |
| `GET /api/events` | SSE hub for the web (§10.5) | — | event stream |
| `GET /api/sessions?window_s=` | active and recent sessions | — | array: masked hash prefix, `ephemeral`, alias, gateway/model, age, requests, tokens, `agent_class` |
| `DELETE /api/sessions/{id}` | reset a session pin | — | 204 |
| `GET /api/routing` | agent routing settings | — | `{resolvers, class_default_alias, agent_registry}` |
| `PUT /api/routing` | update agent routing | same shape | updated values |
| `GET /api/routing/tokens` | list class tokens | — | array: `id`, `class`, masked token |
| `POST /api/routing/tokens` | create class token | `id`, `token_file`, `class` | created entry |
| `DELETE /api/routing/tokens/{id}` | delete class token | — | 204 |
| `GET /api/policy` | paid/external policy | — | `{external_enabled, on_exhausted, budgets, allow_classes}` |
| `PUT /api/policy` | update policy | same shape | updated values |
| `GET /api/toolpolicy` | toolcall policy | — | the `tool_policy` block (§5.2) |
| `PUT /api/toolpolicy` | update toolcall policy | the `tool_policy` block | updated values |
| `GET /api/stats?window=&from=&to=` | statistics totals and series (§9.3) | — | totals, series, breakdowns, cost |
| `GET /api/stats/speeds` | current speeds | — | per model: tok/s |
| `GET /api/stats/prices` | read prices | — | the `prices` map |
| `PUT /api/stats/prices` | write prices | the `prices` map | updated map |
| `POST /api/stats/reset` | reset the journal | — | 204 |
| `GET /api/toolcalls?window=` | tool-call statistics (§9.3) | — | calls and blocks by tool, model, gateway, class; top; reasons |
| `GET /api/history?window_s=` | ring points | — | array of points (§9.2) |
| `GET /api/relay/status` | relay state (safe read) | — | `enabled`, `connected`, `since` (RFC3339 or null), `url_masked`, `last_error` (absent when no error) |
| `GET /api/qr/lan` | LAN provisioning QR payload (§11.5) | — | `{"v":1,"server":"...","token":"..."}` — the monitor token value, admin scope only |
| `GET /api/qr/relay` | relay provisioning QR payload (§11.5) | — | `{"v":1,"relay":"...","token":"...","header":"..."}` — the shared token value, admin scope only |
| `GET /api/audit?limit=` | audit trail, newest first (default 100, max 1000) | — | array of audit records (§10.3) |

Unknown `/api` path → 404; wrong scope credential → 401 (recorded per
§10.1; an admin request carrying no credential at all answers 401 without
consuming the throttle budget — owner decision 2026-12-31).

### 10.5 SSE hubs

- `GET /api/events` — the web hub: named events `point` (new ring point),
  `status` (health or route change), `toolcall` (tool call with the blocked
  flag); heartbeat every 2 s. On (re)connect the client re-reads the seed
  from `GET /api/history`. Concurrent SSE connections are capped by
  `limits.sse_clients_max` (both hubs combined); beyond the cap → 503 with
  `{"error": "sse_clients_max"}`.
- `GET /api/monitor/events` — the monitor hub (monitor token): the same
  named events as the web hub; heartbeat every 2 s; seed from
  `GET /api/monitor/history`.

### 10.6 Monitor contract (read-only, `Authorization: Bearer <monitor token>`)

Field lists are normative; full JSON schemas live in `docs/API.md`.

| Method and path | Purpose | Response fields |
|---|---|---|
| `GET /api/monitor/state` | compact snapshot | `server_time` (RFC3339); `gateways[]`: `id`, `name`, `kind`, `status`, `paid`, `external`, `inflight`, `tok_s`, `ttft_ms`; `models[]`: `id`, `gateway`, `status`, `inflight`, `active_sessions`, `tok_s_agg`; `routes[]`: `alias`, `gateway`, `model`, `reason`; `switches[]`: `ts`, `alias`, `from`, `to`, `reason`; `stats_brief`: requests and tokens for the current day, error count, external share |
| `GET /api/monitor/history?window_s=` | ring history for charts | array of points (§9.2) |
| `GET /api/monitor/events` | SSE stream of monitor events | see §10.5 |
| `GET /api/monitor/version` | self-update manifest | `version_code` (integer), `version_name` (string), `sha256` (hex string), `size_bytes` (integer). 404 with an explanatory body when `monitor.apk_path` is not configured |
| `GET /api/monitor/apk` | stream the monitor APK | `application/octet-stream` body; 404 when not configured |

The monitor contract is self-contained (§1.3): it depends on no hub-internal
types; the Android app builds against `docs/API.md` only.

## 11. Remote monitor access (shared external relay)

### 11.1 Purpose and pattern

The Android monitor must work from the internet exactly like on the LAN,
with no inbound ports opened on the LAN. The public relay is an
owner-operated SHARED service outside this repository: it fronts several
dashboard backends (kiosk apps) on one public origin and routes between
them by request path inside its own API layer. This project owns the
`/api/monitor/*` namespace on the relay; requests for other namespaces are
routed by the relay to their own backends and never reach this hub's
tunnel, and this project's namespace never routes anywhere else.

Pattern: the hub keeps one outbound WSS tunnel to the relay; the monitor
app talks ordinary HTTPS to the relay origin; the relay bridges the two
legs.

```
Android monitor ──HTTPS──► shared external relay (public origin) ──WSS tunnel──► llm-hub (LAN)
   client leg: client header + shared token     tunnel leg: the hub dialed out;
   (header name set by the relay operator,       only the tunnel token is sent
   carried in the provisioning QR, §11.5)         on the tunnel (§11.2)
```

The feature is fully off by default (`relay.enabled=false`). This
repository ships the hub-side integration, the protocol contract
(§11.3–§11.4) and an in-process reference relay for tests
(`internal/relay/relaytest/`, §11.8); the deployed relay itself does not
(§20).

### 11.2 Hub side — `internal/relay/` (tunnel client)

- Outbound WSS to `relay.url` (`wss://host:port/tunnel`; `ws://` is allowed
  only for loopback development URLs — validated at startup, §5.4).
- The FIRST frame after the WSS handshake is
  `{"type":"hello","tunnel_token":"..."}` — the tunnel token ONLY, no
  other credentials: the client-leg credential belongs to the relay, not
  to the hub (§11.5). The relay verifies the tunnel token with a
  constant-time comparison and closes the socket with close code 4401 on
  failure.
- Reconnect with exponential backoff from `backoff_min_s` (1 s) doubling
  up to `backoff_max_s` (60 s); the backoff resets after a successful
  `welcome`.
- Heartbeat: `{"type":"ping"}` / `{"type":"pong"}` every `heartbeat_s`
  (default 15); 2 missed pongs → drop the connection and reconnect.
- Tunneled requests are dispatched to the hub's own HTTP router
  in-process — a tunneled request is served by exactly the same code as
  a direct request. The dispatcher extracts the relay-reported client
  IP from the frame's header set, removes it from the set and passes it
  via the request context (Appendix A.10) — never an HTTP header.
- The hub-side whitelist is FIXED and NOT configurable, and is enforced
  BEFORE dispatch (defense in depth — the relay's own path routing is the
  first line, §11.4): only `GET`/`HEAD` under `/api/monitor/` may pass;
  everything else → 403 with an explanatory body.
- TLS: the relay's CA is pinned via `relay.ca_file` (required for
  non-loopback URLs; silent fallback to system trust is forbidden).
- Tokens never appear in URLs or logs; masked in any API
  (`GET /api/relay/status` returns `url_masked`).

### 11.3 Tunnel wire protocol (reference spec, JSON frames over WSS)

Frame field names are normative for this contract; the deployed relay must
conform to them (§20 lists the integration risk).

- hub → relay: `{"type":"hello","tunnel_token":"..."}`.
- relay → hub: `{"type":"welcome"}` on success, or a socket close with
  code 4401 on a wrong/missing tunnel token.
- both directions: `{"type":"ping"}` / `{"type":"pong"}` every
  `heartbeat_s`.
- relay → hub (one client-leg request; `id` is a per-connection 64-bit
  counter; the client header is STRIPPED before the tunnel;
  `X-Hub-Client-Ip: <peer ip>` is added to the frame's header set
  (consumed via the tunnel context, §11.2 — never an HTTP header of
  the dispatched request); the monitor's `Authorization` is forwarded):
  `{"type":"http","id":N,"method":"GET","path":"...","headers":{...},"body_b64":"..."}`
  (`body_b64` is empty for bodyless requests; base64 of the raw body
  otherwise).
- hub → relay: `{"type":"http_resp","id":N,"status":200,"headers":{...}}`,
  then zero or more `{"type":"body","id":N,"chunk_b64":"..."}`, then
  `{"type":"end","id":N}` — the streaming `body` frames serve SSE through
  the tunnel.
- Frames for unknown or already-finished `id`s are dropped (no error, no
  reply).

### 11.4 Client-leg contract (what the deployed relay must do)

The deployed relay is operated and extended by its owner outside this
repository. This section is the binding contract it must implement for
this project's namespace:

- Every client-leg request must carry a client header (reference name
  `X-Hub-Relay`; the ACTUAL name is set by the relay operator and carried
  in the provisioning QR, §11.5) whose value is the SHARED client token
  (§11.5). The check is constant-time and happens BEFORE any dispatch;
  a wrong or missing header → 401 with
  `{"error": "relay_unauthorized"}`.
- The client header is stripped before the tunnel and never reaches the
  hub; the monitor's `Authorization` header is forwarded end-to-end, so
  the hub authenticates the monitor token itself.
- The relay strips any client-supplied `X-Hub-Client-Ip` and sets the TRUE
  peer IP of the client-leg connection before tunneling — the value the
  hub receives cannot be forged from the monitor side. Hub-side, the
  value travels via the tunnel request context, never as a network
  header (§11.2).
- Only `GET`/`HEAD` under `/api/monitor/` reach this project's tunnel;
  mutations under this namespace are answered by the relay with 405 and
  the body `{"error": "method_not_allowed", "message": "..."}` (the B.20
  envelope style).
- When this project's tunnel is down, client-leg requests for this
  namespace get 503 with a JSON error body.
- Client-leg request bodies over 64 KiB → 413 with a JSON error body.
- Requests for other namespaces route to their own backends and NEVER
  reach this tunnel; this project's namespace never routes elsewhere
  (path routing inside the relay's API layer).
- The relay presents a certificate trusted by ordinary clients (a
  publicly trusted chain); the monitor app uses the Android system trust
  store for the relay profile (§13.5).
- `GET /healthz` on the relay origin is unauthenticated (liveness only,
  no data).

### 11.5 Shared credential and the provisioning QR

- ONE shared credential: the relay's client-leg token and the hub's
  monitor token are the SAME value. The operator sets the same token in
  the relay configuration and in the hub's `monitor_token_file`. There
  is exactly one rotation point: replacing the token (both copies) rotates
  both legs at once (procedure in §14.4).
- The provisioning QR payload is versioned; the hub's web "Remote access"
  section renders it from `relay.url` + the monitor token +
  `relay.client_header` (fetched from `GET /api/qr/relay`, rendered
  locally, §11.6):

```json
{"v": 1, "relay": "https://relay.example.invalid", "token": "<shared token>", "header": "X-Hub-Relay"}
```

- `relay` is the relay's HTTPS ORIGIN, derived from `relay.url`: same
  host and port, scheme `wss://` → `https://`, path dropped. `token` is
  the shared token (the monitor token value). `header` is the client
  header name.
- Any conforming provisioning UI may render the same payload; each app
  takes the fields it needs. ONE provisioning QR serves both kiosk types
  (this project's monitor and the owner's other kiosk); neither app needs
  to know about the other backend.
- The LAN provisioning QR (the direct profile) uses the same versioned
  envelope: `{"v":1,"server":"<hub base URL>","token":"<monitor token>"}`;
  the `server` origin is derived per §17.9 step 7 (from the request
  `Host`, not from `listen`).

### 11.6 Hub API and web

- `GET /api/relay/status` (admin scope) → `{"enabled": bool, "connected":
  bool, "since": RFC3339|null, "url_masked": string, "last_error": string
  (absent when no error)}` — a safe read, no secrets.
- The web settings get a "Remote access" section (admin): relay status,
  the provisioning QR (fetched from `GET /api/qr/relay`, rendered locally),
  and written token-rotation instructions (§14.4).
- The standard web settings page shows the LAN provisioning QR (fetched
  from `GET /api/qr/lan`: server base URL + monitor token) for the
  Android app.

### 11.7 Android connection profiles

- Two profiles: `direct` (the LAN base URL) and `relay` (the relay
  origin).
- Automatic fallback: when the direct profile fails (connection error, TLS
  error, or two consecutive 5xx responses), the app switches to relay; a
  background probe of the direct profile every 60 s switches back when the
  LAN is reachable again. A manual override in settings forces
  `direct` / `relay` / `auto`.
- The relay profile is provisioned from the shared QR (§11.5): the app
  stores the origin, the token and the client header NAME from the QR.
- The app sends the client header from the QR ONLY on relay-origin
  requests, and the same token as `Authorization: Bearer` end-to-end
  (both profiles, unchanged).
- SSE works through both profiles.

### 11.8 Test reference relay — `internal/relay/relaytest/`

A minimal in-process relay implementing this protocol — the executable
protocol spec. It exists only in tests and powers the hermetic gate
`make dev/test-relay` (§15.8):

- Registers N fake backends, each owning a namespace (a path prefix), each
  with its own tunnel token; routing between them by request path.
- Client header check (constant-time), stripping before the tunnel,
  `X-Hub-Client-Ip` set to the true peer IP in the frame's header set (a
  client-supplied value is overwritten, §11.4), `Authorization`
  forwarding.
- The whitelist (GET/HEAD under the namespace only), 401 on a missing or
  wrong client header, socket close 4401 on a bad tunnel token, 503 when
  a tunnel is down, 413 over 64 KiB, SSE streaming through `body` frames.
- Controls for tests: dropping a tunnel (to exercise 503 and reconnect),
  recording every request a backend saw (for isolation and header
  asserts).

### 11.9 Security properties and honest limitations

- What a compromised relay host sees: monitor-API metadata (statuses,
  speeds, masked identifiers) and the fact that it bridges the monitor — no
  prompts, no keys, no admin or proxy paths (the whitelist admits only the
  read-only monitor API).
- Cross-backend isolation: foreign namespaces never reach this tunnel,
  and this project's namespace never routes elsewhere; enforced twice —
  by the relay's path routing and by the hub-side fixed whitelist (§19,
  row 25).
- Mitigations: read-only path whitelist (both ends), constant-time token
  checks, one shared credential with a single rotation point, TLS 1.2+ on
  both legs, the CA pinned at the hub. Rate limiting at the deployed
  relay, where the owner chooses to run it, is an owner-side operational
  measure — NOT a countermeasure of this plan: nothing in this repository
  implements or tests it (§19 row 19).
- There is no end-to-end crypto between the monitor and the hub in v1: the
  relay terminates TLS on both legs. This is an accepted, documented risk
  (§19, §20); the tunnel whitelist and the read-only monitor token bound
  the damage.
- No inbound ports are opened on the LAN: the hub dials out; the LAN firewall
  stays closed (§14).

## 12. Web UI

Embedded static assets, no CDN and no Node. Pages served from the binary via
the fixed embed layout: `web/embed.go` (`package web`, `//go:embed` over the
built assets in `web/assets/`), imported by `internal/web` and served through
`http.FS` (§4.1).

Wiring (Appendix A): the composition root mounts the static pages at `/`
through the `api.WebPages` registration point; `internal/api` mounts the two
SSE endpoints through `api.EventsHubs`. Batch 3A creates the registration
points; batch 3B owns `web/`, `internal/web/` and `internal/events/` and
provides the implementations through those interfaces — it never edits
`cmd/` or `internal/api/` files (§17.10). Until 3B lands, the batch-0 stubs
serve 503.

Every page is served with the CSP header
`Content-Security-Policy: default-src 'self'; img-src 'self' data:; connect-src 'self'`.

Rendering security rule: every gateway-provided string (model names, gateway
names, error texts coming from upstreams) is rendered as a DOM text node;
`innerHTML`/`outerHTML` are never used with gateway data. The Android app
applies the equivalent rule at bind time (§13).

### 12.1 Pages

- **Login**: one field (the admin token) → `POST /api/login`; on 401 an
  inline error, on success the cookie session (§10.2).
- **Dashboard**: gateway blocks — speed, TTFT, availability, in-flight,
  requests/min, tokens, errors, tool calls/min and blocks, `paid`/`external`
  badges, budget remainders; model blocks — load (`inflight`,
  `active_sessions`) and a chart of each active model's aggregate generation
  speed `tok_s_agg` (models inactive within the window are dimmed); chart
  blocks in 16:9 proportions.
- **Settings**: gateways (add/edit/delete, a "test connection" button calling
  `POST /api/gateways/{id}/test`); aliases and chains (including the
  `primary_gateway` picker); health and probes plus resource limits
  (`/api/settings`); prices (`/api/stats/prices`); sessions — view active
  ones and reset pins; agent routing — resolvers (order and on/off), the
  class→tier and agent→tier maps, class tokens; policy — `paid`/`external`
  flags, budgets, `allow_classes`, `external_enabled`; a toolcall-rules
  section (`/api/toolpolicy`); the "Remote access" section of the settings
  page (relay status + QR + rotation instructions, §11.6); the LAN
  provisioning QR (server base URL +
  monitor token) for the Android app; a logout control calling
  `POST /api/logout`.
- **Statistics**: windows, totals, charts of requests/speed/TTFT, tables by
  model, gateway and agent class, errors and failovers, cost (paid and
  external separately, with budget remainders), tools (calls/blocks, top,
  reasons).
- **State**: live statuses of gateways and models, current routes.

### 12.2 Live chart mechanics

A custom canvas pipeline, no external libraries:

- **Transport**: one SSE channel `/api/events` per client (named events
  `point`/`status`/`toolcall`, heartbeat 2 s); on (re)connect the client
  re-reads the seed from `GET /api/history`. Reconnect uses exponential
  backoff with jitter (base ~1 s, cap 10 s); silence longer than 15 s counts
  as a break; on the next opening the history is re-seeded.
- **Viewport clock**: the right edge of a chart moves along wall-clock time
  with VIEW_DELAY = 1.2 s behind the newest data point, so a new point enters
  the right edge smoothly, without a jump onto its timestamp. A "tick" is a
  render frame. Per step the edge advances at most 0.5 s. First frame, a data
  step backwards, or a gap longer than ~5 s cause an immediate re-anchor.
  When there is no new data, the edge parks at the frontier and frames are
  not drawn.
- **Ticker**: one rAF loop for all charts on the page, each throttled to
  ~10 Hz; redraw only on new data or geometry change: paths and gradients are
  cached with the data revision, and the tick blits ready layers.
- **Series smoothing** (per continuous run; a break never carries over):
  causal moving average (window = max(1 s, chart window / 120)) plus, for
  dense runs, per-segment decimation (time buckets; in each bucket the mean
  ts and mean value; the bucket step derives from the chart window and the
  canvas width). Individual series can stay raw (a setting). Smoothing runs
  on render frames.
- **Stroke and fill**: quadratic spline over the mean points (a point is the
  control point, the curve end is the midpoint of the neighboring segment;
  C1-continuous, no corners; a two-point run is a straight line); the fill is
  the same curve closed to the run floor, series color at ~22% alpha.
- **Gaps**: null or a time break → the line breaks (a new `moveTo`); a value
  is never drawn as zero.
- **Load color (heat)**: ramp green → amber (~55%) → red for occupancy and
  errors; used in lines and fills.
- **Y scale**: auto-range with clamps (a ceiling "not below X", a lower
  threshold, fixed min/max) and a second y2 axis for heterogeneous series
  (e.g. tok/s and TTFT on one chart).
- **Proportions**: a chart block is 16:9 (`aspect-ratio`); axes and labels
  fit the block; sparklines are compact without a fixed ratio.
- **Misc**: compact sparklines, a localized empty state, labels and grid from
  the theme; transport degradation shows a "no data" plate, not a page error.

## 13. Android monitor

A separate Gradle project (`android/`) — a full-featured monitor for llm-hub.

### 13.1 Exact layout

```
android/
  settings.gradle
  build.gradle
  gradle wrapper files (gradle-wrapper.jar, gradle-wrapper.properties, scripts)
  app/
    build.gradle                       applicationId io.llmhub.monitor,
                                       minSdk 19, compileSdk 34, targetSdk 34
    src/main/java/io/llmhub/monitor/
      net/    network client, TLS/CA trust, snapshot parser, SSE client,
              auth/token handling, backoff/reconnect, self-update download
              and verification, connection profiles (direct/relay)
      ui/     activities and views, dashboard, statistics, switch history,
              model list, settings screens, chart engine, themes, localization
      tools/  QR decoding, formatting, small utilities (pure JVM where
              possible — unit-testable without a device)
      shell/  system integration: boot-completed receiver (autostart),
              fullscreen/immersive mode, KEEP_SCREEN_ON, screen policy by
              connectivity, manual brightness, Wi-Fi settings intent,
              sleep/wake without root, optional kiosk mode, and the helper
              process that fires self-update install intents
    src/test/java/io/llmhub/monitor/   JVM tests (gradle test)
```

Package roles are fixed: `net` owns everything that talks to the hub or
relay; `ui` owns everything drawn or shown; `tools` owns dependency-free
helpers; `shell` owns everything that touches the Android system. A batch
never writes into another batch's subpackage (§17).

### 13.2 General requirements

- Native Java, no WebView; one custom canvas view for the dashboard,
  hardware acceleration, precomputed values, resolution-independent.
- `minSdk 19`, `compileSdk`/`targetSdk 34`; any API above minSdk that is not
  guarded breaks the build (the lint gate `NewApi` must stay clean).
- No external runtime dependencies (Android SDK + `org.json` only).
- Two themes (dark default, light) and two languages (English default,
  Russian) — the localization dictionaries are the only place where Russian
  strings exist in the repository; switching happens in settings.
- Forced orientation and display of safe insets.
- Permissions: `INTERNET`, `ACCESS_NETWORK_STATE`, `CAMERA` (QR provisioning
  only), `RECEIVE_BOOT_COMPLETED` (autostart), `REQUEST_INSTALL_PACKAGES`
  (self-update install intents via the helper process).

### 13.3 Screens

- **Dashboard**: gateways — status, in-flight, tok/s, TTFT, `paid`/`external`
  badges, active alias routes; models — load (in-flight requests and active
  agent sessions) and a chart of each active model's aggregate generation
  speed; recent route switches; live charts.
- **Statistics**: windows (today/week/month), totals, charts, tables by
  model, gateway and agent class, tools (calls/blocks), errors, cost (paid
  and external separately).
- **Switch history and model list.**
- **Settings** (entry hidden by gestures): server address (direct profile
  base URL), relay profile (relay origin), profile mode `direct`/`relay`/
  `auto`, monitor token, an "Add profile manually" form (fields:
  origin/server, token, header name — validating the same payload shape
  as the QR envelope, §11.5; the permanent fallback for devices without a
  camera and for recovery flows, §13.10), an "Import CA" action (platform
  file picker → PEM file → parse and validate a certificate → store in
  the app's private storage; the direct profile's TrustManager is built
  from the imported CA, §13.5), theme, language, poll period, brightness,
  orientation.

### 13.4 Dashboard charts (pure canvas, zero dependencies)

- Data: seed from `/api/monitor/history` at start and after reconnect; then
  live points from SSE `/api/monitor/events`, with polling of
  `/api/monitor/state` at the configured period as the fallback transport.
  Storage: ring arrays `double[]`/`float[]` per series (window capacity,
  allocated once, head/count without array shifting); the main thread is the
  single writer; the reader works without locks (a volatile head publishes
  records; a racy duplicate slot self-heals on the next frame).
- Drawing: one preallocated `Path` per series, rebuilt only when data
  changes, never per frame; static layers (grid, labels, fill) are baked into
  an offscreen canvas and blitted; the bitmap is recreated only on size
  change; charts redraw at most ~10 Hz and only while the screen is visible.
- Viewport slides along real time (right edge = now − delay): smooth motion
  between arriving points; null and time breaks break the line, never draw
  zero.
- The same smoothing pipeline as the web (§12.2): causal moving average +
  per-segment decimation + quadratic spline over mean points; fill in series
  color with alpha; heat ramp for statuses.
- Zero allocations in `onDraw` (Paint/RectF/StringBuilder are object
  fields); all geometry is precomputed in `onSizeChanged` (base unit
  `u = min(w/1024, h/600)`, fonts, grids, steps); hardware acceleration is
  mandatory: no software layers, no shadows/blur, no unnecessary
  `saveLayer`.
- Chart blocks are 16:9 (height = width × 9 ÷ 16; size and grid precomputed
  in `onSizeChanged` together with the rest of the geometry).
- Series: per model exactly `tok_s_agg`, `inflight`, `active_sessions`
  (§9.2); per gateway `tok/s` (with rolling mean), `ttft_ms`, `req_min`,
  `err_min`. Chart windows are switchable.
- Every value bound to a view is escaped at bind time (the Android
  equivalent of the web rendering rule, §12).

### 13.5 Authentication, TLS, provisioning

- Single design (no accounts, no login, no cookies): the read-only monitor
  token is provisioned once by scanning the QR shown by the web settings
  (payload: server base URL + monitor token, §11.5). The shared relay QR
  (payload: relay origin + shared token + client header name, §11.5)
  provisions the relay profile. A lost token is re-provisioned by scanning
  a fresh QR.
- The monitor token is sent as `Authorization: Bearer <token>` on every
  request, in both profiles.
- Token storage: Android Keystore-encrypted storage — an AES key is generated
  at first run, wrapped by an RSA key from AndroidKeyStore (API 19
  compatible; on API ≥ 23 the AES key is generated directly in
  AndroidKeyStore); the wrapped blob and the ciphertext live in the app's
  private storage.
- HTTPS with TLS 1.2+ on every connection and a URL validator; the app
  trusts exactly the hub's own CA for the DIRECT profile, and the Android
  system trust store for the relay profile (the deployed relay presents a
  publicly trusted certificate, §11.4). The direct profile's CA is
  imported once by hand through the settings "Import CA" action (§13.3):
  no CA bytes travel in the QR (a certificate is too large for a QR
  payload, and a hash alone builds no trust) — the PEM file reaches the
  device over a manual side-channel (§14.3), and the direct profile's
  TrustManager is built from the stored copy.
- The token is never logged and never shown in clear.

### 13.6 Connection profiles

As specified in §11.7: `direct` and `relay` profiles, automatic fallback
with a 60 s direct probe, manual override, the client header from the QR
(reference name `X-Hub-Relay`) only on relay-origin requests, the same
token as `Authorization` end-to-end, SSE through both legs.

### 13.7 System functions (no root)

- Autostart on boot, fullscreen mode, `FLAG_KEEP_SCREEN_ON`.
- Screen policy by connectivity: server online — screen on; offline — dim or
  sleep per settings; manual brightness.
- A button that opens the Wi-Fi settings; sleep/wake of the screen without
  root.
- Optional kiosk mode: the app becomes the home launcher and blocks
  leaving it; off by default, clearly reversible from settings; no root
  needed (standard home-app selection).
- Gateway/rig mutations (model start/stop, power) are outside the monitor by
  default — the monitor only reads; if ever needed, they are a separate,
  admin-authenticated feature.

### 13.8 Self-update

- `GET /api/monitor/version` returns the manifest
  `{version_code, version_name, sha256, size_bytes}`; `GET /api/monitor/apk`
  streams the APK. The APK file location is `monitor.apk_path` in the hub
  config; there is no upload endpoint (§5.2).
- The app downloads only over its pinned TLS, verifies the manifest `sha256`
  against the downloaded bytes, and installs only if the sha256 matches AND
  the APK signing certificate equals the installed app's signing
  certificate. Installation runs through the `shell` helper process
  (install intents); the user confirms via the standard system dialog.

### 13.9 Build and delivery

- The APK is built only in the devcontainer (`make dev/apk`); the release
  signature is a keystore outside the repository, wired through the env vars
  `LLM_HUB_KEYSTORE_FILE`, `LLM_HUB_KEYSTORE_PASSWORD`, `LLM_HUB_KEY_ALIAS`,
  `LLM_HUB_KEY_PASSWORD` (§4.2); deployment to a device goes over the
  network (adb over Wi-Fi) by a script from the host.
- JVM tests of the core (`gradle test`): network client, snapshot parsing,
  auth, backoff, statistics, QR decoding, connection profiles.

### 13.10 QR decoding (provisioning input)

The QR decoder turns the camera image of a provisioning QR into the
payload string that `QrPayload` (§17.12 step 8) parses. It is a
load-bearing component — without it neither profile can be provisioned
on a fresh device — and it is dependency-free (§13.2), so this section is
its complete implementation spec.

Scope. Decode exactly what this project's QR payloads need: byte mode,
versions 1–10, error-correction levels L and M, all 8 mask patterns. The
web encoder (§17.10 step 6) emits byte mode + EC L + versions 1–10; the
decoder additionally accepts EC M for robustness. Numeric, alphanumeric
and kanji segments are a decode error — both ends of the QR are ours, so
no other mode is ever produced.

Input contract. The core decoder is pure JVM — no Android classes, so it
is unit-testable without a device:

- `static String decode(byte[] luma, int width, int height)` — the
  primary entry: a row-major luminance (grayscale) raster, one byte per
  pixel; returns the payload string, or `null` on any failure.
- `static String decodeBitmap(Bitmap bmp)` — a helper that converts an
  ARGB bitmap to the luminance array and calls `decode`. It lives in the
  same source file below a comment marking everything from there on as
  Android-only; the core above the comment stays JVM-pure.
- `static String decodeModules(byte[][] modules, int version)` — a
  package-private test seam taking the sampled bit matrix (the phase-5
  output) of a known version; it runs phases 6–9 without imaging and
  returns the payload string (or `null`). It exists only for the
  module-matrix unit tests below.

Algorithm — ten phases in order. Any phase failure returns `null`; the
camera loop (§17.13) just tries the next frame, and decoder failures
never block manual entry:

1. Binarization: one global luminance threshold at the midpoint of the
   image's minimum and maximum luminance (fixtures and camera previews
   are high-contrast; no adaptive threshold).
2. Finder-pattern detection: scan rows, then columns, for the
   dark:light 1:1:3:1:1 ratio; confirm three corners — upper-left,
   upper-right, lower-left.
3. Module-size and version estimation from the finder patterns (the
   center-to-center distance; the version information blocks confirm it
   for versions ≥ 7).
4. Affine transform from the three finder centers to the module grid,
   refined by the alignment pattern when the version has one.
5. Grid sampling: sample every module into a bit matrix (the nearest
   module per grid point).
6. Format information: read both copies, pick the one with a valid BCH
   check — it yields the EC level and the mask pattern.
7. Unmask the data area with the selected mask pattern.
8. Reed–Solomon: deinterleave the blocks per the version/EC tables and
   run error correction (a correction failure → `null`). The decoder
   carries its own Java copy of the v1–10 L/M tables — the same tables
   the web encoder uses (§17.10 step 6).
9. Segment reading: expect exactly one byte-mode segment plus the
   terminator; the payload length comes from the segment header.
10. Payload: bytes → UTF-8 string → JSON object parse; the object must
    carry the QR envelope fields (`v`/`relay`/`token`/`header` or
    `v`/`server`/`token`, §11.5) or the decode fails.

Fixtures and tests (JVM, batch 4A):

- Module-matrix unit tests feed bit matrices directly into
  `decodeModules` (a known version, mask and EC block layout) — they
  cover phases 6–9 without imaging. Coverage is required, not sampled:
  at least one module fixture uses EC level M, and across the module
  fixtures all 8 mask patterns are covered (each fixture's known layout
  names its mask).
- Golden pipeline tests decode complete PNG images embedded in the test
  file as base64 literals — at least three: a v1, a v3 and a v10 payload
  with EC L, exactly as the web encoder emits them. Each golden test
  decodes its PNG with `javax.imageio.ImageIO`, reads the ARGB pixels
  and converts them to the luminance array with the same formula as
  `decodeBitmap`, then calls `decode`. The test-file header
  documents the one-time generation procedure: render the web encoder's
  QR (§17.10 step 6) for the known payloads, save as PNG, base64-embed
  the result into the test. When the 3B encoder (`qr.js`) is not yet
  available, any encoder conforming to the §17.10 step 6 scope (byte
  mode, EC L, versions 1–10) may generate the fixtures; the decoder is
  encoder-agnostic, so the artifacts are valid either way. No generation
  step runs in CI; the literals are committed.

## 14. TLS and deployment

### 14.1 TLS

- All inbound hub surfaces (proxy, API, web, monitor) are HTTPS-only,
  TLS 1.2 minimum (`tls.min_version`, floor 1.2). The relay tunnel is
  WSS with the relay's CA pinned at the hub (§11.2); the relay's client
  leg is external infrastructure (§11.4 requires TLS of it).
- Allowed cipher suites (the explicit list; nothing else is negotiated):
  - `TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256`
  - `TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384`
  - `TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256`
  - `TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384`
- File modes: `config.json` 0600; `usage.db` 0600 inside the 0700 `DATA_DIR`;
  all key and token files 0600 outside the repository; the APK keystore
  outside the repository.
- The plain-text exception is the debug-only `plain_listen` port, which
  serves exactly `GET /healthz` unauthenticated and answers 403 with an
  explanatory body on every other path (§5.2); tokens never travel over it.

### 14.2 systemd units

Exact text; deploy as `deploy/llm-hub.service`:

```ini
[Unit]
Description=llm-hub — local LLM hub
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=llm-hub
Group=llm-hub
Environment=LLM_HUB_DATA_DIR=/var/lib/llm-hub
ExecStart=/usr/local/bin/llm-hub -config /etc/llm-hub/config.json
Restart=on-failure
NoNewPrivileges=yes
ProtectSystem=strict
ReadWritePaths=/var/lib/llm-hub
ProtectHome=yes
PrivateTmp=yes
PrivateDevices=yes
CapabilityBoundingSet=
UMask=0077

[Install]
WantedBy=multi-user.target
```

There is no second unit in this repository: the shared relay is external
infrastructure operated by the owner outside this repository (§11.1); the
deploy README notes this (§14.4).

- `DATA_DIR` (`/var/lib/llm-hub`) is created with mode 0700, owned by the
  `llm-hub` user.
- The listen address is configurable (`listen`, default `0.0.0.0:8095`).
  Recommendation: restrict it to the LAN interface or `127.0.0.1` when
  remote access is not needed, and firewall the port (allow only the LAN
  subnet). The shared relay on its public host is the only surface that
  must stay reachable from the internet — it is external infrastructure
  (§11).

### 14.3 CA and certificate infrastructure

- Scripts in `deploy/` generate the private CA and the server certificate
  (0600 files, outside the repository). The CA is created once at deployment
  and stored outside the repository.
- A separate `fetch-ca` script prepares `ca.pem` on the admin's machine;
  transferring the file to a device is a manual side-channel performed by
  the owner (the Android "Import CA" settings action then parses and
  stores it, §13.3).
- Certificate renewal/reissue is described in the deploy README.
- The relay's certificate is provided by the relay operator; the hub pins
  its CA via `relay.ca_file` (§11.2). It need not be the hub's own CA —
  the relay is external infrastructure.

### 14.4 Deploy documentation (`deploy/README.md`)

- Installation steps, the config example, keys and TLS files (0600), the
  `DATA_DIR` setup.
- Token rotation procedures: for every credential (admin token, monitor
  token — the shared relay credential, §11.5, gateway keys, class tokens,
  the relay tunnel token) — where the file lives, how to replace it, what
  to restart (the hub only; the shared relay is external, §11), and how to
  verify. Recovery after a lost token: re-provision (QR for the monitor,
  file replacement for the rest).
- Verification commands, safe GETs only:
  `curl --cacert <ca> https://<host>:8095/v1/models` and
  `curl --cacert <ca> https://<host>:8095/api/status`.
- Client connection (the agent CLI and any OpenAI-compatible client):
  provider with `baseURL https://<host>:8095/v1`, `apiKey` = the proxy or
  admin token (empty when no token
  is configured), `model` = any id from `/v1/models`: a concrete gateway
  model or an alias with balancing. For a pure localhost setup set
  `tls.enabled=false` (plain HTTP on `listen`; local debugging only,
  never production — §5.2); the debug-only `plain_listen` port serves
  exactly `GET /healthz` and is never a client transport (§5.2, §15.3).
- LAN QR caveat: with `listen` bound to `0.0.0.0` the provisioning QR
  still carries the correct address, because its `server` value comes
  from the admin browser's `Host` header, not from `listen` (§17.9
  step 7).
- Firewall and listen-address recommendations (§14.2).

### 14.5 Testing discipline

Checks run only against a separate instance and fake gateways; live gateways
are never mutated, and models on the rig are never managed without an
explicit request.

## 15. Testing and benchmarks

All gates run in the devcontainer (§4.2); before a commit everything is
green.

### 15.1 Go unit tests

- Config: validation (every rule of §5.4), atomic write, a broken config is
  not applied, hot reload, env fallbacks, relay block fail-fast rules.
- Router: live-variant selection; the five strategies (priority, round_robin,
  least_inflight, weighted — smooth WRR per the pseudocode of §7.3 — and
  fastest with the EWMA formula); affinity and pin TTLs; ephemeral sessions
  (stats-only, 600 s, no pin); failover before the first token and the ban
  after it; hysteresis; return to primary; saturation → 429 with
  `Retry-After: 1`; `degraded` stays eligible and sorts after `up`; the
  §7.1 session-key chain (header / `user` / prefix / ephemeral / off,
  including the `X-Session-Id` normalization: trim, 128-byte UTF-8-safe
  truncation, case preserved) and the §7.4 resolvers (order, explicit model
  wins, unknown class falls back silently); `allow_classes` admission and the
  no-class bypass.
- Proxy: SSE stream pass-through; TTFT and usage measurement; body rebuild
  on `filter_request` (tools filtered, Content-Length recalculated, once per
  request); unknown model → 404 and malformed structure → 400.
- Budgets and policy: budget exhaustion (the `fallback` path, the `reject`
  path, the `budget_exhausted` body with no `Retry-After`); the
  `external_enabled` kill-switch; `paid`/`external` marks in the journal and
  in statistics.
- Usage: aggregates, windows, prices, session aggregates, probe exclusion
  (`include_probes`), audit rows.
- Auth: token comparison constant-time; fail-closed (503 without admin
  token; 503 for `/api/monitor/*` without monitor token); masking; the
  no-token local mode of `/v1/*` (§6.1) — answers unauthenticated ONLY
  while no credential is configured at all, and any configured credential
  turns it off.
- Health: status transitions per the §8.3 table, including `degraded`
  thresholds and the failure definition (5xx, 429, network errors; other 4xx
  ignored).
- Model discovery: polling, `fetched_at`, stale marking on failure, refresh
  on config reload, staleness surfaced in `/api/status`.

### 15.2 Web auth and audit tests

- `POST /api/login` issues the cookie (flags, TTL); wrong token → 401.
- `POST /api/logout` clears the cookie (`Max-Age=0`); the session is
  dropped server-side; a request with the old cookie afterwards → 401.
- Mutations without the cookie, without `X-Hub-UI: 1`, or with a foreign
  `Origin`/`Referer` → 403 `csrf_rejected`; all three present → success.
- SSE `/api/events` authorizes via the cookie.
- Audit: every mutation writes an `audit_log` row with the right actor
  (`admin`/`web`), ip, method, path and diff; the actor column never
  contains a token value.
- Auth throttle: at the tenth failed auth attempt from one IP within 60 s,
  further attempts on the login and admin scopes get 429 with
  `Retry-After: 60`; the public reads stay open (owner decision
  2026-12-31).

### 15.3 Integration tests with fake gateways (`httptest`)

- Streaming pass-through, 429/5xx failover, stream break before and after
  the first token, rig state via a fake `/api/state`.
- The plain-listener contract: `plain_listen` answers `GET /healthz` and
  returns 403 with an explanatory body on every other path.
- `/api/toolcalls` statistics and the toolcall-policy tests of §15.4.

### 15.4 Toolcall policy tests

- tool_call assembly from stream chunks; rule order and scope matching;
  `filter_request` (descriptions never leave); `abort`/`finish`/`strip`;
  limits and `repeat_streak`; `unknown_tool`; the modes
  `off`/`observe`/`enforce`; the kill-switch rule.

### 15.5 TLS tests

- The server starts with the test CA and rejects versions below
  `min_version`; only the §14.1 cipher suites are negotiated.
- No open HTTP listener answers (except the explicit `plain_listen`).
- All endpoints are reachable over HTTPS; certificate reload without a
  restart.

### 15.6 Benchmarks

- Hot-path Go benchmarks (SSE chunk transit, field scanner, session hash,
  tool_call assembly, journal transaction) and an e2e overhead measurement
  against fakes: p50/p99 against the §6.5 budget; allocations per chunk via
  `-benchmem` in the report.

### 15.7 Android tests

- JVM tests of the parser and client (including the TLS socket factory and
  private-CA trust), snapshot parsing, auth, backoff, statistics, QR
  decoding, connection profiles.
- Gates: `make dev/android-test` green; `make dev/android-lint` clean
  (`NewApi` must not fire); `make dev/apk` builds.

### 15.8 Relay end-to-end gate (`make dev/test-relay`)

Hermetic e2e against the `relaytest` reference relay (§11.8): two fake
backends registered (this project's fake hub under `/api/monitor/` and a
foreign one under `/api/other/`), the REAL hub tunnel client
(`internal/relay`, loopback `ws://`) and a scripted monitor client.
Asserts:

1. Two backends registered; routing isolation in BOTH directions — a
   request for backend A's namespace never reaches backend B, and vice
   versa.
2. 401 without or with a wrong client token.
3. A bad tunnel token → the relay closes the socket with code 4401.
4. Tunnel down → client-leg requests get 503 with the JSON error body.
5. The whitelist rejects mutations and foreign paths.
6. The client header is stripped and never reaches the hub; the
   frame's `X-Hub-Client-Ip` is the true peer IP (a client-supplied
   value is overwritten, §11.4) and reaches the hub ONLY via the tunnel
   context — the dispatched request carries no such HTTP header; the
   monitor's `Authorization` is forwarded.
7. Reconnect after a relay restart (backoff, then a working tunnel again).
8. SSE streams through the tunnel (chunked `body` frames reach the
   client).
9. Defense in depth: the hub-side FIXED whitelist answers 403 even when
   the relay deliberately forwards a foreign path or a mutation.
10. `ws://` for non-loopback URLs is rejected at hub startup (config
    validation).

Cross-walk to §17.11 step 5: its nine e2e cases cover these ten
assertions with two folds — assertion 1 ("two backends registered") is
the precondition of case (1), and assertion 9 (defense in depth) is the
second half of case (5); every other assertion maps case-for-case.

### 15.9 Static gates

`go test -race ./...`, `go vet ./...`, `gofmt -l .` (empty), and
`govulncheck ./...` (`make dev/vuln`) — the vulnerability scan is a required
gate, not an option.

## 16. Agent workflow for development

The project is developed by an agent cycle (a multi-agent session). The
rules below are mandatory for every participant, including subagents;
subagent briefs carry them verbatim.

### 16.1 Roles

| Role | Who | Duties |
|---|---|---|
| Orchestrator | main session | iteration goal, findings registry, batch planning, subagent briefs, acceptance of diffs and reports (read-only); inside a cycle it writes no code, runs no gates, commits nothing |
| Scout | read-only subagent | zone research (code, docs), findings with levels P0–P3, an assessment of which tasks do not overlap and can run in parallel |
| Implementer | subagent | the sole writer of its batch: edits strictly per the brief, runs the gates, reports; makes no edits outside the list |
| Verifier | subagent | acceptance checks on the final tree: all gates in the devcontainer, reproduction of the acceptance complaints, functional runs on isolated instances; does not edit the tree |
| Releaser | subagent | commits exactly the agreed file set with the agreed message; does not change content; does not push |

The push is always performed by the human.

### 16.2 Iteration cycle

1. Orchestrator: iteration goal, findings registry, batch plan (what, where,
   who writes).
2. Scouts: zone analysis; a report in the format `file:lines, problem, why,
   minimal fix, level (P0–P3), risk` plus the list of zones checked clean;
   read-only.
3. Implementers: non-overlapping batches — in parallel; each runs its own
   gates and delivers a report in the brief's format.
4. Verifier: gates on the final tree, selective adversarial checks of what
   acceptance flagged, functional runs against fake gateways.
5. Releaser: commits per batch (the message is prepared by the orchestrator).
6. Orchestrator: iteration report, registry update; the push is done by the
   human.

### 16.3 Parallelization rules

- One writer per file or file set; non-overlapping batches run in parallel,
  overlapping ones strictly in sequence.
- Package contracts (`internal/*/types.go`) are fixed in batch 0: parallel
  batches converge to the contracts instead of negotiating as they go.
- Any change to an Appendix A file, a batch's file list, or a frozen stub
  signature (including the documented handovers `cmd/llm-hub/main.go`
  0 → 3A and the three `stub.go` 0 → 3B/3C) is a contract change — an
  orchestrator decision, never a silent edit inside a batch.
- Scouts may work in parallel with implementers (read-only).
- Two agents never edit the same package at the same time; a conflict is
  resolved by the orchestrator.

### 16.4 Mandatory items of a subagent brief

Subagents start with a clean context — the brief carries everything needed:

- The working directory (`~/work/llm-hub`) and the branch; an instruction to
  read `AGENTS.md` and the relevant sections of `docs/PLAN.md`.
- The exact list of edits with verified facts (files, lines, insertion
  points, all call sites); a "do not touch" list (other agents' files,
  tests outside the batch).
- Gates and expected results (`make dev/build`, `make dev/test`,
  `make dev/lint` — and where relevant `dev/vuln`, `dev/android-test`,
  `dev/android-lint`, `dev/apk`, `dev/test-relay` — in the devcontainer,
  non-interactively via `script -qec "make dev/<target>" /dev/null`).
- Report format: changes per file, gate results, `git diff --stat`,
  confirmations "did not commit / did not deploy".
- Hygiene, verbatim: everything the agent writes in the repository (code,
  comments, docs, commit messages, reports) is English; Russian survives
  only inside product UI localization string examples, which must contain
  no CJK glyphs and no half-Latin letters inside Cyrillic words. The
  browser is only the agent harness's in-app browser or the MCP browser;
  never
  spawn an external browser process; never touch the user's browser.
- Prohibitions: no commits, no deployment, no edits outside the list; only
  the releaser commits.

### 16.5 Findings registry and iteration reports

- The findings registry (levels P0–P3, statuses `recorded → approved → done
  → verified`) and the iteration reports are the owner's private
  infrastructure outside the repository (`~/work/llm-hub-agent/`); they never
  enter git.
- Every iteration records: version, gates before/after, applied changes,
  verification results, the commit id.

## 17. Batches

The batch table is the index; §17.1–§17.17 are the binding per-batch
specifications (goal, files, contracts, steps, acceptance, gates,
dependencies). The package contracts (exact type and function signatures) are
Appendix A; the API schemas are Appendix B. A change to a batch's file list or
to a contract file is a contract change — orchestrator decision, never a
silent edit inside a batch (§16.3).

Android paths are abbreviated: `…` = `android/app/src/main/java/io/llmhub/monitor`.

| Batch | Contents | Files (owner) | Depends on | Gates |
|---|---|---|---|---|
| 0 | Skeleton in the ALREADY initialized repository: `.devcontainer`, `Makefile`, Go module with BOTH runtime dependencies pinned, `cmd/llm-hub` stub, every package contract file (`internal/*/types.go`, verbatim from Appendix A) and the three frozen stubs (`internal/events/stub.go`, `internal/web/stub.go`, `internal/relay/stub.go`). The releaser's first commit includes the existing planning files (`docs/PLAN.md`, `AGENTS.md`, `README.md`, `.gitignore`); batch 0 adds the skeleton only | root, `.devcontainer/`, `Makefile`, `go.mod`, `go.sum`, `cmd/llm-hub/`, `internal/*/types.go`, `internal/events/stub.go`, `internal/web/stub.go`, `internal/relay/stub.go` | — | `dev/build`, `dev/test`, `dev/lint` |
| 1A | Config: model, validation, atomic write, keys, hot reload + tests | `internal/config/` | 0 | `dev/test`, `dev/lint` |
| 1B | Upstream clients `openai` and `rig`, per-gateway client manager, model discovery with cache + `httptest` tests | `internal/upstream/` | 0 | `dev/test`, `dev/lint` |
| 1C | Usage journal and aggregates (incl. sessions, `paid`/`external` marks, toolcall fields, `audit_log`), prices, windows, paid budgets, reset + tests | `internal/usage/` | 0 | `dev/test`, `dev/lint` |
| 1D | Auth (admin/monitor/proxy incl. class tokens, web sessions, fail-closed, throttle), middleware, secret masking + tests | `internal/auth/` | 0 | `dev/test`, `dev/lint` |
| 2A | Router: health, aliases, failover, hysteresis, manual primary, balancing (strategies, in-flight, saturation), session pins (keys, TTL, LRU), agent resolvers and paid/external rules (budgets, `allow_classes`, `external_enabled`) + tests | `internal/router/` | 1A, 1B, 1C | `dev/test`, `dev/lint` |
| 2B | Proxy `/v1/models`, `/v1/chat/completions`, SSE, measurements, toolcall inspector (chunk assembly, rules, actions, limits), journal writes; hot path with zero allocations per chunk (`sync.Pool`, incremental scanner, async journal) + tests and benchmarks | `internal/proxy/` | 1B, 1C, 2A | `dev/test`, `dev/lint` |
| 2C | Probes: staggered scheduler, daily cap, `source=probe` marking + tests | `internal/probes/` | 1B, 1C, 2A | `dev/test`, `dev/lint` |
| 3A | Management/status/stats/sessions/routing/policy/toolpolicy REST API, monitor read-only contract, web auth middleware, SSE mounts, TLS server assembly (incl. certificate reload), the full entry-point wiring (replaces the batch-0 stub) + `docs/API.md` + tests | `internal/api/`, `cmd/llm-hub/main.go`, `docs/API.md` | 1A, 1C, 1D, 2A, 2B, 2C | `dev/test`, `dev/lint`, `dev/build` |
| 3B | Embedded web: SSE hubs (real hub replaces the batch-0 stub), dashboard with live charts (SSE client, viewport clock, smoothing, spline, heat, layer cache, 16:9 blocks — model load, aggregate speed, badges, budgets, tool activity) + settings pages (incl. agent routing, policy, toolcall rules, the remote-access section with QR, the LAN provisioning QR, logout), statistics, state. Does NOT edit `cmd/` or `internal/api/` — everything goes through the batch-3A registration points | `web/`, `internal/web/`, `internal/events/` (the stubs are deleted) | 3A contract set (types + endpoint list) | `dev/test`, `dev/lint`, `dev/build`, manual dashboard check |
| 3C | Relay integration: hub-side tunnel client to the shared external relay (replaces the batch-0 stub), the `relaytest` in-process reference relay, the §11.3–§11.4 protocol spec implementation, the hermetic e2e gate | `internal/relay/`, `internal/relay/relaytest/` (the stub is deleted) | 3A | `dev/test`, `dev/test-relay`, `dev/lint`, `dev/build` |
| 4A | Android core: client, snapshot, parser, backoff, monitor-token auth, TLS/CA, QR payload parsing and decoding, self-update, connection profiles (direct/relay with fallback), token store + JVM tests; Gradle scaffolding | `…/net/`, `…/tools/`, Gradle files, manifest+resources skeleton | 3A contract set (types + endpoint list + `docs/API.md`) | `dev/android-test`, `dev/android-lint` |
| 4B | Android UI: chart engine (rings, Path, offscreen layers, smoothing/spline, 16:9 blocks), dashboard (model load, aggregate speeds, badges, tool activity), statistics (incl. agent classes, paid/external, tools), switch history, model list, settings (incl. connection profiles and manual override), QR provisioning screens, both themes and both languages | `…/ui/`, `res/**`, manifest activity entries | 4A | `dev/android-test`, `dev/android-lint`, `dev/apk`, manual acceptance scenario |
| 4C | Android shell and system: autostart, fullscreen, screen policy, brightness, Wi-Fi, sleep/wake, kiosk mode, self-update install helper, APK build and deploy | `…/shell/`, shell resource strings, manifest receiver/service entries, `android/scripts/` | 4B | `dev/apk`, `dev/android-lint`, manual acceptance scenario |
| 5A | Deploy: the systemd unit, TLS (CA, certificate, fetch-ca), config example, deploy README (incl. token rotation for every credential), `docs/agents.md` (agent map). No relay unit — the shared relay is external infrastructure (§11.1) | `deploy/`, `docs/` | 3A, 3B | `dev/build`, `dev/lint` |
| 5B | Verification: all gates in the devcontainer, the integration run on fakes, overhead measurements (p50/p99, allocations per chunk), the relay e2e run, the manual scenario | — (read-only) | all | all |
| 5C | Release: commits per batch, messages with trailers, push preparation | — | 5B | — |

Start rules: batches 3B and 4A may start once the 3A CONTRACT set —
the package types plus the endpoint list — is accepted; 4A additionally needs
`docs/API.md` accepted. Full 3A completion is not required for either.
3C starts after 3A completes.

Parallelization: 1A–1D run in parallel (disjoint packages); 2A–2C after the
1-series (2B and 2C can run in parallel after 2A); 3B and 4A after the 3A
contract set; 3C after 3A; 4B then 4C strictly serialized (they append to the
shared `AndroidManifest.xml` and `res/values*/strings.xml`); 5A in parallel
with 4B/4C. One writer per file; type overlaps are settled through the
contracts in `internal/*/types.go` from batch 0. Documented sequential
handovers inside one file: `cmd/llm-hub/main.go` (0 → 3A), the three
`stub.go` files (0 → 3B/3B/3C), the manifest and resource strings
(4A → 4B → 4C, append-only).

### 17.1 Batch 0 — skeleton and package contracts

- **Goal.** Create the repository skeleton (devcontainer, Makefile, Go
  module) and every package-contract file so that all later batches
  compile against fixed contracts.
- **Files.** `.devcontainer/Dockerfile`, `.devcontainer/devcontainer.json`,
  `Makefile`, `go.mod`, `go.sum`, `cmd/llm-hub/main.go` (minimal stub,
  replaced by batch 3A), `internal/config/types.go`,
  `internal/upstream/types.go`, `internal/usage/types.go`,
  `internal/auth/types.go`, `internal/router/types.go`,
  `internal/proxy/types.go`, `internal/probes/types.go`,
  `internal/api/types.go`, `internal/events/types.go`,
  `internal/events/stub.go`, `internal/web/stub.go`,
  `internal/relay/types.go`, `internal/relay/stub.go`.
- **Contracts.** Every `types.go` file is copied VERBATIM from Appendix A
  (A.1–A.12); the three stub files are copied verbatim from A.8, A.9 and
  A.10; the entry-point stub is A.13; the module path is `llm-hub`.
- **Steps.**
  1. Create `.devcontainer/`: base image `golang:1.26-bookworm`; install
     `make`, `git`, `openjdk-17-jdk-headless`, `unzip`, `wget`; install
     the Android SDK cmdline-tools under `/opt/android-sdk`, accept the
     licenses (`sdkmanager --licenses`) and install
     `platforms;android-34` and `build-tools;34.0.0`;
     `devcontainer.json` registers the workspace and sets
     `ANDROID_HOME=/opt/android-sdk`.
  2. Create `go.mod` (`module llm-hub`, `go 1.26`) and pin BOTH runtime
     dependencies now — `modernc.org/sqlite` and
     `github.com/gorilla/websocket` — via `go mod tidy` and
     `go mod download` in the container. No later batch edits `go.mod`:
     the dependency set is fixed here.
  3. Create the `Makefile` with exactly the targets of §4.2.
  4. Create the ten `internal/*/types.go` files verbatim from
     Appendix A.
  5. Create the three stub files (`internal/events/stub.go`,
     `internal/web/stub.go`, `internal/relay/stub.go`) verbatim from
     Appendix A.
  6. Create `cmd/llm-hub/main.go` from Appendix A A.13.
  7. In the container: `go mod tidy`, then run the gates.
- **Acceptance.** `make dev/build` produces `bin/llm-hub`; `make dev/test`
  and `make dev/lint` are green (no tests yet — trivially green;
  `gofmt -l .` prints nothing); every package of §4.1 exists with its
  contract file; `git status` shows only the files of this batch plus
  `go.sum`.
- **Gates.** `make dev/build`, `make dev/test`, `make dev/lint` (all in
  the container, non-interactively via
  `script -qec "make dev/<target>" /dev/null`).
- **Depends on.** Nothing — the repository and the planning files already
  exist; the releaser's first commit includes them (§16).

### 17.2 Batch 1A — `internal/config`

- **Goal.** Implement the configuration model: defaults, strict loading,
  validation of every §5.4 rule, atomic write, hot reload and the
  secret-file helper.
- **Files.** `internal/config/config.go`,
  `internal/config/manager.go`, `internal/config/config_test.go`,
  `internal/config/manager_test.go`.
- **Contracts.** Appendix A A.1: the types (already in place) and the
  functions `Defaults`, `Load`, `Validate`, `WriteAtomic`,
  `EffectiveToolMode`, `NewManager`, `Snapshot`, `Path`, `Reload`,
  `CheckReload`, `Subscribe`, `ReadSecretFile`.
- **Steps.**
  1. `config.go`: `Defaults()` returns the §5.2 defaults exactly —
     `listen` `0.0.0.0:8095`, `sessions_max` 10000,
     `max_concurrent_requests` 256, TLS enabled with `min_version` "1.2",
     gateway defaults (kind `openai`, enabled, `timeout_s` 120,
     `connect_timeout_s` 5, `weight` 1), alias defaults (strategy
     `priority`, session `auto`/1800/86400), agent routing resolvers
     `["header_class","header_tier","token_class","user_agent"]`, policy
     defaults (`external_enabled` true, `on_exhausted` `fallback`),
     tool-policy defaults (`observe`/`abort`/`deny`), health defaults
     (§5.2 `health` table), limits defaults (§5.2 `limits` table), relay
     defaults (disabled, `heartbeat_s` 15, `backoff_min_s` 1,
     `backoff_max_s` 60, `client_header` "X-Hub-Relay").
  2. `Load(path)`: read the file; start from `Defaults()`; decode with
     `json.Decoder` + `DisallowUnknownFields` (unknown fields are
     errors); call `Validate()`. Absent fields keep the defaults
     (defaults base + unmarshal over it).
  3. `Validate()`: implement EVERY rule of §5.4 as a separate check
     function with a descriptive error; keep a checklist comment mapping
     each §5.4 bullet to its function.
  4. `WriteAtomic(path, c)`: marshal (two-space indent), write to
     `path+".tmp"` with mode 0600, then `os.Rename`.
  5. `manager.go`: `NewManager(path)` loads and validates (error → the
     caller must not start the server); `Snapshot()` returns the current
     immutable config; `CheckReload()` compares the file mtime and
     reloads on change; `Reload()` validates first — a broken config is
     never applied (§5.5); `Subscribe(fn)` calls `fn` after every
     successful reload; `ReadSecretFile(path)` reads, trims ASCII
     whitespace and logs a warning (does not fail) when the mode is not
     0600. The config package never reads environment variables — env
     fallback belongs to `internal/auth` (§17.5).
  6. `EffectiveToolMode`: nil `tool_policy` → `off`; a present block with
     an empty `mode` → `observe`; otherwise the configured mode.
  7. Tests: one case per §5.4 bullet — unknown chain gateway, bad
     `primary_gateway`, unknown resolver name, unknown tier in the
     maps, unknown `proxy_tokens[].class`, `base_url` scheme not
     http/https, duplicate gateway/alias/token ids, invalid `admin_ips`
     entry, tool-rule pattern syntax, tool-policy enum values, relay url
     without `tunnel_token_file` and the reverse, `ws://` non-loopback,
     `wss://` without `ca_file`, budget/policy references; defaults
     merge (a file setting only `tls.min_version` keeps
     `tls.enabled`); broken reload keeps the old snapshot; atomic write
     round-trip.
- **Acceptance.** All tests green with `-race`; the §5.4 checklist comment
  enumerates a test for every bullet; `gofmt` clean.
- **Gates.** `make dev/test`, `make dev/lint`.
- **Depends on.** Batch 0.

### 17.3 Batch 1B — `internal/upstream`

- **Goal.** Implement the gateway clients (openai-compatible and rig),
  the per-gateway client manager and model discovery with its cache.
- **Files.** `internal/upstream/client.go`,
  `internal/upstream/manager.go`, `internal/upstream/discovery.go`,
  `internal/upstream/client_test.go`,
  `internal/upstream/discovery_test.go`.
- **Contracts.** Appendix A A.2: `ModelInfo`, `ModelList`, `RigState`;
  `NewClient`, `Chat`, `ListModels`, `RigState` (method), `NewManager`,
  `Apply`, `Client` (method), `NewDiscovery`, `Start`, `Refresh`,
  `List` (method).
- **Steps.**
  1. `client.go`: `NewClient(gw, key)` builds one `*http.Client` per
     gateway — `Transport` with keep-alive, `MaxIdleConnsPerHost` 8,
     `TLSClientConfig` `min_version` per §14.1; total timeout
     `timeout_s`, dialer timeout `connect_timeout_s`. `Chat(ctx, body)`
     sends `POST <base_url>/chat/completions` with
     `Authorization: Bearer <key>` (omitted when the key is empty),
     `Content-Type: application/json`, the raw body — exactly one
     attempt, no retries (failover is the router's, §6.2).
  2. `ListModels(ctx)`: `GET <base_url>/models`; parse `data[].id` and
     `data[].context_length` when present; treat 5xx/network errors as
     errors.
  3. `RigState(ctx)` (rig gateways only): `GET <scheme+host of
     base_url>/api/state`; parse `engine_up` (bool) and
     `loaded_model` (string); any transport error → the state is
     "engine down".
  4. `manager.go`: `Apply(gws, keys)` rebuilds the client map per
     gateway id (old clients are dropped; idle connections closed);
     `Client(id)` looks up by gateway id.
  5. `discovery.go`: `NewDiscovery(m, cfg, refresh)`; `Start(ctx)` runs
     a ticker of `health.models_refresh_s`; each cycle polls every
     ENABLED gateway; on success store the list with `fetched_at` and
     clear `stale`; on failure keep the last list, set `stale` and
     `last_error`; `Refresh(ctx)` runs one cycle immediately (used on
     config reload); `List(id)` returns the cached `ModelList`.
  6. Tests with `httptest` fake gateways: chat streaming passthrough of
     the raw body, key header set/omitted, rig `/api/state` parsing
     (engine up/down, loaded model), discovery polling + stale marking,
     `Apply` rebuild.
- **Acceptance.** Tests green with `-race` against fakes; no request to
  a disabled gateway during discovery; `gofmt` clean.
- **Gates.** `make dev/test`, `make dev/lint`.
- **Depends on.** Batch 0.

### 17.4 Batch 1C — `internal/usage`

- **Goal.** Implement the SQLite journal (async records, sync audit),
  aggregates, prices, budgets, session aggregates, the history ring with
  its 2 s append sampler (plus the 500 ms live publish cadence, owner
  request 2026-12-31) and all statistics queries.
- **Files.** `internal/usage/journal.go`, `internal/usage/schema.go`,
  `internal/usage/record.go`, `internal/usage/aggregate.go`,
  `internal/usage/prices.go`, `internal/usage/budgets.go`,
  `internal/usage/audit.go`, `internal/usage/ring.go`,
  `internal/usage/stats.go`, `internal/usage/sessions.go`,
  `internal/usage/journal_test.go`, `internal/usage/ring_test.go`,
  `internal/usage/stats_test.go`.
- **Contracts.** Appendix A A.3: `Record`, `AuditEntry`, `DiffField`,
  `BudgetStatus`, `StatsQuery`, `StatsResult` and its sub-types,
  `ModelSpeed`, `GatewaySpeed`, `ToolCallStats` and its sub-types,
  `SessionAggregate`, `DayBrief`, `LoadRow`, `LoadSource`; `Open`,
  `Close`, `Record`, `Audit`, `SpendProbeTokens`, `ProbeBudgetLeft`,
  `Exhausted`, `Budgets`, `Stats`, `Speeds`, `GatewaySpeeds`,
  `ToolCallStats` (method), `SessionAggregates`, `SetPrices`, `Reset`,
  `Points`, `StartSampler`, `DayBrief`.
- **Steps.**
  1. `schema.go`: open `usage.db` (0600 inside the 0700 `DATA_DIR`) via
     `modernc.org/sqlite`; create the tables of §9.1 with fixed column
     sets; `meta` holds service counters (probe token spend per day,
     dropped-record counter); schema version row.
  2. `record.go`: `Record(r)` hands `r` to a buffered channel; a single
     background worker batches inserts in one transaction; when the
     channel is full the record is DROPPED and the drop counter in
     `meta` increments — a response is never blocked (§6.5).
  3. `audit.go`: `Audit(e)` writes synchronously (its own transaction)
     — audit rows are never dropped (§10.3).
  4. `aggregate.go`: hourly/daily aggregates per (gateway, model):
     requests, errors, tokens, summed/averaged TTFT and tok/s; updated
     by the worker after each batch; queries read the aggregates, not
     the raw rows.
  5. `prices.go`: the `prices` table loaded from
     `cfg.Snapshot().Prices` at `Open`; `SetPrices` writes the table
     (used by `PUT /api/stats/prices`).
  6. `budgets.go`: `Exhausted(gatewayID)` — daily tokens spent
     (journal sums for the local day, `source=real` plus `source=probe`)
     and monthly cost (tokens × prices for the local month) against the
     `policy.budgets` limits from the config snapshot; null limits are
     unlimited; `Budgets()` returns the remainder view.
  7. `sessions.go`: window aggregates over the masked hash prefixes —
     top dialogs by requests/tokens/cost; no content.
  8. `ring.go`: fixed-capacity ring (4500 points ≈ 2.5 h at one point
     per ~2 s); `StartSampler(ctx, src, pub)` runs two cadences: the
     ring ticker appends one point every ~2 s (history retention), the
     live ticker publishes every 500 ms without appending (owner
     request 2026-12-31). Each point is built from `src.LoadRows()`
     (per-model `inflight`, `active_sessions`), the live per-model
     token-rate registry (`liverate.go`: Δtokens/Δt of the cumulative
     per-chunk completion estimates fed by the proxy SSE loop — the
     current aggregate throughput, owner semantics 2026-12-31; the
     gateway `tok_s` is the per-gateway sum of the same rates) and the
     internal per-gateway windows (`tok_s` rolling mean, `ttft_ms`,
     `req_min`, `err_min`) plus the per-model `tok_s_agg` commit-driven
     fallback (tokens of that model over a sliding ~10 s window
     divided by the window) for models/gateways without live entries;
     the ring tick appends it to the ring, the live tick only calls
     `pub.Point(p)`. Ring series are computed over `source=real`
     records only — probes never enter the ring (they also never reach
     the live registry: they bypass the proxy). `Points(windowS)`
     returns the tail for the window.
  9. `stats.go`: `Stats(q)` — totals, series (hourly buckets),
     breakdowns by gateway/model/agent class, cost, external share;
     `Speeds()` (per model, from the last 60 s of records, with the
     estimate flag), `GatewaySpeeds()` (live-preferred gateway speeds:
     the per-gateway sum of the live rates, commit-driven rolling means
     as the fallback), `ToolCallStats`
     (calls/blocks by tool, model, gateway, class; top list; block
     reasons), `DayBrief()` (today's requests/tokens/errors and the
     external share); `include_probes` honored everywhere except the
     ring.
  10. Tests: async record (drop on full channel does not error), audit
      sync write, budget exhaustion by day/month (fake clock or seeded
      rows), aggregates vs raw sums, probe exclusion and the
      `include_probes` flag, the `tokens_estimated` flag round-tripping
      through `requests` (surfaced by `Speeds`), ring point fields per
      §9.2, `Points` window tail, prices round-trip.
- **Acceptance.** Tests green with `-race`; a full `Record` → `Stats`
  round-trip works against a temp-file database; `gofmt` clean.
- **Gates.** `make dev/test`, `make dev/lint`.
- **Depends on.** Batch 0.

### 17.5 Batch 1D — `internal/auth`

- **Goal.** Implement credential verification (admin, monitor,
  proxy/class tokens with the env fallback), web sessions, auth
  throttling, masking and the request-context identity helpers.
- **Files.** `internal/auth/checker.go`,
  `internal/auth/sessions.go`, `internal/auth/throttle.go`,
  `internal/auth/checker_test.go`,
  `internal/auth/sessions_test.go`,
  `internal/auth/throttle_test.go`.
- **Contracts.** Appendix A A.4: `WithIdentity`, `IdentityFrom`,
  `Mask`; `NewChecker`, `HasAdmin`, `HasMonitor`, `VerifyAdmin`,
  `VerifyMonitor`, `VerifyProxy`, `AdminIPAllowed`, `MonitorToken`;
  `NewSessions`, `Create`, `Valid`, `Drop`; `NewThrottle`, `Blocked`,
  `Fail`.
- **Steps.**
  1. `checker.go`: `NewChecker(cfg, env)` resolves credentials at
     construction AND on every config reload (subscribe): admin token
     from `admin_token_file` or env `LLM_HUB_ADMIN_TOKEN`; monitor
     token from `monitor_token_file` or env `LLM_HUB_MONITOR_TOKEN`;
     proxy tokens from `proxy_tokens[].token_file`. All comparisons:
     SHA-256 of both sides with `crypto/subtle.ConstantTimeCompare`
     (§10.1). A file that is set in the config but missing on disk
     (after the env fallback) is a construction error — fail fast
     (§5.4); absent file and absent env → the corresponding `Has*` is
     false (fail-closed mode, not an error).
  2. `VerifyProxy(token)` returns the token id and class ("" when
     none); `AdminIPAllowed(ip)` matches `admin_ips` (IPs and CIDRs;
     empty list = any).
  3. `MonitorToken()` returns the raw monitor token value — used ONLY
     by the QR endpoints of batch 3A (admin scope); never logged.
  4. `sessions.go`: in-memory map with 12 h TTL (create → random
     256-bit id, `crypto/rand`), `Valid` checks expiry, `Drop` removes;
     the whole store is lost on restart (§10.2).
  5. `throttle.go`: sliding 60 s window per source IP; `Fail(ip, now)`
     records a failed attempt; `Blocked(ip, now)` is true at or above
     `limits.auth_throttle.attempts_per_minute` (default 10).
  6. `Mask`: `<first 3>…<last 4>` of the secret; secrets shorter than
     8 chars mask to `…`.
  7. Tests: constant-time compare (equal and unequal), fail-closed
     flags, env fallback precedence (file first, then env), the
     missing-file startup error, session create/expire/drop, throttle
     boundary (the 10th failure blocks; the window slides), masking
     format.
- **Acceptance.** Tests green with `-race`; no token value appears in
  any test log output; `gofmt` clean.
- **Gates.** `make dev/test`, `make dev/lint`.
- **Depends on.** Batch 0.

### 17.6 Batch 2A — `internal/router`

- **Goal.** Implement gateway/model health, alias balancing with all
  five strategies, failover, session pins, the agent-class resolvers,
  the paid/external admission rules and the in-flight counters.
- **Files.** `internal/router/router.go`,
  `internal/router/health.go`, `internal/router/strategy.go`,
  `internal/router/pins.go`, `internal/router/resolve.go`,
  `internal/router/status.go`, `internal/router/router_test.go`,
  `internal/router/strategy_test.go`,
  `internal/router/pins_test.go`,
  `internal/router/resolve_test.go`,
  `internal/router/health_test.go`.
- **Contracts.** Appendix A A.5: `Status` and its constants,
  `BudgetSource`, `HealthReporter`, `DialogMessage`,
  `SessionKeyResult`, `Decision`, `SessionInfo`, `RouteInfo`,
  `GatewayStatus`, `ModelStatus`, `Snapshot`; `New`, `SessionKey`,
  `Resolve`, `Select`, `Failover`, `InflightStart`, `InflightDone`,
  `NoteRequest`, `LoadRows`, `Snapshot` (method), `Routes`,
  `Switches`, `Sessions`, `DropSession`, `ReportProbe`,
  `ReportRealRequest`, `ReportMisconfigured`.
- **Steps.**
  1. `health.go`: per gateway and per model status with the §8.3
     transition table — probe failure/success streaks
     (`fail_threshold`/`recover_threshold`), `misconfigured` from
     `ReportMisconfigured`, `degraded` from the trailing-window
     real-request failure rate (`degraded_error_rate_pct` over
     `degraded_window_s`; failures = 5xx, 429, network errors; other
     4xx ignored). Every transition publishes an `events.StatusEvent`
     and, for route effects, an `events.SwitchEvent` where applicable.
  2. `strategy.go`: the five strategies of §7.3 exactly — `priority`
     (chain order, `up` before `degraded`), `round_robin` (carousel
     pointer over the eligible set), `least_inflight` (tie → chain
     order), `weighted` (smooth WRR per the §7.3 pseudocode, state per
     gateway), `fastest` (EWMA with a 60 s half-life per the §7.3
     formula, fed by completed real and probe requests; no data sorts
     last).
  3. `pins.go`: the §7.2 pin table — `sessions_max` LRU, idle/total
     TTLs from the alias, affinity beats strategy, failover moves the
     pin, manual `primary_gateway` affects NEW pins only, `NoteRequest`
     updates requests/tokens, `DropSession` resets one pin; ephemeral
     sessions: statistics-only rows, no pin, 600 s expiry, surfaced in
     `Sessions`.
  4. `resolve.go`: the §7.1 session-key chain — `X-Session-Id`
     (trim ASCII whitespace, truncate to 128 bytes without splitting a
     UTF-8 sequence, case preserved), `user` field, prefix hash
     (SHA-256 of alias id + serialization of all messages except the
     last user message, role + text, at most 16 KiB total), ephemeral
     full-body hash, `affinity: "off"`; only the hash is kept. The
     §7.4 resolvers in configured order (`header_class`,
     `header_tier`, `token_class`, `user_agent`); an explicit
     `gateway/model` or exact alias id always wins; unknown values fall
     back silently to the requested model; the resolved class is
     returned for journaling.
  5. `router.go`: `Select` — candidates from the chain, drop `down`/
     `misconfigured`/saturated (`inflight >= max_inflight` when set),
     `degraded` stays eligible; admission: `allow_classes` (a request
     with a resolved class not in the list skips the gateway; no class
     → bypass), budgets (`BudgetSource.Exhausted` → skip, or reject per
     `on_exhausted`), `external_enabled=false` excludes external
     gateways; pinned session followed when healthy and not saturated;
     no eligible variant → `ErrSaturated`; budget reject with no
     eligible fallback → `ErrBudgetExhausted`; the selection reason
     (`affinity`, `strategy:<name>`, `failover`) is part of the
     decision. `Failover` excludes the failed variant for this request
     and continues down the chain (before the first token only — the
     proxy enforces that, §6.2). `ReportRealRequest` feeds `degraded`;
     `InflightStart`/`InflightDone` maintain per-gateway and per-model
     counters (used by `least_inflight`, saturation and `LoadRows`).
  6. `status.go`: `Snapshot`, `Routes` (current variant per alias),
     `Switches` (last 100 switch events), `Sessions`, `DropSession`.
  7. Tests: every strategy with deterministic expectations (the smooth
     WRR sequence for weights 100/50/1 spelled out; the EWMA formula
     with fixed timestamps), pin TTL/LRU/ephemeral rules, the session
     key chain including normalization, resolver order and explicit
     model wins, `allow_classes` admission + no-class bypass, budgets
     (fallback and reject), `external_enabled` kill-switch,
     saturation → `ErrSaturated`, failover moves the pin, hysteresis
     and the full §8.3 transition table including `degraded`.
- **Acceptance.** Tests green with `-race`; the smooth WRR and EWMA
  tests assert exact numeric sequences; `gofmt` clean.
- **Gates.** `make dev/test`, `make dev/lint`.
- **Depends on.** Batches 1A, 1B, 1C.

### 17.7 Batch 2B — `internal/proxy`

- **Goal.** Implement `/v1/models` and `/v1/chat/completions`: the
  streaming proxy with failover, measurements, the toolcall inspector
  and the zero-allocation hot path.
- **Files.** `internal/proxy/handler.go`,
  `internal/proxy/models.go`, `internal/proxy/chat.go`,
  `internal/proxy/scanner.go`, `internal/proxy/toolcall.go`,
  `internal/proxy/pool.go`, `internal/proxy/overhead.go`,
  `internal/proxy/handler_test.go`,
  `internal/proxy/scanner_test.go`,
  `internal/proxy/toolcall_test.go`,
  `internal/proxy/bench_test.go`.
- **Contracts.** Appendix A A.6: `ToolVerdict`, `Overhead`; `New`,
  `ServeHTTP`, `Overhead` (method), the `Deps` struct (declared by this
  batch in `handler.go` per A.6).
- **Steps.**
  1. `models.go`: `/v1/models` per §6.1 — union of discovered gateway
     models (`gateway/model`, `owned_by` = gateway id,
     `context_length` when provided) plus aliases (`owned_by`
     `llm-hub`); external gateways hidden while
     `policy.external_enabled=false`; a class-token request
     (`auth.IdentityFrom`) sees only gateways whose `allow_classes`
     permits its class or that have none; health does not affect the
     listing. Response shape: Appendix B B.19.
  2. `chat.go`: read the body once (limit `max_body_bytes` → 413
     `body_too_large`); resolve the model (`router.Resolve`), compute
     the session key (`router.SessionKey` with the messages extracted
     by the scanner); acquire the global semaphore
     (`max_concurrent_requests`; exceeded → 429 `saturated` with
     `Retry-After: 1`); `router.Select`; loop: send via
     `upstream.Manager.Client(...).Chat`, on a pre-first-token failure
     (network error, timeout, status in `health.retry_statuses`)
     `router.Failover` and retry along the chain — never after the
     first token; stream the response with an immediate `Flush` per
     chunk; when a `filter_request` rule matches (step 4), rebuild the
     body once before the first send (tools removed,
     `Content-Length` recalculated); after the stream: journal one
     `usage.Record` (chosen variant, alias, failover flag + failed
     origin, reason, session, class, TTFT, total, tokens, tok/s,
     estimate flag, paid/external marks, tool calls, blocks),
     `router.NoteRequest`, `router.InflightDone`. Errors:
     `ErrSaturated` → 429 `saturated` + `Retry-After: 1`;
     `ErrBudgetExhausted` → 429 `budget_exhausted`, NO `Retry-After`;
     unknown model → 404 `unknown_model`; malformed structure → 400
     `malformed_request`; every eligible variant failed before the
     first token with no upstream response → 502 `upstream_error`; an
     upstream answer is proxied unchanged (§6.1). Bodies: Appendix B
     B.20.
  3. `scanner.go`: the incremental line-oriented SSE scanner — extract
     only `tool_calls` (id, name, arguments across chunks),
     `usage`, `finish_reason`; NO full unmarshal on the hot path;
     feed the assembly of step 4; also extract the message
     serialization for the session-key prefix (roles + text, 16 KiB
     cap) BEFORE the upstream call.
  4. `toolcall.go`: the inspector per §6.4 — rule matching (scope
     `*`, `gateway:`, `model:`, `alias:`, `class:`; first match wins;
     tool patterns exact, `prefix*`, `*suffix`, `*`), actions
     `allow`/`deny`/`filter_request`, limits (`per_request`,
     `per_session_hour` — in-memory per session key — and
     `repeat_streak` loop detection), `unknown_tool` handling,
     `on_blocked` behaviors (`abort` breaks the stream with a clear
     error, `finish` ends with `finish_reason: stop` + a textual
     note, `strip` drops the tool_call from the stream); every call
     and block: journal fields + `events.ToolCallEvent` (blocked
     flag). Policy source: `cfg.Snapshot().ToolPolicy` through
     `config.EffectiveToolMode` (nil = off).
  5. `pool.go`: `sync.Pool` for buffers, scanners and JSON builders;
     atomic counters; no mutexes on the request path (§6.5).
  6. `overhead.go`: p50/p99 of (upstream first byte − client first
     byte) in a rolling window, exposed via `Overhead()` for
     `/api/status`.
  7. Tests + benchmarks: SSE passthrough (chunk equality), TTFT/usage
     measurement and the estimate path, failover before/after the
     first token, `filter_request` body rebuild (once), toolcall
     assembly from split chunks, rule order/scopes/patterns, the
     three `on_blocked` actions, limits + `repeat_streak`,
     `unknown_tool`, the kill-switch rule, error codes and bodies
     per Appendix B B.20. Benchmarks (`bench_test.go`): chunk transit,
     scanner, session hash, tool_call assembly, journal transaction —
     each with `-benchmem` targets of zero allocations per chunk.
- **Acceptance.** Tests green with `-race`; benchmarks run and report
  zero allocations per chunk in the steady state (the numbers are
  recorded by batch 5B); `gofmt` clean.
- **Gates.** `make dev/test`, `make dev/lint`.
- **Depends on.** Batches 1B, 1C, 2A.

### 17.8 Batch 2C — `internal/probes`

- **Goal.** Implement the staggered probe scheduler with the daily
  token cap and the immediate gateway test.
- **Files.** `internal/probes/scheduler.go`,
  `internal/probes/scheduler_test.go`.
- **Contracts.** Appendix A A.7: `ProbeResult`; `New`, `Start`,
  `Stop`, `TestGateway`.
- **Steps.**
  1. `New(cfg, clients, discovery, health, journal, pub)` stores the
     dependencies; `Start(ctx)` runs the cycle loop of
     `health.probe_interval_s` (default 60).
  2. Per cycle: collect the models of every enabled gateway from the
     discovery cache; send one minimal chat request per model — body
     `{"model":"<model>","max_tokens":<probe_max_tokens>,
     "messages":[{"role":"user","content":"ping"}]}` — staggered
     evenly across the interval (offset i×interval/N, no burst);
     success/failure and latency go to `router.ReportProbe`;
     token spend (from the response `usage` or the estimate) goes to
     `journal.SpendProbeTokens`; every attempt writes one
     `usage.Record` with `source=probe`.
  3. Daily cap: before each probe, `journal.ProbeBudgetLeft()`; at
     zero, probes stop until the next local day (a timer to the next
     midnight; the cycle continues the next day).
  4. Rig gateways: after the probe, also fetch `RigState`; engine
     down or model not loaded → report the probe as failed for that
     model (routability per §8.4).
  5. `TestGateway(ctx, id)` — one immediate probe of the FIRST model
     of the gateway's discovery list (or a `ListModels` call when the
     list is empty); returns `ProbeResult` for
     `POST /api/gateways/{id}/test`; does not touch health state or
     the journal.
  6. Tests: stagger offsets are distinct and inside the interval, the
     cap stops probes for the day, `source=probe` records never enter
     user totals (asserted via `usage.Stats` with and without
     `include_probes`), `TestGateway` result mapping.
- **Acceptance.** Tests green with `-race`; `gofmt` clean.
- **Gates.** `make dev/test`, `make dev/lint`.
- **Depends on.** Batches 1B, 1C, 2A.

### 17.9 Batch 3A — `internal/api` + entry point + `docs/API.md`

- **Goal.** Implement the whole management/monitor REST API, the web
  auth middleware, the SSE mounts, the TLS server assembly and the
  full entry-point wiring; write the monitor-facing API contract
  `docs/API.md` so batches 3B and 4A code against it.
- **Files.** `internal/api/server.go`, `internal/api/middleware.go`,
  `internal/api/login.go`, `internal/api/gateways.go`,
  `internal/api/aliases.go`, `internal/api/settings.go`,
  `internal/api/status.go`, `internal/api/sessions.go`,
  `internal/api/routing.go`, `internal/api/policy.go`,
  `internal/api/toolpolicy.go`, `internal/api/stats.go`,
  `internal/api/history.go`, `internal/api/relaystatus.go`,
  `internal/api/qr.go`, `internal/api/audit.go`,
  `internal/api/monitor.go`, `internal/api/apidocs_test.go`,
  `internal/api/*_test.go` (one per endpoint group),
  `cmd/llm-hub/main.go` (REPLACES the batch-0 stub),
  `docs/API.md`.
- **Batch 3A sanctioned extension.** `internal/usage/readers.go` adds
  exactly two exported methods — `Prices() map[string]config.Price` and
  `AuditRows(limit int) []AuditEntry` — the read side of the two stores
  batch 1C shipped with a write side only (GET /api/stats/prices and
  GET /api/audit); every batch-1 usage file stays byte-identical.
- **Contracts.** Appendix A A.12 (the `api` types: `ErrorBody`,
  `WebPages`, `EventsHubs`, `HistorySource`, `RelayStatusSource`,
  `ProxySource`) and A.13 (the entry point); Appendix B (every
  request/response body); consumes `config`, `auth`, `router`, `usage`,
  `upstream`, `probes`, `events`, `relay` contracts.
- **Steps.**
  1. `server.go`: `NewServer(deps)` with `Deps` exactly as A.12
     (`Cfg`, `Auth`, `Sessions`, `Throttle`, `Router`, `Usage`,
     `Discovery`, `Probes`, `Proxy`, `V1`, `Relay`, `Hub`, `History`);
     `Handler()` returns the route tree, `Mount(mux)` registers it. Route table
     (Go 1.22 `ServeMux` patterns, method-specific): every endpoint of
     §10.4 and §10.6 — `POST /api/login`, `POST /api/logout`,
     `/api/gateways` (GET, POST), `/api/gateways/{id}` (PUT, DELETE),
     `POST /api/gateways/{id}/test`, `/api/aliases` (GET, POST),
     `/api/aliases/{id}` (PUT, DELETE), `GET/PUT /api/settings`,
     `GET /api/status`, `GET /api/events`, `GET /api/sessions`,
     `DELETE /api/sessions/{id}`, `GET/PUT /api/routing`,
     `/api/routing/tokens` (GET, POST),
     `DELETE /api/routing/tokens/{id}`, `GET/PUT /api/policy`,
     `GET/PUT /api/toolpolicy`, `GET /api/stats`,
     `GET /api/stats/speeds`, `GET/PUT /api/stats/prices`,
     `POST /api/stats/reset`, `GET /api/toolcalls`,
     `GET /api/history`, `GET /api/relay/status`,
     `GET /api/qr/lan`, `GET /api/qr/relay`, `GET /api/audit`,
     `GET /api/monitor/state`, `GET /api/monitor/history`,
     `GET /api/monitor/events`, `GET /api/monitor/version`,
     `GET /api/monitor/apk`, and `/debug/pprof/*` under the admin
     token only.
  2. `middleware.go`: the auth pipeline per §10.1–§10.2 — the auth
     throttle and IP logging resolve the client IP as
     `relay.ClientIP(ctx)` (the tunnel context value, §11.2, A.10 —
     non-empty only for tunneled traffic) else the TCP peer, so
     per-client buckets survive the shared tunnel; the middleware
     unconditionally strips `X-Hub-Client-Ip` from every incoming
     network request on every listener — never read from the network;
     every request body — every `/api/*` endpoint (`POST /api/login`
     included) and the `/v1` proxy path alike — is wrapped with
     `http.MaxBytesReader` at `limits.max_body_bytes` (exceeded → 413
     `body_too_large`, §5.2); scope split first, then the
     scope-aware throttle check inside the login and admin scopes
     (`Throttle.Blocked` → 429
     `{"error":"auth_throttled"}` + `Retry-After`; the public reads and
     the monitor namespace are never blocked — owner decision
     2026-12-31);
     `/api/monitor/*` → monitor token (missing token configured →
     503 `no_monitor_token`; wrong → 401); `/api/login` → public;
     everything else → admin scope: valid `hub_session` cookie OR
     admin Bearer; fail-closed: no admin token configured → every
     mutation 503 `no_admin_token` (§10.1); `admin_ips` on
     admin-credential requests → 403; mutations with the cookie
     require `X-Hub-UI: 1` AND a matching `Origin`/`Referer` → else
     403 `csrf_rejected`; Bearer-authenticated mutations skip the
     CSRF triple (CLI use); failed auth calls `Throttle.Fail`, except
     an admin request carrying no credential at all (passive rule,
     owner decision 2026-12-31). SSE
     endpoints: `/api/events` authorizes via the cookie (Bearer also
     accepted), `/api/monitor/events` via the monitor token — both
     are the injected hub handlers (`Deps.Hub`) wrapped in that
     middleware.
  3. `login.go`: `POST /api/login` per §10.2 (body
     `{"admin_token": "..."}`, 204 + `Set-Cookie: hub_session=<id>;
     Path=/; HttpOnly; Secure; SameSite=Strict; Max-Age=43200`, 401
     `invalid_credentials` on a wrong token); `POST /api/logout` —
     admin-authenticated like other web endpoints, clears the cookie
     (`hub_session=; Max-Age=0`), 204, NOT audited (§10.3).
  4. `gateways.go`/`aliases.go`/`settings.go`/`routing.go`/
     `policy.go`/`toolpolicy.go`: CRUD per §10.4 — read the current
     config, apply the change, `config.WriteAtomic`, subscribe-free
     immediate effect (the manager reloads itself), write the audit
     row (actor `admin` for Bearer, `web` for cookie; diff before/
     after per §10.3), respond with the updated object (201 for
     creates, 200 for replaces, 204 for deletes). Keys masked
     (`auth.Mask`) in every gateway response. `POST
     /api/gateways/{id}/test` → `probes.Scheduler.TestGateway`.
     `GET/PUT /api/settings` reads/writes ONLY the `health` and
     `limits` blocks.
  5. `status.go`: `GET /api/status` — assemble from `router.Snapshot`,
     `usage.GatewaySpeeds`, `usage.Budgets`, discovery staleness,
     `router.Routes`, `router.Switches` (mapped through
     `api.SwitchJSONFrom` — RFC3339 on the wire, B.6), the latest ring
     point per model (`Deps.History.Points` tail) filling
     `ModelStatus.TokSAgg`, runtime metrics
     (`runtime.Metrics`: goroutines, heap, GC pause average) and
     `proxy` overhead percentiles (`Deps.Proxy.Overhead()`),
     plus the relay summary (`Deps.Relay.Status()`); body: Appendix B
     B.6.
  6. `sessions.go`, `history.go`, `stats.go`, `audit.go`,
     `toolpolicy.go` reads: thin wrappers over the `usage` and
     `router` methods; `GET /api/sessions?window_s=` maps rows through
     `api.SessionJSONFrom` (unix→RFC3339, B.7); `GET /api/audit?limit=`
     returns the newest audit rows (default 100, max 1000; `ts` as
     RFC3339 per §10.3); `GET /api/history?window_s=`
     and `GET /api/monitor/history?window_s=` via `Deps.History`
     (the `usage.Journal`); bodies: Appendix B.
  7. `relaystatus.go` + `qr.go`: `GET /api/relay/status` →
     `Deps.Relay.Status()`; `GET /api/qr/relay` → the §11.5 payload:
     origin derived from `relay.url` (`wss://` → `https://`, same
     host:port, path dropped), `token` = `Deps.Auth.MonitorToken()`,
     `header` = `relay.client_header`; `GET /api/qr/lan` →
     `{"v":1,"server":<server origin>,"token":<monitor token>}` — the
     server base URL is `"https://" + r.Host` of the HTTP request that
     renders the QR page: the web UI is reachable only through the TLS
     listener, so the scheme is fixed at https and the Host is exactly
     the address the admin's browser successfully used (with `listen`
     bound to `0.0.0.0` the QR still carries the correct address —
     §14.4). Both are admin-scoped and are the ONLY endpoints that
     return a credential value in clear (§11.6).
  8. `monitor.go`: the §10.6 contract verbatim — `state` (router
     snapshot + `usage.GatewaySpeeds` + `usage.DayBrief` + the latest
     ring point per model — the `HistorySource.Points` tail — filling
     `ModelStatus.TokSAgg`, and `router.Switches` mapped through
     `api.SwitchJSONFrom`), `history`,
     `events` (SSE via the hub handler under monitor auth),
     `version`/`apk` from `monitor.apk_path` (404 with an
     explanatory body when not configured; the manifest fields per
     §10.6).
  9. `cmd/llm-hub/main.go`: the A.13 wiring — config manager, auth
     checker (`os.Getenv`), sessions, throttle, usage journal,
     upstream manager + discovery, events hub, router, proxy handler,
     probes scheduler, relay client (SetHandler with the final mux),
     web pages (`api.WebPages`), `api.NewServer`, the mux
     (`/api/` → server handler, `/` → pages handler), `Start` calls
     (discovery, probes, sampler with the router as
     `usage.LoadSource`, relay), the config subscription
     (`clients.Apply` with keys read via `config.ReadSecretFile`,
     `discovery.Refresh`), the TLS server on `listen` (min version
     per §14.1, cipher list, certificate reload on file change), the
     optional `plain_listen` server (GET `/healthz` only, 403 with an
     explanatory body otherwise), SIGHUP → `config.Reload`, graceful
     shutdown on SIGTERM/SIGINT.
  10. `docs/API.md`: the monitor-facing subset of Appendix B —
      `GET /api/monitor/state`, `/api/monitor/history`,
      `/api/monitor/events` (event payloads), `/api/monitor/version`,
      `/api/monitor/apk`, the provisioning QR payloads, the error
      bodies the monitor can receive, auth rules. Self-contained: no
      references to hub-internal types (§1.3).
  11. Tests: §15.2 (login/logout cookie lifecycle, CSRF triple,
      SSE cookie auth, audit rows with the right actor, throttle),
      one test per endpoint group asserting the Appendix B bodies
      (including 401/403/404/413/429/503 paths), fail-closed modes,
      the `/v1` no-token local mode (answers without credentials only
      while no credential is configured at all, §6.1), the QR origin
      derivation (Host header), a direct client setting
      `X-Hub-Client-Ip` is throttled keyed on its TCP peer (stripped
      and ignored — spoofing impossible by construction, §10.1),
      plain_listen behavior.
  12. `apidocs_test.go`: a test that extracts the JSON blocks from
      `docs/API.md` and `json.Valid`s each one (the doc can never
      rot).
- **Acceptance.** Tests green with `-race`; `make dev/build` produces
  the binary; a manual smoke run against a config with zero gateways
  answers `/v1/models` and `/api/status`; `docs/API.md` exists with
  passing validation; `gofmt` clean.
- **Gates.** `make dev/test`, `make dev/lint`, `make dev/build`.
- **Depends on.** Batches 1A, 1C, 1D, 2A, 2B, 2C.

### 17.10 Batch 3B — `web/` + `internal/web/` + `internal/events/`

- **Goal.** Implement the SSE hubs and the embedded web UI (login,
  dashboard with live charts, settings, statistics, state) behind the
  batch-3A registration points, replacing the batch-0 stubs.
- **Files.** `web/embed.go`, `web/assets/index.html`,
  `web/assets/login.html`, `web/assets/dashboard.html`,
  `web/assets/settings.html`, `web/assets/stats.html`,
  `web/assets/state.html`, `web/assets/css/style.css`,
  `web/assets/js/app.js`, `web/assets/js/charts.js`,
  `web/assets/js/qr.js`, `web/assets/js/sse.js`,
  `internal/web/handler.go` (REPLACES `internal/web/stub.go` — delete
  the stub), `internal/events/hub.go` (REPLACES
  `internal/events/stub.go` — delete the stub),
  `internal/events/hub_test.go`. This batch does NOT edit any file
  under `cmd/` or `internal/api/` — all wiring went through the
  A.12 registration points in batch 3A.
- **Contracts.** Appendix A A.8 (`events`: types kept from batch 0;
  `NewHub` signature frozen; the hub implements `api.EventsHubs` and
  provides `Publisher`), A.9 (`web`: `New` signature frozen; `UI`
  implements `api.WebPages`); consumes the §10/§12 API; the SSE
  payloads of Appendix B B.17.
- **Steps.**
  1. `internal/events/hub.go`: delete `stub.go`; implement `NewHub(
     maxClients)` — one subscriber list per scope (web, monitor) with
     the combined client cap (`maxClients`, beyond → 503
     `{"error":"sse_clients_max"}`); `WebHandler`/`MonitorHandler`
     return the SSE streams: named events `point`, `status`,
     `toolcall` (Appendix B B.17 payloads), a heartbeat comment line
     every 2 s, `Content-Type: text/event-stream`,
     `Cache-Control: no-cache`; `Publisher()` returns the fan-out
     publisher (non-blocking sends; a slow subscriber is dropped);
     subscriptions closed on context cancel.
  2. `web/embed.go`: `package web` with `//go:embed assets` over
     `web/assets/` (the §4.1 embed rule; a directive cannot reference
     parent directories).
  3. `internal/web/handler.go`: delete `stub.go`; `New()` serves the
     embedded assets through `http.FS` with the correct MIME types,
     the CSP header of §12 on every page
     (`default-src 'self'; img-src 'self' data:; connect-src 'self'`),
     no-cache for HTML; routes: `/` → `index.html` (links), the five
     pages, and a 404 page.
  4. Pages per §12.1: login (POST `/api/login`, on 401 inline error);
     dashboard (gateway blocks, model blocks, per-model charts, live
     SSE with re-seed from `GET /api/history`, reconnect backoff
     1–10 s with jitter, silence > 15 s = break); settings (gateways
     CRUD + test button, aliases + primary picker, health+limits,
     prices, sessions view + pin reset, agent routing, policy,
     toolcall rules, the "Remote access" section of the settings page
     with the QR + rotation instructions, the LAN provisioning QR, a
     logout control calling `POST /api/logout`); statistics (windows,
     totals,
     charts, tables, tools, cost); state (live statuses, routes).
  5. `charts.js`: the §12.2 pipeline — one rAF loop for all charts,
     ~10 Hz throttle, viewport clock with VIEW_DELAY 1.2 s (a "tick"
     is a render frame; the edge advances at most 0.5 s per step),
     causal moving average + per-segment decimation + quadratic
     spline + fill at ~22% alpha, gaps break the line (never draw
     zero), heat ramp, y2 axis, 16:9 blocks via `aspect-ratio`, layer
     cache with data revision, localized empty state.
  6. `qr.js`: a dependency-free QR encoder (byte mode, error
     correction L, versions 1–10, canvas rendering) used for both
     provisioning QRs (§11.5 payloads from `GET /api/qr/lan` and
     `GET /api/qr/relay`). A payload exceeding the v10-L capacity
     (271 data bytes) fails the render with a visible error message —
     never truncation — on both `/api/qr/lan` and `/api/qr/relay`.
  7. `sse.js`: the EventSource wrapper (cookie auth is automatic;
     named-event dispatch; re-seed on reconnect).
  8. Rendering security: every gateway-provided string is inserted as
     a DOM text node — `innerHTML`/`outerHTML` are never used with
     gateway data (§12).
  9. Tests: hub cap (the 65th client gets 503), heartbeat, event
     payload format, publisher drop of a slow subscriber, CSP header,
     MIME types.
- **Acceptance.** Tests green with `-race`; `make dev/build` embeds
  the assets (binary size grows); a manual dashboard check: SSE points
  arrive, charts render and re-seed after a forced SSE reconnect,
  settings pages mutate through the API, both QRs render; `gofmt`
  clean.
- **Gates.** `make dev/test`, `make dev/lint`, `make dev/build`, manual
  dashboard check.
- **Depends on.** The 3A contract set (types + endpoint list), fully
  after 3A for the working server.

### 17.11 Batch 3C — relay integration: tunnel client, reference relay, protocol spec, e2e gate

- **Goal.** Implement the hub-side tunnel client to the shared
  external relay, the in-process reference relay (`relaytest`) and the
  hermetic end-to-end gate.
- **Files.** `internal/relay/client.go`,
  `internal/relay/whitelist.go`, `internal/relay/protocol.go`,
  `internal/relay/client_test.go`,
  `internal/relay/e2e_test.go`, `internal/relay/relaytest/relay.go`,
  `internal/relay/relaytest/backend.go`,
  `internal/relay/relaytest/relay_test.go`. (`internal/relay/stub.go`
  is DELETED; `internal/relay/types.go` from batch 0 stays.)
- **Contracts.** Appendix A A.10 (frames + `Status`, the frozen
  `New`/`SetHandler`/`Start`/`Stop`/`Status`/`ClientIP` signatures)
  and A.11 (`relaytest`: `Backend`, `Options`, `New`, `Start`,
  `ClientURL`, `HTTPOrigin`, `Stop`, `DropTunnel`, `RequestsSeen`);
  the protocol of §11.3–§11.4.
- **Steps.**
  1. `whitelist.go`: the FIXED whitelist — method GET or HEAD, path
     prefix `/api/monitor/`; everything else → 403 with
     `{"error":"tunnel_forbidden", "message":"..."}`; not
     configurable, no config reads.
  2. `client.go`: delete `stub.go`; implement the frozen signatures —
     WSS dial to `relay.url` with the CA from `ca_file` (no
     system-trust fallback; loopback URLs may use plain `ws://`),
     first frame `{"type":"hello","tunnel_token":"..."}` (tunnel
     token read from `tunnel_token_file` at every connect attempt),
     await `{"type":"welcome"}` or close 4401; heartbeat ping every
     `heartbeat_s`, 2 missed pongs → reconnect; exponential backoff
     1 s doubling to 60 s (reset after `welcome`); on an `http`
     frame: whitelist check BEFORE dispatch, then build an incoming
     `*http.Request` (method, path, headers minus `X-Hub-Client-Ip`
     (removed from the frame's header set and moved into the request
     context per §11.2/A.10; the relay already stripped the
     client-supplied header), body from `body_b64`) and
     serve it with the injected handler in-process; stream the
     response back: `http_resp`, then `body` frames (flush per chunk
     — SSE works through the tunnel), then `end`; frames for unknown
     or finished ids are dropped; `Status()` reports the §11.6 fields
     (url masked: scheme + the host's first label + `…` + its last
     label + path — the middle labels are elided — e.g.
     `wss://relay…invalid/tunnel`, matching B.14 exactly).
  3. `protocol.go`: frame encode/decode helpers over the A.10 types
     (single `json.Marshal`/`Unmarshal` per frame; frames are small —
     this is not the proxy hot path).
  4. `relaytest/`: the in-process reference relay per §11.8 — an
     HTTP+WS listener; N backends each with (namespace prefix, tunnel
     token, handler); client-leg middleware: client header check
     constant-time (401 `relay_unauthorized`), header stripped
     before the tunnel, `X-Hub-Client-Ip` set to the true peer IP in
     the frame's header set (a client-supplied value is overwritten,
     §11.4), `Authorization`
     forwarded; mutations under a namespace → 405 with
     `{"error":"method_not_allowed", "message":"..."}` (B.20); foreign
     path →
     routed to the owning backend (or 404 when none); tunnel down →
     503 `{"error":"tunnel_down"}`; body over 64 KiB → 413
     `{"error":"relay_body_too_large"}`; SSE streams as `body`
     frames; controls: `DropTunnel` (closes the tunnel leg),
     `RequestsSeen(namespace)` returning the recorded requests for
     isolation and header asserts.
  5. `e2e_test.go` (`TestRelayE2E*`, run by `make dev/test-relay`):
     two backends registered (this project's fake hub under
     `/api/monitor/` and a foreign one under `/api/other/`), the REAL
     `relay.Client` against `relaytest` — assert: (1) routing
     isolation both directions (a request for backend A's namespace
     never reaches backend B, and vice versa); (2) 401 without or
     with a wrong client token; (3) 4401 on a bad tunnel token;
     (4) 503 with the JSON error body after `DropTunnel`; (5) the
     whitelist rejects mutations and foreign paths (the hub answers
     403 even when `relaytest` forwards a foreign path deliberately —
     defense in depth); (6) the client header is stripped and never
     reaches the hub, the frame's `X-Hub-Client-Ip` is the true peer IP
     (a client-supplied value is overwritten) and reaches the hub ONLY
     via the tunnel context — the dispatched request carries no such
     HTTP header (asserted by the fake hub) — the monitor
     `Authorization` is forwarded; (7) reconnect after a relay
     restart (backoff, then a working tunnel); (8) SSE streams
     through the tunnel (`body` frames reach the client); (9) the
     hub startup rejects `ws://` for non-loopback URLs (config
     validation, exercised through the client constructor). These
     nine cases cover the ten assertions of §15.8 with two folds:
     §15.8's assertion 1 ("two backends registered") is the
     precondition of case (1), and its assertion 9 (defense in
     depth) is the second half of case (5); every other assertion
     maps case-for-case.
  6. `client_test.go` + `relaytest/relay_test.go`: unit tests for the
     frame codec, the whitelist table, backoff sequence, heartbeat
     timeouts.
- **Acceptance.** `make dev/test-relay` green (all nine e2e cases);
  tests green with `-race`; `gofmt` clean.
- **Gates.** `make dev/test`, `make dev/test-relay`, `make dev/lint`,
  `make dev/build`.
- **Depends on.** Batch 3A.

### 17.12 Batch 4A — Android core (`net/` + `tools/`) and Gradle scaffolding

- **Goal.** Create the Gradle project and the Android core: network
  client, TLS/CA trust, snapshot parser, SSE client, token store,
  backoff, connection profiles, QR payload parsing, QR decoding and
  self-update — all JVM-testable.
- **Files.** `android/settings.gradle`, `android/build.gradle`,
  `android/gradle/wrapper/*` (jar, properties),
  `android/gradlew`, `android/app/build.gradle`,
  `android/app/src/main/AndroidManifest.xml` (permissions +
  application element; NO components yet — 4B adds activities, 4C the
  receiver/service), `android/app/src/main/res/values/strings.xml`
  (app name only), `android/app/src/main/java/io/llmhub/monitor/net/
  ApiClient.java`, `SseClient.java`, `SnapshotParser.java`,
  `TokenStore.java`, `Backoff.java`, `Profiles.java`,
  `QrPayload.java`, `SelfUpdate.java`,
  `android/app/src/main/java/io/llmhub/monitor/tools/QrDecoder.java`,
  `Format.java`, `android/app/src/test/java/io/llmhub/monitor/` (JVM
  tests of net and tools).
- **Contracts.** `docs/API.md` (written in batch 3A) is the ONLY
  server contract; the QR payload schema of §11.5; §13.1–§13.2 and
  §13.10.
- **Steps.**
  1. Gradle scaffolding: wrapper 8.7, AGP 8.4.2, Java 17 toolchain,
     `applicationId io.llmhub.monitor`, `minSdk 19`,
     `compileSdk`/`targetSdk 34`, no external runtime dependencies
     (Android SDK + `org.json` only).
  2. Manifest: permissions `INTERNET`, `ACCESS_NETWORK_STATE`,
     `CAMERA`, `RECEIVE_BOOT_COMPLETED`, `REQUEST_INSTALL_PACKAGES`
     (§13.2); the `application` element; no components.
  3. `ApiClient`: base-URL profiles, TLS 1.2+ socket factory pinned
     to the hub's CA for the DIRECT profile (§13.5), system trust for
     the relay profile; monitor-token `Authorization` on every
     request; the client header from the QR on relay-origin requests
     only (§11.7); JSON parsing with `org.json`.
  4. `SnapshotParser`: `state`, `history` points and the SSE event
     payloads of `docs/API.md`.
  5. `SseClient`: text/event-stream parsing, reconnect with the
     backoff of `Backoff` (exponential + jitter), re-seed callback.
  6. `TokenStore`: AES key wrapped by an AndroidKeyStore RSA key
     (API 19 compatible; API ≥ 23 generates the AES key directly in
     AndroidKeyStore); the wrapped blob and ciphertext in private
     storage (§13.5).
  7. `Profiles`: direct/relay/auto with the fallback rules of §11.7
     (two consecutive 5xx or a transport error switches; a 60 s
     direct probe switches back).
  8. `QrPayload`: parse `{"v":1,...}` — the LAN and relay schemas of
     §11.5 (unknown `v` → a clear error) — and validate the
     manual-entry tuple (origin/server, token, header name) of the
     §13.3 "Add profile manually" form against the same envelope
     shape (the form UI itself is batch 4B settings);
     `tools/QrDecoder`: the dependency-free QR decoder per §13.10 —
     the ten phases, the `decode(byte[] luma, int width, int height)`
     input contract, the Android-only `decodeBitmap` helper, and the
     fixture suite (module-bit-matrix unit tests + golden base64 PNG
     literals); `tools/Format`: value formatting helpers.
  9. `SelfUpdate`: manifest fetch, sha256 verify, signature
     certificate equality check, download over pinned TLS (§13.8).
  10. JVM tests: parser against `docs/API.md` examples, QR payload
      parse/reject (including the manual-entry tuple), profiles
      fallback state machine, backoff sequence, and the QR decoder
      per §13.10 — module-bit-matrix unit tests through
      `decodeModules` (phases 6–9; at least one fixture with EC M;
      all 8 mask patterns covered across the fixtures) plus the
      golden base64 PNG fixtures (v1, v3, v10, EC L; decoded via
      `javax.imageio.ImageIO` with the `decodeBitmap` luminance
      formula; the literals are committed, nothing is generated in
      CI).
- **Acceptance.** `make dev/android-test` green; `make dev/android-lint`
  clean (no `NewApi`); no external dependencies in
  `android/app/build.gradle`; `gofmt` n/a.
- **Gates.** `make dev/android-test`, `make dev/android-lint`.
- **Depends on.** The 3A contract set: types + endpoint list +
  `docs/API.md`.

### 17.13 Batch 4B — Android UI (`ui/` + resources)

- **Goal.** Implement the monitor UI: the chart engine, dashboard,
  statistics, switch history, model list, settings and provisioning
  screens, both themes and both languages.
- **Files.** `android/app/src/main/java/io/llmhub/monitor/ui/
  MainActivity.java`, `DashboardActivity.java`,
  `StatisticsActivity.java`, `SwitchHistoryActivity.java`,
  `ModelListActivity.java`, `SettingsActivity.java`,
  `ScanQrActivity.java`, `ChartEngine.java`, `ChartView.java`,
  `Themes.java`, `Strings.java`, `android/app/src/main/res/**`
  (layouts, values, values-ru, drawables), manifest activity entries
  (appended by this batch). Only files under `ui/`, `res/` and the
  manifest component block are touched.
- **Contracts.** `docs/API.md`; the `net`/`tools` classes of 4A;
  §13.3–§13.4.
- **Steps.**
  1. Manifest: register the activities (launcher = MainActivity);
     append the entries, do not touch 4A's blocks.
  2. `ChartEngine`/`ChartView` per §13.4 — ring arrays (`double[]`
     per series, head/count, allocated once), one preallocated
     `Path` per series, offscreen static layers, redraw ≤ ~10 Hz and
     only while visible, viewport `now − delay`, null/time breaks,
     the §12.2 smoothing pipeline (causal moving average +
     decimation + quadratic spline + alpha fill), heat ramp,
     precomputed geometry in `onSizeChanged`
     (`u = min(w/1024, h/600)`), 16:9 blocks, zero allocations in
     `onDraw`, hardware acceleration only.
  3. Screens per §13.3 — dashboard (gateway blocks with badges,
     model load + aggregate speed charts, recent switches),
     statistics (windows, totals, tables by model/gateway/class,
     tools, errors, cost), switch history, model list, settings
     (server address, relay profile fields, profile mode, token, the
     "Add profile manually" form of §13.3 — fields origin/server,
     token, header name, validated through `QrPayload` and stored via
     `Profiles`/`TokenStore` — theme, language, poll period,
     brightness, orientation; entry
     hidden by gestures), `ScanQrActivity` (Camera2 + `ImageReader`
     with `YUV_420_888`, converting the Y plane to the luminance
     array and calling `QrDecoder.decode` per frame — a failed
     decode just tries the next frame, §13.10 — then `QrPayload` →
     profile stored via `Profiles`/`TokenStore`).
  4. Resources: two themes (dark default, light), two languages
     (English default, Russian — the localization dictionaries are
     the only Russian strings in the repository, russian-hygiene
     rules apply), every value bound to a view escaped at bind time.
  5. JVM tests where possible (chart math: smoothing, decimation,
     viewport arithmetic, ring behavior).
- **Acceptance.** `make dev/apk` builds; `make dev/android-lint` clean;
  manual acceptance scenario: dashboard renders live data via SSE
  with fallback polling, settings persist, QR provisioning of both
  profiles works end-to-end on a device or emulator.
- **Gates.** `make dev/android-test`, `make dev/android-lint`,
  `make dev/apk`, manual acceptance scenario.
- **Depends on.** Batch 4A.

### 17.14 Batch 4C — Android shell (`shell/`)

- **Goal.** Implement the system integration: autostart, fullscreen
  and screen policy, brightness, Wi-Fi intent, sleep/wake, kiosk
  mode and the self-update install helper.
- **Files.** `android/app/src/main/java/io/llmhub/monitor/shell/
  BootReceiver.java`, `ScreenPolicy.java`, `FullscreenHelper.java`,
  `UpdateInstallHelper.java`, `KioskMode.java`,
  `android/app/src/main/res/values*/strings.xml` (appended shell
  strings), manifest receiver/service entries,
  `android/scripts/deploy-adb.sh`. Only files under `shell/`, the
  shell resource strings, the manifest component block and the
  deploy script are touched.
- **Contracts.** §13.7, §13.9; the `net`/`ui` classes of 4A/4B.
- **Steps.**
  1. Manifest: `BootReceiver` (BOOT_COMPLETED), the update helper
     service; append entries only.
  2. `BootReceiver` starts the dashboard activity on boot when
     autostart is enabled in settings.
  3. `ScreenPolicy`: server online → screen on; offline → dim/sleep
     per settings; `FLAG_KEEP_SCREEN_ON`; manual brightness.
  4. `FullscreenHelper`: immersive fullscreen, safe insets, forced
     orientation.
  5. `UpdateInstallHelper`: install intents for the verified APK
     (§13.8), the standard confirmation dialog; no root.
  6. `KioskMode` (off by default): home-launcher replacement; clearly
     reversible from settings.
  7. `deploy-adb.sh`: adb-over-Wi-Fi deployment from the host
     (§13.9).
  8. JVM tests where possible (policy state machine).
- **Acceptance.** `make dev/apk` builds; `make dev/android-lint` clean;
  manual acceptance scenario: boot autostart, screen policy reacts to
  connectivity loss, self-update flow installs a signed APK.
- **Gates.** `make dev/apk`, `make dev/android-lint`, manual
  acceptance scenario.
- **Depends on.** Batch 4B (shared manifest and resource files are
  appended in strict batch order 4A → 4B → 4C).

### 17.15 Batch 5A — deploy

- **Goal.** Ship the deployment kit: the systemd unit, the CA
  scripts, the config example, the deploy README (with token
  rotation) and the agent map.
- **Files.** `deploy/llm-hub.service`, `deploy/config.example.json`,
  `deploy/make-ca.sh`, `deploy/issue-server-cert.sh`,
  `deploy/fetch-ca.sh`, `deploy/README.md`, `docs/agents.md`.
- **Contracts.** §14 in full (the unit text of §14.2 is copied
  verbatim); §11.5 (the shared credential rotation); §5.3 (the
  config example mirrors it).
- **Steps.**
  1. `llm-hub.service`: the §14.2 text exactly. There is NO relay
     unit: the shared relay is external infrastructure operated by
     the owner outside this repository (§11.1); note this in the
     README.
  2. CA scripts: `make-ca.sh` (private CA), `issue-server-cert.sh`
     (the hub server certificate; SAN guidance), `fetch-ca.sh` (hand
     the CA to devices); all output files 0600, outside the
     repository.
  3. `config.example.json`: the §5.3 example verbatim.
  4. `deploy/README.md` per §14.4: installation, DATA_DIR (0700),
     keys and TLS files (0600), token rotation for EVERY credential
     — admin token, monitor token (the shared relay credential:
     replace it in the hub file AND the relay configuration, one
     rotation point, §11.5), gateway keys, class tokens, the tunnel
     token — each with the file location, the replace procedure,
     what to restart (hub only; the relay is external) and how to
     verify; recovery after a lost token (re-provision via QR for
     the monitor, file replacement for the rest); verification
     commands (safe GETs only); client connection; firewall and
     listen-address recommendations.
  5. `docs/agents.md`: the recommended agent map (§7.4) — class →
     tier defaults and the agent CLI wiring notes.
- **Acceptance.** `make dev/build` and `make dev/lint` green with the
  files in place; the README covers every credential listed in
  §19.1.
- **Gates.** `make dev/build`, `make dev/lint`.
- **Depends on.** Batches 3A, 3B.

### 17.16 Batch 5B — verification (read-only)

- **Goal.** Run every gate on the final tree and the functional
  verification; produce the verification report (outside the
  repository).
- **Files.** None — this batch is read-only; the report goes to the
  owner's private infrastructure (§16.5).
- **Contracts.** All of them; §15 defines the checks.
- **Steps.**
  1. Static gates: `make dev/test`, `dev/lint`, `dev/vuln`,
     `dev/android-test`, `dev/android-lint`.
  2. Builds: `make dev/build`, `make dev/apk`.
  3. Integration run on fake gateways (`httptest` suite + a live
     instance with the §5.3-style config against fakes): §15.3.
  4. The relay e2e run: `make dev/test-relay` (§15.8).
  5. Overhead measurement: the §15.6 benchmarks; record p50/p99 and
     allocations per chunk against §6.5.
  6. Manual scenarios: web dashboard, settings mutations, QR
     provisioning, Android on a device/emulator.
  7. Report: gate results, measurements, deviations, `git diff
     --stat`, open findings.
- **Acceptance.** All gates green; the §18 DoD checklist is walked
  item by item and every item passes or is explicitly waived by the
  owner.
- **Gates.** All of them.
- **Depends on.** All batches.

### 17.17 Batch 5C — release

- **Goal.** Commit the agreed file set per batch with the agreed
  messages; prepare (but do not perform) the push.
- **Files.** None (commits only; content is frozen by 5B).
- **Contracts.** The git-policy skill: trailers `Assisted-by:` and
  `Signed-off-by:`; the human pushes.
- **Steps.**
  1. One commit per batch in batch order, exactly the files of the
     §17.x specs (plus `go.sum` where generated).
  2. Messages: subject from the batch goal, body listing the key
     changes, trailers per the git-policy skill.
  3. No pushes; hand the branch to the owner.
- **Acceptance.** `git log` shows the per-batch commits with
  trailers; `git status` clean.
- **Gates.** None (content already verified by 5B).
- **Depends on.** Batch 5B.

## 18. Definition of Done

1. `make dev/build`, `make dev/test`, `dev/lint` and
   `dev/vuln` are green in the container.
2. The server starts with an empty gateway list, answers `/v1/models` and
   `/api/status` without 5xx, and survives an unreachable gateway. With
   gateways configured, `/v1/models` lists the union of discovered gateway
   models plus aliases, filtered by the routability rules (§6.1); an
   OpenAI-compatible client (the agent CLI) sees the list and generates via an
   alias with balancing. Model discovery marks stale lists on failure and
   refreshes on config reload.
3. On fake gateways: a request via an alias goes to a live gateway; on
   429/5xx before the first token it switches along the chain and never
   duplicates after the first token; the return to the primary after
   recovery works. Balancing: strategies select per configuration; a session
   stays on its gateway and migrates only when it turns unhealthy;
   saturation of all gateways yields 429 with `Retry-After: 1`; a
   budget-exhausted reject yields the `budget_exhausted` body without
   `Retry-After`.
4. The local rig (`kind=rig`) accounts for the engine state and the loaded
   model; it never starts models (the `allow_model_start` flag stays
   unimplemented, as documented).
5. The statistics journal is written; windows, prices, speeds and reset
   work; probes do not distort user totals and respect the daily cap.
6. The web dashboard works from embedded statics without external resources:
   SSE updates, smooth viewport (VIEW_DELAY 1.2 s), breaks on gaps, layer
   cache; model blocks show load and aggregate speed; chart blocks are
   16:9; the settings and statistics pages work; no key is ever disclosed.
7. TLS: everything inbound is HTTPS (TLS 1.2+) with a certificate from the
   own CA; the only plaintext listener is the debug `plain_listen`, which
   answers `GET /healthz` and returns 403 on every other path; the
   certificate is reissued and picked up without a restart; the Android
   app trusts only this CA for the direct profile (the relay profile uses
   system trust, §13.5).
8. The Android app builds in the container (lint `NewApi` clean), JVM tests
   are green; the full feature set works — dashboard with smooth 16:9
   charts (zero allocations per frame, offscreen layers, model load and
   aggregate speed), statistics, history, settings, both themes and both
   languages, monitor-token auth with QR provisioning, connection profiles
   (direct and relay with fallback), self-update with sha256 and
   signature-certificate checks, autostart, fullscreen, screen policy; on a
   device or emulator it shows gateways, models, speeds and statistics.
9. Documentation: README, `docs/API.md` (monitor contract), the deploy
   instructions (including TLS: CA, certificate, device trust, token
   rotation).
10. Commits follow the git-policy skill (body → `Assisted-by:` →
    `Signed-off-by:`); nothing is pushed.
11. Process: iterations ran as an agent cycle — the orchestrator wrote no
    code, every batch had one writer, the verifier ran the gates on the
    final tree, the releaser committed; the findings registry and iteration
    reports stayed outside the repository.
12. Agent routing is configurable: tier aliases appear in `/v1/models`; all
    resolvers (headers, class tokens, `user`, registry) work in the
    configured order; an explicit model wins; an unknown class never fails a
    request; the agent class is visible in the journal, statistics and
    sessions.
13. Paid and external: budgets hold (exhaustion → fallback or an honest
    reject with the `budget_exhausted` marker); external traffic is marked
    and visible in statistics with its cost; `external_enabled: false`
    instantly forbids routing to the outside and hides external models;
    `allow_classes` cuts off foreign agent classes; requests without a
    resolved class are never cut off by `allow_classes`.
14. Toolcall policy: `observe` writes calls and blocks to statistics and the
    dashboard; `enforce` applies rules (first match, scope matching);
    `filter_request` removes forbidden descriptions from the request;
    `abort`/`finish`/`strip` behave per configuration; limits and
    `repeat_streak` catch loops; `unknown_tool` is handled per
    configuration; the `deny *` kill-switch stops all tool calls.
15. Performance: against fake gateways the hub overhead is p50 ≤ 1 ms /
    p99 ≤ 5 ms per request, SSE chunk transit ≤ 100 µs, zero allocations per
    chunk per `-benchmem`, RSS within budget at ~100 parallel streams; the
    journal is written asynchronously and never blocks responses (no drops
    under normal load).
16. Web auth and CSRF: the login page issues the session cookie; mutations
    require the cookie, the `X-Hub-UI: 1` header and a matching
    Origin/Referer; a request missing any of the three is rejected; SSE
    authorizes via the cookie; pprof accepts the admin token only; the auth
    throttle returns 429 with `Retry-After` after 10 failed attempts per IP
    per minute on the login and admin scopes (the public reads are never
    blocked — owner decision 2026-12-31).
17. Audit trail: every mutation writes an `audit_log` row with `ts`,
    `actor`, `ip`, `method`, `path` and `diff`; the actor never contains a
    token value; the rows are covered by tests.
18. DoS limits: the body-size limit answers 413; the header/idle timeouts,
    stream duration and stream size limits cancel runaway streams; the SSE
    client cap answers 503; the numbers come from the `limits` block and are
    covered by tests.
19. Relay: the tunnel connects and reconnects (backoff 1→60 s), monitor
    requests work through the relaytest reference relay, the FIXED
    hub-side whitelist admits only `GET`/`HEAD` under `/api/monitor/`
    (403 otherwise — defense in depth), routing isolation between
    backends is verified in both directions, 4401/401/503/413 behaviors
    are exact, the client header never reaches the hub while the
    monitor `Authorization` is forwarded end-to-end, SSE streams through
    the tunnel, `ws://` is rejected for non-loopback URLs;
    `make dev/test-relay` is green. The deployed relay itself is an
    external shared service outside this repository and is not delivered
    by this project (§11); its client-leg behavior is bound by the §11.4
    contract and exercised through `relaytest`.
20. Threat model: every countermeasure of §19 is implemented and covered by
    at least one test; the assets × actors table has no unimplemented rows.

## 19. Threat model and security

### 19.1 Assets and actors

Assets: gateway keys, the admin token, the monitor token (also the relay's
shared client-leg credential, §11.5), class (proxy) tokens, the relay
tunnel token, session hashes, journal metadata, TLS keys and the CA, the
monitor APK.

Actors: the owner; a LAN client (legitimate caller); a LAN attacker; a
compromised gateway; malicious model output / tool_call; data egress (prompts
leaving the perimeter); relay host compromise.

### 19.2 Assets × actors × countermeasures

| # | Asset | Actor | Threat | Countermeasures (section) |
|---|---|---|---|---|
| 1 | Gateway keys | LAN attacker | Token theft in transit | TLS-only transport, TLS 1.2+, fixed cipher list (§14.1); tokens never in URLs or plaintext (§5.5) |
| 2 | Gateway keys | LAN attacker with file access | Reading key files | 0600 key files, 0700 `DATA_DIR`, systemd hardening (§5.5, §14.2) |
| 3 | Gateway keys | Hub leak | Keys in logs, API or journal | Masked responses, never logged, never journaled (§5.5, §10.1) |
| 4 | Admin token | LAN attacker | Brute force / token guessing | Auth throttle 429 (§10.1); constant-time comparison (§10.1); optional `admin_ips` allowlist (§5.2) |
| 5 | Admin token | Web attacker | CSRF / session theft | Session cookie HttpOnly+Secure+SameSite=Strict, `X-Hub-UI: 1` header, Origin/Referer check (§10.2); CSP on all pages (§12) |
| 6 | Admin token | Absent configuration | Unauthorized mutations | Fail-closed 503 for all mutations (§10.1) |
| 7 | Monitor token | LAN attacker | Theft, brute force, scope creep | TLS, auth throttle, read-only scope of `/api/monitor/*` (§10.1, §10.6) |
| 8 | Monitor token (the shared client-leg credential) | Relay client leg | Forgery via the relay | Client-header constant-time check at the relay before dispatch; the header is stripped before the tunnel; the hub-side fixed whitelist is enforced before dispatch (defense in depth); one rotation point (§11.4, §11.5) |
| 9 | Class tokens | LAN attacker | Theft, privilege creep | Same handling as proxy secrets: 0600 files, masked in API, revocable via `/api/routing/tokens` (§7.4, §10.4) |
| 10 | Relay tunnel token | Compromise of hub or relay host | Tunnel forgery | 0600 file at the hub; constant-time check with close 4401; the tunnel token is the ONLY credential sent on the tunnel; rotation procedure (§11.2, §14.4) |
| 11 | Session hashes | Local access | Dialog content reconstruction | Only SHA-256 hashes stored; masked prefixes in the API; content never logged (§7.1, §10.4) |
| 12 | Journal metadata | Local access | Privacy leak (who called what) | `usage.db` 0600 inside 0700 dir; no message content; systemd hardening (§9.1, §14.1, §14.2) |
| 13 | TLS keys / CA | Theft | MITM of all legs | 0600 files outside the repository; rotation and renewal procedures (§14.3, §14.4); the relay CA pinned at the hub (§11.2) |
| 14 | APK | Tampering in transit or storage | Malicious monitor update | sha256 manifest check AND signing-certificate equality with the installed app; TLS transport; no upload endpoint (§13.8) |
| 15 | UI integrity | Compromised gateway (malicious strings) | XSS via model/gateway names | Web renders every gateway string as a text node, never `innerHTML`; Android escapes at bind time; CSP (§12, §13.4) |
| 16 | Hub parser | Compromised gateway (malicious SSE) | Parser abuse / crash | Incremental scanner with strict tests; no full unmarshal on the hot path; body and stream limits (§6.5, §15.6) |
| 17 | Tool surface | Malicious model output / tool_call | Dangerous tool invocation | Toolcall policy: `filter_request`, `deny`, `abort`, limits, kill-switch (§6.4); `unknown_tool` handling |
| 18 | Prompt confidentiality | Data egress | Prompts leaving the perimeter | External flags, `allow_classes`, `external_enabled` kill-switch, budgets, honest risk statement (§7.5, §20) |
| 19 | Monitor metadata | Relay host compromise | Metadata exposure, bridge abuse | Read-only path whitelist on both ends; no admin/proxy paths through the tunnel; token rotation; no end-to-end crypto in v1 — documented risk (§11.9, §20). Rate limiting at the deployed relay is an owner-side operational measure of the external relay, NOT a plan countermeasure — nothing here implements or tests it (§11.9) |
| 20 | Availability | LAN attacker (DoS) | Resource exhaustion | Body, header, idle, stream-duration, stream-size limits; SSE client cap; global concurrency semaphore; auth throttle (§5.2, §6.1) |
| 21 | Accountability | Any actor | Unlogged/unauthorized changes | `audit_log` row for every mutation with actor, ip and diff (§9.1, §10.3) |
| 22 | Config integrity | Owner mistakes | Broken or dangerous config | Validation at load (schemes, chain references, relay completeness); broken config never applied; `misconfigured` gateway status (§5.4, §8.3) |
| 23 | Plaintext surface | Misuse of `plain_listen` | Credential leakage over HTTP | `plain_listen` serves only `GET /healthz`, 403 elsewhere; tested (§5.2, §15.3) |
| 24 | SSRF | Malicious config | `base_url` pointing anywhere | Config is admin-trusted input; schemes limited to http/https (§5.4) |
| 25 | Cross-backend isolation | Misrouted or malicious relay request | A foreign namespace reaching this hub's tunnel, or this namespace routed elsewhere | Path routing inside the relay's API layer (each backend owns its namespace) PLUS the FIXED hub-side whitelist (GET/HEAD under `/api/monitor/` only, 403 otherwise) — defense in depth; verified by the relaytest routing-isolation cases (§11.8, §15.8) |
| 26 | Proxy surface (`/v1/*`) | Misconfiguration (no credential configured) | Unauthenticated proxy use | The no-auth local mode of §6.1 exists ONLY while no credential is configured at all (no admin token file/env AND no proxy tokens); any configured credential turns `/v1/*` authenticated; documented as a local debug mode and covered by tests (§15.1, §17.9 step 11) |

### 19.3 Traceability

Every security mechanism in this plan maps to at least one row: TLS-only
transport and cipher list (1, 7, 13); masking and no-logging (3, 9, 11);
fail-closed (6); cookie/CSRF/CSP (5, 15); auth throttle (4, 7, 20);
`admin_ips` (4); DoS limits (20); audit trail (21); constant-time comparison
(4, 8, 9, 10); APK integrity (14); XSS rules (15); toolcall policy (17);
external controls (18); relay whitelist, cross-backend isolation and
rotation (8, 10, 19, 25); scanner
hardening and stream limits (16, 20); config validation and SSRF scheme
limit (22, 24); `plain_listen` restriction (23); the no-token `/v1`
local-mode gating (26).

## 20. Risks and limitations

- Visibility: the hub sees only its own requests and probes; foreign load and
  queues inside external gateways are invisible to it.
- Failover does not guarantee model equivalence across gateways: the user
  configures alias chains deliberately.
- Streaming and tokens: when a gateway sends no `usage` in SSE, tokens are
  estimated from chunks — the speed is approximate and is marked as an
  estimate in the API/UI.
- Probes consume gateway quotas — enabled by default with a small cap,
  disable via configuration. Probe cost is one request per interval per model
  (§8.2).
- Balancing sees only the hub's own traffic: the real load of external
  gateways is unknown; `least_inflight`/`fastest` reflect only hub requests
  and probes; `max_inflight` is about the hub, not the gateway.
- External models: prompts leave the perimeter. The defenses are deliberate
  alias chains, `allow_classes`, marks in the journal/statistics and the
  `external_enabled` kill-switch; the prompt content is controlled by the
  data owner — the hub never reads it (only the hash).
- Paid models: budgets are computed from `usage`/estimates — without upstream
  `usage` in a stream, spend is estimated and may differ from the gateway's
  billed values.
- Toolcall: the hub cannot stop a client from executing an already delivered
  tool_call — that is why `filter_request` (the request is cleaned before
  sending) and `abort` (the stream is cut before the assembly completes) are
  the primary defenses; `strip` leaves the client with an incomplete argument
  assembly and is therefore optional.
- Toolcall telemetry sees names and frequencies, not argument semantics:
  arguments are never logged (only the fact of a call) — deep tool behavior
  analysis is outside the hub's scope.
- The hot path with a hand-written JSON scanner is more complex than a full
  unmarshal — the risk of missed fields is compensated by scanner table tests
  and integration runs; a doubtful field is fully parsed off the hot path.
- The latency budget is about the hub; full TTFB and tok/s depend on gateways
  and the network — the hub merely adds nothing of its own.
- Relay: a compromised relay host sees monitor-API metadata and holds the
  bridge; there is no end-to-end crypto between the monitor and the hub in
  v1 (the relay terminates TLS on both legs). Mitigations and the residual
  risk are stated in §11.9; if this becomes unacceptable, end-to-end
  encryption of the tunnel payload is the v2 path.
- Shared relay integration: the deployed relay is operated and extended by
  its owner outside this repository; its final protocol must conform to the
  §11.3–§11.4 contract — the frame field names are normative. Differences
  beyond configuration (e.g. renamed frame fields) would be an integration
  task outside this repository; the `relaytest` reference relay is the
  executable spec this project verifies against (§11.8, §15.8).
- Android build in the container needs the Android SDK; if the image grows
  too heavy, a separate `android-build` container with the same
  "container only" rule is the fallback (§4.3).
- Extractability (§1.3) is a constraint, not a promise: nothing in this plan
  schedules an extraction; the contracts merely stay clean so it remains
  possible.

## Appendix A. Package contracts

Normative. Batch 0 creates every `types.go`, stub and entry-point file of
this appendix verbatim; later batches implement the listed functions
without editing the contract files.

### A.0 Conventions

- Module path: `llm-hub` (`go.mod`: `module llm-hub`). Imports are
  `llm-hub/internal/<pkg>`, `llm-hub/web`.
- A `types.go` file contains ONLY type declarations, constants, interfaces
  and pure helper functions — no state, no constructors with side effects.
  Implementation structs (with unexported fields) are declared by the
  implementing batch in its own files, with exactly the signatures listed
  here.
- The stub files (`internal/events/stub.go`, `internal/web/stub.go`,
  `internal/relay/stub.go`) exist so that the composition root compiles
  before batches 3B/3C land. Their signatures are FROZEN: the implementing
  batch deletes the stub and provides the real implementation with the
  same signature, so `cmd/llm-hub/main.go` never changes.
- JSON tags are wire-normative: they must match Appendix B exactly.
- A change to any file of this appendix is a contract change: it needs an
  orchestrator decision (§16.3), never a silent edit inside a batch.
- Error values follow `errors.New`/`fmt.Errorf`; exported sentinel errors
  are listed where they exist.

### A.1 `internal/config` (implemented by batch 1A)

`types.go` (batch 0, verbatim):

```go
// Package config holds the configuration model, validation, atomic
// writes, hot reload and the secret-file helper (plan §5).
package config

// Source provides the current configuration snapshot. Implemented by
// Manager (batch 1A); consumed by router, proxy, probes, usage, relay
// and api.
type Source interface {
	Snapshot() *Config
}

// Config is the root configuration object (§5.2). Fields absent from the
// file keep the defaults of Defaults().
type Config struct {
	Listen                string           `json:"listen"`
	AdminTokenFile        *string          `json:"admin_token_file"`
	MonitorTokenFile      *string          `json:"monitor_token_file"`
	SessionsMax           int              `json:"sessions_max"`
	SessionTTLS           int              `json:"session_ttl_s"`
	MaxConcurrentRequests int              `json:"max_concurrent_requests"`
	AdminIPs              []string         `json:"admin_ips"`
	TLS                   TLS              `json:"tls"`
	Gateways              []Gateway        `json:"gateways"`
	Aliases               []Alias          `json:"aliases"`
	AgentRouting          AgentRouting     `json:"agent_routing"`
	ProxyTokens           []ProxyToken     `json:"proxy_tokens"`
	Policy                Policy           `json:"policy"`
	ToolPolicy            *ToolPolicy      `json:"tool_policy,omitempty"`
	Health                Health           `json:"health"`
	Prices                map[string]Price `json:"prices"`
	Monitor               Monitor          `json:"monitor"`
	Limits                Limits           `json:"limits"`
	Relay                 Relay            `json:"relay"`
}

// TLS is the `tls` block (§5.2).
type TLS struct {
	Enabled     bool    `json:"enabled"`
	CertFile    string  `json:"cert_file"`
	KeyFile     string  `json:"key_file"`
	MinVersion  string  `json:"min_version"`
	PlainListen *string `json:"plain_listen"`
}

// Gateway is one `gateways[]` entry (§5.2).
type Gateway struct {
	ID              string   `json:"id"`
	Name            string   `json:"name"`
	Kind            string   `json:"kind"`
	BaseURL         string   `json:"base_url"`
	APIKeyFile      *string  `json:"api_key_file"`
	Paid            bool     `json:"paid"`
	External        bool     `json:"external"`
	Enabled         bool     `json:"enabled"`
	TimeoutS        float64  `json:"timeout_s"`
	ConnectTimeoutS float64  `json:"connect_timeout_s"`
	MaxInflight     *int     `json:"max_inflight"`
	Weight          int      `json:"weight"`
	AllowClasses    []string `json:"allow_classes"`
	AllowModelStart bool     `json:"allow_model_start"`
}

// Alias is one `aliases[]` entry (§5.2).
type Alias struct {
	ID             string   `json:"id"`
	Strategy       string   `json:"strategy"`
	Chain          []string `json:"chain"`
	PrimaryGateway *string  `json:"primary_gateway"`
	Session        Session  `json:"session"`
}

// Session is the alias `session` block (§5.2).
type Session struct {
	Affinity string  `json:"affinity"`
	TTLIdleS float64 `json:"ttl_idle_s"`
	TTLMaxS  float64 `json:"ttl_max_s"`
}

// AgentRouting is the `agent_routing` block (§5.2, §7.4).
type AgentRouting struct {
	Resolvers         []string          `json:"resolvers"`
	ClassDefaultAlias map[string]string `json:"class_default_alias"`
	AgentRegistry     map[string]string `json:"agent_registry"`
}

// ProxyToken is one `proxy_tokens[]` entry (§5.2).
type ProxyToken struct {
	ID        string  `json:"id"`
	TokenFile string  `json:"token_file"`
	Class     *string `json:"class"`
}

// Policy is the `policy` block (§5.2, §7.5).
type Policy struct {
	ExternalEnabled bool                `json:"external_enabled"`
	OnExhausted     string              `json:"on_exhausted"`
	Budgets         []Budget            `json:"budgets"`
	AllowClasses    map[string][]string `json:"allow_classes"`
}

// Budget is one `policy.budgets[]` entry (§7.5).
type Budget struct {
	Scope          string   `json:"scope"`
	DailyTokens    *int64   `json:"daily_tokens"`
	MonthlyCostUSD *float64 `json:"monthly_cost_usd"`
}

// ToolPolicy is the `tool_policy` block (§5.2, §6.4). A nil block means
// the feature is OFF; a present block without `mode` means `observe`.
type ToolPolicy struct {
	Mode        string     `json:"mode"`
	OnBlocked   string     `json:"on_blocked"`
	UnknownTool string     `json:"unknown_tool"`
	Limits      ToolLimits `json:"limits"`
	Rules       []ToolRule `json:"rules"`
}

// ToolLimits is the `tool_policy.limits` block (§6.4).
type ToolLimits struct {
	PerRequest     *int `json:"per_request"`
	PerSessionHour *int `json:"per_session_hour"`
	RepeatStreak   *int `json:"repeat_streak"`
}

// ToolRule is one `tool_policy.rules[]` entry (§6.4).
type ToolRule struct {
	Scope  string   `json:"scope"`
	Tools  []string `json:"tools"`
	Action string   `json:"action"`
}

// Health is the `health` block (§5.2, §8).
type Health struct {
	ProbesEnabled        bool    `json:"probes_enabled"`
	ProbeIntervalS       float64 `json:"probe_interval_s"`
	ProbeMaxTokens       int     `json:"probe_max_tokens"`
	ProbeDailyTokenCap   int64   `json:"probe_daily_token_cap"`
	FailThreshold        int     `json:"fail_threshold"`
	RecoverThreshold     int     `json:"recover_threshold"`
	RetryStatuses        []int   `json:"retry_statuses"`
	ModelsRefreshS       float64 `json:"models_refresh_s"`
	DegradedErrorRatePct float64 `json:"degraded_error_rate_pct"`
	DegradedWindowS      float64 `json:"degraded_window_s"`
}

// Price is one entry of the `prices` map (§5.2, §9) — USD per million
// tokens.
type Price struct {
	InPerM    float64 `json:"in_per_m"`
	OutPerM   float64 `json:"out_per_m"`
	CachePerM float64 `json:"cache_per_m"`
}

// Monitor is the `monitor` block (§5.2, §13.8).
type Monitor struct {
	APKPath *string `json:"apk_path"`
}

// Limits is the `limits` block (§5.2, §6.1, §10.1).
type Limits struct {
	MaxBodyBytes       int64        `json:"max_body_bytes"`
	ReadHeaderTimeoutS float64      `json:"read_header_timeout_s"`
	IdleTimeoutS       float64      `json:"idle_timeout_s"`
	StreamMaxDurationS float64      `json:"stream_max_duration_s"`
	StreamMaxBytes     int64        `json:"stream_max_bytes"`
	SSEClientsMax      int          `json:"sse_clients_max"`
	AuthThrottle       AuthThrottle `json:"auth_throttle"`
}

// AuthThrottle is the `limits.auth_throttle` block (§10.1).
type AuthThrottle struct {
	AttemptsPerMinute int `json:"attempts_per_minute"`
	RetryAfterS       int `json:"retry_after_s"`
}

// Relay is the `relay` block (§5.2, §11). The tunnel token is the ONLY
// credential the hub sends on the tunnel; the client-leg credential is
// the shared monitor token, which belongs to the relay (§11.5).
type Relay struct {
	Enabled         bool    `json:"enabled"`
	URL             string  `json:"url"`
	TunnelTokenFile string  `json:"tunnel_token_file"`
	CAFile          string  `json:"ca_file"`
	HeartbeatS      float64 `json:"heartbeat_s"`
	BackoffMinS     float64 `json:"backoff_min_s"`
	BackoffMaxS     float64 `json:"backoff_max_s"`
	ClientHeader    string  `json:"client_header"`
}
```

Implemented by batch 1A (`config.go`, `manager.go`):

```go
// Defaults returns the §5.2 default configuration.
func Defaults() Config

// Load reads path, applies it over Defaults() (absent fields keep the
// defaults) with strict decoding (unknown fields are errors) and
// validates the result.
func Load(path string) (*Config, error)

// Validate checks every rule of §5.4.
func (c *Config) Validate() error

// EffectiveToolMode: nil tool_policy → "off"; empty mode → "observe".
func (c *Config) EffectiveToolMode() string

// WriteAtomic marshals c (two-space indent) and writes it via a 0600
// temp file + rename.
func WriteAtomic(path string, c *Config) error

type Manager struct{ /* batch 1A */ }

func NewManager(path string) (*Manager, error)
func (m *Manager) Snapshot() *Config
func (m *Manager) Path() string

// Reload re-reads and validates; a broken config is never applied —
// the previous snapshot stays and the error is returned.
func (m *Manager) Reload() error

// CheckReload reloads when the file mtime changed; reports whether a
// reload happened.
func (m *Manager) CheckReload() bool

// Subscribe registers fn, called after every successful reload.
func (m *Manager) Subscribe(fn func(*Config))

// ReadSecretFile reads a key/token file and trims ASCII whitespace.
// A mode other than 0600 is logged as a warning, not an error.
func ReadSecretFile(path string) (string, error)
```

### A.2 `internal/upstream` (implemented by batch 1B)

`types.go` (batch 0, verbatim):

```go
// Package upstream holds the gateway clients (openai-compatible and
// rig), the client manager and model discovery (plan §3.2, §8.1).
package upstream

import "time"

// ModelInfo is one discovered model of a gateway (§8.1).
type ModelInfo struct {
	ID            string `json:"id"`
	ContextLength int64  `json:"context_length,omitempty"`
}

// ModelList is the cached discovery result of one gateway (§8.1).
type ModelList struct {
	Models    []ModelInfo `json:"models"`
	FetchedAt time.Time   `json:"fetched_at"`
	Stale     bool        `json:"stale"`
	LastError string      `json:"last_error,omitempty"`
}

// RigState is the parsed /api/state of a kind=rig gateway (§8.4).
type RigState struct {
	EngineUp    bool   `json:"engine_up"`
	LoadedModel string `json:"loaded_model"`
}
```

Implemented by batch 1B (`client.go`, `manager.go`, `discovery.go`):

```go
type Client struct{ /* batch 1B */ }

// NewClient builds one HTTP client for a gateway (keep-alive, tuned
// transport, timeouts from the gateway entry).
func NewClient(gw config.Gateway, key string) *Client

// Chat sends POST <base_url>/chat/completions with the raw body —
// exactly one attempt, no retries. Authorization is set from key
// (omitted when empty).
func (c *Client) Chat(ctx context.Context, body []byte) (*http.Response, error)

// ListModels sends GET <base_url>/models and parses the model list.
func (c *Client) ListModels(ctx context.Context) ([]ModelInfo, error)

// RigState sends GET <scheme+host of base_url>/api/state (rig only).
func (c *Client) RigState(ctx context.Context) (RigState, error)

type Manager struct{ /* batch 1B */ }

func NewManager() *Manager

// Apply rebuilds the per-gateway client map from a config snapshot;
// keys maps gateway id → API key value.
func (m *Manager) Apply(gws []config.Gateway, keys map[string]string)
func (m *Manager) Client(id string) (*Client, bool)

type Discovery struct{ /* batch 1B */ }

func NewDiscovery(m *Manager, cfg config.Source, refresh time.Duration) *Discovery

// Start runs the polling loop (every refresh; every enabled gateway).
func (d *Discovery) Start(ctx context.Context)

// Refresh runs one polling cycle immediately (used on config reload).
func (d *Discovery) Refresh(ctx context.Context)
func (d *Discovery) List(gatewayID string) (ModelList, bool)
```

### A.3 `internal/usage` (implemented by batch 1C)

`types.go` (batch 0, verbatim):

```go
// Package usage holds the SQLite journal, aggregates, prices, budgets,
// the audit log, session aggregates and the history ring with its
// sampler (plan §9).
package usage

// Record is one request attempt for the `requests` table (§9.1).
type Record struct {
	TS               int64    `json:"ts"` // unix seconds
	Gateway          string   `json:"gateway"`
	Model            string   `json:"model"`
	Alias            string   `json:"alias,omitempty"`
	Source           string   `json:"source"` // "real" | "probe"
	Status           int      `json:"status"`
	Error            string   `json:"error,omitempty"`
	PromptTokens     int64    `json:"prompt_tokens"`
	CompletionTokens int64    `json:"completion_tokens"`
	CachedTokens     int64    `json:"cached_tokens"`
	TokensEstimated  bool     `json:"tokens_estimated"`
	TTFTMs           float64  `json:"ttft_ms"`
	TotalMs          float64  `json:"total_ms"`
	TokS             float64  `json:"tok_s"`
	FailoverFrom     string   `json:"failover_from,omitempty"`
	Session          string   `json:"session,omitempty"` // masked hash prefix
	Reason           string   `json:"reason,omitempty"`  // affinity | strategy:<name> | failover
	AgentClass       string   `json:"agent_class,omitempty"`
	Paid             bool     `json:"paid"`
	External         bool     `json:"external"`
	ToolCalls        []string `json:"tool_calls,omitempty"`
	ToolBlocked      string   `json:"tool_blocked,omitempty"`
}

// AuditEntry is one row of `audit_log` (§10.3). Actor is "admin" or
// "web" — never a token value. Diff is the changed fields with their
// before/after values; deletes and resets record the affected id as
// {"id": {"after": "<id>"}}.
type AuditEntry struct {
	TS     int64                `json:"ts"` // unix seconds in SQLite, RFC3339 in API
	Actor  string               `json:"actor"`
	IP     string               `json:"ip"`
	Method string               `json:"method"`
	Path   string               `json:"path"`
	Diff   map[string]DiffField `json:"diff"`
}

// DiffField is one changed field of an audit record.
type DiffField struct {
	Before any `json:"before,omitempty"`
	After  any `json:"after,omitempty"`
}

// BudgetStatus is the remainder view of one budget (§7.5, /api/status).
type BudgetStatus struct {
	Scope               string  `json:"scope"`
	DailyTokensUsed     int64   `json:"daily_tokens_used"`
	DailyTokensLimit    int64   `json:"daily_tokens_limit"` // -1 = unlimited
	MonthlyCostUsedUSD  float64 `json:"monthly_cost_used_usd"`
	MonthlyCostLimitUSD float64 `json:"monthly_cost_limit_usd"` // -1 = unlimited
	Exhausted           bool    `json:"exhausted"`
}

// StatsQuery selects a statistics window (§9.3).
type StatsQuery struct {
	Window        string `json:"window"`         // today|yesterday|week|month|all
	From          string `json:"from,omitempty"` // RFC3339
	To            string `json:"to,omitempty"`   // RFC3339
	IncludeProbes bool   `json:"include_probes,omitempty"`
}

// StatsTotals aggregates one window (§9.3).
type StatsTotals struct {
	Requests         int64   `json:"requests"`
	Errors           int64   `json:"errors"`
	Failovers        int64   `json:"failovers"`
	PromptTokens     int64   `json:"prompt_tokens"`
	CompletionTokens int64   `json:"completion_tokens"`
	CostUSD          float64 `json:"cost_usd"`
}

// ExternalTotals is the external share of one window (§7.5).
type ExternalTotals struct {
	Requests int64   `json:"requests"`
	Tokens   int64   `json:"tokens"`
	CostUSD  float64 `json:"cost_usd"`
	SharePct float64 `json:"share_pct"`
}

// StatsWindow names the covered window (RFC3339 bounds).
type StatsWindow struct {
	Name string `json:"name"`
	From string `json:"from"`
	To   string `json:"to"`
}

// StatsBucket is one point of the /api/stats series (hourly buckets).
type StatsBucket struct {
	TS       string  `json:"ts"` // RFC3339
	Requests int64   `json:"requests"`
	Tokens   int64   `json:"tokens"`
	TokS     float64 `json:"tok_s"`
	TTFTMs   float64 `json:"ttft_ms"`
}

// GatewayBreakdown is one row of the /api/stats gateway table.
type GatewayBreakdown struct {
	Gateway   string  `json:"gateway"`
	Requests  int64   `json:"requests"`
	Errors    int64   `json:"errors"`
	Tokens    int64   `json:"tokens"`
	TokSAvg   float64 `json:"tok_s_avg"`
	TTFTMsAvg float64 `json:"ttft_ms_avg"`
	CostUSD   float64 `json:"cost_usd"`
	External  bool    `json:"external"`
	Paid      bool    `json:"paid"`
}

// ModelBreakdown is one row of the /api/stats model table.
type ModelBreakdown struct {
	Model     string  `json:"model"` // "gateway/model"
	Requests  int64   `json:"requests"`
	Errors    int64   `json:"errors"`
	Tokens    int64   `json:"tokens"`
	TokSAvg   float64 `json:"tok_s_avg"`
	TTFTMsAvg float64 `json:"ttft_ms_avg"`
	CostUSD   float64 `json:"cost_usd"`
}

// ClassBreakdown is one row of the /api/stats agent-class table.
type ClassBreakdown struct {
	AgentClass string  `json:"agent_class"`
	Requests   int64   `json:"requests"`
	Tokens     int64   `json:"tokens"`
	CostUSD    float64 `json:"cost_usd"`
	TokSAvg    float64 `json:"tok_s_avg"`
}

// StatsResult is the /api/stats response body (§9.3, Appendix B B.11).
type StatsResult struct {
	Window    StatsWindow        `json:"window"`
	Totals    StatsTotals        `json:"totals"`
	External  ExternalTotals     `json:"external"`
	ByGateway []GatewayBreakdown `json:"by_gateway"`
	ByModel   []ModelBreakdown   `json:"by_model"`
	ByClass   []ClassBreakdown   `json:"by_class"`
	Series    []StatsBucket      `json:"series"`
}

// ModelSpeed is one row of /api/stats/speeds (§9.3).
type ModelSpeed struct {
	Model     string  `json:"model"` // "gateway/model"
	TokS      float64 `json:"tok_s"`
	Estimated bool    `json:"estimated"`
}

// GatewaySpeed is the live per-gateway view of /api/status and
// /api/monitor/state.
type GatewaySpeed struct {
	Gateway string  `json:"gateway"`
	TokS    float64 `json:"tok_s"`
	TTFTMs  float64 `json:"ttft_ms"`
}

// ToolTotals aggregates tool activity of one window.
type ToolTotals struct {
	Calls   int64 `json:"calls"`
	Blocked int64 `json:"blocked"`
}

// ToolByTool is one row of the toolcall breakdowns (the empty fields of
// the unused dimensions are omitted).
type ToolByTool struct {
	Tool    string `json:"tool,omitempty"`
	Model   string `json:"model,omitempty"`
	Gateway string `json:"gateway,omitempty"`
	Class   string `json:"agent_class,omitempty"`
	Calls   int64  `json:"calls"`
	Blocked int64  `json:"blocked"`
}

// ToolBlock is one aggregated block reason.
type ToolBlock struct {
	Tool   string `json:"tool"`
	Count  int64  `json:"count"`
	Rule   string `json:"rule"`
	Reason string `json:"reason"`
}

// ToolCallStats is the /api/toolcalls response body (§9.3).
type ToolCallStats struct {
	Totals    ToolTotals   `json:"totals"`
	ByTool    []ToolByTool `json:"by_tool"`
	ByModel   []ToolByTool `json:"by_model"`
	ByGateway []ToolByTool `json:"by_gateway"`
	ByClass   []ToolByTool `json:"by_class"`
	Top       []ToolByTool `json:"top"`
	Blocks    []ToolBlock  `json:"blocks"`
}

// SessionAggregate is one top-dialog row (§9.1).
type SessionAggregate struct {
	Session  string  `json:"session"` // masked hash prefix
	Requests int64   `json:"requests"`
	Tokens   int64   `json:"tokens"`
	CostUSD  float64 `json:"cost_usd"`
	Alias    string  `json:"alias,omitempty"`
	Class    string  `json:"agent_class,omitempty"`
}

// DayBrief is the today summary of /api/monitor/state (§10.6).
type DayBrief struct {
	Requests         int64   `json:"requests_today"`
	Tokens           int64   `json:"tokens_today"`
	Errors           int64   `json:"errors_today"`
	ExternalSharePct float64 `json:"external_share_pct"`
}

// LoadRow is one model's live counters pulled by the ring sampler.
type LoadRow struct {
	Model          string `json:"model"` // "gateway/model"
	Inflight       int64  `json:"inflight"`
	ActiveSessions int64  `json:"active_sessions"`
}

// LoadSource provides live router counters to the ring sampler;
// implemented by router.Router, injected by the composition root.
type LoadSource interface {
	LoadRows() []LoadRow
}
```

Implemented by batch 1C (`journal.go`, `schema.go`, `record.go`,
`aggregate.go`, `prices.go`, `budgets.go`, `audit.go`, `ring.go`,
`stats.go`, `sessions.go`):

```go
type Journal struct{ /* batch 1C */ }

// Open opens (creating when absent) the SQLite database at dbPath —
// file mode 0600 — and loads prices from the config snapshot.
func Open(dbPath string, cfg config.Source) (*Journal, error)
func (j *Journal) Close() error

// Record hands one request record to the async journal worker; it never
// blocks; on a full channel the record is dropped and counted.
func (j *Journal) Record(r Record)

// Audit writes one audit row synchronously — never dropped.
func (j *Journal) Audit(e AuditEntry)

// SpendProbeTokens accounts probe token spend against the daily cap.
func (j *Journal) SpendProbeTokens(n int64)
func (j *Journal) ProbeBudgetLeft() int64

// Exhausted implements router.BudgetSource (§7.5).
func (j *Journal) Exhausted(gatewayID string) bool
func (j *Journal) Budgets() []BudgetStatus

func (j *Journal) Stats(q StatsQuery) (StatsResult, error)
func (j *Journal) Speeds() []ModelSpeed
func (j *Journal) GatewaySpeeds() []GatewaySpeed
func (j *Journal) ToolCallStats(window string) (ToolCallStats, error)
func (j *Journal) SessionAggregates(q StatsQuery) []SessionAggregate
func (j *Journal) DayBrief() DayBrief
func (j *Journal) SetPrices(prices map[string]config.Price) error
func (j *Journal) Reset() error

// Points returns the ring tail covering windowS (§9.2, §10.5).
func (j *Journal) Points(windowS int) []events.Point

// StartSampler appends one ring point every ~2 s from src + the
// internal per-gateway/per-model windows (history retention) and
// publishes a live point every 500 ms without appending (owner
// request 2026-12-31). Ring series cover source=real records only.
func (j *Journal) StartSampler(ctx context.Context, src LoadSource, pub events.Publisher)
```

### A.4 `internal/auth` (implemented by batch 1D)

`types.go` (batch 0, verbatim):

```go
// Package auth holds credential verification (admin, monitor,
// proxy/class tokens), web sessions, auth throttling, masking and the
// request-context identity helpers (plan §10.1, §10.2). The batch-0
// file carries the package clause only: the three identity/masking
// functions belong to the implementing batch (the batch-1D listing
// below and §17.5), because a Go function declaration requires a body.
package auth
```

Implemented by batch 1D (`checker.go`, `sessions.go`, `throttle.go`):

```go
// WithIdentity stores the resolved proxy-token identity (token id and
// agent class; "" when none) in the request context. Set by the api
// middleware, read by the proxy.
func WithIdentity(ctx context.Context, tokenID string, class string) context.Context

// IdentityFrom returns the stored identity ("", "" when absent).
func IdentityFrom(ctx context.Context) (tokenID string, class string)

// Mask returns the masked form of a secret: "<first 3>…<last 4>";
// secrets shorter than 8 characters mask to "…".
func Mask(secret string) string

type Checker struct{ /* batch 1D */ }

// NewChecker resolves credentials from the config (files) with env
// fallback (LLM_HUB_ADMIN_TOKEN, LLM_HUB_MONITOR_TOKEN) and re-resolves
// on every config reload. A file set in the config but missing on disk
// (after the env fallback) is a construction error — fail fast (§5.4).
func NewChecker(cfg config.Source, env func(string) string) *Checker

// HasAdmin/HasMonitor: false when the credential is not configured —
// the fail-closed modes of §10.1.
func (c *Checker) HasAdmin() bool
func (c *Checker) HasMonitor() bool

// Verify* compare SHA-256 digests with crypto/subtle (§10.1).
func (c *Checker) VerifyAdmin(token string) bool
func (c *Checker) VerifyMonitor(token string) bool

// VerifyProxy returns the token id and class ("" when none).
func (c *Checker) VerifyProxy(token string) (id string, class string, ok bool)

// AdminIPAllowed: empty admin_ips = any; else IP/CIDR match (§5.2).
func (c *Checker) AdminIPAllowed(ip string) bool

// MonitorToken returns the raw monitor token — used ONLY by the QR
// endpoints of batch 3A (admin scope); never logged (§11.6).
func (c *Checker) MonitorToken() string

type Sessions struct{ /* batch 1D */ }

func NewSessions(ttl time.Duration) *Sessions
func (s *Sessions) Create() (id string, expires time.Time)
func (s *Sessions) Valid(id string) bool
func (s *Sessions) Drop(id string)

type Throttle struct{ /* batch 1D */ }

func NewThrottle(attemptsPerMinute int) *Throttle

// Fail records one failed authentication attempt from ip.
func (t *Throttle) Fail(ip string, now time.Time)

// Blocked: at or above attemptsPerMinute failed attempts from ip in
// the trailing 60 s window.
func (t *Throttle) Blocked(ip string, now time.Time) bool
```

### A.5 `internal/router` (implemented by batch 2A)

`types.go` (batch 0, verbatim):

```go
// Package router holds gateway/model health, alias balancing,
// failover, session pins, agent-class resolution and the in-flight
// counters (plan §7, §8.3).
package router

// Status is a gateway/model health status (§8.3).
type Status string

const (
	StatusUp            Status = "up"
	StatusDegraded      Status = "degraded"
	StatusDown          Status = "down"
	StatusMisconfigured Status = "misconfigured"
)

// BudgetSource reports budget exhaustion; implemented by usage.Journal
// (§7.5).
type BudgetSource interface {
	Exhausted(gatewayID string) bool
}

// HealthReporter feeds health state; implemented by Router; called by
// probes, proxy and the composition root (§8.3).
type HealthReporter interface {
	ReportProbe(gatewayID string, model string, ok bool, latencyMs float64)
	ReportRealRequest(gatewayID string, status int, networkErr bool)
	ReportMisconfigured(gatewayID string, reason string)
}

// DialogMessage is one message of the request body — input of the
// session-key chain (§7.1).
type DialogMessage struct {
	Role string
	Text string
}

// SessionKeyResult is the outcome of the §7.1 key chain.
type SessionKeyResult struct {
	Key       string // hash; "" when Off
	Ephemeral bool
	Off       bool
}

// Decision is one gateway selection (§7.3).
type Decision struct {
	Alias        string `json:"alias"`
	Gateway      string `json:"gateway"`
	Model        string `json:"model"`
	Variant      string `json:"variant"` // "gateway/model"
	Reason       string `json:"reason"`  // affinity | strategy:<name> | failover
	FailoverFrom string `json:"failover_from,omitempty"`
}

// SessionInfo is one row of GET /api/sessions (§7.2, §10.4). TS fields
// are unix seconds; the wire carries RFC3339 strings via the api-layer
// DTO api.SessionJSON (Appendix A.12, B.7).
type SessionInfo struct {
	Key        string `json:"key"` // masked hash prefix
	Ephemeral  bool   `json:"ephemeral"`
	Alias      string `json:"alias"`
	Gateway    string `json:"gateway"`
	Model      string `json:"model"`
	FirstTS    int64  `json:"first_ts"` // unix seconds
	LastTS     int64  `json:"last_ts"`
	Requests   int64  `json:"requests"`
	Tokens     int64  `json:"tokens"`
	AgentClass string `json:"agent_class,omitempty"`
}

// RouteInfo is the current route of an alias (§10.4, §10.6).
type RouteInfo struct {
	Alias   string `json:"alias"`
	Gateway string `json:"gateway"`
	Model   string `json:"model"`
	Reason  string `json:"reason"`
}

// GatewayStatus is one gateway row of the snapshots (§10.4, §10.6).
type GatewayStatus struct {
	ID       string `json:"id"`
	Name     string `json:"name"`
	Kind     string `json:"kind"`
	Status   Status `json:"status"`
	Inflight int64  `json:"inflight"`
	Paid     bool   `json:"paid"`
	External bool   `json:"external"`
	Reason   string `json:"reason,omitempty"` // misconfigured reason
}

// ModelStatus is one model row of the snapshots (§10.4, §10.6). TokSAgg
// (the aggregate generation speed of §9.2) is left zero by Snapshot();
// the api layer fills it from the latest ring point (§17.9 steps 5/8).
type ModelStatus struct {
	ID             string  `json:"id"` // "gateway/model"
	Gateway        string  `json:"gateway"`
	Status         Status  `json:"status"`
	Inflight       int64   `json:"inflight"`
	ActiveSessions int64   `json:"active_sessions"`
	TokSAgg        float64 `json:"tok_s_agg"`
}

// Snapshot is the router part of /api/status and /api/monitor/state.
type Snapshot struct {
	Gateways []GatewayStatus `json:"gateways"`
	Models   []ModelStatus   `json:"models"`
}
```

Implemented by batch 2A (`router.go`, `health.go`, `strategy.go`,
`pins.go`, `resolve.go`, `status.go`):

```go
var (
	ErrSaturated       = errors.New("saturated")
	ErrBudgetExhausted = errors.New("budget_exhausted")
	ErrNoVariant       = errors.New("no eligible variant")
)

type Router struct{ /* batch 2A */ }

func New(cfg config.Source, budgets BudgetSource, pub events.Publisher) *Router

// SessionKey computes the §7.1 chain: X-Session-Id (trim, 128-byte
// UTF-8-safe truncation, case preserved) → user field → prefix hash
// (SHA-256 of alias id + the first message of all messages except the
// last user message, role+text, 16 KiB cap — consecutive requests of
// one dialog share the opener) → ephemeral full-body hash; "off" when
// the alias sets affinity off.
func (r *Router) SessionKey(aliasID string, hdr http.Header, user string, msgs []DialogMessage) SessionKeyResult

// Resolve applies the §7.4 resolvers in configured order: an explicit
// gateway/model or exact alias id wins; otherwise the resolvers may
// substitute the tier alias. Returns the target and the resolved class
// ("" when none); never fails the request.
func (r *Router) Resolve(model string, hdr http.Header, user string, tokenClass string) (target string, agentClass string)

// Select picks the variant for an alias request (§7.3): health,
// saturation, budgets, allow_classes, external kill-switch, pin
// affinity, strategy.
func (r *Router) Select(aliasID string, key SessionKeyResult) (Decision, error)

// Failover picks the next eligible variant after a pre-first-token
// failure and moves the pin (§6.2).
func (r *Router) Failover(aliasID string, key SessionKeyResult, failed Decision, reason string) (Decision, error)

// InflightStart/InflightDone maintain the per-gateway and per-model
// counters (§7.4); the session key feeds the distinct active-session
// counts of §9.2.
func (r *Router) InflightStart(key SessionKeyResult, variant string)
func (r *Router) InflightDone(key SessionKeyResult, variant string)

// NoteResolvedClass carries the resolved agent class on the session
// (§7.4): Select reads it for allow_classes admission, Sessions()
// reports it as AgentClass. The proxy calls it after Resolve and
// before Select.
func (r *Router) NoteResolvedClass(key SessionKeyResult, class string)

// ReportSpeed feeds the fastest strategy (§7.3) with the observed
// generation speed (tok/s) of a completed request — real (proxy) or
// probe (probes). EWMA per gateway with a 60 s half-life.
func (r *Router) ReportSpeed(gatewayID string, tokS float64)

// NoteRequest updates the pin/ephemeral counters after a completed
// request.
func (r *Router) NoteRequest(key SessionKeyResult, variant string, tokens int64)

// LoadRows implements usage.LoadSource (ring pull).
func (r *Router) LoadRows() []usage.LoadRow

func (r *Router) Snapshot() Snapshot
func (r *Router) Routes() []RouteInfo
func (r *Router) Switches() []events.SwitchEvent // last 100
func (r *Router) Sessions(windowS int) []SessionInfo
func (r *Router) DropSession(key string) error

// ReportProbe, ReportRealRequest, ReportMisconfigured implement
// HealthReporter (§8.3).
func (r *Router) ReportProbe(gatewayID string, model string, ok bool, latencyMs float64)
func (r *Router) ReportRealRequest(gatewayID string, status int, networkErr bool)
func (r *Router) ReportMisconfigured(gatewayID string, reason string)
```

### A.6 `internal/proxy` (implemented by batch 2B)

`types.go` (batch 0, verbatim):

```go
// Package proxy holds /v1/models and /v1/chat/completions: the
// streaming proxy, measurements, the toolcall inspector and the
// hot-path pools (plan §6).
package proxy

// ToolVerdict is the decision for one assembled tool call (§6.4).
type ToolVerdict struct {
	Action string `json:"action"` // allow | deny | filter_request
	Rule   string `json:"rule,omitempty"`
	Reason string `json:"reason,omitempty"`
}

// Overhead is the hub latency percentile view of /api/status (§6.5).
type Overhead struct {
	P50Ms float64 `json:"p50_ms"`
	P99Ms float64 `json:"p99_ms"`
}
```

Implemented by batch 2B (`handler.go`, `models.go`, `chat.go`,
`scanner.go`, `toolcall.go`, `pool.go`, `overhead.go`):

```go
type Deps struct {
	Cfg       config.Source
	Router    *router.Router
	Clients   *upstream.Manager
	Discovery *upstream.Discovery
	Journal   *usage.Journal
	Pub       events.Publisher
}

type Handler struct{ /* batch 2B */ }

func New(deps Deps) *Handler

// ServeHTTP routes /v1/models and /v1/chat/completions (§6.1).
func (h *Handler) ServeHTTP(w http.ResponseWriter, req *http.Request)

// Overhead reports the p50/p99 hub overhead (§6.5); implements
// api.ProxySource.
func (h *Handler) Overhead() Overhead
```

### A.7 `internal/probes` (implemented by batch 2C)

`types.go` (batch 0, verbatim):

```go
// Package probes holds the staggered probe scheduler with the daily
// token cap and the immediate gateway test (plan §8.2).
package probes

// ProbeResult is the outcome of POST /api/gateways/{id}/test.
type ProbeResult struct {
	OK        bool    `json:"ok"`
	LatencyMs float64 `json:"latency_ms"`
	Error     *string `json:"error"`
}
```

Implemented by batch 2C (`scheduler.go`):

```go
type Scheduler struct{ /* batch 2C */ }

func New(cfg config.Source, clients *upstream.Manager, discovery *upstream.Discovery,
	health router.HealthReporter, journal *usage.Journal, pub events.Publisher) *Scheduler

// Start runs the staggered cycles of health.probe_interval_s.
func (s *Scheduler) Start(ctx context.Context)
func (s *Scheduler) Stop()

// TestGateway runs one immediate probe of the gateway's first
// discovered model (or a ListModels call when the list is empty);
// it does not touch health state or the journal.
func (s *Scheduler) TestGateway(ctx context.Context, gatewayID string) ProbeResult
```

### A.8 `internal/events` (types: batch 0; implementation: batch 3B)

`types.go` (batch 0, verbatim):

```go
// Package events holds the wire types of the live event streams and
// the SSE hub contracts (plan §9.2, §10.5). The types are shared by
// usage (ring), router, proxy and api; the implementation (hub) is
// batch 3B.
package events

// Point is one ring sample (§9.2) — the wire format of /api/history,
// /api/monitor/history and the SSE "point" event. Per-model series are
// exactly three (§2): inflight, active_sessions, tok_s_agg.
type Point struct {
	TS       int64           `json:"ts"` // unix seconds
	Models   []ModelValues   `json:"models"`
	Gateways []GatewayValues `json:"gateways"`
}

// ModelValues carries the three per-model series.
type ModelValues struct {
	ID             string  `json:"id"` // "gateway/model"
	Inflight       int64   `json:"inflight"`
	ActiveSessions int64   `json:"active_sessions"`
	TokSAgg        float64 `json:"tok_s_agg"`
}

// GatewayValues carries the per-gateway series.
type GatewayValues struct {
	ID     string  `json:"id"`
	TokS   float64 `json:"tok_s"`
	TTFTMs float64 `json:"ttft_ms"`
	ReqMin float64 `json:"req_min"`
	ErrMin float64 `json:"err_min"`
}

// StatusEvent is a health transition (§8.3).
type StatusEvent struct {
	TS     int64  `json:"ts"`
	Kind   string `json:"kind"`   // "gateway" | "model"
	Target string `json:"target"` // gateway id or "gateway/model"
	Status string `json:"status"` // up | degraded | down | misconfigured
}

// SwitchEvent is a route switch (§7.3). TS is unix seconds; the
// switches feeds of /api/status and /api/monitor/state carry RFC3339
// strings via the api-layer DTO api.SwitchJSON (Appendix A.12, B.6,
// B.18).
type SwitchEvent struct {
	TS     int64  `json:"ts"`
	Alias  string `json:"alias"`
	From   string `json:"from"` // previous variant, "" on first
	To     string `json:"to"`   // new variant "gateway/model"
	Reason string `json:"reason"`
}

// ToolCallEvent is one observed tool call (§6.4).
type ToolCallEvent struct {
	TS      int64  `json:"ts"`
	Gateway string `json:"gateway"`
	Model   string `json:"model,omitempty"`
	Alias   string `json:"alias,omitempty"`
	Class   string `json:"agent_class,omitempty"`
	Tool    string `json:"tool"`
	Blocked bool   `json:"blocked"`
	Reason  string `json:"reason,omitempty"`
}

// Publisher is how hub components publish live events; implemented by
// the events hub (batch 3B; the batch-0 stub is a no-op).
type Publisher interface {
	Point(p Point)
	Status(ev StatusEvent)
	Switch(ev SwitchEvent)
	ToolCall(ev ToolCallEvent)
}
```

`stub.go` (batch 0, verbatim; DELETED by batch 3B):

```go
package events

// stub.go — the batch-0 placeholder replaced by batch 3B (hub.go).
// The signatures are frozen: the implementing batch keeps them, so the
// composition root never changes.

import "net/http"

// Hub is the SSE hub pair (§10.5).
type Hub struct{}

// NewHub constructs the hub pair. Stub: no subscribers, 503 streams.
func NewHub(maxClients int) *Hub { return &Hub{} }

// WebHandler serves the web-scope SSE stream (§10.5).
func (h *Hub) WebHandler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusServiceUnavailable)
	})
}

// MonitorHandler serves the monitor-scope SSE stream (§10.5).
func (h *Hub) MonitorHandler() http.Handler { return h.WebHandler() }

// Publisher returns the event publisher. Stub: a no-op.
func (h *Hub) Publisher() Publisher { return nopPublisher{} }

type nopPublisher struct{}

func (nopPublisher) Point(Point)            {}
func (nopPublisher) Status(StatusEvent)     {}
func (nopPublisher) Switch(SwitchEvent)     {}
func (nopPublisher) ToolCall(ToolCallEvent) {}
```

Implemented by batch 3B (`hub.go`, replacing the stub, same signatures):
`NewHub(maxClients int) *Hub` — subscriber lists per scope with the
COMBINED client cap (a new client beyond the cap → 503
`{"error":"sse_clients_max"}`); `WebHandler`/`MonitorHandler` stream the
named events `point`, `status`, `toolcall` (payloads: Appendix B B.17)
with a heartbeat comment every 2 s; `Publisher()` returns the fan-out
publisher (non-blocking; a slow subscriber is dropped).

### A.9 `internal/web` (stub: batch 0; implementation: batch 3B)

`stub.go` (batch 0, verbatim; DELETED by batch 3B):

```go
// Package web serves the embedded static UI (plan §12). This file is
// the batch-0 placeholder; batch 3B replaces it (handler.go) and adds
// the asset pipeline (web/embed.go + web/assets/).
package web

import "net/http"

// UI implements api.WebPages.
type UI struct{}

// New constructs the static UI. Stub: 503 on every page.
func New() UI { return UI{} }

// Handler serves the static pages (§12.1). Stub: 503.
func (u UI) Handler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusServiceUnavailable)
	})
}
```

Implemented by batch 3B: `New()` returns the real UI — `web/embed.go`
(`package web`, `//go:embed assets` over `web/assets/`, the §4.1 embed
rule) served through `http.FS` with the §12 CSP header; same signatures.

### A.10 `internal/relay` (types + stub: batch 0; client: batch 3C)

`types.go` (batch 0, verbatim):

```go
// Package relay holds the hub-side tunnel client to the shared
// external relay and the tunnel wire frames (plan §11).
package relay

import "time"

// Status is the tunnel client state for /api/relay/status (§11.6).
type Status struct {
	Enabled   bool       `json:"enabled"`
	Connected bool       `json:"connected"`
	Since     *time.Time `json:"since"` // RFC3339 or null
	URLMasked string     `json:"url_masked"`
	LastError string     `json:"last_error,omitempty"`
}

// The tunnel wire frames (§11.3). Field names are normative.

// HelloFrame is the first frame after the WSS handshake — the tunnel
// token only, no other credentials (§11.2).
type HelloFrame struct {
	Type        string `json:"type"` // "hello"
	TunnelToken string `json:"tunnel_token"`
}

// WelcomeFrame is the relay's acceptance.
type WelcomeFrame struct {
	Type string `json:"type"` // "welcome"
}

// PingFrame / PongFrame are the heartbeat.
type PingFrame struct {
	Type string `json:"type"` // "ping"
}

type PongFrame struct {
	Type string `json:"type"` // "pong"
}

// HTTPFrame carries one client-leg request into the hub (client header
// stripped, X-Hub-Client-Ip added to the frame's header set — consumed
// via the request context, §11.2 — Authorization forwarded).
type HTTPFrame struct {
	Type    string            `json:"type"` // "http"
	ID      uint64            `json:"id"`
	Method  string            `json:"method"`
	Path    string            `json:"path"`
	Headers map[string]string `json:"headers"`
	BodyB64 string            `json:"body_b64"`
}

// RespFrame starts a tunneled response.
type RespFrame struct {
	Type    string            `json:"type"` // "http_resp"
	ID      uint64            `json:"id"`
	Status  int               `json:"status"`
	Headers map[string]string `json:"headers"`
}

// BodyFrame carries one response chunk (SSE streaming).
type BodyFrame struct {
	Type     string `json:"type"` // "body"
	ID       uint64 `json:"id"`
	ChunkB64 string `json:"chunk_b64"`
}

// EndFrame closes a tunneled response.
type EndFrame struct {
	Type string `json:"type"` // "end"
	ID   uint64 `json:"id"`
}
```

`stub.go` (batch 0, verbatim; DELETED by batch 3C):

```go
package relay

// stub.go — the batch-0 placeholder replaced by batch 3C (client.go).
// The signatures are frozen: the implementing batch keeps them, so the
// composition root never changes.

import (
	"context"
	"log/slog"
	"net/http"

	"llm-hub/internal/config"
)

// Client is the hub-side tunnel client (§11.2).
type Client struct{}

// New constructs the tunnel client. Stub: never connects.
func New(cfg config.Source, log *slog.Logger) *Client { return &Client{} }

// SetHandler sets the hub's own HTTP router — the in-process dispatch
// target of tunneled requests (§11.2).
func (c *Client) SetHandler(h http.Handler) {}

// ClientIP returns the relay-reported client IP from the request
// context ("" for direct requests, §10.1). Stub: always "".
func ClientIP(ctx context.Context) string { return "" }

// Start connects (and reconnects with backoff). Stub: no-op.
func (c *Client) Start(ctx context.Context) {}

// Stop closes the tunnel.
func (c *Client) Stop() {}

// Status reports the tunnel state. Stub: disabled.
func (c *Client) Status() Status {
	return Status{Enabled: false, Connected: false, Since: nil, URLMasked: "", LastError: ""}
}
```

Implemented by batch 3C (`client.go`, `whitelist.go`, `protocol.go`,
replacing the stub, same signatures): WSS dial with the pinned CA
(`ca_file`; `ws://` loopback only), first frame `hello` with the tunnel
token read at every connect attempt, `welcome` or close 4401, heartbeat
(`heartbeat_s`, 2 missed pongs → reconnect), backoff 1→60 s, the FIXED
whitelist (GET/HEAD under `/api/monitor/` only → 403 otherwise) checked
BEFORE in-process dispatch, response streaming as `http_resp` → `body`*
→ `end`, unknown/finished ids dropped. The dispatcher moves the
frame's `X-Hub-Client-Ip` into the request context (§11.2) under a
package-level unexported context key; the api middleware reads it
through this exported accessor:

```go
// ClientIP returns the relay-reported client IP of a tunneled request
// from the request context, or "" for direct requests (§10.1).
func ClientIP(ctx context.Context) string
```

### A.11 `internal/relay/relaytest` (implemented by batch 3C)

The in-process reference relay — the executable protocol spec (§11.8):

```go
// Package relaytest is a minimal in-process relay implementing the
// tunnel protocol of §11.3–§11.4: path routing to N fake backends, the
// client header check, the whitelist, 401/4401/503/413 and SSE
// streaming. It exists only for tests (§15.8).
package relaytest

import (
	"context"
	"net/http"
	"time"
)

// Backend is one registered tunnel backend (a fake hub) owning a
// namespace.
type Backend struct {
	Namespace   string       // path prefix, e.g. "/api/monitor/"
	TunnelToken string       // the tunnel token this backend accepts
	Handler     http.Handler // the fake backend's router
}

// Options is the reference relay's test configuration.
type Options struct {
	Addr         string        // listener "127.0.0.1:0"
	ClientToken  string        // the expected shared client-leg token
	ClientHeader string        // default "X-Hub-Relay"
	MaxBodyBytes int64         // default 65536
	Heartbeat    time.Duration // default 15 s
}

// SeenRequest records what a backend received (after client-header
// stripping) — for isolation and header asserts.
type SeenRequest struct {
	Method string
	Path   string
	Header http.Header
}

type Relay struct { /* batch 3C */
}

func New(opts Options, backends ...Backend) *Relay

// Start starts the client-leg HTTP listener (loopback; the deployed
// relay is HTTPS, §11.4) and the /tunnel endpoint.
func (r *Relay) Start(ctx context.Context) error

// ClientURL is the tunnel endpoint URL (ws://127.0.0.1:<port>/tunnel).
func (r *Relay) ClientURL() string

// HTTPOrigin is the client-leg origin (http://127.0.0.1:<port>).
func (r *Relay) HTTPOrigin() string

func (r *Relay) Stop()

// DropTunnel closes the namespace's tunnel leg (503 + reconnect tests).
func (r *Relay) DropTunnel(namespace string)

// RequestsSeen returns what the namespace's backend has received.
func (r *Relay) RequestsSeen(namespace string) []SeenRequest
```

### A.12 `internal/api` (types: batch 0; server: batch 3A)

`types.go` (batch 0, verbatim):

```go
// Package api holds the management/monitor REST API, the SSE mounts
// and the web/relay registration points (plan §10).
package api

import (
	"net/http"

	"llm-hub/internal/events"
	"llm-hub/internal/proxy"
	"llm-hub/internal/relay"
)

// ErrorBody is the JSON error envelope of every /api/* error (§10).
type ErrorBody struct {
	Error   string `json:"error"`
	Message string `json:"message"`
}

// WebPages serves the embedded static UI (login, dashboard, settings,
// statistics, state; §12). Implemented by internal/web (batch 3B; the
// batch-0 stub serves 503 until then). The composition root holds the
// implementation behind this interface and mounts it at "/".
type WebPages interface {
	Handler() http.Handler
}

// EventsHubs serves the two SSE endpoints' streams (§10.5). Implemented
// by internal/events (batch 3B; the batch-0 stub serves 503 until
// then). The api layer wraps these handlers with the §10.1 scope auth.
type EventsHubs interface {
	WebHandler() http.Handler
	MonitorHandler() http.Handler
}

// HistorySource serves the ring seed for GET /api/history and
// GET /api/monitor/history; implemented by usage.Journal.
type HistorySource interface {
	Points(windowS int) []events.Point
}

// RelayStatusSource provides the relay tunnel state; implemented by
// relay.Client (batch 3C; the batch-0 stub reports disabled).
type RelayStatusSource interface {
	Status() relay.Status
}

// ProxySource provides proxy runtime metrics for /api/status;
// implemented by proxy.Handler.
type ProxySource interface {
	Overhead() proxy.Overhead
}

// SessionJSON is the RFC3339 wire form of router.SessionInfo for
// GET /api/sessions (§10.4, B.7): the router keeps unix seconds, the
// wire carries RFC3339 strings. AgentClass is never omitempty — it is
// always present on the wire; an empty string marks a class-less
// session (B.7's second row).
type SessionJSON struct {
	Key        string `json:"key"`
	Ephemeral  bool   `json:"ephemeral"`
	Alias      string `json:"alias"`
	Gateway    string `json:"gateway"`
	Model      string `json:"model"`
	FirstTS    string `json:"first_ts"` // RFC3339
	LastTS     string `json:"last_ts"`  // RFC3339
	Requests   int64  `json:"requests"`
	Tokens     int64  `json:"tokens"`
	AgentClass string `json:"agent_class"`
}

// SwitchJSON is the RFC3339 wire form of events.SwitchEvent for the
// switches feeds of /api/status and /api/monitor/state (§10.4, §10.6,
// B.6, B.18).
type SwitchJSON struct {
	TS     string `json:"ts"` // RFC3339
	Alias  string `json:"alias"`
	From   string `json:"from"`
	To     string `json:"to"`
	Reason string `json:"reason"`
}
```

Implemented by batch 3A (`server.go`, `middleware.go`, one file per
endpoint group):

```go
type Deps struct {
	Cfg       config.Source
	Auth      *auth.Checker
	Sessions  *auth.Sessions
	Throttle  *auth.Throttle
	Router    *router.Router
	Usage     *usage.Journal
	Discovery *upstream.Discovery
	Probes    *probes.Scheduler
	Proxy     ProxySource
	V1        http.Handler // the proxy.Handler (/v1/*, §10.1 proxy scope)
	Relay     RelayStatusSource
	Hub       EventsHubs
	History   HistorySource
}

type Server struct{ /* batch 3A */ }

func NewServer(deps Deps) *Server

// Handler returns the route tree (/api, /v1, /debug/pprof) — used by
// tests.
func (s *Server) Handler() *http.ServeMux

// Mount registers the route tree onto the composition root's mux.
func (s *Server) Mount(mux *http.ServeMux)

// SessionJSONFrom converts one router session row to its wire form
// (first_ts/last_ts: unix seconds → RFC3339; B.7).
func SessionJSONFrom(s router.SessionInfo) SessionJSON

// SwitchJSONFrom converts one switch event to its wire form (ts: unix
// seconds → RFC3339; B.6, B.18).
func SwitchJSONFrom(ev events.SwitchEvent) SwitchJSON
```

### A.13 `cmd/llm-hub` (stub: batch 0; wiring: batch 3A)

Batch 0 creates `cmd/llm-hub/main.go` with this EXACT content:

```go
// Command llm-hub runs the local LLM hub. Batch 0 ships a minimal
// entry point so the module builds; batch 3A replaces it with the
// full wiring.
package main

import (
	"fmt"
	"os"
)

func main() {
	fmt.Fprintln(os.Stderr, "llm-hub: skeleton build (batch 0); full wiring lands in batch 3A")
	os.Exit(1)
}
```

Batch 3A replaces the file with the composition root. The construction
order is normative:

1. Parse `-config`; resolve the path (flag → env `LLM_HUB_CONFIG` →
   `/etc/llm-hub/config.json`); `config.NewManager(path)`.
2. `slog` logger (JSON handler on stdout).
3. `auth.NewChecker(mgr, os.Getenv)`;
   `auth.NewSessions(12 * time.Hour)`;
   `auth.NewThrottle(cfg.Limits.AuthThrottle.AttemptsPerMinute)`.
4. Resolve `DATA_DIR` (env `LLM_HUB_DATA_DIR`, default
   `/var/lib/llm-hub`; create 0700);
   `usage.Open(filepath.Join(dataDir, "usage.db"), mgr)`.
5. `upstream.NewManager()`;
   `upstream.NewDiscovery(clients, mgr, refresh)` with `refresh` from
   `health.models_refresh_s`.
6. `hub := events.NewHub(cfg.Limits.SSEClientsMax)` — the stub until
   3B, the real hub after; `hub.Publisher()` goes to router, usage
   and probes.
7. `router.New(mgr, journal, hub.Publisher())`.
8. `proxy.New(proxy.Deps{...})` (A.6).
9. `probes.New(mgr, clients, discovery, router, journal,
   hub.Publisher())`.
10. `relayClient := relay.New(mgr, logger)` — the stub until 3C, the
    real client after.
11. `pages := web.New()` — the stub until 3B, the real UI after; held
    as `var pages api.WebPages`.
12. `srv := api.NewServer(api.Deps{...})` (A.12, with the proxy
    handler as `V1`); `mux := http.NewServeMux()`;
    `srv.Mount(mux)`; `mux.Handle("/", pages.Handler())`.
13. `relayClient.SetHandler(mux)` — tunneled requests dispatch into
    the same mux (§11.2).
14. Background starts (one context from signal handling):
    `discovery.Start`, `probes.Start`,
    `journal.StartSampler(ctx, router, hub.Publisher())`,
    `relayClient.Start`.
15. Config subscription: on every reload — read the gateway keys with
    `config.ReadSecretFile` (a missing file →
    `router.ReportMisconfigured(id, reason)`), `clients.Apply(...,
    keys)`, `discovery.Refresh(ctx)`; run once with the startup
    snapshot too.
16. The TLS server on `listen` (§14.1: min version, cipher list,
    header/idle timeouts from `limits`; certificate reload on file
    change, no restart); the optional `plain_listen` listener (GET
    /healthz only, 403 with an explanatory body otherwise); SIGHUP →
    `mgr.Reload()`; graceful shutdown on SIGTERM/SIGINT.

## Appendix B. API schemas (normative JSON examples)

Every request and response body of §10 (and the /v1 error envelope, the
SSE payloads, the QR payloads and the tunnel frames). Every JSON example
in this appendix is valid JSON. `docs/API.md` (batch 3A) carries the
monitor-facing subset (B.17, B.18, B.15, B.20).

### B.1 Conventions

- Auth per §10.1: `Admin` = web session cookie or
  `Authorization: Bearer <admin token>`; `Monitor` =
  `Authorization: Bearer <monitor token>`; `None` = no auth.
- Mutations additionally follow the §10.2 CSRF rules (cookie path).
- Every timestamp in a body is RFC3339 (`2026-12-29T12:00:00Z`); ring
  points and events use unix seconds (`ts`).
- The error envelope of every `/api/*` error is
  `{"error": "<code>", "message": "<text>"}` (B.20).
- Create → 201 with the created object; replace → 200 with the updated
  object; delete/reset/logout → 204 with no body.

### B.2 Web session endpoints

`POST /api/login` — auth: `None` (the body carries the admin token).

```json
{"admin_token": "example-admin-token"}
```

Success: `204 No Content` +
`Set-Cookie: hub_session=<id>; Path=/; HttpOnly; Secure; SameSite=Strict; Max-Age=<TTL>`
(`<TTL>` = `session_ttl_s` when positive; the default 0 — no forced expiry,
§10.2 — carries the long fixed `315360000`).
Wrong token: `401` with `{"error": "invalid_credentials", "message": "wrong admin token"}`.

`POST /api/logout` — auth: `Admin`. Request body: none. Success:
`204 No Content` +
`Set-Cookie: hub_session=; Path=/; HttpOnly; Secure; SameSite=Strict; Max-Age=0`.

### B.3 Gateway management

`GET /api/gateways` — auth: `Admin`. Response:

```json
[
  {
    "id": "gateway-a",
    "name": "Gateway A",
    "kind": "openai",
    "base_url": "https://gateway-a.example.invalid/v1",
    "api_key_file": "/etc/llm-hub/keys/gateway-a.key",
    "api_key_masked": "sk-…9f2c",
    "paid": true,
    "external": true,
    "enabled": true,
    "timeout_s": 120,
    "connect_timeout_s": 5,
    "max_inflight": 8,
    "weight": 100,
    "allow_classes": null,
    "allow_model_start": false
  },
  {
    "id": "local-rig",
    "name": "Local rig",
    "kind": "rig",
    "base_url": "http://192.0.2.10:8080/v1",
    "api_key_file": "/etc/llm-hub/keys/local-rig.key",
    "api_key_masked": "sk-…11ab",
    "paid": false,
    "external": false,
    "enabled": true,
    "timeout_s": 120,
    "connect_timeout_s": 5,
    "max_inflight": 2,
    "weight": 1,
    "allow_classes": null,
    "allow_model_start": false
  }
]
```

`POST /api/gateways` — auth: `Admin` (audited). Request: one gateway
object as above, including `id`. Response: `201` with the created object
(key masked as `api_key_masked`; the key value itself is never
returned).

`PUT /api/gateways/{id}` — auth: `Admin` (audited). Request: the gateway
object without `id`. Response: `200` with the updated object.

On both write endpoints the response-only `api_key_masked` field is
accepted and ignored: the request struct declares it so a round-tripped
object passes the strict decoder (§10.4); the handler never reads it.

`DELETE /api/gateways/{id}` — auth: `Admin` (audited). Response: `204`.

`POST /api/gateways/{id}/test` — auth: `Admin` (not audited — no state
change, §10.3). Request body: none. Response:

```json
{"ok": true, "latency_ms": 245.3, "error": null}
```

### B.4 Alias management

`GET /api/aliases` — auth: `Admin`. Response:

```json
[
  {
    "id": "smart",
    "strategy": "priority",
    "chain": ["gateway-a/model-pro", "gateway-b/model-pro"],
    "primary_gateway": "gateway-a",
    "session": {"affinity": "auto", "ttl_idle_s": 1800, "ttl_max_s": 86400}
  },
  {
    "id": "fast",
    "strategy": "priority",
    "chain": ["local-rig/model-small"],
    "primary_gateway": null,
    "session": {"affinity": "auto", "ttl_idle_s": 1800, "ttl_max_s": 86400}
  }
]
```

`POST /api/aliases` — request: one alias object including `id`;
response: `201` with the created object. `PUT /api/aliases/{id}` —
request: the alias object without `id` (including `primary_gateway`);
response: `200` with the updated object. `DELETE /api/aliases/{id}` —
`204`. All auth: `Admin` (audited).

### B.5 Settings

`GET /api/settings` — auth: `Admin`. Response (the `health` and `limits`
blocks only; this endpoint manages nothing else):

```json
{
  "health": {
    "probes_enabled": true,
    "probe_interval_s": 60,
    "probe_max_tokens": 16,
    "probe_daily_token_cap": 20000,
    "fail_threshold": 2,
    "recover_threshold": 2,
    "retry_statuses": [429, 500, 502, 503, 504],
    "models_refresh_s": 60,
    "degraded_error_rate_pct": 25,
    "degraded_window_s": 300
  },
  "limits": {
    "max_body_bytes": 10485760,
    "read_header_timeout_s": 10,
    "idle_timeout_s": 120,
    "stream_max_duration_s": 1800,
    "stream_max_bytes": 268435456,
    "sse_clients_max": 64,
    "auth_throttle": {"attempts_per_minute": 10, "retry_after_s": 60}
  }
}
```

`PUT /api/settings` — auth: `Admin` (audited). Request: the same shape;
response: `200` with the updated values.

### B.6 Status

`GET /api/status` — auth: `Admin`. Response:

```json
{
  "server_time": "2026-12-29T12:00:00Z",
  "gateways": [
    {
      "id": "gateway-a",
      "name": "Gateway A",
      "kind": "openai",
      "status": "up",
      "inflight": 2,
      "tok_s": 41.5,
      "ttft_ms": 380.2,
      "paid": true,
      "external": true,
      "discovery_stale": false,
      "budget": {
        "scope": "gateway-a",
        "daily_tokens_used": 1500000,
        "daily_tokens_limit": 2000000,
        "monthly_cost_used_usd": 12.5,
        "monthly_cost_limit_usd": 50.0,
        "exhausted": false
      }
    },
    {
      "id": "gateway-b",
      "name": "Gateway B",
      "kind": "openai",
      "status": "degraded",
      "inflight": 0,
      "tok_s": 12.0,
      "ttft_ms": 810.7,
      "paid": true,
      "external": true,
      "discovery_stale": true,
      "budget": {
        "scope": "gateway-b",
        "daily_tokens_used": 0,
        "daily_tokens_limit": -1,
        "monthly_cost_used_usd": 0.0,
        "monthly_cost_limit_usd": -1,
        "exhausted": false
      }
    }
  ],
  "models": [
    {
      "id": "gateway-a/model-pro",
      "gateway": "gateway-a",
      "status": "up",
      "inflight": 2,
      "active_sessions": 1,
      "tok_s_agg": 38.4
    }
  ],
  "routes": [
    {"alias": "smart", "gateway": "gateway-a", "model": "model-pro", "reason": "affinity"}
  ],
  "switches": [
    {
      "ts": "2026-12-29T11:58:02Z",
      "alias": "smart",
      "from": "gateway-b/model-pro",
      "to": "gateway-a/model-pro",
      "reason": "failover"
    }
  ],
  "runtime": {
    "goroutines": 42,
    "heap_bytes": 18874368,
    "gc_pause_ms_avg": 0.12,
    "hub_overhead_ms_p50": 0.4,
    "hub_overhead_ms_p99": 2.1
  },
  "relay": {"enabled": true, "connected": true}
}
```

### B.7 Sessions

`GET /api/sessions?window_s=600` — auth: `Admin`. Response:

```json
[
  {
    "key": "a1b2c3d4",
    "ephemeral": false,
    "alias": "smart",
    "gateway": "gateway-a",
    "model": "model-pro",
    "first_ts": "2026-12-29T10:12:00Z",
    "last_ts": "2026-12-29T11:57:41Z",
    "requests": 12,
    "tokens": 8421,
    "agent_class": "scout"
  },
  {
    "key": "9f8e7d6c",
    "ephemeral": true,
    "alias": "fast",
    "gateway": "local-rig",
    "model": "model-small",
    "first_ts": "2026-12-29T11:55:00Z",
    "last_ts": "2026-12-29T11:55:03Z",
    "requests": 1,
    "tokens": 410,
    "agent_class": ""
  }
]
```

Timestamps are RFC3339 on the wire; the underlying
`router.SessionInfo` keeps unix seconds, and the api layer converts
(`api.SessionJSONFrom`, Appendix A.12).

`DELETE /api/sessions/{id}` — auth: `Admin` (audited). Response: `204`.

### B.8 Agent routing

`GET /api/routing` — auth: `Admin`. Response:

```json
{
  "resolvers": ["header_class", "header_tier", "token_class", "user_agent"],
  "class_default_alias": {"scout": "smart", "rework": "balanced", "verify": "balanced", "release": "fast"},
  "agent_registry": {"explore": "smart", "general": "balanced"}
}
```

`PUT /api/routing` — auth: `Admin` (audited). Request: the same shape;
response: `200` with the updated values.

`GET /api/routing/tokens` — auth: `Admin`. Response:

```json
[
  {"id": "scout", "class": "scout", "token_masked": "sk-…84e1"}
]
```

`POST /api/routing/tokens` — auth: `Admin` (audited). Request:

```json
{"id": "verify", "token_file": "/etc/llm-hub/keys/verify.token", "class": "verify"}
```

Response: `201` with
`{"id": "verify", "class": "verify", "token_masked": "sk-…c2d3"}`.
The response-only `token_masked` field is accepted and ignored on
write (§10.4).

`DELETE /api/routing/tokens/{id}` — auth: `Admin` (audited): `204`.

### B.9 Policy

`GET /api/policy` — auth: `Admin`. Response:

```json
{
  "external_enabled": true,
  "on_exhausted": "fallback",
  "budgets": [
    {"scope": "gateway-a", "daily_tokens": 2000000, "monthly_cost_usd": 50.0}
  ],
  "allow_classes": {"gateway-a": ["scout"]}
}
```

`PUT /api/policy` — auth: `Admin` (audited). Request: the same shape;
response: `200` with the updated values.

### B.10 Tool policy

`GET /api/toolpolicy` — auth: `Admin`. Response (the `tool_policy`
block; an absent block answers `200` with `null`):

```json
{
  "mode": "enforce",
  "on_blocked": "abort",
  "unknown_tool": "deny",
  "limits": {"per_request": 50, "per_session_hour": 500, "repeat_streak": 5},
  "rules": [
    {"scope": "gateway:gateway-a", "tools": ["*"], "action": "filter_request"},
    {"scope": "class:scout", "tools": ["tracker_*", "ssh_*", "browser_*"], "action": "deny"},
    {"scope": "*", "tools": ["delete*", "*delete", "rm*"], "action": "deny"}
  ]
}
```

`PUT /api/toolpolicy` — auth: `Admin` (audited). Request: the same
shape; response: `200` with the updated values.

### B.11 Statistics

`GET /api/stats?window=today` — auth: `Admin`. Response:

```json
{
  "window": {"name": "today", "from": "2026-12-29T00:00:00Z", "to": "2026-12-29T12:00:00Z"},
  "totals": {
    "requests": 1204,
    "errors": 31,
    "failovers": 7,
    "prompt_tokens": 1800000,
    "completion_tokens": 950000,
    "cost_usd": 14.2
  },
  "external": {"requests": 900, "tokens": 2400000, "cost_usd": 11.9, "share_pct": 74.8},
  "by_gateway": [
    {
      "gateway": "gateway-a",
      "requests": 600,
      "errors": 12,
      "tokens": 1500000,
      "tok_s_avg": 41.2,
      "ttft_ms_avg": 390.1,
      "cost_usd": 9.5,
      "external": true,
      "paid": true
    }
  ],
  "by_model": [
    {
      "model": "gateway-a/model-pro",
      "requests": 300,
      "errors": 4,
      "tokens": 900000,
      "tok_s_avg": 38.5,
      "ttft_ms_avg": 402.7,
      "cost_usd": 5.4
    }
  ],
  "by_class": [
    {"agent_class": "scout", "requests": 300, "tokens": 900000, "cost_usd": 5.2, "tok_s_avg": 38.5}
  ],
  "series": [
    {"ts": "2026-12-29T11:00:00Z", "requests": 45, "tokens": 120000, "tok_s": 40.1, "ttft_ms": 385.2}
  ]
}
```

`GET /api/stats/speeds` — auth: `Admin`. Response:

```json
{"models": [{"model": "gateway-a/model-pro", "tok_s": 41.5, "estimated": false}]}
```

`GET /api/stats/prices` — auth: `Admin`. Response:

```json
{
  "gateway-a/model-pro": {"in_per_m": 3.0, "out_per_m": 15.0, "cache_per_m": 0.3},
  "local-rig/model-small": {"in_per_m": 0.0, "out_per_m": 0.0, "cache_per_m": 0.0}
}
```

`PUT /api/stats/prices` — auth: `Admin` (audited). Request: the same
map shape; response: `200` with the updated map. This is the canonical
prices endpoint; `/api/settings` does not manage prices.

`POST /api/stats/reset` — auth: `Admin` (audited): `204`.

### B.12 Tool calls

`GET /api/toolcalls?window=week` — auth: `Admin`. Response:

```json
{
  "totals": {"calls": 5210, "blocked": 214},
  "by_tool": [{"tool": "read_file", "calls": 1200, "blocked": 0}],
  "by_model": [{"model": "gateway-a/model-pro", "calls": 2100, "blocked": 90}],
  "by_gateway": [{"gateway": "gateway-a", "calls": 2600, "blocked": 100}],
  "by_class": [{"agent_class": "scout", "calls": 2000, "blocked": 180}],
  "top": [{"tool": "read_file", "calls": 1200, "blocked": 0}],
  "blocks": [{"tool": "shell_exec", "count": 180, "rule": "class:scout", "reason": "deny"}]
}
```

### B.13 History (ring points)

`GET /api/history?window_s=600` — auth: `Admin`. Response: an array of
ring points — the same shape as `GET /api/monitor/history` (B.18). One
point:

```json
[
  {
    "ts": 1798766400,
    "models": [
      {"id": "gateway-a/model-pro", "inflight": 2, "active_sessions": 1, "tok_s_agg": 38.4}
    ],
    "gateways": [
      {"id": "gateway-a", "tok_s": 41.5, "ttft_ms": 380.2, "req_min": 6.0, "err_min": 0.5}
    ]
  }
]
```

Per-model series are exactly three: `inflight`, `active_sessions`,
`tok_s_agg`. Per-gateway series: `tok_s`, `ttft_ms`, `req_min`,
`err_min`.

### B.14 Relay status

`GET /api/relay/status` — auth: `Admin`. Response:

```json
{
  "enabled": true,
  "connected": true,
  "since": "2026-12-29T08:00:12Z",
  "url_masked": "wss://relay…invalid/tunnel"
}
```

`last_error` appears only when a connection error is recorded — absent
when no error (the Go tag is `omitempty`, §10.4).

### B.15 Provisioning QR payloads

`GET /api/qr/lan` — auth: `Admin`. Response (the LAN/direct profile):

```json
{"v": 1, "server": "https://192.0.2.10:8095", "token": "example-monitor-token"}
```

`GET /api/qr/relay` — auth: `Admin`. Response (the shared relay
profile, §11.5):

```json
{"v": 1, "relay": "https://relay.example.invalid", "token": "example-monitor-token", "header": "X-Hub-Relay"}
```

Field semantics: `relay` is the relay's HTTPS origin (derived from
`relay.url`: `wss://` → `https://`, same host and port, path dropped);
`server` is the hub's HTTPS origin as the admin's browser reached it —
`"https://" + r.Host` of the request that renders the QR page (§17.9
step 7), so the example value above is attainable from the §5.3
configuration; `token` is the
shared token (the monitor token value — the relay's
client-leg credential and the hub's monitor token are the same value,
§11.5); `header` is the client header name. These two endpoints are the
only ones that return a credential value in clear. An unknown `v` in a
scanned payload is a client-side error.

### B.16 Audit records

`GET /api/audit?limit=100` — auth: `Admin`. Response: newest first:

```json
[
  {
    "ts": "2026-12-29T12:34:56Z",
    "actor": "web",
    "ip": "192.0.2.7",
    "method": "PUT",
    "path": "/api/settings",
    "diff": {
      "health": {"before": {"probe_interval_s": 60}, "after": {"probe_interval_s": 120}}
    }
  },
  {
    "ts": "2026-12-29T12:30:01Z",
    "actor": "admin",
    "ip": "192.0.2.7",
    "method": "DELETE",
    "path": "/api/gateways/gateway-b",
    "diff": {"id": {"after": "gateway-b"}}
  }
]
```

`actor` is `"admin"` (admin-token requests) or `"web"` (session-cookie
requests) — never a token value. `/api/login`, `/api/logout` and
`POST /api/gateways/{id}/test` are not audited (§10.3).

### B.17 SSE hubs (event payloads)

`GET /api/events` — auth: the web session cookie (admin Bearer also
accepted). `GET /api/monitor/events` — auth: `Monitor`. Both stream the
same named events with a heartbeat comment every 2 s; a new client
beyond `limits.sse_clients_max` (both hubs combined) gets
`503 {"error": "sse_clients_max", "message": "..."}`. On (re)connect
the client re-reads the seed from `GET /api/history` (or
`/api/monitor/history`).

Wire format (text/event-stream):

```text
event: point
data: {"ts": 1798766400, "models": [{"id": "gateway-a/model-pro", "inflight": 2, "active_sessions": 1, "tok_s_agg": 38.4}], "gateways": [{"id": "gateway-a", "tok_s": 41.5, "ttft_ms": 380.2, "req_min": 6.0, "err_min": 0.5}]}

event: status
data: {"ts": 1798766402, "kind": "gateway", "target": "gateway-b", "status": "down"}

event: toolcall
data: {"ts": 1798766403, "gateway": "gateway-a", "model": "gateway-a/model-pro", "alias": "smart", "agent_class": "scout", "tool": "shell_exec", "blocked": true, "reason": "class:scout deny"}

: heartbeat
```

The `point` payload is exactly the B.13 point object; `status` is the
§8.3 transition; `toolcall` carries the blocked flag (§6.4). The
`switch` information reaches clients via `status` and route switches in
`/api/status`/`/api/monitor/state`.

### B.18 Monitor contract (`/api/monitor/*`)

`GET /api/monitor/state` — auth: `Monitor`. Response:

```json
{
  "server_time": "2026-12-29T12:00:00Z",
  "gateways": [
    {
      "id": "gateway-a",
      "name": "Gateway A",
      "kind": "openai",
      "status": "up",
      "paid": true,
      "external": true,
      "inflight": 2,
      "tok_s": 41.5,
      "ttft_ms": 380.2
    }
  ],
  "models": [
    {
      "id": "gateway-a/model-pro",
      "gateway": "gateway-a",
      "status": "up",
      "inflight": 2,
      "active_sessions": 1,
      "tok_s_agg": 38.4
    }
  ],
  "routes": [
    {"alias": "smart", "gateway": "gateway-a", "model": "model-pro", "reason": "affinity"}
  ],
  "switches": [
    {
      "ts": "2026-12-29T11:58:02Z",
      "alias": "smart",
      "from": "gateway-b/model-pro",
      "to": "gateway-a/model-pro",
      "reason": "failover"
    }
  ],
  "stats_brief": {
    "requests_today": 1204,
    "tokens_today": 2750000,
    "errors_today": 31,
    "external_share_pct": 74.8
  }
}
```

`GET /api/monitor/history?window_s=600` — auth: `Monitor`. Response: an
array of ring points, exactly the B.13 shape.

`GET /api/monitor/events` — auth: `Monitor`. The SSE stream of B.17.

`GET /api/monitor/version` — auth: `Monitor`. Response (404 with an
explanatory body when `monitor.apk_path` is not configured):

```json
{
  "version_code": 3,
  "version_name": "1.2.0",
  "sha256": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
  "size_bytes": 2048000
}
```

`GET /api/monitor/apk` — auth: `Monitor`. Response:
`application/octet-stream` body (the APK bytes); 404 when not
configured.

### B.19 `/v1` endpoints

`GET /v1/models` — auth: `None` when no token is configured at all, else
any proxy token or the admin token. Response (§6.1):

```json
{
  "object": "list",
  "data": [
    {"id": "gateway-a/model-pro", "object": "model", "owned_by": "gateway-a", "context_length": 1048576},
    {"id": "gateway-a/model-flash", "object": "model", "owned_by": "gateway-a", "context_length": 1048576},
    {"id": "gateway-a/model-flash-2", "object": "model", "owned_by": "gateway-a", "context_length": 131072},
    {"id": "gateway-b/model-pro", "object": "model", "owned_by": "gateway-b", "context_length": 524288},
    {"id": "gateway-b/model-flash", "object": "model", "owned_by": "gateway-b", "context_length": 524288},
    {"id": "gateway-b/model-flash-2-alt", "object": "model", "owned_by": "gateway-b"},
    {"id": "local-rig/model-small", "object": "model", "owned_by": "local-rig"},
    {"id": "smart", "object": "model", "owned_by": "llm-hub"},
    {"id": "balanced", "object": "model", "owned_by": "llm-hub"},
    {"id": "fast", "object": "model", "owned_by": "llm-hub"},
    {"id": "flash-2", "object": "model", "owned_by": "llm-hub"}
  ]
}
```

`POST /v1/chat/completions` — auth: same rule. Request: the
OpenAI-compatible chat body, proxied unmodified except by a
`filter_request` rule (§6.1). Response: the upstream answer proxied
as-is (SSE included). Rejections use the B.20 envelope.

### B.20 Error bodies

The `/api/*` envelope (and, for `/v1/*`, the same envelope with the
codes below):

```json
{"error": "unknown_model", "message": "model 'gateway-x/none' is not configured"}
```

```json
{"error": "malformed_request", "message": "body is not a valid chat request"}
```

```json
{"error": "invalid_credentials", "message": "wrong admin token"}
```

```json
{"error": "unauthorized", "message": "missing or wrong credential for this scope"}
```

```json
{"error": "csrf_rejected", "message": "mutation requires the session cookie, X-Hub-UI and a matching Origin"}
```

```json
{"error": "forbidden", "message": "credential not allowed from this address"}
```

```json
{"error": "tunnel_forbidden", "message": "path not allowed through the relay tunnel"}
```

```json
{"error": "not_found", "message": "unknown API path"}
```

```json
{"error": "body_too_large", "message": "request body exceeds the configured limit"}
```

```json
{"error": "saturated", "message": "all eligible gateways are saturated; retry later"}
```

```json
{"error": "budget_exhausted", "message": "gateway-a daily token budget exhausted"}
```

```json
{"error": "auth_throttled", "message": "too many failed authentication attempts"}
```

```json
{"error": "no_admin_token", "message": "no admin token configured; mutations are disabled"}
```

```json
{"error": "no_monitor_token", "message": "no monitor token configured; the monitor API is disabled"}
```

```json
{"error": "sse_clients_max", "message": "too many concurrent SSE clients"}
```

```json
{"error": "upstream_error", "message": "every eligible variant failed before the first token"}
```

```json
{"error": "relay_unauthorized", "message": "missing or wrong relay client credential"}
```

```json
{"error": "tunnel_down", "message": "the tunnel to this backend is down"}
```

```json
{"error": "relay_body_too_large", "message": "request body exceeds 64 KiB"}
```

```json
{"error": "method_not_allowed", "message": "mutations are not allowed on the monitor namespace"}
```

Status codes: 400 `malformed_request`; 401 `invalid_credentials`
(`/api/login`), `unauthorized` (wrong scope credential),
`relay_unauthorized` (relay client leg); 403 `csrf_rejected`,
`forbidden` (`admin_ips` and scope violations), `tunnel_forbidden`
(hub-side fixed whitelist); 404 `unknown_model`, `not_found`; 405
`method_not_allowed` (mutations under `/api/monitor/` on the relay,
§11.4); 413 `body_too_large`,
`relay_body_too_large`; 429 `saturated` (with `Retry-After: 1`),
`budget_exhausted` (NO `Retry-After`), `auth_throttled` (with
`Retry-After: limits.auth_throttle.retry_after_s`); 502
`upstream_error`; 503 `no_admin_token`, `no_monitor_token`,
`sse_clients_max`, `tunnel_down`.

### B.21 Tunnel frames (§11.3)

Each frame is one JSON text message on the WSS tunnel:

```json
{"type": "hello", "tunnel_token": "example-tunnel-token"}
```

```json
{"type": "welcome"}
```

```json
{"type": "ping"}
```

```json
{"type": "pong"}
```

```json
{"type": "http", "id": 7, "method": "GET", "path": "/api/monitor/state", "headers": {"Authorization": "Bearer example-monitor-token", "X-Hub-Client-Ip": "192.0.2.7"}, "body_b64": ""}
```

```json
{"type": "http_resp", "id": 7, "status": 200, "headers": {"Content-Type": "application/json"}}
```

```json
{"type": "body", "id": 7, "chunk_b64": "eyJzZXJ2ZXJfdGltZSI6IjIwMjYtMTItMjlUMTI6MDA6MDBaIn0="}
```

```json
{"type": "end", "id": 7}
```

The client header is stripped before the tunnel (it never appears in
`headers`); the monitor's `Authorization` is forwarded; frames for
unknown or already-finished `id`s are dropped.
