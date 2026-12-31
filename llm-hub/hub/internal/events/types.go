// Package events holds the wire types of the live event streams and
// the SSE hub contracts (plan §9.2, §10.5). The types are shared by
// usage (ring), router, proxy and api; the implementation (hub) is
// batch 3B.
package events

// Point is one ring sample (§9.2) — the wire format of /api/history,
// /api/monitor/history and the SSE "point" event. Per-model series are
// exactly three (§2): inflight, active_sessions, tok_s_agg; RigTokS is
// an optional fourth field carried only for the model row the rig
// currently serves (T-M gray line).
type Point struct {
	TS       int64           `json:"ts"` // unix seconds
	Models   []ModelValues   `json:"models"`
	Gateways []GatewayValues `json:"gateways"`
}

// ModelValues carries the per-model series.
type ModelValues struct {
	ID             string  `json:"id"` // "gateway/model"
	Inflight       int64   `json:"inflight"`
	ActiveSessions int64   `json:"active_sessions"`
	TokSAgg        float64 `json:"tok_s_agg"`
	// RigTokS is the rig-side answer rate of the model the rig
	// currently serves (T-M gray line, owner directive 2026-12-31):
	// the EWMA-smoothed strata.monitor.rates.answer_tok_s of the
	// rig-web /api/state snapshot, merged ONLY into the row whose
	// "gateway/model" key matches the rig's loaded model exactly.
	// A POINTER because absent means unknown, never zero: nil (field
	// omitted) when the rig is down, still loading, the gateway has no
	// state_url or the sample expired — the web draws a gap; a reported
	// 0 (a loaded but idle engine) is published as 0. Old consumers
	// ignore the key (they read fields by name), so no wire break.
	RigTokS *float64 `json:"rig_tok_s,omitempty"`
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
