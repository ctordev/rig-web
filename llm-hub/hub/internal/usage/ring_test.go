package usage

import (
	"context"
	"encoding/json"
	"math"
	"strings"
	"sync"
	"testing"
	"time"

	"llm-hub/internal/events"
)

// fakeLoadSource is a LoadSource over fixed router rows.
type fakeLoadSource struct {
	mu   sync.Mutex
	rows []LoadRow
}

func (f *fakeLoadSource) LoadRows() []LoadRow {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make([]LoadRow, len(f.rows))
	copy(out, f.rows)
	return out
}

func (f *fakeLoadSource) set(rows ...LoadRow) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.rows = rows
}

// fakePublisher records published points; ch (when set) signals every
// Point call without blocking the sampler.
type fakePublisher struct {
	mu  sync.Mutex
	pts []events.Point
	ch  chan events.Point
}

func (p *fakePublisher) Point(pt events.Point) {
	p.mu.Lock()
	p.pts = append(p.pts, pt)
	p.mu.Unlock()
	if p.ch != nil {
		select {
		case p.ch <- pt:
		default:
		}
	}
}

func (p *fakePublisher) Status(events.StatusEvent)     {}
func (p *fakePublisher) Switch(events.SwitchEvent)     {}
func (p *fakePublisher) ToolCall(events.ToolCallEvent) {}

func (p *fakePublisher) snapshot() []events.Point {
	p.mu.Lock()
	defer p.mu.Unlock()
	out := make([]events.Point, len(p.pts))
	copy(out, p.pts)
	return out
}

// waitPoint waits for the next published point (deadline 5 s).
func waitPoint(t *testing.T, pub *fakePublisher) events.Point {
	t.Helper()
	select {
	case pt := <-pub.ch:
		return pt
	case <-time.After(5 * time.Second):
		t.Fatal("timed out waiting for a ring point")
		return events.Point{}
	}
}

func TestRingCapacityAndEviction(t *testing.T) {
	r := newRing(3)
	for ts := int64(1); ts <= 5; ts++ {
		r.append(events.Point{TS: ts})
	}
	pts := r.tail(0, 5)
	if len(pts) != 3 {
		t.Fatalf("tail length = %d, want 3 (capacity)", len(pts))
	}
	// The oldest points were evicted; the tail is chronological.
	if pts[0].TS != 3 || pts[1].TS != 4 || pts[2].TS != 5 {
		t.Errorf("tail ts = %d,%d,%d; want 3,4,5", pts[0].TS, pts[1].TS, pts[2].TS)
	}
}

func TestPointsWindowTail(t *testing.T) {
	// §17.4 step 8: Points(windowS) returns the tail for the window.
	j, _ := newTestJournal(t, nil)
	now := time.Now().Unix()
	j.ring.append(events.Point{TS: now - 100})
	j.ring.append(events.Point{TS: now - 50})
	j.ring.append(events.Point{TS: now - 10})

	if pts := j.Points(60); len(pts) != 2 || pts[0].TS != now-50 || pts[1].TS != now-10 {
		t.Errorf("Points(60) = %v, want ts [%d, %d]", pts, now-50, now-10)
	}
	if pts := j.Points(0); len(pts) != 3 {
		t.Errorf("Points(0) = %d points, want 3 (whole ring)", len(pts))
	}
	if pts := j.Points(1000); len(pts) != 3 {
		t.Errorf("Points(1000) = %d points, want 3", len(pts))
	}
}

