package probes

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"llm-hub/internal/config"
	"llm-hub/internal/events"
	"llm-hub/internal/router"
	"llm-hub/internal/upstream"
	"llm-hub/internal/usage"
)

// usageBody50 is a chat completion response whose usage spends 50 tokens
// (40 prompt + 10 completion) — the spend unit of the budget tests.
const usageBody50 = `{"id":"chatcmpl-x","usage":{"prompt_tokens":40,"completion_tokens":10}}`

// fakeSource is a config.Source stub for tests.
type fakeSource struct {
	mu  sync.Mutex
	cfg *config.Config
}

func (f *fakeSource) Snapshot() *config.Config {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.cfg
}

// testGateway builds an enabled openai gateway entry (§5.2 conventions:
// gateway-a / local-rig ids only).
func testGateway(id, baseURL string) config.Gateway {
	return config.Gateway{
		ID:       id,
		Name:     id,
		Kind:     "openai",
		BaseURL:  baseURL,
		Enabled:  true,
		TimeoutS: 5,
		Weight:   1,
	}
}

// testConfig builds the test configuration: the given gateways and a
// health block with a 20 ms probe interval and the given daily cap.
func testConfig(gws []config.Gateway, dailyCap int64) *config.Config {
	return &config.Config{
		Gateways: gws,
		Health: config.Health{
			ProbesEnabled:      true,
			ProbeIntervalS:     0.02,
			ProbeMaxTokens:     16,
			ProbeDailyTokenCap: dailyCap,
			FailThreshold:      2,
			RecoverThreshold:   2,
		},
	}
}

// fakeHealth records the HealthReporter calls. It also implements the
// Q33 ReportSpeed feed, so the scheduler's structural assertion finds it
// in production shape.
type fakeHealth struct {
	mu     sync.Mutex
	probes []probeCall
	speeds []speedCall
}

// probeCall is one recorded ReportProbe call.
type probeCall struct {
	GatewayID string
	Model     string
	OK        bool
	LatencyMs float64
}

// speedCall is one recorded ReportSpeed call.
type speedCall struct {
	GatewayID string
	TokS      float64
}

var _ router.HealthReporter = (*fakeHealth)(nil)

func (f *fakeHealth) ReportProbe(gatewayID string, model string, ok bool, latencyMs float64) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.probes = append(f.probes, probeCall{
		GatewayID: gatewayID, Model: model, OK: ok, LatencyMs: latencyMs,
	})
}

func (f *fakeHealth) ReportRealRequest(string, int, bool) {}

func (f *fakeHealth) ReportMisconfigured(string, string) {}

func (f *fakeHealth) ReportSpeed(gatewayID string, tokS float64) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.speeds = append(f.speeds, speedCall{GatewayID: gatewayID, TokS: tokS})
}

// snapshot returns copies of the recorded calls.
func (f *fakeHealth) snapshot() ([]probeCall, []speedCall) {
	f.mu.Lock()
	defer f.mu.Unlock()
	probes := append([]probeCall(nil), f.probes...)
	speeds := append([]speedCall(nil), f.speeds...)
	return probes, speeds
}

// plainHealth implements HealthReporter WITHOUT the Q33 ReportSpeed
// method: the scheduler's structural assertion must skip the speed feed
// then.
type plainHealth struct {
	mu    sync.Mutex
	count int
}

var _ router.HealthReporter = (*plainHealth)(nil)

func (p *plainHealth) ReportProbe(string, string, bool, float64) {
	p.mu.Lock()
	p.count++
	p.mu.Unlock()
}

func (p *plainHealth) ReportRealRequest(string, int, bool) {}

func (p *plainHealth) ReportMisconfigured(string, string) {}

func (p *plainHealth) probeCount() int {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.count
}

// fakeGateway is a fake OpenAI-compatible gateway for tests: it serves
// GET /v1/models, POST /v1/chat/completions (recording every body and
// arrival time) and GET /api/state for rig gateways.
type fakeGateway struct {
	server *httptest.Server

	modelsJSON string // pre-marshalled /v1/models payload
	chatBody   string // raw chat response body
	stateBody  string // raw nested rig-web /api/state body

	mu        sync.Mutex
	chatCode  int // chat status code; default 200
	stateCode int // /api/state status code; default 200
	bodies    []string
	arrivals  []time.Time
	modelHits atomic.Int32
	chatHits  atomic.Int32
	stateHits atomic.Int32
}

func newFakeGateway(t *testing.T, models []string, chatBody string) *fakeGateway {
	t.Helper()
	items := make([]map[string]any, 0, len(models))
	for _, m := range models {
		items = append(items, map[string]any{"id": m})
	}
	encoded, err := json.Marshal(map[string]any{"data": items})
	if err != nil {
		t.Fatalf("marshal models payload: %v", err)
	}
	g := &fakeGateway{
		modelsJSON: string(encoded),
		chatBody:   chatBody,
		stateBody:  `{"strata":{"engine":{"up":true,"state":"loading","model_id":""}}}`,
		chatCode:   200,
		stateCode:  200,
	}
	g.server = httptest.NewServer(http.HandlerFunc(g.handle))
	t.Cleanup(g.server.Close)
	return g
}

