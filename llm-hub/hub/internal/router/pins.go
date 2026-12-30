// pins.go — the in-memory pin table of §7.2: LRU bounded by
// sessions_max plus the idle/total TTLs from the alias session block;
// ephemeral sessions are statistics-only rows (no pin) that expire 600 s
// after their last request. Only hashes are kept — never message
// content (§7.1).

package router

import (
	"time"

	"llm-hub/internal/config"
)

const (
	// ephemeralTTL: an ephemeral session expires 600 s after its last
	// request (§7.1 item 4, §7.2).
	ephemeralTTL = 600 * time.Second
	// defaultTTLIdle / defaultTTLMax are the §5.2 alias session
	// defaults, used when the alias sets nothing positive.
	defaultTTLIdle = 1800 * time.Second
	defaultTTLMax  = 86400 * time.Second
	// keyMaskLen is the masked hash prefix length of SessionInfo.Key
	// (Appendix B B.7 shows 8 hex chars).
	keyMaskLen = 8
)

// sessRow is one session row: a pin (ephemeral=false) or an ephemeral
// statistics-only row (§7.1 item 4, §7.2).
type sessRow struct {
	key       string
	ephemeral bool
	alias     string
	gateway   string
	model     string
	firstTS   time.Time
	lastTS    time.Time
	requests  int64
	tokens    int64
	class     string
}

// variant returns the "gateway/model" the row is bound to.
func (row *sessRow) variant() string { return row.gateway + "/" + row.model }

// pinTarget returns the pinned variant of the key when the pin is alive
// (exists, not ephemeral, not TTL-expired); an expired pin is deleted
// here (§7.2: the next request is balanced anew). Affinity-off and
// ephemeral keys never pin.
func (r *Router) pinTarget(key SessionKeyResult, alias *config.Alias, now time.Time) string {
	if key.Key == "" || key.Off || key.Ephemeral {
		return ""
	}
	row := r.rows[key.Key]
	if row == nil || row.ephemeral {
		return ""
	}
	if r.pinExpired(row, alias, now) {
		delete(r.rows, row.key)
		delete(r.classStash, row.key)
		return ""
	}
	return row.variant()
}

// pinExpired applies the §7.2 TTLs: idle age past ttl_idle_s or total
// age past ttl_max_s kills the pin. The TTLs come from the alias
// session block (non-positive values fall back to the §5.2 defaults).
func (r *Router) pinExpired(row *sessRow, alias *config.Alias, now time.Time) bool {
	idle, total := sessionTTLs(alias)
	if now.Sub(row.firstTS) > total {
		return true
	}
	return now.Sub(row.lastTS) > idle
}

// sessionTTLs returns the idle/total TTL durations of an alias.
func sessionTTLs(alias *config.Alias) (idle, total time.Duration) {
	idle, total = defaultTTLIdle, defaultTTLMax
	if alias == nil {
		return idle, total
	}
	if alias.Session.TTLIdleS > 0 {
		idle = time.Duration(alias.Session.TTLIdleS * float64(time.Second))
	}
	if alias.Session.TTLMaxS > 0 {
		total = time.Duration(alias.Session.TTLMaxS * float64(time.Second))
	}
	return idle, total
}

// noteSelection records a selection in the session table: it creates or
// refreshes the pin (or the ephemeral row) and moves the pin on
// failover (§7.3 steps 4–5). An empty or Off key records nothing;
// ephemeral keys never create pins.
func (r *Router) noteSelection(key SessionKeyResult, aliasID string, d Decision, class string, now time.Time) {
	if key.Key == "" || key.Off {
		return
	}
	row := r.rows[key.Key]
	if row == nil {
		row = &sessRow{key: key.Key, ephemeral: key.Ephemeral, alias: aliasID, firstTS: now}
		r.rows[key.Key] = row
	}
	row.alias = aliasID
	row.gateway = d.Gateway
	row.model = d.Model
	row.lastTS = now
	if class != "" {
		row.class = class
	}
	if !row.ephemeral {
		r.enforceLRU(row)
	}
}

// enforceLRU bounds the pin count by sessions_max (§7.2): pins are
// evicted least-recently-used (lastTS; ties evict the smaller key for
// determinism) until at most sessions_max pins remain. Ephemeral rows
// are not pins and are not counted.
func (r *Router) enforceLRU(newRow *sessRow) {
	max := r.sessionsMax()
	count := 0
	for _, row := range r.rows {
		if !row.ephemeral {
			count++
		}
	}
	for count > max {
		var oldest *sessRow
		for _, row := range r.rows {
			if row.ephemeral || row == newRow {
				continue
			}
			if oldest == nil || row.lastTS.Before(oldest.lastTS) ||
				(row.lastTS.Equal(oldest.lastTS) && row.key < oldest.key) {
				oldest = row
			}
		}
		if oldest == nil {
			return
		}
		delete(r.rows, oldest.key)
		delete(r.classStash, oldest.key)
		count--
	}
}

// sessionsMax returns the pin-table bound (§5.2 sessions_max; a
// non-positive configured value falls back to the 10000 default).
func (r *Router) sessionsMax() int {
	if m := r.cfg.Snapshot().SessionsMax; m > 0 {
		return m
	}
	return defaultSessionsMax
}

// pruneSessions drops the expired rows (pins past their TTLs, ephemeral
// rows past 600 s) and their class-stash entries. Callers hold the
// lock.
func (r *Router) pruneSessions(now time.Time) {
	for key, row := range r.rows {
		expired := false
		if row.ephemeral {
			expired = now.Sub(row.lastTS) > ephemeralTTL
		} else if alias := findAlias(r.cfg.Snapshot(), row.alias); alias != nil {
			expired = r.pinExpired(row, alias, now)
		} else {
			// The alias is gone: fall back to the default TTLs.
			expired = r.pinExpired(row, nil, now)
		}
		if expired {
			delete(r.rows, key)
			delete(r.classStash, key)
		}
	}
}

// MaskKey returns the masked hash prefix of a session key (§7.2: only
// masked prefixes leave the router). Keys are 64-char hex digests, so
// the prefix is always well-defined. Exported for the proxy, which
// journals the session mask with the same rule — one implementation
// keeps the journal↔sessions join intact when §7.2 changes it.
func MaskKey(key string) string {
	if len(key) <= keyMaskLen {
		return key
	}
	return key[:keyMaskLen]
}
