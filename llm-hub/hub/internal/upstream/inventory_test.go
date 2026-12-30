// inventory_test.go — the active-only model projection (owner decision
// 2026-12-30): external gateways keep the full discovered catalog; a
// rig gateway lists exactly the model the rig holds, with the documented
// fallback order (resolved state → health-gated discovered list →
// last-healthy pick → first model).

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

// loadedState is the rig-web /api/state body of a loaded engine.
const loadedState = `{"strata":{"engine":{"up":true,"state":"loaded","model_id":"model-b"}}}`

// rigWebServer is a fake rig-web serving GET /api/state with a mutable
// body; when fail is flipped it answers 500. It counts every request.
type rigWebServer struct {
	mu     sync.Mutex
	body   string
	fail   bool
	hits   atomic.Int32
	server *httptest.Server
}

func newRigWebServer(t *testing.T, body string) *rigWebServer {
	t.Helper()
	r := &rigWebServer{body: body}
	r.server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		r.hits.Add(1)
		if req.URL.Path != "/api/state" {
			t.Errorf("path = %q, want /api/state", req.URL.Path)
		}
		r.mu.Lock()
		failing, b := r.fail, r.body
		r.mu.Unlock()
		if failing {
			http.Error(w, `{"error":"boom"}`, http.StatusInternalServerError)
			return
		}
		_, _ = io.WriteString(w, b)
	}))
	t.Cleanup(r.server.Close)
	return r
}

func (r *rigWebServer) setBody(body string) {
	r.mu.Lock()
	r.body = body
	r.mu.Unlock()
}

func (r *rigWebServer) setFail(fail bool) {
	r.mu.Lock()
	r.fail = fail
	r.mu.Unlock()
}

// inventoryDiscovery builds a Discovery over an in-package cache: the
// model list and the active-model state are stored directly, no
// polling involved.
func inventoryDiscovery(gwID string, models []ModelInfo, active *RigActive) *Discovery {
	d := NewDiscovery(NewManager(), &fakeSource{cfg: &config.Config{}}, 0)
	if models != nil {
		d.store(gwID, models)
	}
	if active != nil {
		d.storeActive(gwID, *active)
	}
	return d
}

// rigGateway returns the rig gateway entry the projection tests use.
func rigGateway(stateURL string) config.Gateway {
	gw := testGateway("local-rig", "http://127.0.0.1:9/v1")
	gw.Kind = "rig"
	gw.StateURL = stateURL
	return gw
}

// TestProjectActiveExternalFullCatalog: a non-rig gateway keeps the
// full discovered catalog, unchanged (§8.1).
func TestProjectActiveExternalFullCatalog(t *testing.T) {
	models := []ModelInfo{{ID: "model-a", ContextLength: 4096}, {ID: "model-b"}}
	d := inventoryDiscovery("gateway-ext", models, nil)
	// An external gateway with several models lists all of them; the
	// health facts are irrelevant for the catalog path.
	gw := testGateway("gateway-ext", "http://127.0.0.1:9/v1")
	gw.External = true
	got := d.ProjectActive(gw, ProjectionFacts{GatewayDown: true, LastHealthy: "model-b"})
	if len(got) != 2 || got[0].ID != "model-a" || got[1].ID != "model-b" {
		t.Fatalf("ProjectActive = %+v, want the full catalog", got)
	}
}

// TestProjectActiveRigResolvedState: the resolved state poll wins —
// exactly the loaded model, with the context_length of the discovered
// list; a model the list never saw resolves to a bare entry.
func TestProjectActiveRigResolvedState(t *testing.T) {
	models := []ModelInfo{{ID: "model-a", ContextLength: 4096}, {ID: "model-b", ContextLength: 8192}}
	d := inventoryDiscovery("local-rig", models, &RigActive{Resolved: true, Model: "model-b", FetchedAt: time.Now()})

	got := d.ProjectActive(rigGateway("https://rig.example.invalid/api/state"), ProjectionFacts{})
	if len(got) != 1 || got[0].ID != "model-b" || got[0].ContextLength != 8192 {
		t.Fatalf("ProjectActive = %+v, want exactly model-b with its context_length", got)
	}

	// The loaded model absent from the discovered list: a bare entry.
	d2 := inventoryDiscovery("local-rig", models, &RigActive{Resolved: true, Model: "model-x"})
	got = d2.ProjectActive(rigGateway("https://rig.example.invalid/api/state"), ProjectionFacts{})
	if len(got) != 1 || got[0].ID != "model-x" || got[0].ContextLength != 0 {
		t.Fatalf("ProjectActive = %+v, want a bare model-x entry", got)
	}
}

