// status.go — GET /api/status (§10.4, B.6): the assembled state
// snapshot of the whole hub.

package api

import (
	"net/http"
	"runtime"
	"strings"
	"time"

	"llm-hub/internal/config"
	"llm-hub/internal/router"
	"llm-hub/internal/upstream"
	"llm-hub/internal/usage"
	"llm-hub/internal/version"
)

// statusResponse is the B.6 wire form.
type statusResponse struct {
	// Version is the version of the whole llm-hub subproject (the
	// llm-hub/VERSION stamp of the binary; owner directive
	// 2026-12-31); Commit is the short git hash, omitted on the wire
	// when the build carries no stamp.
	Version    string               `json:"version"`
	Commit     string               `json:"commit,omitempty"`
	ServerTime string               `json:"server_time"`
	Gateways   []statusGateway      `json:"gateways"`
	Models     []router.ModelStatus `json:"models"`
	Routes     []router.RouteInfo   `json:"routes"`
	Switches   []SwitchJSON         `json:"switches"`
	Runtime    statusRuntime        `json:"runtime"`
	Relay      statusRelaySummary   `json:"relay"`
}

// statusGateway is one gateway row of B.6.
type statusGateway struct {
	ID             string             `json:"id"`
	Name           string             `json:"name"`
	Kind           string             `json:"kind"`
	Status         router.Status      `json:"status"`
	Inflight       int64              `json:"inflight"`
	TokS           float64            `json:"tok_s"`
	TTFTMs         float64            `json:"ttft_ms"`
	Paid           bool               `json:"paid"`
	External       bool               `json:"external"`
	DiscoveryStale bool               `json:"discovery_stale"`
	Budget         usage.BudgetStatus `json:"budget"`
}

// statusRuntime is the runtime metrics block of B.6.
type statusRuntime struct {
	Goroutines    int     `json:"goroutines"`
	HeapBytes     uint64  `json:"heap_bytes"`
	GCPauseMsAvg  float64 `json:"gc_pause_ms_avg"`
	OverheadP50Ms float64 `json:"hub_overhead_ms_p50"`
	OverheadP99Ms float64 `json:"hub_overhead_ms_p99"`
}

// statusRelaySummary is the relay summary of B.6.
type statusRelaySummary struct {
	Enabled   bool `json:"enabled"`
	Connected bool `json:"connected"`
}

// handleStatus answers GET /api/status.
func (s *Server) handleStatus(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, s.assembleStatus())
}

// assembleStatus builds the B.6 body from the router snapshot, the
// usage speeds/budgets, the discovery staleness, the routes and
// switches, the latest ring point per model, the runtime metrics and
// the relay summary (§17.9 step 5).
func (s *Server) assembleStatus() statusResponse {
	now := time.Now()
	snapR := s.deps.Router.Snapshot()

	speeds := map[string]usage.GatewaySpeed{}
	for _, sp := range s.deps.Usage.GatewaySpeeds() {
		speeds[sp.Gateway] = sp
	}
	budgets := map[string]usage.BudgetStatus{}
	for _, b := range s.deps.Usage.Budgets() {
		budgets[b.Scope] = b
	}
	tokSAgg := s.latestTokSAgg()

	resp := statusResponse{
		Version:    version.Version,
		Commit:     version.Commit,
		ServerTime: now.Format(time.RFC3339),
		Gateways:   make([]statusGateway, 0, len(snapR.Gateways)),
		Models:     snapR.Models,
		// The routes block carries the resolved variant of every alias
		// (audit cycle 3, N132): the hidden-models listing filter drops
		// the rows whose model the gateway hides, exactly like the
		// Models rows above.
		Routes:   s.dropHiddenRoutes(s.deps.Router.Routes()),
		Switches: s.switchesJSON(),
		Relay:    statusRelaySummary{},
	}
	if resp.Models == nil {
		resp.Models = []router.ModelStatus{}
	}
	// The active-only inventory (owner decision 2026-12-30): the model
	// rows carry the same projection GET /v1/models serves, so the web
	// «Модели» section lists only the active rig models.
	resp.Models = s.projectActiveModels(resp.Models)
	for i := range resp.Models {
		resp.Models[i].TokSAgg = tokSAgg[resp.Models[i].ID]
	}

	for _, gw := range snapR.Gateways {
		row := statusGateway{
			ID:       gw.ID,
			Name:     gw.Name,
			Kind:     gw.Kind,
			Status:   gw.Status,
			Inflight: gw.Inflight,
			Paid:     gw.Paid,
			External: gw.External,
			// A gateway without a budget entry is unlimited (§7.5):
			// the wire carries the -1 remainders (B.6).
			Budget:         budgets[gw.ID],
			DiscoveryStale: s.discoveryStale(gw.ID),
		}
		if row.Budget.Scope == "" {
			row.Budget = usage.BudgetStatus{
				Scope:               gw.ID,
				DailyTokensLimit:    -1,
				MonthlyCostLimitUSD: -1,
			}
		}
		if sp, ok := speeds[gw.ID]; ok {
			row.TokS = sp.TokS
			row.TTFTMs = sp.TTFTMs
		}
		resp.Gateways = append(resp.Gateways, row)
	}

	// The runtime block is served from the short-lived cache (audit
	// cycle 3, N129): anonymous status polls must not trigger a
	// ReadMemStats stop-the-world pause per request.
	resp.Runtime = s.runtimeStats()
	st := s.deps.Relay.Status()
	resp.Relay.Enabled = st.Enabled
	resp.Relay.Connected = st.Connected
	return resp
}

