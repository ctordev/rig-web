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