func (g *fakeGateway) handle(w http.ResponseWriter, r *http.Request) {
	switch r.URL.Path {
	case "/v1/models":
		g.modelHits.Add(1)
		w.Header().Set("Content-Type", "application/json")
		fmt.Fprint(w, g.modelsJSON)
	case "/v1/chat/completions":
		body, _ := io.ReadAll(io.LimitReader(r.Body, 1<<20))
		g.mu.Lock()
		g.bodies = append(g.bodies, string(body))
		g.arrivals = append(g.arrivals, time.Now())
		chatCode, chatBody := g.chatCode, g.chatBody
		g.mu.Unlock()
		g.chatHits.Add(1)
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(chatCode)
		fmt.Fprint(w, chatBody)
	case "/api/state":
		g.mu.Lock()
		stateCode, stateBody := g.stateCode, g.stateBody
		g.mu.Unlock()
		g.stateHits.Add(1)
		w.WriteHeader(stateCode)
		fmt.Fprint(w, stateBody)
	default:
		http.NotFound(w, r)
	}
}

// setChatCode overrides the chat response status code.
func (g *fakeGateway) setChatCode(code int) {
	g.mu.Lock()
	g.chatCode = code
	g.mu.Unlock()
}

// setState overrides the /api/state response.
func (g *fakeGateway) setState(body string, code int) {
	g.mu.Lock()
	g.stateBody, g.stateCode = body, code
	g.mu.Unlock()
}

// chatBodies returns copies of the recorded chat request bodies.
func (g *fakeGateway) chatBodies() []string {
	g.mu.Lock()
	defer g.mu.Unlock()
	return append([]string(nil), g.bodies...)
}

// chatArrivals returns copies of the recorded chat arrival times.
func (g *fakeGateway) chatArrivals() []time.Time {
	g.mu.Lock()
	defer g.mu.Unlock()
	return append([]time.Time(nil), g.arrivals...)
}

// newTestJournal opens a real temp-file journal over the config. The
// fence pins *usage.Journal (no interface seam), so the budget and the
// records are exercised through the real implementation, like the usage
// package's own tests.
func newTestJournal(t *testing.T, cfg *config.Config) *usage.Journal {
	t.Helper()
	dbPath := filepath.Join(t.TempDir(), "usage.db")
	j, err := usage.Open(dbPath, &fakeSource{cfg: cfg})
	if err != nil {
		t.Fatalf("usage.Open: %v", err)
	}
	t.Cleanup(func() { j.Close() })
	return j
}

// newManagerDiscovery builds the client manager and a discovery over the
// config; warm refreshes the discovery once (§8.1), so the cache holds
// the gateways' models.
func newManagerDiscovery(t *testing.T, cfg *config.Config, warm bool) (*upstream.Manager, *upstream.Discovery) {
	t.Helper()
	m := upstream.NewManager()
	m.Apply(cfg.Gateways, nil)
	d := upstream.NewDiscovery(m, &fakeSource{cfg: cfg}, time.Hour)
	if warm {
		d.Refresh(context.Background())
	}
	return m, d
}

// nopPublisher returns the batch-0 stub publisher. The scheduler holds
// it but never calls it (§17.8 has no probe-specific event).
func nopPublisher() events.Publisher {
	return events.NewHub(8).Publisher()
}

// wantBody builds the expected §17.8 probe body of a model.
func wantBody(model string) string {
	return `{"model":"` + model + `","max_tokens":16,"messages":[{"role":"user","content":"ping"}]}`
}

// waitForProbeRequests polls the journal until at least want source=probe
// rows are visible through the include_probes stats path (the record
// worker is async; the usage package's tests poll the same way).
func waitForProbeRequests(t *testing.T, j *usage.Journal, want int64) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for {
		res, err := j.Stats(usage.StatsQuery{Window: "today", IncludeProbes: true})
		if err != nil {
			t.Fatalf("Stats: %v", err)
		}
		if res.Totals.Requests >= want {
			return
		}
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for probe records: have %d, want %d",
				res.Totals.Requests, want)
		}
		time.Sleep(10 * time.Millisecond)
	}
}

// assertNoSideEffects checks that a TestGateway call touched neither the
// health state nor the journal: no health reports, the daily budget
// unchanged, and no journal record (the record worker flushes within
// milliseconds; the window is generous).
func assertNoSideEffects(t *testing.T, h *fakeHealth, j *usage.Journal, wantBudget int64) {
	t.Helper()
	probes, _ := h.snapshot()
	if len(probes) != 0 {
		t.Errorf("health reports = %d, want 0", len(probes))
	}
	if left := j.ProbeBudgetLeft(); left != wantBudget {
		t.Errorf("ProbeBudgetLeft = %d, want %d (unchanged)", left, wantBudget)
	}
	time.Sleep(150 * time.Millisecond)
	res, err := j.Stats(usage.StatsQuery{Window: "today", IncludeProbes: true})
	if err != nil {
		t.Fatalf("Stats: %v", err)
	}
	if res.Totals.Requests != 0 {
		t.Errorf("probe records = %d, want 0", res.Totals.Requests)
	}
}

