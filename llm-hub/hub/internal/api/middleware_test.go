// middleware_test.go — the §10.1–§10.2 pipeline tests: body cap,
// auth throttle, the scope split (monitor / login / pprof / proxy /
// admin), admin_ips, the CSRF triple and the no-fallback rule.

package api

import (
	"context"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"llm-hub/internal/config"
)

func TestBodyCapAnswers413(t *testing.T) {
	ts := newStack(t, stackOpts{mutate: func(cfg *config.Config) {
		cfg.Limits.MaxBodyBytes = 16
	}})
	big := strings.Repeat("x", 200)
	resp := ts.do("PUT", "/api/settings",
		`{"health":{"probe_interval_s":`+big+`},"limits":{}}`, ts.adminHdr())
	if resp.status != http.StatusRequestEntityTooLarge {
		t.Fatalf("oversized body = %d, want 413 (body %q)", resp.status, resp.body)
	}
	var eb ErrorBody
	decode(t, resp, &eb)
	if eb.Error != "body_too_large" {
		t.Fatalf("error code = %q, want body_too_large", eb.Error)
	}
}

func TestThrottleAnswers429WithRetryAfter(t *testing.T) {
	ts := newStack(t, stackOpts{mutate: func(cfg *config.Config) {
		cfg.Limits.AuthThrottle.AttemptsPerMinute = 2
		cfg.Limits.AuthThrottle.RetryAfterS = 42
	}})
	body := map[string]string{"admin_token": "test-wrong-token-value"}
	for i := range 2 {
		resp := ts.do("POST", "/api/login", body, nil)
		if resp.status != http.StatusUnauthorized {
			t.Fatalf("attempt %d = %d, want 401", i+1, resp.status)
		}
	}
	resp := ts.do("POST", "/api/login", body, nil)
	if resp.status != http.StatusTooManyRequests {
		t.Fatalf("third attempt = %d, want 429", resp.status)
	}
	if got := resp.header.Get("Retry-After"); got != "42" {
		t.Fatalf("Retry-After = %q, want 42", got)
	}
	var eb ErrorBody
	decode(t, resp, &eb)
	if eb.Error != "auth_throttled" {
		t.Fatalf("error code = %q, want auth_throttled", eb.Error)
	}
}

// TestMonitorScope pins the owner decision 2026-12-30 auth split for
// the monitor namespace (§10.6): the reads are public — anonymous
// requests answer 200 even with no monitor token configured — while
// every mutation stays rejected (405) and the monitor token still does
// not unlock the admin scope. A monitor route not classified public
// would keep the old monitor-token scope (deny-by-default).
func TestMonitorScope(t *testing.T) {
	// Reads are open even with no monitor token configured; mutations
	// stay rejected.
	closed := newStack(t, stackOpts{noMonitor: true})
	if r := closed.do("GET", "/api/monitor/state", nil, nil); r.status != http.StatusOK {
		t.Fatalf("anonymous monitor state without monitor token = %d, want 200", r.status)
	}
	if r := closed.do("POST", "/api/monitor/state", nil, nil); r.status != http.StatusMethodNotAllowed {
		t.Fatalf("anonymous monitor mutation without monitor token = %d, want 405", r.status)
	}

	ts := newStack(t, stackOpts{})
	// Anonymous reads answer 200; a wrong bearer cannot lock them out.
	if r := ts.do("GET", "/api/monitor/state", nil, nil); r.status != http.StatusOK {
		t.Fatalf("anonymous monitor state = %d, want 200", r.status)
	}
	wrong := map[string]string{"Authorization": "Bearer test-wrong-monitor-value"}
	if r := ts.do("GET", "/api/monitor/state", nil, wrong); r.status != http.StatusOK {
		t.Fatalf("wrong monitor credential on a public read = %d, want 200", r.status)
	}
	// The monitor token does NOT unlock the admin scope.
	if r := ts.do("GET", "/api/gateways", nil, ts.monitorHdr()); r.status != http.StatusUnauthorized {
		t.Fatalf("monitor token on admin scope = %d, want 401", r.status)
	}
	// Mutations are rejected inside the monitor namespace.
	r := ts.do("POST", "/api/monitor/state", nil, ts.monitorHdr())
	if r.status != http.StatusMethodNotAllowed {
		t.Fatalf("POST monitor state = %d, want 405", r.status)
	}
	var eb2 ErrorBody
	decode(t, r, &eb2)
	if eb2.Error != "method_not_allowed" {
		t.Fatalf("error code = %q, want method_not_allowed", eb2.Error)
	}
}

