package usage

import (
	"database/sql"
	"fmt"
	"os"
	"path/filepath"

	_ "modernc.org/sqlite"
)

// schemaVersion is the on-disk schema version written by this build.
// Open refuses a database stamped with a different version (forward
// migrations are an orchestrator decision, never a silent edit).
const schemaVersion = 1

// meta key names of the `meta` table (§9.1): service counters.
const (
	metaSchemaVersion = "schema_version"
	metaDropped       = "dropped_records" // records dropped on a full channel (§6.5)
	metaProbeDay      = "probe_day"       // local date (YYYY-MM-DD) of metaProbeSpent
	metaProbeSpent    = "probe_spent"     // probe tokens spent on metaProbeDay (§8.2)
)

// schemaDDL creates the tables of plan §9.1 with fixed column sets.
//
// Notes on the column sets:
//   - `requests` carries exactly the §9.1 columns plus an opaque row id.
//   - `agg_hour`/`agg_day` store the §9.1 measures per (gateway, model,
//     hour/day); the token measure is kept as its three components
//     (prompt/completion/cached) because prices differ per component —
//     a single summed column could not reproduce the per-type cost.
//     `tokens` on the wire is prompt+completion (cached is a subset of
//     prompt). Aggregates cover source=real records only; the probe
//     delta of include_probes queries comes from `requests` directly.
//   - `prices` is keyed by "gateway/model" (§5.2 prices block).
const schemaDDL = `
CREATE TABLE IF NOT EXISTS requests (
	id INTEGER PRIMARY KEY,
	ts INTEGER NOT NULL,
	gateway TEXT NOT NULL,
	model TEXT NOT NULL,
	alias TEXT NOT NULL DEFAULT '',
	source TEXT NOT NULL,
	status INTEGER NOT NULL,
	error TEXT NOT NULL DEFAULT '',
	prompt_tokens INTEGER NOT NULL DEFAULT 0,
	completion_tokens INTEGER NOT NULL DEFAULT 0,
	cached_tokens INTEGER NOT NULL DEFAULT 0,
	tokens_estimated INTEGER NOT NULL DEFAULT 0,
	ttft_ms REAL NOT NULL DEFAULT 0,
	total_ms REAL NOT NULL DEFAULT 0,
	tok_s REAL NOT NULL DEFAULT 0,
	failover_from TEXT NOT NULL DEFAULT '',
	session TEXT NOT NULL DEFAULT '',
	reason TEXT NOT NULL DEFAULT '',
	agent_class TEXT NOT NULL DEFAULT '',
	paid INTEGER NOT NULL DEFAULT 0,
	external INTEGER NOT NULL DEFAULT 0,
	tool_calls TEXT,
	tool_blocked TEXT
);
CREATE INDEX IF NOT EXISTS idx_requests_ts ON requests(ts);
CREATE INDEX IF NOT EXISTS idx_requests_gw_ts ON requests(gateway, ts);
CREATE INDEX IF NOT EXISTS idx_requests_src_ts ON requests(source, ts);
CREATE INDEX IF NOT EXISTS idx_requests_session ON requests(session);

CREATE TABLE IF NOT EXISTS agg_hour (
	hour INTEGER NOT NULL,
	gateway TEXT NOT NULL,
	model TEXT NOT NULL,
	requests INTEGER NOT NULL DEFAULT 0,
	errors INTEGER NOT NULL DEFAULT 0,
	prompt_tokens INTEGER NOT NULL DEFAULT 0,
	completion_tokens INTEGER NOT NULL DEFAULT 0,
	cached_tokens INTEGER NOT NULL DEFAULT 0,
	ttft_sum REAL NOT NULL DEFAULT 0,
	ttft_count INTEGER NOT NULL DEFAULT 0,
	toks_sum REAL NOT NULL DEFAULT 0,
	toks_count INTEGER NOT NULL DEFAULT 0,
	UNIQUE(hour, gateway, model)
);
CREATE INDEX IF NOT EXISTS idx_agg_hour_gw ON agg_hour(gateway, hour);
CREATE INDEX IF NOT EXISTS idx_agg_hour_key ON agg_hour(gateway, model, hour);

CREATE TABLE IF NOT EXISTS agg_day (
	day INTEGER NOT NULL,
	gateway TEXT NOT NULL,
	model TEXT NOT NULL,
	requests INTEGER NOT NULL DEFAULT 0,
	errors INTEGER NOT NULL DEFAULT 0,
	prompt_tokens INTEGER NOT NULL DEFAULT 0,
	completion_tokens INTEGER NOT NULL DEFAULT 0,
	cached_tokens INTEGER NOT NULL DEFAULT 0,
	ttft_sum REAL NOT NULL DEFAULT 0,
	ttft_count INTEGER NOT NULL DEFAULT 0,
	toks_sum REAL NOT NULL DEFAULT 0,
	toks_count INTEGER NOT NULL DEFAULT 0,
	UNIQUE(day, gateway, model)
);
CREATE INDEX IF NOT EXISTS idx_agg_day_gw ON agg_day(gateway, day);
CREATE INDEX IF NOT EXISTS idx_agg_day_key ON agg_day(gateway, model, day);

CREATE TABLE IF NOT EXISTS prices (
	model_key TEXT PRIMARY KEY,
	in_per_m REAL NOT NULL DEFAULT 0,
	out_per_m REAL NOT NULL DEFAULT 0,
	cache_per_m REAL NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS audit_log (
	id INTEGER PRIMARY KEY,
	ts INTEGER NOT NULL,
	actor TEXT NOT NULL,
	ip TEXT NOT NULL,
	method TEXT NOT NULL,
	path TEXT NOT NULL,
	diff TEXT NOT NULL DEFAULT '{}'
);
CREATE INDEX IF NOT EXISTS idx_audit_ts ON audit_log(ts);

CREATE TABLE IF NOT EXISTS meta (
	key TEXT PRIMARY KEY,
	value TEXT NOT NULL
);
`

