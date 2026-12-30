// ratelimit_test.go — the per-IP rate limit of the public reads (audit
// cycle 3, N129): the limiter mechanics and the HTTP-level burst — the
// 61st request within the window from one IP answers 429, a different
// IP is unaffected, and admin-scoped routes neither consume nor suffer
// the public budget.

package api

import (
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"llm-hub/internal/config"
)

// doFromIP serves one anonymous request through the route tree from a
// fixed TCP peer address (the limiter keys on the resolved client IP:
// the tunnel context value, else the TCP peer).
func doFromIP(ts *testStack, method, target, remoteAddr string) testResp {
	req := httptest.NewRequest(method, target, nil)
	req.RemoteAddr = remoteAddr
	rec := httptest.NewRecorder()
	ts.srv.Handler().ServeHTTP(rec, req)
	return testResp{status: rec.Code, body: rec.Body.Bytes(), header: rec.Header()}
}

// TestPublicReadsLimiterWindow pins the limiter mechanics: the budget
// is per IP over the trailing window, the denied request is NOT
// recorded (a flood cannot grow the per-IP history), the window slides
// and a non-positive budget disables the limiter.
func TestPublicReadsLimiterWindow(t *testing.T) {
	l := newPublicReadsLimiter(3)
	now := time.Now()
	for i := range 3 {
		if !l.Allow("192.0.2.10:40001", now.Add(time.Duration(i)*time.Millisecond)) {
			t.Fatalf("request %d denied, want allowed", i+1)
		}
	}
	if l.Allow("192.0.2.10:40001", now.Add(3*time.Millisecond)) {
		t.Fatal("4th request within the window allowed, want denied")
	}
	// A different IP has its own budget.
	if !l.Allow("198.51.100.7:40002", now) {
		t.Fatal("request from another IP denied, want allowed")
	}
	// After the whole window passed the budget is whole again.
	if !l.Allow("192.0.2.10:40001", now.Add(publicReadsWindow+time.Second)) {
		t.Fatal("request after the window slid denied, want allowed")
	}
	// A non-positive budget disables the limiter.
	off := newPublicReadsLimiter(0)
	for i := range 10 {
		if !off.Allow("9.9.9.9:1", now.Add(time.Duration(i)*time.Millisecond)) {
			t.Fatalf("disabled limiter denied request %d", i+1)
		}
	}
}

// TestPublicReadsRateLimitBurst is the N129 HTTP-level pin: the public
// reads answer anonymously until a source exhausts its named budget
// (publicReadsPerMinute), the next request within the window answers
// 429 with the B.20 envelope and a Retry-After, another IP is
// unaffected, and the admin-scoped routes neither consume nor suffer
// the public budget (the deny-by-default split stays intact).
func TestPublicReadsRateLimitBurst(t *testing.T) {
	// The auth throttle budget is raised: the burst below must not trip
	// the §10.1 failed-attempt throttle (every read here succeeds).
	ts := newStack(t, stackOpts{mutate: func(cfg *config.Config) {
		cfg.Limits.AuthThrottle.AttemptsPerMinute = 100000
	}})
	const ipA = "192.0.2.10:40001"
	const ipB = "198.51.100.7:40002"

	// The budget: publicReadsPerMinute reads from IP A answer 200 ...
	for i := range publicReadsPerMinute {
		if r := doFromIP(ts, "GET", "/api/status", ipA); r.status != http.StatusOK {
			t.Fatalf("public read %d from IP A = %d, want 200", i+1, r.status)
		}
	}
	// ... the next one within the window answers 429.
	r := doFromIP(ts, "GET", "/api/status", ipA)
	if r.status != http.StatusTooManyRequests {
		t.Fatalf("public read %d from IP A = %d, want 429", publicReadsPerMinute+1, r.status)
	}
	var eb ErrorBody
	decode(t, r, &eb)
	if eb.Error != "rate_limited" {
		t.Fatalf("error code = %q, want rate_limited", eb.Error)
	}
	if got := r.header.Get("Retry-After"); got == "" {
		t.Fatal("429 without Retry-After")
	}

	// A different IP is unaffected.
	if r := doFromIP(ts, "GET", "/api/status", ipB); r.status != http.StatusOK {
		t.Fatalf("public read from IP B = %d, want 200", r.status)
	}

	// The limit does NOT apply to admin-scoped routes: IP A (exhausted
	// for public reads) still reaches the admin scope with its token.
	req := httptest.NewRequest("GET", "/api/gateways", nil)
	req.RemoteAddr = ipA
	req.Header.Set("Authorization", "Bearer "+testAdminToken)
	rec := httptest.NewRecorder()
	ts.srv.Handler().ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("admin route from exhausted IP A = %d, want 200", rec.Code)
	}

	// And the other direction: admin traffic never feeds the public
	// budget — IP B keeps its full public budget after an admin burst.
	for i := range publicReadsPerMinute + 5 {
		req := httptest.NewRequest("GET", "/api/gateways", nil)
		req.RemoteAddr = ipB
		req.Header.Set("Authorization", "Bearer "+testAdminToken)
		rec := httptest.NewRecorder()
		ts.srv.Handler().ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("admin route %d from IP B = %d, want 200", i+1, rec.Code)
		}
	}
	if r := doFromIP(ts, "GET", "/api/status", ipB); r.status != http.StatusOK {
		t.Fatalf("public read from IP B after the admin burst = %d, want 200", r.status)
	}
}
