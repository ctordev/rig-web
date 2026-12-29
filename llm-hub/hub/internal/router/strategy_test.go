// strategy_test.go — deterministic strategy tests: the smooth-WRR
// sequence for weights 100/50/1 (spelled out), the EWMA formula with
// fixed timestamps, the round-robin carousel, least-in-flight ties and
// the fastest/no-data ordering.

package router

import (
	"math"
	"testing"
	"time"

	"llm-hub/internal/config"
)

// weightedRouter builds a weighted alias over gateways with the given
// weights (chain order = a, b, c).
func weightedRouter(t *testing.T, wa, wb, wc int) *Router {
	t.Helper()
	a, b, c := testGateway("gateway-a"), testGateway("gateway-b"), testGateway("gateway-c")
	a.Weight, b.Weight, c.Weight = wa, wb, wc
	cfg := testCfg([]config.Gateway{a, b, c},
		testAlias("smart", "weighted", "gateway-a/m", "gateway-b/m", "gateway-c/m"))
	r, _, _, _ := newTestRouter(t, cfg)
	return r
}

// TestSmoothWRRSequence spells out the §7.3 pseudocode for the classic
// weights 100/50/1 (total 151). The current weights (cw) after each
// step, with the chosen gateway:
//
//	step  cw(a)  cw(b)  cw(c)  pick  (cw += w, then cw[best] -= 151)
//	1     100    50     1      a  →  a=-51
//	2     49     100    2      b  →  b=-51
//	3     149    -1     3      a  →  a=-2
//	4     98     49     4      a  →  a=-53
//	5     47     99     5      b  →  b=-52
//	6     147    -2     6      a  →  a=-4
//
// Over a full period of 151 rounds each gateway is picked exactly its
// weight times (the smooth-WRR invariant), and cw returns to 0.
func TestSmoothWRRSequence(t *testing.T) {
	r := weightedRouter(t, 100, 50, 1)

	// The first six picks, spelled out above.
	wantFirst := []string{"gateway-a", "gateway-b", "gateway-a", "gateway-a", "gateway-b", "gateway-a"}
	counts := map[string]int{}
	pick := func() string {
		d, err := r.Select("smart", offKey)
		if err != nil {
			t.Fatalf("Select: %v", err)
		}
		counts[d.Gateway]++
		return d.Gateway
	}
	for i, want := range wantFirst {
		if got := pick(); got != want {
			t.Fatalf("pick %d = %q, want %q (counts %+v)", i+1, got, want, counts)
		}
	}

	// Finish the 151-round period and assert the exact counts.
	for round := 7; round <= 151; round++ {
		pick()
	}
	want := map[string]int{"gateway-a": 100, "gateway-b": 50, "gateway-c": 1}
	for gw, n := range want {
		if counts[gw] != n {
			t.Errorf("after 151 rounds: %s picked %d times, want %d", gw, counts[gw], n)
		}
	}
	// cw must be back at zero after a full period.
	for gw, cw := range r.wrr {
		if cw != 0 {
			t.Errorf("cw(%s) = %d after a full period, want 0", gw, cw)
		}
	}

	// A second period doubles the counts (state carries over cleanly).
	for round := 0; round < 151; round++ {
		pick()
	}
	for gw, n := range want {
		if counts[gw] != 2*n {
			t.Errorf("after 302 rounds: %s picked %d times, want %d", gw, counts[gw], 2*n)
		}
	}
}

