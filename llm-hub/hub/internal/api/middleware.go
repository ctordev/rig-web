// middleware.go — the §10.1–§10.2 auth pipeline (plan §17.9 step 2):
// header strip, body cap, scope split, scope-aware auth throttle,
// admin_ips, CSRF. Every route of the tree runs through Server.wrap;
// the scope is derived from the request path.

package api

import (
	"context"
	"net/http"
	"net/http/pprof"
	"net/url"
	"strconv"
	"strings"
	"time"

	"llm-hub/internal/auth"
)

// clientIPHeader is the relay-reported client IP header. The hub never
// reads it from the network: the middleware strips it on every listener
// (§10.1, §17.9 step 2); only the tunnel context value carries it.
const clientIPHeader = "X-Hub-Client-Ip"

// sessionCookieName is the web session cookie (§10.2).
const sessionCookieName = "hub_session"

// wrap applies the full §10.1 pipeline to one route handler:
//
//  1. strip the relay client header (never trusted from the network);
//  2. cap the request body at limits.max_body_bytes (§10.4: exceeded →
//     the handler's read fails with 413 body_too_large);
//  3. resolve the client IP (tunnel context value, else TCP peer);
//  4. scope split (owner decision 2026-12-30, the publicReads table in
//     scopes.go): public reads → no credential; /api/monitor/* →
//     monitor scope; /api/login → login scope (fail-closed +
//     admin_ips); /debug/pprof/* → admin Bearer only; /v1/* → proxy
//     scope; everything else → admin scope. Deny-by-default: a route
//     not in publicReads keeps its previous scope.
//  5. the §10.1 auth throttle is scope-aware (owner decision
//     2026-12-31): it guards the credential surface only — the login
//     and admin scopes answer 429 auth_throttled for a blocked source
//     (the Blocked check runs inside those two scopes, before their
//     credential checks), while the public reads, the monitor
//     namespace, pprof and the proxy scope are never blocked by it.
//     The public dashboard and the kiosk reads keep answering even
//     when a source burned its throttle budget.
func (s *Server) wrap(h http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		r.Header.Del(clientIPHeader)
		r.Body = http.MaxBytesReader(w, r.Body, s.maxBodyBytes())

		ip := clientIP(r)
		r = r.WithContext(context.WithValue(r.Context(), ctxKeyIP, ip))

		var ok bool
		p := r.URL.Path
		switch {
		case isPublicRead(r.Method, p):
			r, ok = s.publicScope(w, r)
		case strings.HasPrefix(p, "/api/monitor/"):
			r, ok = s.monitorScope(w, r)
		case p == "/api/login":
			r, ok = s.loginScope(w, r)
		case p == "/debug/pprof" || strings.HasPrefix(p, "/debug/pprof/"):
			r, ok = s.pprofScope(w, r)
		case p == "/v1" || strings.HasPrefix(p, "/v1/"):
			r, ok = s.proxyScope(w, r)
		default:
			r, ok = s.adminScope(w, r)
		}
		if !ok {
			return
		}
		h(w, r)
	}
}

// publicScope authorizes the public reads of the auth split (owner
// decision 2026-12-30, the publicReads table): no credential is
// required or verified, and NO actor is recorded on the request
// context — the audit trail only ever carries credentialed actors, so
// anonymous dashboard traffic never spams it. The header strip and the
// body cap already ran in wrap. The §10.1 auth throttle does NOT gate
// these routes (owner decision 2026-12-31): the only rate limit here
// is the per-IP public-reads limiter below.
//
// The per-IP rate limit of the public reads runs here too (audit cycle
// 3, N129): one public request is counted once — a long-lived SSE
// stream is ONE HTTP request, so it counts at connection establishment,
// never per event. A source over its budget answers 429 with the B.20
// envelope (the limit applies to the public reads only — the
// admin-scoped routes neither consume nor suffer it).
func (s *Server) publicScope(w http.ResponseWriter, r *http.Request) (*http.Request, bool) {
	if !s.readLimiter.Allow(ipFrom(r.Context()), time.Now()) {
		w.Header().Set("Retry-After", strconv.Itoa(int(publicReadsWindow.Seconds())))
		writeError(w, http.StatusTooManyRequests, "rate_limited",
			"too many requests from this address")
		return nil, false
	}
	return r, true
}

// monitorScope guards the monitor namespace (§10.6). The classified
// public reads never reach it — publicReads answered them in wrap
// (owner decision 2026-12-30: the kiosk reads are open). What arrives
// here is a mutation (always rejected with 405) or a monitor route not
// classified public, which keeps its previous monitor-token scope
// (deny-by-default, fail-closed: no monitor token configured → 503).
func (s *Server) monitorScope(w http.ResponseWriter, r *http.Request) (*http.Request, bool) {
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		writeError(w, http.StatusMethodNotAllowed, "method_not_allowed",
			"mutations are not allowed on the monitor namespace")
		return nil, false
	}
	if !s.deps.Auth.HasMonitor() {
		writeError(w, http.StatusServiceUnavailable, "no_monitor_token",
			"no monitor token configured; the monitor API is disabled")
		return nil, false
	}
	if bearer := bearerToken(r); bearer != "" && s.deps.Auth.VerifyMonitor(bearer) {
		return r, true
	}
	s.failAuth(w, r)
	return nil, false
}

