// stats.go — the statistics endpoints (§10.4, B.11, B.12): totals and
// series, speeds, prices, the journal reset and the toolcall stats.
// Prices are the canonical endpoint for the prices map; /api/settings
// manages nothing else (§10.4).

package api

import (
	"net/http"

	"llm-hub/internal/config"
	"llm-hub/internal/usage"
)

// handleStats answers GET /api/stats?window=&from=&to=&include_probes
// with the §9.3 totals, series and breakdowns.
func (s *Server) handleStats(w http.ResponseWriter, r *http.Request) {
	q := usage.StatsQuery{
		Window:        r.URL.Query().Get("window"),
		From:          r.URL.Query().Get("from"),
		To:            r.URL.Query().Get("to"),
		IncludeProbes: r.URL.Query().Get("include_probes") == "true",
	}
	res, err := s.deps.Usage.Stats(q)
	if err != nil {
		writeErrorf(w, http.StatusBadRequest, "malformed_request", "%v", err)
		return
	}
	writeJSON(w, http.StatusOK, res)
}

// speedsResponse is the B.11 envelope of GET /api/stats/speeds.
type speedsResponse struct {
	Models []usage.ModelSpeed `json:"models"`
}

// handleStatsSpeeds answers GET /api/stats/speeds: the current
// per-model generation speeds.
func (s *Server) handleStatsSpeeds(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, speedsResponse{Models: s.deps.Usage.Speeds()})
}

// handleGetPrices answers GET /api/stats/prices with the prices map
// (empty map when unset).
func (s *Server) handleGetPrices(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, s.deps.Usage.Prices())
}

// handlePutPrices answers PUT /api/stats/prices: the same map shape
// replaces the prices (config file + journal table, audited).
func (s *Server) handlePutPrices(w http.ResponseWriter, r *http.Request) {
	var req map[string]config.Price
	if err := decodeJSONBody(r, &req); err != nil {
		respondError(w, err)
		return
	}
	if req == nil {
		req = map[string]config.Price{}
	}
	snap := s.deps.Cfg.Snapshot()
	before := snap.Prices
	if he := s.mutate(r, func(next *config.Config) {
		next.Prices = req
	}); he != nil {
		respondError(w, he)
		return
	}
	// The journal keeps its own copy of the price table for the cost
	// math (§9): sync it with the written config.
	if err := s.deps.Usage.SetPrices(req); err != nil {
		writeError(w, http.StatusInternalServerError, "internal", "price store update failed")
		return
	}
	s.audit(r, configDiff(before, req))
	writeJSON(w, http.StatusOK, req)
}

// handleStatsReset answers POST /api/stats/reset: empties the request
// rows, the aggregates, the windows and the ring (prices, the audit
// trail and the service counters survive — §9.1). Audited with the
// affected scope.
func (s *Server) handleStatsReset(w http.ResponseWriter, r *http.Request) {
	if err := s.deps.Usage.Reset(); err != nil {
		writeError(w, http.StatusInternalServerError, "internal", "stats reset failed")
		return
	}
	s.audit(r, idDiff("stats"))
	w.WriteHeader(http.StatusNoContent)
}

// handleToolCalls answers GET /api/toolcalls?window= with the §9.3
// toolcall statistics.
func (s *Server) handleToolCalls(w http.ResponseWriter, r *http.Request) {
	window := r.URL.Query().Get("window")
	res, err := s.deps.Usage.ToolCallStats(window)
	if err != nil {
		writeErrorf(w, http.StatusBadRequest, "malformed_request", "%v", err)
		return
	}
	writeJSON(w, http.StatusOK, res)
}
