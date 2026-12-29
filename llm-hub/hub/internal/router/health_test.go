// health_test.go — the FULL §8.3 transition table: probe streaks
// (fail_threshold / recover_threshold), misconfigured, the degraded
// window (rate, window expiry, the failure definition) and the
// published StatusEvents.

package router

import (
	"testing"
	"time"

	"llm-hub/internal/config"
	"llm-hub/internal/events"
)

// twoGateways is the standard two-gateway, one-alias setup.
func twoGateways(t *testing.T) (*Router, *testClock, *recPub) {
	t.Helper()
	cfg := testCfg([]config.Gateway{testGateway("gateway-a"), testGateway("gateway-b")},
		testAlias("smart", "priority", "gateway-a/m", "gateway-b/m"))
	r, clk, pub, _ := newTestRouter(t, cfg)
	return r, clk, pub
}

// gatewayEvents returns the recorded StatusEvents of Kind "gateway"
// (a probe transition publishes a gateway event and a model event).
func gatewayEvents(pub *recPub) []events.StatusEvent {
	var out []events.StatusEvent
	for _, ev := range pub.statusEvents() {
		if ev.Kind == "gateway" {
			out = append(out, ev)
		}
	}
	return out
}

func TestDownAfterFailThreshold(t *testing.T) {
	r, _, pub := twoGateways(t)

	// One failure is below the default fail_threshold (2).
	r.ReportProbe("gateway-a", "m", false, 0)
	if got := r.gwStatus("gateway-a"); got != StatusUp {
		t.Fatalf("after 1 failure: status = %q, want up", got)
	}
	if evs := gatewayEvents(pub); len(evs) != 0 {
		t.Fatalf("events after 1 failure = %+v, want none", evs)
	}

	// The second failure flips to down and publishes exactly one event.
	r.ReportProbe("gateway-a", "m", false, 0)
	if got := r.gwStatus("gateway-a"); got != StatusDown {
		t.Fatalf("after 2 failures: status = %q, want down", got)
	}
	evs := gatewayEvents(pub)
	if len(evs) != 1 || evs[0].Target != "gateway-a" ||
		evs[0].Status != "down" || evs[0].TS == 0 {
		t.Fatalf("events = %+v, want one gateway down event", evs)
	}

	// Further failures keep the status without new events.
	r.ReportProbe("gateway-a", "m", false, 0)
	if got := r.gwStatus("gateway-a"); got != StatusDown {
		t.Fatalf("after 3 failures: status = %q, want down", got)
	}
	if evs := gatewayEvents(pub); len(evs) != 1 {
		t.Fatalf("events after 3 failures = %+v, want still 1", evs)
	}
}

func TestRecoverThreshold(t *testing.T) {
	r, _, pub := twoGateways(t)
	r.ReportProbe("gateway-a", "m", false, 0)
	r.ReportProbe("gateway-a", "m", false, 0) // down

	// One success is below the default recover_threshold (2).
	r.ReportProbe("gateway-a", "m", true, 1)
	if got := r.gwStatus("gateway-a"); got != StatusDown {
		t.Fatalf("after 1 success: status = %q, want down", got)
	}

	r.ReportProbe("gateway-a", "m", true, 1) // recover_threshold reached
	if got := r.gwStatus("gateway-a"); got != StatusUp {
		t.Fatalf("after 2 successes: status = %q, want up", got)
	}
	evs := gatewayEvents(pub)
	if len(evs) != 2 || evs[1].Status != "up" {
		t.Fatalf("events = %+v, want down then up", evs)
	}
}

func TestHysteresisCustomThresholds(t *testing.T) {
	cfg := testCfg([]config.Gateway{testGateway("gateway-a"), testGateway("gateway-b")},
		testAlias("smart", "priority", "gateway-a/m", "gateway-b/m"))
	cfg.Health.FailThreshold = 3
	cfg.Health.RecoverThreshold = 1
	r, _, pub, _ := newTestRouter(t, cfg)

	r.ReportProbe("gateway-a", "m", false, 0)
	r.ReportProbe("gateway-a", "m", false, 0)
	if got := r.gwStatus("gateway-a"); got != StatusUp {
		t.Fatalf("2 of 3 failures: status = %q, want up", got)
	}
	r.ReportProbe("gateway-a", "m", false, 0)
	if got := r.gwStatus("gateway-a"); got != StatusDown {
		t.Fatalf("3 of 3 failures: status = %q, want down", got)
	}
	r.ReportProbe("gateway-a", "m", true, 1) // recover_threshold 1
	if got := r.gwStatus("gateway-a"); got != StatusUp {
		t.Fatalf("1 success with recover_threshold 1: status = %q, want up", got)
	}
	if evs := gatewayEvents(pub); len(evs) != 2 {
		t.Fatalf("events = %+v, want exactly down and up", evs)
	}
}

