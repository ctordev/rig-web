package upstream

import (
	"context"
	"sync"
	"time"

	"llm-hub/internal/config"
)

// Discovery polls GET /models of every enabled gateway and keeps the
// per-gateway cache (plan §8.1): the list of models with a fetched_at
// timestamp; on failure the last list is kept and marked stale with
// last_error. The cache feeds /v1/models, probe scheduling and the
// status endpoints.
type Discovery struct {
	m       *Manager
	cfg     config.Source
	refresh time.Duration

	// cycling serializes polling cycles: a cycle skipped while another
	// is in flight costs nothing — the running cycle reads the current
	// config snapshot anyway.
	cycling sync.Mutex

	mu    sync.RWMutex
	cache map[string]ModelList
}

// NewDiscovery creates a discovery bound to a client manager and a
// config source. refresh is the polling interval derived from
// health.models_refresh_s (§5.2); a non-positive value disables the
// background loop of Start (Refresh stays callable by hand).
func NewDiscovery(m *Manager, cfg config.Source, refresh time.Duration) *Discovery {
	return &Discovery{
		m:       m,
		cfg:     cfg,
		refresh: refresh,
		cache:   make(map[string]ModelList),
	}
}

// Start runs the polling loop (every refresh; every enabled gateway).
// The first cycle runs immediately so the cache is warm at startup;
// Start blocks until ctx is cancelled.
func (d *Discovery) Start(ctx context.Context) {
	d.Refresh(ctx)
	if d.refresh <= 0 {
		return
	}
	ticker := time.NewTicker(d.refresh)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			d.Refresh(ctx)
		}
	}
}

// Refresh runs one polling cycle immediately (used on config reload):
// every enabled gateway is polled; disabled gateways are never touched.
// If a cycle is still in flight, Refresh returns without polling.
func (d *Discovery) Refresh(ctx context.Context) {
	if !d.cycling.TryLock() {
		return
	}
	defer d.cycling.Unlock()

	snapshot := d.cfg.Snapshot()
	if snapshot == nil {
		return
	}
	known := make(map[string]struct{}, len(snapshot.Gateways))
	for _, gw := range snapshot.Gateways {
		known[gw.ID] = struct{}{}
		if !gw.Enabled {
			continue
		}
		client, ok := d.m.Client(gw.ID)
		if !ok {
			continue
		}
		models, err := client.ListModels(ctx)
		if err != nil {
			d.markStale(gw.ID, err)
			continue
		}
		d.store(gw.ID, models)
	}
	d.prune(known)
}

// List returns the cached ModelList of a gateway. The boolean is false
// when the gateway was never polled or has left the config. A failed
// first poll still yields an entry: empty Models with Stale and
// LastError set (§8.1 keeps the failure visible).
func (d *Discovery) List(gatewayID string) (ModelList, bool) {
	d.mu.RLock()
	defer d.mu.RUnlock()
	list, ok := d.cache[gatewayID]
	return list, ok
}

// store records a successful poll: the list with fetched_at, stale and
// last_error cleared.
func (d *Discovery) store(gatewayID string, models []ModelInfo) {
	d.mu.Lock()
	defer d.mu.Unlock()
	d.cache[gatewayID] = ModelList{
		Models:    models,
		FetchedAt: time.Now(),
		Stale:     false,
		LastError: "",
	}
}

// markStale keeps the last list of a gateway and records the failure
// (§8.1: the list survives, stale and last_error surface it).
func (d *Discovery) markStale(gatewayID string, err error) {
	d.mu.Lock()
	defer d.mu.Unlock()
	list := d.cache[gatewayID]
	list.Stale = true
	list.LastError = err.Error()
	d.cache[gatewayID] = list
}

// prune drops cache entries of gateways that left the config; entries
// of disabled gateways survive (their last list stays available until
// they are re-enabled or removed).
func (d *Discovery) prune(known map[string]struct{}) {
	d.mu.Lock()
	defer d.mu.Unlock()
	for id := range d.cache {
		if _, ok := known[id]; !ok {
			delete(d.cache, id)
		}
	}
}