// loginScope is the public web login entry (§10.2): no credential is
// required to reach the handler (the body carries the admin token),
// but the fail-closed mode and admin_ips apply — login issues admin
// credentials (§10.1). The §10.1 auth throttle gates this scope first
// (owner decision 2026-12-31): a blocked source answers 429 before
// anything else here.
func (s *Server) loginScope(w http.ResponseWriter, r *http.Request) (*http.Request, bool) {
	if s.throttleGate(w, r) {
		return nil, false
	}
	if !s.deps.Auth.HasAdmin() {
		writeError(w, http.StatusServiceUnavailable, "no_admin_token",
			"no admin token configured; mutations are disabled")
		return nil, false
	}
	if !s.deps.Auth.AdminIPAllowed(ipFrom(r.Context())) {
		writeError(w, http.StatusForbidden, "forbidden",
			"credential not allowed from this address")
		return nil, false
	}
	return r, true
}

// pprofScope accepts the admin Bearer token only — never the web
// session cookie (§10.1).
func (s *Server) pprofScope(w http.ResponseWriter, r *http.Request) (*http.Request, bool) {
	if !s.deps.Auth.AdminIPAllowed(ipFrom(r.Context())) {
		writeError(w, http.StatusForbidden, "forbidden",
			"credential not allowed from this address")
		return nil, false
	}
	if bearer := bearerToken(r); bearer != "" && s.deps.Auth.VerifyAdmin(bearer) {
		ctx := context.WithValue(r.Context(), ctxKeyActor, "admin")
		return r.WithContext(ctx), true
	}
	s.failAuth(w, r)
	return nil, false
}

// proxyScope authorizes /v1/* (§6.1, §10.1): any configured proxy
// token or the admin token. When no token is configured at all (no
// admin token file/env and no proxy_tokens) the surface answers
// without authentication — the documented local mode. The resolved
// identity travels on the request context (auth.WithIdentity); the
// proxy reads it.
func (s *Server) proxyScope(w http.ResponseWriter, r *http.Request) (*http.Request, bool) {
	if bearer := bearerToken(r); bearer != "" {
		if id, class, ok := s.deps.Auth.VerifyProxy(bearer); ok {
			return r.WithContext(auth.WithIdentity(r.Context(), id, class)), true
		}
		if s.deps.Auth.VerifyAdmin(bearer) {
			if !s.deps.Auth.AdminIPAllowed(ipFrom(r.Context())) {
				writeError(w, http.StatusForbidden, "forbidden",
					"credential not allowed from this address")
				return nil, false
			}
			return r.WithContext(auth.WithIdentity(r.Context(), "", "")), true
		}
		s.failAuth(w, r)
		return nil, false
	}
	snap := s.deps.Cfg.Snapshot()
	if snap != nil && len(snap.ProxyTokens) == 0 && !s.deps.Auth.HasAdmin() {
		// Documented local mode (§6.1): nothing is configured, the
		// proxy answers without authentication.
		return r, true
	}
	s.failAuth(w, r)
	return nil, false
}

// adminScope authorizes everything else under the management API
// (§10.1, §10.2): a valid hub_session cookie or the admin Bearer
// token. Fail-closed: with no admin token configured every mutation
// answers 503 no_admin_token. admin_ips applies to every admin
// surface. Cookie mutations additionally require the §10.2 CSRF
// triple; Bearer mutations skip it (CLI use). Under the owner decision
// 2026-12-30 split this scope is unchanged — only the publicReads
// table (scopes.go) answers without a credential, and everything that
// is configuration stays here. The §10.1 auth throttle gates this
// scope first (owner decision 2026-12-31), and only a credential that
// fails verification feeds it: a request carrying NO credential at all
// answers 401 without recording (passive rule, same decision).
func (s *Server) adminScope(w http.ResponseWriter, r *http.Request) (*http.Request, bool) {
	if s.throttleGate(w, r) {
		return nil, false
	}
	mutation := r.Method != http.MethodGet && r.Method != http.MethodHead

	if mutation && !s.deps.Auth.HasAdmin() {
		writeError(w, http.StatusServiceUnavailable, "no_admin_token",
			"no admin token configured; mutations are disabled")
		return nil, false
	}
	if !s.deps.Auth.AdminIPAllowed(ipFrom(r.Context())) {
		writeError(w, http.StatusForbidden, "forbidden",
			"credential not allowed from this address")
		return nil, false
	}

	if bearer := bearerToken(r); bearer != "" {
		if s.deps.Auth.VerifyAdmin(bearer) {
			ctx := context.WithValue(r.Context(), ctxKeyActor, "admin")
			return r.WithContext(ctx), true
		}
		// A wrong bearer carries a credential and fails
		// verification: recorded (owner decision 2026-12-31).
		s.failAuth(w, r)
		return nil, false
	}

	if cookie, err := r.Cookie(sessionCookieName); err == nil && cookie.Value != "" {
		if s.deps.Sessions.Valid(cookie.Value) {
			if mutation && !csrfOK(r) {
				writeError(w, http.StatusForbidden, "csrf_rejected",
					"mutation requires the session cookie, X-Hub-UI and a matching Origin")
				return nil, false
			}
			ctx := context.WithValue(r.Context(), ctxKeyActor, "web")
			return r.WithContext(ctx), true
		}
		// A stale cookie value carries a credential and fails
		// verification: recorded like a wrong bearer.
		s.failAuth(w, r)
		return nil, false
	}

	// No credential at all: a passive missing credential (lost or
	// expired cookie, restarted browser) answers 401 WITHOUT feeding
	// the throttle — it is not a brute-force signal (owner decision
	// 2026-12-31).
	s.failAuthNoRecord(w)
	return nil, false
}

