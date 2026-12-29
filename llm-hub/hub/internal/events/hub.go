// hub.go — the SSE hub pair (plan §10.5, Appendix A A.8): one
// subscriber list per scope (web, monitor) under one combined client
// cap, named-event streams (point, status, toolcall — Appendix B B.17)
// with a heartbeat comment every 2 s, and a non-blocking fan-out
// publisher that drops events for slow subscribers.

package events

import (
	"encoding/json"
	"io"
	"net/http"
	"sync"
	"sync/atomic"
	"time"
)

const (
	// heartbeatInterval is the SSE comment period (§10.5: every 2 s).
	heartbeatInterval = 2 * time.Second

	// sendBuffer is the per-subscriber queue depth. A subscriber that
	// falls sendBuffer frames behind is slow: the publisher drops the
	// event for it (the connection stays; the client re-seeds from
	// /api/history on the next reconnect, §10.5).
	sendBuffer = 64

	// sseClientsMaxBody is the B.20 error envelope of a connection
	// beyond the combined cap.
	sseClientsMaxBody = `{"error":"sse_clients_max","message":"too many concurrent SSE clients"}`
)

// subscriber is one connected SSE client of one scope.
type subscriber struct {
	// ch carries pre-marshaled SSE frames ("event: X\ndata: {...}\n\n").
	ch chan string
}

// Hub is the SSE hub pair (§10.5). Both scopes share one client cap:
// the combined subscriber count never exceeds maxClients, and a new
// connection beyond the cap answers 503 sse_clients_max.
type Hub struct {
	maxClients int

	mu      sync.Mutex
	web     map[*subscriber]struct{}
	monitor map[*subscriber]struct{}

	// drops counts the events dropped for slow subscribers (§10.5);
	// it is observability only and never gates anything.
	drops atomic.Int64
}

// NewHub constructs the hub pair (frozen signature, A.8). maxClients is
// the combined cap of both scopes; a non-positive value rejects every
// connection.
func NewHub(maxClients int) *Hub {
	if maxClients < 0 {
		maxClients = 0
	}
	return &Hub{
		maxClients: maxClients,
		web:        map[*subscriber]struct{}{},
		monitor:    map[*subscriber]struct{}{},
	}
}

// WebHandler serves the web-scope SSE stream (§10.5). The api layer
// calls it per request; the returned handler is stateless.
func (h *Hub) WebHandler() http.Handler { return h.stream(h.web) }

// MonitorHandler serves the monitor-scope SSE stream (§10.5).
func (h *Hub) MonitorHandler() http.Handler { return h.stream(h.monitor) }

// Publisher returns the fan-out publisher (A.8): non-blocking sends, a
// slow subscriber drops the event.
func (h *Hub) Publisher() Publisher { return &publisher{hub: h} }

// clients returns the current subscriber count of both scopes combined.
func (h *Hub) clients() int {
	h.mu.Lock()
	defer h.mu.Unlock()
	return len(h.web) + len(h.monitor)
}

// stream builds the SSE handler of one scope's subscriber set: cap
// check, subscribe, then the event loop until the request context is
// canceled or the connection breaks.
func (h *Hub) stream(set map[*subscriber]struct{}) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sub, ok := h.subscribe(set)
		if !ok {
			// Combined cap reached (§10.5): the B.20 envelope.
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusServiceUnavailable)
			_, _ = io.WriteString(w, sseClientsMaxBody)
			return
		}
		defer h.unsubscribe(set, sub)

		w.Header().Set("Content-Type", "text/event-stream")
		w.Header().Set("Cache-Control", "no-cache")
		w.Header().Set("Connection", "keep-alive")
		w.Header().Set("X-Accel-Buffering", "no")
		w.WriteHeader(http.StatusOK)
		flusher, _ := w.(http.Flusher)
		if flusher != nil {
			flusher.Flush()
		}

		ticker := time.NewTicker(heartbeatInterval)
		defer ticker.Stop()
		ctx := r.Context()
		for {
			select {
			case frame := <-sub.ch:
				if _, err := io.WriteString(w, frame); err != nil {
					return // the client is gone
				}
				if flusher != nil {
					flusher.Flush()
				}
			case <-ticker.C:
				if _, err := io.WriteString(w, ": heartbeat\n\n"); err != nil {
					return
				}
				if flusher != nil {
					flusher.Flush()
				}
			case <-ctx.Done():
				return // subscriptions close on context cancel (§10.5)
			}
		}
	})
}

// subscribe registers one subscriber unless the combined cap is reached.
func (h *Hub) subscribe(set map[*subscriber]struct{}) (*subscriber, bool) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if len(h.web)+len(h.monitor) >= h.maxClients {
		return nil, false
	}
	sub := &subscriber{ch: make(chan string, sendBuffer)}
	set[sub] = struct{}{}
	return sub, true
}

// unsubscribe removes one subscriber (idempotent).
func (h *Hub) unsubscribe(set map[*subscriber]struct{}, sub *subscriber) {
	h.mu.Lock()
	delete(set, sub)
	h.mu.Unlock()
}

// publish marshals one event and fans the SSE frame out to every
// subscriber of both scopes with a non-blocking send: a subscriber
// whose queue is full drops the event — the send never blocks the
// publisher (the proxy hot path must not wait on a slow client).
func (h *Hub) publish(name string, v any) {
	data, err := json.Marshal(v)
	if err != nil {
		return // the wire types always marshal; defensive only
	}
	frame := "event: " + name + "\ndata: " + string(data) + "\n\n"
	h.mu.Lock()
	defer h.mu.Unlock()
	for _, set := range []map[*subscriber]struct{}{h.web, h.monitor} {
		for sub := range set {
			select {
			case sub.ch <- frame:
			default:
				h.drops.Add(1) // slow subscriber: the event is dropped (§10.5)
			}
		}
	}
}

// publisher is the fan-out Publisher (A.8) of one hub. Switch events
// are not part of the wire: B.17 streams exactly point, status and
// toolcall, and route switches reach clients through the switches feed
// of /api/status and /api/monitor/state — Switch is accepted here and
// intentionally not placed on the streams.
type publisher struct{ hub *Hub }

func (p *publisher) Point(pt Point)            { p.hub.publish("point", pt) }
func (p *publisher) Status(ev StatusEvent)     { p.hub.publish("status", ev) }
func (p *publisher) Switch(SwitchEvent)        {} // not on the wire (B.17)
func (p *publisher) ToolCall(ev ToolCallEvent) { p.hub.publish("toolcall", ev) }
