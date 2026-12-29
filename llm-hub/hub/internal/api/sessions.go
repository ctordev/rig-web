// sessions.go — the session listing and the manual pin reset (§10.4,
// B.7). Keys leave the router masked; the api layer converts the rows
// through SessionJSONFrom (unix → RFC3339).

package api

import (
	"net/http"
	"strconv"
)

// handleListSessions answers GET /api/sessions?window_s=: the active
// and recent sessions, most recent first. A missing or non-positive
// window_s means no window (§7.2 rows).
func (s *Server) handleListSessions(w http.ResponseWriter, r *http.Request) {
	windowS, bad := queryInt(r, "window_s")
	if bad {
		writeError(w, http.StatusBadRequest, "malformed_request", "window_s must be an integer")
		return
	}
	rows := s.deps.Router.Sessions(windowS)
	out := make([]SessionJSON, 0, len(rows))
	for _, row := range rows {
		out = append(out, SessionJSONFrom(row))
	}
	writeJSON(w, http.StatusOK, out)
}

// handleDropSession answers DELETE /api/sessions/{id}: the manual pin
// reset (§7.2). The id is the masked hash prefix shown by the listing
// (router.DropSession accepts both forms). Audited with the affected
// id; an unknown id answers 404.
func (s *Server) handleDropSession(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	if err := s.deps.Router.DropSession(id); err != nil {
		writeError(w, http.StatusNotFound, "not_found", "unknown session "+id)
		return
	}
	s.audit(r, idDiff(id))
	w.WriteHeader(http.StatusNoContent)
}

// queryInt parses one integer query parameter. The returned bool is
// true on a parse failure; an absent parameter reads as 0.
func queryInt(r *http.Request, name string) (int, bool) {
	v := r.URL.Query().Get(name)
	if v == "" {
		return 0, false
	}
	n, err := strconv.Atoi(v)
	if err != nil {
		return 0, true
	}
	return n, false
}
