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

// TestPutSettingsStreamIdleTimeoutRoundTrip pins the T-N follow-up to the
// idle batch (report-idle.md): limits.stream_idle_timeout_s rides the
// wholesale limits replacement in BOTH directions — GET carries it on the
// wire, a PUT with a custom value persists it, and a later GET returns the
// same value instead of dropping it back to the default.
func TestPutSettingsStreamIdleTimeoutRoundTrip(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	// The wire form carries the field before any write (§5.2 default).
	resp := ts.do("GET", "/api/settings", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/settings = %d, want 200", resp.status)
	}
	if !contains(string(resp.body), "stream_idle_timeout_s") {
		t.Fatalf("GET /api/settings body lacks stream_idle_timeout_s: %q", resp.body)
	}
	// PUT a custom value through the settings wire form ...
	snap := ts.mgr.Snapshot()
	limits := snap.Limits
	limits.StreamIdleTimeoutS = 45
	resp = ts.do("PUT", "/api/settings", settingsJSON{Health: snap.Health, Limits: limits}, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("PUT /api/settings = %d, want 200 (body %q)", resp.status, resp.body)
	}
	if got := ts.mgr.Snapshot().Limits.StreamIdleTimeoutS; got != 45 {
		t.Fatalf("stream_idle_timeout_s after PUT = %v, want 45", got)
	}
	// ... and a later GET returns it unchanged: a save round-trips the
	// value instead of zeroing it (the gap the web form had).
	resp = ts.do("GET", "/api/settings", nil, ts.adminHdr())
	var got settingsJSON
	decode(t, resp, &got)
	if got.Limits.StreamIdleTimeoutS != 45 {
		t.Fatalf("stream_idle_timeout_s after PUT+GET = %v, want 45", got.Limits.StreamIdleTimeoutS)
	}
}

// TestPutSettingsStreamIdleTimeoutAbsentResets documents the chosen
// absent-field semantics: PUT /api/settings replaces the WHOLE limits
// block (settings.go), so a body without stream_idle_timeout_s stores 0 —
// the idle check disabled — exactly like every other field of the block.
// The API cannot tell "absent" from "zero" under wholesale replacement,
// and teaching it to would change the semantics of every settings field;
// therefore the WEB form always serializes the field (pinned by
// web/tests/settings-form.test.mjs). A raw API client omitting the key
// silently disables the idle cut — safe degradation, documented here.
func TestPutSettingsStreamIdleTimeoutAbsentResets(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	// Store a custom value first.
	snap := ts.mgr.Snapshot()
	limits := snap.Limits
	limits.StreamIdleTimeoutS = 45
	resp := ts.do("PUT", "/api/settings", settingsJSON{Health: snap.Health, Limits: limits}, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("PUT /api/settings = %d, want 200 (body %q)", resp.status, resp.body)
	}
	// PUT the same settings again with the key stripped from the body.
	resp = ts.do("GET", "/api/settings", nil, ts.adminHdr())
	var raw map[string]any
	decode(t, resp, &raw)
	limitsMap, ok := raw["limits"].(map[string]any)
	if !ok {
		t.Fatalf("GET /api/settings limits block = %T, want object", raw["limits"])
	}
	delete(limitsMap, "stream_idle_timeout_s")
	resp = ts.do("PUT", "/api/settings", raw, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("PUT without stream_idle_timeout_s = %d, want 200 (body %q)", resp.status, resp.body)
	}
	if got := ts.mgr.Snapshot().Limits.StreamIdleTimeoutS; got != 0 {
		t.Fatalf("absent stream_idle_timeout_s stored %v, want 0 (wholesale replacement)", got)
	}
}

// TestPutSettingsStreamIdleTimeoutNegativeNotRejected pins the deployed
// validation semantics (IDLE batch, owner directive 2026-12-31): a
// negative value is NOT a validation error. No limits timeout field has a
// negative fence — the §5.4 Validate() checks cover session_ttl_s and
// prices only — and the proxy treats a non-positive stream_idle_timeout_s
// as disabled (proxy chat.go), matching config.TestStreamIdleTimeoutField.
// A rejection fence would belong to config.Validate, where it would also
// change the config-file path; an API-only fence would diverge from the
// file path and from the sibling timeout fields, so none is added here.
// The web form keeps min="0", so the UI never sends one.
func TestPutSettingsStreamIdleTimeoutNegativeNotRejected(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	snap := ts.mgr.Snapshot()
	limits := snap.Limits
	limits.StreamIdleTimeoutS = -5
	resp := ts.do("PUT", "/api/settings", settingsJSON{Health: snap.Health, Limits: limits}, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("PUT negative stream_idle_timeout_s = %d, want 200 (non-positive disables at runtime)", resp.status)
	}
	if got := ts.mgr.Snapshot().Limits.StreamIdleTimeoutS; got != -5 {
		t.Fatalf("negative stream_idle_timeout_s stored %v, want -5", got)
	}
}
