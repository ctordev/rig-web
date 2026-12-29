package upstream

import (
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"llm-hub/internal/config"
)

// fakeSource is a config.Source stub for tests: it serves whatever
// snapshot the test set last (the real implementation is batch 1A).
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
	defer f.mu.Unlock()
	f.cfg = cfg
}

// modelsServer is a fake gateway serving GET /models; when fail is
// flipped it answers 500 instead. It counts every request.
type modelsServer struct {
	mu     sync.Mutex
	fail   bool
	hits   atomic.Int32
	server *httptest.Server
}

func newModelsServer(t *testing.T) *modelsServer {
	t.Helper()
	m := &modelsServer{}
	m.server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		m.hits.Add(1)
		if r.URL.Path != "/v1/models" {
			t.Errorf("path = %q, want /v1/models", r.URL.Path)
		}
		m.mu.Lock()
		failing := m.fail
		m.mu.Unlock()
		if failing {
			http.Error(w, `{"error":"boom"}`, http.StatusInternalServerError)
			return
		}
		_, _ = io.WriteString(w, `{"data":[{"id":"model-a","context_length":4096},{"id":"model-b"}]}`)
	}))
	t.Cleanup(m.server.Close)
	return m
}

func (m *modelsServer) setFail(fail bool) {
	m.mu.Lock()
	m.fail = fail
	m.mu.Unlock()
}

// TestDiscoveryPollsEnabledGatewaysOnly is the core discovery contract
// (§8.1, §17.3 acceptance): enabled gateways are polled and cached;
// disabled gateways are never touched; a failed poll keeps the last
// list and marks it stale with last_error.
func TestDiscoveryPollsEnabledGatewaysOnly(t *testing.T) {
	srvA := newModelsServer(t)
	srvB := newModelsServer(t)

	cfg := &config.Config{Gateways: []config.Gateway{
		testGateway("gateway-a", srvA.server.URL+"/v1"),
		func() config.Gateway {
			g := testGateway("gateway-b", srvB.server.URL+"/v1")
			g.Enabled = false
			return g
		}(),
	}}
	src := &fakeSource{cfg: cfg}
	m := NewManager()
	m.Apply(cfg.Gateways, nil)
	d := NewDiscovery(m, src, time.Minute)

	d.Refresh(context.Background())

	list, ok := d.List("gateway-a")
	if !ok {
		t.Fatal("List(gateway-a) missing after a successful poll")
	}
	if list.Stale {
		t.Error("Stale = true after a successful poll")
	}
	if list.FetchedAt.IsZero() {
		t.Error("FetchedAt is zero after a successful poll")
	}
	if len(list.Models) != 2 || list.Models[0].ID != "model-a" || list.Models[0].ContextLength != 4096 {
		t.Errorf("Models = %+v, want [model-a/4096 model-b]", list.Models)
	}

	// The disabled gateway must not have received a single request.
	if got := srvB.hits.Load(); got != 0 {
		t.Errorf("disabled gateway-b received %d requests, want 0", got)
	}
	if _, ok := d.List("gateway-b"); ok {
		t.Error("disabled gateway-b has a cache entry, want none")
	}

	// A failed poll keeps the last list and marks it stale.
	srvA.setFail(true)
	d.Refresh(context.Background())

	list, ok = d.List("gateway-a")
	if !ok {
		t.Fatal("List(gateway-a) missing after a failed poll")
	}
	if !list.Stale {
		t.Error("Stale = false after a failed poll, want true")
	}
	if list.LastError == "" {
		t.Error("LastError is empty after a failed poll")
	}
	if len(list.Models) != 2 {
		t.Errorf("Models = %+v, want the last good list kept", list.Models)
	}
}

