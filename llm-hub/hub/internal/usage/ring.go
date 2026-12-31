package usage

import (
	"context"
	"sort"
	"sync"
	"time"

	"llm-hub/internal/events"
)

const (
	// ringCapacity is the fixed capacity of the history ring: 4500 points
	// at one point per ~2 s ≈ 2.5 h of history (§9.2).
	ringCapacity = 4500
	// defaultSamplerInterval is the ring append cadence (§9.2: one
	// point every ~2 s) — it drives history retention and stays as it
	// is. Live publishing runs on its own faster cadence
	// (livePublishInterval) so a faster UI does not shrink the ring.
	defaultSamplerInterval = 2 * time.Second
	// livePublishInterval is the live publish cadence (owner request
	// 2026-12-31: live status updates at 500 ms). The sampler
	// publishes a live point at this period without appending to the
	// ring; the ring append cadence — history retention — stays at
	// defaultSamplerInterval. Settings-based tuning is a future item;
	// the value is visible here per the project rule.
	livePublishInterval = 500 * time.Millisecond
	// gatewayWindowS is the sliding window of the per-gateway series
	// (tok_s rolling mean, ttft_ms, req_min, err_min — §9.2). 60 s keeps
	// req_min/err_min directly readable as per-minute rates.
	gatewayWindowS = 60
	// modelWindowS is the sliding window of the per-model tok_s_agg
	// series (§9.2: completion tokens of that model — spread across
	// each second of their generation interval — over a sliding ~10 s
	// window divided by the window).
	modelWindowS = 10
)

// ring is the in-memory fixed-size circular buffer of history points
// (§9.2). Appends overwrite the oldest point when full; reads copy the
// tail under the lock.
type ring struct {
	mu    sync.Mutex
	pts   []events.Point
	head  int // index of the oldest point
	count int
	cap   int
}

func newRing(capacity int) *ring {
	return &ring{pts: make([]events.Point, 0, capacity), cap: capacity}
}

func (r *ring) append(p events.Point) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.count < r.cap {
		r.pts = append(r.pts, p)
		r.count++
		return
	}
	r.pts[r.head] = p
	r.head = (r.head + 1) % r.cap
}

// tail returns the points newer than nowS-windowS in chronological
// order; windowS <= 0 returns the whole ring.
func (r *ring) tail(windowS int, nowS int64) []events.Point {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make([]events.Point, 0, r.count)
	cutoff := nowS - int64(windowS)
	for i := 0; i < r.count; i++ {
		p := r.pts[(r.head+i)%r.cap]
		if windowS <= 0 || p.TS >= cutoff {
			out = append(out, p)
		}
	}
	return out
}

func (r *ring) reset() {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.pts = make([]events.Point, 0, r.cap)
	r.head = 0
	r.count = 0
}

// gwBucket is one second of one gateway's activity inside the sliding
// gateway window.
type gwBucket struct {
	sec     int64
	req     int64
	err     int64
	tokSum  float64 // sum of per-record tok_s samples (tok_s > 0)
	tokN    int64
	ttftSum float64
	ttftN   int64
}

// mdlBucket is one second of one model's completion tokens (the tok_s_agg
// window, §9.2): each record spreads its completion tokens across the
// whole seconds of its generation interval (noteModelTokens), so a bucket
// holds the tokens generated during that second — prompt tokens never
// enter it.
type mdlBucket struct {
	sec    int64
	tokens int64
}

// gatewaySpeeds is the live per-gateway view built from the sliding
// window (ring points and GatewaySpeeds share it).
type gatewaySpeeds struct {
	tokS   float64 // rolling mean of the per-record tok_s samples
	ttftMs float64 // mean of the per-record TTFT samples
	reqMin float64 // requests per minute over the 60 s window
	errMin float64 // errors per minute over the 60 s window
}

// windowSet holds the internal per-gateway and per-model sliding windows
// the ring sampler reads (§17.4 step 8). Fed exclusively with
// source=real records — probes never enter the ring series (§9.2).
type windowSet struct {
	mu  sync.Mutex
	gw  map[string][]gwBucket
	mdl map[string][]mdlBucket
}

func newWindowSet() *windowSet {
	return &windowSet{
		gw:  make(map[string][]gwBucket),
		mdl: make(map[string][]mdlBucket),
	}
}