// TestHeadOnPublicReadsAnswers200 is the N153 pin (audit cycle 3):
// ServeMux routes a HEAD request to its GET pattern, and the relay
// tunnel whitelist promises GET or HEAD under /api/monitor/ — so an
// anonymous HEAD on a public read must answer like its GET twin (200),
// never 401. An admin route keeps the 401: the deny-by-default split
// is unchanged.
func TestHeadOnPublicReadsAnswers200(t *testing.T) {
	ts := newStack(t, stackOpts{})
	for _, path := range []string{"/api/status", "/api/history", "/api/monitor/state", "/api/monitor/history"} {
		if r := ts.do("HEAD", path, nil, nil); r.status != http.StatusOK {
			t.Fatalf("HEAD %s = %d, want 200", path, r.status)
		}
	}
	// The admin scope stays locked for HEAD too.
	if r := ts.do("HEAD", "/api/gateways", nil, nil); r.status != http.StatusUnauthorized {
		t.Fatalf("HEAD /api/gateways = %d, want 401 (admin scope unchanged)", r.status)
	}
}

func TestLoginScopeFailClosed(t *testing.T) {
	ts := newStack(t, stackOpts{noAdmin: true})
	resp := ts.do("POST", "/api/login", map[string]string{"admin_token": "whatever"}, nil)
	if resp.status != http.StatusServiceUnavailable {
		t.Fatalf("login without admin token = %d, want 503", resp.status)
	}
	var eb ErrorBody
	decode(t, resp, &eb)
	if eb.Error != "no_admin_token" {
		t.Fatalf("error code = %q, want no_admin_token", eb.Error)
	}
}

func TestPProfScopeAdminBearerOnly(t *testing.T) {
	ts := newStack(t, stackOpts{})
	if r := ts.do("GET", "/debug/pprof/", nil, nil); r.status != http.StatusUnauthorized {
		t.Fatalf("pprof without credential = %d, want 401", r.status)
	}
	// The session cookie never unlocks pprof (§10.1).
	cookie := loginCookie(t, ts)
	hdr := map[string]string{"Cookie": "hub_session=" + cookie}
	if r := ts.do("GET", "/debug/pprof/", nil, hdr); r.status != http.StatusUnauthorized {
		t.Fatalf("pprof with session cookie = %d, want 401", r.status)
	}
	if r := ts.do("GET", "/debug/pprof/", nil, ts.adminHdr()); r.status != http.StatusOK {
		t.Fatalf("pprof with admin bearer = %d, want 200", r.status)
	}
}

func TestProxyScope(t *testing.T) {
	ts := newStack(t, stackOpts{})
	// Admin configured, no credential: 401.
	if r := ts.do("GET", "/v1/models", nil, nil); r.status != http.StatusUnauthorized {
		t.Fatalf("/v1/models without credential = %d, want 401", r.status)
	}
	// Wrong bearer: 401.
	wrong := map[string]string{"Authorization": "Bearer test-wrong-token-value"}
	if r := ts.do("GET", "/v1/models", nil, wrong); r.status != http.StatusUnauthorized {
		t.Fatalf("/v1/models wrong bearer = %d, want 401", r.status)
	}
	// Admin bearer: the proxy answers.
	if r := ts.do("GET", "/v1/models", nil, ts.adminHdr()); r.status != http.StatusOK {
		t.Fatalf("/v1/models admin bearer = %d, want 200", r.status)
	}
	// Proxy tokens: a valid class token unlocks /v1.
	dir := t.TempDir()
	tokenFile := filepath.Join(dir, "tok-a")
	if err := os.WriteFile(tokenFile, []byte("test-proxy-token-value"), 0o600); err != nil {
		t.Fatalf("write token file: %v", err)
	}
	ts2 := newStack(t, stackOpts{mutate: func(cfg *config.Config) {
		cfg.ProxyTokens = []config.ProxyToken{{ID: "tok-a", TokenFile: tokenFile}}
	}})
	hdr := map[string]string{"Authorization": "Bearer test-proxy-token-value"}
	if r := ts2.do("GET", "/v1/models", nil, hdr); r.status != http.StatusOK {
		t.Fatalf("/v1/models proxy token = %d, want 200", r.status)
	}
	// The proxy token does NOT unlock the admin scope.
	if r := ts2.do("GET", "/api/gateways", nil, hdr); r.status != http.StatusUnauthorized {
		t.Fatalf("proxy token on admin scope = %d, want 401", r.status)
	}
}

