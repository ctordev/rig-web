# llm-hub monitor API

The read-only contract of the Android monitor app (plan §10.6, §13).
This document is self-contained: the monitor builds against it alone,
without knowledge of the hub internals.

- Base URL: the hub's HTTPS origin (for example `https://192.0.2.10:8095`).
  Every endpoint below is served over TLS 1.2+ only.
- Every timestamp in a JSON body is RFC3339 (`2026-12-29T12:00:00Z`),
  except the ring points and the SSE events, which carry unix seconds
  in `ts`.
- The error envelope of every error response is
  `{"error": "<code>", "message": "<text>"}`.

## Authentication

Every monitor endpoint requires the monitor token as a bearer
credential:

```text
Authorization: Bearer <monitor token>
```

- The monitor contract is read-only: there are no accounts, no login
  and no cookies. A mutating method under `/api/monitor/` answers
  `405 method_not_allowed`.
- A missing or wrong token answers `401 unauthorized`; the failure is
  recorded against the per-source auth-throttle budget (plan §10.1).
  The `429 auth_throttled` block (with a `Retry-After` header) applies
  to the login and admin scopes only — the monitor reads are never
  blocked by the auth throttle (owner decision 2026-12-31).
- When the hub has no monitor token configured, the whole namespace
  answers `503 no_monitor_token` (fail-closed mode).
- The monitor token is provisioned once by scanning the provisioning QR
  (payloads below) and is stored encrypted on the device; it is never
  logged and never shown in clear.

## GET /api/monitor/state

The compact state snapshot of the hub: one row per configured gateway,
one row per known model, the current routes, the recent route switches
and the day brief.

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

Field notes:

- `status` is one of `up`, `degraded`, `down`, `misconfigured`.
- `gateways[].tok_s` and `models[].tok_s_agg` carry the live aggregate
  throughput semantics documented under
  `GET /api/monitor/history` (the current Δtokens/Δt rate smoothed with
  a time-aware EWMA τ=2 s, with the commit-driven windows as the
  fallback). They are the values the ring
  sampler LAST PUBLISHED: status reads never advance the rate windows —
  the card and the chart read from one source.
- `routes[].reason` is `affinity`, `strategy:<name>` or `failover`.
- `switches[].ts` is RFC3339; `from` is empty for the first switch of
  an alias.
- `stats_brief` covers the current local day.
- `version` and `commit` carry the llm-hub subproject version and the
  short git hash: `version` is always present (the `llm-hub/VERSION`
  stamp of the binary), `commit` is omitted when the build carries no
  git stamp — the kiosk connection header renders them (see the
  Version reporting section below).

## GET /api/monitor/history?window_s=600

The ring history for the charts: an array of points, oldest first.
`window_s` restricts the window in seconds; a missing or non-positive
value returns the whole ring.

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

Per-model series are three: `inflight`, `active_sessions`,
`tok_s_agg`, plus the optional `rig_tok_s` (present only on the model
row the rig currently serves — see the speed semantics below).
Per-gateway series: `tok_s`, `ttft_ms`, `req_min`,
`err_min`.

Speed semantics (owner decision 2026-12-31, calibration SPEED-CAL):
`tok_s_agg` is the model's CURRENT aggregate throughput — the sum of
the speeds of all parallel connections through the model, measured
live as Δestimated completion tokens / Δt over the latest read window
(~1 s). While a stream runs the estimate is CALIBRATED:
(content + tool-argument + reasoning chars) / 4 scaled by a per-model
coefficient learned from completed requests; calibration learns the
reported/estimated ratio per model with reasoning included on both
sides. The first accepted usage sample seeds it (one completed request
per model converges it), later samples blend with EMA α=0.3, samples
outside [0.5, 4.0] are ignored, and before any completion it is 1.0
(the exact upstream `usage` applies only at completion). The gateway
`tok_s` is the sum of its models'
live rates. The published rates are SMOOTHED (owner directive
2026-12-31, RATE-SMOOTH): the sampler folds every consumed window's
raw Δ/Δt rate into a time-aware EWMA (τ = 2 s — the blend weight
derives from Δt, so the 500 ms live ticks and the 2 s ring ticks
converge identically) and publishes the smoothed value, so a step
change ramps over ~5 s (≈3τ) instead of jumping and an idle model
decays exponentially toward 0. The first measured window seeds the
smoothed value directly: a restart mid-stream shows the measured rate
at once instead of ramping up from an artificial zero. Only the ring
sampler advances the Δ/Δt windows: the status and monitor reads report
the LAST PUBLISHED rates — the smoothed ones — the card and the chart
read from one source. A model or gateway without live
entries (for example right after a hub restart, before new traffic)
falls back to the commit-driven windows: the model's completion tokens
spread over its generation interval within a sliding ~10 s window, the
gateway's rolling mean of the completed requests' `tok_s` over 60 s.
`ttft_ms`, `req_min` and `err_min` stay commit-driven.

