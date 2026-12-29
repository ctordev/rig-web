// audit_test.go — the audit trail endpoint (§10.3, B.16): newest
// first, RFC3339 timestamps, the limit parameter and the diff
// pass-through.

package api

import (
	"net/http"
	"testing"
	"time"

	"llm-hub/internal/usage"
)

func TestAuditOrderingAndFormat(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	// Seed three rows with pinned timestamps (the journal defaults
	// TS=now only when the entry carries none).
	ts.journal.Audit(usage.AuditEntry{TS: 1000, Actor: "admin", IP: "192.0.2.1", Method: "PUT", Path: "/api/policy",
		Diff: map[string]usage.DiffField{"on_exhausted": {Before: "fallback", After: "reject"}}})
	ts.journal.Audit(usage.AuditEntry{TS: 1001, Actor: "web", IP: "192.0.2.2", Method: "DELETE", Path: "/api/gateways/gateway-b"})
	ts.journal.Audit(usage.AuditEntry{TS: 1002, Actor: "admin", IP: "192.0.2.1", Method: "POST", Path: "/api/aliases",
		Diff: map[string]usage.DiffField{"id": {After: "backup"}}})

	resp := ts.do("GET", "/api/audit", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/audit = %d, want 200", resp.status)
	}
	var rows []auditJSON
	decode(t, resp, &rows)
	if len(rows) != 3 {
		t.Fatalf("audit rows = %d, want 3", len(rows))
	}
	// Newest first.
	if rows[0].Path != "/api/aliases" || rows[1].Path != "/api/gateways/gateway-b" || rows[2].Path != "/api/policy" {
		t.Fatalf("audit order wrong: %+v", rows)
	}
	// ts is RFC3339 on the wire.
	for _, row := range rows {
		if _, err := time.Parse(time.RFC3339, row.TS); err != nil {
			t.Fatalf("audit ts %q: %v", row.TS, err)
		}
	}
	// The diff travels verbatim.
	if rows[0].Diff["id"].After != "backup" {
		t.Fatalf("diff pass-through lost: %+v", rows[0].Diff)
	}
	before, ok := rows[2].Diff["on_exhausted"].Before.(string)
	if !ok || before != "fallback" {
		t.Fatalf("diff before value lost: %+v", rows[2].Diff)
	}
}

func TestAuditLimit(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	for i := range 5 {
		ts.journal.Audit(usage.AuditEntry{TS: int64(2000 + i), Actor: "admin", Method: "GET", Path: "/api/stats"})
	}
	// An explicit limit caps the rows.
	resp := ts.do("GET", "/api/audit?limit=2", nil, ts.adminHdr())
	var rows []auditJSON
	decode(t, resp, &rows)
	if len(rows) != 2 {
		t.Fatalf("limit=2 returned %d rows", len(rows))
	}
	// The newest two survive.
	if rows[0].TS != time.Unix(2004, 0).Format(time.RFC3339) {
		t.Fatalf("limit kept the wrong rows: %+v", rows)
	}
	// A malformed limit is a 400 fence.
	if r := ts.do("GET", "/api/audit?limit=abc", nil, ts.adminHdr()); r.status != http.StatusBadRequest {
		t.Fatalf("limit=abc = %d, want 400", r.status)
	}
	// An over-max limit clamps to the maximum (no error).
	if r := ts.do("GET", "/api/audit?limit=100000", nil, ts.adminHdr()); r.status != http.StatusOK {
		t.Fatalf("over-max limit = %d, want 200", r.status)
	}
}

func TestAuditRequiresAdmin(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	if r := ts.do("GET", "/api/audit", nil, nil); r.status != http.StatusUnauthorized {
		t.Fatalf("audit without credential = %d, want 401", r.status)
	}
}

