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
