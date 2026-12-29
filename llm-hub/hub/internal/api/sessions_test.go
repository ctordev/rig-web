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
