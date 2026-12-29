package upstream

import (
	"sync"

	"llm-hub/internal/config"
)

// Manager holds the per-gateway client map (plan §3.2): one Client per
// gateway id, rebuilt wholesale on every config apply. Consumers
// (router, probes, discovery) decide which gateways participate; the
// map itself carries every gateway of the snapshot.
type Manager struct {
	mu      sync.RWMutex
	clients map[string]*Client
}

// NewManager returns a manager with an empty client map.
func NewManager() *Manager {
	return &Manager{clients: make(map[string]*Client)}
}

// Apply rebuilds the per-gateway client map from a config snapshot;
// keys maps gateway id → API key value (a gateway without an entry
// gets no Authorization header).
//
// Clients of gateways that left the snapshot — and clients replaced by
// a changed entry — are dropped and their idle connections closed.
func (m *Manager) Apply(gws []config.Gateway, keys map[string]string) {
	next := make(map[string]*Client, len(gws))
	for _, gw := range gws {
		next[gw.ID] = NewClient(gw, keys[gw.ID])
	}
	m.mu.Lock()
	previous := m.clients
	m.clients = next
	m.mu.Unlock()
	for _, c := range previous {
		c.closeIdle()
	}
}

// Client returns the client of a gateway by id; the boolean is false
// when the gateway is not in the current snapshot.
func (m *Manager) Client(id string) (*Client, bool) {
	m.mu.RLock()
	defer m.mu.RUnlock()
	c, ok := m.clients[id]
	return c, ok
}
