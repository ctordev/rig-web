// Package probes holds the staggered probe scheduler with the daily
// token cap and the immediate gateway test (plan §8.2).
package probes

// ProbeResult is the outcome of POST /api/gateways/{id}/test.
type ProbeResult struct {
	OK        bool    `json:"ok"`
	LatencyMs float64 `json:"latency_ms"`
	Error     *string `json:"error"`
}
