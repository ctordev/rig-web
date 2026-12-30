// health.go — per-gateway and per-model health per the §8.3 transition
// table: probe failure/success streaks (fail_threshold /
// recover_threshold), the misconfigured mark, and the degraded window
// over real-request outcomes (5xx, 429, network errors; other 4xx
// ignored). Every transition publishes an events.StatusEvent; route
// changes publish events.SwitchEvent (recordRoute in router.go).

package router

import (
	"net/http"
	"time"

	"llm-hub/internal/config"
	"llm-hub/internal/events"
	"llm-hub/internal/upstream"
)

// gwState is the health state of one gateway.
type gwState struct {
	status     Status
	reason     string // misconfigured reason (§8.3, GatewayStatus.Reason)
	failStreak int    // consecutive probe failures
	okStreak   int    // consecutive probe successes
	outcomes   []outcome
	// outcomes are the real-request outcomes inside the degraded
	// window, chronological, pruned on every write and evaluation.
}

// modelState is the health state of one "gateway/model" variant. The
// degraded status is gateway-level only: ReportRealRequest carries no
// model identity (frozen fence, A.5).
type modelState struct {
	status     Status
	failStreak int
	okStreak   int
	// lastOKAt is when the last probe succeeded (owner decision
	// 2026-12-30: it feeds the active-only rig projection — the model
	// whose probe succeeded most recently is the one the fallback
	// keeps). Zero when no probe ever succeeded.
	lastOKAt time.Time
}

// outcome is one real-request result inside the degraded window.
type outcome struct {
	ts     time.Time
	failed bool
}

// ReportProbe implements HealthReporter (§8.3): one probe result for
// gateway/model. Probe successes drive the recover and degraded
// transitions (the transition table conditions them on probe success);
// failures drive the fail streaks. latencyMs is an unused parameter of
// the frozen interface: the `fastest` strategy is fed by the observed
// generation speed via ReportSpeed, never by probe latency.
func (r *Router) ReportProbe(gatewayID string, model string, ok bool, latencyMs float64) {
	r.mu.Lock()
	defer r.mu.Unlock()
	now := r.now()
	cfg := r.cfg.Snapshot()
	g := r.gwStateFor(gatewayID)
	variant := gatewayID + "/" + model
	m := r.modelStateFor(variant)

	if ok {
		g.failStreak, g.okStreak = 0, g.okStreak+1
		m.failStreak, m.okStreak = 0, m.okStreak+1
		// The active-only rig projection picks the model whose probe
		// succeeded most recently (owner decision 2026-12-30).
		m.lastOKAt = now
		// down → up after recover_threshold consecutive successes.
		if g.status == StatusDown && g.okStreak >= recoverThreshold(cfg) {
			r.setGwStatus(gatewayID, g, StatusUp, now)
		}
		// misconfigured → up: a successful probe means the gateway
		// works again (the config was fixed and reloaded).
		if g.status == StatusMisconfigured {
			g.reason = ""
			r.setGwStatus(gatewayID, g, StatusUp, now)
		}
		if m.status == StatusDown && m.okStreak >= recoverThreshold(cfg) {
			r.setModelStatus(variant, m, StatusUp, now)

		}
		// degraded transitions evaluate on probe success only (§8.3).
		if g.status == StatusUp || g.status == StatusDegraded {
			r.evalDegraded(gatewayID, g, cfg, now)
		}
		return
	}

	g.okStreak, g.failStreak = 0, g.failStreak+1
	m.okStreak, m.failStreak = 0, m.failStreak+1
	// any → down after fail_threshold consecutive probe failures. A
	// misconfigured gateway keeps its status (and reason): it is
	// already excluded from routing and the reason stays visible.
	if g.status != StatusMisconfigured && g.failStreak >= failThreshold(cfg) {
		r.setGwStatus(gatewayID, g, StatusDown, now)
	}
	if m.failStreak >= failThreshold(cfg) {
		r.setModelStatus(variant, m, StatusDown, now)
	}
}

// ReportRealRequest implements HealthReporter: one real-request outcome
// for the degraded window (§8.3). Failures are upstream 5xx, upstream
// 429 and network errors; other 4xx are ignored entirely (client-side
// errors say nothing about the gateway); 2xx/3xx record as successes.
// The outcomes are recorded here; the degraded transitions themselves
// evaluate on probe success (transition table).
func (r *Router) ReportRealRequest(gatewayID string, status int, networkErr bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	now := r.now()
	cfg := r.cfg.Snapshot()
	failed := networkErr ||
		status >= http.StatusInternalServerError ||
		status == http.StatusTooManyRequests
	if !failed && status >= 400 && status < 500 {
		return // other 4xx: ignored (§8.3)
	}
	g := r.gwStateFor(gatewayID)
	g.outcomes = append(g.outcomes, outcome{ts: now, failed: failed})
	r.pruneOutcomes(g, degradedWindow(cfg), now)
}

// ReportMisconfigured implements HealthReporter: config validation
// failed for this gateway (§8.3). The gateway is excluded from routing
// until a successful probe clears the mark.
func (r *Router) ReportMisconfigured(gatewayID string, reason string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	now := r.now()
	g := r.gwStateFor(gatewayID)
	g.reason = reason
	g.failStreak, g.okStreak = 0, 0
	if g.status != StatusMisconfigured {
		r.setGwStatus(gatewayID, g, StatusMisconfigured, now)
	}
}

