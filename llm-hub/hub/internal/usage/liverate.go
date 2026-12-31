// liverate.go — the live token-rate registry (owner semantics
// 2026-12-31): per-model cumulative estimated completion tokens fed by
// the SSE chunk pipeline, read by the ring sampler as Δtokens/Δt. The
// model card and the chart show the CURRENT aggregate throughput — the
// sum of the speeds of all parallel connections through the model,
// measured live over the read window (~500 ms at the live publish
// cadence).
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

// liveEntry is one "gateway/model" key of the registry: the cumulative
// estimate plus the reader-side Δ/Δt state.
type liveEntry struct {
	// total is the cumulative estimated completion tokens; the request
	// path only ever calls Add on it (atomic, no lock).
	total atomic.Int64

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

// Counter returns the cumulative estimated-token counter of key
// ("gateway/model"), creating the entry on first use. The proxy calls
// it exactly ONCE per request at stream start; the returned counter is
// the per-chunk add target (one atomic add per chunk, no lock).
func (r *LiveRate) Counter(key string) *atomic.Int64 {
	r.mu.Lock()
	defer r.mu.Unlock()
	e, ok := r.entries[key]
	if !ok {
		e = &liveEntry{}
		r.entries[key] = e
	}
	return &e.total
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
// The caller is normally the single sampler goroutine (buildPoint),
// but the method is mutex-guarded: other readers (GatewaySpeeds) share
// the same windows — every read stays an honest Δtokens/Δt over the
// time since the last consumed read.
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
