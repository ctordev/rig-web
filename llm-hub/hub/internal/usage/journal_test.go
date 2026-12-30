package usage

import (
	"database/sql"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"llm-hub/internal/config"
	"llm-hub/internal/events"
)

// fakeSource is a config.Source over a mutable config for tests.
type fakeSource struct {
	mu  sync.Mutex
	cfg *config.Config
}

func (f *fakeSource) Snapshot() *config.Config {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.cfg
}

func ptr[T any](v T) *T { return &v }

// testConfig is the shared test configuration: two priced gateways and
// the default probe cap (§5.2 example conventions: gateway-a/b only).
func testConfig() *config.Config {
	return &config.Config{
		Health: config.Health{ProbeDailyTokenCap: 20000},
		Prices: map[string]config.Price{
			"gateway-a/model-pro": {InPerM: 3.0, OutPerM: 15.0, CachePerM: 0.3},
			"gateway-b/model-x":   {InPerM: 1.0, OutPerM: 2.0, CachePerM: 0.0},
		},
	}
}

// newTestJournal opens a journal over a temp-file database.
func newTestJournal(t *testing.T, cfg *config.Config) (*Journal, *fakeSource) {
	t.Helper()
	if cfg == nil {
		cfg = testConfig()
	}
	src := &fakeSource{cfg: cfg}
	dbPath := filepath.Join(t.TempDir(), "usage.db")
	j, err := Open(dbPath, src)
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	t.Cleanup(func() { j.Close() })
	return j, src
}

// seedRecords writes records synchronously through the batch path (the
// same code the async worker runs), so queries afterwards are
// deterministic without polling.
func seedRecords(t *testing.T, j *Journal, rs ...Record) {
	t.Helper()
	if err := j.writeBatch(rs); err != nil {
		t.Fatalf("writeBatch: %v", err)
	}
}

// waitForRecords polls until at least want rows landed in `requests`.
func waitForRecords(t *testing.T, j *Journal, want int64) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for {
		var n int64
		if err := j.db.QueryRow(`SELECT COUNT(*) FROM requests`).Scan(&n); err != nil {
			t.Fatalf("count requests: %v", err)
		}
		if n >= want {
			return
		}
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for records: have %d, want %d", n, want)
		}
		time.Sleep(10 * time.Millisecond)
	}
}

func metaValue(t *testing.T, j *Journal, key string) string {
	t.Helper()
	v, err := j.metaGet(key)
	if err != nil {
		t.Fatalf("metaGet(%s): %v", key, err)
	}
	return v
}

func TestOpenCreatesSchemaAndFileMode(t *testing.T) {
	dbPath := filepath.Join(t.TempDir(), "usage.db")
	j, err := Open(dbPath, &fakeSource{cfg: testConfig()})
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer j.Close()

	// §9.1: 0600 file.
	info, err := os.Stat(dbPath)
	if err != nil {
		t.Fatalf("stat db: %v", err)
	}
	if perm := info.Mode().Perm(); perm != 0o600 {
		t.Errorf("db file mode = %o, want 600", perm)
	}

	// Every table of §9.1 exists.
	for _, table := range []string{"requests", "agg_hour", "agg_day", "prices", "audit_log", "meta"} {
		var name string
		err := j.db.QueryRow(`SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?`, table).Scan(&name)
		if err != nil {
			t.Errorf("table %s missing: %v", table, err)
		}
	}

	// Schema version row (§17.4 step 1).
	if v := metaValue(t, j, metaSchemaVersion); v != "1" {
		t.Errorf("schema_version = %q, want 1", v)
	}
	// Service counters seeded.
	if v := metaValue(t, j, metaDropped); v != "0" {
		t.Errorf("dropped_records = %q, want 0", v)
	}

	// Prices loaded from the config snapshot at Open (§17.4 step 5).
	var n int
	if err := j.db.QueryRow(`SELECT COUNT(*) FROM prices`).Scan(&n); err != nil {
		t.Fatalf("count prices: %v", err)
	}
	if n != 2 {
		t.Errorf("prices rows = %d, want 2", n)
	}
	var inPerM float64
	err = j.db.QueryRow(`SELECT in_per_m FROM prices WHERE model_key = 'gateway-a/model-pro'`).Scan(&inPerM)
	if err != nil {
		t.Fatalf("read price: %v", err)
	}
	if inPerM != 3.0 {
		t.Errorf("gateway-a/model-pro in_per_m = %v, want 3", inPerM)
	}
}

