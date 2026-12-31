// sessions_test.go — the session listing and the manual pin reset
// (§10.4, B.7): the RFC3339 conversion, the window parameter and the
// drop semantics.

package api

import (
	"net/http"
	"testing"
	"time"

	"llm-hub/internal/router"
)

func TestSessionsEmpty(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	resp := ts.do("GET", "/api/sessions", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/sessions = %d, want 200", resp.status)
	}
	var rows []SessionJSON
	decode(t, resp, &rows)
	if len(rows) != 0 {
		t.Fatalf("fresh stack reports sessions: %+v", rows)
	}
}

func TestSessionsWindowParsing(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	if r := ts.do("GET", "/api/sessions?window_s=abc", nil, ts.adminHdr()); r.status != http.StatusBadRequest {
		t.Fatalf("bad window_s = %d, want 400", r.status)
	}
	// A valid window on an empty router answers [].
	if r := ts.do("GET", "/api/sessions?window_s=600", nil, ts.adminHdr()); r.status != http.StatusOK {
		t.Fatalf("valid window_s = %d, want 200", r.status)
	}
}

func TestSessionsListingAndDrop(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	// Seed one session through the router: a resolved request pins it.
	_, err := ts.router.Select("smart", router.SessionKeyResult{Key: "test-session-key-0001"})
	if err != nil {
		t.Fatalf("router.Select: %v", err)
	}
	resp := ts.do("GET", "/api/sessions", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/sessions = %d, want 200", resp.status)
	}
	var rows []SessionJSON
	decode(t, resp, &rows)
	if len(rows) != 1 {
		t.Fatalf("sessions = %d, want 1 (body %q)", len(rows), resp.body)
	}
	row := rows[0]
	if row.Alias != "smart" || row.Gateway != "gateway-a" && row.Gateway != "gateway-b" {
		t.Fatalf("session row = %+v", row)
	}
	// The timestamps are RFC3339 on the wire.
	for _, ts2 := range []string{row.FirstTS, row.LastTS} {
		if _, err := time.Parse(time.RFC3339, ts2); err != nil {
			t.Fatalf("session timestamp %q: %v", ts2, err)
		}
	}
	// The key leaves the router masked (never the raw key).
	if contains(string(resp.body), "test-session-key-0001") {
		t.Fatal("raw session key leaked into the response")
	}

	// Drop by the masked prefix shown in the listing.
	del := ts.do("DELETE", "/api/sessions/"+row.Key, nil, ts.adminHdr())
	if del.status != http.StatusNoContent {
		t.Fatalf("DELETE session = %d, want 204 (body %q)", del.status, del.body)
	}
	assertAuditHas(t, ts, "DELETE", "/api/sessions/"+row.Key, func(diff map[string]auditDiffField) bool {
		f, ok := diff["id"]
		return ok && f.After == row.Key
	})
	resp = ts.do("GET", "/api/sessions", nil, ts.adminHdr())
	decode(t, resp, &rows)
	if len(rows) != 0 {
		t.Fatalf("sessions after drop = %d, want 0", len(rows))
	}
}

func TestDropUnknownSession(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	resp := ts.do("DELETE", "/api/sessions/deadbeef", nil, ts.adminHdr())
	if resp.status != http.StatusNotFound {
		t.Fatalf("DELETE unknown session = %d, want 404", resp.status)
	}
	var eb ErrorBody
	decode(t, resp, &eb)
	if eb.Error != "not_found" {
		t.Fatalf("error code = %q, want not_found", eb.Error)
	}
}

// ---------------------------------------------------------------------
// POST /api/sessions/revoke — the web session revocation kill switch
// (§10.2): distinct from the pin-session routes above, this kills the
// hub_session rows of the session store.

