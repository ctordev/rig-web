// sessions_persist_test.go — durability tests for the persistent
// session backend (§10.2): sessions must survive a hub restart, and
// expiry, drop and the sessions_max eviction must behave identically
// across the restart boundary.

package auth

import (
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"
)

// openSessionsFile opens a persistent store on a fresh file under a
// temp dir and registers its close with the test cleanup.
func openSessionsFile(t *testing.T, ttl time.Duration, max int) (*Sessions, string) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "sessions.db")
	s, err := OpenSessions(ttl, path, max)
	if err != nil {
		t.Fatalf("OpenSessions: %v", err)
	}
	t.Cleanup(func() { s.Close() })
	return s, path
}

// TestSessionsSurviveRestart is the core regression: a fresh Sessions
// instance on the same file (a "restart") sees the rows created before
// it, and a dropped session stays dropped.
func TestSessionsSurviveRestart(t *testing.T) {
	base := time.Date(2026, 12, 30, 12, 0, 0, 0, time.UTC)
	clock := &fixedClock{t: base}

	// Before the restart: two sessions, one of them dropped.
	s1, path := openSessionsFile(t, 12*time.Hour, 0)
	s1.now = clock.Now
	keep, _ := s1.Create()
	gone, _ := s1.Create()
	s1.Drop(gone)
	if !s1.Valid(keep) {
		t.Fatal("precondition: the kept session must be valid before the restart")
	}
	if err := s1.Close(); err != nil {
		t.Fatalf("close before restart: %v", err)
	}

	// After the restart: a new instance on the same file.
	s2, err := OpenSessions(12*time.Hour, path, 0)
	if err != nil {
		t.Fatalf("reopen after restart: %v", err)
	}
	defer s2.Close()
	s2.now = clock.Now
	if !s2.Valid(keep) {
		t.Error("a session created before the restart must still be valid")
	}
	if s2.Valid(gone) {
		t.Error("a dropped session must not come back after the restart")
	}
	if s2.Valid("0000000000000000000000000000000000000000000000000000000000000000") {
		t.Error("an unknown session id must not be valid")
	}
}

// TestSessionsExpiryPersists checks that the expiry instant survives
// the restart: at and past it the row is invalid even in a new
// instance, and the on-sight prune removes it for good.
func TestSessionsExpiryPersists(t *testing.T) {
	base := time.Date(2026, 12, 30, 12, 0, 0, 0, time.UTC)
	clock := &fixedClock{t: base}

	s1, path := openSessionsFile(t, time.Hour, 0)
	s1.now = clock.Now
	id, _ := s1.Create()
	if err := s1.Close(); err != nil {
		t.Fatalf("close: %v", err)
	}

	s2, err := OpenSessions(time.Hour, path, 0)
	if err != nil {
		t.Fatalf("reopen: %v", err)
	}
	defer s2.Close()
	s2.now = clock.Now
	if !s2.Valid(id) {
		t.Fatal("precondition: the session must be valid before expiry")
	}
	clock.Set(base.Add(time.Hour)) // at the expiry instant
	if s2.Valid(id) {
		t.Error("a persisted session at its expiry instant must not be valid")
	}

	// The prune must have removed the row for good.
	s3, err := OpenSessions(time.Hour, path, 0)
	if err != nil {
		t.Fatalf("reopen after expiry: %v", err)
	}
	defer s3.Close()
	s3.now = clock.Now
	if s3.Valid(id) {
		t.Error("an expired session must stay invalid after the restart")
	}
}

// TestSessionsEvictionPersists covers the sessions_max bound in the
// persisted layer: Create overflow evicts the oldest rows, the newest
// always survive, and the eviction persists across the restart.
func TestSessionsEvictionPersists(t *testing.T) {
	base := time.Date(2026, 12, 30, 12, 0, 0, 0, time.UTC)
	clock := &fixedClock{t: base}

	s1, path := openSessionsFile(t, 12*time.Hour, 2)
	s1.now = clock.Now
	first, _ := s1.Create()
	second, _ := s1.Create()
	third, _ := s1.Create() // overflow: evicts `first`
	if s1.Valid(first) {
		t.Error("the oldest session must be evicted on overflow")
	}
	if !s1.Valid(second) || !s1.Valid(third) {
		t.Error("the sessions within the bound must stay valid")
	}
	if err := s1.Close(); err != nil {
		t.Fatalf("close: %v", err)
	}

	s2, err := OpenSessions(12*time.Hour, path, 0)
	if err != nil {
		t.Fatalf("reopen: %v", err)
	}
	defer s2.Close()
	s2.now = clock.Now
	if s2.Valid(first) {
		t.Error("the eviction must persist across the restart")
	}
	if !s2.Valid(second) || !s2.Valid(third) {
		t.Error("the surviving sessions must persist across the restart")
	}
}

