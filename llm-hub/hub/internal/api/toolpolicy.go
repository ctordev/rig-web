// toolpolicy.go — the toolcall policy (§10.4, B.10): GET answers the
// tool_policy block (a 200 with `null` when the block is absent — the
// feature is off); PUT replaces the block (a JSON null body turns the
// feature off).

package api

import (
	"net/http"

	"llm-hub/internal/config"
)

// toolPolicyDiffWrap names the audited block for the diff helpers.
type toolPolicyDiffWrap struct {
	ToolPolicy *config.ToolPolicy `json:"tool_policy"`
}

// handleGetToolPolicy answers GET /api/toolpolicy.
func (s *Server) handleGetToolPolicy(w http.ResponseWriter, _ *http.Request) {
	snap := s.deps.Cfg.Snapshot()
	writeJSON(w, http.StatusOK, snap.ToolPolicy)
}

// handlePutToolPolicy answers PUT /api/toolpolicy: the block replaces
// the stored one (audited); a JSON null body stores null (off).
func (s *Server) handlePutToolPolicy(w http.ResponseWriter, r *http.Request) {
	var req *config.ToolPolicy
	if err := decodeJSONBody(r, &req); err != nil {
		respondError(w, err)
		return
	}
	snap := s.deps.Cfg.Snapshot()
	before := snap.ToolPolicy
	if he := s.mutate(r, func(next *config.Config) {
		next.ToolPolicy = req
	}); he != nil {
		respondError(w, he)
		return
	}
	s.audit(r, configDiff(toolPolicyDiffWrap{before}, toolPolicyDiffWrap{req}))
	writeJSON(w, http.StatusOK, req)
}
