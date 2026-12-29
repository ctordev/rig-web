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
