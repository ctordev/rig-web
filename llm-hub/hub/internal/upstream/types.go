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

// RigActive is the resolved active-model state of one rig gateway
// (owner decision 2026-12-30), cached by Discovery on the polling
// cadence. Resolved reports whether the state_url fetch succeeded on
// the last cycle: a resolved state carries the model the rig holds
// ("" when the engine holds none), an unresolved one (transport
// error, TLS failure, timeout or state_url not configured) sends the
// projection to the health-gated discovered-list fallback documented
// in ProjectActive.
type RigActive struct {
	Resolved  bool
	Model     string
	FetchedAt time.Time
	LastError string
}

// ProjectionFacts carries the health inputs of the active-only rig
// projection (owner decision 2026-12-30); the router supplies them
// (Router.GatewayProjectionFacts) under one lock.
type ProjectionFacts struct {
	// GatewayDown reports the gateway health status "down": the probes
	// keep failing, the engine is treated as down and the rig
	// projection lists zero models.
	GatewayDown bool
	// LastHealthy is the bare model id of the gateway model whose
	// probe succeeded most recently ("" when no probe of the gateway
	// ever succeeded): the model the fallback keeps when the
	// discovered list carries several models.
	LastHealthy string
}