// TestSessionsNoExpiryPersists covers the owner directive 2026-12-31
// in the persistent backend: a ttl<=0 store writes the expires=0
// sentinel, the row survives restarts, the on-Create sweep never
// touches it (even in a restarted store with a positive TTL), and
// Drop is the only kill switch.
func TestSessionsNoExpiryPersists(t *testing.T) {
	base := time.Date(2026, 12, 30, 12, 0, 0, 0, time.UTC)
	clock := &fixedClock{t: base}

	s1, path := openSessionsFile(t, 0, 0)
	s1.now = clock.Now
	id, expires := s1.Create()
	if !expires.IsZero() {
		t.Fatalf("Create must return the zero-time no-expiry sentinel, got %v", expires)
	}
	// The sentinel must be stored as expires=0.
	var stored int64
	if err := s1.db.QueryRow(`SELECT expires FROM sessions WHERE id = ?`, id).Scan(&stored); err != nil {
		t.Fatalf("read the stored row: %v", err)
	}
	if stored != 0 {
		t.Errorf("stored expires = %d, want the 0 sentinel", stored)
	}
	if err := s1.Close(); err != nil {
		t.Fatalf("close: %v", err)
	}

	// Restart with a positive-TTL store: the sentinel row must stay
	// valid, the sweep must not touch it, and Drop must kill it.
	s2, err := OpenSessions(time.Hour, path, 0)
	if err != nil {
		t.Fatalf("reopen: %v", err)
	}
	defer s2.Close()
	s2.now = clock.Now
	clock.Set(base.AddDate(10, 0, 0)) // far past any real expiry
	if !s2.Valid(id) {
		t.Error("a persisted no-expiry session must survive the restart")
	}
	s2.Create() // triggers the sweep on the restarted store
	if !s2.Valid(id) {
		t.Error("the sweep must keep the persisted sentinel row")
	}
	s2.Drop(id)
	if s2.Valid(id) {
		t.Error("a dropped no-expiry session must not be valid")
	}
}

// TestSessionsEvictionNoExpiry covers the sessions_max bound with a
// ttl=0 store: the eviction is independent of the TTL — the oldest
// rows go, the newest survive.
func TestSessionsEvictionNoExpiry(t *testing.T) {
	s, _ := openSessionsFile(t, 0, 2)
	first, _ := s.Create()
	second, _ := s.Create()
	third, _ := s.Create() // overflow: evicts `first`
	if s.Valid(first) {
		t.Error("the oldest session must be evicted on overflow even with ttl=0")
	}
	if !s.Valid(second) || !s.Valid(third) {
		t.Error("the sessions within the bound must stay valid")
	}
}

// TestSessionsFilePermissions checks the §9.1 permission model
// extended to sessions.db: the file is 0600.
func TestSessionsFilePermissions(t *testing.T) {
	_, path := openSessionsFile(t, 12*time.Hour, 0)
	info, err := os.Stat(path)
	if err != nil {
		t.Fatalf("stat sessions.db: %v", err)
	}
	if perm := info.Mode().Perm(); perm != 0o600 {
		t.Errorf("sessions.db mode = %o, want 600", perm)
	}
}

// TestOpenSessionsCreatesParentDir checks that a missing parent
// directory is created 0700 (the data dir may not exist yet on a
// fresh install).
func TestOpenSessionsCreatesParentDir(t *testing.T) {
	path := filepath.Join(t.TempDir(), "sub", "sessions.db")
	s, err := OpenSessions(time.Hour, path, 0)
	if err != nil {
		t.Fatalf("OpenSessions: %v", err)
	}
	defer s.Close()
	id, _ := s.Create()
	if !s.Valid(id) {
		t.Error("the roundtrip must work in a created parent dir")
	}
}

// TestSessionsConcurrentPersistent is the persistent counterpart of
// TestSessionsConcurrent: concurrent Create/Valid/Drop on one store
// must not race or deadlock.
func TestSessionsConcurrentPersistent(t *testing.T) {
	s, _ := openSessionsFile(t, 12*time.Hour, 0)
	var wg sync.WaitGroup
	for g := 0; g < 4; g++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := 0; i < 50; i++ {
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

// TestSessionsRevokeAllExceptPersists covers the admin kill switch in
// the persistent backend (§10.2, the ttl=0 scenario): the revoked rows
// are deleted for good — a reopened store ("restart") does not see
// them — and the kept session survives the restart.
func TestSessionsRevokeAllExceptPersists(t *testing.T) {
	base := time.Date(2026, 12, 30, 12, 0, 0, 0, time.UTC)
	clock := &fixedClock{t: base}

	s1, path := openSessionsFile(t, 0, 0) // ttl=0: no forced expiry
	s1.now = clock.Now
	keep, _ := s1.Create()
	goneA, _ := s1.Create()
	goneB, _ := s1.Create()
	s1.RevokeAllExcept(keep)
	if !s1.Valid(keep) {
		t.Fatal("precondition: the kept session must be valid after the revocation")
	}
	if s1.Valid(goneA) || s1.Valid(goneB) {
		t.Fatal("the revoked sessions must not be valid after RevokeAllExcept")
	}
	if err := s1.Close(); err != nil {
		t.Fatalf("close: %v", err)
	}

	// After the restart: a new instance on the same file.
	s2, err := OpenSessions(0, path, 0)
	if err != nil {
		t.Fatalf("reopen: %v", err)
	}
	defer s2.Close()
	s2.now = clock.Now
	if !s2.Valid(keep) {
		t.Error("the kept session must survive the restart")
	}
	if s2.Valid(goneA) || s2.Valid(goneB) {
		t.Error("a revoked session must not come back after the restart")
	}
	// The rows are deleted for good: exactly one row is left.
	var n int
	if err := s2.db.QueryRow(`SELECT COUNT(*) FROM sessions`).Scan(&n); err != nil {
		t.Fatalf("count the sessions rows: %v", err)
	}
	if n != 1 {
		t.Errorf("sessions rows = %d, want 1 (the kept session only)", n)
	}
}

// TestSessionsRevokeAllExceptConcurrentPersistent is the persistent
// -race counterpart: concurrent Create/Valid/RevokeAllExcept on one
// store must not race or deadlock.
func TestSessionsRevokeAllExceptConcurrentPersistent(t *testing.T) {
	s, _ := openSessionsFile(t, 0, 0)
	var wg sync.WaitGroup
	for g := 0; g < 4; g++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := 0; i < 50; i++ {
				id, _ := s.Create()
				s.Valid(id)
				if i%10 == 0 {
					s.RevokeAllExcept(id)
				}
			}
		}()
	}
	wg.Wait()
}
