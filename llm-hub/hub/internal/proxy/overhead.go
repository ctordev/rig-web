// overhead.go — the hub overhead percentiles of §6.5: the rolling
// window of (upstream first byte − client first byte) samples served by
// Overhead() for /api/status (api.ProxySource, Appendix A.12). The
// window holds the last overheadWindowSamples samples; the percentiles
// are nearest-rank over a sorted copy taken at read time (the read side
// is the management API, never the request path).

package proxy

import (
	"math"
	"sort"
	"sync"
)

// overheadTracker is the rolling-window percentile tracker. One small
// mutex guards the sample ring: samples are added once per completed
// upstream attempt and read by /api/status — never per chunk.
type overheadTracker struct {
	mu      sync.Mutex
	samples []float64 // ring of the last overheadWindowSamples values (ms)
	count   int       // samples written so far (saturates at the window size)
	next    int       // next ring write position
}

func newOverheadTracker(window int) *overheadTracker {
	if window <= 0 {
		window = overheadWindowSamples
	}
	return &overheadTracker{samples: make([]float64, window)}
}

// add records one overhead sample in milliseconds.
func (t *overheadTracker) add(ms float64) {
	if math.IsNaN(ms) || ms < 0 {
		return
	}
	t.mu.Lock()
	t.samples[t.next] = ms
	t.next = (t.next + 1) % len(t.samples)
	if t.count < len(t.samples) {
		t.count++
	}
	t.mu.Unlock()
}

// percentiles returns the p50/p99 of the window in milliseconds; an
// empty window reports zeros.
func (t *overheadTracker) percentiles() Overhead {
	t.mu.Lock()
	n := t.count
	cp := make([]float64, n)
	copy(cp, t.samples[:n])
	t.mu.Unlock()
	if n == 0 {
		return Overhead{}
	}
	sort.Float64s(cp)
	return Overhead{
		P50Ms: percentile(cp, 0.50),
		P99Ms: percentile(cp, 0.99),
	}
}

// percentile returns the nearest-rank percentile of a sorted slice.
func percentile(sorted []float64, p float64) float64 {
	if len(sorted) == 0 {
		return 0
	}
	rank := int(math.Ceil(p*float64(len(sorted)))) - 1
	if rank < 0 {
		rank = 0
	}
	if rank >= len(sorted) {
		rank = len(sorted) - 1
	}
	return sorted[rank]
}
