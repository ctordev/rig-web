// sessions_revoke.go — the web session revocation kill switch (§10.2):
// POST /api/sessions/revoke. Distinct from the pin-session routes of
// sessions.go: this one kills WEB sessions (the hub_session rows of
// the session store), not router pins.

package api

import (
	"net/http"
)

// handleRevokeSessions answers POST /api/sessions/revoke: every
// persisted web session EXCEPT the caller's own is revoked. The admin
// scope already verified the caller before the handler runs (a missing
// or stale cookie answers 401) and enforced the §10.2 CSRF triple for
// the cookie mutation.
//
// The kept id is the caller's own session, read from the hub_session
// cookie — the same cookie name the middleware validated. A Bearer
// caller carries no cookie: the empty keep id matches no session, so
// every web session goes (the documented CLI behaviour — there is no
// session of its own to keep).
//
// This is the admin kill switch for the no-expiry sessions
// (session_ttl_s = 0, owner directive 2026-12-31): rotating the admin
// token does NOT kill existing sessions; this does. Audited like
// every other mutation (§10.3) with the affected scope in the diff.
func (s *Server) handleRevokeSessions(w http.ResponseWriter, r *http.Request) {
	keepID := ""
	if cookie, err := r.Cookie(sessionCookieName); err == nil && cookie.Value != "" {
		keepID = cookie.Value
	}
	s.deps.Sessions.RevokeAllExcept(keepID)
	s.audit(r, idDiff("web-sessions"))
	w.WriteHeader(http.StatusNoContent)
}
