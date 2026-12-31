// liverate_test.go — the live token-rate registry (owner semantics
// 2026-12-31, calibration SPEED-CAL): cumulative counters, Δ/Δt rate
// computation, decay to zero after the last add, the short-read hold
// window, gateway summing, the per-key calibration coefficient (seed,
// EMA α=0.3, clamp) and the live-preferred buildPoint / GatewaySpeeds
// semantics with the commit-driven fallback retention. The
// single-consumer rule is pinned: only the sampler (Rates via
// buildPoint) advances the Δ/Δt windows; GatewaySpeeds reads the last
// published value (PublishedRates) without consuming.

package usage

import (
	"fmt"
	"math"
	"sync"
	"testing"
	"time"

	"llm-hub/internal/events"
)

func TestLiveRateCounterCumulative(t *testing.T) {
	lr := NewLiveRate()
	c1 := lr.Counter("gateway-a/model-pro")
	c2 := lr.Counter("gateway-a/model-pro")
	if c1 != c2 {
		t.Fatal("Counter returned distinct entries for the same key")
	}
	c1.Add(7)
	c2.Add(3)
	if got := lr.Counter("gateway-a/model-pro").Load(); got != 10 {
		t.Errorf("cumulative = %d, want 10 (7 + 3)", got)
	}
	// Keys are independent.
	if got := lr.Counter("gateway-b/model-x").Load(); got != 0 {
		t.Errorf("other key cumulative = %d, want 0", got)
	}
}

func TestLiveRateConcurrentAdds(t *testing.T) {
	// -race: many goroutines adding into shared counters while a reader
	// consumes rates concurrently (the sampler/GatewaySpeeds shape).
	// The cumulative totals must come out exact.
	lr := NewLiveRate()
	const writers = 16
	const perWriter = 2000
	stop := make(chan struct{})
	var rwg sync.WaitGroup
	rwg.Add(1)
	go func() {
		defer rwg.Done()
		for {
			select {
			case <-stop:
				return
			default:
			}
			lr.Rates(time.Now())
		}
	}()
	var wg sync.WaitGroup
	for g := 0; g < writers; g++ {
		key := fmt.Sprintf("gateway-a/model-%d", g%3)
		wg.Add(1)
		go func() {
			defer wg.Done()
			c := lr.Counter(key)
			for i := 0; i < perWriter; i++ {
				c.Add(1)
			}
		}()
	}
	wg.Wait()
	close(stop)
	rwg.Wait()
	// 16 writers round-robin over 3 keys: 6 writers on model-0, 5 each
	// on model-1 and model-2.
	want := map[string]int64{
		"gateway-a/model-0": 12000,
		"gateway-a/model-1": 10000,
		"gateway-a/model-2": 10000,
	}
	for key, w := range want {
		if got := lr.Counter(key).Load(); got != w {
			t.Errorf("counter %s = %d, want %d", key, got, w)
		}
	}
}

func TestLiveRateDeltaRate(t *testing.T) {
	lr := NewLiveRate()
	c := lr.Counter("gateway-a/model-pro")
	t0 := time.Now()
	// The first read starts the window and publishes 0.
	if got := lr.Rates(t0)["gateway-a/model-pro"]; got != 0 {
		t.Fatalf("first rate = %v, want 0 (window start)", got)
	}
	c.Add(100)
	// Δ=100 tokens over Δt=4 s → 25 tok/s.
	if got := lr.Rates(t0.Add(4 * time.Second))["gateway-a/model-pro"]; math.Abs(got-25) > 1e-9 {
		t.Fatalf("rate = %v, want 25 (100 tokens / 4 s)", got)
	}
	// No further adds: the rate decays to zero on the next read (Δ=0).
	if got := lr.Rates(t0.Add(5 * time.Second))["gateway-a/model-pro"]; got != 0 {
		t.Fatalf("rate = %v, want 0 (decay after the last add)", got)
	}
	// A late add raises the rate again (Δ measured from the last read).
	c.Add(30)
	if got := lr.Rates(t0.Add(6 * time.Second))["gateway-a/model-pro"]; math.Abs(got-30) > 1e-9 {
		t.Fatalf("rate = %v, want 30 (30 tokens / 1 s)", got)
	}
}

