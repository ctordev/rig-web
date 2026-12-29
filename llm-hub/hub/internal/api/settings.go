// settings.go — the settings endpoint (§10.4, B.5): reads and writes
// ONLY the health and limits blocks ("this endpoint manages nothing
// else"). Prices live at /api/stats/prices; everything else is file-
// managed.

package api

import (
	"net/http"

	"llm-hub/internal/config"
)

// settingsJSON is the B.5 wire form: the health and limits blocks.
type settingsJSON struct {
	Health config.Health `json:"health"`
	Limits config.Limits `json:"limits"`
}

// handleGetSettings answers GET /api/settings.
func (s *Server) handleGetSettings(w http.ResponseWriter, _ *http.Request) {
	snap := s.deps.Cfg.Snapshot()
	writeJSON(w, http.StatusOK, settingsJSON{Health: snap.Health, Limits: snap.Limits})
}

// handlePutSettings answers PUT /api/settings: the request carries the
// same shape; both blocks are replaced wholesale, validated, written
// atomically, reloaded and audited with the narrowed before/after diff
// (B.16).
func (s *Server) handlePutSettings(w http.ResponseWriter, r *http.Request) {
	var req settingsJSON
	if err := decodeJSONBody(r, &req); err != nil {
		respondError(w, err)
		return
	}
	snap := s.deps.Cfg.Snapshot()
	before := settingsJSON{Health: snap.Health, Limits: snap.Limits}
	if he := s.mutate(r, func(next *config.Config) {
		next.Health = req.Health
		next.Limits = req.Limits
	}); he != nil {
		respondError(w, he)
		return
	}
	after := settingsJSON{
		Health: s.deps.Cfg.Snapshot().Health,
		Limits: s.deps.Cfg.Snapshot().Limits,
	}
	s.audit(r, configDiff(before, after))
	writeJSON(w, http.StatusOK, after)
}