// TestProjectActiveRigEngineHoldsNone: a resolved state with no model
// (engine down, still loading) lists ZERO rig models — the fallback
// does not kick in.
func TestProjectActiveRigEngineHoldsNone(t *testing.T) {
	models := []ModelInfo{{ID: "model-a"}, {ID: "model-b"}}
	d := inventoryDiscovery("local-rig", models, &RigActive{Resolved: true, FetchedAt: time.Now()})
	if got := d.ProjectActive(rigGateway("https://rig.example.invalid/api/state"), ProjectionFacts{}); len(got) != 0 {
		t.Fatalf("ProjectActive = %+v, want zero models (engine holds none)", got)
	}
}

// TestProjectActiveRigFallbackFirst: the state fetch failed (unresolved
// entry) and no probe ever succeeded — the discovered list falls back
// to its first model.
func TestProjectActiveRigFallbackFirst(t *testing.T) {
	models := []ModelInfo{{ID: "model-a"}, {ID: "model-b"}, {ID: "model-c"}}
	d := inventoryDiscovery("local-rig", models, &RigActive{Resolved: false, LastError: "dial tcp: refused"})
	got := d.ProjectActive(rigGateway("https://rig.example.invalid/api/state"), ProjectionFacts{})
	if len(got) != 1 || got[0].ID != "model-a" {
		t.Fatalf("ProjectActive = %+v, want the first discovered model", got)
	}
}

// TestProjectActiveRigFallbackLastHealthy: a discovered list with
// several models keeps the one probes last saw healthy.
func TestProjectActiveRigFallbackLastHealthy(t *testing.T) {
	models := []ModelInfo{{ID: "model-a"}, {ID: "model-b", ContextLength: 8192}, {ID: "model-c"}}
	d := inventoryDiscovery("local-rig", models, nil) // no state entry at all: state_url unconfigured
	got := d.ProjectActive(rigGateway(""), ProjectionFacts{LastHealthy: "model-b"})
	if len(got) != 1 || got[0].ID != "model-b" || got[0].ContextLength != 8192 {
		t.Fatalf("ProjectActive = %+v, want the last-healthy model-b", got)
	}
	// A healthy observation outside the discovered list changes
	// nothing: the first model stays.
	got = d.ProjectActive(rigGateway(""), ProjectionFacts{LastHealthy: "model-gone"})
	if len(got) != 1 || got[0].ID != "model-a" {
		t.Fatalf("ProjectActive = %+v, want the first discovered model", got)
	}
}

// TestProjectActiveRigFallbackGatewayDown: the health gate — a down
// gateway means the engine is down, which lists ZERO rig models even
// when the discovered list carries models.
func TestProjectActiveRigFallbackGatewayDown(t *testing.T) {
	models := []ModelInfo{{ID: "model-a"}, {ID: "model-b"}}
	d := inventoryDiscovery("local-rig", models, &RigActive{Resolved: false, LastError: "TLS handshake timeout"})
	if got := d.ProjectActive(rigGateway("https://rig.example.invalid/api/state"),
		ProjectionFacts{GatewayDown: true, LastHealthy: "model-a"}); len(got) != 0 {
		t.Fatalf("ProjectActive = %+v, want zero models (gateway down)", got)
	}
}

// TestProjectActiveRigSingleAndEmpty: a single discovered model survives
// the fallback as it is; an empty or missing cache lists nothing.
func TestProjectActiveRigSingleAndEmpty(t *testing.T) {
	d := inventoryDiscovery("local-rig", []ModelInfo{{ID: "model-only"}}, nil)
	got := d.ProjectActive(rigGateway(""), ProjectionFacts{})
	if len(got) != 1 || got[0].ID != "model-only" {
		t.Fatalf("ProjectActive = %+v, want the single discovered model", got)
	}

	empty := inventoryDiscovery("local-rig", nil, nil)
	if got := empty.ProjectActive(rigGateway(""), ProjectionFacts{}); len(got) != 0 {
		t.Fatalf("ProjectActive over an empty cache = %+v, want nothing", got)
	}
}