// TestStaggerOffsets checks the §8.2 stagger contract directly: the
// offsets are distinct, strictly increasing, inside the interval, and
// exactly i×interval/N.
func TestStaggerOffsets(t *testing.T) {
	interval := 60 * time.Second
	n := 5
	offs := staggerOffsets(interval, n)
	if len(offs) != n {
		t.Fatalf("staggerOffsets returned %d offsets, want %d", len(offs), n)
	}
	seen := make(map[time.Duration]bool, n)
	for i, off := range offs {
		if off < 0 || off >= interval {
			t.Errorf("offset[%d] = %v, want inside [0, %v)", i, off, interval)
		}
		if seen[off] {
			t.Errorf("offset[%d] = %v duplicates an earlier offset", i, off)
		}
		seen[off] = true
		if i > 0 && off <= offs[i-1] {
			t.Errorf("offset[%d] = %v does not follow offset[%d] = %v",
				i, off, i-1, offs[i-1])
		}
		want := time.Duration(float64(interval) * float64(i) / float64(n))
		if off != want {
			t.Errorf("offset[%d] = %v, want %v", i, off, want)
		}
	}
	// A single model probes at the cycle start; the last of n probes
	// still lands strictly inside the interval (no burst, no overrun).
	if one := staggerOffsets(interval, 1); len(one) != 1 || one[0] != 0 {
		t.Errorf("staggerOffsets(interval, 1) = %v, want [0]", one)
	}
	if last := offs[n-1]; last >= interval {
		t.Errorf("last offset %v reached the interval end", last)
	}
}

// TestCycleProbesEveryModelOnce checks the core cycle contract (§8.2,
// §17.8 step 2): every model of the enabled gateway receives exactly the
// minimal probe body per cycle, health receives one report per attempt,
// the token spend reaches the daily budget, and the attempts land in the
// journal as source=probe records. The cycles are driven synchronously
// through runCycle — the same function Start calls. Cancelling a
// background Start on a wall-clock sleep cannot be deterministic: a
// cancel landing while a staggered probe is in flight aborts its
// client.Chat, and the aborted attempt is still reported (§8.3: one
// report per attempt) while spending no budget, breaking the happy-path
// assertions below. The Start loop itself is covered by
// TestStartStopLifecycle; the background stagger timing by
// TestCycleStaggerSpacing.
func TestCycleProbesEveryModelOnce(t *testing.T) {
	gw := newFakeGateway(t, []string{"model-a", "model-b"}, usageBody50)
	cfg := testConfig([]config.Gateway{testGateway("gateway-a", gw.server.URL+"/v1")}, 20000)
	src := &fakeSource{cfg: cfg}
	m, d := newManagerDiscovery(t, cfg, true)
	h := &fakeHealth{}
	j := newTestJournal(t, cfg)
	s := New(src, m, d, h, j, nopPublisher())

	// Two full cycles at the 20 ms test interval, driven synchronously:
	// each cycle probes every model exactly once, in config order.
	s.runCycle(context.Background(), 20*time.Millisecond)
	// Drain the journal worker between the cycles: its record batch is a
	// write transaction, and a spend transaction whose read lands before
	// the worker's commit is refused with SQLITE_BUSY afterwards (WAL
	// stale snapshot — the busy timeout does not apply to it), which
	// would silently drop the spend. Once both records are visible the
	// worker holds nothing, so the next cycle's spends cannot contend.
	waitForProbeRequests(t, j, 2)
	s.runCycle(context.Background(), 20*time.Millisecond)

	probes, _ := h.snapshot()
	want := []string{"model-a", "model-b", "model-a", "model-b"}
	if len(probes) != len(want) {
		t.Fatalf("health reports = %d (%+v), want %d (one per model per cycle)",
			len(probes), probes, len(want))
	}
	for i, p := range probes {
		if p.Model != want[i] {
			t.Errorf("report %d for model %q, want %q (exactly once per cycle, in config order)",
				i, p.Model, want[i])
		}
		if p.GatewayID != "gateway-a" {
			t.Errorf("probe reported for gateway %q, want gateway-a", p.GatewayID)
		}
		if !p.OK {
			t.Errorf("probe of %s reported failure, want success", p.Model)
		}
		if p.LatencyMs <= 0 {
			t.Errorf("probe latency = %v, want > 0", p.LatencyMs)
		}
	}
	bodies := gw.chatBodies()
	if len(bodies) != len(probes) {
		t.Errorf("chat requests = %d, health reports = %d, want equal",
			len(bodies), len(probes))
	}
	for _, body := range bodies {
		if body != wantBody("model-a") && body != wantBody("model-b") {
			t.Errorf("unexpected probe body: %s", body)
		}
	}
	// Every attempt spent its usage tokens against the daily cap:
	// 40 + 10 per probe, counted exactly once.
	if left := j.ProbeBudgetLeft(); left != 20000-50*int64(len(probes)) {
		t.Errorf("ProbeBudgetLeft = %d, want %d", left, 20000-50*int64(len(probes)))
	}
	// The attempts landed as source=probe records; their exclusion from
	// the user totals is asserted in TestProbeRecordsNeverEnterUserTotals.
	waitForProbeRequests(t, j, int64(len(probes)))
}