func TestLiveRateShortReadHolds(t *testing.T) {
	// Reads closer than minRateWindow hold the previous rate and do NOT
	// consume the window (the ring append and the live publish ticks
	// fire back-to-back every 2 s; a Δt≈0 window would be garbage).
	lr := NewLiveRate()
	c := lr.Counter("gateway-a/model-pro")
	t0 := time.Now()
	lr.Rates(t0) // window start
	c.Add(50)
	t1 := t0.Add(time.Second)
	if got := lr.Rates(t1)["gateway-a/model-pro"]; math.Abs(got-50) > 1e-9 {
		t.Fatalf("rate = %v, want 50 (50 tokens / 1 s)", got)
	}
	if got := lr.Rates(t1.Add(20 * time.Millisecond))["gateway-a/model-pro"]; got != 50 {
		t.Fatalf("short read = %v, want the held rate 50", got)
	}
	if got := lr.Rates(t1.Add(30 * time.Millisecond))["gateway-a/model-pro"]; got != 50 {
		t.Fatalf("second short read = %v, want the held rate 50", got)
	}
	// The window still starts at t1: 5 tokens over Δt=1 s read exactly
	// 5 tok/s — a consumed short window would give ≈5.1.
	c.Add(5)
	if got := lr.Rates(t1.Add(time.Second))["gateway-a/model-pro"]; math.Abs(got-5) > 1e-9 {
		t.Fatalf("rate = %v, want 5 (5 tokens / 1 s; short reads must not consume the window)", got)
	}
}

func TestLiveRateGatewaySums(t *testing.T) {
	live := map[string]float64{
		"gateway-a/model-a": 60,
		"gateway-a/model-b": 40,
		"gateway-b/model-x": 20,
		"malformed-key":     5, // no "gateway/model" shape: skipped
	}
	sums := gatewayRateSums(live)
	if len(sums) != 2 {
		t.Fatalf("gateway sums = %v, want 2 gateways (malformed key skipped)", sums)
	}
	if sums["gateway-a"] != 100 {
		t.Errorf("gateway-a sum = %v, want 100 (60 + 40: the sum over the parallel connections)", sums["gateway-a"])
	}
	if sums["gateway-b"] != 20 {
		t.Errorf("gateway-b sum = %v, want 20", sums["gateway-b"])
	}
}

// modelValue returns the TokSAgg of one model of a point; a missing
// model reads as NaN so every comparison fails.
func modelValue(p events.Point, id string) float64 {
	for _, m := range p.Models {
		if m.ID == id {
			return m.TokSAgg
		}
	}
	return math.NaN()
}

func TestBuildPointLiveTokSAgg(t *testing.T) {
	j, _ := newTestJournal(t, nil)
	src := &fakeLoadSource{}
	src.set(LoadRow{Model: "gateway-a/model-pro", Inflight: 1})
	now := time.Now().Unix()
	// The fallback model: commit-driven window only — 400 completion
	// tokens spread over 10 s read 40 tok/s.
	seedRecords(t, j, Record{
		TS: now, Gateway: "gateway-a", Model: "model-old", Source: "real", Status: 200,
		CompletionTokens: 400, TotalMs: 10000,
	})

	lr := j.LiveRate()
	c := lr.Counter("gateway-a/model-pro")
	t0 := time.Now()
	c.Add(400)
	p1 := j.buildPoint(src, t0)
	// The first read starts the window: the live model shows its own
	// current rate (0 so far) while the fallback model keeps its
	// commit-driven value; the router row still feeds inflight.
	if got := modelValue(p1, "gateway-a/model-pro"); got != 0 {
		t.Errorf("first point tok_s_agg = %v, want 0 (window start)", got)
	}
	if got := modelValue(p1, "gateway-a/model-old"); math.Abs(got-40) > 1e-9 {
		t.Errorf("fallback tok_s_agg = %v, want 40 (400 tokens / 10 s window)", got)
	}
	for _, m := range p1.Models {
		if m.ID == "gateway-a/model-pro" && m.Inflight != 1 {
			t.Errorf("inflight = %d, want 1 (router row)", m.Inflight)
		}
	}

	c.Add(400)
	p2 := j.buildPoint(src, t0.Add(4*time.Second))
	// Δ=400 tokens over Δt=4 s → 100 tok/s: the live value wins.
	if got := modelValue(p2, "gateway-a/model-pro"); math.Abs(got-100) > 1e-9 {
		t.Errorf("live tok_s_agg = %v, want 100 (400 tokens / 4 s)", got)
	}
	// The fallback still works for models without live entries.
	if got := modelValue(p2, "gateway-a/model-old"); math.Abs(got-40) > 1e-9 {
		t.Errorf("fallback tok_s_agg = %v, want 40", got)
	}
}