func TestSamplerPointFields(t *testing.T) {
	// §17.4 step 8 + §9.2: one point per tick with exactly the three
	// per-model series and the four per-gateway series.
	j, _ := newTestJournal(t, nil)
	src := &fakeLoadSource{}
	src.set(LoadRow{Model: "gateway-a/model-pro", Inflight: 2, ActiveSessions: 1})
	pub := &fakePublisher{ch: make(chan events.Point, 8)}

	now := time.Now().Unix()
	seedRecords(t, j, Record{
		TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
		PromptTokens: 600, CompletionTokens: 400, TokS: 25, TTFTMs: 80, TotalMs: 10080,
	})

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	j.samplerInterval = 20 * time.Millisecond
	j.livePublish = 20 * time.Millisecond
	j.StartSampler(ctx, src, pub)

	pt := waitPoint(t, pub)
	if pt.TS < now || pt.TS > time.Now().Unix()+1 {
		t.Errorf("point ts = %d, want around %d", pt.TS, now)
	}
	// Per-model series: inflight and active_sessions from the router
	// rows, tok_s_agg = completion tokens spread over the generation
	// interval: 400 completion tokens over 10 s read 40 tok/s over the
	// ~10 s window (the 600 prompt tokens never enter the window).
	if len(pt.Models) != 1 {
		t.Fatalf("point models = %d, want 1", len(pt.Models))
	}
	mv := pt.Models[0]
	if mv.ID != "gateway-a/model-pro" || mv.Inflight != 2 || mv.ActiveSessions != 1 {
		t.Errorf("model values = %+v", mv)
	}
	if want := 400.0 / 10; mv.TokSAgg < want-1e-9 || mv.TokSAgg > want+1e-9 {
		t.Errorf("tok_s_agg = %v, want %v", mv.TokSAgg, want)
	}
	// Per-gateway series: rolling tok_s mean, ttft mean, per-minute
	// request and error rates over the 60 s window.
	if len(pt.Gateways) != 1 {
		t.Fatalf("point gateways = %d, want 1", len(pt.Gateways))
	}
	gv := pt.Gateways[0]
	if gv.ID != "gateway-a" {
		t.Errorf("gateway id = %q, want gateway-a", gv.ID)
	}
	if gv.TokS != 25 || gv.TTFTMs != 80 {
		t.Errorf("gateway tok_s/ttft = %v/%v, want 25/80", gv.TokS, gv.TTFTMs)
	}
	if gv.ReqMin != 1 || gv.ErrMin != 0 {
		t.Errorf("gateway req_min/err_min = %v/%v, want 1/0", gv.ReqMin, gv.ErrMin)
	}

	// The sampler also appends to the ring.
	deadline := time.Now().Add(2 * time.Second)
	for {
		if len(j.Points(0)) > 0 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("ring stayed empty while the sampler published")
		}
		time.Sleep(10 * time.Millisecond)
	}
}

func TestSamplerErrMinAndProbeExclusion(t *testing.T) {
	// §9.2: ring series are computed over source=real records only —
	// probes never enter the ring.
	j, _ := newTestJournal(t, nil)
	src := &fakeLoadSource{}
	src.set(LoadRow{Model: "gateway-a/model-pro", Inflight: 0, ActiveSessions: 0})
	pub := &fakePublisher{ch: make(chan events.Point, 8)}

	now := time.Now().Unix()
	// One real error (err_min) and one probe that must stay invisible.
	seedRecords(t, j,
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 503, Error: "upstream 503"},
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "probe", Status: 200,
			PromptTokens: 1000, CompletionTokens: 1000, TokS: 999},
	)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	j.samplerInterval = 20 * time.Millisecond
	j.livePublish = 20 * time.Millisecond
	j.StartSampler(ctx, src, pub)

	pt := waitPoint(t, pub)
	if len(pt.Gateways) != 1 {
		t.Fatalf("point gateways = %d, want 1", len(pt.Gateways))
	}
	gv := pt.Gateways[0]
	if gv.ErrMin != 1 {
		t.Errorf("err_min = %v, want 1", gv.ErrMin)
	}
	if gv.ReqMin != 1 {
		t.Errorf("req_min = %v, want 1 (probe excluded)", gv.ReqMin)
	}
	// The probe's tokens must not enter tok_s_agg: the real record has
	// no tokens, so the aggregate speed stays 0.
	if len(pt.Models) != 1 {
		t.Fatalf("point models = %d, want 1 (router row)", len(pt.Models))
	}
	if pt.Models[0].TokSAgg != 0 {
		t.Errorf("tok_s_agg = %v, want 0 (probe tokens never enter the ring)", pt.Models[0].TokSAgg)
	}
}

