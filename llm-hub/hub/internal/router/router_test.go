// router_test.go — shared test helpers plus the Select/Failover tests:
// health drops, saturation, budgets, allow_classes admission, the
// external kill-switch, pin affinity, failover and the counters.

package router

import (
	"errors"
	"net/http"
	"sync"
	"testing"
	"time"

	"llm-hub/internal/config"
	"llm-hub/internal/events"
	"llm-hub/internal/usage"
)

// testClock is the injectable clock: every router timestamp comes from
// r.now, so tests pin it and never depend on the wall clock.
type testClock struct{ t time.Time }

func newTestClock() *testClock {
	return &testClock{t: time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)}
}

func (c *testClock) Now() time.Time { return c.t }

func (c *testClock) Advance(d time.Duration) { c.t = c.t.Add(d) }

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

func (f *fakeSource) set(cfg *config.Config) {
	f.mu.Lock()
	f.cfg = cfg
	f.mu.Unlock()
}

// fakeBudgets is a BudgetSource over a fixed exhaustion set.
type fakeBudgets struct {
	mu        sync.Mutex
	exhausted map[string]bool
}

func (b *fakeBudgets) Exhausted(gwID string) bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.exhausted[gwID]
}

func (b *fakeBudgets) exhaust(gwIDs ...string) {
	b.mu.Lock()
	defer b.mu.Unlock()
	for _, id := range gwIDs {
		b.exhausted[id] = true
	}
}

// recPub records the published events.
type recPub struct {
	mu       sync.Mutex
	status   []events.StatusEvent
	switches []events.SwitchEvent
}

func (p *recPub) Point(events.Point)            {}
func (p *recPub) ToolCall(events.ToolCallEvent) {}

func (p *recPub) Status(ev events.StatusEvent) {
	p.mu.Lock()
	p.status = append(p.status, ev)
	p.mu.Unlock()
}

func (p *recPub) Switch(ev events.SwitchEvent) {
	p.mu.Lock()
	p.switches = append(p.switches, ev)
	p.mu.Unlock()
}

func (p *recPub) statusEvents() []events.StatusEvent {
	p.mu.Lock()
	defer p.mu.Unlock()
	out := make([]events.StatusEvent, len(p.status))
	copy(out, p.status)
	return out
}

func (p *recPub) switchEvents() []events.SwitchEvent {
	p.mu.Lock()
	defer p.mu.Unlock()
	out := make([]events.SwitchEvent, len(p.switches))
	copy(out, p.switches)
	return out
}

// testGateway builds an enabled gateway with weight 1.
func testGateway(id string) config.Gateway {
	return config.Gateway{
		ID: id, Name: "name-" + id, Kind: "openai",
		BaseURL: "http://127.0.0.1:9", Enabled: true, Weight: 1,
	}
}

// testAlias builds an alias with the §5.2 session defaults.
func testAlias(id, strategy string, chain ...string) config.Alias {
	return config.Alias{
		ID: id, Strategy: strategy, Chain: chain,
		Session: config.Session{Affinity: "auto", TTLIdleS: 1800, TTLMaxS: 86400},
	}
}

// testCfg builds a config over the given gateways and aliases.
func testCfg(gws []config.Gateway, aliases ...config.Alias) *config.Config {
	cfg := config.Defaults()
	cfg.TLS.Enabled = false
	cfg.Gateways = gws
	cfg.Aliases = aliases
	return &cfg
}

// newTestRouter builds a Router over cfg with a fixed clock, a
// recording publisher and a fake budget source.
func newTestRouter(t *testing.T, cfg *config.Config) (*Router, *testClock, *recPub, *fakeBudgets) {
	t.Helper()
	if cfg == nil {
		cfg = testCfg([]config.Gateway{testGateway("gateway-a")})
	}
	src := &fakeSource{cfg: cfg}
	budgets := &fakeBudgets{exhausted: map[string]bool{}}
	pub := &recPub{}
	r := New(src, budgets, pub)
	clk := newTestClock()
	r.now = clk.Now
	return r, clk, pub, budgets
}

// testKey builds a distinct session-key result by name (the strategy
// tests do not need the real §7.1 chain).
func testKey(name string) SessionKeyResult {
	return SessionKeyResult{Key: hashKey("test:" + name)}
}

// offKey is the affinity-off key: no pin, no affinity.
var offKey = SessionKeyResult{Off: true}