// TestEWMAFormula asserts the §7.3 update rule with fixed timestamps:
// ewma += (x - ewma) * (1 - 2^(-dt/60)), first observation initialises.
// The feed is ReportSpeed (the observed generation speed).
func TestEWMAFormula(t *testing.T) {
	cfg := testCfg([]config.Gateway{testGateway("gateway-a")},
		testAlias("smart", "fastest", "gateway-a/m"))
	r, clk, _, _ := newTestRouter(t, cfg)
	t0 := clk.Now()

	// First observation initialises the state.
	r.ReportSpeed("gateway-a", 100)
	st := r.ewma["gateway-a"]
	if st == nil || st.val != 100 || !st.last.Equal(t0) {
		t.Fatalf("after first sample: %+v, want val=100 at t0", st)
	}

	// dt = 60 s, x = 200: alpha = 1 - 2^-1 = 0.5 → ewma = 150.
	clk.Advance(60 * time.Second)
	r.ReportSpeed("gateway-a", 200)
	want := 100 + (200-100)*(1-math.Pow(2, -60.0/60.0)) // 150
	if got := r.ewma["gateway-a"].val; math.Abs(got-want) > 1e-9 {
		t.Fatalf("after dt=60: ewma = %v, want %v", got, want)
	}

	// dt = 30 s, x = 50: alpha = 1 - 2^-0.5 → ewma = 150 - 100*alpha.
	clk.Advance(30 * time.Second)
	r.ReportSpeed("gateway-a", 50)
	want = 150 + (50-150)*(1-math.Pow(2, -30.0/60.0))
	if got := r.ewma["gateway-a"].val; math.Abs(got-want) > 1e-9 {
		t.Fatalf("after dt=30: ewma = %v, want %v", got, want)
	}

	// dt = 0 (same timestamp): alpha = 0 → the value does not move.
	r.ReportSpeed("gateway-a", 999)
	if got := r.ewma["gateway-a"].val; math.Abs(got-want) > 1e-9 {
		t.Fatalf("after dt=0: ewma = %v, want unchanged %v", got, want)
	}

	// A negative observed speed is ignored (defensive clamp).
	r.ReportSpeed("gateway-a", -5)
	if got := r.ewma["gateway-a"].val; math.Abs(got-want) > 1e-9 {
		t.Fatalf("after a negative speed: ewma = %v, want unchanged %v", got, want)
	}
}

func TestFastestSelection(t *testing.T) {
	a, b, c := testGateway("gateway-a"), testGateway("gateway-b"), testGateway("gateway-c")
	// Chain order [c, a, b]: the fastest gateway wins regardless of
	// position; gateways without data sort last.
	cfg := testCfg([]config.Gateway{a, b, c},
		testAlias("smart", "fastest", "gateway-c/m", "gateway-a/m", "gateway-b/m"))
	r, clk, _, _ := newTestRouter(t, cfg)

	// Nobody has data: chain order (c).
	d, err := r.Select("smart", offKey)
	if err != nil || d.Gateway != "gateway-c" {
		t.Fatalf("no data: decision = %+v err = %v, want gateway-c", d, err)
	}

	// b is the fastest (100 > 50 tok/s) even though it is last in the
	// chain.
	r.ReportSpeed("gateway-a", 50)
	r.ReportSpeed("gateway-b", 100)
	d, err = r.Select("smart", offKey)
	if err != nil || d.Gateway != "gateway-b" {
		t.Fatalf("with data: decision = %+v err = %v, want gateway-b", d, err)
	}

	// The EWMA moves with time: after 60 s (alpha = 0.5) b drops to
	// 100 + (0-100)*0.5 = 50 and a rises to 50 + (100-50)*0.5 = 75,
	// so a becomes the fastest.
	clk.Advance(60 * time.Second)
	r.ReportSpeed("gateway-a", 100)
	r.ReportSpeed("gateway-b", 0)
	d, err = r.Select("smart", offKey)
	if err != nil || d.Gateway != "gateway-a" {
		t.Fatalf("after speeds move: decision = %+v err = %v, want gateway-a", d, err)
	}

	// A down gateway is dropped before the speed comparison.
	r.ReportProbe("gateway-a", "m", false, 0)
	r.ReportProbe("gateway-a", "m", false, 0)
	d, err = r.Select("smart", offKey)
	if err != nil || d.Gateway != "gateway-b" {
		t.Fatalf("a down: decision = %+v err = %v, want gateway-b", d, err)
	}

	// ReportProbe no longer feeds the strategy: probe latency never
	// touches the EWMA (ReportSpeed is the only feed).
	r.ReportProbe("gateway-c", "m", true, 99999)
	if _, ok := r.ewma["gateway-c"]; ok {
		t.Fatal("ReportProbe must not feed the EWMA")
	}
	d, err = r.Select("smart", offKey)
	if err != nil || d.Gateway != "gateway-b" {
		t.Fatalf("after a successful probe of c: decision = %+v err = %v, want gateway-b (c still has no data)", d, err)
	}
}

func TestFastestTieChainOrder(t *testing.T) {
	// Equal EWMA values tie → chain order decides (§7.3).
	a, b := testGateway("gateway-a"), testGateway("gateway-b")
	cfg := testCfg([]config.Gateway{a, b},
		testAlias("smart", "fastest", "gateway-b/m", "gateway-a/m"))
	r, _, _, _ := newTestRouter(t, cfg)

	r.ReportSpeed("gateway-a", 50)
	r.ReportSpeed("gateway-b", 50)
	d, err := r.Select("smart", offKey)
	if err != nil || d.Gateway != "gateway-b" {
		t.Fatalf("tie: decision = %+v err = %v, want gateway-b (chain order)", d, err)
	}
}