func TestStartSamplerIdempotent(t *testing.T) {
	j, _ := newTestJournal(t, nil)
	src := &fakeLoadSource{}
	pub := &fakePublisher{ch: make(chan events.Point, 256)}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	j.samplerInterval = 30 * time.Millisecond
	j.livePublish = 30 * time.Millisecond
	j.StartSampler(ctx, src, pub)
	j.StartSampler(ctx, src, pub) // second call must be a no-op
	waitPoint(t, pub)
	// One sampler with a 30 ms live publish cadence publishes at most
	// ~11 points in the sampled span (a ticker never runs faster than
	// its interval); a doubled sampler would publish roughly twice as
	// many.
	time.Sleep(300 * time.Millisecond)
	cancel()
	time.Sleep(50 * time.Millisecond)
	if n := len(pub.snapshot()); n > 15 {
		t.Errorf("published %d points in ~330 ms; sampler probably runs twice", n)
	}
}

func TestSamplerPublishDecoupledFromRingAppend(t *testing.T) {
	// Owner request 2026-12-31: the live publish cadence is decoupled
	// from the ring append cadence (history retention): with a 10 ms
	// livePublish and a 300 ms samplerInterval, the publisher receives
	// many points while the ring stays nearly empty.
	j, _ := newTestJournal(t, nil)
	src := &fakeLoadSource{}
	pub := &fakePublisher{}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	j.livePublish = 10 * time.Millisecond
	j.samplerInterval = 300 * time.Millisecond
	j.StartSampler(ctx, src, pub)

	time.Sleep(250 * time.Millisecond)
	cancel()
	time.Sleep(50 * time.Millisecond)

	if n := len(pub.snapshot()); n < 5 {
		t.Errorf("published %d points in ~250 ms at a 10 ms live cadence; want >= 5", n)
	}
	if n := len(j.Points(0)); n > 2 {
		t.Errorf("ring holds %d points at a 300 ms append cadence over ~250 ms; want <= 2", n)
	}
}

func TestGatewaySpeedsRollingMean(t *testing.T) {
	// §17.4 step 9: GatewaySpeeds returns the rolling means of the
	// internal per-gateway windows (real records only).
	j, _ := newTestJournal(t, nil)
	now := time.Now().Unix()
	seedRecords(t, j,
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200, TokS: 30, TTFTMs: 100},
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200, TokS: 10, TTFTMs: 0},
		// A probe must not move the means.
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "probe", Status: 200, TokS: 500, TTFTMs: 999},
	)
	speeds := j.GatewaySpeeds()
	if len(speeds) != 1 {
		t.Fatalf("gateway speeds = %d, want 1", len(speeds))
	}
	gs := speeds[0]
	if gs.Gateway != "gateway-a" {
		t.Errorf("gateway = %q, want gateway-a", gs.Gateway)
	}
	// Rolling mean over the tok_s samples > 0: (30 + 10) / 2 = 20.
	if gs.TokS != 20 {
		t.Errorf("tok_s = %v, want 20", gs.TokS)
	}
	// TTFT mean over the samples > 0: 100 / 1 = 100.
	if gs.TTFTMs != 100 {
		t.Errorf("ttft_ms = %v, want 100", gs.TTFTMs)
	}
}

func TestModelTokSAggPromptDoesNotInflate(t *testing.T) {
	// Regression (owner screenshot): the per-model speed window once
	// fed prompt+completion tokens into the record's start second, so
	// a large prompt read as a huge generation speed (a ~57k-token
	// prompt displayed as ~5700 tok/s). The window now counts
	// completion tokens only: 1000 completion tokens over a 10 s
	// generation must read 100 tok/s, never thousands.
	j, _ := newTestJournal(t, nil)
	now := time.Now().Unix()
	seedRecords(t, j, Record{
		TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
		PromptTokens: 57000, CompletionTokens: 1000, TotalMs: 10000,
	})
	for _, at := range []int64{now, now + 1} {
		v, ok := j.win.modelTokSAgg(at)["gateway-a/model-pro"]
		if !ok {
			t.Fatalf("model missing from tok_s_agg at nowS=%d", at)
		}
		if v < 100-1e-9 || v > 100+1e-9 {
			t.Errorf("tok_s_agg at nowS=%d = %v, want 100 (1000 completion tokens / 10 s window); the prompt-inflated reading would be 5800", at, v)
		}
	}
}