// TestProbeBudgetExhaustedStopsProbesForTheDay checks §8.2 step 3: with
// the daily budget already at zero, no probe is sent and no health report
// made — the scheduler waits for the next local day instead.
func TestProbeBudgetExhaustedStopsProbesForTheDay(t *testing.T) {
	gw := newFakeGateway(t, []string{"model-a"}, usageBody50)
	cfg := testConfig([]config.Gateway{testGateway("gateway-a", gw.server.URL+"/v1")}, 50)
	src := &fakeSource{cfg: cfg}
	m, d := newManagerDiscovery(t, cfg, true)
	h := &fakeHealth{}
	j := newTestJournal(t, cfg)
	j.SpendProbeTokens(50) // exhaust the cap before the first cycle
	if left := j.ProbeBudgetLeft(); left != 0 {
		t.Fatalf("budget after exhausting spend = %d, want 0", left)
	}
	s := New(src, m, d, h, j, nopPublisher())

	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { s.Start(ctx); close(done) }()
	time.Sleep(120 * time.Millisecond) // several cycles
	cancel()
	<-done

	if got := gw.chatHits.Load(); got != 0 {
		t.Errorf("chat requests = %d, want 0 while the budget is exhausted", got)
	}
	probes, _ := h.snapshot()
	if len(probes) != 0 {
		t.Errorf("health reports = %d, want 0", len(probes))
	}
}

// TestProbeBudgetStopsCycleMidway checks the budget check before EVERY
// probe: with the cap set to exactly one probe's spend, the first model
// probes and the second never does — the cycle waits for the next local
// day instead of bursting through the rest.
func TestProbeBudgetStopsCycleMidway(t *testing.T) {
	gw := newFakeGateway(t, []string{"model-a", "model-b"}, usageBody50)
	cfg := testConfig([]config.Gateway{testGateway("gateway-a", gw.server.URL+"/v1")}, 50)
	src := &fakeSource{cfg: cfg}
	m, d := newManagerDiscovery(t, cfg, true)
	h := &fakeHealth{}
	j := newTestJournal(t, cfg)
	s := New(src, m, d, h, j, nopPublisher())

	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { s.Start(ctx); close(done) }()
	time.Sleep(120 * time.Millisecond)
	cancel()
	<-done

	if got := gw.chatHits.Load(); got != 1 {
		t.Fatalf("chat requests = %d, want 1 (the cap stops the cycle after the first probe)", got)
	}
	bodies := gw.chatBodies()
	if len(bodies) != 1 || bodies[0] != wantBody("model-a") {
		t.Errorf("chat bodies = %v, want exactly the model-a probe body", bodies)
	}
	probes, _ := h.snapshot()
	if len(probes) != 1 || !probes[0].OK || probes[0].Model != "model-a" {
		t.Errorf("health reports = %+v, want one success for model-a", probes)
	}
	if left := j.ProbeBudgetLeft(); left != 0 {
		t.Errorf("ProbeBudgetLeft = %d, want 0", left)
	}
}

