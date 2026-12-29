package auth

import (
	"sync"
	"time"
)

// throttleWindow is the fixed trailing window of the auth throttle:
// §10.1 counts failed authentication attempts per source IP within a
// trailing 60 s window (limits.auth_throttle.attempts_per_minute).
const throttleWindow = 60 * time.Second

// throttleIPsSoftCap bounds the per-IP map: when more sources than this
// are tracked, a sweep drops the sources whose whole window has
// expired. One-off sources cannot grow the map without bound.
const throttleIPsSoftCap = 4096

// Throttle counts failed authentication attempts per source IP over a
// sliding trailing 60 s window (§10.1). At or above the configured
// attempts-per-minute threshold, the source is blocked (429 upstream).
// Safe for concurrent use.
type Throttle struct {
	mu       sync.Mutex
	limit    int
	attempts map[string][]time.Time
}

// NewThrottle returns a throttle that blocks a source at or above
// attemptsPerMinute failed attempts within the trailing 60 s window.
// The batch-3A wiring passes
// limits.auth_throttle.attempts_per_minute (default 10).
func NewThrottle(attemptsPerMinute int) *Throttle {
	return &Throttle{
		limit:    attemptsPerMinute,
		attempts: make(map[string][]time.Time),
	}
}

// Fail records one failed authentication attempt from ip at now. A
// non-positive threshold disables the throttle: nothing is recorded.
func (t *Throttle) Fail(ip string, now time.Time) {
	if t.limit <= 0 {
		return
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	t.attempts[ip] = append(t.prune(t.attempts[ip], now), now)
	if len(t.attempts) > throttleIPsSoftCap {
		t.sweepLocked(now)
	}
}

// Blocked reports whether ip has reached the failure threshold within
// the trailing window: the count of attempts newer than now-60s, at or
// above the configured attempts per minute. An attempt exactly at the
// window edge (now-60s) is already outside the trailing window.
func (t *Throttle) Blocked(ip string, now time.Time) bool {
	if t.limit <= 0 {
		return false
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	kept := t.prune(t.attempts[ip], now)
	if len(kept) == 0 {
		delete(t.attempts, ip)
		return false
	}
	t.attempts[ip] = kept
	return len(kept) >= t.limit
}

// prune drops the attempts that fell out of the trailing window.
// Callers hold the lock.
func (t *Throttle) prune(times []time.Time, now time.Time) []time.Time {
	kept := times[:0]
	for _, ts := range times {
		if now.Sub(ts) < throttleWindow {
			kept = append(kept, ts)
		}
	}
	return kept
}

// sweepLocked drops every source whose whole window expired; called
// only when the per-IP map outgrew throttleIPsSoftCap. Callers hold
// the lock.
func (t *Throttle) sweepLocked(now time.Time) {
	for ip, times := range t.attempts {
		kept := t.prune(times, now)
		if len(kept) == 0 {
			delete(t.attempts, ip)
		} else {
			t.attempts[ip] = kept
		}
	}
}
