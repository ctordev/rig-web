// relaystatus.go — GET /api/relay/status (§11.6, B.14): a safe read of
// the tunnel state — no secrets, the URL arrives masked and
// last_error only when an error is recorded (omitempty).

package api

import "net/http"

// handleRelayStatus answers GET /api/relay/status.
func (s *Server) handleRelayStatus(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, s.deps.Relay.Status())
}
