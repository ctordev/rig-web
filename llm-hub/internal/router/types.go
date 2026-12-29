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