func TestMisconfiguredTransitions(t *testing.T) {
	r, _, pub := twoGateways(t)

	// any → misconfigured (from up).
	r.ReportMisconfigured("gateway-a", "missing key file")
	if got := r.gwStatus("gateway-a"); got != StatusMisconfigured {
		t.Fatalf("status = %q, want misconfigured", got)
	}

	// Probe failures keep misconfigured (the reason stays visible).
	r.ReportProbe("gateway-a", "m", false, 0)
	r.ReportProbe("gateway-a", "m", false, 0)
	if got := r.gwStatus("gateway-a"); got != StatusMisconfigured {
		t.Fatalf("after failures: status = %q, want misconfigured", got)
	}
	if evs := gatewayEvents(pub); len(evs) != 1 {
		t.Fatalf("events = %+v, want only the misconfigured transition", evs)
	}

	// misconfigured → up on a successful probe (config fixed).
	r.ReportProbe("gateway-a", "m", true, 1)
	if got := r.gwStatus("gateway-a"); got != StatusUp {
		t.Fatalf("after success: status = %q, want up", got)
	}
	if reason := r.gwHealth["gateway-a"].reason; reason != "" {
		t.Errorf("reason = %q, want cleared", reason)
	}
	evs := gatewayEvents(pub)
	if len(evs) != 2 || evs[1].Status != "up" {
		t.Fatalf("events = %+v, want misconfigured then up", evs)
	}

	// any → misconfigured (from down).
	r.ReportProbe("gateway-a", "m", false, 0)
	r.ReportProbe("gateway-a", "m", false, 0)
	r.ReportMisconfigured("gateway-a", "invalid base_url")
	if got := r.gwStatus("gateway-a"); got != StatusMisconfigured {
		t.Fatalf("down → misconfigured: status = %q, want misconfigured", got)
	}
}

func TestDegradedWindowAndFailureDefinition(t *testing.T) {
	r, clk, pub := twoGateways(t)

	// Other 4xx are ignored (client-side errors, §8.3).
	for i := 0; i < 5; i++ {
		r.ReportRealRequest("gateway-a", 404, false)
		r.ReportRealRequest("gateway-a", 400, false)
	}
	r.ReportProbe("gateway-a", "m", true, 1)
	if got := r.gwStatus("gateway-a"); got != StatusUp {
		t.Fatalf("4xx ignored: status = %q, want up", got)
	}

	// 2xx success outcomes are recorded but are not failures.
	r.ReportRealRequest("gateway-a", 200, false)

	// 1 failure out of 3 outcomes = 33% ≥ 25% → degraded on probe success.
	r.ReportRealRequest("gateway-a", 500, false)
	r.ReportRealRequest("gateway-a", 429, false) // the other failure definition member
	r.ReportRealRequest("gateway-a", 200, false)
	r.ReportProbe("gateway-a", "m", true, 1)
	if got := r.gwStatus("gateway-a"); got != StatusDegraded {
		t.Fatalf("after 33%% failure rate: status = %q, want degraded", got)
	}
	if evs := pub.statusEvents(); len(evs) == 0 || evs[len(evs)-1].Status != "degraded" {
		t.Fatalf("events = %+v, want a degraded transition", evs)
	}

	// Network errors count as failures even without a status.
	r.ReportRealRequest("gateway-a", 0, true)
	r.ReportRealRequest("gateway-a", 503, true)
	r.ReportProbe("gateway-a", "m", true, 1)
	if got := r.gwStatus("gateway-a"); got != StatusDegraded {
		t.Fatalf("network errors: status = %q, want degraded", got)
	}

	// Recovery: the rate falls below the threshold → up on probe success.
	// Outcomes at this point: 4 failures + 2 successes recorded; 12 more
	// successes bring the rate to 4/18 ≈ 22% < 25%.
	for i := 0; i < 12; i++ {
		r.ReportRealRequest("gateway-a", 200, false)
	}
	r.ReportProbe("gateway-a", "m", true, 1)
	if got := r.gwStatus("gateway-a"); got != StatusUp {
		t.Fatalf("rate below threshold: status = %q, want up", got)
	}

	// Window expiry: outcomes older than degraded_window_s are pruned;
	// an empty window is a rate below the threshold, so a degraded
	// gateway recovers.
	for i := 0; i < 3; i++ {
		r.ReportRealRequest("gateway-a", 500, false)
	}
	r.ReportProbe("gateway-a", "m", true, 1)
	if got := r.gwStatus("gateway-a"); got != StatusDegraded {
		t.Fatalf("re-degraded: status = %q, want degraded", got)
	}
	clk.Advance(301 * time.Second)
	r.ReportProbe("gateway-a", "m", true, 1)
	if got := r.gwStatus("gateway-a"); got != StatusUp {
		t.Fatalf("after window expiry: status = %q, want up", got)
	}
}