// noteRecords folds one committed batch of records into the windows.
// Probe records are skipped here (§9.2: ring series are real-only).
func (w *windowSet) noteRecords(rs []Record) {
	w.mu.Lock()
	defer w.mu.Unlock()
	for i := range rs {
		r := &rs[i]
		if r.Source == sourceProbe {
			continue
		}
		sec := r.TS
		gw := pushGwBucket(w.gw[r.Gateway], sec)
		if len(gw) > gatewayWindowS+8 {
			// Write-side pruning keeps the memory bounded even when
			// nobody reads the windows (the readers prune by time).
			gw = gw[len(gw)-gatewayWindowS:]
		}
		b := &gw[len(gw)-1]
		b.req++
		if isErrRecord(r) {
			b.err++
		}
		if r.TokS > 0 {
			b.tokSum += r.TokS
			b.tokN++
		}
		if r.TTFTMs > 0 {
			b.ttftSum += r.TTFTMs
			b.ttftN++
		}
		w.gw[r.Gateway] = gw

		w.noteModelTokens(r.Gateway+"/"+r.Model, r)
	}
}

// noteModelTokens folds one record into the per-model speed window
// (§9.2) with completion tokens only: prompt tokens never inflate the
// generation speed. The completion is spread across the generation
// interval instead of landing in the record's start second: gen is
// (TotalMs - TTFTMs) / 1000 seconds, falling back to TotalMs when the
// difference is not positive; every whole second of [TS, TS+gen)
// receives completion/gen tokens and the tail bucket clamps the
// remainder, so the spread totals exactly the completion. Records
// without completion tokens — or without any generation time to
// spread them over — contribute nothing. The caller holds w.mu.
func (w *windowSet) noteModelTokens(key string, r *Record) {
	if r.CompletionTokens <= 0 {
		return
	}
	gen := (r.TotalMs - r.TTFTMs) / 1000.0
	if gen <= 0 {
		gen = r.TotalMs / 1000.0
	}
	if gen <= 0 {
		return
	}
	secs := int64(gen)
	if secs < 1 {
		secs = 1 // sub-second generation: one bucket clamps all of it
	}
	per := r.CompletionTokens / secs
	left := r.CompletionTokens - per*secs
	for i := int64(0); i < secs; i++ {
		tokens := per
		if i == secs-1 {
			tokens += left
		}
		mdl := pushMdlBucket(w.mdl[key], r.TS+i)
		if len(mdl) > modelWindowS+8 {
			// Write-side pruning keeps the memory bounded even when
			// nobody reads the windows (the readers prune by time).
			mdl = mdl[len(mdl)-modelWindowS:]
		}
		mdl[len(mdl)-1].tokens += tokens
		w.mdl[key] = mdl
	}
}

// pushGwBucket appends (or reuses) the bucket of the given second; the
// slice stays sorted by sec because records arrive in roughly chronological
// order and out-of-order seconds are appended at the end (readers scan
// the whole slice anyway).
func pushGwBucket(buckets []gwBucket, sec int64) []gwBucket {
	if n := len(buckets); n > 0 && buckets[n-1].sec == sec {
		return buckets
	}
	return append(buckets, gwBucket{sec: sec})
}

func pushMdlBucket(buckets []mdlBucket, sec int64) []mdlBucket {
	if n := len(buckets); n > 0 && buckets[n-1].sec == sec {
		return buckets
	}
	return append(buckets, mdlBucket{sec: sec})
}

// gatewayValues returns the live per-gateway series over the last
// gatewayWindowS seconds, pruning expired buckets.
func (w *windowSet) gatewayValues(nowS int64) map[string]gatewaySpeeds {
	w.mu.Lock()
	defer w.mu.Unlock()
	out := make(map[string]gatewaySpeeds, len(w.gw))
	cutoff := nowS - gatewayWindowS
	for id, buckets := range w.gw {
		kept := buckets[:0]
		var req, errs int64
		var tokSum float64
		var tokN int64
		var ttftSum float64
		var ttftN int64
		for _, b := range buckets {
			if b.sec <= cutoff {
				continue
			}
			kept = append(kept, b)
			req += b.req
			errs += b.err
			tokSum += b.tokSum
			tokN += b.tokN
			ttftSum += b.ttftSum
			ttftN += b.ttftN
		}
		if len(kept) == 0 {
			delete(w.gw, id)
			continue
		}
		w.gw[id] = kept
		gs := gatewaySpeeds{reqMin: float64(req), errMin: float64(errs)}
		// The window is exactly one minute: counts are per-minute rates.
		if tokN > 0 {
			gs.tokS = tokSum / float64(tokN)
		}
		if ttftN > 0 {
			gs.ttftMs = ttftSum / float64(ttftN)
		}
		out[id] = gs
	}
	return out
}

