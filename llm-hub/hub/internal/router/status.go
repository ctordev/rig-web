// status.go — the read side (plan §17.6 step 6): Snapshot, Routes
// (current variant per alias), Switches (last 100 switch events),
// Sessions (the session listing with masked keys) and DropSession (the
// manual pin reset of §7.2).

package router

import (
	"errors"
	"sort"
	"strings"
	"time"

	"llm-hub/internal/events"
)

// errNoSession is returned by DropSession for an unknown key (the api
// layer maps it to 404; the fence defines no exported error for it).
var errNoSession = errors.New("no such session")

// Snapshot returns the router part of /api/status and
// /api/monitor/state (§10.4, §10.6): one row per configured gateway and
// one row per known model. TokSAgg stays zero (the api layer fills it
// from the latest ring point).
func (r *Router) Snapshot() Snapshot {
	r.mu.Lock()
	defer r.mu.Unlock()
	cfg := r.cfg.Snapshot()

	snap := Snapshot{
		Gateways: make([]GatewayStatus, 0, len(cfg.Gateways)),
	}
	for _, gw := range cfg.Gateways {
		gs := GatewayStatus{
			ID:       gw.ID,
			Name:     gw.Name,
			Kind:     gw.Kind,
			Status:   r.gwStatus(gw.ID),
			Inflight: r.inflightGw[gw.ID],
			Paid:     gw.Paid,
			External: gw.External,
		}
		if g, ok := r.gwHealth[gw.ID]; ok {
			gs.Reason = g.reason
		}
		snap.Gateways = append(snap.Gateways, gs)
	}

	models := r.knownModels()
	snap.Models = make([]ModelStatus, 0, len(models))
	for _, m := range models {
		gwID, _, _ := splitVariant(m)
		ms := ModelStatus{
			ID:             m,
			Gateway:        gwID,
			Status:         StatusUp,
			Inflight:       r.inflightModel[m],
			ActiveSessions: int64(len(r.modelSessions[m])), // distinct sessions, §9.2
		}
		if st, ok := r.modelHealth[m]; ok {
			ms.Status = st.status
		}
		snap.Models = append(snap.Models, ms)
	}
	return snap
}

// Routes returns the current variant per alias (aliases selected at
// least once), sorted by alias id.
func (r *Router) Routes() []RouteInfo {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make([]RouteInfo, 0, len(r.routes))
	for _, info := range r.routes {
		out = append(out, info)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Alias < out[j].Alias })
	return out
}

// Switches returns the last 100 route-switch events in chronological
// order (oldest first).
func (r *Router) Switches() []events.SwitchEvent {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make([]events.SwitchEvent, len(r.switches))
	copy(out, r.switches)
	return out
}

// Sessions returns the session rows of the window (§7.2, §10.4): pins
// and ephemeral rows whose last request is within windowS seconds
// (windowS ≤ 0 means no window), sorted by last activity (most recent
// first). Expired rows are pruned here. Keys are masked hash prefixes;
// no content leaves the router.
func (r *Router) Sessions(windowS int) []SessionInfo {
	r.mu.Lock()
	defer r.mu.Unlock()
	now := r.now()
	r.pruneSessions(now)

	out := make([]SessionInfo, 0, len(r.rows))
	for _, row := range r.rows {
		if windowS > 0 && now.Sub(row.lastTS) > time.Duration(windowS)*time.Second {
			continue
		}
		out = append(out, SessionInfo{
			Key:        MaskKey(row.key),
			Ephemeral:  row.ephemeral,
			Alias:      row.alias,
			Gateway:    row.gateway,
			Model:      row.model,
			FirstTS:    row.firstTS.Unix(),
			LastTS:     row.lastTS.Unix(),
			Requests:   row.requests,
			Tokens:     row.tokens,
			AgentClass: row.class,
		})
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].LastTS != out[j].LastTS {
			return out[i].LastTS > out[j].LastTS
		}
		return out[i].Key < out[j].Key
	})
	return out
}

// DropSession resets one session (the manual pin reset of §7.2,
// DELETE /api/sessions/{id}): the argument is the full key or its
// masked prefix (the id shown by Sessions). An unknown id is an error.
func (r *Router) DropSession(key string) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	if _, ok := r.rows[key]; ok {
		delete(r.rows, key)
		delete(r.classStash, key)
		return nil
	}
	if len(key) >= keyMaskLen {
		// Masked-prefix form: drop every row the prefix identifies
		// (sorted for determinism; sha256 prefixes do not collide in
		// practice).
		var matches []string
		for k := range r.rows {
			if strings.HasPrefix(k, key) {
				matches = append(matches, k)
			}
		}
		if len(matches) > 0 {
			sort.Strings(matches)
			for _, k := range matches {
				delete(r.rows, k)
				delete(r.classStash, k)
			}
			return nil
		}
	}
	return errNoSession
}
