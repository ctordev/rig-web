// stats.go — the statistics endpoints (§10.4, B.11, B.12): totals and
// series, session aggregates, speeds, prices, the journal reset and the
// toolcall stats. Prices are the canonical endpoint for the prices map;
// /api/settings manages nothing else (§10.4).

package api

import (
	"net/http"

	"llm-hub/internal/config"
	"llm-hub/internal/usage"
)

// statsQuery reads the §9.3 window query parameters shared by the
// stats endpoints (window/from/to/include_probes).
func statsQuery(r *http.Request) usage.StatsQuery {
	return usage.StatsQuery{
		Window:        r.URL.Query().Get("window"),
		From:          r.URL.Query().Get("from"),
		To:            r.URL.Query().Get("to"),
		IncludeProbes: r.URL.Query().Get("include_probes") == "true",
	}
}

// handleStats answers GET /api/stats?window=&from=&to=&include_probes
// with the §9.3 totals, series and breakdowns.
func (s *Server) handleStats(w http.ResponseWriter, r *http.Request) {
	res, err := s.deps.Usage.Stats(statsQuery(r))
	if err != nil {
		writeErrorf(w, http.StatusBadRequest, "malformed_request", "%v", err)
		return
	}
	writeJSON(w, http.StatusOK, res)
}

// handleStatsSessions answers
// GET /api/stats/sessions?window=&from=&to=&include_probes with the
// §9.1 session aggregates: the top dialogs of the window — requests,
// tokens and cost per masked hash prefix, no content. The body is the
// journal method's own JSON shape (the A.3-sanctioned SessionAggregate
// envelope); an empty window answers [] (never null).
func (s *Server) handleStatsSessions(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, s.deps.Usage.SessionAggregates(statsQuery(r)))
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
// replaces the prices (config file — the config snapshot is the source
// of truth; prices have no table of their own — audited).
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
	// The journal keeps an in-memory copy of the price map for the
	// cost math (§9); prices have no table of their own — the config
	// snapshot is the source of truth — so sync the map with the
	// written config.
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

// handleToolCalls answers GET /api/toolcalls?window=&from=&to= with the
// §9.3 toolcall statistics: the same window parameters as /api/stats
// (the RFC3339 from/to bounds apply after the named window; invalid
// bounds answer 400 through the resolveWindow error path).
func (s *Server) handleToolCalls(w http.ResponseWriter, r *http.Request) {
	res, err := s.deps.Usage.ToolCallStats(statsQuery(r))
	if err != nil {
		writeErrorf(w, http.StatusBadRequest, "malformed_request", "%v", err)
		return
	}
	writeJSON(w, http.StatusOK, res)
}