func TestBuildPointGatewayLiveSum(t *testing.T) {
	j, _ := newTestJournal(t, nil)
	src := &fakeLoadSource{}
	now := time.Now().Unix()
	// Commit-driven gateway values: gateway-a carries one completed
	// request at 10 tok/s mean.
	seedRecords(t, j, Record{
		TS: now, Gateway: "gateway-a", Model: "model-c", Source: "real", Status: 200,
		TokS: 10, TTFTMs: 100,
	})

	lr := j.LiveRate()
	// The counters exist BEFORE the window start: the first read of a
	// key initializes its window (the production shape — the proxy
	// creates the counter at stream start, before the sampler reads).
	ca := lr.Counter("gateway-a/model-a")
	cb := lr.Counter("gateway-a/model-b")
	cc := lr.Counter("gateway-b/model-x")
	t0 := time.Now()
	lr.Rates(t0) // start the windows
	ca.Add(120)
	cb.Add(80)
	cc.Add(40)
	p := j.buildPoint(src, t0.Add(2*time.Second))

	if len(p.Gateways) != 2 {
		t.Fatalf("point gateways = %d, want 2 (commit gateway + live-only gateway)", len(p.Gateways))
	}
	if p.Gateways[0].ID != "gateway-a" || p.Gateways[1].ID != "gateway-b" {
		t.Fatalf("gateway ids = %q, %q; want gateway-a, gateway-b (sorted)", p.Gateways[0].ID, p.Gateways[1].ID)
	}
	// gateway-a: the live sum (60 + 40 = 100 tok/s over Δt=2 s) wins
	// over the commit mean 10; ttft/req stay commit-driven.
	ga := p.Gateways[0]
	if math.Abs(ga.TokS-100) > 1e-9 {
		t.Errorf("gateway-a tok_s = %v, want 100 (live sum: 120/2s + 80/2s)", ga.TokS)
	}
	if ga.TTFTMs != 100 || ga.ReqMin != 1 {
		t.Errorf("gateway-a ttft/req = %v/%v, want 100/1 (commit-driven)", ga.TTFTMs, ga.ReqMin)
	}
	// gateway-b: live-only entry — listed with its rate, zeros elsewhere.
	gb := p.Gateways[1]
	if math.Abs(gb.TokS-20) > 1e-9 {
		t.Errorf("gateway-b tok_s = %v, want 20 (40 tokens / 2 s, live-only gateway)", gb.TokS)
	}
	if gb.ReqMin != 0 || gb.ErrMin != 0 || gb.TTFTMs != 0 {
		t.Errorf("gateway-b req/err/ttft = %v/%v/%v, want 0/0/0 (nothing committed yet)", gb.ReqMin, gb.ErrMin, gb.TTFTMs)
	}
}

func TestGatewaySpeedsLivePrefer(t *testing.T) {
	j, _ := newTestJournal(t, nil)
	now := time.Now()
	seedRecords(t, j,
		Record{TS: now.Unix(), Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200, TokS: 30, TTFTMs: 100},
		Record{TS: now.Unix(), Gateway: "gateway-b", Model: "model-x", Source: "real", Status: 200, TokS: 10},
	)
	lr := j.LiveRate()
	// The counter exists before the window start (the production shape):
	// start gateway-a's window 2 s back and add 200 estimated tokens.
	ca := lr.Counter("gateway-a/model-pro")
	lr.Rates(now.Add(-2 * time.Second))
	ca.Add(200)
	// The sampler is the only consumer of the Δ/Δt windows (SPEED-CAL):
	// one consumed read publishes 200/2 s = 100 tok/s, clearly above the
	// commit mean 30; GatewaySpeeds then reports the last published
	// value without advancing the window.
	lr.Rates(now)

	speeds := j.GatewaySpeeds()
	if len(speeds) != 2 {
		t.Fatalf("gateway speeds = %d, want 2", len(speeds))
	}
	for _, gs := range speeds {
		switch gs.Gateway {
		case "gateway-a":
			// Live sum wins over the commit mean; ttft stays commit-driven.
			if gs.TokS <= 50 {
				t.Errorf("gateway-a tok_s = %v, want the live rate (≈100, clearly above the commit mean 30)", gs.TokS)
			}
			if gs.TTFTMs != 100 {
				t.Errorf("gateway-a ttft = %v, want 100 (commit-driven)", gs.TTFTMs)
			}
		case "gateway-b":
			// No live entry: the commit-driven mean is unchanged.
			if gs.TokS != 10 {
				t.Errorf("gateway-b tok_s = %v, want 10 (fallback: no live entry)", gs.TokS)
			}
		}
	}

	// A gateway with ONLY live entries (busy before any completion
	// landed) is listed with its live rate.
	cz := lr.Counter("gateway-c/model-z")
	lr.Rates(time.Now())
	cz.Add(100)
	time.Sleep(80 * time.Millisecond) // cross minRateWindow
	lr.Rates(time.Now())              // the sampler consumes: publishes ≈1250 tok/s
	speeds = j.GatewaySpeeds()
	found := false
	for _, gs := range speeds {
		if gs.Gateway == "gateway-c" {
			found = true
			if gs.TokS <= 0 {
				t.Errorf("gateway-c tok_s = %v, want a positive live rate", gs.TokS)
			}
		}
	}
	if !found {
		t.Error("gateway-c missing from GatewaySpeeds (live-only gateway must be listed)")
	}
}

