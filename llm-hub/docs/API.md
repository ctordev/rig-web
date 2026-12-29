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
- A missing or wrong token answers `401 unauthorized`. Repeated failed
  attempts from one source are throttled: `429 auth_throttled` with a
  `Retry-After` header.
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
- `routes[].reason` is `affinity`, `strategy:<name>` or `failover`.
- `switches[].ts` is RFC3339; `from` is empty for the first switch of
  an alias.
- `stats_brief` covers the current local day.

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

Per-model series are exactly three: `inflight`, `active_sessions`,
`tok_s_agg`. Per-gateway series: `tok_s`, `ttft_ms`, `req_min`,
`err_min`.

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

## GET /api/monitor/apk

The monitor APK as an `application/octet-stream` body; `404
not_found` when `monitor.apk_path` is not configured or the file is
not readable. There is no upload endpoint: the file is placed by the
operator.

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
