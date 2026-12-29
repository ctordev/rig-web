package usage

// budgets_contention_test.go — regression tests for the WAL spend race in
// SpendProbeTokens (§8.2 daily probe cap): a deferred spend transaction
// whose read snapshot is invalidated by a concurrent commit (worker batch
// flush, another spend) is refused its write immediately — SQLITE_BUSY
// (5) while another connection holds the write lock, SQLITE_BUSY_SNAPSHOT
// (517) once the WAL has advanced past the snapshot — busy_timeout does
// not help (waiting cannot refresh a stale snapshot), and the spend used
// to be dropped silently, under-counting the daily probe cap.

import (
	"context"
	"strconv"
	"sync"
	"testing"
	"time"

	"llm-hub/internal/config"
)

// testProbeCap is the probe daily token cap shared by the contention tests
// (far bigger than any total they spend, so ProbeBudgetLeft stays positive
// and the consistency assertions are exact).
const testProbeCap = int64(1 << 40)

// contentionConfig is the test configuration with the shared probe cap.
func contentionConfig() *config.Config {
	cfg := testConfig()
	cfg.Health.ProbeDailyTokenCap = testProbeCap
	return cfg
}

// seedProbeCounter initializes the meta probe counters to the current local
// day with zero spend, so a spend below takes the add (UPDATE) branch.
func seedProbeCounter(t *testing.T, j *Journal) {
	t.Helper()
	today := localDayKey(time.Now())
	for _, s := range [][2]string{{metaProbeDay, today}, {metaProbeSpent, "0"}} {
		if _, err := j.db.Exec(`INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)`, s[0], s[1]); err != nil {
			t.Fatalf("seed meta %s: %v", s[0], err)
		}
	}
}

// readProbeSpent returns the current probe_spent counter.
func readProbeSpent(t *testing.T, j *Journal) int64 {
	t.Helper()
	v := metaValue(t, j, metaProbeSpent)
	n, err := strconv.ParseInt(v, 10, 64)
	if err != nil {
		t.Fatalf("parse probe_spent %q: %v", v, err)
	}
	return n
}

// TestSpendProbeTokensStaleSnapshotRaw documents the mechanism at raw SQL
// level — invariant to the fix; it is why the deferred approach lost the
// spend: a deferred transaction that reads the meta day (snapshot
// established), then has another connection commit, is refused its write
// even though busy_timeout is in effect. The production gate is
// TestSpendProbeTokensStaleSnapshot below, which drives the real
// SpendProbeTokens through the same interleaving.
func TestSpendProbeTokensStaleSnapshotRaw(t *testing.T) {
	ctx := context.Background()
	j, _ := newTestJournal(t, contentionConfig())
	seedProbeCounter(t, j)

	// Connection A: the spend's shape — deferred transaction, read the day
	// (snapshot established; WAL readers are never blocked).
	connA, err := j.db.Conn(ctx)
	if err != nil {
		t.Fatalf("conn A: %v", err)
	}
	defer connA.Close()
	txA, err := connA.BeginTx(ctx, nil)
	if err != nil {
		t.Fatalf("conn A begin: %v", err)
	}
	var day string
	if err := txA.QueryRowContext(ctx, `SELECT value FROM meta WHERE key = ?`, metaProbeDay).Scan(&day); err != nil {
		t.Fatalf("conn A read day: %v", err)
	}
	if day != localDayKey(time.Now()) {
		t.Fatalf("seeded day = %q, want today", day)
	}

	// Connection B: commit a write (a direct meta write) while A's
	// snapshot is open — A's snapshot is now stale.
	if _, err := j.db.Exec(`UPDATE meta SET value = '777' WHERE key = ?`, metaDropped); err != nil {
		t.Fatalf("conn B write: %v", err)
	}

	// The spend's write statement inside A's stale transaction: refused
	// immediately — busy_timeout cannot help, waiting cannot refresh a
	// stale snapshot.
	_, err = txA.ExecContext(ctx, `UPDATE meta SET value = CAST(value AS INTEGER) + ? WHERE key = ?`, 50, metaProbeSpent)
	if err == nil {
		t.Fatal("the deferred write unexpectedly succeeded — the mechanism changed; re-audit the fix")
	}
	t.Logf("stale-snapshot UPDATE refused: %v", err)
	txA.Rollback()
}