// TestDiscoveryFirstPollFailureMarksStale: a gateway that never
// succeeded still gets a cache entry — empty list, stale, with the
// error — so the failure stays visible (§8.1).
func TestDiscoveryFirstPollFailureMarksStale(t *testing.T) {
	srv := newModelsServer(t)
	srv.setFail(true)

	cfg := &config.Config{Gateways: []config.Gateway{
		testGateway("gateway-a", srv.server.URL+"/v1"),
	}}
	m := NewManager()
	m.Apply(cfg.Gateways, nil)
	d := NewDiscovery(m, &fakeSource{cfg: cfg}, time.Minute)

	d.Refresh(context.Background())

	list, ok := d.List("gateway-a")
	if !ok {
		t.Fatal("List(gateway-a) missing after a failed first poll")
	}
	if !list.Stale || list.LastError == "" {
		t.Errorf("entry = %+v, want stale with LastError set", list)
	}
	if len(list.Models) != 0 {
		t.Errorf("Models = %+v, want empty", list.Models)
	}
}

// TestDiscoveryStartTickerAndCancel: Start polls immediately, keeps
// polling on the ticker and returns when the context is cancelled.
func TestDiscoveryStartTickerAndCancel(t *testing.T) {
	srv := newModelsServer(t)
	cfg := &config.Config{Gateways: []config.Gateway{
		testGateway("gateway-a", srv.server.URL+"/v1"),
	}}
	m := NewManager()
	m.Apply(cfg.Gateways, nil)
	d := NewDiscovery(m, &fakeSource{cfg: cfg}, 10*time.Millisecond)

	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		d.Start(ctx)
		close(done)
	}()

	// The first cycle runs at once; the ticker must add more polls.
	deadline := time.Now().Add(5 * time.Second)
	for srv.hits.Load() < 2 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if got := srv.hits.Load(); got < 2 {
		t.Errorf("polls = %d, want at least 2 within the deadline", got)
	}

	cancel()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("Start did not return after context cancellation")
	}

	list, ok := d.List("gateway-a")
	if !ok || list.Stale || len(list.Models) != 2 {
		t.Errorf("cache after Start = %+v (ok=%v), want a fresh good list", list, ok)
	}
}

// TestDiscoveryPrunesRemovedGateways: a config reload that drops a
// gateway removes its cache entry on the next cycle; a disabled
// gateway keeps its last list.
func TestDiscoveryPrunesRemovedGateways(t *testing.T) {
	srvA := newModelsServer(t)
	srvB := newModelsServer(t)
	srvC := newModelsServer(t)

	cfg := &config.Config{Gateways: []config.Gateway{
		testGateway("gateway-a", srvA.server.URL+"/v1"),
	}}
	src := &fakeSource{cfg: cfg}
	m := NewManager()
	m.Apply(cfg.Gateways, nil)
	d := NewDiscovery(m, src, time.Minute)

	d.Refresh(context.Background())
	if _, ok := d.List("gateway-a"); !ok {
		t.Fatal("List(gateway-a) missing after the first cycle")
	}

	// Reload: gateway-a removed, gateway-b added (disabled), gateway-c
	// added (enabled). The same Discovery serves the new snapshot.
	newCfg := &config.Config{Gateways: []config.Gateway{
		func() config.Gateway {
			g := testGateway("gateway-b", srvB.server.URL+"/v1")
			g.Enabled = false
			return g
		}(),
		testGateway("gateway-c", srvC.server.URL+"/v1"),
	}}
	src.set(newCfg)
	m.Apply(newCfg.Gateways, nil)
	d.Refresh(context.Background())

	if _, ok := d.List("gateway-a"); ok {
		t.Error("cache entry of the removed gateway-a survived the reload")
	}
	if _, ok := d.List("gateway-b"); ok {
		t.Error("disabled gateway-b was polled on the reload cycle")
	}
	if got := srvB.hits.Load(); got != 0 {
		t.Errorf("disabled gateway-b received %d requests, want 0", got)
	}
	if list, ok := d.List("gateway-c"); !ok || list.Stale {
		t.Errorf("new enabled gateway-c = %+v (ok=%v), want a fresh good list", list, ok)
	}
}