// TestProjectActiveNilDiscovery: a nil Discovery lists nothing — the
// feature degrades silently like every other discovery consumer.
func TestProjectActiveNilDiscovery(t *testing.T) {
	var d *Discovery
	if got := d.ProjectActive(rigGateway("https://rig.example.invalid/api/state"), ProjectionFacts{}); len(got) != 0 {
		t.Fatalf("rig ProjectActive over a nil Discovery = %+v, want nothing", got)
	}
	if got := d.ProjectActive(testGateway("gateway-a", "http://127.0.0.1:9/v1"), ProjectionFacts{}); len(got) != 0 {
		t.Fatalf("openai ProjectActive over a nil Discovery = %+v, want nothing", got)
	}
}

// TestModelHiddenEntryForms: the hidden_models entry matching — a bare
// model id and the qualified «gateway/model» id hide the same model,
// the wrong gateway or the wrong model never hides, empty entries and
// empty model ids never hide.
func TestModelHiddenEntryForms(t *testing.T) {
	gw := testGateway("gateway-a", "http://127.0.0.1:9/v1")
	gw.HiddenModels = []string{" model-b ", "", "gateway-a/model-c"}
	if !ModelHidden(gw, "model-b") {
		t.Error("bare entry (padded) must hide the model")
	}
	if !ModelHidden(gw, "model-c") {
		t.Error("qualified entry must hide the model")
	}
	if ModelHidden(gw, "model-d") {
		t.Error("an unlisted model must not be hidden")
	}
	if ModelHidden(gw, "") {
		t.Error("an empty model id is never hidden")
	}
	// A qualified entry of ANOTHER gateway does not hide on this one.
	if ModelHidden(gw, "gateway-b/model-b") {
		t.Error("another gateway's qualified entry must not hide")
	}
	// The empty-list gateway hides nothing (the no-configuration path).
	if ModelHidden(testGateway("gateway-a", "http://127.0.0.1:9/v1"), "model-b") {
		t.Error("a gateway without hidden_models hides nothing")
	}
}

// TestProjectActiveHiddenExternalCatalog: the hidden models disappear
// from the external full catalog (owner decision 2026-12-30: a gateway
// may carry several aliases of the same physical model); the visible
// models keep their order and shape.
func TestProjectActiveHiddenExternalCatalog(t *testing.T) {
	models := []ModelInfo{{ID: "model-a", ContextLength: 4096}, {ID: "model-b"}, {ID: "model-c"}}
	d := inventoryDiscovery("gateway-ext", models, nil)
	gw := testGateway("gateway-ext", "http://127.0.0.1:9/v1")
	gw.External = true
	gw.HiddenModels = []string{"model-b", "gateway-ext/model-c"}
	got := d.ProjectActive(gw, ProjectionFacts{})
	if len(got) != 1 || got[0].ID != "model-a" || got[0].ContextLength != 4096 {
		t.Fatalf("ProjectActive = %+v, want only model-a with its context_length", got)
	}
}

// TestProjectActiveHiddenRigActive: hiding the model the rig holds
// lists ZERO rig models — the projection never substitutes another
// model for a hidden one (hiding is a listing filter, not a
// re-selection).
func TestProjectActiveHiddenRigActive(t *testing.T) {
	models := []ModelInfo{{ID: "model-a"}, {ID: "model-b"}}
	d := inventoryDiscovery("local-rig", models, &RigActive{Resolved: true, Model: "model-b", FetchedAt: time.Now()})

	gw := rigGateway("https://rig.example.invalid/api/state")
	gw.HiddenModels = []string{"model-b"}
	if got := d.ProjectActive(gw, ProjectionFacts{}); len(got) != 0 {
		t.Fatalf("ProjectActive = %+v, want zero models (the active model is hidden)", got)
	}
	// Unhidden: the projection lists the model again — hiding is a
	// listing filter, nothing else changes.
	gw2 := rigGateway("https://rig.example.invalid/api/state")
	if got := d.ProjectActive(gw2, ProjectionFacts{}); len(got) != 1 || got[0].ID != "model-b" {
		t.Fatalf("ProjectActive = %+v, want model-b (nothing hidden)", got)
	}
}