The gray rig line (owner directive 2026-12-31, batch T-M):
`rig_tok_s` is the rig-side answer rate of the model the rig currently
serves — the hub polls each enabled `kind: "rig"` gateway's
`state_url` (the existing `state_url`/`state_ca_file` pair, pinned CA)
at 1 s cadence, reads `strata.monitor.rates.answer_tok_s` (a 1 s mean
on the rig side), smooths it per gateway with an EWMA α=0.3 (RATE-SMOOTH:
the gray line calms consistently with the amber publish-side smoothing),
holds the
last value between polls and drops it after 5 s without a valid sample
(engine down, still loading, or the rig unreachable). The value joins
the model row by exact `gateway/model` key match — alias ids never
join — and the field is simply ABSENT (never 0) on every other row:
the web draws a gap. A gateway without `state_url` contributes nothing.

## GET /api/monitor/events

The server-sent events stream of the live state. The stream sends the
named events below with a heartbeat comment every 2 s; on (re)connect
re-read the seed from `GET /api/monitor/history`. More than
`limits.sse_clients_max` concurrent clients (both hubs combined)
answers `503 sse_clients_max`.

```text
event: point
data: {"ts": 1798766400, "models": [{"id": "gateway-a/model-pro", "inflight": 2, "active_sessions": 1, "tok_s_agg": 38.4}], "gateways": [{"id": "gateway-a", "tok_s": 41.5, "ttft_ms": 380.2, "req_min": 6.0, "err_min": 0.5}]}

event: status
data: {"ts": 1798766402, "kind": "gateway", "target": "gateway-b", "status": "down"}

event: toolcall
data: {"ts": 1798766403, "gateway": "gateway-a", "model": "gateway-a/model-pro", "alias": "smart", "agent_class": "scout", "tool": "shell_exec", "blocked": true, "reason": "class:scout deny"}

: heartbeat
```

- `point` — a new ring point; the payload is exactly the history point
  object above.
- `status` — a health transition; `kind` is `gateway` or `model`,
  `target` the gateway id or `gateway/model`, `status` one of `up`,
  `degraded`, `down`, `misconfigured`.
- `toolcall` — one observed tool call; `blocked` carries the policy
  verdict and `reason` the rule that blocked it (absent when allowed).

## GET /api/monitor/version

The self-update manifest of the monitor APK. When
`monitor.apk_path` is not configured — or the configured file is not
readable — the endpoint answers `404 not_found` with an explanatory
body.

```json
{
  "version_code": 3,
  "version_name": "1.2.0",
  "sha256": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
  "size_bytes": 2048000
}
```

The app verifies the manifest `sha256` against the downloaded bytes and
installs only if the hash matches AND the APK signing certificate
equals the installed app's signing certificate.

`version_name` carries the hub binary's embedded subproject version
(the `llm-hub/VERSION` stamp), not the sidecar's `version_name` — the
sidecar field is informational only; `version_code` stays the sidecar
value.

## GET /api/monitor/apk

The monitor APK as an `application/octet-stream` body; `404
not_found` when `monitor.apk_path` is not configured or the file is
not readable. There is no upload endpoint: the file is placed by the
operator.