func TestAdminIPsDeny(t *testing.T) {
	ts := newStack(t, stackOpts{mutate: func(cfg *config.Config) {
		cfg.AdminIPs = []string{"192.0.2.50"}
	}})
	// Default peer 192.0.2.1 is outside the allow list.
	if r := ts.do("GET", "/api/gateways", nil, ts.adminHdr()); r.status != http.StatusForbidden {
		t.Fatalf("admin_ips deny = %d, want 403", r.status)
	}
	// The allow-listed address passes the IP gate (and authenticates).
	req := httptest.NewRequest("GET", "/api/gateways", nil)
	req.RemoteAddr = "192.0.2.50:5555"
	req.Header.Set("Authorization", "Bearer "+testAdminToken)
	rec := httptest.NewRecorder()
	ts.srv.Handler().ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("allowed admin IP = %d, want 200", rec.Code)
	}
}

// loginCookie logs in and returns the fresh session id.
func loginCookie(t *testing.T, ts *testStack) string {
	t.Helper()
	resp := ts.do("POST", "/api/login", map[string]string{"admin_token": testAdminToken}, nil)
	if resp.status != http.StatusNoContent {
		t.Fatalf("login = %d, want 204", resp.status)
	}
	cookies := resp.header.Values("Set-Cookie")
	if len(cookies) == 0 {
		t.Fatal("login answered no Set-Cookie")
	}
	const prefix = "hub_session="
	for _, c := range cookies {
		if strings.HasPrefix(c, prefix) {
			return strings.SplitN(c[len(prefix):], ";", 2)[0]
		}
	}
	t.Fatalf("no hub_session cookie in %v", cookies)
	return ""
}

// sseStream opens a real HTTP connection to one of the server's SSE
// endpoints and returns the response as soon as its headers arrive. The
// body is deliberately left unread: an SSE stream never reaches EOF, so
// serving it through a recorder (which buffers) or reading it to
// completion would block the test forever. The caller asserts the status
// and the Content-Type, then closes the body — closing the connection
// cancels the server-side request context and the hub drops the
// subscriber. (A testStack method defined here because the shared
// helpers in server_test.go sit outside this batch's file set.)
func (ts *testStack) sseStream(target string, hdr map[string]string) *http.Response {
	ts.t.Helper()
	srv := httptest.NewServer(ts.srv.Handler())
	ts.t.Cleanup(srv.Close)

	req, err := http.NewRequest(http.MethodGet, srv.URL+target, nil)
	if err != nil {
		ts.t.Fatalf("build SSE request: %v", err)
	}
	for k, v := range hdr {
		req.Header.Set(k, v)
	}
	// A generous timeout is a backstop only: the normal exit is the
	// caller closing the response body, which cancels the server-side
	// request context and drops the hub subscriber.
	ctx, cancel := context.WithTimeout(req.Context(), 10*time.Second)
	req = req.WithContext(ctx)
	ts.t.Cleanup(cancel)

	resp, err := srv.Client().Do(req)
	if err != nil {
		ts.t.Fatalf("open SSE stream %s: %v", target, err)
	}
	return resp
}

func TestCSRFTriple(t *testing.T) {
	ts := newStack(t, stackOpts{})
	cookie := loginCookie(t, ts)
	hdr := map[string]string{"Cookie": "hub_session=" + cookie}
	body := map[string]any{"health": ts.mgr.Snapshot().Health, "limits": ts.mgr.Snapshot().Limits}

	// Cookie mutation without the triple: rejected.
	r := ts.do("PUT", "/api/settings", body, hdr)
	if r.status != http.StatusForbidden {
		t.Fatalf("cookie mutation without triple = %d, want 403", r.status)
	}
	var eb ErrorBody
	decode(t, r, &eb)
	if eb.Error != "csrf_rejected" {
		t.Fatalf("error code = %q, want csrf_rejected", eb.Error)
	}

	// The UI header alone is not enough: the Origin host must match.
	hdr2 := map[string]string{
		"Cookie":   "hub_session=" + cookie,
		"X-Hub-UI": "1",
		"Origin":   "http://evil.example.invalid",
	}
	if r := ts.do("PUT", "/api/settings", body, hdr2); r.status != http.StatusForbidden {
		t.Fatalf("cookie mutation with foreign origin = %d, want 403", r.status)
	}

	// The full triple passes (target host example.com).
	hdr3 := map[string]string{
		"Cookie":   "hub_session=" + cookie,
		"X-Hub-UI": "1",
		"Origin":   "http://example.com",
	}
	if r := ts.do("PUT", "http://example.com/api/settings", body, hdr3); r.status != http.StatusOK {
		t.Fatalf("cookie mutation with full triple = %d, want 200 (body %q)", r.status, r.body)
	}

	// Bearer mutations skip the CSRF triple entirely.
	if r := ts.do("PUT", "/api/settings", body, ts.adminHdr()); r.status != http.StatusOK {
		t.Fatalf("bearer mutation = %d, want 200", r.status)
	}
}