// TestProbeRecordsNeverEnterUserTotals checks §8.2: source=probe records
// never enter the user statistic totals — Stats without include_probes
// sees nothing, the include_probes merge sees exactly the probe rows
// (real temp-file journal).
func TestProbeRecordsNeverEnterUserTotals(t *testing.T) {
	gw := newFakeGateway(t, []string{"model-a"},
		`{"usage":{"prompt_tokens":40,"completion_tokens":10,"prompt_tokens_details":{"cached_tokens":4}}}`)
	cfg := testConfig([]config.Gateway{testGateway("gateway-a", gw.server.URL+"/v1")}, 20000)
	src := &fakeSource{cfg: cfg}
	m, d := newManagerDiscovery(t, cfg, true)
	h := &fakeHealth{}
	j := newTestJournal(t, cfg)
	s := New(src, m, d, h, j, nopPublisher())

	// Drive exactly one cycle synchronously.
	s.runCycle(context.Background(), 10*time.Millisecond)

	waitForProbeRequests(t, j, 1)

	withProbes, err := j.Stats(usage.StatsQuery{Window: "today", IncludeProbes: true})
	if err != nil {
		t.Fatalf("Stats(include_probes): %v", err)
	}
	if withProbes.Totals.Requests != 1 {
		t.Errorf("include_probes requests = %d, want 1", withProbes.Totals.Requests)
	}
	if withProbes.Totals.PromptTokens != 40 || withProbes.Totals.CompletionTokens != 10 {
		t.Errorf("include_probes tokens = %d/%d, want 40/10",
			withProbes.Totals.PromptTokens, withProbes.Totals.CompletionTokens)
	}

	without, err := j.Stats(usage.StatsQuery{Window: "today"})
	if err != nil {
		t.Fatalf("Stats: %v", err)
	}
	if without.Totals.Requests != 0 {
		t.Errorf("user totals requests = %d, want 0 (probe rows never enter them)",
			without.Totals.Requests)
	}
	if without.Totals.PromptTokens != 0 || without.Totals.CompletionTokens != 0 {
		t.Errorf("user totals tokens = %d/%d, want 0/0",
			without.Totals.PromptTokens, without.Totals.CompletionTokens)
	}
	if without.Totals.CostUSD != 0 {
		t.Errorf("user totals cost = %v, want 0", without.Totals.CostUSD)
	}
}

// TestCycleStaggerSpacing checks the stagger wiring end to end (§8.2: no
// burst at the interval start): with three models the arrivals land one
// third of the interval apart, never bunched at the cycle start.
func TestCycleStaggerSpacing(t *testing.T) {
	gw := newFakeGateway(t, []string{"model-a", "model-b", "model-c"}, usageBody50)
	cfg := testConfig([]config.Gateway{testGateway("gateway-a", gw.server.URL+"/v1")}, 20000)
	cfg.Health.ProbeIntervalS = 0.15 // offsets 0 ms, 50 ms, 100 ms
	src := &fakeSource{cfg: cfg}
	m, d := newManagerDiscovery(t, cfg, true)
	h := &fakeHealth{}
	j := newTestJournal(t, cfg)
	s := New(src, m, d, h, j, nopPublisher())

	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { s.Start(ctx); close(done) }()
	// The first cycle fires one interval after Start; its three arrivals
	// are the first three requests (the next cycle starts ≥150 ms after
	// the cycle ends, well outside the window).
	time.Sleep(300 * time.Millisecond)
	cancel()
	<-done

	arr := gw.chatArrivals()
	if len(arr) < 3 {
		t.Fatalf("chat arrivals = %d, want at least 3", len(arr))
	}
	if gap := arr[1].Sub(arr[0]); gap < 35*time.Millisecond {
		t.Errorf("first stagger gap = %v, want >= 50 ms minus tolerance", gap)
	}
	if gap := arr[2].Sub(arr[0]); gap < 70*time.Millisecond {
		t.Errorf("second stagger gap = %v, want >= 100 ms minus tolerance", gap)
	}
}

