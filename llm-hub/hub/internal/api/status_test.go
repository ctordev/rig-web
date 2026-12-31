// status_test.go — GET /api/status (§10.4, B.6): the assembled state
// snapshot — gateway rows with unlimited budgets, runtime metrics and
// the relay summary.

package api

import (
	"net/http"
	"testing"
	"time"

	"llm-hub/internal/version"
)

func TestStatusShape(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	resp := ts.do("GET", "/api/status", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/status = %d, want 200", resp.status)
	}
	var st statusResponse
	decode(t, resp, &st)

	// The version block carries the subproject version (the
	// llm-hub/VERSION stamp of the binary; "dev" in an unstamped test
	// build) — owner directive 2026-12-31.
	if st.Version != version.Version || st.Version == "" {
		t.Fatalf("status version = %q, want %q", st.Version, version.Version)
	}
	if st.Commit != version.Commit {
		t.Fatalf("status commit = %q, want %q", st.Commit, version.Commit)
	}
	if !contains(string(resp.body), `"version"`) {
		t.Fatalf("status body carries no version field: %s", resp.body)
	}

	// server_time is RFC3339.
	if _, err := time.Parse(time.RFC3339, st.ServerTime); err != nil {
		t.Fatalf("server_time %q: %v", st.ServerTime, err)
	}
	// One row per configured gateway, with the unlimited-budget wire
	// form (-1 remainders) for a gateway without a budget entry.
	if len(st.Gateways) != 2 {
		t.Fatalf("gateway rows = %d, want 2", len(st.Gateways))
	}
	for _, gw := range st.Gateways {
		if gw.Budget.DailyTokensLimit != -1 || gw.Budget.MonthlyCostLimitUSD != -1 {
			t.Fatalf("gateway %s budget = %+v, want -1 limits", gw.ID, gw.Budget)
		}
		if gw.Status == "" {
			t.Fatalf("gateway %s carries no status", gw.ID)
		}
	}
	// The runtime block is populated.
	if st.Runtime.Goroutines <= 0 || st.Runtime.HeapBytes == 0 {
		t.Fatalf("runtime block = %+v", st.Runtime)
	}
	// The relay stub reports disabled.
	if st.Relay.Enabled || st.Relay.Connected {
		t.Fatalf("relay summary = %+v, want disabled", st.Relay)
	}
	// Models and switches arrays are present (never null on the wire).
	if st.Models == nil || st.Switches == nil || st.Routes == nil {
		t.Fatal("status arrays marshalled as null")
	}
}

// TestStatusPublicRead pins the owner decision 2026-12-30 split: GET
// /api/status is a public read — it answers 200 without any credential.
func TestStatusPublicRead(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	if r := ts.do("GET", "/api/status", nil, nil); r.status != http.StatusOK {
		t.Fatalf("status without credential = %d, want 200 (public read)", r.status)
	}
}