func TestWrongBearerNeverFallsBackToCookie(t *testing.T) {
	ts := newStack(t, stackOpts{})
	cookie := loginCookie(t, ts)
	hdr := map[string]string{
		"Cookie":        "hub_session=" + cookie,
		"Authorization": "Bearer test-wrong-token-value",
	}
	if r := ts.do("GET", "/api/gateways", nil, hdr); r.status != http.StatusUnauthorized {
		t.Fatalf("wrong bearer with valid cookie = %d, want 401 (strict)", r.status)
	}
}

func TestAdminScopeFailClosedMutations(t *testing.T) {
	ts := newStack(t, stackOpts{noAdmin: true})
	// Mutations answer 503 no_admin_token.
	if r := ts.do("POST", "/api/gateways", map[string]any{}, nil); r.status != http.StatusServiceUnavailable {
		t.Fatalf("mutation without admin token = %d, want 503", r.status)
	}
	// Reads stay reachable but answer 401 without a credential.
	if r := ts.do("GET", "/api/gateways", nil, nil); r.status != http.StatusUnauthorized {
		t.Fatalf("read without admin token = %d, want 401", r.status)
	}
}

// doLoginFrom serves one failed login from a specific TCP peer, with
// optional extra headers (the throttle key is the peer, never a
// header).
func doLoginFrom(ts *testStack, remoteAddr string, hdr map[string]string) testResp {
	req := httptest.NewRequest("POST", "/api/login",
		strings.NewReader(`{"admin_token":"test-wrong-token-value"}`))
	req.Header.Set("Content-Type", "application/json")
	req.RemoteAddr = remoteAddr
	for k, v := range hdr {
		req.Header.Set(k, v)
	}
	rec := httptest.NewRecorder()
	ts.srv.Handler().ServeHTTP(rec, req)
	return testResp{status: rec.Code, body: rec.Body.Bytes(), header: rec.Header()}
}

// TestClientIPHeaderStrippedThrottleKeysOnPeer is the §17.9 step-11
// guard: the relay client header is stripped on every route, so a
// forged X-Hub-Client-Ip cannot shift the throttle accounting onto a
// victim address — the throttle keys on the TCP peer only.
func TestClientIPHeaderStrippedThrottleKeysOnPeer(t *testing.T) {
	ts := newStack(t, stackOpts{mutate: func(cfg *config.Config) {
		cfg.Limits.AuthThrottle.AttemptsPerMinute = 2
	}})
	victimHeader := map[string]string{"X-Hub-Client-Ip": "198.51.100.77"}

	// Peer A's failed logins all carry the victim header. The first
	// two answer 401; the third is already throttled — the header
	// never moved the accounting off the peer.
	var last testResp
	for i := range 3 {
		last = doLoginFrom(ts, "192.0.2.10:5555", victimHeader)
		want := http.StatusUnauthorized
		if i == 2 {
			want = http.StatusTooManyRequests
		}
		if last.status != want {
			t.Fatalf("peer A attempt %d = %d, want %d (body %q)", i+1, last.status, want, last.body)
		}
	}
	var eb ErrorBody
	decode(t, last, &eb)
	if eb.Error != "auth_throttled" {
		t.Fatalf("error code = %q, want auth_throttled", eb.Error)
	}

	// The victim peer itself was never touched: its own failed login
	// still answers 401, NOT the throttle.
	r := doLoginFrom(ts, "198.51.100.77:5555", nil)
	if r.status != http.StatusUnauthorized {
		t.Fatalf("victim peer = %d, want 401 (not throttled)", r.status)
	}
}

