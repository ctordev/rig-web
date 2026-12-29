// middleware_test.go — the §10.1–§10.2 pipeline tests: body cap,
// auth throttle, the scope split (monitor / login / pprof / proxy /
// admin), admin_ips, the CSRF triple and the no-fallback rule.

package api

import (
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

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

func TestMonitorScope(t *testing.T) {
	// Fail-closed: no monitor token configured.
	closed := newStack(t, stackOpts{noMonitor: true})
	resp := closed.do("GET", "/api/monitor/state", nil, nil)
	if resp.status != http.StatusServiceUnavailable {
		t.Fatalf("no monitor token = %d, want 503", resp.status)
	}
	var eb ErrorBody
	decode(t, resp, &eb)
	if eb.Error != "no_monitor_token" {
		t.Fatalf("error code = %q, want no_monitor_token", eb.Error)
	}

	ts := newStack(t, stackOpts{})
	// Missing and wrong credentials answer 401.
	if r := ts.do("GET", "/api/monitor/state", nil, nil); r.status != http.StatusUnauthorized {
		t.Fatalf("missing monitor credential = %d, want 401", r.status)
	}
	wrong := map[string]string{"Authorization": "Bearer test-wrong-monitor-value"}
	if r := ts.do("GET", "/api/monitor/state", nil, wrong); r.status != http.StatusUnauthorized {
		t.Fatalf("wrong monitor credential = %d, want 401", r.status)
	}
	// The monitor token does NOT unlock the admin scope.
	if r := ts.do("GET", "/api/gateways", nil, ts.monitorHdr()); r.status != http.StatusUnauthorized {
		t.Fatalf("monitor token on admin scope = %d, want 401", r.status)
	}
	// Mutations are rejected inside the monitor scope.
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

// TestWebEventsCookieAuth covers the SSE /api/events mount (§15.2 via
// §17.9 step 11): the admin scope guards it — anonymous and monitor
// credentials answer 401, a valid session passes the scope (the stub
// hub then answers 503, which proves the passage).
func TestWebEventsCookieAuth(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	if r := ts.do("GET", "/api/events", nil, nil); r.status != http.StatusUnauthorized {
		t.Fatalf("anonymous /api/events = %d, want 401", r.status)
	}
	if r := ts.do("GET", "/api/events", nil, ts.monitorHdr()); r.status != http.StatusUnauthorized {
		t.Fatalf("monitor token on /api/events = %d, want 401 (wrong scope)", r.status)
	}
	cookie := loginCookie(t, ts)
	hdr := map[string]string{"Cookie": "hub_session=" + cookie}
	if r := ts.do("GET", "/api/events", nil, hdr); r.status != http.StatusServiceUnavailable {
		t.Fatalf("session cookie on /api/events = %d, want 503 (stub hub past the scope)", r.status)
	}
	// The admin Bearer passes the scope too.
	if r := ts.do("GET", "/api/events", nil, ts.adminHdr()); r.status != http.StatusServiceUnavailable {
		t.Fatalf("admin bearer on /api/events = %d, want 503", r.status)
	}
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