// TestTestGatewayMapping checks the ProbeResult mapping of
// POST /api/gateways/{id}/test (§17.8 step 5): the first discovered model
// is probed immediately, an empty discovery list falls back to a
// ListModels call, failures map to the error result, and neither the
// health state nor the journal is touched.
func TestTestGatewayMapping(t *testing.T) {
	t.Run("ok from the discovery list", func(t *testing.T) {
		gw := newFakeGateway(t, []string{"model-a", "model-b"}, usageBody50)
		cfg := testConfig([]config.Gateway{testGateway("gateway-a", gw.server.URL+"/v1")}, 20000)
		src := &fakeSource{cfg: cfg}
		m, d := newManagerDiscovery(t, cfg, true) // warm: the cache holds the models
		h := &fakeHealth{}
		j := newTestJournal(t, cfg)
		s := New(src, m, d, h, j, nopPublisher())
		modelHitsBefore := gw.modelHits.Load() // one during the warm refresh

		res := s.TestGateway(context.Background(), "gateway-a")

		if !res.OK {
			t.Errorf("OK = false, want true (error %v)", res.Error)
		}
		if res.Error != nil {
			t.Errorf("Error = %v, want nil", *res.Error)
		}
		if res.LatencyMs <= 0 {
			t.Errorf("LatencyMs = %v, want > 0", res.LatencyMs)
		}
		bodies := gw.chatBodies()
		if len(bodies) != 1 || bodies[0] != wantBody("model-a") {
			t.Errorf("chat bodies = %v, want exactly the model-a probe body", bodies)
		}
		if got := gw.modelHits.Load(); got != modelHitsBefore {
			t.Errorf("models endpoint hits = %d, want %d (the discovery cache must be used)",
				got, modelHitsBefore)
		}
		assertNoSideEffects(t, h, j, 20000)
	})

	t.Run("empty discovery list falls back to ListModels", func(t *testing.T) {
		gw := newFakeGateway(t, []string{"model-a", "model-b"}, usageBody50)
		cfg := testConfig([]config.Gateway{testGateway("gateway-a", gw.server.URL+"/v1")}, 20000)
		src := &fakeSource{cfg: cfg}
		m, d := newManagerDiscovery(t, cfg, false) // cold: empty cache
		h := &fakeHealth{}
		j := newTestJournal(t, cfg)
		s := New(src, m, d, h, j, nopPublisher())

		res := s.TestGateway(context.Background(), "gateway-a")

		if !res.OK {
			t.Errorf("OK = false, want true (error %v)", res.Error)
		}
		if got := gw.modelHits.Load(); got != 1 {
			t.Errorf("models endpoint hits = %d, want 1 (ListModels fallback)", got)
		}
		bodies := gw.chatBodies()
		if len(bodies) != 1 || bodies[0] != wantBody("model-a") {
			t.Errorf("chat bodies = %v, want exactly the model-a probe body", bodies)
		}
		assertNoSideEffects(t, h, j, 20000)
	})

	t.Run("http error maps to the error result", func(t *testing.T) {
		gw := newFakeGateway(t, []string{"model-a"}, usageBody50)
		gw.setChatCode(503)
		cfg := testConfig([]config.Gateway{testGateway("gateway-a", gw.server.URL+"/v1")}, 20000)
		src := &fakeSource{cfg: cfg}
		m, d := newManagerDiscovery(t, cfg, true)
		h := &fakeHealth{}
		j := newTestJournal(t, cfg)
		s := New(src, m, d, h, j, nopPublisher())

		res := s.TestGateway(context.Background(), "gateway-a")

		if res.OK {
			t.Error("OK = true, want false")
		}
		if res.Error == nil || !strings.Contains(*res.Error, "503") {
			t.Errorf("Error = %v, want the unexpected status", res.Error)
		}
		assertNoSideEffects(t, h, j, 20000)
	})

	t.Run("transport error maps to the error result", func(t *testing.T) {
		// A closed port refuses connections: both the ListModels
		// fallback and the chat probe fail with a transport error.
		cfg := testConfig([]config.Gateway{testGateway("gateway-a", "http://127.0.0.1:1/v1")}, 20000)
		src := &fakeSource{cfg: cfg}
		m, d := newManagerDiscovery(t, cfg, false)
		h := &fakeHealth{}
		j := newTestJournal(t, cfg)
		s := New(src, m, d, h, j, nopPublisher())

		res := s.TestGateway(context.Background(), "gateway-a")

		if res.OK {
			t.Error("OK = true, want false")
		}
		if res.Error == nil {
			t.Error("Error = nil, want the transport error")
		}
		assertNoSideEffects(t, h, j, 20000)
	})

	t.Run("unknown gateway", func(t *testing.T) {
		gw := newFakeGateway(t, []string{"model-a"}, usageBody50)
		cfg := testConfig([]config.Gateway{testGateway("gateway-a", gw.server.URL+"/v1")}, 20000)
		src := &fakeSource{cfg: cfg}
		m, d := newManagerDiscovery(t, cfg, true)
		h := &fakeHealth{}
		j := newTestJournal(t, cfg)
		s := New(src, m, d, h, j, nopPublisher())

		res := s.TestGateway(context.Background(), "gateway-z")

		if res.OK {
			t.Error("OK = true, want false")
		}
		if res.Error == nil {
			t.Error("Error = nil, want the not-found error")
		}
	})
}