// modelTokSAgg returns the per-model aggregate generation speed (§9.2):
// the completion tokens of that model over a sliding ~10 s window
// divided by the window. noteModelTokens spreads each record's
// completion across the seconds of its generation interval, so the
// aggregate reads the true tokens-per-second rate of the generations
// overlapping the window (prompt tokens never enter it).
func (w *windowSet) modelTokSAgg(nowS int64) map[string]float64 {
	w.mu.Lock()
	defer w.mu.Unlock()
	out := make(map[string]float64, len(w.mdl))
	cutoff := nowS - modelWindowS
	for id, buckets := range w.mdl {
		kept := buckets[:0]
		var tokens int64
		for _, b := range buckets {
			if b.sec <= cutoff {
				continue
			}
			kept = append(kept, b)
			tokens += b.tokens
		}
		if len(kept) == 0 {
			delete(w.mdl, id)
			continue
		}
		w.mdl[id] = kept
		out[id] = float64(tokens) / modelWindowS
	}
	return out
}

func (w *windowSet) reset() {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.gw = make(map[string][]gwBucket)
	w.mdl = make(map[string][]mdlBucket)
}

// StartSampler runs two cadences over src.LoadRows() and the internal
// per-gateway/per-model windows (§9.2, §17.4 step 8): the ring append
// cadence adds one history point every ~2 s (history retention), while
// the faster live cadence (500 ms, owner request 2026-12-31) publishes
// points to pub without appending. The sampler runs until ctx is done;
// calling it more than once is a no-op (the composition root starts it
// once). Ring series cover source=real records only.
func (j *Journal) StartSampler(ctx context.Context, src LoadSource, pub events.Publisher) {
	j.samplerOnce.Do(func() {
		go j.samplerLoop(ctx, src, pub)
	})
}

// samplerLoop drives the two cadences of StartSampler: the ring ticker
// (j.samplerInterval, default ~2 s) ONLY appends to the ring (history
// retention), the live ticker (j.livePublish, default 500 ms) ONLY
// publishes to pub without appending. The live ticker exists only when
// pub != nil; otherwise the select ignores its (nil) channel.
func (j *Journal) samplerLoop(ctx context.Context, src LoadSource, pub events.Publisher) {
	interval := j.samplerInterval
	if interval <= 0 {
		interval = defaultSamplerInterval
	}
	ringTicker := time.NewTicker(interval)
	defer ringTicker.Stop()

	liveInterval := j.livePublish
	if liveInterval <= 0 {
		liveInterval = livePublishInterval
	}
	var liveC <-chan time.Time // nil when pub == nil: the select never fires
	if pub != nil {
		liveTicker := time.NewTicker(liveInterval)
		defer liveTicker.Stop()
		liveC = liveTicker.C
	}

	for {
		select {
		case <-ctx.Done():
			return
		case <-ringTicker.C:
			j.ring.append(j.buildPoint(src, time.Now()))
		case <-liveC:
			pub.Point(j.buildPoint(src, time.Now()))
		}
	}
}

// liveRates returns the live per-model rate snapshot — the SMOOTHED
// publish path (RATE-SMOOTH, owner directive 2026-12-31): RatesSmoothed
// advances the Δ/Δt windows exactly once (single-consumer rule,
// SPEED-CAL) and folds each consumed window's raw rate into the
// time-aware EWMA (τ = 2 s) whose value becomes the published rate —
// the chart, /api/status, the monitor and the cards all read it back
// through publishedRates. Or nil when no registry is attached: the nil
// guard keeps hand-built journals on the pure fallback path.
func (j *Journal) liveRates(now time.Time) map[string]float64 {
	if j.live == nil {
		return nil
	}
	return j.live.RatesSmoothed(now)
}

// publishedRates returns the NON-CONSUMING live snapshot — each key's
// last published rate — or nil when no registry is attached
// (single-consumer rule, SPEED-CAL: the status/monitor readers must
// never advance the sampler's Δ/Δt windows, so the value they report
// equals the last published chart value by construction).
func (j *Journal) publishedRates() map[string]float64 {
	if j.live == nil {
		return nil
	}
	return j.live.PublishedRates()
}

