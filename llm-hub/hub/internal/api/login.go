// login.go — the web session endpoints (§10.2, B.2): POST /api/login
// and POST /api/logout. Neither is audited (§10.3).

package api

import (
	"net/http"
	"time"
)

// sessionTTL is the web session lifetime (§10.2: 12 h).
const sessionTTL = 12 * time.Hour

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
	http.SetCookie(w, &http.Cookie{
		Name:     sessionCookieName,
		Value:    id,
		Path:     "/",
		HttpOnly: true,
		Secure:   true,
		SameSite: http.SameSiteStrictMode,
		MaxAge:   int(sessionTTL.Seconds()),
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
