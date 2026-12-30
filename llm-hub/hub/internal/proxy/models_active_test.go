// models_active_test.go — the active-only inventory of GET /v1/models
// (owner decision 2026-12-30): external gateways keep the full catalog;
// a rig gateway lists exactly the model the rig holds, with the
// documented fallback (health-gated discovered list, last-healthy pick,
// first model). The enabled / kill-switch / class rules keep hiding as
// before. Every upstream is a fake (httptest); no test touches a live
// gateway.

package proxy

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"

	"llm-hub/internal/config"
	"llm-hub/internal/upstream"
)

// loadedRigState is the fake rig-web /api/state body of a loaded engine
// holding model-b.
const loadedRigState = `{"strata":{"engine":{"up":true,"state":"loaded","model_id":"model-b"}}}`

// fakeRigWeb is a fake rig-web serving GET /api/state with a mutable
// body; when fail is flipped it answers 500. It counts every request.
type fakeRigWeb struct {
	mu     sync.Mutex
	body   string
	fail   bool
	hits   atomic.Int32
	server *httptest.Server
}

func newFakeRigWeb(t *testing.T, body string) *fakeRigWeb {
	t.Helper()
	r := &fakeRigWeb{body: body}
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

func (r *fakeRigWeb) setBody(body string) {
	r.mu.Lock()
	r.body = body
	r.mu.Unlock()
}

func (r *fakeRigWeb) url() string { return r.server.URL + "/api/state" }

// refresh polls the discovery cache (the models AND the rig state of
// every enabled gateway — the same cycle the scheduler runs).
func (e *testEnv) refresh(t *testing.T) {
	t.Helper()
	e.handler.deps.Discovery.Refresh(t.Context())
}

// rigListed returns the listed variants of one gateway, in listing
// order.
func rigListed(t *testing.T, env *testEnv, gwID string) []string {
	t.Helper()
	req := httptest.NewRequest(http.MethodGet, "/v1/models", nil)
	w := env.do(t, req)
	if w.Code != http.StatusOK {
		t.Fatalf("GET /v1/models = %d, want 200", w.Code)
	}
	var resp modelsResponse
	if err := json.Unmarshal(w.Body.Bytes(), &resp); err != nil {
		t.Fatalf("decode models: %v", err)
	}
	var out []string
	for _, m := range resp.Data {
		if m.OwnedBy == gwID {
			out = append(out, m.ID)
		}
	}
	return out
}

// rigEnv wires a rig gateway (base_url → a fake gateway with two
// models, state_url → the fake rig-web) and returns the environment.
func rigEnv(t *testing.T, stateURL string, models ...upstream.ModelInfo) (*testEnv, *fakeUpstream) {
	t.Helper()
	cfg := testConfig()
	cfg.Gateways = append(cfg.Gateways, config.Gateway{
		ID: "local-rig", Name: "Local rig", Kind: "rig", Enabled: true,
		StateURL: stateURL, TimeoutS: 10, ConnectTimeoutS: 5, Weight: 1,
	})
	env := newTestEnv(t, cfg)
	fu := newFakeUpstream(t, models, nil)
	env.wire(t, map[string]string{"local-rig": fu.url()}, nil)
	return env, fu
}

// TestModelsRigActiveOnly: a rig gateway lists EXACTLY the model the rig
// holds — the loaded one when the state resolves, zero models when the
// engine holds none (down, loading).
func TestModelsRigActiveOnly(t *testing.T) {
	state := newFakeRigWeb(t, loadedRigState)
	env, _ := rigEnv(t, state.url(),
		upstream.ModelInfo{ID: "model-a", ContextLength: 111},
		upstream.ModelInfo{ID: "model-b", ContextLength: 222})
	env.refresh(t)

	// Loaded: exactly one rig model — model-b, with its context_length.
	got := rigListed(t, env, "local-rig")
	if len(got) != 1 || got[0] != "local-rig/model-b" {
		t.Fatalf("listed rig models = %v, want [local-rig/model-b]", got)
	}
	w := env.do(t, httptest.NewRequest(http.MethodGet, "/v1/models", nil))
	var resp modelsResponse
	if err := json.Unmarshal(w.Body.Bytes(), &resp); err != nil {
		t.Fatalf("decode: %v", err)
	}
	for _, m := range resp.Data {
		if m.ID == "local-rig/model-b" && m.ContextLength != 222 {
			t.Fatalf("local-rig/model-b context_length = %d, want 222 (from the discovered list)", m.ContextLength)
		}
	}

	// Engine down: zero rig models.
	state.setBody(`{"strata":{"engine":{"up":false,"state":"down","model_id":""}}}`)
	env.refresh(t)
	if got := rigListed(t, env, "local-rig"); len(got) != 0 {
		t.Fatalf("listed rig models with the engine down = %v, want none", got)
	}

	// Up but still loading: zero rig models.
	state.setBody(`{"strata":{"engine":{"up":true,"state":"loading","model_id":""}}}`)
	env.refresh(t)
	if got := rigListed(t, env, "local-rig"); len(got) != 0 {
		t.Fatalf("listed rig models while loading = %v, want none", got)
	}

	// Loaded again: exactly one rig model.
	state.setBody(loadedRigState)
	env.refresh(t)
	if got := rigListed(t, env, "local-rig"); len(got) != 1 || got[0] != "local-rig/model-b" {
		t.Fatalf("listed rig models after reload = %v, want [local-rig/model-b]", got)
	}
}

// TestModelsRigStateFetchFallback: when the state fetch fails (TLS,
// timeout, 5xx) or state_url is not configured, the listing falls back
// to the discovered list gated by gateway health: a healthy gateway
// keeps the last-healthy probe model (else the first), a down gateway
// keeps zero models (engine down).
func TestModelsRigStateFetchFallback(t *testing.T) {
	// A state URL that refuses connections: every fetch fails.
	env, _ := rigEnv(t, "http://127.0.0.1:9/api/state",
		upstream.ModelInfo{ID: "model-a"},
		upstream.ModelInfo{ID: "model-b"},
		upstream.ModelInfo{ID: "model-c"})
	env.refresh(t)

	// No probe ever succeeded: the first discovered model stays.
	if got := rigListed(t, env, "local-rig"); len(got) != 1 || got[0] != "local-rig/model-a" {
		t.Fatalf("listed rig models = %v, want [local-rig/model-a] (the first discovered)", got)
	}

	// The probes last saw model-b healthy: the fallback keeps it.
	env.router.ReportProbe("local-rig", "model-b", true, 5)
	if got := rigListed(t, env, "local-rig"); len(got) != 1 || got[0] != "local-rig/model-b" {
		t.Fatalf("listed rig models = %v, want [local-rig/model-b] (last healthy)", got)
	}

	// fail_threshold (default 2) consecutive failures flip the gateway
	// down: the engine is treated as down, zero rig models.
	env.router.ReportProbe("local-rig", "model-c", false, 0)
	env.router.ReportProbe("local-rig", "model-c", false, 0)
	if got := rigListed(t, env, "local-rig"); len(got) != 0 {
		t.Fatalf("listed rig models with the gateway down = %v, want none", got)
	}
}

// TestModelsRigWithoutStateURL: a rig gateway without state_url has no
// authoritative source — the listing still stays active-only through
// the same fallback (the last-healthy probe model, else the first).
func TestModelsRigWithoutStateURL(t *testing.T) {
	env, _ := rigEnv(t, "",
		upstream.ModelInfo{ID: "model-a"},
		upstream.ModelInfo{ID: "model-b"})
	env.refresh(t)

	if got := rigListed(t, env, "local-rig"); len(got) != 1 || got[0] != "local-rig/model-a" {
		t.Fatalf("listed rig models = %v, want [local-rig/model-a] (the first discovered)", got)
	}
	env.router.ReportProbe("local-rig", "model-b", true, 5)
	if got := rigListed(t, env, "local-rig"); len(got) != 1 || got[0] != "local-rig/model-b" {
		t.Fatalf("listed rig models = %v, want [local-rig/model-b] (last healthy)", got)
	}
}

// TestModelsExternalFullCatalog: external gateways keep the full
// catalog as discovered today (the kill-switch aside); a rig-kind
// gateway stays active-only even when marked external — the kind drives
// the inventory shape, the perimeter marks drive the hiding rules.
func TestModelsExternalFullCatalog(t *testing.T) {
	state := newFakeRigWeb(t, loadedRigState)
	cfg := testConfig()
	cfg.Policy.ExternalEnabled = true // the kill-switch open
	cfg.Gateways = append(cfg.Gateways,
		config.Gateway{ID: "gateway-ext", Name: "Gateway Ext", Kind: "openai", Enabled: true, External: true},
		config.Gateway{ID: "rig-ext", Name: "Rig Ext", Kind: "rig", Enabled: true, External: true,
			StateURL: state.url()},
	)
	env := newTestEnv(t, cfg)
	fuExt := newFakeUpstream(t, []upstream.ModelInfo{
		{ID: "model-x"}, {ID: "model-y"}, {ID: "model-z"},
	}, nil)
	fuRig := newFakeUpstream(t, []upstream.ModelInfo{
		{ID: "model-a"}, {ID: "model-b"},
	}, nil)
	env.wire(t, map[string]string{
		"gateway-ext": fuExt.url(),
		"rig-ext":     fuRig.url(),
	}, nil)
	env.refresh(t)

	got := rigListed(t, env, "gateway-ext")
	if len(got) != 3 || got[0] != "gateway-ext/model-x" || got[2] != "gateway-ext/model-z" {
		t.Fatalf("external gateway models = %v, want the full catalog", got)
	}
	// The rig-kind external gateway: active-only (model-b loaded).
	got = rigListed(t, env, "rig-ext")
	if len(got) != 1 || got[0] != "rig-ext/model-b" {
		t.Fatalf("rig-kind external gateway models = %v, want [rig-ext/model-b]", got)
	}
}

// TestModelsRigHidingRulesUnchanged: the enabled / kill-switch rules
// keep hiding a rig gateway exactly as before the active-only decision.
func TestModelsRigHidingRulesUnchanged(t *testing.T) {
	state := newFakeRigWeb(t, loadedRigState)
	cfg := testConfig()
	cfg.Gateways = append(cfg.Gateways,
		config.Gateway{ID: "rig-off", Name: "Rig Off", Kind: "rig", Enabled: false,
			StateURL: state.url()},
		config.Gateway{ID: "rig-ext", Name: "Rig Ext", Kind: "rig", Enabled: true,
			External: true, StateURL: state.url()},
	)
	env := newTestEnv(t, cfg)
	fuOff := newFakeUpstream(t, []upstream.ModelInfo{{ID: "model-a"}}, nil)
	fuExt := newFakeUpstream(t, []upstream.ModelInfo{{ID: "model-a"}, {ID: "model-b"}}, nil)
	// wire() runs one discovery cycle: only the enabled rig gateway
	// polls the state endpoint.
	env.wire(t, map[string]string{
		"rig-off": fuOff.url(),
		"rig-ext": fuExt.url(),
	}, nil)

	// The disabled rig gateway never lists, even with a loaded state.
	if got := rigListed(t, env, "rig-off"); len(got) != 0 {
		t.Fatalf("disabled rig gateway listed %v, want none", got)
	}
	if hits := state.hits.Load(); hits != 1 {
		t.Fatalf("state endpoint hits = %d, want 1 (only the enabled rig gateway polls)", hits)
	}

	// The kill-switch closed hides the external rig gateway (the rule
	// reads the config snapshot at serve time, no refresh needed).
	cfg.Policy.ExternalEnabled = false
	if got := rigListed(t, env, "rig-ext"); len(got) != 0 {
		t.Fatalf("external rig gateway listed while external_enabled=false = %v, want none", got)
	}
}