func TestOpenRefusesForeignSchemaVersion(t *testing.T) {
	dbPath := filepath.Join(t.TempDir(), "usage.db")
	db, err := sql.Open("sqlite", dbPath)
	if err != nil {
		t.Fatalf("open foreign db: %v", err)
	}
	if _, err := db.Exec(`CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)`); err != nil {
		t.Fatalf("create meta: %v", err)
	}
	if _, err := db.Exec(`INSERT INTO meta (key, value) VALUES ('schema_version', '999')`); err != nil {
		t.Fatalf("seed meta: %v", err)
	}
	db.Close()
	if _, err := Open(dbPath, nil); err == nil {
		t.Fatal("Open accepted a foreign schema version")
	}
}

func TestOpenWithoutConfigSource(t *testing.T) {
	// A nil config source behaves as an empty configuration: no prices,
	// no budgets, default (zero) probe cap — nothing panics.
	dbPath := filepath.Join(t.TempDir(), "usage.db")
	j, err := Open(dbPath, nil)
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer j.Close()
	if left := j.ProbeBudgetLeft(); left != 0 {
		t.Errorf("ProbeBudgetLeft = %d, want 0 (no cap configured)", left)
	}
	if st := j.Budgets(); len(st) != 0 {
		t.Errorf("Budgets = %d rows, want 0", len(st))
	}
	if j.Exhausted("gateway-a") {
		t.Error("Exhausted without budgets = true, want false")
	}
	j.Record(Record{TS: time.Now().Unix(), Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200})
	waitForRecords(t, j, 1)
	if p := j.priceFor("gateway-a", "model-pro"); p != (config.Price{}) {
		t.Errorf("price without config = %v, want zero", p)
	}
}

func TestRecordAsyncRoundTrip(t *testing.T) {
	// §17.4 acceptance: a full Record → Stats round-trip against a
	// temp-file database.
	j, _ := newTestJournal(t, nil)
	now := time.Now().Unix()
	for i := 0; i < 5; i++ {
		j.Record(Record{
			TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real",
			Status: 200, PromptTokens: 100, CompletionTokens: 10,
		})
	}
	waitForRecords(t, j, 5)

	res, err := j.Stats(StatsQuery{Window: "today"})
	if err != nil {
		t.Fatalf("Stats: %v", err)
	}
	if res.Totals.Requests != 5 {
		t.Errorf("totals.requests = %d, want 5", res.Totals.Requests)
	}
	if res.Totals.PromptTokens != 500 || res.Totals.CompletionTokens != 50 {
		t.Errorf("totals tokens = %d/%d, want 500/50", res.Totals.PromptTokens, res.Totals.CompletionTokens)
	}
	// The aggregates were updated by the worker (§17.4 step 4).
	var aggRequests int64
	if err := j.db.QueryRow(`SELECT SUM(requests) FROM agg_hour`).Scan(&aggRequests); err != nil {
		t.Fatalf("read agg_hour: %v", err)
	}
	if aggRequests != 5 {
		t.Errorf("agg_hour requests = %d, want 5", aggRequests)
	}
}

func TestRecordDropOnFullChannel(t *testing.T) {
	// §17.4 step 2 / §6.5: a full channel drops records without an
	// error and counts them in `meta`.
	j, _ := newTestJournal(t, nil)
	// Stop the worker so nothing drains the channel: the buffer fills,
	// every further record drops.
	j.stopOnce.Do(func() { close(j.stopCh) })
	<-j.doneCh

	extra := 10
	for i := 0; i < recordChanCap+extra; i++ {
		j.Record(Record{TS: time.Now().Unix(), Gateway: "gateway-a", Model: "model-pro", Source: "real"})
	}
	if got := j.dropped.Load(); got != int64(extra) {
		t.Errorf("dropped mirror = %d, want %d", got, extra)
	}
	if v := metaValue(t, j, metaDropped); v != fmt.Sprintf("%d", extra) {
		t.Errorf("meta dropped_records = %q, want %q", v, fmt.Sprintf("%d", extra))
	}
	// Close still works after a manual worker stop.
	if err := j.Close(); err != nil {
		t.Errorf("Close: %v", err)
	}
}

