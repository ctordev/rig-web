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
// (contentChars+argsChars)/4 estimate under-reports engines whose true
// tokens-per-char ratio differs from 4 chars/token (measured ≈1.8× for
// qwen on mixed text). Every completed request whose upstream reported
// usage feeds one sample — reported tokens / accumulated base estimate
// — into a per-key coefficient: the first accepted sample SEEDS the
// coefficient (convergence takes exactly one completed request per
// model), later samples blend with EMA α=0.3; samples outside
// [0.5, 4.0] are ignored. The proxy reads the coefficient ONCE per
// stream start and multiplies its per-chunk base estimate by it at ADD
// time, so the published rates are directly in true tokens and every
// consumer of the registry stays coefficient-blind.
//
// Single-consumer rule (SPEED-CAL): ONLY the ring sampler (the
// buildPoint path) calls Rates — the one method that advances the
// Δ/Δt windows. Every other reader (GatewaySpeeds behind /api/status
// and the monitor) calls PublishedRates, which repeats the last
// published value without touching the windows: the status tok_s equals
// the last published chart value by construction (the owner rule —
// card and chart from one source).
//
// The registry belongs to the Journal (opened by Open, reached by the
// proxy through the already-injected Deps.Journal): the composition
// root wires nothing extra.

package usage

import (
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

	// Read state below is touched ONLY by Rates under LiveRate.mu (the
	// sampler goroutine); the request path never reads it.
	lastCum int64     // cumulative value at the previous consumed read
	lastT   time.Time // time of the previous consumed read (zero: none yet)
	rate    float64   // last published rate (held across short reads)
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
// engine truth — the final SSE chunk or the buffered whole body), base
// the request's accumulated (contentChars+argsChars)/4 estimate — the
// same base the live hook adds, pre-calibration. sample =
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
// the aggregate throughput of the model.
//
// SINGLE CONSUMER (SPEED-CAL): this is the only method that advances
// the Δ/Δt windows, and its caller is the sampler goroutine
// (buildPoint). Every other reader takes PublishedRates — a second
// consuming reader would slice the sampler's windows into noisy short
// segments and the status value would diverge from the published chart
// value (the owner rule: card and chart from one source). The method
// stays mutex-guarded: the entries map is shared with the request path.
func (r *LiveRate) Rates(now time.Time) map[string]float64 {
	r.mu.Lock()
	defer r.mu.Unlock()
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
