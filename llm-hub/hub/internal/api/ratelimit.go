// ratelimit.go — the per-IP rate limit of the public reads (audit
// cycle 3, N129): the publicReads table (scopes.go) opens the dashboard
// and the monitor reads anonymously, and several of them cost real work
// per request (GET /api/status reads the runtime memory stats, GET
// /api/monitor/version hashes the whole APK). The §10.1 auth throttle
// counts only FAILED authentication attempts, so successful anonymous
// floods stayed unlimited. This limiter mirrors the auth throttle's
// mechanics — a trailing 60 s window per source IP, the same soft-cap
// sweep — on the SUCCESS path: every public read is recorded, and a
// source at or above its budget answers 429 until the window slides.
//
// The count runs once per HTTP request: a long-lived SSE stream
// (/api/events, /api/monitor/events) is ONE request, so it counts once
// at connection establishment, never per event.

package api

import (
	"sync"
	"time"
)

// publicReadsPerMinute is the per-IP budget of the public reads: 60
// requests per trailing minute per source IP (audit cycle 3, N129).
// The value is a generous default — the public reads are dashboard
// polls and kiosk refreshes, far below one request per second — and
// settings-based tuning is a future item; until then the behavior
// changes only here (owner rule: constants that change behavior must
// be visible).
const publicReadsPerMinute = 60

// publicReadsWindow is the trailing window of the limiter: the same 60 s
// the auth throttle uses (§10.1), so the two budgets cannot drift.
const publicReadsWindow = 60 * time.Second

// publicReadsIPsSoftCap bounds the per-IP map: when more sources than
// this are tracked, a sweep drops the sources whose whole window has
// expired (the auth throttle's bound, mirrored).
const publicReadsIPsSoftCap = 4096

// publicReadsLimiter counts the public-read requests per source IP over
// a sliding trailing window. Safe for concurrent use.
type publicReadsLimiter struct {
	mu    sync.Mutex
	limit int
	hits  map[string][]time.Time
}

// newPublicReadsLimiter returns a limiter that denies a source at or
// above perMinute public reads within the trailing window. A
// non-positive budget disables the limiter.
func newPublicReadsLimiter(perMinute int) *publicReadsLimiter {
	return &publicReadsLimiter{
		limit: perMinute,
		hits:  make(map[string][]time.Time),
	}
}

// Allow records one public-read request from ip at now and reports
// whether it stays within the per-IP budget. The request that reaches
// the budget is denied and NOT recorded: the recorded window alone
// enforces the block, so a sustained flood cannot grow the per-IP
// history without bound — exactly like the auth throttle, whose blocked
// sources never feed new failures. A non-positive budget allows
// everything.
func (l *publicReadsLimiter) Allow(ip string, now time.Time) bool {
	if l.limit <= 0 {
		return true
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	kept := l.prune(l.hits[ip], now)
	if len(kept) >= l.limit {
		l.hits[ip] = kept
		return false
	}
	l.hits[ip] = append(kept, now)
	if len(l.hits) > publicReadsIPsSoftCap {
		l.sweepLocked(now)
	}
	return true
}

// prune drops the requests that fell out of the trailing window.
// Callers hold the lock.
func (l *publicReadsLimiter) prune(times []time.Time, now time.Time) []time.Time {
	kept := times[:0]
	for _, ts := range times {
		if now.Sub(ts) < publicReadsWindow {
			kept = append(kept, ts)
		}
	}
	return kept
}

// sweepLocked drops every source whose whole window expired; called
// only when the per-IP map outgrew publicReadsIPsSoftCap. Callers hold
// the lock.
func (l *publicReadsLimiter) sweepLocked(now time.Time) {
	for ip, times := range l.hits {
		kept := l.prune(times, now)
		if len(kept) == 0 {
			delete(l.hits, ip)
		} else {
			l.hits[ip] = kept
		}
	}
}