// TestAuditActors is the §15.2 guard: the audit row carries the right
// actor on real requests — "web" for a cookie mutation (with the CSRF
// triple), "admin" for a Bearer mutation — and no credential value
// ever reaches the actor or the response body.
func TestAuditActors(t *testing.T) {
	ts := newStack(t, baseConfig(nil))

	// The web actor: a cookie mutation with the CSRF triple.
	cookie := loginCookie(t, ts)
	hdr := map[string]string{
		"Cookie":   "hub_session=" + cookie,
		"X-Hub-UI": "1",
		"Origin":   "http://example.com",
	}
	if r := ts.do("DELETE", "/api/aliases/smart", nil, hdr); r.status != http.StatusNoContent {
		t.Fatalf("cookie mutation = %d, want 204", r.status)
	}
	// The admin actor: a Bearer mutation.
	if r := ts.do("DELETE", "/api/gateways/gateway-b", nil, ts.adminHdr()); r.status != http.StatusNoContent {
		t.Fatalf("bearer mutation = %d, want 204", r.status)
	}

	resp := ts.do("GET", "/api/audit?limit=100", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/audit = %d, want 200", resp.status)
	}
	var rows []auditJSON
	decode(t, resp, &rows)
	if len(rows) != 2 {
		t.Fatalf("audit rows = %d, want 2", len(rows))
	}
	seen := map[string]string{}
	for _, row := range rows {
		seen[row.Path] = row.Actor
		// The actor is one of the two named roles — never a
		// credential value.
		if row.Actor != "admin" && row.Actor != "web" {
			t.Fatalf("unexpected audit actor %q", row.Actor)
		}
		if contains(row.Actor, testAdminToken) || contains(row.Actor, testMonitorToken) {
			t.Fatal("audit actor carries a credential value")
		}
	}
	if seen["/api/aliases/smart"] != "web" {
		t.Fatalf("cookie mutation actor = %q, want web", seen["/api/aliases/smart"])
	}
	if seen["/api/gateways/gateway-b"] != "admin" {
		t.Fatalf("bearer mutation actor = %q, want admin", seen["/api/gateways/gateway-b"])
	}
	// No credential value anywhere in the audit response.
	if contains(string(resp.body), testAdminToken) || contains(string(resp.body), testMonitorToken) {
		t.Fatal("audit response carries a credential value")
	}
}

// TestAuditLimitDefaults pins the two limit constants (audit.go): the
// default answers exactly the newest 100 rows; an over-max explicit
// limit clamps to 1000.
func TestAuditLimitDefaults(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	for i := range 1001 {
		ts.journal.Audit(usage.AuditEntry{
			TS:     int64(i + 1),
			Actor:  "admin",
			IP:     "192.0.2.1",
			Method: "GET",
			Path:   "/api/stats",
		})
	}

	// The default limit returns exactly 100 rows, newest first.
	resp := ts.do("GET", "/api/audit", nil, ts.adminHdr())
	var rows []auditJSON
	decode(t, resp, &rows)
	if len(rows) != 100 {
		t.Fatalf("default limit returned %d rows, want 100", len(rows))
	}
	if rows[0].TS != time.Unix(1001, 0).Format(time.RFC3339) {
		t.Fatalf("newest row = %q, want ts 1001", rows[0].TS)
	}
	if rows[99].TS != time.Unix(902, 0).Format(time.RFC3339) {
		t.Fatalf("oldest kept row = %q, want ts 902", rows[99].TS)
	}

	// An explicit limit over the maximum clamps to 1000 rows.
	resp = ts.do("GET", "/api/audit?limit=5000", nil, ts.adminHdr())
	decode(t, resp, &rows)
	if len(rows) != 1000 {
		t.Fatalf("clamped limit returned %d rows, want 1000", len(rows))
	}
	if rows[999].TS != time.Unix(2, 0).Format(time.RFC3339) {
		t.Fatalf("oldest clamped row = %q, want ts 2", rows[999].TS)
	}
}

// TestLoginLogoutNotAudited is the §10.3 exemption guard: the login +
// logout cycle leaves no audit rows behind.
func TestLoginLogoutNotAudited(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	cookie := loginCookie(t, ts)
	hdr := map[string]string{
		"Cookie":   "hub_session=" + cookie,
		"X-Hub-UI": "1",
		"Origin":   "http://example.com",
	}
	if r := ts.do("POST", "/api/logout", nil, hdr); r.status != http.StatusNoContent {
		t.Fatalf("logout = %d, want 204", r.status)
	}
	resp := ts.do("GET", "/api/audit?limit=100", nil, ts.adminHdr())
	var rows []auditJSON
	decode(t, resp, &rows)
	if len(rows) != 0 {
		t.Fatalf("login/logout cycle audited %d rows, want 0", len(rows))
	}
}