func TestSelectUnknownAlias(t *testing.T) {
	r, _, _, _ := newTestRouter(t, testCfg([]config.Gateway{testGateway("gateway-a")},
		testAlias("smart", "priority", "gateway-a/m")))
	if _, err := r.Select("nope", offKey); !errors.Is(err, ErrNoVariant) {
		t.Fatalf("Select(unknown alias) error = %v, want ErrNoVariant", err)
	}
}

func TestSelectPriorityUpBeforeDegraded(t *testing.T) {
	// Chain order [b, a]: b degraded, a up — `up` sorts before
	// `degraded` regardless of chain position (§7.3, §8.3).
	cfg := testCfg([]config.Gateway{testGateway("gateway-a"), testGateway("gateway-b")},
		testAlias("smart", "priority", "gateway-b/m", "gateway-a/m"))
	r, _, _, _ := newTestRouter(t, cfg)

	r.ReportRealRequest("gateway-b", 500, false)
	r.ReportProbe("gateway-b", "m", true, 1) // probe success evaluates the degraded window
	if got := r.gwStatus("gateway-b"); got != StatusDegraded {
		t.Fatalf("gateway-b status = %q, want degraded", got)
	}

	d, err := r.Select("smart", offKey)
	if err != nil {
		t.Fatal(err)
	}
	if d.Gateway != "gateway-a" || d.Reason != "strategy:priority" {
		t.Fatalf("decision = %+v, want gateway-a/strategy:priority", d)
	}

	// Degrade a as well: both degraded → first in chain order (b).
	r.ReportRealRequest("gateway-a", 500, false)
	r.ReportProbe("gateway-a", "m", true, 1)
	d, err = r.Select("smart", offKey)
	if err != nil {
		t.Fatal(err)
	}
	if d.Gateway != "gateway-b" {
		t.Fatalf("decision gateway = %q, want gateway-b (first degraded in chain order)", d.Gateway)
	}
}

func TestSelectDropsDownAndMisconfigured(t *testing.T) {
	cfg := testCfg([]config.Gateway{testGateway("gateway-a"), testGateway("gateway-b")},
		testAlias("smart", "priority", "gateway-a/m", "gateway-b/m"))
	r, _, _, _ := newTestRouter(t, cfg)

	// One failure is below the default fail_threshold of 2.
	r.ReportProbe("gateway-a", "m", false, 0)
	d, err := r.Select("smart", offKey)
	if err != nil || d.Gateway != "gateway-a" {
		t.Fatalf("after 1 failure: decision = %+v err = %v, want gateway-a", d, err)
	}

	r.ReportProbe("gateway-a", "m", false, 0) // fail_threshold reached → down
	d, err = r.Select("smart", offKey)
	if err != nil || d.Gateway != "gateway-b" {
		t.Fatalf("after 2 failures: decision = %+v err = %v, want gateway-b", d, err)
	}

	r.ReportMisconfigured("gateway-b", "missing key file")
	if _, err := r.Select("smart", offKey); !errors.Is(err, ErrSaturated) {
		t.Fatalf("Select with everything dropped: err = %v, want ErrSaturated", err)
	}

	snap := r.Snapshot()
	if len(snap.Gateways) != 2 {
		t.Fatalf("snapshot gateways = %d, want 2", len(snap.Gateways))
	}
	byID := map[string]GatewayStatus{}
	for _, g := range snap.Gateways {
		byID[g.ID] = g
	}
	if byID["gateway-a"].Status != StatusDown {
		t.Errorf("gateway-a status = %q, want down", byID["gateway-a"].Status)
	}
	if byID["gateway-b"].Status != StatusMisconfigured || byID["gateway-b"].Reason != "missing key file" {
		t.Errorf("gateway-b = %+v, want misconfigured with reason", byID["gateway-b"])
	}
}