// TestWebEventsPublicStream covers the SSE /api/events mount (§10.5
// via §17.9 step 11) under the owner decision 2026-12-30 split: the
// dashboard stream is a public read — anonymous requests, a monitor
// token, a valid session cookie and the admin Bearer all reach the
// live hub, which opens the stream (200 + text/event-stream) and holds
// it until the client closes.
func TestWebEventsPublicStream(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	// Anonymous: the scope passes without any credential.
	resp := ts.sseStream("/api/events", nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("anonymous /api/events = %d, want 200", resp.StatusCode)
	}
	if ct := resp.Header.Get("Content-Type"); ct != "text/event-stream" {
		t.Fatalf("anonymous Content-Type = %q, want text/event-stream", ct)
	}
	_ = resp.Body.Close()

	// A monitor token is no longer needed but stays harmless.
	resp = ts.sseStream("/api/events", ts.monitorHdr())
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("monitor token on /api/events = %d, want 200", resp.StatusCode)
	}
	_ = resp.Body.Close()

	// A valid session cookie passes too: the live hub opens the SSE
	// stream. The body is never read — the stream stays open until the
	// response is closed.
	cookie := loginCookie(t, ts)
	hdr := map[string]string{"Cookie": "hub_session=" + cookie}
	resp = ts.sseStream("/api/events", hdr)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("session cookie on /api/events = %d, want 200 (past the scope)", resp.StatusCode)
	}
	if ct := resp.Header.Get("Content-Type"); ct != "text/event-stream" {
		t.Fatalf("session cookie Content-Type = %q, want text/event-stream", ct)
	}
	_ = resp.Body.Close()

	// The admin Bearer passes the scope too.
	resp = ts.sseStream("/api/events", ts.adminHdr())
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("admin bearer on /api/events = %d, want 200", resp.StatusCode)
	}
	if ct := resp.Header.Get("Content-Type"); ct != "text/event-stream" {
		t.Fatalf("admin bearer Content-Type = %q, want text/event-stream", ct)
	}
	_ = resp.Body.Close()
}

// TestProxyScopeWithTokensRequiresCredential is the other side of the
// §6.1 open-mode condition: with proxy tokens configured and no admin
// token, an anonymous /v1 request is NOT the open mode — it answers
// 401, while the configured token still unlocks the surface.
func TestProxyScopeWithTokensRequiresCredential(t *testing.T) {
	dir := t.TempDir()
	tokenFile := filepath.Join(dir, "tok-a")
	if err := os.WriteFile(tokenFile, []byte("test-proxy-token-value"), 0o600); err != nil {
		t.Fatalf("write token file: %v", err)
	}
	ts := newStack(t, stackOpts{noAdmin: true, mutate: func(cfg *config.Config) {
		cfg.ProxyTokens = []config.ProxyToken{{ID: "tok-a", TokenFile: tokenFile}}
	}})
	if r := ts.do("GET", "/v1/models", nil, nil); r.status != http.StatusUnauthorized {
		t.Fatalf("anonymous /v1 with tokens configured = %d, want 401", r.status)
	}
	hdr := map[string]string{"Authorization": "Bearer test-proxy-token-value"}
	if r := ts.do("GET", "/v1/models", nil, hdr); r.status != http.StatusOK {
		t.Fatalf("configured proxy token = %d, want 200", r.status)
	}
}

// ---------------------------------------------------------------------
// the owner decision 2026-12-30 auth split: public reads vs admin scope
// (the publicReads table lives in scopes.go; the route-table walk guard
// that classifies every registered route lives in server_test.go)

// publicReadTargets are the anonymous-200 targets of the split. The
// two SSE streams are covered separately through sseStream — a
// recorder would block on the open stream.
var publicReadTargets = []string{
	"/api/status",
	"/api/history",
	"/api/stats",
	"/api/stats/sessions",
	"/api/stats/speeds",
	"/api/monitor/state",
	"/api/monitor/history",
}

// TestPublicReadsAnonymous200 is the public half of the split: the
// dashboard reads and the monitor reads answer 200 without any
// credential. The monitor version/apk reads pass the scope too — with
// no apk_path configured they answer the handler's own 404, never 401.
func TestPublicReadsAnonymous200(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	for _, target := range publicReadTargets {
		if r := ts.do("GET", target, nil, nil); r.status != http.StatusOK {
			t.Fatalf("anonymous GET %s = %d, want 200 (public read)", target, r.status)
		}
	}
	for _, target := range []string{"/api/monitor/version", "/api/monitor/apk"} {
		if r := ts.do("GET", target, nil, nil); r.status != http.StatusNotFound {
			t.Fatalf("anonymous GET %s = %d, want the handler 404 (scope passed)", target, r.status)
		}
	}
}