// TestRigRoutabilityCheck checks §8.4 through the scheduler (§17.8
// step 4): a rig probe that succeeds on the wire but fails the
// routability check is reported as failed for that model. The
// routability source is the gateway's state_url through the same
// ActiveModel fetch the inventory projection uses (owner decision
// 2026-12-30): the nested rig-web shape resolves the loaded model; a
// fetch failure, a missing state_url (a configuration gap) and a
// loaded model that differs from the probed one all count as engine
// down.
func TestRigRoutabilityCheck(t *testing.T) {
	// run drives one synchronous probe cycle of a kind=rig gateway
	// configured by setup and checks the health verdict. The default
	// state source is the fake gateway's own /api/state endpoint.
	run := func(t *testing.T, setup func(g *config.Gateway, fake *fakeGateway), wantOK bool) {
		t.Helper()
		fake := newFakeGateway(t, []string{"model-a"}, usageBody50)
		g := testGateway("local-rig", fake.server.URL+"/v1")
		g.Kind = "rig"
		g.StateURL = fake.server.URL + "/api/state"
		if setup != nil {
			setup(&g, fake)
		}
		cfg := testConfig([]config.Gateway{g}, 20000)
		src := &fakeSource{cfg: cfg}
		m, d := newManagerDiscovery(t, cfg, true)
		h := &fakeHealth{}
		j := newTestJournal(t, cfg)
		s := New(src, m, d, h, j, nopPublisher())

		s.runCycle(context.Background(), 10*time.Millisecond)

		probes, _ := h.snapshot()
		if len(probes) != 1 {
			t.Fatalf("health reports = %d, want 1", len(probes))
		}
		if probes[0].OK != wantOK {
			t.Errorf("OK = %v, want %v", probes[0].OK, wantOK)
		}
		// The wire attempt happened regardless of the routability
		// verdict (§9.1: one row per request attempt).
		if got := fake.chatHits.Load(); got != 1 {
			t.Errorf("chat requests = %d, want 1", got)
		}
	}
	t.Run("nested rig-web state with the probed model loaded passes", func(t *testing.T) {
		run(t, func(_ *config.Gateway, fake *fakeGateway) {
			fake.setState(`{"strata":{"engine":{"up":true,"state":"loaded","model_id":"model-a"}}}`, 200)
		}, true)
	})
	t.Run("engine not loaded fails", func(t *testing.T) {
		run(t, func(_ *config.Gateway, fake *fakeGateway) {
			fake.setState(`{"strata":{"engine":{"up":true,"state":"loading","model_id":""}}}`, 200)
		}, false)
	})
	t.Run("a different loaded model fails", func(t *testing.T) {
		run(t, func(_ *config.Gateway, fake *fakeGateway) {
			fake.setState(`{"strata":{"engine":{"up":true,"state":"loaded","model_id":"other-model"}}}`, 200)
		}, false)
	})
	t.Run("engine down fails", func(t *testing.T) {
		run(t, func(_ *config.Gateway, fake *fakeGateway) {
			fake.setState(`{"strata":{"engine":{"up":false,"state":"stopped","model_id":""}}}`, 200)
		}, false)
	})
	t.Run("state_url not configured is not routable", func(t *testing.T) {
		run(t, func(g *config.Gateway, _ *fakeGateway) {
			g.StateURL = "" // the configuration gap: ActiveModel errors without a fetch
		}, false)
	})
	t.Run("state fetch failure counts as engine down", func(t *testing.T) {
		run(t, func(_ *config.Gateway, fake *fakeGateway) {
			fake.setState(`{"error":"boom"}`, 500)
		}, false)
	})
	t.Run("state transport error counts as engine down", func(t *testing.T) {
		run(t, func(g *config.Gateway, _ *fakeGateway) {
			g.StateURL = "http://127.0.0.1:1/api/state" // a refused connection
		}, false)
	})
}

// TestSpeedFeed checks the Q33 fastest-strategy feed: the observed
// generation speed reaches ReportSpeed of the health reporter (reached
// structurally — it is not on the frozen interface), and no feed happens
// when no positive speed is observable.
func TestSpeedFeed(t *testing.T) {
	t.Run("observed completion tokens feed the speed", func(t *testing.T) {
		gw := newFakeGateway(t, []string{"model-a"},
			`{"usage":{"prompt_tokens":40,"completion_tokens":100}}`)
		cfg := testConfig([]config.Gateway{testGateway("gateway-a", gw.server.URL+"/v1")}, 20000)
		src := &fakeSource{cfg: cfg}
		m, d := newManagerDiscovery(t, cfg, true)
		h := &fakeHealth{}
		j := newTestJournal(t, cfg)
		s := New(src, m, d, h, j, nopPublisher())

		s.runCycle(context.Background(), 10*time.Millisecond)

		_, speeds := h.snapshot()
		if len(speeds) != 1 {
			t.Fatalf("speed reports = %d, want 1", len(speeds))
		}
		if speeds[0].GatewayID != "gateway-a" {
			t.Errorf("speed reported for gateway %q, want gateway-a", speeds[0].GatewayID)
		}
		if speeds[0].TokS <= 0 {
			t.Errorf("TokS = %v, want > 0 (100 completion tokens over the elapsed time)",
				speeds[0].TokS)
		}
	})

	t.Run("no usage means no speed feed", func(t *testing.T) {
		gw := newFakeGateway(t, []string{"model-a"}, `{"id":"chatcmpl-x"}`)
		cfg := testConfig([]config.Gateway{testGateway("gateway-a", gw.server.URL+"/v1")}, 20000)
		src := &fakeSource{cfg: cfg}
		m, d := newManagerDiscovery(t, cfg, true)
		h := &fakeHealth{}
		j := newTestJournal(t, cfg)
		s := New(src, m, d, h, j, nopPublisher())

		s.runCycle(context.Background(), 10*time.Millisecond)

		probes, speeds := h.snapshot()
		if len(speeds) != 0 {
			t.Errorf("speed reports = %d, want 0 (an estimate must never feed the speed)",
				len(speeds))
		}
		if len(probes) != 1 || !probes[0].OK {
			t.Errorf("health reports = %+v, want one success", probes)
		}
		// The estimate still spent against the cap: 1 + 16 tokens.
		if left := j.ProbeBudgetLeft(); left != 20000-17 {
			t.Errorf("ProbeBudgetLeft = %d, want %d", left, 20000-17)
		}
	})

	t.Run("zero completion tokens mean no feed", func(t *testing.T) {
		gw := newFakeGateway(t, []string{"model-a"},
			`{"usage":{"prompt_tokens":40,"completion_tokens":0}}`)
		cfg := testConfig([]config.Gateway{testGateway("gateway-a", gw.server.URL+"/v1")}, 20000)
		src := &fakeSource{cfg: cfg}
		m, d := newManagerDiscovery(t, cfg, true)
		h := &fakeHealth{}
		j := newTestJournal(t, cfg)
		s := New(src, m, d, h, j, nopPublisher())

		s.runCycle(context.Background(), 10*time.Millisecond)

		_, speeds := h.snapshot()
		if len(speeds) != 0 {
			t.Errorf("speed reports = %d, want 0", len(speeds))
		}
		if left := j.ProbeBudgetLeft(); left != 20000-40 {
			t.Errorf("ProbeBudgetLeft = %d, want %d", left, 20000-40)
		}
	})

	t.Run("reporter without ReportSpeed skips the feed", func(t *testing.T) {
		gw := newFakeGateway(t, []string{"model-a"},
			`{"usage":{"prompt_tokens":40,"completion_tokens":100}}`)
		cfg := testConfig([]config.Gateway{testGateway("gateway-a", gw.server.URL+"/v1")}, 20000)
		src := &fakeSource{cfg: cfg}
		m, d := newManagerDiscovery(t, cfg, true)
		h := &plainHealth{}
		j := newTestJournal(t, cfg)
		s := New(src, m, d, h, j, nopPublisher())

		s.runCycle(context.Background(), 10*time.Millisecond) // must not panic

		if got := h.probeCount(); got != 1 {
			t.Errorf("health reports = %d, want 1", got)
		}
	})
}

