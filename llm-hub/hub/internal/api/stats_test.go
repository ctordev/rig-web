// stats_test.go — the statistics group (§10.4, B.11, B.12): totals
// and windows, speeds, prices, the journal reset and toolcall stats.

package api

import (
	"net/http"
	"testing"

	"llm-hub/internal/config"
	"llm-hub/internal/usage"
)

func TestStatsWindow(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	// The default window answers 200 with the totals envelope.
	resp := ts.do("GET", "/api/stats", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/stats = %d, want 200", resp.status)
	}
	var res usage.StatsResult
	decode(t, resp, &res)

	// An explicit window works too.
	if r := ts.do("GET", "/api/stats?window=yesterday", nil, ts.adminHdr()); r.status != http.StatusOK {
		t.Fatalf("window=yesterday = %d, want 200", r.status)
	}
	// An unknown window is a 400 fence.
	r := ts.do("GET", "/api/stats?window=bogus", nil, ts.adminHdr())
	if r.status != http.StatusBadRequest {
		t.Fatalf("window=bogus = %d, want 400", r.status)
	}
	var eb ErrorBody
	decode(t, r, &eb)
	if eb.Error != "malformed_request" {
		t.Fatalf("error code = %q, want malformed_request", eb.Error)
	}
}

func TestStatsSpeedsEnvelope(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	resp := ts.do("GET", "/api/stats/speeds", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/stats/speeds = %d, want 200", resp.status)
	}
	var env struct {
		Models []usage.ModelSpeed `json:"models"`
	}
	decode(t, resp, &env)
	if env.Models == nil {
		t.Fatal("models marshalled as null, want []")
	}
}

func TestPricesRoundTrip(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	// GET answers the empty table (never null).
	resp := ts.do("GET", "/api/stats/prices", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET prices = %d, want 200", resp.status)
	}
	if string(resp.body) != "{}\n" {
		t.Fatalf("empty prices body = %q, want {}", resp.body)
	}

	// PUT replaces the table; the journal copy follows (cost math).
	body := map[string]config.Price{
		"gateway-a/model-pro": {InPerM: 3.0, OutPerM: 15.0, CachePerM: 0.3},
	}
	resp = ts.do("PUT", "/api/stats/prices", body, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("PUT prices = %d, want 200 (body %q)", resp.status, resp.body)
	}
	resp = ts.do("GET", "/api/stats/prices", nil, ts.adminHdr())
	var got map[string]config.Price
	decode(t, resp, &got)
	if len(got) != 1 || got["gateway-a/model-pro"].OutPerM != 15.0 {
		t.Fatalf("prices after write = %+v", got)
	}
	assertAuditHas(t, ts, "PUT", "/api/stats/prices", func(diff map[string]auditDiffField) bool {
		// The prices diff names the changed model entries directly.
		_, ok := diff["gateway-a/model-pro"]
		return ok
	})

	// A malformed price entry fails the strict decoder.
	bad := ts.do("PUT", "/api/stats/prices", `{"gateway-a/model-pro":{"in_per_m":1,"bogus":2}}`, ts.adminHdr())
	if bad.status != http.StatusBadRequest {
		t.Fatalf("malformed price entry = %d, want 400", bad.status)
	}
}

func TestStatsReset(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	resp := ts.do("POST", "/api/stats/reset", nil, ts.adminHdr())
	if resp.status != http.StatusNoContent {
		t.Fatalf("POST /api/stats/reset = %d, want 204", resp.status)
	}
	// The reset is audited with the affected scope.
	assertAuditHas(t, ts, "POST", "/api/stats/reset", func(diff map[string]auditDiffField) bool {
		f, ok := diff["id"]
		return ok && f.After == "stats"
	})
}

func TestToolCalls(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	resp := ts.do("GET", "/api/toolcalls", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/toolcalls = %d, want 200", resp.status)
	}
	var res usage.ToolCallStats
	decode(t, resp, &res)
	if r := ts.do("GET", "/api/toolcalls?window=bogus", nil, ts.adminHdr()); r.status != http.StatusBadRequest {
		t.Fatalf("toolcalls window=bogus = %d, want 400", r.status)
	}
}
