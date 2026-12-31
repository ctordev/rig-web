// login_test.go — the web session endpoints (§10.2, B.2): the login
// body, the cookie flags and the logout semantics.

package api

import (
	"net/http"
	"strings"
	"testing"

	"llm-hub/internal/config"
)

func TestLoginSuccessSetsSessionCookie(t *testing.T) {
	ts := newStack(t, stackOpts{})
	resp := ts.do("POST", "/api/login", map[string]string{"admin_token": testAdminToken}, nil)
	if resp.status != http.StatusNoContent {
		t.Fatalf("login = %d, want 204 (body %q)", resp.status, resp.body)
	}
	cookies := resp.header.Values("Set-Cookie")
	if len(cookies) != 1 {
		t.Fatalf("Set-Cookie count = %d, want 1", len(cookies))
	}
	c := cookies[0]
	for _, want := range []string{
		"hub_session=",
		"Path=/",
		"HttpOnly",
		"Secure",
		"SameSite=Strict",
		// The default configuration carries session_ttl_s=0 (no forced
		// expiry, owner directive 2026-12-31): the cookie gets the long
		// fixed Max-Age (noExpiryCookieMaxAgeS, 10 years) so it survives
		// browser restarts; revocation is the only kill switch.
		"Max-Age=315360000",
	} {
		if !strings.Contains(c, want) {
			t.Fatalf("cookie %q missing %q", c, want)
		}
	}
}

// TestLoginCookieMaxAgeFollowsConfigTTL covers the positive-TTL half
// of the session_ttl_s rule (§10.2): a configured TTL becomes the
// cookie Max-Age verbatim — the handler reads the configuration
// snapshot at call time, not at import.
func TestLoginCookieMaxAgeFollowsConfigTTL(t *testing.T) {
	ts := newStack(t, stackOpts{mutate: func(cfg *config.Config) {
		cfg.SessionTTLS = 3600
	}})
	resp := ts.do("POST", "/api/login", map[string]string{"admin_token": testAdminToken}, nil)
	if resp.status != http.StatusNoContent {
		t.Fatalf("login = %d, want 204 (body %q)", resp.status, resp.body)
	}
	c := resp.header.Get("Set-Cookie")
	if !strings.Contains(c, "Max-Age=3600") {
		t.Fatalf("cookie %q missing Max-Age=3600 (the configured session_ttl_s)", c)
	}
}

func TestLoginWrongAndEmptyTokens(t *testing.T) {
	ts := newStack(t, stackOpts{})
	for _, body := range []any{
		map[string]string{"admin_token": "test-wrong-token-value"},
		map[string]string{"admin_token": ""},
	} {
		resp := ts.do("POST", "/api/login", body, nil)
		if resp.status != http.StatusUnauthorized {
			t.Fatalf("login %v = %d, want 401", body, resp.status)
		}
		var eb ErrorBody
		decode(t, resp, &eb)
		if eb.Error != "invalid_credentials" {
			t.Fatalf("error code = %q, want invalid_credentials", eb.Error)
		}
	}
}

func TestLoginMalformedBody(t *testing.T) {
	ts := newStack(t, stackOpts{})
	for _, body := range []string{
		"not json",
		`{"admin_token":"x","bogus":1}`, // strict decoding
		``,
	} {
		resp := ts.do("POST", "/api/login", body, nil)
		if resp.status != http.StatusBadRequest {
			t.Fatalf("login body %q = %d, want 400", body, resp.status)
		}
		var eb ErrorBody
		decode(t, resp, &eb)
		if eb.Error != "malformed_request" {
			t.Fatalf("error code = %q, want malformed_request", eb.Error)
		}
	}
}

func TestLogoutDropsSession(t *testing.T) {
	ts := newStack(t, stackOpts{})
	cookie := loginCookie(t, ts)

	// Logout is a cookie mutation: it carries the CSRF triple (§10.2).
	hdr := map[string]string{
		"Cookie":   "hub_session=" + cookie,
		"X-Hub-UI": "1",
		"Origin":   "http://example.com",
	}
	resp := ts.do("POST", "/api/logout", nil, hdr)
	if resp.status != http.StatusNoContent {
		t.Fatalf("logout = %d, want 204", resp.status)
	}
	c := resp.header.Get("Set-Cookie")
	if !strings.Contains(c, "hub_session=") || !strings.Contains(c, "Max-Age=0") {
		t.Fatalf("logout cookie = %q, want a cleared hub_session", c)
	}

	// The dropped session no longer authenticates.
	if r := ts.do("GET", "/api/gateways", nil, map[string]string{"Cookie": "hub_session=" + cookie}); r.status != http.StatusUnauthorized {
		t.Fatalf("dropped session still works: %d, want 401", r.status)
	}
}

func TestLogoutWithoutSessionIsIdempotent(t *testing.T) {
	ts := newStack(t, stackOpts{})
	if r := ts.do("POST", "/api/logout", nil, ts.adminHdr()); r.status != http.StatusNoContent {
		t.Fatalf("logout without cookie = %d, want 204", r.status)
	}
}

func TestSessionCookieAuthenticates(t *testing.T) {
	ts := newStack(t, stackOpts{mutate: nil})
	cookie := loginCookie(t, ts)
	if r := ts.do("GET", "/api/gateways", nil, map[string]string{"Cookie": "hub_session=" + cookie}); r.status != http.StatusOK {
		t.Fatalf("cookie read = %d, want 200", r.status)
	}
}