func TestRoundRobinCarousel(t *testing.T) {
	cfg := testCfg([]config.Gateway{
		testGateway("gateway-a"), testGateway("gateway-b"), testGateway("gateway-c"),
	}, testAlias("smart", "round_robin", "gateway-a/m", "gateway-b/m", "gateway-c/m"))
	r, _, _, _ := newTestRouter(t, cfg)

	for i, want := range []string{"gateway-a", "gateway-b", "gateway-c", "gateway-a", "gateway-b", "gateway-c"} {
		d, err := r.Select("smart", offKey)
		if err != nil || d.Gateway != want {
			t.Fatalf("pick %d = %+v err = %v, want %s", i+1, d, err, want)
		}
	}

	// The carousel runs over the eligible set: a down, eligible [b, c],
	// the pointer continues from its position (0 after the full cycle).
	r.ReportProbe("gateway-a", "m", false, 0)
	r.ReportProbe("gateway-a", "m", false, 0)
	for _, want := range []string{"gateway-b", "gateway-c", "gateway-b"} {
		d, err := r.Select("smart", offKey)
		if err != nil || d.Gateway != want {
			t.Fatalf("after a down: decision = %+v err = %v, want %s", d, err, want)
		}
	}
}

func TestLeastInflightTies(t *testing.T) {
	cfg := testCfg([]config.Gateway{
		testGateway("gateway-a"), testGateway("gateway-b"), testGateway("gateway-c"),
	}, testAlias("smart", "least_inflight", "gateway-a/m", "gateway-b/m", "gateway-c/m"))
	r, _, _, _ := newTestRouter(t, cfg)

	// inflight a=2, b=0, c=1 → b.
	r.InflightStart(offKey, "gateway-a/m")
	r.InflightStart(offKey, "gateway-a/m")
	r.InflightStart(offKey, "gateway-c/m")
	d, err := r.Select("smart", offKey)
	if err != nil || d.Gateway != "gateway-b" {
		t.Fatalf("decision = %+v err = %v, want gateway-b", d, err)
	}

	// Tie at the minimum (b=1, c=1, a=2) → chain order → b.
	r.InflightStart(offKey, "gateway-b/m")
	d, err = r.Select("smart", offKey)
	if err != nil || d.Gateway != "gateway-b" {
		t.Fatalf("tie: decision = %+v err = %v, want gateway-b (chain order)", d, err)
	}

	// c becomes the unique minimum: b rises to 2 (a=2, b=2, c=1).
	r.InflightStart(offKey, "gateway-b/m")
	d, err = r.Select("smart", offKey)
	if err != nil || d.Gateway != "gateway-c" {
		t.Fatalf("after release: decision = %+v err = %v, want gateway-c", d, err)
	}
}

func TestWeightedSharedGatewayState(t *testing.T) {
	// Chain [a/m1, a/m2, b/m1] with weights a=2, b=1: the WRR state is
	// per gateway, the eligible set contributes each distinct gateway
	// once (chain order), and the chosen gateway's first eligible
	// variant is the one picked.
	a, b := testGateway("gateway-a"), testGateway("gateway-b")
	a.Weight, b.Weight = 2, 1
	cfg := testCfg([]config.Gateway{a, b},
		testAlias("smart", "weighted", "gateway-a/m1", "gateway-a/m2", "gateway-b/m1"))
	r, _, _, _ := newTestRouter(t, cfg)

	// cw: a=2, b=1 → pick a (variant m1), a=-1.
	// cw: a=1, b=2 → pick b, b=-1.
	// cw: a=3, b=0 → pick a, a=0.
	// cw: a=2, b=1 → pick a, a=-1.
	want := []string{"gateway-a/m1", "gateway-b/m1", "gateway-a/m1", "gateway-a/m1"}
	for i, w := range want {
		d, err := r.Select("smart", offKey)
		if err != nil || d.Variant != w {
			t.Fatalf("pick %d = %+v err = %v, want %s", i+1, d, err, w)
		}
	}
}

func TestPriorityDefaultStrategy(t *testing.T) {
	// An empty strategy means "priority" (§5.2 default).
	cfg := testCfg([]config.Gateway{testGateway("gateway-a"), testGateway("gateway-b")},
		testAlias("smart", "", "gateway-a/m", "gateway-b/m"))
	r, _, _, _ := newTestRouter(t, cfg)
	d, err := r.Select("smart", offKey)
	if err != nil || d.Gateway != "gateway-a" || d.Reason != "strategy:priority" {
		t.Fatalf("decision = %+v err = %v, want gateway-a/strategy:priority", d, err)
	}
}
