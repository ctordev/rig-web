// audit.go — GET /api/audit (§10.3, B.16): the newest audit rows,
// newest first (default 100, max 1000), ts as RFC3339.

package api

import (
	"net/http"

	"llm-hub/internal/usage"
)

const (
	auditDefaultLimit = 100
	auditMaxLimit     = 1000
)

// auditJSON is the B.16 wire form: ts is RFC3339 on the wire while
// SQLite keeps unix seconds.
type auditJSON struct {
	TS     string                     `json:"ts"`
	Actor  string                     `json:"actor"`
	IP     string                     `json:"ip"`
	Method string                     `json:"method"`
	Path   string                     `json:"path"`
	Diff   map[string]usage.DiffField `json:"diff"`
}

// handleAudit answers GET /api/audit?limit=.
func (s *Server) handleAudit(w http.ResponseWriter, r *http.Request) {
	limit := auditDefaultLimit
	if v, bad := queryInt(r, "limit"); !bad && v > 0 {
		limit = v
	} else if bad {
		writeError(w, http.StatusBadRequest, "malformed_request", "limit must be an integer")
		return
	}
	if limit > auditMaxLimit {
		limit = auditMaxLimit
	}
	rows := s.deps.Usage.AuditRows(limit)
	out := make([]auditJSON, 0, len(rows))
	for _, row := range rows {
		out = append(out, auditJSON{
			TS:     rfc3339(row.TS),
			Actor:  row.Actor,
			IP:     row.IP,
			Method: row.Method,
			Path:   row.Path,
			Diff:   row.Diff,
		})
	}
	writeJSON(w, http.StatusOK, out)
}