func TestDegradedThresholdBoundary(t *testing.T) {
	r, _, _ := twoGateways(t)

	// Exactly at the threshold (1 of 4 = 25%): degraded (≥ semantics).
	r.ReportRealRequest("gateway-a", 500, false)
	r.ReportRealRequest("gateway-a", 200, false)
	r.ReportRealRequest("gateway-a", 200, false)
	r.ReportRealRequest("gateway-a", 200, false)
	r.ReportProbe("gateway-a", "m", true, 1)
	if got := r.gwStatus("gateway-a"); got != StatusDegraded {
		t.Fatalf("25%% boundary: status = %q, want degraded", got)
	}
}

func TestPerModelHealth(t *testing.T) {
	cfg := testCfg([]config.Gateway{testGateway("gateway-a"), testGateway("gateway-b")},
		testAlias("smart", "priority", "gateway-a/m", "gateway-b/m"))
	r, _, pub, _ := newTestRouter(t, cfg)

	// The model flips down on its own probe streak (events carry the
	// model kind and the "gateway/model" target).
	r.ReportProbe("gateway-a", "m", false, 0)
	r.ReportProbe("gateway-a", "m", false, 0)
	m := r.modelHealth["gateway-a/m"]
	if m == nil || m.status != StatusDown {
		t.Fatalf("model state = %+v, want down", m)
	}
	// The gateway status is independent of the model status.
	if got := r.gwStatus("gateway-a"); got != StatusDown {
		t.Fatalf("gateway status = %q, want down (same probe)", got)
	}

	// A down model makes its variant ineligible even with a healthy
	// gateway: the single-variant alias saturates.
	cfg2 := testCfg([]config.Gateway{testGateway("gateway-a")},
		testAlias("solo", "priority", "gateway-a/m"))
	r2, _, _, _ := newTestRouter(t, cfg2)
	r2.ReportProbe("gateway-a", "m", false, 0)
	r2.ReportProbe("gateway-a", "m", false, 0)
	if _, err := r2.Select("solo", offKey); err != ErrSaturated {
		t.Fatalf("down model variant: err = %v, want ErrSaturated", err)
	}

	// Model recovery: recover_threshold successes.
	r.ReportProbe("gateway-a", "m", true, 1)
	r.ReportProbe("gateway-a", "m", true, 1)
	if m.status != StatusUp {
		t.Fatalf("model status = %q, want up", m.status)
	}
	var sawModelUp bool
	for _, ev := range pub.statusEvents() {
		if ev.Kind == "model" && ev.Target == "gateway-a/m" && ev.Status == "up" {
			sawModelUp = true
		}
	}
	if !sawModelUp {
		t.Fatalf("no model up event in %+v", pub.statusEvents())
	}
}

func TestReportProbeUnknownGateway(t *testing.T) {
	// Health state for an unknown gateway id is created lazily and
	// never appears in the snapshot (the config drives the rows).
	r, _, _ := twoGateways(t)
	r.ReportProbe("gateway-x", "m", false, 0)
	r.ReportProbe("gateway-x", "m", false, 0)
	if got := r.gwStatus("gateway-x"); got != StatusDown {
		t.Fatalf("status = %q, want down", got)
	}
	for _, g := range r.Snapshot().Gateways {
		if g.ID == "gateway-x" {
			t.Fatal("unknown gateway must not appear in the snapshot")
		}
	}
}
