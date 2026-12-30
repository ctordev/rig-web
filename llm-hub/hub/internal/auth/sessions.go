// sessions.go — the web session store (§10.2): session id → expiry.
//
// Durability: production runs on the persistent backend — sessions
// live in a SQLite file (sessions.db, mode 0600) inside the data dir,
// so login cookies survive hub restarts. The in-memory backend (a
// plain map, lost on restart) remains as the hermetic fallback used by
// the unit tests and by runs without a data dir.
package auth

import (
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"
	"sync"
	"time"

	_ "modernc.org/sqlite"
)

// Sessions is the web session store (§10.2): session id → expiry.
//
// Two backends behind one API:
//   - persistent (OpenSessions): one row per session in a SQLite file
//     inside the data dir — sessions survive restarts;
//   - in-memory (NewSessions): a plain map — the whole store is lost
//     on restart; hermetic, for tests.
//
// The frozen §10.2 contract is unchanged for callers: Create mints a
// 256-bit id with the configured TTL, Valid accepts only unexpired
// rows, Drop removes a session (logout). The sessions_max bound is
// enforced by the persistent layer: Create evicts the oldest rows on
// overflow.
type Sessions struct {
	mu  sync.Mutex
	ttl time.Duration
	// now is the clock used for expiry checks; tests replace it with a
	// fixed time source.
	now func() time.Time
	// In-memory backend (used when db is nil).
	ids map[string]time.Time
	// Persistent backend (nil = in-memory).
	db  *sql.DB
	max int // sessions_max bound; <= 0 means unlimited
}

// NewSessions returns an in-memory session store with the given TTL.
// The batch-3A wiring passes the 12 h web session TTL (Max-Age=43200,
// §10.2). Production code should prefer OpenSessions: in-memory
// sessions die with the process, forcing a re-login after every
// restart.
func NewSessions(ttl time.Duration) *Sessions {
	return &Sessions{
		ttl: ttl,
		now: time.Now,
		ids: make(map[string]time.Time),
	}
}

// OpenSessions returns a session store persisted to the SQLite file at
// dbPath (created 0600 inside a 0700 dir; WAL + busy timeout, the same
// recipe as the usage journal): sessions survive hub restarts. max
// bounds the store (sessions_max, §5.2) — on Create overflow the
// oldest rows are evicted; max <= 0 means unlimited. The store owns
// the database: close it with Close on shutdown.
func OpenSessions(ttl time.Duration, dbPath string, max int) (*Sessions, error) {
	db, err := openSessionsDB(dbPath)
	if err != nil {
		return nil, err
	}
	return &Sessions{
		ttl: ttl,
		now: time.Now,
		db:  db,
		max: max,
	}, nil
}

// sessionsDDL creates the sessions table. Timestamps are unix
// nanoseconds (INTEGER) so expiry comparisons keep nanosecond
// precision; `created` records the insertion order for the eviction
// of the oldest rows (rowid order matches it).
const sessionsDDL = `
CREATE TABLE IF NOT EXISTS sessions (
	id TEXT PRIMARY KEY,
	expires INTEGER NOT NULL,
	created INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_sessions_expires ON sessions(expires);
`

// openSessionsDB opens (creating when absent) the SQLite database at
// dbPath with the §9.1 permission model extended to sessions.db: 0600
// inside a 0700 dir. The parent directory is created 0700 when absent.
// WAL journal mode plus a busy timeout travel in the DSN so every
// pooled connection carries them (PRAGMA statements applied through
// the pool would only reach one connection).
func openSessionsDB(dbPath string) (*sql.DB, error) {
	if dir := filepath.Dir(dbPath); dir != "" && dir != "." {
		if err := os.MkdirAll(dir, 0o700); err != nil {
			return nil, fmt.Errorf("auth: create sessions dir: %w", err)
		}
	}
	dsn := "file:" + dbPath + "?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)"
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		return nil, fmt.Errorf("auth: open sessions db: %w", err)
	}
	if err := db.Ping(); err != nil {
		db.Close()
		return nil, fmt.Errorf("auth: open sessions db: %w", err)
	}
	// SQLite creates the file with the process umask; the store holds
	// session ids and must stay 0600 like the usage journal. The WAL
	// sidecar files get the same mode when present (best effort: they
	// are recreated on every open/close cycle).
	if err := os.Chmod(dbPath, 0o600); err != nil {
		db.Close()
		return nil, fmt.Errorf("auth: chmod sessions db: %w", err)
	}
	for _, suffix := range []string{"-wal", "-shm"} {
		_ = os.Chmod(dbPath+suffix, 0o600)
	}
	if _, err := db.Exec(sessionsDDL); err != nil {
		db.Close()
		return nil, fmt.Errorf("auth: create sessions schema: %w", err)
	}
	return db, nil
}