// TestProbesDisabledSkipsCycles checks §8.2: probes obey
// health.probes_enabled — a disabled flag sends nothing.
func TestProbesDisabledSkipsCycles(t *testing.T) {
	gw := newFakeGateway(t, []string{"model-a"}, usageBody50)
	cfg := testConfig([]config.Gateway{testGateway("gateway-a", gw.server.URL+"/v1")}, 20000)
	cfg.Health.ProbesEnabled = false
	src := &fakeSource{cfg: cfg}
	m, d := newManagerDiscovery(t, cfg, true)
	h := &fakeHealth{}
	j := newTestJournal(t, cfg)
	s := New(src, m, d, h, j, nopPublisher())

	s.runCycle(context.Background(), 10*time.Millisecond)

	if got := gw.chatHits.Load(); got != 0 {
		t.Errorf("chat requests = %d, want 0 while probes are disabled", got)
	}
	probes, _ := h.snapshot()
	if len(probes) != 0 {
		t.Errorf("health reports = %d, want 0", len(probes))
	}
}

// TestStartStopLifecycle checks the Start/Stop contract: Stop halts the
// loop cleanly (it returns only after the loop exited) and is idempotent,
// ctx cancellation stops the loop too, and Start after Stop never runs.
func TestStartStopLifecycle(t *testing.T) {
	newScheduler := func(t *testing.T) *Scheduler {
		t.Helper()
		gw := newFakeGateway(t, []string{"model-a"}, usageBody50)
		cfg := testConfig([]config.Gateway{testGateway("gateway-a", gw.server.URL+"/v1")}, 20000)
		src := &fakeSource{cfg: cfg}
		m, d := newManagerDiscovery(t, cfg, true)
		return New(src, m, d, &fakeHealth{}, newTestJournal(t, cfg), nopPublisher())
	}

	t.Run("Stop halts the loop", func(t *testing.T) {
		s := newScheduler(t)
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()
		done := make(chan struct{})
		go func() { s.Start(ctx); close(done) }()
		time.Sleep(30 * time.Millisecond) // let the loop enter its select

		stopped := make(chan struct{})
		go func() { s.Stop(); close(stopped) }()
		select {
		case <-stopped:
		case <-time.After(2 * time.Second):
			t.Fatal("Stop did not halt the loop")
		}
		s.Stop() // idempotent: returns immediately
	})

	t.Run("context cancellation halts the loop", func(t *testing.T) {
		s := newScheduler(t)
		ctx, cancel := context.WithCancel(context.Background())
		done := make(chan struct{})
		go func() { s.Start(ctx); close(done) }()
		time.Sleep(10 * time.Millisecond)
		cancel()
		select {
		case <-done:
		case <-time.After(2 * time.Second):
			t.Fatal("ctx cancellation did not stop Start")
		}
	})

	t.Run("Start after Stop is a no-op", func(t *testing.T) {
		s := newScheduler(t)
		s.Stop() // stopped before any Start
		done := make(chan struct{})
		go func() { s.Start(context.Background()); close(done) }()
		select {
		case <-done:
		case <-time.After(2 * time.Second):
			t.Fatal("Start after Stop ran anyway")
		}
	})
}