// openDB opens (creating when absent) the SQLite database at dbPath with
// the §9.1 permission model: 0600 inside a 0700 DATA_DIR. The parent
// directory is created 0700 when absent. WAL journal mode plus a busy
// timeout keep the async worker and the synchronous audit writer from
// blocking each other under contention — both pragmas travel in the DSN
// so every pooled connection carries them (PRAGMA statements applied
// through the pool would only reach one connection).
func openDB(dbPath string) (*sql.DB, error) {
	if dir := filepath.Dir(dbPath); dir != "" && dir != "." {
		if err := os.MkdirAll(dir, 0o700); err != nil {
			return nil, fmt.Errorf("usage: create data dir: %w", err)
		}
	}
	dsn := "file:" + dbPath + "?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)"
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		return nil, fmt.Errorf("usage: open database: %w", err)
	}
	if err := db.Ping(); err != nil {
		db.Close()
		return nil, fmt.Errorf("usage: open database: %w", err)
	}
	// SQLite creates the file with the process umask; §9.1 demands 0600.
	// The WAL sidecar files get the same mode when present (best effort:
	// they are recreated on every open/close cycle).
	if err := chmod0600(dbPath); err != nil {
		db.Close()
		return nil, err
	}
	for _, suffix := range []string{"-wal", "-shm"} {
		_ = chmod0600(dbPath + suffix)
	}
	if err := initSchema(db); err != nil {
		db.Close()
		return nil, err
	}
	return db, nil
}

func chmod0600(path string) error {
	if err := os.Chmod(path, 0o600); err != nil {
		return fmt.Errorf("usage: chmod %s: %w", path, err)
	}
	return nil
}

// initSchema creates the tables, stamps the schema version and seeds the
// service counters of `meta`.
func initSchema(db *sql.DB) error {
	if _, err := db.Exec(schemaDDL); err != nil {
		return fmt.Errorf("usage: create schema: %w", err)
	}
	var version string
	err := db.QueryRow(`SELECT value FROM meta WHERE key = ?`, metaSchemaVersion).Scan(&version)
	switch {
	case err == sql.ErrNoRows:
		// Fresh database: stamp the version and seed the counters.
		seeds := [][2]string{
			{metaSchemaVersion, fmt.Sprintf("%d", schemaVersion)},
			{metaDropped, "0"},
			{metaProbeDay, ""},
			{metaProbeSpent, "0"},
		}
		for _, s := range seeds {
			if _, err := db.Exec(`INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)`, s[0], s[1]); err != nil {
				return fmt.Errorf("usage: seed meta %s: %w", s[0], err)
			}
		}
		return nil
	case err != nil:
		return fmt.Errorf("usage: read schema version: %w", err)
	default:
		if version != fmt.Sprintf("%d", schemaVersion) {
			return fmt.Errorf("usage: database schema version %s is not supported by this build (want %d)", version, schemaVersion)
		}
		return nil
	}
}

// metaGet reads one `meta` value; ("", nil) when the key is absent.
func (j *Journal) metaGet(key string) (string, error) {
	var value string
	err := j.db.QueryRow(`SELECT value FROM meta WHERE key = ?`, key).Scan(&value)
	if err == sql.ErrNoRows {
		return "", nil
	}
	if err != nil {
		return "", fmt.Errorf("usage: read meta %s: %w", key, err)
	}
	return value, nil
}

// metaAdd atomically adds delta to an integer `meta` counter.
func (j *Journal) metaAdd(key string, delta int64) error {
	_, err := j.db.Exec(`UPDATE meta SET value = CAST(value AS INTEGER) + ? WHERE key = ?`, delta, key)
	if err != nil {
		return fmt.Errorf("usage: update meta %s: %w", key, err)
	}
	return nil
}