// TestProjectActiveHiddenRigFallback: in the health-gated fallback the
// hidden models leave the discovered list before the single-model
// selection: a hidden last-healthy model lists ZERO models (no
// substitute), a hidden first model lets the last-healthy pick win.
func TestProjectActiveHiddenRigFallback(t *testing.T) {
	models := []ModelInfo{{ID: "model-a"}, {ID: "model-b"}, {ID: "model-c"}}

	// The last-healthy model is hidden: zero models, no substitution.
	d := inventoryDiscovery("local-rig", models, nil)
	gw := rigGateway("")
	gw.HiddenModels = []string{"model-b"}
	if got := d.ProjectActive(gw, ProjectionFacts{LastHealthy: "model-b"}); len(got) != 0 {
		t.Fatalf("ProjectActive = %+v, want zero models (last-healthy is hidden)", got)
	}

	// The first model is hidden: the last-healthy pick wins over it.
	gw2 := rigGateway("")
	gw2.HiddenModels = []string{"model-a"}
	if got := d.ProjectActive(gw2, ProjectionFacts{LastHealthy: "model-c"}); len(got) != 1 || got[0].ID != "model-c" {
		t.Fatalf("ProjectActive = %+v, want model-c (the last-healthy pick)", got)
	}
}

// TestDiscoveryPollsRigStateOnCadence: the active-model poll runs on
// the discovery cycle (owner decision 2026-12-30): a rig gateway with
// state_url resolves its active model on every Refresh; a failing
// state endpoint parks the unresolved state with the error; a rig
// gateway without state_url parks the zero value (the fallback path).
func TestDiscoveryPollsRigStateOnCadence(t *testing.T) {
	srvModels := newModelsServer(t) // serves model-a/model-b
	srvState := newRigWebServer(t, loadedState)

	gw := rigGateway(srvState.server.URL + "/api/state")
	gw.BaseURL = srvModels.server.URL + "/v1"
	cfg := &config.Config{Gateways: []config.Gateway{gw}}
	m := NewManager()
	m.Apply(cfg.Gateways, nil)
	d := NewDiscovery(m, &fakeSource{cfg: cfg}, time.Minute)

	d.Refresh(context.Background())
	st, ok := d.activeOf("local-rig")
	if !ok || !st.Resolved || st.Model != "model-b" {
		t.Fatalf("active state after the first cycle = %+v (ok=%v), want model-b resolved", st, ok)
	}
	if got := srvState.hits.Load(); got != 1 {
		t.Fatalf("state endpoint hits = %d, want 1 (the discovery cycle)", got)
	}

	// A failing state endpoint parks the unresolved state.
	srvState.setFail(true)
	d.Refresh(context.Background())
	st, ok = d.activeOf("local-rig")
	if !ok || st.Resolved || st.LastError == "" {
		t.Fatalf("active state after a failed poll = %+v (ok=%v), want unresolved with LastError", st, ok)
	}

	// A rig gateway without state_url: the zero value parks, no state
	// request is made for it.
	gwNoState := rigGateway("")
	gwNoState.BaseURL = srvModels.server.URL + "/v1"
	hitsBefore := srvState.hits.Load()
	cfg2 := &config.Config{Gateways: []config.Gateway{gwNoState}}
	m2 := NewManager()
	m2.Apply(cfg2.Gateways, nil)
	d2 := NewDiscovery(m2, &fakeSource{cfg: cfg2}, time.Minute)
	d2.Refresh(context.Background())
	st2, ok := d2.activeOf("local-rig")
	if !ok || st2 != (RigActive{}) {
		t.Fatalf("active state without state_url = %+v (ok=%v), want the zero value", st2, ok)
	}
	if hits := srvState.hits.Load(); hits != hitsBefore {
		t.Fatalf("state endpoint hits = %d, want %d (no state_url, no poll)", hits, hitsBefore)
	}
}

// TestDiscoveryPrunesRigActiveState: the active cache prunes with the
// model-list cache when a gateway leaves the config.
func TestDiscoveryPrunesRigActiveState(t *testing.T) {
	srvModels := newModelsServer(t)
	srvState := newRigWebServer(t, loadedState)

	gw := rigGateway(srvState.server.URL + "/api/state")
	gw.BaseURL = srvModels.server.URL + "/v1"
	cfg := &config.Config{Gateways: []config.Gateway{gw}}
	src := &fakeSource{cfg: cfg}
	m := NewManager()
	m.Apply(cfg.Gateways, nil)
	d := NewDiscovery(m, src, time.Minute)
	d.Refresh(context.Background())
	if _, ok := d.activeOf("local-rig"); !ok {
		t.Fatal("active state missing after the first cycle")
	}

	src.set(&config.Config{Gateways: []config.Gateway{}})
	m.Apply(nil, nil)
	d.Refresh(context.Background())
	if _, ok := d.activeOf("local-rig"); ok {
		t.Fatal("active state of the removed gateway survived the reload")
	}
}