func TestRecordAfterCloseCountsDrop(t *testing.T) {
	j, _ := newTestJournal(t, nil)
	if err := j.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	j.Record(Record{TS: time.Now().Unix(), Gateway: "gateway-a", Model: "model-pro", Source: "real"})
	if got := j.dropped.Load(); got != 1 {
		t.Errorf("dropped after Close = %d, want 1", got)
	}
}

func TestAuditSyncWrite(t *testing.T) {
	// §17.4 step 3 / §10.3: Audit writes synchronously — the row is
	// there when the call returns.
	j, _ := newTestJournal(t, nil)
	e := AuditEntry{
		TS: 1798766400, Actor: "admin", IP: "192.0.2.1", Method: "PUT", Path: "/api/gateways/gateway-a",
		Diff: map[string]DiffField{
			"name": {Before: "old", After: "new"},
			"id":   {After: "gateway-a"},
		},
	}
	j.Audit(e)

	var ts int64
	var actor, method, path, ip, diff string
	err := j.db.QueryRow(`SELECT ts, actor, ip, method, path, diff FROM audit_log`).
		Scan(&ts, &actor, &ip, &method, &path, &diff)
	if err != nil {
		t.Fatalf("read audit row: %v", err)
	}
	if ts != e.TS || actor != "admin" || ip != "192.0.2.1" || method != "PUT" || path != e.Path {
		t.Errorf("audit row = %d %s %s %s", ts, actor, method, path)
	}
	var got map[string]DiffField
	if err := json.Unmarshal([]byte(diff), &got); err != nil {
		t.Fatalf("audit diff not JSON: %v", err)
	}
	if got["name"].Before != "old" || got["name"].After != "new" || got["id"].After != "gateway-a" {
		t.Errorf("audit diff = %v", got)
	}
}

func TestAuditZeroTSDefaultsToNow(t *testing.T) {
	j, _ := newTestJournal(t, nil)
	before := time.Now().Unix()
	j.Audit(AuditEntry{Actor: "web", Method: "POST", Path: "/api/aliases"})
	after := time.Now().Unix()
	var ts int64
	if err := j.db.QueryRow(`SELECT ts FROM audit_log`).Scan(&ts); err != nil {
		t.Fatalf("read audit row: %v", err)
	}
	if ts < before || ts > after {
		t.Errorf("audit ts = %d, want within [%d, %d]", ts, before, after)
	}
}

func TestAuditConcurrent(t *testing.T) {
	j, _ := newTestJournal(t, nil)
	var wg sync.WaitGroup
	for i := 0; i < 16; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			j.Audit(AuditEntry{Actor: "admin", Method: "POST", Path: fmt.Sprintf("/api/x/%d", i)})
		}(i)
	}
	wg.Wait()
	var n int
	if err := j.db.QueryRow(`SELECT COUNT(*) FROM audit_log`).Scan(&n); err != nil {
		t.Fatalf("count audit: %v", err)
	}
	if n != 16 {
		t.Errorf("audit rows = %d, want 16", n)
	}
}

func TestPricesRoundTrip(t *testing.T) {
	// §17.4 step 5 + acceptance: prices round-trip through SetPrices
	// and change the cost computation.
	j, _ := newTestJournal(t, nil)
	now := time.Now().Unix()
	seedRecords(t, j, Record{
		TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
		PromptTokens: 1_000_000, CompletionTokens: 1_000_000,
	})
	res, err := j.Stats(StatsQuery{Window: "today"})
	if err != nil {
		t.Fatalf("Stats: %v", err)
	}
	// Snapshot prices: 3 in + 15 out per million.
	want := (1_000_000*3.0 + 1_000_000*15.0) / 1e6
	if diff := res.Totals.CostUSD - want; diff > 1e-9 || diff < -1e-9 {
		t.Errorf("cost = %v, want %v", res.Totals.CostUSD, want)
	}

	next := map[string]config.Price{
		"gateway-a/model-pro": {InPerM: 1.0, OutPerM: 1.0, CachePerM: 0.0},
	}
	if err := j.SetPrices(next); err != nil {
		t.Fatalf("SetPrices: %v", err)
	}
	res, err = j.Stats(StatsQuery{Window: "today"})
	if err != nil {
		t.Fatalf("Stats: %v", err)
	}
	want = (1_000_000*1.0 + 1_000_000*1.0) / 1e6
	if diff := res.Totals.CostUSD - want; diff > 1e-9 || diff < -1e-9 {
		t.Errorf("cost after SetPrices = %v, want %v", res.Totals.CostUSD, want)
	}
	// The table holds exactly the new map (SetPrices replaces wholesale).
	var keys []string
	rows, err := j.db.Query(`SELECT model_key FROM prices`)
	if err != nil {
		t.Fatalf("read prices: %v", err)
	}
	for rows.Next() {
		var k string
		if err := rows.Scan(&k); err != nil {
			t.Fatalf("scan price: %v", err)
		}
		keys = append(keys, k)
	}
	rows.Close()
	if len(keys) != 1 || keys[0] != "gateway-a/model-pro" {
		t.Errorf("prices table = %v, want [gateway-a/model-pro]", keys)
	}
	// A model without a price entry costs 0 (§5.2).
	if p := j.priceFor("gateway-b", "model-x"); p != (config.Price{}) {
		t.Errorf("missing price = %v, want zero", p)
	}
}

