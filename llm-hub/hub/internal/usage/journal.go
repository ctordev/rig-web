package usage

import (
	"database/sql"
	"fmt"
	"os"
	"sync"
	"sync/atomic"
	"time"

	"llm-hub/internal/config"
)

// Journal is the SQLite usage journal (§9): the async request record
// worker, the synchronous audit writer, the aggregates, the prices, the
// budgets, the session aggregates, the history ring with its sampler
// and the live per-model token-rate registry (liverate.go).
//
// Concurrency model (plan §6.5): the request path only ever calls
// Record, which hands the record to a buffered channel and never blocks;
// a single background worker batches the inserts into SQLite and keeps
// the aggregates and the internal sliding windows up to date. When the
// channel is full the record is dropped and the `meta` drop counter
// increments. Audit rows bypass the channel entirely and are written
// synchronously — they are never dropped.
type Journal struct {
	db  *sql.DB
	cfg config.Source // may be nil: treated as an empty configuration

	recCh    chan Record   // the async hand-off (§6.5)
	stopCh   chan struct{} // closed by Close to stop the worker
	doneCh   chan struct{} // closed by the worker after its final flush
	stopOnce sync.Once
	closed   atomic.Bool // set by Close before the worker stops

	pricesMu sync.RWMutex
	prices   map[string]config.Price // "gateway/model" or bare "model" → price; the pair key wins, the bare key is the default (loaded at Open, rewritten by SetPrices)

	win  *windowSet // internal per-gateway/per-model sliding windows (ring.go)
	ring *ring      // the fixed-capacity history ring (§9.2)
	live *LiveRate  // live per-model token-rate registry (liverate.go, owner semantics 2026-12-31)

	samplerOnce     sync.Once     // StartSampler is idempotent (composition root calls it once)
	samplerInterval time.Duration // ring append period (history retention); default 2 s (§9.2), overridable in tests
	livePublish     time.Duration // live publish period; default 500 ms (owner request 2026-12-31), overridable in tests

	dropped atomic.Int64 // in-memory mirror of the metaDropped counter
}

// Open opens (creating when absent) the SQLite database at dbPath — file
// mode 0600 — and loads prices from the config snapshot. cfg may be nil
// (empty configuration: no prices, no budgets, default probe cap). The
// journal starts its async record worker immediately; Close stops it and
// flushes whatever is still buffered.
func Open(dbPath string, cfg config.Source) (*Journal, error) {
	db, err := openDB(dbPath)
	if err != nil {
		return nil, err
	}
	j := &Journal{
		db:              db,
		cfg:             cfg,
		recCh:           make(chan Record, recordChanCap),
		stopCh:          make(chan struct{}),
		doneCh:          make(chan struct{}),
		samplerInterval: defaultSamplerInterval,
		livePublish:     livePublishInterval,
		prices:          make(map[string]config.Price),
		win:             newWindowSet(),
		ring:            newRing(ringCapacity),
		live:            NewLiveRate(),
	}
	j.loadPricesFromSnapshot()
	go j.worker()
	return j, nil
}

// Close stops the record worker (draining and flushing whatever is
// still buffered) and closes the database. Close is idempotent. Records
// handed over after Close counts as drops; a send racing exactly with
// the final drain may still slip into the buffer uncounted — a shutdown
// edge the plan tolerates (§6.5 counts overload drops, not shutdown ones).
func (j *Journal) Close() error {
	if !j.closed.CompareAndSwap(false, true) {
		return nil
	}
	j.stopOnce.Do(func() { close(j.stopCh) })
	<-j.doneCh
	if err := j.db.Close(); err != nil {
		return fmt.Errorf("usage: close database: %w", err)
	}
	return nil
}

// Reset empties the journal: every request row, both aggregate tables,
// the in-memory windows and the history ring. Prices, the audit trail,
// the live token-rate registry and the service counters (probe spend,
// drop counter) survive — the reset is a statistics reset
// (§10.4 POST /api/stats/reset), not a service reset: the live rates
// measure what the models generate RIGHT NOW (a gauge, like the
// router inflight counters), not accumulated history. The caller
// writes the audit row.
func (j *Journal) Reset() error {
	tx, err := j.db.Begin()
	if err != nil {
		return fmt.Errorf("usage: begin reset: %w", err)
	}
	defer tx.Rollback()
	for _, table := range []string{"requests", "agg_hour", "agg_day"} {
		if _, err := tx.Exec("DELETE FROM " + table); err != nil {
			return fmt.Errorf("usage: reset %s: %w", table, err)
		}
	}
	if err := tx.Commit(); err != nil {
		return fmt.Errorf("usage: commit reset: %w", err)
	}
	j.win.reset()
	j.ring.reset()
	return nil
}

// LiveRate returns the live per-model token-rate registry (owner
// semantics 2026-12-31): the SSE chunk pipeline of the proxy adds the
// per-chunk estimated completion tokens, the ring sampler reads the
// Δtokens/Δt rates (buildPoint) that the model card and the chart
// display. Never nil for journals opened by Open; callers holding a
// hand-built Journal still nil-check.
func (j *Journal) LiveRate() *LiveRate { return j.live }

// snapshot returns the current configuration snapshot, or an empty
// Config when no source was injected.
func (j *Journal) snapshot() *config.Config {
	if j.cfg == nil {
		return &config.Config{}
	}
	if snap := j.cfg.Snapshot(); snap != nil {
		return snap
	}
	return &config.Config{}
}

// logf reports an internal journal error on stderr. The journal never
// crashes the hub: write failures are logged and the affected record(s)
// are lost (the drop counter covers the overload path, §6.5).
func logf(format string, args ...any) {
	fmt.Fprintf(os.Stderr, format+"\n", args...)
}