// Create mints a new session: a random 256-bit id from crypto/rand
// (hex encoded) that is valid until now+ttl. Expired entries are swept
// as part of creating, and the persistent backend additionally evicts
// the oldest rows past the sessions_max bound — logins are rare, and
// the sweep keeps the store bounded without touching the per-request
// read path.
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
	if s.db != nil {
		s.persistCreate(id, expires, now)
		return id, expires
	}
	for existing, exp := range s.ids {
		if !now.Before(exp) {
			delete(s.ids, existing)
		}
	}
	s.ids[id] = expires
	return id, expires
}

// persistCreate inserts the row, sweeps the expired ones and enforces
// the sessions_max bound (oldest rows evicted first, the row just
// inserted always survives). DB errors are logged, never fatal: a
// failed insert means the session simply does not persist and Valid is
// fail-closed, which degrades to a re-login — the hub keeps serving.
func (s *Sessions) persistCreate(id string, expires time.Time, now time.Time) {
	if _, err := s.db.Exec(`DELETE FROM sessions WHERE expires <= ?`, now.UnixNano()); err != nil {
		slog.Error("auth: sessions sweep", "err", err)
	}
	if _, err := s.db.Exec(`INSERT INTO sessions (id, expires, created) VALUES (?, ?, ?)`,
		id, expires.UnixNano(), now.UnixNano()); err != nil {
		slog.Error("auth: sessions insert", "err", err)
		return
	}
	if s.max > 0 {
		// Keep the newest `max` rows (insertion order = rowid order);
		// a no-op while the store is within the bound.
		if _, err := s.db.Exec(`DELETE FROM sessions WHERE rowid NOT IN
			(SELECT rowid FROM sessions ORDER BY rowid DESC LIMIT ?)`, s.max); err != nil {
			slog.Error("auth: sessions eviction", "err", err)
		}
	}
}

// Valid reports whether id names a live (non-expired) session. An
// expired id is dropped on sight. The persistent backend fails closed
// on DB errors: an unverifiable session is never accepted.
func (s *Sessions) Valid(id string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.db != nil {
		return s.persistValid(id)
	}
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

// persistValid is the persistent counterpart of Valid: a lazy single-
// row read (no load-all), pruning the row when it has expired.
func (s *Sessions) persistValid(id string) bool {
	var expires int64
	err := s.db.QueryRow(`SELECT expires FROM sessions WHERE id = ?`, id).Scan(&expires)
	if err != nil {
		if !errors.Is(err, sql.ErrNoRows) {
			slog.Error("auth: sessions lookup", "err", err)
		}
		return false
	}
	if !s.now().Before(time.Unix(0, expires)) {
		if _, err := s.db.Exec(`DELETE FROM sessions WHERE id = ?`, id); err != nil {
			slog.Error("auth: sessions prune", "err", err)
		}
		return false
	}
	return true
}

// Drop removes a session (logout, §10.2). Dropping an unknown or
// already expired id is a no-op.
func (s *Sessions) Drop(id string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.db != nil {
		if _, err := s.db.Exec(`DELETE FROM sessions WHERE id = ?`, id); err != nil {
			slog.Error("auth: sessions drop", "err", err)
		}
		return
	}
	delete(s.ids, id)
}

// Close releases the persistent database (no-op for the in-memory
// store). The shutdown path calls it next to the usage journal close.
func (s *Sessions) Close() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.db == nil {
		return nil
	}
	err := s.db.Close()
	s.db = nil
	return err
}