// TestSpendProbeTokensStaleSnapshot drives the real SpendProbeTokens
// through the stale-snapshot contention deterministically.
//
// Setup: connection B takes the SQLite write lock (BEGIN IMMEDIATE) and
// writes a row, holding the lock. The spend then runs: whatever read it
// performs, its write is refused while B holds the lock (a deferred
// transaction with an open read snapshot is refused its write immediately
// — SQLITE_BUSY; once the WAL has advanced past the snapshot,
// SQLITE_BUSY_SNAPSHOT). A spend that takes the write lock BEFORE reading
// (BEGIN IMMEDIATE) cannot hit this: busy_timeout covers the wait and the
// snapshot is established under the lock, where no other writer can
// commit. B releases the lock (COMMIT) while the spend is in flight, so
// the fixed spend completes inside the test.
func TestSpendProbeTokensStaleSnapshot(t *testing.T) {
	ctx := context.Background()
	j, _ := newTestJournal(t, contentionConfig())
	seedProbeCounter(t, j)

	// Connection B: hold the write lock with a pending committed write
	// (the worker's batch record shape).
	connB, err := j.db.Conn(ctx)
	if err != nil {
		t.Fatalf("conn B: %v", err)
	}
	defer connB.Close()
	if _, err := connB.ExecContext(ctx, "BEGIN IMMEDIATE"); err != nil {
		t.Fatalf("conn B begin immediate: %v", err)
	}
	if _, err := connB.ExecContext(ctx, `INSERT INTO requests (
		ts, gateway, model, alias, source, status, error,
		prompt_tokens, completion_tokens, cached_tokens, tokens_estimated,
		ttft_ms, total_ms, tok_s,
		failover_from, session, reason, agent_class, paid, external,
		tool_calls, tool_blocked
	) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
		time.Now().Unix(), "gateway-a", "model-pro", "", "real", 200, "",
		100, 10, 0, 0, 0, 0, 0, "", "", "", "", 0, 0, nil, nil); err != nil {
		t.Fatalf("conn B write: %v", err)
	}

	// The spend runs while B holds the lock. Wait until its connection is
	// checked out (its transaction has begun) so B's commit lands while
	// the spend is in flight; the broken implementation is refused its
	// write within milliseconds either way, and the assertion below is
	// what gates — not this synchronization.
	spendDone := make(chan struct{})
	go func() {
		defer close(spendDone)
		j.SpendProbeTokens(50)
	}()
	deadline := time.Now().Add(2 * time.Second)
	for j.db.Stats().InUse < 2 { // conn B + the spend's connection
		if time.Now().After(deadline) {
			break // the spend already finished (broken: refused instantly)
		}
		time.Sleep(time.Millisecond)
	}
	time.Sleep(50 * time.Millisecond) // let the spend's write outcome settle

	// B commits: the write lock frees and the WAL advances past any
	// snapshot taken before now.
	if _, err := connB.ExecContext(ctx, "COMMIT"); err != nil {
		t.Fatalf("conn B commit: %v", err)
	}
	select {
	case <-spendDone:
	case <-time.After(10 * time.Second):
		t.Fatal("spend did not finish")
	}

	if got := readProbeSpent(t, j); got != 50 {
		t.Errorf("probe_spent = %d, want 50 (spend dropped under stale-snapshot contention)", got)
	}
	if left := j.ProbeBudgetLeft(); left != testProbeCap-50 {
		t.Errorf("ProbeBudgetLeft = %d, want %d", left, testProbeCap-50)
	}
}

// TestSpendProbeTokensConcurrentWithWorker is the stress gate: N spenders
// hammer SpendProbeTokens while the journal worker flushes record batches
// concurrently (and the spenders race each other). Every spend must land:
// sum(spent) == total spent and ProbeBudgetLeft stays consistent. Run
// under -race.
func TestSpendProbeTokensConcurrentWithWorker(t *testing.T) {
	j, _ := newTestJournal(t, contentionConfig())
	seedProbeCounter(t, j)

	const (
		spenders   = 8
		perSpender = 60
		perSpend   = int64(50)
		feeders    = 4
		perFeeder  = 300
	)
	totalSpent := int64(spenders) * perSpender * perSpend

	var wg sync.WaitGroup
	// Feed the journal worker: its batches commit throughout the run, so
	// the spends contend with real batch commits (and with each other).
	for f := 0; f < feeders; f++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := 0; i < perFeeder; i++ {
				j.Record(Record{
					TS: time.Now().Unix(), Gateway: "gateway-a", Model: "model-pro",
					Source: "real", Status: 200, PromptTokens: 10, CompletionTokens: 1,
				})
			}
		}()
	}
	// The spenders.
	for s := 0; s < spenders; s++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := 0; i < perSpender; i++ {
				j.SpendProbeTokens(perSpend)
			}
		}()
	}
	wg.Wait()

	// Let the worker drain and flush: after the feeders are done the drop
	// counter is final, so the exact row count is feeds minus drops.
	waitForRecords(t, j, int64(feeders*perFeeder)-j.dropped.Load())

	if got := readProbeSpent(t, j); got != totalSpent {
		t.Errorf("probe_spent = %d, want %d (%d tokens lost to contention)", got, totalSpent, totalSpent-got)
	}
	if left := j.ProbeBudgetLeft(); left != testProbeCap-totalSpent {
		t.Errorf("ProbeBudgetLeft = %d, want %d", left, testProbeCap-totalSpent)
	}
}
