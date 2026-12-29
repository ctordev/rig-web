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