func TestSelectSaturation(t *testing.T) {
	a := testGateway("gateway-a")
	limit := 1
	a.MaxInflight = &limit
	b := testGateway("gateway-b")
	b.MaxInflight = &limit
	cfg := testCfg([]config.Gateway{a, b},
		testAlias("smart", "priority", "gateway-a/m", "gateway-b/m"))
	r, _, _, _ := newTestRouter(t, cfg)

	r.InflightStart(offKey, "gateway-a/m")
	d, err := r.Select("smart", offKey)
	if err != nil || d.Gateway != "gateway-b" {
		t.Fatalf("saturated gateway-a: decision = %+v err = %v, want gateway-b", d, err)
	}
	r.InflightDone(offKey, "gateway-a/m")
	d, err = r.Select("smart", offKey)
	if err != nil || d.Gateway != "gateway-a" {
		t.Fatalf("released gateway-a: decision = %+v err = %v, want gateway-a", d, err)
	}

	r.InflightStart(offKey, "gateway-a/m")
	r.InflightStart(offKey, "gateway-b/m")
	if _, err := r.Select("smart", offKey); !errors.Is(err, ErrSaturated) {
		t.Fatalf("all saturated: err = %v, want ErrSaturated", err)
	}
}

func TestSelectExternalKillSwitch(t *testing.T) {
	ext := testGateway("gateway-ext")
	ext.External = true
	cfg := testCfg([]config.Gateway{ext, testGateway("gateway-a")},
		testAlias("smart", "priority", "gateway-ext/m", "gateway-a/m"))
	r, _, _, _ := newTestRouter(t, cfg)

	d, err := r.Select("smart", offKey)
	if err != nil || d.Gateway != "gateway-ext" {
		t.Fatalf("kill-switch on: decision = %+v err = %v, want gateway-ext", d, err)
	}

	cfg.Policy.ExternalEnabled = false
	d, err = r.Select("smart", offKey)
	if err != nil || d.Gateway != "gateway-a" {
		t.Fatalf("kill-switch off: decision = %+v err = %v, want gateway-a", d, err)
	}
}

func TestSelectBudgetsFallback(t *testing.T) {
	cfg := testCfg([]config.Gateway{testGateway("gateway-a"), testGateway("gateway-b")},
		testAlias("smart", "priority", "gateway-a/m", "gateway-b/m"))
	r, _, _, budgets := newTestRouter(t, cfg)
	budgets.exhaust("gateway-a")

	// on_exhausted defaults to "fallback": the exhausted gateway is
	// skipped, the request lands on the next eligible element.
	d, err := r.Select("smart", offKey)
	if err != nil || d.Gateway != "gateway-b" {
		t.Fatalf("fallback: decision = %+v err = %v, want gateway-b", d, err)
	}

	// Fallback policy with nothing left: no eligible variant → saturated.
	cfg.Aliases[0].Chain = []string{"gateway-a/m"}
	if _, err := r.Select("smart", offKey); !errors.Is(err, ErrSaturated) {
		t.Fatalf("fallback with only exhausted: err = %v, want ErrSaturated", err)
	}
}

func TestSelectBudgetsReject(t *testing.T) {
	cfg := testCfg([]config.Gateway{testGateway("gateway-a"), testGateway("gateway-b")},
		testAlias("smart", "priority", "gateway-a/m", "gateway-b/m"))
	cfg.Policy.OnExhausted = "reject"
	r, _, _, budgets := newTestRouter(t, cfg)
	budgets.exhaust("gateway-a")

	// An eligible fallback exists → the fallback is used.
	d, err := r.Select("smart", offKey)
	if err != nil || d.Gateway != "gateway-b" {
		t.Fatalf("reject with fallback: decision = %+v err = %v, want gateway-b", d, err)
	}

	// No eligible fallback → ErrBudgetExhausted.
	cfg.Aliases[0].Chain = []string{"gateway-a/m"}
	if _, err := r.Select("smart", offKey); !errors.Is(err, ErrBudgetExhausted) {
		t.Fatalf("reject without fallback: err = %v, want ErrBudgetExhausted", err)
	}
}

