package config

import (
	"fmt"
	"log"
	"os"
	"strings"
	"sync"
	"time"
)

// Manager owns the configuration lifecycle (§5.5): it loads and
// validates the file at startup, hands out immutable snapshots and
// applies hot reloads. A broken config is never applied — the previous
// snapshot stays, the error is logged and returned.
//
// This package never reads environment variables; the secret env
// fallback belongs to internal/auth (§5.1, §17.5).
type Manager struct {
	mu      sync.RWMutex
	path    string
	cfg     *Config
	modTime time.Time
	subs    []func(*Config)
}

// NewManager loads and validates path. An error means the caller must
// not start the server (§17.2 batch 1A).
func NewManager(path string) (*Manager, error) {
	// Stat before Load: a write landing between the two calls is then
	// seen by the next CheckReload (one extra reload is harmless; a
	// missed change is not).
	info, err := os.Stat(path)
	if err != nil {
		return nil, fmt.Errorf("config: stat %s: %w", path, err)
	}
	cfg, err := Load(path)
	if err != nil {
		return nil, err
	}
	m := &Manager{path: path, cfg: cfg, modTime: info.ModTime()}
	warnPlainListen(cfg)
	return m, nil
}

// Snapshot returns the current configuration. The returned pointer is
// shared with all consumers and must NOT be mutated; a reload swaps in a
// new pointer, so readers of an old snapshot keep seeing a consistent
// old config.
func (m *Manager) Snapshot() *Config {
	m.mu.RLock()
	defer m.mu.RUnlock()
	return m.cfg
}

// Path returns the configuration file path.
func (m *Manager) Path() string { return m.path }

// Reload re-reads and validates; a broken config is never applied — the
// previous snapshot stays and the error is returned (§5.5). Subscribers
// registered via Subscribe are called with the new config after every
// successful reload, outside the manager lock (they may call Snapshot).
func (m *Manager) Reload() error {
	// Stat before Load — see NewManager for the race rationale.
	info, err := os.Stat(m.path)
	if err != nil {
		err = fmt.Errorf("config: stat %s: %w", m.path, err)
		log.Printf("config: reload failed: %v", err)
		return err
	}
	cfg, err := Load(m.path)
	if err != nil {
		log.Printf("config: reload failed: %v (keeping the previous config)", err)
		return err
	}
	m.mu.Lock()
	m.cfg = cfg
	m.modTime = info.ModTime()
	subs := make([]func(*Config), len(m.subs))
	copy(subs, m.subs)
	m.mu.Unlock()
	for _, fn := range subs {
		fn(cfg)
	}
	warnPlainListen(cfg)
	return nil
}

// CheckReload reloads when the file mtime changed; it reports whether a
// reload happened (a new config was applied). A failed reload keeps the
// previous snapshot and adopts the new mtime, so a broken file is not
// retried — and re-logged — on every tick; the next file change (or an
// explicit Reload) triggers another attempt.
func (m *Manager) CheckReload() bool {
	info, err := os.Stat(m.path)
	if err != nil {
		log.Printf("config: reload check failed: stat %s: %v", m.path, err)
		return false
	}
	m.mu.RLock()
	last := m.modTime
	m.mu.RUnlock()
	if info.ModTime().Equal(last) {
		return false
	}
	if err := m.Reload(); err != nil {
		m.mu.Lock()
		m.modTime = info.ModTime()
		m.mu.Unlock()
		return false
	}
	return true
}

// Subscribe registers fn, called with the new config after every
// successful reload. Callbacks run outside the manager lock.
func (m *Manager) Subscribe(fn func(*Config)) {
	m.mu.Lock()
	m.subs = append(m.subs, fn)
	m.mu.Unlock()
}

// ReadSecretFile reads a key/token file and trims ASCII whitespace
// (§5.1, §5.5). A mode other than 0600 is logged as a warning, not an
// error. The secret value itself is never logged.
func ReadSecretFile(path string) (string, error) {
	info, err := os.Stat(path)
	if err != nil {
		return "", fmt.Errorf("config: secret file %s: %w", path, err)
	}
	if mode := info.Mode().Perm(); mode != 0o600 {
		log.Printf("config: warning: secret file %s has mode %04o, expected 0600", path, mode)
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return "", fmt.Errorf("config: read secret file %s: %w", path, err)
	}
	return strings.Trim(string(data), " \t\n\v\f\r"), nil
}

// warnPlainListen logs the §5.4 warning for an explicit debug plain
// listener. Called at startup (NewManager) and after every reload.
func warnPlainListen(c *Config) {
	if c.TLS.PlainListen != nil {
		log.Printf("config: warning: tls.plain_listen %q is a debug setting: plain HTTP there serves only GET /healthz; never route authenticated traffic through it", *c.TLS.PlainListen)
	}
}
