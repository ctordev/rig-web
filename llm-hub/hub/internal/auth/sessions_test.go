package auth

import (
	"encoding/hex"
	"sync"
	"testing"
	"time"
)

// fixedClock is an injectable time source for the session store tests.
type fixedClock struct {
	mu sync.Mutex
	t  time.Time
}

func (c *fixedClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.t
}

func (c *fixedClock) Set(t time.Time) {
	c.mu.Lock()
	c.t = t
	c.mu.Unlock()
}

func (c *fixedClock) Advance(d time.Duration) {
	c.mu.Lock()
	c.t = c.t.Add(d)
	c.mu.Unlock()
}

func TestSessionCreateAndValid(t *testing.T) {
	base := time.Date(2026, 12, 28, 12, 0, 0, 0, time.UTC)
	clock := &fixedClock{t: base}
	s := NewSessions(12 * time.Hour)
	s.now = clock.Now

	id, expires := s.Create()
	if len(id) != 64 {
		t.Errorf("the session id must be a 256-bit value in hex (64 characters), got length %d", len(id))
	}
	if _, err := hex.DecodeString(id); err != nil {
		t.Error("the session id must be hex encoded")
	}
	if want := base.Add(12 * time.Hour); !expires.Equal(want) {
		t.Error("expires must be the creation time plus the TTL")
	}
	if !s.Valid(id) {
		t.Error("a freshly created session must be valid")
	}
	if s.Valid("0000000000000000000000000000000000000000000000000000000000000000") {
		t.Error("an unknown session id must not be valid")
	}
}

func TestSessionIDsAreUnique(t *testing.T) {
	s := NewSessions(12 * time.Hour)
	seen := make(map[string]struct{}, 1000)
	for i := 0; i < 1000; i++ {
		id, _ := s.Create()
		if _, dup := seen[id]; dup {
			t.Fatalf("duplicate session id after %d creations", i+1)
		}
		seen[id] = struct{}{}
	}
}

func TestSessionExpiry(t *testing.T) {
	base := time.Date(2026, 12, 28, 12, 0, 0, 0, time.UTC)
	clock := &fixedClock{t: base}
	s := NewSessions(time.Hour)
	s.now = clock.Now

	id, _ := s.Create()
	clock.Set(base.Add(time.Hour - time.Nanosecond))
	if !s.Valid(id) {
		t.Error("a session must be valid up to (not including) its expiry")
	}
	clock.Set(base.Add(time.Hour))
	if s.Valid(id) {
		t.Error("a session at its expiry instant must not be valid")
	}
	// The store keeps working after expiries.
	id2, expires2 := s.Create()
	if !s.Valid(id2) || !expires2.Equal(base.Add(time.Hour+time.Hour)) {
		t.Error("creating after an expiry must work and expire correctly")
	}
}

func TestSessionDrop(t *testing.T) {
	base := time.Date(2026, 12, 28, 12, 0, 0, 0, time.UTC)
	s := NewSessions(12 * time.Hour)
	s.now = func() time.Time { return base }

	id, _ := s.Create()
	if !s.Valid(id) {
		t.Fatal("precondition: the session must be valid")
	}
	s.Drop(id)
	if s.Valid(id) {
		t.Error("a dropped session must not be valid")
	}
	s.Drop(id) // no-op, must not panic
	s.Drop("never-existed")
}

func TestSessionSweepsExpiredOnCreate(t *testing.T) {
	base := time.Date(2026, 12, 28, 12, 0, 0, 0, time.UTC)
	clock := &fixedClock{t: base}
	s := NewSessions(time.Hour)
	s.now = clock.Now

	for i := 0; i < 3; i++ {
		s.Create()
	}
	clock.Set(base.Add(2 * time.Hour)) // all three expired
	s.Create()                         // triggers the sweep

	s.mu.Lock()
	n := len(s.ids)
	s.mu.Unlock()
	if n != 1 {
		t.Errorf("Create must sweep expired sessions; the store holds %d entries", n)
	}
}