// TestSessionsRevokeKeepsCallerSession is the handler test: the
// cookie-authenticated caller revokes every other web session and
// keeps its own — asserted through the store AND through follow-up
// authenticated reads (the revoked cookies answer 401, the caller's
// still works). The mutation carries the §10.2 CSRF triple.
func TestSessionsRevokeKeepsCallerSession(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	// Three browser sessions: the caller and two others.
	caller := loginCookie(t, ts)
	otherA := loginCookie(t, ts)
	otherB := loginCookie(t, ts)

	hdr := map[string]string{
		"Cookie":   "hub_session=" + caller,
		"X-Hub-UI": "1",
		"Origin":   "http://example.com",
	}
	resp := ts.do("POST", "/api/sessions/revoke", nil, hdr)
	if resp.status != http.StatusNoContent {
		t.Fatalf("POST /api/sessions/revoke = %d, want 204 (body %q)", resp.status, resp.body)
	}

	// The store keeps exactly the caller's session.
	store := ts.srv.deps.Sessions
	if !store.Valid(caller) {
		t.Error("the caller's session must survive the revocation")
	}
	if store.Valid(otherA) || store.Valid(otherB) {
		t.Error("the other sessions must be revoked")
	}

	// Follow-up reads: the caller's cookie still authenticates, the
	// revoked ones answer 401.
	if r := ts.do("GET", "/api/gateways", nil, map[string]string{"Cookie": "hub_session=" + caller}); r.status != http.StatusOK {
		t.Fatalf("caller cookie after the revoke = %d, want 200", r.status)
	}
	for _, other := range []string{otherA, otherB} {
		if r := ts.do("GET", "/api/gateways", nil, map[string]string{"Cookie": "hub_session=" + other}); r.status != http.StatusUnauthorized {
			t.Fatalf("revoked cookie = %d, want 401", r.status)
		}
	}

	// Audited like every other mutation (§10.3).
	assertAuditHas(t, ts, "POST", "/api/sessions/revoke", func(diff map[string]auditDiffField) bool {
		f, ok := diff["id"]
		return ok && f.After == "web-sessions"
	})
}

// TestSessionsRevokeUnauthenticated covers the admin scope: a POST
// without any credential answers 401 before the handler runs, and the
// store stays untouched.
func TestSessionsRevokeUnauthenticated(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	cookie := loginCookie(t, ts)
	resp := ts.do("POST", "/api/sessions/revoke", nil, nil)
	if resp.status != http.StatusUnauthorized {
		t.Fatalf("unauthenticated revoke = %d, want 401", resp.status)
	}
	var eb ErrorBody
	decode(t, resp, &eb)
	if eb.Error != "unauthorized" {
		t.Fatalf("error code = %q, want unauthorized", eb.Error)
	}
	if !ts.srv.deps.Sessions.Valid(cookie) {
		t.Error("the rejected request must not revoke anything")
	}
}

// TestSessionsRevokeRequiresCSRFTriple covers the §10.2 CSRF rule for
// the cookie mutation: a valid cookie WITHOUT the triple answers 403
// csrf_rejected and revokes nothing.
func TestSessionsRevokeRequiresCSRFTriple(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	caller := loginCookie(t, ts)
	other := loginCookie(t, ts)

	// The cookie only — no X-Hub-UI header, no Origin.
	resp := ts.do("POST", "/api/sessions/revoke", nil, map[string]string{
		"Cookie": "hub_session=" + caller,
	})
	if resp.status != http.StatusForbidden {
		t.Fatalf("cookie revoke without the triple = %d, want 403", resp.status)
	}
	var eb ErrorBody
	decode(t, resp, &eb)
	if eb.Error != "csrf_rejected" {
		t.Fatalf("error code = %q, want csrf_rejected", eb.Error)
	}
	if !ts.srv.deps.Sessions.Valid(caller) || !ts.srv.deps.Sessions.Valid(other) {
		t.Error("the rejected request must not revoke anything")
	}
}

// TestSessionsRevokeBearerRevokesAll documents the Bearer path: a CLI
// caller carries no cookie, so no session is kept — every web session
// goes (the admin scope accepts the Bearer token without the CSRF
// triple).
func TestSessionsRevokeBearerRevokesAll(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	cookie := loginCookie(t, ts)
	if r := ts.do("POST", "/api/sessions/revoke", nil, ts.adminHdr()); r.status != http.StatusNoContent {
		t.Fatalf("bearer revoke = %d, want 204", r.status)
	}
	if ts.srv.deps.Sessions.Valid(cookie) {
		t.Error("the Bearer revoke must revoke every web session (no cookie to keep)")
	}
}
