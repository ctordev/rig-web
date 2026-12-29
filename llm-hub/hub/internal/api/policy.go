// policy.go — the paid/external policy (§10.4, B.9): the policy block
// round-trips verbatim through the §17.9 step-4 cycle.

package api

import (
	"net/http"

	"llm-hub/internal/config"
)

// handleGetPolicy answers GET /api/policy.
func (s *Server) handleGetPolicy(w http.ResponseWriter, _ *http.Request) {
	snap := s.deps.Cfg.Snapshot()
	writeJSON(w, http.StatusOK, snap.Policy)
}

// handlePutPolicy answers PUT /api/policy: the same shape replaces the
// block wholesale (audited). Budget scopes and allow_classes keys
// referencing unknown gateways fail validation — nothing is written.
func (s *Server) handlePutPolicy(w http.ResponseWriter, r *http.Request) {
	var req config.Policy
	if err := decodeJSONBody(r, &req); err != nil {
		respondError(w, err)
		return
	}
	snap := s.deps.Cfg.Snapshot()
	before := snap.Policy
	if he := s.mutate(r, func(next *config.Config) {
		next.Policy = req
	}); he != nil {
		respondError(w, he)
		return
	}
	s.audit(r, configDiff(before, req))
	writeJSON(w, http.StatusOK, req)
}
