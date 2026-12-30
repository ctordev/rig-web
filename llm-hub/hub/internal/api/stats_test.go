// stats_test.go — the statistics group (§10.4, B.11, B.12): totals
// and windows, session aggregates, speeds, prices, the journal reset
// and toolcall stats.

package api

import (
	"net/http"
	"testing"
	"time"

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

// TestStatsSessionsEnvelope pins GET /api/stats/sessions (§9.1 session
// aggregates, registry N58): the endpoint serves the journal's
// SessionAggregates query — the A.3-sanctioned SessionAggregate
// envelope over masked hash prefixes, no content. Session-less rows
// never appear; probe sessions stay out unless include_probes is set.
func TestStatsSessionsEnvelope(t *testing.T) {
	ts := newStack(t, baseConfig(nil))

	// An empty journal answers a bare empty array, never null.
	resp := ts.do("GET", "/api/stats/sessions?window=all", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/stats/sessions = %d, want 200", resp.status)
	}
	if string(resp.body) != "[]\n" {
		t.Fatalf("empty body = %q, want []", resp.body)
	}

	// Seed through the async journal worker (the same entry point the
	// proxy uses); sess-A spans two rows with an alias change.
	now := time.Now().Unix()
	record := func(r usage.Record) { ts.journal.Record(r) }
	record(usage.Record{TS: now - 2, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
		PromptTokens: 1000, CompletionTokens: 500, CachedTokens: 200,
		Session: "sess-A", Alias: "alias-1", AgentClass: "scout"})
	record(usage.Record{TS: now - 1, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
		PromptTokens: 100, Session: "sess-A", Alias: "alias-2", AgentClass: "scout"})
	record(usage.Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
		PromptTokens: 10, CompletionTokens: 10, Session: "sess-B"})
	// Session-less rows never appear.
	record(usage.Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
		PromptTokens: 99999})
	// Probe sessions stay out unless include_probes is set.
	record(usage.Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "probe", Status: 200,
		PromptTokens: 7777, Session: "sess-C"})

	var rows []usage.SessionAggregate
	deadline := time.Now().Add(5 * time.Second)
	for {
		resp = ts.do("GET", "/api/stats/sessions?window=all", nil, ts.adminHdr())
		if resp.status != http.StatusOK {
			t.Fatalf("GET /api/stats/sessions = %d, want 200", resp.status)
		}
		decode(t, resp, &rows)
		if len(rows) >= 2 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("session aggregates never landed (rows = %d)", len(rows))
		}
		time.Sleep(10 * time.Millisecond)
	}

	// Ordering: most requests first — sess-A (2) above sess-B (1).
	if rows[0].Session != "sess-A" || rows[1].Session != "sess-B" {
		t.Fatalf("sessions = %v, want [sess-A sess-B]", rows)
	}
	if rows[0].Requests != 2 || rows[0].Tokens != 1600 {
		t.Errorf("sess-A requests/tokens = %d/%d, want 2/1600", rows[0].Requests, rows[0].Tokens)
	}
	// Alias and class come from the most recent row of the session.
	if rows[0].Alias != "alias-2" || rows[0].Class != "scout" {
		t.Errorf("sess-A alias/class = %q/%q, want alias-2/scout", rows[0].Alias, rows[0].Class)
	}
	for _, row := range rows {
		if row.Session == "sess-C" {
			t.Fatal("probe session sess-C leaked into the aggregates without include_probes")
		}
	}

	// The wire shape is the A.3 fence: exactly the six SessionAggregate
	// keys (alias/agent_class are set here, so omitempty keeps them).
	var raw []map[string]any
	decode(t, resp, &raw)
	if len(raw) != len(rows) {
		t.Fatalf("raw rows = %d, decoded rows = %d", len(raw), len(rows))
	}
	for _, want := range []string{"session", "requests", "tokens", "cost_usd", "alias", "agent_class"} {
		if _, ok := raw[0][want]; !ok {
			t.Errorf("response row is missing the fence key %q: %v", want, raw[0])
		}
	}
	if len(raw[0]) != 6 {
		t.Errorf("response row keys = %v, want exactly the six fence keys", raw[0])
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
