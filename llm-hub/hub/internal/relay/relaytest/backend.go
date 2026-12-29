// backend.go — the registered fake backends and their request
// recording (§11.8): every request a backend received (after
// client-header stripping) is recorded for the isolation and header
// asserts of the e2e gate.

package relaytest

import (
	"net/http"
	"sync"
)

// Backend is one registered tunnel backend (a fake hub) owning a
// namespace.
type Backend struct {
	Namespace   string       // path prefix, e.g. "/api/monitor/"
	TunnelToken string       // the tunnel token this backend accepts
	Handler     http.Handler // the fake backend's router
}

// SeenRequest records what a backend received (after client-header
// stripping) — for isolation and header asserts.
type SeenRequest struct {
	Method string
	Path   string
	Header http.Header
}

// recordedBackend is one Backend plus its request recording.
type recordedBackend struct {
	Backend
	mu   sync.Mutex
	seen []SeenRequest
}

// record appends one forwarded request (the frame headers as the
// backend's client receives them).
func (b *recordedBackend) record(s SeenRequest) {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.seen = append(b.seen, s)
}

// requests returns a deep copy of the recording.
func (b *recordedBackend) requests() []SeenRequest {
	b.mu.Lock()
	defer b.mu.Unlock()
	out := make([]SeenRequest, len(b.seen))
	for i, s := range b.seen {
		out[i] = SeenRequest{Method: s.Method, Path: s.Path, Header: s.Header.Clone()}
	}
	return out
}
