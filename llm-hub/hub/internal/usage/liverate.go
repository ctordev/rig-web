// liverate.go — the live token-rate registry (owner semantics
// 2026-12-31, calibration SPEED-CAL): per-model cumulative estimated
// completion tokens fed by the SSE chunk pipeline, read by the ring
// sampler as Δtokens/Δt. The model card and the chart show the CURRENT
// aggregate throughput — the sum of the speeds of all parallel
// connections through the model, measured live over the read window
// (~500 ms at the live publish cadence).
//
// Hot-path rules (plan §Performance): the counter of a request is
// created/looked up ONCE at stream start (the mutex-guarded map lookup
// there is fine — the request path already takes the router mutex at
// start/end); the per-chunk cost is integer arithmetic plus ONE
// atomic.AddInt64 on the cumulative counter — no allocation, no mutex.
// Counters are NEVER deleted (bounded by the model inventory), so no
// removal races exist; after the last add the rate decays to zero on
// the next read. The buffered (non-SSE) path has no incremental
// emission and contributes nothing until completion.
//
// Calibration (SPEED-CAL, owner complaint 2026-12-31): the raw
// (contentChars+argsChars+reasoningChars)/4 estimate under-reports
// engines whose true tokens-per-char ratio differs from 4 chars/token
// (measured ≈1.8× for qwen on mixed text). Every completed request whose upstream reported
// usage feeds one sample — reported tokens / accumulated base estimate
// — into a per-key coefficient: the first accepted sample SEEDS the
// coefficient (convergence takes exactly one completed request per
// model), later samples blend with EMA α=0.3; samples outside
// [0.5, 4.0] are ignored. The proxy reads the coefficient ONCE per
// stream start and multiplies its per-chunk base estimate by it at ADD
// time, so the published rates are directly in true tokens and every
// consumer of the registry stays coefficient-blind.
//
// Smoothing (RATE-SMOOTH, owner directive 2026-12-31: the tok/s
// numbers «слишком быстро скачут» — they must not jump 0 → 200 between
// ticks): the published rate is a time-aware EWMA over the raw Δ/Δt
// windows — s += (1 − exp(−Δt/τ))·(raw − s) with τ = rateSmoothTau,
// Δt the time since the key's last smoothed update. The weight derives
// from Δt, so the smoothing is cadence-independent: the 500 ms live
// ticks and the 2 s ring ticks converge with the same τ. The state
// lives in liveEntry and is touched ONLY by the sampler path; the
// smoothed value becomes the published rate (e.rate), so /api/status,
// the monitor API, the kiosk cards and the chart all equal it by
// construction. The first measured window SEEDS the value directly (a
// restart mid-stream shows the measured rate instead of ramping up
// from an artificial zero); a raw 0 (no traffic) decays exponentially
// toward 0.
//
// Single-consumer rule (SPEED-CAL): ONLY the ring sampler (the
// buildPoint path) consumes the Δ/Δt windows — via RatesSmoothed, the
// sampler-only publish path that advances each window exactly once and
// folds the raw rate into the smoothing EWMA. Every other reader
// (GatewaySpeeds behind /api/status and the monitor) calls
// PublishedRates, which repeats the last published value without
// touching the windows: the status tok_s equals the last published
// chart value by construction (the owner rule — card and chart from
// one source).
//
// The registry belongs to the Journal (opened by Open, reached by the
// proxy through the already-injected Deps.Journal): the composition
// root wires nothing extra.

package usage

