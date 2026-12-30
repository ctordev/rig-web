// projection_test.go — the health facts of the active-only rig
// projection (owner decision 2026-12-30): the gateway-down gate and
// the last-healthy probe observation that the fallback consumes.

package router

import (
	"testing"
	"time"
)

// TestGatewayProjectionFacts: no health state reads as up with nothing
// healthy observed; a successful probe feeds LastHealthy (the most
// recent observation wins, per-gateway isolation holds); fail_threshold
// consecutive failures flip the gateway down while the healthy
// observation survives; misconfigured stays out of the down gate.
func TestGatewayProjectionFacts(t *testing.T) {
	r, clk, _ := twoGateways(t)

	f := r.GatewayProjectionFacts("gateway-a")
	if f.GatewayDown || f.LastHealthy != "" {
		t.Fatalf("facts = %+v, want {GatewayDown:false LastHealthy:\"\"}", f)
	}

	r.ReportProbe("gateway-a", "m1", true, 0)
	clk.Advance(time.Second)
	r.ReportProbe("gateway-a", "m2", true, 0)
	r.ReportProbe("gateway-b", "other", true, 0) // another gateway stays isolated
	f = r.GatewayProjectionFacts("gateway-a")
	if f.GatewayDown || f.LastHealthy != "m2" {
		t.Fatalf("facts = %+v, want {GatewayDown:false LastHealthy:m2}", f)
	}

	// fail_threshold (default 2) consecutive failures flip the gateway
	// down; the last healthy observation survives the failures.
	r.ReportProbe("gateway-a", "m1", false, 0)
	r.ReportProbe("gateway-a", "m1", false, 0)
	f = r.GatewayProjectionFacts("gateway-a")
	if !f.GatewayDown || f.LastHealthy != "m2" {
		t.Fatalf("facts = %+v, want {GatewayDown:true LastHealthy:m2}", f)
	}

	// Misconfigured is not down: the reason stays visible elsewhere,
	// the projection does not gate on it.
	r2, _, _ := twoGateways(t)
	r2.ReportMisconfigured("gateway-a", "bad key file")
	if f := r2.GatewayProjectionFacts("gateway-a"); f.GatewayDown {
		t.Fatalf("facts = %+v, want GatewayDown:false for a misconfigured gateway", f)
	}
}