// TestPublicEventsStreamHeaders pins the SSE dashboard streams of the
// split: anonymous headers answer 200 + text/event-stream (the body is
// never read — the stream stays open until the client closes).
func TestPublicEventsStreamHeaders(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	for _, target := range []string{"/api/events", "/api/monitor/events"} {
		resp := ts.sseStream(target, nil)
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("anonymous %s = %d, want 200", target, resp.StatusCode)
		}
		if ct := resp.Header.Get("Content-Type"); ct != "text/event-stream" {
			t.Fatalf("%s Content-Type = %q, want text/event-stream", target, ct)
		}
		_ = resp.Body.Close()
	}
}

// adminScopeTargets are the configuration surfaces that keep the admin
// scope under the owner decision 2026-12-30 split: everything that is
// configuration stays behind the token (the task table), including the
// QR provisioning payloads (they carry secrets — never public) and the
// audit trail.
var adminScopeTargets = []struct{ method, target string }{
	{"GET", "/api/settings"},
	{"GET", "/api/gateways"},
	{"GET", "/api/aliases"},
	{"GET", "/api/qr/lan"},
	{"GET", "/api/qr/relay"},
	{"GET", "/api/relay/status"},
	{"GET", "/api/audit"},
	{"GET", "/api/sessions"},
	{"GET", "/api/stats/prices"},
	{"GET", "/api/toolcalls"},
	{"POST", "/api/gateways"},
	{"PUT", "/api/settings"},
	{"POST", "/api/stats/reset"},
	{"DELETE", "/api/sessions/x1"},
}

// TestAdminRoutesStayLockedAnonymous is the admin half of the split:
// every configuration surface answers 401 without a credential. Under
// the passive rule (owner decision 2026-12-31) these credential-less
// attempts never feed the §10.1 throttle, so the default budget is
// enough — the sweep itself pins that no anonymous attempt trips the
// block.
func TestAdminRoutesStayLockedAnonymous(t *testing.T) {
	ts := newStack(t, stackOpts{})
	for _, c := range adminScopeTargets {
		r := ts.do(c.method, c.target, nil, nil)
		if r.status != http.StatusUnauthorized {
			t.Fatalf("anonymous %s %s = %d, want 401 (admin scope)", c.method, c.target, r.status)
		}
	}
}

// TestAdminCookieFlowStillWorks pins the unchanged admin flows with a
// valid cookie: login answers 204 + the session cookie, the cookie
// mutation passes the admin scope with the CSRF triple (settings PUT
// 200) and the cookie read works without the triple (GET only).
func TestAdminCookieFlowStillWorks(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	cookie := loginCookie(t, ts)
	hdr := map[string]string{
		"Cookie":   "hub_session=" + cookie,
		"X-Hub-UI": "1",
		"Origin":   "http://example.com",
	}
	body := map[string]any{"health": ts.mgr.Snapshot().Health, "limits": ts.mgr.Snapshot().Limits}
	if r := ts.do("PUT", "http://example.com/api/settings", body, hdr); r.status != http.StatusOK {
		t.Fatalf("cookie settings PUT = %d, want 200 (body %q)", r.status, r.body)
	}
	// The cookie read works without the CSRF triple (reads are not
	// mutations).
	readHdr := map[string]string{"Cookie": "hub_session=" + cookie}
	if r := ts.do("GET", "/api/settings", nil, readHdr); r.status != http.StatusOK {
		t.Fatalf("cookie settings GET = %d, want 200", r.status)
	}
}

// TestPublicReadsLeaveNoAuditRows pins the audit side of the split:
// the anonymous dashboard reads never touch the audit trail — audit
// rows only ever carry credentialed actors (and reads are not audited
// at all; the actor tests in audit_test.go are unchanged).
func TestPublicReadsLeaveNoAuditRows(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	for _, target := range publicReadTargets {
		if r := ts.do("GET", target, nil, nil); r.status != http.StatusOK {
			t.Fatalf("anonymous GET %s = %d, want 200", target, r.status)
		}
	}
	resp := ts.do("GET", "/api/audit?limit=100", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/audit = %d, want 200", resp.status)
	}
	var rows []auditJSON
	decode(t, resp, &rows)
	if len(rows) != 0 {
		t.Fatalf("public reads audited %d rows, want 0: %+v", len(rows), rows)
	}
}

