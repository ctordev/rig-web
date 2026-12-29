// history_test.go — the ring seed endpoint (§10.4, B.13): the points
// array and the window parameter.

package api

import (
	"net/http"
	"testing"

	"llm-hub/internal/events"
)

func TestHistoryEmptyRing(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	resp := ts.do("GET", "/api/history", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/history = %d, want 200", resp.status)
	}
	var pts []events.Point
	decode(t, resp, &pts)
	if pts == nil {
		t.Fatal("empty ring marshalled as null, want []")
	}
}

func TestHistoryWindowParsing(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	if r := ts.do("GET", "/api/history?window_s=abc", nil, ts.adminHdr()); r.status != http.StatusBadRequest {
		t.Fatalf("bad window_s = %d, want 400", r.status)
	}
	// A missing or non-positive window returns the whole ring (§9.2);
	// on an empty ring both forms answer [].
	for _, target := range []string{"/api/history", "/api/history?window_s=600", "/api/history?window_s=0"} {
		if r := ts.do("GET", target, nil, ts.adminHdr()); r.status != http.StatusOK {
			t.Fatalf("%s = %d, want 200", target, r.status)
		}
	}
}