## GET /api/toolcalls (web API)

Not part of the monitor contract: the toolcall statistics endpoint of the
hub web API, admin-scoped (the web UI consumes it; the Android monitor
never calls it). Documented here because it shares the stats window
parameters of plan §9.3.

`GET /api/toolcalls?window=today|yesterday|week|month|all&from=&to=`

- `window` selects the named window (a missing name means `today`).
- `from`/`to` are RFC3339 bounds applied AFTER the named window; the
  covered range is half-open `[from, to)`. A `from` after `to`, or a
  malformed timestamp, answers `400 malformed_request` — the same
  window contract as `/api/stats`.
- Toolcall statistics count real records only (no probe inclusion).

## POST /api/sessions/revoke (web API)

Not part of the monitor contract: the web session revocation endpoint of
the hub web API (plan §10.2), admin-scoped — the `hub_session` cookie
through the full §10.2 mutation triple, or the admin Bearer token. It
revokes every persisted web session except the caller's own (a Bearer
caller carries no session, so every web session goes); the caller's own
session survives and the endpoint answers `204 No Content`. With
`session_ttl_s = 0` (no forced expiry) it is the only admin kill switch
for a stolen cookie — rotating the admin token does not kill existing
sessions.

## Version reporting

The whole llm-hub subproject carries ONE version — `llm-hub/VERSION`
(semver) — stamped into the binary at build time together with the
short git commit. Where it surfaces:

- `GET /api/status` — the management read of plan §10.4 (outside the
  monitor contract) carries `version` (string, always: the subproject
  version from `llm-hub/VERSION`) and `commit` (string, optional —
  omitted when the build carries no git stamp).
- `GET /api/monitor/state` carries the same two fields (see its field
  notes); the kiosk connection header renders them.
- The binary accepts `-version`: it prints
  `llm-hub <version> (<commit>|no-commit)` and exits; it also logs one
  startup line carrying version + commit.

## Provisioning QR payloads

The hub renders the provisioning QRs in its web settings; the payloads
are versioned envelopes. One payload serves both kiosk types; each app
takes the fields it needs. An unknown `v` in a scanned payload is a
client-side error.

LAN (direct) profile — `server` is the hub's HTTPS origin as the
admin's browser reached it:

```json
{"v": 1, "server": "https://192.0.2.10:8095", "token": "example-monitor-token"}
```

Relay profile — `relay` is the relay's HTTPS origin (derived from the
tunnel URL: same host and port, path dropped), `token` is the shared
token (the relay's client-leg credential and the hub's monitor token
are the same value), `header` is the client header name the app sends
on relay-origin requests only:

```json
{"v": 1, "relay": "https://relay.example.invalid", "token": "example-monitor-token", "header": "X-Hub-Relay"}
```

## Error bodies

The monitor can receive these error codes (the envelope is always
`{"error": "...", "message": "..."}`):

```json
{"error": "unauthorized", "message": "missing or wrong credential for this scope"}
```

```json
{"error": "invalid_credentials", "message": "wrong admin token"}
```

```json
{"error": "no_monitor_token", "message": "no monitor token configured; the monitor API is disabled"}
```

```json
{"error": "not_found", "message": "unknown API path"}
```

```json
{"error": "method_not_allowed", "message": "mutations are not allowed on the monitor namespace"}
```

```json
{"error": "auth_throttled", "message": "too many failed authentication attempts"}
```

```json
{"error": "body_too_large", "message": "request body exceeds the configured limit"}
```

```json
{"error": "sse_clients_max", "message": "too many concurrent SSE clients"}
```

```json
{"error": "forbidden", "message": "credential not allowed from this address"}
```

Status codes: 401 `unauthorized` (and `invalid_credentials` on the web
login surface); 403 `forbidden`; 404 `not_found`; 405
`method_not_allowed`; 413 `body_too_large`; 429 `auth_throttled` (with
`Retry-After`); 503 `no_monitor_token`, `sse_clients_max`.