func TestSelectAllowClasses(t *testing.T) {
	a := testGateway("gateway-a")
	a.AllowClasses = []string{"scout"}
	cfg := testCfg([]config.Gateway{a, testGateway("gateway-b")},
		testAlias("smart", "priority", "gateway-a/m", "gateway-b/m"))
	r, _, _, _ := newTestRouter(t, cfg)

	// The class reaches admission through NoteResolvedClass — the
	// canonical channel, whatever resolver produced the class.
	key := testKey("allow-scout")
	r.NoteResolvedClass(key, "scout")
	d, err := r.Select("smart", key)
	if err != nil || d.Gateway != "gateway-a" {
		t.Fatalf("class scout: decision = %+v err = %v, want gateway-a", d, err)
	}

	// A different class skips gateway-a.
	key = testKey("allow-builder")
	r.NoteResolvedClass(key, "builder")
	d, err = r.Select("smart", key)
	if err != nil || d.Gateway != "gateway-b" {
		t.Fatalf("class builder: decision = %+v err = %v, want gateway-b", d, err)
	}

	// No resolved class bypasses the check (§7.4).
	d, err = r.Select("smart", testKey("no-class"))
	if err != nil || d.Gateway != "gateway-a" {
		t.Fatalf("no class: decision = %+v err = %v, want gateway-a (bypass)", d, err)
	}

	// An empty class clears a stashed one (bypass again).
	key = testKey("allow-cleared")
	r.NoteResolvedClass(key, "ghost")
	r.NoteResolvedClass(key, "")
	d, err = r.Select("smart", key)
	if err != nil || d.Gateway != "gateway-a" {
		t.Fatalf("cleared class: decision = %+v err = %v, want gateway-a (bypass)", d, err)
	}

	// The policy-level list applies when the gateway sets none; the
	// per-gateway list overrides it.
	cfg.Policy.AllowClasses = map[string][]string{"gateway-b": {"builder"}}
	key = testKey("allow-policy")
	r.NoteResolvedClass(key, "scout")
	d, err = r.Select("smart", key)
	if err != nil || d.Gateway != "gateway-a" {
		t.Fatalf("scout with policy list: decision = %+v err = %v, want gateway-a", d, err)
	}
	key = testKey("allow-policy-ghost")
	r.NoteResolvedClass(key, "ghost")
	if _, err := r.Select("smart", key); !errors.Is(err, ErrSaturated) {
		t.Fatalf("unallowed class ghost: err = %v, want ErrSaturated", err)
	}
}

// TestNoteResolvedClassResolverAgnostic asserts the canonical class
// channel: a class produced by the token_class resolver reaches
// admission exactly like a header-resolved one (the router never reads
// request headers for admission), and a class carried only in the
// header never stashes.
func TestNoteResolvedClassResolverAgnostic(t *testing.T) {
	a := testGateway("gateway-a")
	a.AllowClasses = []string{"scout"}
	cfg := testCfg([]config.Gateway{a, testGateway("gateway-b")},
		testAlias("smart", "priority", "gateway-a/m", "gateway-b/m"),
		testAlias("balanced", "priority", "gateway-a/m"))
	cfg.AgentRouting.Resolvers = []string{"token_class"}
	cfg.AgentRouting.ClassDefaultAlias = map[string]string{"builder": "balanced"}
	r, _, _, _ := newTestRouter(t, cfg)

	// The token resolver produces the class ...
	_, class := r.Resolve("whatever", http.Header{}, "", "builder")
	if class != "builder" {
		t.Fatalf("Resolve token_class = %q, want builder", class)
	}
	// ... the proxy hands it to the session ...
	key := testKey("token-class")
	r.NoteResolvedClass(key, class)
	// ... and admission skips the gateway that does not allow it.
	d, err := r.Select("smart", key)
	if err != nil || d.Gateway != "gateway-b" {
		t.Fatalf("token class: decision = %+v err = %v, want gateway-b", d, err)
	}

	// A header-only class never stashes: SessionKey is not a class
	// channel (the header is a resolver input only).
	hdr := http.Header{}
	hdr.Set("X-Hub-Agent-Class", "scout")
	key2 := r.SessionKey("smart", hdr, "", []DialogMessage{{Role: "user", Text: "q"}})
	d, err = r.Select("smart", key2)
	if err != nil || d.Gateway != "gateway-a" {
		t.Fatalf("header-only class must not admit: %+v err = %v, want gateway-a (bypass)", d, err)
	}
}

// TestSessionsReportAgentClass asserts §7.4 «carried on the session»:
// Sessions() reports the stashed class in SessionInfo.AgentClass.
func TestSessionsReportAgentClass(t *testing.T) {
	cfg := testCfg([]config.Gateway{testGateway("gateway-a")},
		testAlias("smart", "priority", "gateway-a/m"))
	r, _, _, _ := newTestRouter(t, cfg)

	key := testKey("class-report")
	r.NoteResolvedClass(key, "scout")
	d, err := r.Select("smart", key)
	if err != nil {
		t.Fatal(err)
	}
	r.NoteRequest(key, d.Variant, 5)

	rows := r.Sessions(0)
	if len(rows) != 1 || rows[0].AgentClass != "scout" {
		t.Fatalf("sessions = %+v, want AgentClass scout", rows)
	}

	// Clearing the class clears the reported value.
	r.NoteResolvedClass(key, "")
	rows = r.Sessions(0)
	if len(rows) != 1 || rows[0].AgentClass != "" {
		t.Fatalf("after clear: sessions = %+v, want empty AgentClass", rows)
	}
}