// gatewayValue returns the TokS of one gateway of a point; a missing
// gateway reads as NaN so every comparison fails.
func gatewayValue(p events.Point, id string) float64 {
	for _, g := range p.Gateways {
		if g.ID == id {
			return g.TokS
		}
	}
	return math.NaN()
}

func TestLiveRatePublishedRatesNonConsuming(t *testing.T) {
	lr := NewLiveRate()
	c := lr.Counter("gateway-a/model-pro")
	// A key whose window the sampler never consumed publishes 0 (the
	// first chart point of a new key reads 0 by the same rule).
	if got := lr.PublishedRates()["gateway-a/model-pro"]; got != 0 {
		t.Fatalf("unconsumed key published = %v, want 0", got)
	}
	t0 := time.Now()
	lr.Rates(t0) // sampler read #1: window start
	c.Add(100)
	t1 := t0.Add(time.Second)
	if got := lr.Rates(t1)["gateway-a/model-pro"]; math.Abs(got-100) > 1e-9 {
		t.Fatalf("published rate = %v, want 100 (100 tokens / 1 s)", got)
	}
	// Status polling between sampler ticks: the non-consuming reads
	// repeat the last published rate any number of times.
	for i := 0; i < 3; i++ {
		if got := lr.PublishedRates()["gateway-a/model-pro"]; math.Abs(got-100) > 1e-9 {
			t.Fatalf("published rate (read %d) = %v, want the held 100", i, got)
		}
	}
	// The sampler keeps owning the window: 100 more tokens over the
	// 1 s since the last CONSUMED read still read exactly 100 tok/s —
	// a consuming reader would have sliced the window into short
	// segments and published a different value.
	c.Add(100)
	if got := lr.Rates(t1.Add(time.Second))["gateway-a/model-pro"]; math.Abs(got-100) > 1e-9 {
		t.Fatalf("rate = %v, want 100 (the non-consuming reads must not advance the windows)", got)
	}
	if got := lr.PublishedRates()["gateway-a/model-pro"]; math.Abs(got-100) > 1e-9 {
		t.Fatalf("published rate = %v, want 100 (the consumed read published it)", got)
	}
}

func TestLiveRateCoefficientDefaultAndSeed(t *testing.T) {
	lr := NewLiveRate()
	// First-request behavior: no usage sample yet → coefficient 1.0
	// (today's chars/4 behavior).
	c, coeff := lr.StreamCounter("gateway-a/model-pro")
	if c == nil || coeff != 1000 {
		t.Fatalf("StreamCounter = (counter %v, coeff %d), want a counter and coefficient 1000 (1.0)", c != nil, coeff)
	}
	// The first accepted sample seeds the coefficient: 180/100 = 1.8 —
	// convergence takes exactly one completed request per model.
	lr.NoteCompletion("gateway-a/model-pro", 100, 180)
	if _, coeff := lr.StreamCounter("gateway-a/model-pro"); coeff != 1800 {
		t.Errorf("coefficient = %d, want 1800 (the first sample seeds the key)", coeff)
	}
	// Another key stays at the default until its own completion.
	if _, coeff := lr.StreamCounter("gateway-b/model-x"); coeff != 1000 {
		t.Errorf("other key coefficient = %d, want 1000 (per-key calibration)", coeff)
	}
}