// TestAuthThrottleBlocksCredentialScopesOnly retargets the former
// global-blocking test to the owner decision 2026-12-31 semantics: the
// §10.1 auth throttle guards the credential surface only. A source
// that burned its budget with failed logins still gets EVERY publicReads
// route (the walk covers the whole table), while the login and admin
// scopes answer 429 auth_throttled with Retry-After — the admin scope
// even for a request carrying a VALID credential (the Blocked check
// runs before the credential checks).
func TestAuthThrottleBlocksCredentialScopesOnly(t *testing.T) {
	ts := newStack(t, baseConfig(func(cfg *config.Config) {
		cfg.Limits.AuthThrottle.AttemptsPerMinute = 2
	}))
	const peer = "192.0.2.20:5555"
	// Two failed logins fill one peer's budget.
	for i := range 2 {
		if r := doLoginFrom(ts, peer, nil); r.status != http.StatusUnauthorized {
			t.Fatalf("failed login %d = %d, want 401", i+1, r.status)
		}
	}
	// Every publicReads route stays open for the blocked peer. The two
	// SSE streams cannot be walked through a recorder (the stream stays
	// open); TestPublicEventsStreamHeaders pins them separately. The
	// version/apk reads answer the handler's own 404 with no apk_path
	// configured — the point is that they are NOT 429.
	for key := range publicReads {
		method, path, _ := strings.Cut(key, " ")
		if path == "/api/events" || path == "/api/monitor/events" {
			continue
		}
		req := httptest.NewRequest(method, path, nil)
		req.RemoteAddr = peer
		rec := httptest.NewRecorder()
		ts.srv.Handler().ServeHTTP(rec, req)
		if rec.Code == http.StatusTooManyRequests {
			t.Fatalf("blocked source on public read %q = 429, want the public outcome", key)
		}
		if rec.Code != http.StatusOK && rec.Code != http.StatusNotFound {
			t.Fatalf("blocked source on public read %q = %d, want 200 (or the handler 404)", key, rec.Code)
		}
	}
	// The admin scope answers the block — even with a valid admin
	// bearer (the Blocked check runs before the credential checks).
	req := httptest.NewRequest("GET", "/api/settings", nil)
	req.RemoteAddr = peer
	req.Header.Set("Authorization", "Bearer "+testAdminToken)
	rec := httptest.NewRecorder()
	ts.srv.Handler().ServeHTTP(rec, req)
	if rec.Code != http.StatusTooManyRequests {
		t.Fatalf("blocked source on admin scope = %d, want 429", rec.Code)
	}
	if got := rec.Header().Get("Retry-After"); got == "" {
		t.Fatal("throttled admin route carries no Retry-After")
	}
	var eb ErrorBody
	decode(t, testResp{status: rec.Code, body: rec.Body.Bytes(), header: rec.Header()}, &eb)
	if eb.Error != "auth_throttled" {
		t.Fatalf("error code = %q, want auth_throttled", eb.Error)
	}
	// So does the login scope for that peer.
	r := doLoginFrom(ts, peer, nil)
	if r.status != http.StatusTooManyRequests {
		t.Fatalf("blocked source on login = %d, want 429", r.status)
	}
	if got := r.header.Get("Retry-After"); got == "" {
		t.Fatal("throttled login carries no Retry-After")
	}
	// An untouched peer still reads anonymously.
	if r := ts.do("GET", "/api/status", nil, nil); r.status != http.StatusOK {
		t.Fatalf("anonymous status from an untouched peer = %d, want 200", r.status)
	}
}

// TestPassiveAdminRequestsNeverFillThrottle pins the passive-credential
// rule (owner decision 2026-12-31): an admin request that carries NO
// credential at all (lost/expired cookie, restarted browser) answers
// 401 WITHOUT recording a throttle failure. The sweep below runs well
// past the budget, and neither the admin scope nor the public reads
// suffer a block afterwards; a credential-ful failure still records.
func TestPassiveAdminRequestsNeverFillThrottle(t *testing.T) {
	ts := newStack(t, stackOpts{mutate: func(cfg *config.Config) {
		cfg.Limits.AuthThrottle.AttemptsPerMinute = 3
	}})
	// Five credential-less admin GETs — more than the budget of three.
	for i := range 5 {
		r := ts.do("GET", "/api/settings", nil, nil)
		if r.status != http.StatusUnauthorized {
			t.Fatalf("passive admin GET %d = %d, want 401", i+1, r.status)
		}
	}
	// The budget was untouched: a valid credential still works ...
	if r := ts.do("GET", "/api/settings", nil, ts.adminHdr()); r.status != http.StatusOK {
		t.Fatalf("credentialed admin GET after the passive sweep = %d, want 200", r.status)
	}
	// ... and the public reads still answer.
	if r := ts.do("GET", "/api/status", nil, nil); r.status != http.StatusOK {
		t.Fatalf("public read after the passive sweep = %d, want 200", r.status)
	}
	// A credential-ful failure still records: with the budget at 3,
	// three wrong bearers answer 401 and the fourth hits the block.
	wrong := map[string]string{"Authorization": "Bearer test-wrong-token-value"}
	for i := range 3 {
		r := ts.do("GET", "/api/settings", nil, wrong)
		if r.status != http.StatusUnauthorized {
			t.Fatalf("wrong bearer %d = %d, want 401", i+1, r.status)
		}
	}
	if r := ts.do("GET", "/api/settings", nil, wrong); r.status != http.StatusTooManyRequests {
		t.Fatalf("wrong bearer after the budget = %d, want 429", r.status)
	}
}

