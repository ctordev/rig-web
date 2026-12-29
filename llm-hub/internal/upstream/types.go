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