func TestModelTokSAggSpreadBuckets(t *testing.T) {
	// §9.2: one record's completion tokens spread across the whole
	// seconds of its generation interval — gen = (TotalMs - TTFTMs) /
	// 1000 — instead of landing in the start second; the tail bucket
	// clamps the remainder so the buckets total exactly the completion.
	j, _ := newTestJournal(t, nil)
	now := time.Now().Unix()
	seedRecords(t, j,
		Record{
			TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
			CompletionTokens: 1000, TTFTMs: 2000, TotalMs: 10000, // gen = 8 s
		},
		Record{
			TS: now, Gateway: "gateway-b", Model: "model-x", Source: "real", Status: 200,
			CompletionTokens: 1005, TotalMs: 10000, // gen = 10 s, tail clamps 5
		},
	)
	// 1000 tokens over 8 s: eight buckets of exactly 125 at now..now+7.
	buckets := j.win.mdl["gateway-a/model-pro"]
	if len(buckets) != 8 {
		t.Fatalf("model-pro buckets = %d, want 8", len(buckets))
	}
	for i, b := range buckets {
		if b.sec != now+int64(i) || b.tokens != 125 {
			t.Errorf("model-pro bucket %d = {sec:%d tokens:%d}, want {sec:%d tokens:125}", i, b.sec, b.tokens, now+int64(i))
		}
	}
	// 1005 tokens over 10 s: ten buckets of 100, the tail clamps 5.
	buckets = j.win.mdl["gateway-b/model-x"]
	if len(buckets) != 10 {
		t.Fatalf("model-x buckets = %d, want 10", len(buckets))
	}
	for i, b := range buckets {
		want := int64(100)
		if i == 9 {
			want = 105
		}
		if b.sec != now+int64(i) || b.tokens != want {
			t.Errorf("model-x bucket %d = {sec:%d tokens:%d}, want {sec:%d tokens:%d}", i, b.sec, b.tokens, now+int64(i), want)
		}
	}
}

func TestModelTokSAggSpreadCurve(t *testing.T) {
	// The spread reads as a true generation-speed curve: the aggregate
	// holds the real rate while the window covers the spread buckets,
	// then decays with the window instead of spiking and staying high.
	j, _ := newTestJournal(t, nil)
	now := time.Now().Unix()
	seedRecords(t, j, Record{
		TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
		CompletionTokens: 1000, TotalMs: 10000, // 100 tok/s over 10 s
	})
	// now+5: the window fully covers the spread — the true rate;
	// now+15: four of the ten buckets left; now+25: gone entirely.
	for _, tc := range []struct {
		at   int64
		want float64
	}{
		{now + 5, 100},
		{now + 15, 40},
		{now + 25, 0},
	} {
		v, ok := j.win.modelTokSAgg(tc.at)["gateway-a/model-pro"]
		if !ok {
			v = 0
		}
		if v < tc.want-1e-9 || v > tc.want+1e-9 {
			t.Errorf("tok_s_agg at nowS=%d = %v, want %v", tc.at, v, tc.want)
		}
	}
}