// switchesJSON maps the router switch events through the wire DTO
// (§10.4: RFC3339 on the wire).
func (s *Server) switchesJSON() []SwitchJSON {
	events := s.deps.Router.Switches()
	out := make([]SwitchJSON, 0, len(events))
	for _, ev := range events {
		out = append(out, SwitchJSONFrom(ev))
	}
	return out
}

// latestTokSAgg returns the per-model aggregate generation speed of
// the latest ring point (§9.2, §17.9 step 5: the api layer fills
// ModelStatus.TokSAgg from the ring tail).
func (s *Server) latestTokSAgg() map[string]float64 {
	out := map[string]float64{}
	if s.deps.History == nil {
		return out
	}
	pts := s.deps.History.Points(0)
	if len(pts) == 0 {
		return out
	}
	last := pts[len(pts)-1]
	for _, m := range last.Models {
		out[m.ID] = m.TokSAgg
	}
	return out
}

// runtimeCacheTTL is the freshness window of the runtime metrics cache
// (audit cycle 3, N129): ReadMemStats briefly stops the world, so the
// anonymous status polls must not trigger one per request. Settings-
// based tuning is a future item; until then the value lives in the
// named constant (owner rule: constants that change behavior must be
// visible).
const runtimeCacheTTL = 5 * time.Second

// runtimeStats returns the runtime metrics block of B.6, cached for
// runtimeCacheTTL (audit cycle 3, N129): ReadMemStats briefly stops the
// world and the overhead percentiles feed every anonymous poll, so the
// whole block is recomputed at most once per window. The response shape
// is unchanged; the mutex serializes the (brief) recompute, so a poll
// burst triggers exactly one ReadMemStats per window.
func (s *Server) runtimeStats() statusRuntime {
	s.runtimeMu.Lock()
	defer s.runtimeMu.Unlock()
	now := time.Now()
	if now.Sub(s.runtimeAt) < runtimeCacheTTL {
		return s.runtimeCache
	}
	var ms runtime.MemStats
	runtime.ReadMemStats(&ms)
	overhead := s.deps.Proxy.Overhead()
	gcPauseAvg := 0.0
	if ms.NumGC > 0 {
		gcPauseAvg = float64(ms.PauseTotalNs) / float64(ms.NumGC) / 1e6
	}
	s.runtimeAt = now
	s.runtimeCache = statusRuntime{
		Goroutines:    runtime.NumGoroutine(),
		HeapBytes:     ms.HeapAlloc,
		GCPauseMsAvg:  gcPauseAvg,
		OverheadP50Ms: overhead.P50Ms,
		OverheadP99Ms: overhead.P99Ms,
	}
	return s.runtimeCache
}

// discoveryStale reports the §8.1 staleness flag of one gateway: the
// cached list exists and its last poll failed. A gateway never polled
// reports stale=false (no failed poll yet).
func (s *Server) discoveryStale(gwID string) bool {
	if s.deps.Discovery == nil {
		return false
	}
	ml, ok := s.deps.Discovery.List(gwID)
	return ok && ml.Stale
}

