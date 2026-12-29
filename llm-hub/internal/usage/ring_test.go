package usage

import (
	"context"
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
		PromptTokens: 600, CompletionTokens: 400, TokS: 25, TTFTMs: 80,
	})

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	j.samplerInterval = 20 * time.Millisecond
	j.StartSampler(ctx, src, pub)

	pt := waitPoint(t, pub)
	if pt.TS < now || pt.TS > time.Now().Unix()+1 {
		t.Errorf("point ts = %d, want around %d", pt.TS, now)
	}
	// Per-model series: inflight and active_sessions from the router
	// rows, tok_s_agg = tokens of the model over the ~10 s window / 10.
	if len(pt.Models) != 1 {
		t.Fatalf("point models = %d, want 1", len(pt.Models))
	}
	mv := pt.Models[0]
	if mv.ID != "gateway-a/model-pro" || mv.Inflight != 2 || mv.ActiveSessions != 1 {
		t.Errorf("model values = %+v", mv)
	}
	if want := 1000.0 / 10; mv.TokSAgg < want-1e-9 || mv.TokSAgg > want+1e-9 {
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
	j.StartSampler(ctx, src, pub)
	j.StartSampler(ctx, src, pub) // second call must be a no-op
	waitPoint(t, pub)
	// One sampler at a 30 ms tick publishes at most ~11 points in the
	// sampled span (a ticker never runs faster than its interval); a
	// doubled sampler would publish roughly twice as many.
	time.Sleep(300 * time.Millisecond)
	cancel()
	time.Sleep(50 * time.Millisecond)
	if n := len(pub.snapshot()); n > 15 {
		t.Errorf("published %d points in ~330 ms; sampler probably runs twice", n)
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