func TestSelectPinAffinity(t *testing.T) {
	cfg := testCfg([]config.Gateway{testGateway("gateway-a"), testGateway("gateway-b")},
		testAlias("smart", "priority", "gateway-a/m", "gateway-b/m"))
	r, _, _, _ := newTestRouter(t, cfg)

	key := testKey("pin-1")
	d, err := r.Select("smart", key)
	if err != nil || d.Gateway != "gateway-a" {
		t.Fatalf("first selection: decision = %+v err = %v, want gateway-a", d, err)
	}
	// The second request with the same key follows the pin.
	d, err = r.Select("smart", key)
	if err != nil || d.Gateway != "gateway-a" || d.Reason != "affinity" {
		t.Fatalf("pinned selection: decision = %+v err = %v, want gateway-a/affinity", d, err)
	}

	// An unhealthy pin is dropped: the request rebalances.
	r.ReportProbe("gateway-a", "m", false, 0)
	r.ReportProbe("gateway-a", "m", false, 0)
	d, err = r.Select("smart", key)
	if err != nil || d.Gateway != "gateway-b" || d.Reason != "strategy:priority" {
		t.Fatalf("dead pin: decision = %+v err = %v, want gateway-b/strategy:priority", d, err)
	}

	// Recovery does NOT pull the session back: the pin lives on gateway-b.
	r.ReportProbe("gateway-a", "m", true, 1)
	r.ReportProbe("gateway-a", "m", true, 1)
	d, err = r.Select("smart", key)
	if err != nil || d.Gateway != "gateway-b" || d.Reason != "affinity" {
		t.Fatalf("recovered primary: decision = %+v err = %v, want gateway-b/affinity (pin lives)", d, err)
	}
}

func TestFailoverMovesPin(t *testing.T) {
	cfg := testCfg([]config.Gateway{testGateway("gateway-a"), testGateway("gateway-b")},
		testAlias("smart", "priority", "gateway-a/m", "gateway-b/m"))
	r, _, _, _ := newTestRouter(t, cfg)

	key := testKey("fo-1")
	d1, err := r.Select("smart", key)
	if err != nil || d1.Gateway != "gateway-a" {
		t.Fatalf("first selection: %+v err = %v", d1, err)
	}
	d2, err := r.Failover("smart", key, d1, "network error")
	if err != nil {
		t.Fatal(err)
	}
	if d2.Gateway != "gateway-b" || d2.Reason != "failover" || d2.FailoverFrom != "gateway-a/m" {
		t.Fatalf("failover decision = %+v, want gateway-b/failover/from gateway-a/m", d2)
	}
	r.NoteRequest(key, d2.Variant, 10)

	// The pin moved to the actual executor.
	d3, err := r.Select("smart", key)
	if err != nil || d3.Gateway != "gateway-b" || d3.Reason != "affinity" {
		t.Fatalf("after failover: decision = %+v err = %v, want gateway-b/affinity", d3, err)
	}

	routes := r.Routes()
	if len(routes) != 1 || routes[0].Alias != "smart" || routes[0].Gateway != "gateway-b" {
		t.Fatalf("routes = %+v, want one smart route on gateway-b", routes)
	}
}