func TestModelTokSAggCompletionOnly(t *testing.T) {
	// Completion tokens only, and only when there is a generation time
	// to spread them over: prompt-only records never enter the window,
	// a completion without any timing has nothing to spread, and a TTFT
	// larger than the total falls back to the total as gen.
	j, _ := newTestJournal(t, nil)
	now := time.Now().Unix()
	seedRecords(t, j,
		// Prompt-only record: must not appear in the window at all.
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200, PromptTokens: 9999, TotalMs: 5000},
		// Completion without any generation time: nothing to spread.
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200, CompletionTokens: 50},
		// Error record with a partial generation: spreads like any
		// other completion (the old window counted its tokens too).
		Record{TS: now, Gateway: "gateway-b", Model: "model-x", Source: "real", Status: 500, Error: "boom", CompletionTokens: 20, TotalMs: 2000},
		// TTFT larger than the total: gen falls back to TotalMs = 3 s.
		Record{TS: now, Gateway: "gateway-b", Model: "model-y", Source: "real", Status: 200, CompletionTokens: 300, TTFTMs: 5000, TotalMs: 3000},
	)
	agg := j.win.modelTokSAgg(now)
	if _, ok := agg["gateway-a/model-pro"]; ok {
		t.Errorf("prompt-only/no-timing model entered the window: %v", agg)
	}
	if v := agg["gateway-b/model-x"]; v < 2-1e-9 || v > 2+1e-9 {
		t.Errorf("model-x tok_s_agg = %v, want 2 (20 completion tokens / 10 s window)", v)
	}
	if v := agg["gateway-b/model-y"]; v < 30-1e-9 || v > 30+1e-9 {
		t.Errorf("model-y tok_s_agg = %v, want 30 (300 completion tokens / 10 s window)", v)
	}
	// model-x spread over its 2 s generation: two buckets of 10.
	if buckets := j.win.mdl["gateway-b/model-x"]; len(buckets) != 2 ||
		buckets[0].sec != now || buckets[0].tokens != 10 ||
		buckets[1].sec != now+1 || buckets[1].tokens != 10 {
		t.Errorf("model-x buckets = %+v, want two buckets of 10 at now, now+1", j.win.mdl["gateway-b/model-x"])
	}
	// model-y used the TotalMs fallback: three buckets of 100.
	if buckets := j.win.mdl["gateway-b/model-y"]; len(buckets) != 3 ||
		buckets[0].tokens != 100 || buckets[1].tokens != 100 || buckets[2].tokens != 100 ||
		buckets[2].sec != now+2 {
		t.Errorf("model-y buckets = %+v, want three buckets of 100 at now..now+2", j.win.mdl["gateway-b/model-y"])
	}
}

// TestBuildPointRigMergeOnlyMatchingRow pins the T-M merge site: the
// poller's published rig rate lands ONLY on the model row whose
// "gateway/model" key matches exactly; every other row keeps RigTokS
// nil (absent on the wire). The merge copies the published pointer —
// the snapshot value stays untouched.
func TestBuildPointRigMergeOnlyMatchingRow(t *testing.T) {
	j, _ := newTestJournal(t, nil)
	src := &fakeLoadSource{}
	src.set(
		LoadRow{Model: "gateway-a/model-pro", Inflight: 1, ActiveSessions: 1},
		LoadRow{Model: "gateway-a/model-x"},
		LoadRow{Model: "gateway-b/model-x"},
	)
	rate := 42.5
	setRigRatesForTest(t, map[string]*float64{"gateway-a/model-pro": &rate})

	p := j.buildPoint(src, time.Now())
	byID := make(map[string]events.ModelValues, len(p.Models))
	for _, mv := range p.Models {
		byID[mv.ID] = mv
	}
	if len(byID) != 3 {
		t.Fatalf("point models = %d, want 3: %+v", len(byID), p.Models)
	}
	mv := byID["gateway-a/model-pro"]
	if mv.RigTokS == nil || math.Abs(*mv.RigTokS-42.5) > 1e-9 {
		t.Errorf("gateway-a/model-pro RigTokS = %v, want 42.5", mv.RigTokS)
	}
	if byID["gateway-a/model-x"].RigTokS != nil {
		t.Errorf("gateway-a/model-x RigTokS = %v, want nil (the rig does not serve it)", byID["gateway-a/model-x"].RigTokS)
	}
	if byID["gateway-b/model-x"].RigTokS != nil {
		t.Errorf("gateway-b/model-x RigTokS = %v, want nil (different gateway)", byID["gateway-b/model-x"].RigTokS)
	}
	// The merge copies the pointer: the published snapshot is untouched.
	if rate != 42.5 {
		t.Errorf("published rate mutated: %v", rate)
	}

	// Wire format: only the matching row carries rig_tok_s (omitempty).
	body, err := json.Marshal(p.Models)
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	if n := strings.Count(string(body), "rig_tok_s"); n != 1 {
		t.Errorf("marshalled point = %s, want exactly one rig_tok_s key", body)
	}
}