// buildPoint assembles one history point (§9.2): per-model values
// (inflight, active_sessions from the router snapshot plus tok_s_agg)
// and per-gateway values (tok_s, ttft_ms, req_min, err_min). The
// tok_s_agg / gateway tok_s values prefer the LIVE registry (the
// current aggregate throughput measured over Δtokens/Δt of the
// CALIBRATED estimates — owner semantics 2026-12-31, calibration
// SPEED-CAL — smoothed by the time-aware EWMA τ=2 s of RatesSmoothed,
// RATE-SMOOTH: step changes ramp instead of jumping); the commit-driven windows (noteModelTokens /
// gatewayValues) stay as the FALLBACK for models and gateways without
// live entries (e.g. right after a restart, before new traffic). The
// buildPoint path is the only consumer that advances the Δ/Δt windows
// (single-consumer rule): both the ring append tick and the live
// publish tick run on the one sampler goroutine. The gray rig line
// (T-M) rides the same path: the merged rig rate is a pointer copy
// from the poller's published snapshot — no new Δ/Δt consumer.
func (j *Journal) buildPoint(src LoadSource, now time.Time) events.Point {
	nowS := now.Unix()
	p := events.Point{TS: nowS}

	tokAgg := j.win.modelTokSAgg(nowS)
	live := j.liveRates(now)

	// Per-model series: the union of the router rows, the models with
	// recent committed token activity (the fallback) and the models
	// with live registry entries. The live loop runs last so its value
	// wins over the fallback: it measures what the model generates NOW
	// (sum over all parallel connections), the fallback covers models
	// without a live entry.
	seen := make(map[string]events.ModelValues, len(tokAgg)+len(live))
	if src != nil {
		for _, row := range src.LoadRows() {
			seen[row.Model] = events.ModelValues{
				ID:             row.Model,
				Inflight:       row.Inflight,
				ActiveSessions: row.ActiveSessions,
			}
		}
	}
	for id, v := range tokAgg {
		mv, ok := seen[id]
		if !ok {
			mv = events.ModelValues{ID: id}
		}
		mv.TokSAgg = v
		seen[id] = mv
	}
	for id, v := range live {
		mv, ok := seen[id]
		if !ok {
			mv = events.ModelValues{ID: id}
		}
		mv.TokSAgg = v
		seen[id] = mv
	}
	// T-M gray rig line: merge the poller's smoothed rig rate into the
	// rows whose "gateway/model" key the rig currently serves (the
	// poller pre-joins on the exact gateway-scoped key — alias ids are
	// routing variants, never physical rows, so they never match).
	// Every other row keeps RigTokS nil: the field stays absent on the
	// wire and the web draws a gap. The merge is one atomic snapshot
	// load plus a map lookup and a pointer copy per matching row — no
	// allocation on this path (T-M hot-path rule).
	if rig := loadRigRates(); len(rig) > 0 {
		for id, mv := range seen {
			if rigTokS, ok := rig[id]; ok {
				mv.RigTokS = rigTokS
				seen[id] = mv
			}
		}
	}
	if len(seen) > 0 {
		p.Models = make([]events.ModelValues, 0, len(seen))
		for _, mv := range seen {
			p.Models = append(p.Models, mv)
		}
		sort.Slice(p.Models, func(i, k int) bool { return p.Models[i].ID < p.Models[k].ID })
	}

	// Per-gateway series. The commit-driven window keeps the ttft_ms /
	// req_min / err_min series and the tok_s fallback; the gateway's
	// tok_s prefers the live sum of its models' rates (owner: «общую
	// скорость на модель шлюза»). A gateway with ONLY live entries (busy
	// before any completion landed) still shows its throughput.
	gwLive := gatewayRateSums(live)
	gwVals := j.win.gatewayValues(nowS)
	gwOut := make(map[string]events.GatewayValues, len(gwVals)+len(gwLive))
	for id, gs := range gwVals {
		gwOut[id] = events.GatewayValues{
			ID:     id,
			TokS:   gs.tokS,
			TTFTMs: gs.ttftMs,
			ReqMin: gs.reqMin,
			ErrMin: gs.errMin,
		}
	}
	for id, rate := range gwLive {
		gv, ok := gwOut[id]
		if !ok {
			gv = events.GatewayValues{ID: id}
		}
		gv.TokS = rate
		gwOut[id] = gv
	}
	if len(gwOut) > 0 {
		p.Gateways = make([]events.GatewayValues, 0, len(gwOut))
		for _, gv := range gwOut {
			p.Gateways = append(p.Gateways, gv)
		}
		sort.Slice(p.Gateways, func(i, k int) bool { return p.Gateways[i].ID < p.Gateways[k].ID })
	}
	return p
}

// Points returns the ring tail covering windowS (§9.2, §10.5): the
// points newer than now-windowS in chronological order; windowS <= 0
// returns the whole ring.
func (j *Journal) Points(windowS int) []events.Point {
	return j.ring.tail(windowS, time.Now().Unix())
}