import (
	"math"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// minRateWindow is the smallest window Rates() consumes: a read
// arriving less than this after the previous read holds the previous
// rate instead of computing a microsecond window. The ring append tick
// (~2 s) and the live publish tick (500 ms) fire back-to-back every
// 2 s; without this guard the second buildPoint of such a pair would
// consume a Δt≈0 window and publish a garbage rate.
const minRateWindow = 50 * time.Millisecond

// rateSmoothTau is the time constant τ of the publish-side EWMA
// smoothing (RATE-SMOOTH, owner directive 2026-12-31). τ = 2 s makes a
// step change in the raw rate ramp over ~5 s (≈3τ, 95%) — calm enough
// for the owner's complaint scale (single-tick jumps of 0 → 200 tok/s)
// yet responsive enough that a sustained rate is readable within a few
// seconds; it lands on the same scale as the rig gray line's EWMA
// (α=0.3 at the 1 s poll cadence → τ ≈ 2.8 s). A named constant, not a
// knob: the owner asked for behaviour, not configuration.
const rateSmoothTau = 2 * time.Second

// Calibration constants (SPEED-CAL): the coefficient is stored as a
// fixed-point integer (coefficient × 1000) and blended with integer
// arithmetic, so the stored value is deterministic across platforms.
const (
	// coeffScale is the fixed-point scale of the stored coefficient.
	coeffScale int64 = 1000
	// coeffDefault is the coefficient before any calibration sample:
	// 1.0 — the raw chars/4 estimate (first-request behavior).
	coeffDefault int64 = coeffScale
	// coeffEMAWeightNew/coeffEMAWeightOld/coeffEMADiv are the EMA
	// weights of α=0.3 over a sum of 10: new = (7×old + 3×sample)/10.
	coeffEMAWeightNew = 3
	coeffEMAWeightOld = 7
	coeffEMADiv       = 10
	// coeffMin/coeffMax bound the accepted samples: a sample outside
	// [0.5, 4.0] is IGNORED (a broken or unusual answer must not
	// corrupt the coefficient); the bounds are inclusive.
	coeffMin = 0.5
	coeffMax = 4.0
)

// liveEntry is one "gateway/model" key of the registry: the cumulative
// estimate, the calibration coefficient plus the reader-side Δ/Δt
// state.
type liveEntry struct {
	// total is the cumulative estimated completion tokens; the request
	// path only ever calls Add on it (atomic, no lock).
	total atomic.Int64

	// coeffMilli is the calibration coefficient × coeffScale (fixed
	// point): the proxy reads it ONCE per stream start (StreamCounter)
	// and multiplies its per-chunk base estimate by it at ADD time.
	// Writes happen only in NoteCompletion under r.mu (completions are
	// rare); the per-chunk hot path never touches it.
	coeffMilli atomic.Int64
	// coeffSeen marks "at least one calibration sample accepted"
	// (guarded by r.mu): the first accepted sample seeds the
	// coefficient, later ones EMA-blend into it.
	coeffSeen bool

	// Read state below is touched ONLY by the sampler path under
	// r.mu (Rates / RatesSmoothed; the request path never reads it).
	lastCum int64     // cumulative value at the previous consumed read
	lastT   time.Time // time of the previous consumed read (zero: none yet)
	rate    float64   // last published rate (held across short reads)

	// Smoothing state (RATE-SMOOTH): the time-aware EWMA whose value
	// becomes the published rate. Touched ONLY by RatesSmoothed under
	// r.mu — the same single-consumer rule as the state above (only
	// the sampler goroutine consumes); PublishedRates repeats the
	// smoothed value through rate.
	smoothed       float64   // the EWMA value (the published rate)
	smoothedSeeded bool      // a consumed window has seeded the EWMA
	smoothedT      time.Time // time of the last smoothed update
}

// LiveRate is the per-model live token-rate registry. The zero value
// is not usable; construct with NewLiveRate (the journal does it in
// Open).
type LiveRate struct {
	mu      sync.Mutex
	entries map[string]*liveEntry
}

// NewLiveRate returns an empty registry.
func NewLiveRate() *LiveRate {
	return &LiveRate{entries: make(map[string]*liveEntry)}
}

// entryLocked returns the entry of key, creating it with the default
// coefficient when absent. The caller holds r.mu.
func (r *LiveRate) entryLocked(key string) *liveEntry {
	e, ok := r.entries[key]
	if !ok {
		e = &liveEntry{}
		e.coeffMilli.Store(coeffDefault)
		r.entries[key] = e
	}
	return e
}

// Counter returns the cumulative estimated-token counter of key
// ("gateway/model"), creating the entry on first use. The proxy calls
// it exactly ONCE per request at stream start; the returned counter is
// the per-chunk add target (one atomic add per chunk, no lock). The
// stream-start path prefers StreamCounter, which returns the counter
// together with the calibration coefficient.
func (r *LiveRate) Counter(key string) *atomic.Int64 {
	c, _ := r.StreamCounter(key)
	return c
}

// StreamCounter returns the per-chunk add counter of key AND its
// current calibration coefficient (× coeffScale, fixed point) in ONE
// map lookup: the stream-start read of the proxy hot path (one mutex
// touch per request; the coefficient stays fixed for the whole stream —
// the chunk loop never reads the registry). The coefficient is
// coeffDefault (1.0) until the first calibration sample lands.
func (r *LiveRate) StreamCounter(key string) (*atomic.Int64, int64) {
	r.mu.Lock()
	defer r.mu.Unlock()
	e := r.entryLocked(key)
	return &e.total, e.coeffMilli.Load()
}

// NoteCompletion feeds one completed request's calibration sample
// (SPEED-CAL): reported is the upstream usage.completion_tokens (the
// engine truth — reasoning included; the final SSE chunk or the buffered
// whole body), base the request's accumulated
// (contentChars+argsChars+reasoningChars)/4 estimate — the same base
// the live hook adds, pre-calibration. sample =
// reported/base outside [coeffMin, coeffMax] is IGNORED; the first
// accepted sample seeds the coefficient directly (convergence takes
// exactly one completed request per model) and later samples blend
// with EMA α=0.3 in integer fixed point. Completions are rare, so the
// mutex is fine; the per-chunk hot path never calls this.
func (r *LiveRate) NoteCompletion(key string, base, reported int64) {
	if base <= 0 || reported <= 0 {
		return
	}
	sample := float64(reported) / float64(base)
	if sample < coeffMin || sample > coeffMax {
		return // out of range: the sample is ignored, the coefficient stays
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	e := r.entryLocked(key)
	milli := int64(sample * float64(coeffScale))
	if e.coeffSeen {
		milli = (coeffEMAWeightOld*e.coeffMilli.Load() + coeffEMAWeightNew*milli) / coeffEMADiv
	}
	e.coeffSeen = true
	e.coeffMilli.Store(milli)
}

// Rates returns the current tokens-per-second rate of every key:
// Δtokens/Δt since the previous consumed read of this registry (the
// previous cumulative value and read time are kept per key). The first
// read of a key starts its window and publishes 0; a read arriving
// less than minRateWindow after the previous one holds the previous
// rate instead of consuming a too-short window. All parallel
// connections of a model add into ONE counter, so the rate reads as
// the aggregate throughput of the model. This is the PURE Δ/Δt window
// primitive — unsmoothed; the production publish path is RatesSmoothed.
//
// SINGLE CONSUMER (SPEED-CAL): this is one of the two methods that
// advance the Δ/Δt windows (RatesSmoothed advances them exactly once
// per tick through the shared ratesLocked), and its callers are the
// sampler goroutine (buildPoint) and the tests that pin the window
// math. Every other reader takes PublishedRates — a second consuming
// reader would slice the sampler's windows into noisy short segments
// and the status value would diverge from the published chart value
// (the owner rule: card and chart from one source). The method stays
// mutex-guarded: the entries map is shared with the request path.
func (r *LiveRate) Rates(now time.Time) map[string]float64 {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.ratesLocked(now)
}

// ratesLocked advances the Δ/Δt windows and returns the RAW rates: the
// shared primitive behind Rates (the pure window primitive) and
// RatesSmoothed (the sampler's smoothing wrapper) — the window math
// lives here exactly once. The caller holds r.mu.
func (r *LiveRate) ratesLocked(now time.Time) map[string]float64 {
	out := make(map[string]float64, len(r.entries))
	for key, e := range r.entries {
		cum := e.total.Load()
		if e.lastT.IsZero() {
			// First read of this key: start the window, publish 0.
			e.lastCum = cum
			e.lastT = now
			out[key] = 0
			continue
		}
		dt := now.Sub(e.lastT)
		if dt < minRateWindow {
			// Too soon for a new window: hold the last rate.
			out[key] = e.rate
			continue
		}
		rate := float64(cum-e.lastCum) / dt.Seconds()
		e.lastCum = cum
		e.lastT = now
		e.rate = rate
		out[key] = rate
	}
	return out
}

// RatesSmoothed is the SAMPLER-ONLY publish path (RATE-SMOOTH): it
// advances the Δ/Δt windows exactly like Rates (one consumption per
// tick, through the shared ratesLocked primitive) and then folds every
// CONSUMED window's raw rate into a time-aware EWMA — s += (1 −
// exp(−Δt/τ))·(raw − s) with τ = rateSmoothTau and Δt the time since
// this key's last smoothed update — and publishes the SMOOTHED value
// (e.rate). PublishedRates, /api/status, the monitor API, the kiosk
// cards and the chart therefore all equal the smoothed value by
// construction.
//
// Why the weight derives from Δt instead of being a fixed per-tick
// α: the sampler publishes on two cadences (500 ms live ticks, 2 s
// ring ticks, back-to-back pairs guarded by minRateWindow), and a
// fixed α would make the effective τ depend on which tick happens to
// consume the window. With α = 1 − exp(−Δt/τ) the remaining gap after
// T seconds is exp(−T/τ) at ANY subdivision — the 500 ms and the 2 s
// timelines converge identically (pinned by
// TestLiveRateSmoothedCadenceIndependent).
//
// Why a wrapper instead of folding the smoothing into Rates: Rates
// stays the pure Δ/Δt window primitive (its tests pin the window math
// without smoothing), and the smoothing state keeps the same
// single-consumer owner — only the sampler goroutine reaches this
// method (buildPoint via Journal.liveRates).
//
// Seeding: the FIRST consumed window of a key seeds the smoothed value
// with its raw measurement — a hub restart mid-stream jumps straight to
// the measured rate instead of ramping up from an artificial zero. The
// window-start zero of a never-consumed key is NOT a measurement: it
// leaves the EWMA unseeded (the raw window start publishes 0, as
// before). A short-read hold (< minRateWindow) repeats the last
// published value and does not move the EWMA (its raw value equals the
// smoothed value) nor smoothedT, so a hold never distorts the Δt of
// the next real update. A raw 0 (no traffic) decays exponentially
// toward 0.
func (r *LiveRate) RatesSmoothed(now time.Time) map[string]float64 {
	r.mu.Lock()
	defer r.mu.Unlock()
	// Snapshot the window-start times BEFORE the consuming read: the
	// smoothing layer must tell a consumed window (a real Δ/Δt
	// measurement) from a window start and a short-read hold, and
	// ratesLocked overwrites lastT for exactly those keys.
	pre := make(map[string]time.Time, len(r.entries))
	for key, e := range r.entries {
		pre[key] = e.lastT
	}
	raw := r.ratesLocked(now)
	out := make(map[string]float64, len(raw))
	for key, rate := range raw {
		e := r.entries[key]
		switch {
		case pre[key].IsZero():
			// Window start: publishes 0, not a measurement — the EWMA
			// stays unseeded.
			out[key] = rate
		case now.Sub(pre[key]) < minRateWindow:
			// Short-read hold: the raw value repeats the last published
			// value; the EWMA does not move.
			out[key] = rate
		default:
			// Consumed window: a real Δ/Δt measurement.
			if !e.smoothedSeeded {
				e.smoothed = rate
				e.smoothedSeeded = true
			} else if dt := now.Sub(e.smoothedT); dt > 0 {
				e.smoothed += (1 - math.Exp(-dt.Seconds()/rateSmoothTau.Seconds())) * (rate - e.smoothed)
			}
			e.smoothedT = now
			e.rate = e.smoothed
			out[key] = e.rate
		}
	}
	return out
}

// PublishedRates returns the LAST PUBLISHED rate of every key WITHOUT
// advancing the Δ/Δt windows (single-consumer rule, SPEED-CAL): the
// status/monitor readers (GatewaySpeeds) use it, so a status poll
// between sampler ticks repeats the chart's value instead of slicing
// its windows into noisy short segments — the status tok_s equals the
// last published chart value by construction. A key whose window the
// sampler never consumed publishes 0 (the first chart point of a new
// key reads 0 by the same rule).
func (r *LiveRate) PublishedRates() map[string]float64 {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make(map[string]float64, len(r.entries))
	for key, e := range r.entries {
		out[key] = e.rate
	}
	return out
}

// gatewayRateSums sums the per-model live rates per gateway (the
// owner semantics: «общую скорость на модель шлюза» — the gateway
// speed is the sum of its models' live rates). Keys keep the
// "gateway/model" shape (the gateway ends at the first "/", matching
// splitVariantStr); a key without that shape cannot be grouped and is
// skipped.
func gatewayRateSums(live map[string]float64) map[string]float64 {
	out := make(map[string]float64, len(live))
	for key, rate := range live {
		gw, _, ok := strings.Cut(key, "/")
		if !ok || gw == "" {
			continue
		}
		out[gw] += rate
	}
	return out
}