// TestBuildPointRigJoinMismatchPublishesNothing pins the join rule:
// when the rig serves a model the hub does not list (a mid-flight model
// swap), no row matches — no row carries the field and the gray line
// simply does not exist (T-M degradation: absent, never stale).
func TestBuildPointRigJoinMismatchPublishesNothing(t *testing.T) {
	j, _ := newTestJournal(t, nil)
	src := &fakeLoadSource{}
	src.set(
		LoadRow{Model: "gateway-a/model-pro"},
		LoadRow{Model: "gateway-a/model-x"},
	)
	rate := 99.0
	setRigRatesForTest(t, map[string]*float64{"gateway-a/other-model": &rate})

	p := j.buildPoint(src, time.Now())
	if len(p.Models) != 2 {
		t.Fatalf("point models = %d, want 2", len(p.Models))
	}
	for _, mv := range p.Models {
		if mv.RigTokS != nil {
			t.Errorf("row %s RigTokS = %v, want nil (join mismatch publishes nothing)", mv.ID, mv.RigTokS)
		}
	}
	body, err := json.Marshal(p.Models)
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	if strings.Contains(string(body), "rig_tok_s") {
		t.Errorf("marshalled point = %s, want no rig_tok_s key", body)
	}
}

// TestBuildPointRigMergeKeepsSingleConsumerRule pins the SPEED-CAL
// interaction: the rig merge must not add a Δ/Δt consumer — with a rig
// snapshot installed and status-style (non-consuming) reads interleaved,
// the published tok_s_agg stays the pure Δtokens/Δt window of the
// sampler reads (smoothed by the RATE-SMOOTH EWMA, nothing else), and
// the rig value rides along on the same row.
func TestBuildPointRigMergeKeepsSingleConsumerRule(t *testing.T) {
	j, _ := newTestJournal(t, nil)
	src := &fakeLoadSource{}
	src.set(LoadRow{Model: "gateway-a/model-pro"})
	rigRate := 9.0
	setRigRatesForTest(t, map[string]*float64{"gateway-a/model-pro": &rigRate})

	lr := j.LiveRate()
	c := lr.Counter("gateway-a/model-pro")
	t0 := time.Now()
	lr.Rates(t0) // sampler read #1: window start (publishes 0)
	c.Add(100)
	p1 := j.buildPoint(src, t0.Add(time.Second)) // sampler read #2: 100 tok/s
	mv := p1.Models[0]
	if mv.ID != "gateway-a/model-pro" {
		t.Fatalf("model row = %q, want gateway-a/model-pro", mv.ID)
	}
	if math.Abs(mv.TokSAgg-100) > 1e-9 {
		t.Fatalf("tok_s_agg = %v, want 100 (100 tokens / 1 s)", mv.TokSAgg)
	}
	if mv.RigTokS == nil || math.Abs(*mv.RigTokS-9) > 1e-9 {
		t.Fatalf("RigTokS = %v, want 9 (the rig merge rides the same row)", mv.RigTokS)
	}

	// Status-style reads between sampler ticks (the /api/status and the
	// monitor shapes): repeated, they must NOT advance the windows.
	for i := 0; i < 3; i++ {
		if got := j.publishedRates()["gateway-a/model-pro"]; math.Abs(got-100) > 1e-9 {
			t.Fatalf("publishedRates = %v, want the last published 100 (read %d)", got, i)
		}
		_ = j.GatewaySpeeds()
	}

	// The sampler keeps the pure-stream window: 50 more tokens over the
	// 1 s since the last consumed read → the raw Δ/Δt still reads
	// exactly 50 tok/s, and the published value is the RATE-SMOOTH EWMA
	// step toward it: s = 100 + α·(50 − 100), α = 1 − exp(−Δt/τ) with
	// Δt = 1 s and τ = rateSmoothTau = 2 s.
	c.Add(50)
	p2 := j.buildPoint(src, t0.Add(2*time.Second))
	mv2 := p2.Models[0]
	want := 100 - 50*(1-math.Exp(-1/rateSmoothTau.Seconds()))
	if math.Abs(mv2.TokSAgg-want) > 1e-9 {
		t.Errorf("tok_s_agg = %v, want %v (the EWMA step toward the raw 50; the interleaved reads must not slice the windows)", mv2.TokSAgg, want)
	}
	if mv2.RigTokS == nil || math.Abs(*mv2.RigTokS-9) > 1e-9 {
		t.Errorf("RigTokS = %v, want 9 on every point of the matching row", mv2.RigTokS)
	}
}