// TestSessionNoExpirySentinel covers the owner directive 2026-12-31:
// a non-positive TTL means NO forced expiry — Create stores the
// zero-time sentinel, Valid keeps the session alive past any point in
// time, and Drop (revocation) is the only kill switch.
func TestSessionNoExpirySentinel(t *testing.T) {
	base := time.Date(2026, 12, 28, 12, 0, 0, 0, time.UTC)
	clock := &fixedClock{t: base}
	for _, ttl := range []time.Duration{0, -time.Hour} {
		s := NewSessions(ttl)
		s.now = clock.Now

		id, expires := s.Create()
		if !expires.IsZero() {
			t.Errorf("ttl %v: Create must return the zero-time no-expiry sentinel, got %v", ttl, expires)
		}
		if !s.Valid(id) {
			t.Errorf("ttl %v: a freshly created no-expiry session must be valid", ttl)
		}
		// Alive far past any real expiry: ten years forward.
		clock.Set(base.AddDate(10, 0, 0))
		if !s.Valid(id) {
			t.Errorf("ttl %v: a no-expiry session must stay valid past any time", ttl)
		}
		// Revocation is the only kill switch.
		s.Drop(id)
		if s.Valid(id) {
			t.Errorf("ttl %v: a dropped no-expiry session must not be valid", ttl)
		}
	}
}

// TestSessionSweepSkipsNoExpirySentinel checks the on-Create sweep
// with sentinel rows present: expired rows are removed, the no-expiry
// sentinel row survives (a store cannot mix TTLs through Create, so
// the sentinel row is injected directly into the map).
func TestSessionSweepSkipsNoExpirySentinel(t *testing.T) {
	base := time.Date(2026, 12, 28, 12, 0, 0, 0, time.UTC)
	clock := &fixedClock{t: base}
	s := NewSessions(time.Hour)
	s.now = clock.Now

	expiring, _ := s.Create()
	s.mu.Lock()
	s.ids["sentinel-row"] = time.Time{} // the no-expiry sentinel as Create stores it
	s.mu.Unlock()

	clock.Set(base.Add(2 * time.Hour)) // the expiring row is long gone
	s.Create()                         // triggers the sweep

	s.mu.Lock()
	n := len(s.ids)
	_, hasSentinel := s.ids["sentinel-row"]
	_, hasExpired := s.ids[expiring]
	s.mu.Unlock()
	if n != 2 {
		t.Errorf("the store must hold the sentinel row and the new session only; got %d entries", n)
	}
	if hasExpired {
		t.Error("the sweep must remove the expired row")
	}
	if !hasSentinel {
		t.Error("the sweep must keep the no-expiry sentinel row")
	}
	if !s.Valid("sentinel-row") {
		t.Error("the sentinel row must stay valid")
	}
}

func TestSessionsConcurrent(t *testing.T) {
	s := NewSessions(12 * time.Hour)
	var wg sync.WaitGroup
	for g := 0; g < 8; g++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := 0; i < 100; i++ {
				id, _ := s.Create()
				s.Valid(id)
				if i%10 == 0 {
					s.Drop(id)
				}
			}
		}()
	}
	wg.Wait()
}

// TestSessionRevokeAllExcept covers the admin kill switch (§10.2):
// RevokeAllExcept keeps ONLY the given id — every other session dies,
// the kept one survives. An empty keep id matches no session, so
// everything is revoked; an unknown keep id leaves the store empty.
func TestSessionRevokeAllExcept(t *testing.T) {
	s := NewSessions(0) // ttl=0: revocation is the only kill switch
	keep, _ := s.Create()
	otherA, _ := s.Create()
	otherB, _ := s.Create()

	s.RevokeAllExcept(keep)

	if !s.Valid(keep) {
		t.Error("the kept session must survive RevokeAllExcept")
	}
	if s.Valid(otherA) || s.Valid(otherB) {
		t.Error("every session except the kept one must be revoked")
	}

	// An empty keep id matches no session: everything goes.
	fresh, _ := s.Create()
	s.RevokeAllExcept("")
	if s.Valid(fresh) || s.Valid(keep) {
		t.Error(`RevokeAllExcept("") must revoke every session`)
	}

	// An unknown keep id leaves the store empty as well.
	fresh2, _ := s.Create()
	s.RevokeAllExcept("never-existed")
	if s.Valid(fresh2) {
		t.Error("RevokeAllExcept with an unknown id must revoke every session")
	}
}

// TestSessionsRevokeAllExceptConcurrent is the -race counterpart of
// the revoke semantics: concurrent Create/Valid/RevokeAllExcept must
// neither race nor deadlock (the same locking discipline as the rest
// of the store).
func TestSessionsRevokeAllExceptConcurrent(t *testing.T) {
	s := NewSessions(0)
	var wg sync.WaitGroup
	for g := 0; g < 8; g++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := 0; i < 100; i++ {
				id, _ := s.Create()
				s.Valid(id)
				if i%10 == 0 {
					s.RevokeAllExcept(id)
				}
				if i%25 == 0 {
					s.RevokeAllExcept("")
				}
			}
		}()
	}
	wg.Wait()
}
