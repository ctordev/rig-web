// history.go — the ring seed endpoints (§10.4, B.13): GET /api/history
// for the web and GET /api/monitor/history for the monitor — the same
// points array through Deps.History (the usage journal ring).

package api

import (
	"net/http"

	"llm-hub/internal/events"
)

// handleHistory answers GET /api/history?window_s=.
func (s *Server) handleHistory(w http.ResponseWriter, r *http.Request) {
	s.writeHistory(w, r)
}

// handleMonitorHistory answers GET /api/monitor/history?window_s=.
func (s *Server) handleMonitorHistory(w http.ResponseWriter, r *http.Request) {
	s.writeHistory(w, r)
}

// writeHistory serves both history endpoints: a missing or non-positive
// window_s returns the whole ring (§9.2).
func (s *Server) writeHistory(w http.ResponseWriter, r *http.Request) {
	windowS, bad := queryInt(r, "window_s")
	if bad {
		writeError(w, http.StatusBadRequest, "malformed_request", "window_s must be an integer")
		return
	}
	var pts []events.Point
	if s.deps.History != nil {
		pts = s.deps.History.Points(windowS)
	}
	if pts == nil {
		pts = []events.Point{}
	}
	writeJSON(w, http.StatusOK, pts)
}