func TestReset(t *testing.T) {
	j, _ := newTestJournal(t, nil)
	now := time.Now().Unix()
	seedRecords(t, j, Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200, PromptTokens: 10})
	j.Audit(AuditEntry{Actor: "admin", Method: "POST", Path: "/api/stats/reset"})
	j.ring.append(events.Point{TS: now})

	if err := j.Reset(); err != nil {
		t.Fatalf("Reset: %v", err)
	}
	for _, table := range []string{"requests", "agg_hour", "agg_day"} {
		var n int
		if err := j.db.QueryRow(`SELECT COUNT(*) FROM ` + table).Scan(&n); err != nil {
			t.Fatalf("count %s: %v", table, err)
		}
		if n != 0 {
			t.Errorf("%s rows = %d after reset, want 0", table, n)
		}
	}
	// Prices and the audit trail survive the statistics reset.
	var prices, audit int
	if err := j.db.QueryRow(`SELECT COUNT(*) FROM prices`).Scan(&prices); err != nil {
		t.Fatalf("count prices: %v", err)
	}
	if err := j.db.QueryRow(`SELECT COUNT(*) FROM audit_log`).Scan(&audit); err != nil {
		t.Fatalf("count audit: %v", err)
	}
	if prices != 2 || audit != 1 {
		t.Errorf("after reset: prices = %d (want 2), audit = %d (want 1)", prices, audit)
	}
	// In-memory state cleared.
	if pts := j.Points(0); len(pts) != 0 {
		t.Errorf("ring points after reset = %d, want 0", len(pts))
	}
	if speeds := j.GatewaySpeeds(); len(speeds) != 0 {
		t.Errorf("gateway speeds after reset = %d, want 0", len(speeds))
	}
}

func TestSpendProbeTokens(t *testing.T) {
	// §8.2: the daily probe cap counter lives in `meta` and resets by
	// local date.
	cfg := testConfig()
	cfg.Health.ProbeDailyTokenCap = 1000
	j, _ := newTestJournal(t, cfg)

	if left := j.ProbeBudgetLeft(); left != 1000 {
		t.Errorf("ProbeBudgetLeft = %d, want 1000", left)
	}
	j.SpendProbeTokens(300)
	if left := j.ProbeBudgetLeft(); left != 700 {
		t.Errorf("ProbeBudgetLeft after 300 = %d, want 700", left)
	}
	j.SpendProbeTokens(800)
	if left := j.ProbeBudgetLeft(); left != 0 {
		t.Errorf("ProbeBudgetLeft over cap = %d, want 0", left)
	}
	if v := metaValue(t, j, metaProbeSpent); v != "1100" {
		t.Errorf("probe_spent = %q, want 1100", v)
	}
	if v := metaValue(t, j, metaProbeDay); v != localDayKey(time.Now()) {
		t.Errorf("probe_day = %q, want %q", v, localDayKey(time.Now()))
	}
	// A stale day restarts the counter (§8.2: reset by local date).
	if _, err := j.db.Exec(`UPDATE meta SET value = '2000-01-01' WHERE key = ?`, metaProbeDay); err != nil {
		t.Fatalf("stale probe day: %v", err)
	}
	if left := j.ProbeBudgetLeft(); left != 1000 {
		t.Errorf("ProbeBudgetLeft after day change = %d, want 1000", left)
	}
	// Spend on the new day overwrites the counter.
	j.SpendProbeTokens(50)
	if v := metaValue(t, j, metaProbeSpent); v != "50" {
		t.Errorf("probe_spent after day change = %q, want 50", v)
	}
}
