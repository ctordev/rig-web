// settings_test.go — the settings endpoint (§10.4, B.5): only the
// health and limits blocks, wholesale replacement, narrowed audit.

package api

import (
	"net/http"
	"reflect"
	"testing"

	"llm-hub/internal/config"
)

func TestGetSettings(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	resp := ts.do("GET", "/api/settings", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/settings = %d, want 200", resp.status)
	}
	var got settingsJSON
	decode(t, resp, &got)
	want := config.Defaults()
	if !reflect.DeepEqual(got.Health, want.Health) {
		t.Fatalf("health block = %+v, want the §5.2 defaults", got.Health)
	}
	if got.Limits != want.Limits {
		t.Fatalf("limits block = %+v, want the §5.2 defaults", got.Limits)
	}
	// The endpoint manages nothing else: no gateways on the wire.
	if contains(string(resp.body), "gateway") {
		t.Fatal("settings response carries non-settings content")
	}
}

func TestPutSettingsNarrowsAudit(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	snap := ts.mgr.Snapshot()
	body := settingsJSON{
		Health: config.Health{
			ProbesEnabled:        snap.Health.ProbesEnabled,
			ProbeIntervalS:       90, // the only changed field
			ProbeMaxTokens:       snap.Health.ProbeMaxTokens,
			ProbeDailyTokenCap:   snap.Health.ProbeDailyTokenCap,
			FailThreshold:        snap.Health.FailThreshold,
			RecoverThreshold:     snap.Health.RecoverThreshold,
			RetryStatuses:        snap.Health.RetryStatuses,
			ModelsRefreshS:       snap.Health.ModelsRefreshS,
			DegradedErrorRatePct: snap.Health.DegradedErrorRatePct,
			DegradedWindowS:      snap.Health.DegradedWindowS,
		},
		Limits: snap.Limits,
	}
	resp := ts.do("PUT", "/api/settings", body, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("PUT /api/settings = %d, want 200 (body %q)", resp.status, resp.body)
	}
	if got := ts.mgr.Snapshot().Health.ProbeIntervalS; got != 90 {
		t.Fatalf("probe_interval_s after write = %v, want 90", got)
	}
	// The audit diff narrows to the changed leaf only (B.16).
	assertAuditHas(t, ts, "PUT", "/api/settings", func(diff map[string]auditDiffField) bool {
		f, ok := diff["health"]
		if !ok {
			return false
		}
		before, ok1 := f.Before.(map[string]any)
		after, ok2 := f.After.(map[string]any)
		if !ok1 || !ok2 {
			return false
		}
		_, onlyChanged := before["probe_interval_s"]
		return onlyChanged && len(before) == 1 && len(after) == 1
	})
}

func TestPutSettingsValidationFences(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	// Unknown fields fail the strict decoder.
	resp := ts.do("PUT", "/api/settings", `{"health":{"bogus":1},"limits":{}}`, ts.adminHdr())
	if resp.status != http.StatusBadRequest {
		t.Fatalf("unknown settings field = %d, want 400", resp.status)
	}
	var eb ErrorBody
	decode(t, resp, &eb)
	if eb.Error != "malformed_request" {
		t.Fatalf("error code = %q, want malformed_request", eb.Error)
	}
	// A wrong shape fails too.
	if r := ts.do("PUT", "/api/settings", `[]`, ts.adminHdr()); r.status != http.StatusBadRequest {
		t.Fatalf("array settings body = %d, want 400", r.status)
	}
	// An empty body fails.
	if r := ts.do("PUT", "/api/settings", nil, ts.adminHdr()); r.status != http.StatusBadRequest {
		t.Fatalf("empty settings body = %d, want 400", r.status)
	}
}
