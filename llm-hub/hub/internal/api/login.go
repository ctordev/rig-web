// login.go — the web session endpoints (§10.2, B.2): POST /api/login
// and POST /api/logout. Neither is audited (§10.3).

package api

import (
	"net/http"
	"time"
)

// noExpiryCookieMaxAgeS is the cookie Max-Age used when the configured
// session TTL is 0 — no forced expiry (owner directive 2026-12-31):
// ten years in seconds. The server row never expires and revocation
// (logout / session drop) is the only kill switch, so the cookie must
// survive browser restarts — a session cookie without Max-Age would
// die with the browser. A long fixed value still bounds a leaked
// cookie, unlike a true "forever".
const noExpiryCookieMaxAgeS = 10 * 365 * 24 * 60 * 60 // 315360000

// loginRequest is the §10.2 login body.
type loginRequest struct {
	AdminToken string `json:"admin_token"`
}

// handleLogin implements POST /api/login: the body carries the admin
// token; success answers 204 + the session cookie, a wrong token 401
// invalid_credentials (counted by the auth throttle). The scope split
// already applied the fail-closed mode and admin_ips (loginScope).
func (s *Server) handleLogin(w http.ResponseWriter, r *http.Request) {
	var req loginRequest
	if err := decodeJSONBody(r, &req); err != nil {
		respondError(w, err)
		return
	}
	if req.AdminToken == "" || !s.deps.Auth.VerifyAdmin(req.AdminToken) {
		s.deps.Throttle.Fail(ipFrom(r.Context()), time.Now())
		writeError(w, http.StatusUnauthorized, "invalid_credentials", "wrong admin token")
		return
	}
	id, _ := s.deps.Sessions.Create()
	// The cookie Max-Age follows the configured session TTL (config
	// session_ttl_s, §10.2), read from the snapshot at call time (the
	// repo auth rule: configuration is read at call time, not at
	// import): a positive TTL becomes the Max-Age; 0 (no forced
	// expiry) becomes the long fixed value above.
	maxAge := noExpiryCookieMaxAgeS
	if snap := s.deps.Cfg.Snapshot(); snap != nil && snap.SessionTTLS > 0 {
		maxAge = snap.SessionTTLS
	}
	http.SetCookie(w, &http.Cookie{
		Name:     sessionCookieName,
		Value:    id,
		Path:     "/",
		HttpOnly: true,
		Secure:   true,
		SameSite: http.SameSiteStrictMode,
		MaxAge:   maxAge,
	})
	w.WriteHeader(http.StatusNoContent)
}

// handleLogout implements POST /api/logout (§10.2): the session is
// dropped server-side and the cookie cleared. Admin-authenticated
// like other web endpoints (the scope check already ran); idempotent
// without a session. NOT audited (§10.3).
func (s *Server) handleLogout(w http.ResponseWriter, r *http.Request) {
	if cookie, err := r.Cookie(sessionCookieName); err == nil && cookie.Value != "" {
		s.deps.Sessions.Drop(cookie.Value)
	}
	http.SetCookie(w, &http.Cookie{
		Name:     sessionCookieName,
		Value:    "",
		Path:     "/",
		HttpOnly: true,
		Secure:   true,
		SameSite: http.SameSiteStrictMode,
		MaxAge:   -1,
	})
	w.WriteHeader(http.StatusNoContent)
}
