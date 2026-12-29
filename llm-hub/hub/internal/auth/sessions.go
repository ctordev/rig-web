package auth

import (
	"crypto/rand"
	"encoding/hex"
	"sync"
	"time"
)

// Sessions is the in-memory web session store (§10.2): session id →
// expiry. The whole store is lost on restart — there is no persistent
// login.
type Sessions struct {
	mu  sync.Mutex
	ttl time.Duration
	// now is the clock used for expiry checks; tests replace it with a
	// fixed time source.
	now func() time.Time
	ids map[string]time.Time
}

// NewSessions returns a session store with the given TTL. The batch-3A
// wiring passes the 12 h web session TTL (Max-Age=43200, §10.2).
func NewSessions(ttl time.Duration) *Sessions {
	return &Sessions{
		ttl: ttl,
		now: time.Now,
		ids: make(map[string]time.Time),
	}
}

// Create mints a new session: a random 256-bit id from crypto/rand
// (hex encoded) that is valid until now+ttl. Expired entries are swept
// as part of creating — logins are rare, and the sweep keeps the store
// bounded without touching the per-request read path.
func (s *Sessions) Create() (id string, expires time.Time) {
	var buf [32]byte
	if _, err := rand.Read(buf[:]); err != nil {
		// crypto/rand failure is catastrophic and unrecoverable;
		// failing fast is the only honest option.
		panic("auth: crypto/rand failed: " + err.Error())
	}
	id = hex.EncodeToString(buf[:])
	now := s.now()
	expires = now.Add(s.ttl)
	s.mu.Lock()
	defer s.mu.Unlock()
	for existing, exp := range s.ids {
		if !now.Before(exp) {
			delete(s.ids, existing)
		}
	}
	s.ids[id] = expires
	return id, expires
}

// Valid reports whether id names a live (non-expired) session. An
// expired id is dropped on sight.
func (s *Sessions) Valid(id string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	expires, ok := s.ids[id]
	if !ok {
		return false
	}
	if !s.now().Before(expires) {
		delete(s.ids, id)
		return false
	}
	return true
}

// Drop removes a session (logout, §10.2). Dropping an unknown or
// already expired id is a no-op.
func (s *Sessions) Drop(id string) {
	s.mu.Lock()
	delete(s.ids, id)
	s.mu.Unlock()
}