// TestCredentialFailsRecordAndBlockScopeOnly pins the other side of the
// passive rule (owner decision 2026-12-31): a request that CARRIES a
// credential but fails verification — a wrong bearer, a stale cookie
// value — records the failure and blocks the login/admin scopes for
// that source, while the public reads of the same source stay 200.
func TestCredentialFailsRecordAndBlockScopeOnly(t *testing.T) {
	// A wrong bearer records (budget 1): the next attempt is blocked.
	ts := newStack(t, stackOpts{mutate: func(cfg *config.Config) {
		cfg.Limits.AuthThrottle.AttemptsPerMinute = 1
	}})
	wrong := map[string]string{"Authorization": "Bearer test-wrong-token-value"}
	if r := ts.do("GET", "/api/settings", nil, wrong); r.status != http.StatusUnauthorized {
		t.Fatalf("wrong bearer = %d, want 401", r.status)
	}
	if r := ts.do("GET", "/api/settings", nil, wrong); r.status != http.StatusTooManyRequests {
		t.Fatalf("wrong bearer after the record = %d, want 429 (the scope is blocked)", r.status)
	}
	// The public reads of the same blocked source stay open.
	if r := ts.do("GET", "/api/status", nil, nil); r.status != http.StatusOK {
		t.Fatalf("public read on the blocked source = %d, want 200", r.status)
	}
	// A stale cookie records too: log in, drop the session
	// server-side, then the stale cookie carries a credential that
	// fails verification.
	ts2 := newStack(t, stackOpts{mutate: func(cfg *config.Config) {
		cfg.Limits.AuthThrottle.AttemptsPerMinute = 1
	}})
	cookie := loginCookie(t, ts2)
	ts2.srv.deps.Sessions.Drop(cookie)
	hdr := map[string]string{"Cookie": "hub_session=" + cookie}
	if r := ts2.do("GET", "/api/settings", nil, hdr); r.status != http.StatusUnauthorized {
		t.Fatalf("stale cookie = %d, want 401", r.status)
	}
	if r := ts2.do("GET", "/api/settings", nil, hdr); r.status != http.StatusTooManyRequests {
		t.Fatalf("stale cookie after the record = %d, want 429", r.status)
	}
}

// TestWrongLoginTokenBlocksLoginScopeOnly pins the login side of the
// owner decision 2026-12-31 throttle: failed logins record and block
// /api/login for that source, while the public reads of the same
// source stay 200.
func TestWrongLoginTokenBlocksLoginScopeOnly(t *testing.T) {
	ts := newStack(t, stackOpts{mutate: func(cfg *config.Config) {
		cfg.Limits.AuthThrottle.AttemptsPerMinute = 2
	}})
	const peer = "192.0.2.30:5555"
	for i := range 2 {
		if r := doLoginFrom(ts, peer, nil); r.status != http.StatusUnauthorized {
			t.Fatalf("failed login %d = %d, want 401", i+1, r.status)
		}
	}
	// /api/login is blocked for that peer.
	r := doLoginFrom(ts, peer, nil)
	if r.status != http.StatusTooManyRequests {
		t.Fatalf("login after the budget = %d, want 429", r.status)
	}
	var eb ErrorBody
	decode(t, r, &eb)
	if eb.Error != "auth_throttled" {
		t.Fatalf("error code = %q, want auth_throttled", eb.Error)
	}
	// The public reads of the same peer stay open.
	req := httptest.NewRequest("GET", "/api/status", nil)
	req.RemoteAddr = peer
	rec := httptest.NewRecorder()
	ts.srv.Handler().ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("public read on the blocked peer = %d, want 200", rec.Code)
	}
}