func TestLiveRateCoefficientEMA(t *testing.T) {
	lr := NewLiveRate()
	lr.StreamCounter("gateway-a/model-pro") // entry exists
	// Seed at 1.8, then one sample at 1.0: EMA α=0.3 in integer fixed
	// point — (7×1800 + 3×1000)/10 = 1560.
	lr.NoteCompletion("gateway-a/model-pro", 100, 180)
	lr.NoteCompletion("gateway-a/model-pro", 100, 100)
	if _, coeff := lr.StreamCounter("gateway-a/model-pro"); coeff != 1560 {
		t.Errorf("coefficient = %d, want 1560 (EMA α=0.3 toward 1.0)", coeff)
	}
	// A third sample keeps the EMA going: (7×1560 + 3×1800)/10 = 1632.
	lr.NoteCompletion("gateway-a/model-pro", 100, 180)
	if _, coeff := lr.StreamCounter("gateway-a/model-pro"); coeff != 1632 {
		t.Errorf("coefficient = %d, want 1632 ((7×1560 + 3×1800)/10)", coeff)
	}
}

func TestLiveRateCoefficientIgnoresOutOfRange(t *testing.T) {
	lr := NewLiveRate()
	lr.StreamCounter("gateway-a/model-pro")
	// Below the clamp floor (0.4 < 0.5): ignored.
	lr.NoteCompletion("gateway-a/model-pro", 100, 40)
	// Above the clamp ceiling (5.0 > 4.0): ignored.
	lr.NoteCompletion("gateway-a/model-pro", 100, 500)
	// Degenerate samples (zero base or zero reported): ignored.
	lr.NoteCompletion("gateway-a/model-pro", 0, 180)
	lr.NoteCompletion("gateway-a/model-pro", 100, 0)
	if _, coeff := lr.StreamCounter("gateway-a/model-pro"); coeff != 1000 {
		t.Errorf("coefficient = %d, want 1000 (out-of-range and degenerate samples ignored)", coeff)
	}
	// The clamp bounds themselves are accepted: 0.5 seeds 500.
	lr.NoteCompletion("gateway-a/model-pro", 100, 50)
	if _, coeff := lr.StreamCounter("gateway-a/model-pro"); coeff != 500 {
		t.Errorf("coefficient = %d, want 500 (the clamp floor is inclusive)", coeff)
	}
	// The ceiling blends after the seed: (7×500 + 3×4000)/10 = 1550.
	lr.NoteCompletion("gateway-a/model-pro", 100, 400)
	if _, coeff := lr.StreamCounter("gateway-a/model-pro"); coeff != 1550 {
		t.Errorf("coefficient = %d, want 1550 ((7×500 + 3×4000)/10)", coeff)
	}
}

func TestGatewaySpeedsSameSourceAsChart(t *testing.T) {
	// Owner rule «карточка и график из одного источника» (SPEED-CAL):
	// the status/monitor readers (GatewaySpeeds) report the last
	// published chart values WITHOUT advancing the Δ/Δt windows — only
	// the sampler (buildPoint) consumes them. A status poll between
	// sampler ticks must not slice the windows: the next published
	// value stays the pure-stream Δ/Δt.
	j, _ := newTestJournal(t, nil)
	src := &fakeLoadSource{}
	lr := j.LiveRate()
	c := lr.Counter("gateway-a/model-pro")
	t0 := time.Now()
	lr.Rates(t0) // sampler read #1: window start
	c.Add(100)
	t1 := t0.Add(time.Second)
	p1 := j.buildPoint(src, t1) // sampler read #2: publishes 100 tok/s
	if got := gatewayValue(p1, "gateway-a"); math.Abs(got-100) > 1e-9 {
		t.Fatalf("published gateway rate = %v, want 100 (100 tokens / 1 s)", got)
	}
	// Status polling between sampler ticks (the /api/status and the
	// monitor shape): repeated reads return the last published value.
	for i := 0; i < 5; i++ {
		speeds := j.GatewaySpeeds()
		if len(speeds) != 1 {
			t.Fatalf("gateway speeds = %d, want 1 (read %d)", len(speeds), i)
		}
		if math.Abs(speeds[0].TokS-100) > 1e-9 {
			t.Fatalf("GatewaySpeeds tok_s = %v, want the last published 100 (read %d)", speeds[0].TokS, i)
		}
	}
	// The sampler keeps the pure-stream value: 100 more tokens over
	// the 1 s since the last consumed read → exactly 100 tok/s.
	c.Add(100)
	t2 := t1.Add(time.Second)
	p2 := j.buildPoint(src, t2)
	if got := gatewayValue(p2, "gateway-a"); math.Abs(got-100) > 1e-9 {
		t.Errorf("sampler rate = %v, want 100 (the status polls must not advance the windows)", got)
	}
	// And the status value equals the newly published chart value.
	speeds := j.GatewaySpeeds()
	if len(speeds) != 1 || math.Abs(speeds[0].TokS-100) > 1e-9 {
		t.Errorf("GatewaySpeeds = %+v, want the newly published 100 tok/s", speeds)
	}
}