func TestFailoverAccumulatesExclusions(t *testing.T) {
	cfg := testCfg([]config.Gateway{
		testGateway("gateway-a"), testGateway("gateway-b"), testGateway("gateway-c"),
	}, testAlias("smart", "priority", "gateway-a/m", "gateway-b/m", "gateway-c/m"))
	r, _, _, _ := newTestRouter(t, cfg)

	key := testKey("fo-2")
	d, err := r.Select("smart", key)
	if err != nil || d.Gateway != "gateway-a" {
		t.Fatalf("first selection: %+v err = %v", d, err)
	}
	d, err = r.Failover("smart", key, d, "status 500")
	if err != nil || d.Gateway != "gateway-b" {
		t.Fatalf("failover 1: %+v err = %v, want gateway-b", d, err)
	}
	// The second failover must not return the first failed variant.
	d, err = r.Failover("smart", key, d, "network error")
	if err != nil || d.Gateway != "gateway-c" {
		t.Fatalf("failover 2: %+v err = %v, want gateway-c", d, err)
	}
	// Every variant failed for this request.
	if _, err := r.Failover("smart", key, d, "network error"); !errors.Is(err, ErrSaturated) {
		t.Fatalf("failover 3: err = %v, want ErrSaturated", err)
	}

	// A new request for the same key starts with a fresh ledger: the
	// pin (moved to gateway-c during the failed request) is followed,
	// and a failover from it no longer excludes the stale variants —
	// priority among {a, b} picks a.
	d, err = r.Select("smart", key)
	if err != nil || d.Gateway != "gateway-c" || d.Reason != "affinity" {
		t.Fatalf("fresh request: decision = %+v err = %v, want gateway-c/affinity (pin moved)", d, err)
	}
	d, err = r.Failover("smart", key, d, "status 500")
	if err != nil || d.Gateway != "gateway-a" {
		t.Fatalf("failover with a fresh ledger: %+v err = %v, want gateway-a", d, err)
	}
}

func TestInflightCountersAndLoadRows(t *testing.T) {
	cfg := testCfg([]config.Gateway{testGateway("gateway-a"), testGateway("gateway-b")},
		testAlias("smart", "priority", "gateway-a/m1", "gateway-a/m2", "gateway-b/m1"))
	r, _, _, _ := newTestRouter(t, cfg)

	k1, k2 := testKey("inflight-1"), testKey("inflight-2")

	// The same key with two overlapping requests on gateway-a/m1:
	// Inflight counts requests, ActiveSessions counts distinct
	// sessions (§9.2) — one here.
	r.InflightStart(k1, "gateway-a/m1")
	r.InflightStart(k1, "gateway-a/m1")
	r.InflightStart(k2, "gateway-b/m1")

	rows := func() map[string]usage.LoadRow {
		out := map[string]usage.LoadRow{}
		for _, row := range r.LoadRows() {
			out[row.Model] = row
		}
		return out
	}

	got := rows()
	if got["gateway-a/m1"].Inflight != 2 || got["gateway-a/m1"].ActiveSessions != 1 {
		t.Errorf("gateway-a/m1 row = %+v, want inflight 2 / active sessions 1 (one key, two requests)", got["gateway-a/m1"])
	}
	if got["gateway-b/m1"].Inflight != 1 || got["gateway-b/m1"].ActiveSessions != 1 {
		t.Errorf("gateway-b/m1 row = %+v, want 1/1", got["gateway-b/m1"])
	}
	if got["gateway-a/m2"].Inflight != 0 || got["gateway-a/m2"].ActiveSessions != 0 {
		t.Errorf("gateway-a/m2 row = %+v, want zeros (known model, idle)", got["gateway-a/m2"])
	}

	// A second distinct session joins gateway-a/m1: two active
	// sessions there.
	r.InflightStart(k2, "gateway-a/m1")
	got = rows()
	if got["gateway-a/m1"].Inflight != 3 || got["gateway-a/m1"].ActiveSessions != 2 {
		t.Errorf("gateway-a/m1 row = %+v, want inflight 3 / active sessions 2", got["gateway-a/m1"])
	}

	// An affinity-off request has no session identity: it counts in
	// the in-flight counters only.
	r.InflightStart(offKey, "gateway-a/m2")
	got = rows()
	if got["gateway-a/m2"].Inflight != 1 || got["gateway-a/m2"].ActiveSessions != 0 {
		t.Errorf("gateway-a/m2 off-key row = %+v, want inflight 1 / active sessions 0", got["gateway-a/m2"])
	}

	snap := r.Snapshot()
	gwInflight := map[string]int64{}
	for _, g := range snap.Gateways {
		gwInflight[g.ID] = g.Inflight
	}
	if gwInflight["gateway-a"] != 4 || gwInflight["gateway-b"] != 1 {
		t.Errorf("snapshot inflight = %+v, want a=4 b=1", gwInflight)
	}
	models := map[string]ModelStatus{}
	for _, m := range snap.Models {
		models[m.ID] = m
	}
	if models["gateway-a/m1"].Inflight != 3 || models["gateway-a/m1"].ActiveSessions != 2 {
		t.Errorf("snapshot gateway-a/m1 = %+v, want inflight 3 / active sessions 2", models["gateway-a/m1"])
	}

	// InflightDone decrements both the request and the session
	// counters; the floor keeps everything at zero.
	r.InflightDone(k1, "gateway-a/m1")
	r.InflightDone(k1, "gateway-a/m1")
	r.InflightDone(k1, "gateway-a/m1") // extra done: floor, no session leak
	r.InflightDone(k2, "gateway-a/m1")
	r.InflightDone(offKey, "gateway-a/m2")
	r.InflightDone(k2, "gateway-b/m1")
	for _, row := range r.LoadRows() {
		if row.Inflight != 0 || row.ActiveSessions != 0 {
			t.Errorf("after done: %s row = %+v, want zeros", row.Model, row)
		}
	}
	snap = r.Snapshot()
	for _, m := range snap.Models {
		if m.Inflight != 0 || m.ActiveSessions != 0 {
			t.Errorf("after done: snapshot %s = %+v, want zeros", m.ID, m)
		}
	}
}

