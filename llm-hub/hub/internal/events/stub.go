package events

// stub.go — the batch-0 placeholder replaced by batch 3B (hub.go).
// The signatures are frozen: the implementing batch keeps them, so the
// composition root never changes.

import "net/http"

// Hub is the SSE hub pair (§10.5).
type Hub struct{}

// NewHub constructs the hub pair. Stub: no subscribers, 503 streams.
func NewHub(maxClients int) *Hub { return &Hub{} }

// WebHandler serves the web-scope SSE stream (§10.5).
func (h *Hub) WebHandler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusServiceUnavailable)
	})
}

// MonitorHandler serves the monitor-scope SSE stream (§10.5).
func (h *Hub) MonitorHandler() http.Handler { return h.WebHandler() }

// Publisher returns the event publisher. Stub: a no-op.
func (h *Hub) Publisher() Publisher { return nopPublisher{} }

type nopPublisher struct{}

func (nopPublisher) Point(Point)            {}
func (nopPublisher) Status(StatusEvent)     {}
func (nopPublisher) Switch(SwitchEvent)     {}
func (nopPublisher) ToolCall(ToolCallEvent) {}