// failAuth records one failed authentication attempt (§10.1: 401
// outcomes feed the throttle) and answers the scope envelope. Only a
// request that CARRIES a credential which failed verification reaches
// it (owner decision 2026-12-31); use failAuthNoRecord for the passive
// missing-credential case.
func (s *Server) failAuth(w http.ResponseWriter, r *http.Request) {
	s.deps.Throttle.Fail(ipFrom(r.Context()), time.Now())
	writeError(w, http.StatusUnauthorized, "unauthorized",
		"missing or wrong credential for this scope")
}

// failAuthNoRecord answers the same 401 scope envelope WITHOUT
// recording a throttle failure: the admin scope calls it for requests
// that carry no credential at all — a passive missing credential
// (lost/expired cookie, restarted browser) is not a brute-force signal
// and must never fill the throttle (owner decision 2026-12-31).
func (s *Server) failAuthNoRecord(w http.ResponseWriter) {
	writeError(w, http.StatusUnauthorized, "unauthorized",
		"missing or wrong credential for this scope")
}

// csrfOK checks the §10.2 mutation triple for cookie-authenticated
// requests: the X-Hub-UI: 1 header AND an Origin (or Referer) whose
// host matches the request host.
func csrfOK(r *http.Request) bool {
	if r.Header.Get("X-Hub-UI") != "1" {
		return false
	}
	for _, header := range []string{"Origin", "Referer"} {
		v := r.Header.Get(header)
		if v == "" {
			continue
		}
		u, err := url.Parse(v)
		if err != nil || u.Host == "" {
			continue
		}
		if strings.EqualFold(u.Host, r.Host) {
			return true
		}
	}
	return false
}

// throttleGate answers the §10.1 auth-throttle 429 (with the
// Retry-After envelope) when the source IP reached the failure
// threshold, and reports whether it did. Only the credential scopes
// call it — the login and admin scopes, before their credential checks
// (owner decision 2026-12-31: the throttle guards the credential
// surface only; the public reads, the monitor namespace, pprof and the
// proxy scope are never blocked by failed auth).
func (s *Server) throttleGate(w http.ResponseWriter, r *http.Request) bool {
	if s.deps.Throttle.Blocked(ipFrom(r.Context()), time.Now()) {
		s.writeRetryAfter(w)
		writeError(w, http.StatusTooManyRequests, "auth_throttled",
			"too many failed authentication attempts")
		return true
	}
	return false
}

// writeRetryAfter sets the §10.1 Retry-After of the auth throttle.
func (s *Server) writeRetryAfter(w http.ResponseWriter) {
	seconds := 60 // §5.2 default
	if snap := s.deps.Cfg.Snapshot(); snap != nil && snap.Limits.AuthThrottle.RetryAfterS > 0 {
		seconds = snap.Limits.AuthThrottle.RetryAfterS
	}
	w.Header().Set("Retry-After", strconv.Itoa(seconds))
}

// maxBodyBytes returns the request body cap (§10.4); a non-positive
// configured value falls back to the §5.2 default of 10 MiB.
func (s *Server) maxBodyBytes() int64 {
	const defaultMaxBody = 10 * 1024 * 1024
	if snap := s.deps.Cfg.Snapshot(); snap != nil && snap.Limits.MaxBodyBytes > 0 {
		return snap.Limits.MaxBodyBytes
	}
	return defaultMaxBody
}

// handlePProf serves the pprof surface (§10.1: admin Bearer only —
// the scope check already ran in the middleware).
func (s *Server) handlePProf(w http.ResponseWriter, r *http.Request) {
	name := strings.TrimPrefix(r.URL.Path, "/debug/pprof/")
	if name == "" {
		pprof.Index(w, r)
		return
	}
	pprof.Handler(name).ServeHTTP(w, r)
}

// handleV1 forwards to the injected proxy handler (the proxy scope
// auth and the identity already ran in the middleware).
func (s *Server) handleV1(w http.ResponseWriter, r *http.Request) {
	s.deps.V1.ServeHTTP(w, r)
}

// handleNotFound answers unknown /api paths with the B.20 envelope.
func (s *Server) handleNotFound(w http.ResponseWriter, _ *http.Request) {
	writeError(w, http.StatusNotFound, "not_found", "unknown API path")
}