// projectActiveModels applies the active-only inventory (owner decision
// 2026-12-30) to the status model rows: a kind=rig gateway keeps
// exactly the models the active-only projection lists — the same
// projection GET /v1/models serves (upstream.Discovery.ProjectActive),
// so the two listings cannot drift apart. Every gateway kind also keeps
// only its rows minus the gateway's hidden_models (dropHiddenModels):
// a hidden model disappears from the dashboard exactly as it
// disappears from GET /v1/models. The enabled / external kill-switch /
// class rules stay untouched here: they never applied to the status
// rows.
func (s *Server) projectActiveModels(rows []router.ModelStatus) []router.ModelStatus {
	rows = s.dropHiddenModels(rows)
	snap := s.deps.Cfg.Snapshot()
	if snap == nil {
		return rows
	}
	// The projected bare model ids per rig gateway (an empty set lists
	// nothing).
	active := map[string]map[string]bool{}
	for i := range snap.Gateways {
		gw := &snap.Gateways[i]
		if gw.Kind != "rig" {
			continue
		}
		set := map[string]bool{}
		for _, m := range s.deps.Discovery.ProjectActive(*gw,
			s.deps.Router.GatewayProjectionFacts(gw.ID)) {
			set[m.ID] = true
		}
		active[gw.ID] = set
	}
	if len(active) == 0 {
		return rows
	}
	out := make([]router.ModelStatus, 0, len(rows))
	for _, row := range rows {
		if set, ok := active[row.Gateway]; ok &&
			!set[strings.TrimPrefix(row.ID, row.Gateway+"/")] {
			continue // the rig does not hold this model right now
		}
		out = append(out, row)
	}
	return out
}

// dropHiddenModels removes the rows whose model the gateway hides via
// its hidden_models list (owner decision 2026-12-30): the same listing
// filter GET /v1/models applies through upstream.ProjectActive, so the
// hub listings cannot drift apart. Hiding is a listing filter, NOT an
// admission rule — a hidden model keeps working when requested by its
// exact id. Both entry forms match (upstream.ModelHidden): the bare
// model id or the qualified «gateway/model» id. A gateway without a
// hidden list never hides; the no-configuration path returns the rows
// untouched (no allocation, no change).
func (s *Server) dropHiddenModels(rows []router.ModelStatus) []router.ModelStatus {
	snap := s.deps.Cfg.Snapshot()
	if snap == nil {
		return rows
	}
	byID := make(map[string]*config.Gateway, len(snap.Gateways))
	anyHidden := false
	for i := range snap.Gateways {
		gw := &snap.Gateways[i]
		byID[gw.ID] = gw
		if len(gw.HiddenModels) > 0 {
			anyHidden = true
		}
	}
	if !anyHidden {
		return rows
	}
	out := make([]router.ModelStatus, 0, len(rows))
	for _, row := range rows {
		if gw, ok := byID[row.Gateway]; ok &&
			upstream.ModelHidden(*gw, strings.TrimPrefix(row.ID, row.Gateway+"/")) {
			continue // hidden by hidden_models: gone from every listing
		}
		out = append(out, row)
	}
	return out
}

// dropHiddenRoutes removes the route rows whose resolved model the
// gateway hides via its hidden_models list (audit cycle 3, N132):
// RouteInfo.Model carries the variant an alias currently resolves to,
// refreshed on every routing decision — without this filter a hidden
// model an alias resolves to leaks to anonymous clients through the
// routes block of the two public reads (GET /api/status,
// GET /api/monitor/state) while the Models rows drop it. Same
// semantics as dropHiddenModels: hiding is a listing filter, NOT an
// admission rule — routing keeps working for hidden ids — and both
// entry forms match (upstream.ModelHidden). A gateway without a hidden
// list never hides; the no-configuration path returns the rows
// untouched (no allocation, no change).
func (s *Server) dropHiddenRoutes(rows []router.RouteInfo) []router.RouteInfo {
	snap := s.deps.Cfg.Snapshot()
	if snap == nil {
		return rows
	}
	byID := make(map[string]*config.Gateway, len(snap.Gateways))
	anyHidden := false
	for i := range snap.Gateways {
		gw := &snap.Gateways[i]
		byID[gw.ID] = gw
		if len(gw.HiddenModels) > 0 {
			anyHidden = true
		}
	}
	if !anyHidden {
		return rows
	}
	out := make([]router.RouteInfo, 0, len(rows))
	for _, row := range rows {
		if gw, ok := byID[row.Gateway]; ok &&
			upstream.ModelHidden(*gw, strings.TrimPrefix(row.Model, row.Gateway+"/")) {
			continue // hidden by hidden_models: gone from every listing
		}
		out = append(out, row)
	}
	return out
}
