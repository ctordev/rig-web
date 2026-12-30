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
	// active caches the resolved state_url poll of the rig gateways
	// (owner decision 2026-12-30): one RigActive per rig gateway,
	// refreshed with every discovery cycle. Entries of gateways that
	// left the config are pruned with the model-list cache; a rig
	// gateway without state_url parks the zero value (no state).
	active map[string]RigActive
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
		active:  make(map[string]RigActive),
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
		} else {
			d.store(gw.ID, models)
		}
		// The rig state poll runs on the same cycle (owner decision
		// 2026-12-30): the active-only inventory reuses the existing
		// discovery cadence instead of adding a goroutine family. It
		// runs even when the /models poll just failed — the two
		// sources are independent.
		if gw.Kind == "rig" {
			d.pollActive(ctx, gw, client)
		}
	}
	d.prune(known)
}

// pollActive resolves the active model of one rig gateway (owner
// decision 2026-12-30) and caches the outcome. The state poll runs
// only when state_url is configured; without it the zero RigActive is
// parked and the projection falls back to the health-gated discovered
// list (ProjectActive).
func (d *Discovery) pollActive(ctx context.Context, gw config.Gateway, client *Client) {
	if gw.StateURL == "" {
		d.storeActive(gw.ID, RigActive{})
		return
	}
	model, err := client.ActiveModel(ctx)
	st := RigActive{Resolved: err == nil, Model: model, FetchedAt: time.Now()}
	if err != nil {
		st.LastError = err.Error()
	}
	d.storeActive(gw.ID, st)
}

// storeActive records the resolved state poll of one rig gateway.
func (d *Discovery) storeActive(gatewayID string, st RigActive) {
	d.mu.Lock()
	defer d.mu.Unlock()
	d.active[gatewayID] = st
}

// activeOf returns the cached state poll of one rig gateway. The
// boolean is false when the gateway was never polled or has left the
// config.
func (d *Discovery) activeOf(gatewayID string) (RigActive, bool) {
	d.mu.RLock()
	defer d.mu.RUnlock()
	st, ok := d.active[gatewayID]
	return st, ok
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
// they are re-enabled or removed). The active-model cache of the rig
// gateways prunes with it.
func (d *Discovery) prune(known map[string]struct{}) {
	d.mu.Lock()
	defer d.mu.Unlock()
	for id := range d.cache {
		if _, ok := known[id]; !ok {
			delete(d.cache, id)
		}
	}
	for id := range d.active {
		if _, ok := known[id]; !ok {
			delete(d.active, id)
		}
	}
}