func TestSwitchEventsCap(t *testing.T) {
	cfg := testCfg([]config.Gateway{testGateway("gateway-a"), testGateway("gateway-b")},
		testAlias("smart", "round_robin", "gateway-a/m", "gateway-b/m"))
	r, _, pub, _ := newTestRouter(t, cfg)

	// Every RR pick changes the variant (a, b, a, …), so every pick
	// publishes one SwitchEvent; the router listing keeps the last 100.
	for i := 0; i < 250; i++ {
		if _, err := r.Select("smart", offKey); err != nil {
			t.Fatal(err)
		}
	}
	if got := len(r.Switches()); got != 100 {
		t.Fatalf("Switches() = %d events, want 100 (capped)", got)
	}
	if got := len(pub.switchEvents()); got != 250 {
		t.Fatalf("published SwitchEvents = %d, want 250 (the cap is the listing's)", got)
	}
	evs := r.Switches()
	// Chronological order, most recent last: the listing kept events
	// 151–250; event 151 is selection 151 (odd → gateway-a, previous
	// variant gateway-b), and selection 250 (even) lands on
	// gateway-b.
	if evs[0].From != "gateway-b/m" || evs[0].To != "gateway-a/m" ||
		evs[len(evs)-1].From != "gateway-a/m" || evs[len(evs)-1].To != "gateway-b/m" {
		t.Fatalf("first/last = %+v / %+v, want b→a … a→b", evs[0], evs[len(evs)-1])
	}
	for i := 1; i < len(evs); i++ {
		if evs[i].TS < evs[i-1].TS {
			t.Fatal("switch events must be chronological")
		}
	}
}

func TestPrimaryGatewayAffectsNewPinsOnly(t *testing.T) {
	primary := "gateway-b"
	cfg := testCfg([]config.Gateway{testGateway("gateway-a"), testGateway("gateway-b")},
		testAlias("smart", "priority", "gateway-a/m", "gateway-b/m"))
	r, _, _, _ := newTestRouter(t, cfg)

	// No primary: a new pin goes to the first eligible (chain order).
	key1 := testKey("primary-1")
	d, err := r.Select("smart", key1)
	if err != nil || d.Gateway != "gateway-a" {
		t.Fatalf("without primary: %+v err = %v, want gateway-a", d, err)
	}

	// With a primary set, NEW pins prefer it over the chain order.
	cfg.Aliases[0].PrimaryGateway = &primary
	key2 := testKey("primary-2")
	d, err = r.Select("smart", key2)
	if err != nil || d.Gateway != "gateway-b" {
		t.Fatalf("with primary: %+v err = %v, want gateway-b", d, err)
	}

	// An EXISTING pin (key1, pinned to gateway-a before the primary
	// was set) is untouched — affinity beats the primary preference.
	d, err = r.Select("smart", key1)
	if err != nil || d.Gateway != "gateway-a" || d.Reason != "affinity" {
		t.Fatalf("existing pin: %+v err = %v, want gateway-a/affinity", d, err)
	}

	// An unhealthy primary falls back to the strategy.
	r.ReportProbe("gateway-b", "m", false, 0)
	r.ReportProbe("gateway-b", "m", false, 0)
	key3 := testKey("primary-3")
	d, err = r.Select("smart", key3)
	if err != nil || d.Gateway != "gateway-a" {
		t.Fatalf("dead primary: %+v err = %v, want gateway-a", d, err)
	}
}