// setGwStatus applies a gateway status transition; a change publishes
// the StatusEvent, a no-change publishes nothing.
func (r *Router) setGwStatus(gwID string, g *gwState, s Status, now time.Time) {
	if g.status == s {
		return
	}
	g.status = s
	r.emitStatus("gateway", gwID, s, now)
}

// setModelStatus applies a model status transition; a change publishes
// the StatusEvent, a no-change publishes nothing.
func (r *Router) setModelStatus(variant string, m *modelState, s Status, now time.Time) {
	if m.status == s {
		return
	}
	m.status = s
	r.emitStatus("model", variant, s, now)
}

// emitStatus publishes one StatusEvent (no-op without a publisher).
func (r *Router) emitStatus(kind, target string, s Status, now time.Time) {
	if r.pub == nil {
		return
	}
	r.pub.Status(events.StatusEvent{
		TS:     now.Unix(),
		Kind:   kind,
		Target: target,
		Status: string(s),
	})
}

// evalDegraded applies the degraded transitions (§8.3): the trailing
// window failure rate at/above degraded_error_rate_pct degrades, below
// the threshold recovers. An empty window is a rate below the threshold
// (the gateway leaves degraded). A non-positive threshold disables the
// degradation (defensive; the default is 25).
func (r *Router) evalDegraded(gwID string, g *gwState, cfg *config.Config, now time.Time) {
	threshold := cfg.Health.DegradedErrorRatePct
	if threshold <= 0 {
		return
	}
	fails, total := r.windowCounts(g, cfg, now)
	degraded := total > 0 && float64(fails)*100 >= threshold*float64(total)
	switch {
	case degraded && g.status == StatusUp:
		r.setGwStatus(gwID, g, StatusDegraded, now)
	case !degraded && g.status == StatusDegraded:
		r.setGwStatus(gwID, g, StatusUp, now)
	}
}

// windowCounts prunes the outcomes outside the degraded window and
// returns the failure count and the total inside it.
func (r *Router) windowCounts(g *gwState, cfg *config.Config, now time.Time) (fails, total int) {
	r.pruneOutcomes(g, degradedWindow(cfg), now)
	for _, o := range g.outcomes {
		total++
		if o.failed {
			fails++
		}
	}
	return fails, total
}

// pruneOutcomes drops the outcomes older than the window.
func (r *Router) pruneOutcomes(g *gwState, window time.Duration, now time.Time) {
	if len(g.outcomes) == 0 {
		return
	}
	cutoff := now.Add(-window)
	kept := g.outcomes[:0]
	for _, o := range g.outcomes {
		if o.ts.After(cutoff) {
			kept = append(kept, o)
		}
	}
	g.outcomes = kept
}

// degradedWindow returns the degraded window duration (default 300 s).
func degradedWindow(cfg *config.Config) time.Duration {
	if cfg.Health.DegradedWindowS <= 0 {
		return 300 * time.Second
	}
	return time.Duration(cfg.Health.DegradedWindowS * float64(time.Second))
}

// failThreshold returns the probe-failure threshold (minimum 1).
func failThreshold(cfg *config.Config) int {
	if cfg.Health.FailThreshold < 1 {
		return 1
	}
	return cfg.Health.FailThreshold
}

// recoverThreshold returns the probe-success threshold (minimum 1).
func recoverThreshold(cfg *config.Config) int {
	if cfg.Health.RecoverThreshold < 1 {
		return 1
	}
	return cfg.Health.RecoverThreshold
}

// gwStateFor returns (creating if needed) the gateway health state.
// Callers hold the lock.
func (r *Router) gwStateFor(gwID string) *gwState {
	if g, ok := r.gwHealth[gwID]; ok {
		return g
	}
	g := &gwState{status: StatusUp}
	r.gwHealth[gwID] = g
	return g
}

// modelStateFor returns (creating if needed) the model health state.
// Callers hold the lock.
func (r *Router) modelStateFor(variant string) *modelState {
	if m, ok := r.modelHealth[variant]; ok {
		return m
	}
	m := &modelState{status: StatusUp}
	r.modelHealth[variant] = m
	return m
}

// GatewayProjectionFacts returns the health facts of the active-only
// rig projection (owner decision 2026-12-30), read under one lock so
// the two fields never mix health generations:
//
//   - GatewayDown: the gateway health status is down — the probes keep
//     failing, the engine is treated as down and the rig projection
//     lists zero models. A gateway without health state is up (the
//     optimistic default of gwStatus), misconfigured stays misconfigured
//     (the reason is visible elsewhere; the projection does not gate
//     on it).
//   - LastHealthy: the bare model id of the gateway model whose probe
//     succeeded most recently ("" when no probe of the gateway ever
//     succeeded) — the model the fallback keeps when the discovered
//     list carries several models.
func (r *Router) GatewayProjectionFacts(gatewayID string) upstream.ProjectionFacts {
	r.mu.Lock()
	defer r.mu.Unlock()
	facts := upstream.ProjectionFacts{
		GatewayDown: r.gwStatus(gatewayID) == StatusDown,
	}
	var best time.Time
	for variant, m := range r.modelHealth {
		gwID, model, ok := splitVariant(variant)
		if !ok || gwID != gatewayID || m.lastOKAt.IsZero() || !m.lastOKAt.After(best) {
			continue
		}
		best = m.lastOKAt
		facts.LastHealthy = model
	}
	return facts
}
