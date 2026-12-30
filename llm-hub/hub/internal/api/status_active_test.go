// status_active_test.go — the active-only inventory on GET /api/status
// (owner decision 2026-12-30): the model rows carry the same projection
// GET /v1/models serves, so the web «Модели» section shows only the
// active models. The test drives both endpoints through one stack and
// asserts the projections agree — resolved state, state-fetch fallback
// and the gateway-down gate. It also pins the hidden_models parity on
// the external gateway rows: the status rows, GET /v1/models and the
// monitor state drop exactly the hidden models, in both entry forms —
// and the routes block of both public reads drops the rows whose
// resolved model is hidden (audit cycle 3, N132).

package api

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"llm-hub/internal/config"
	"llm-hub/internal/router"
)

// loadedRigState is the fake rig-web /api/state body of a loaded engine
// holding model-b.
const loadedRigState = `{"strata":{"engine":{"up":true,"state":"loaded","model_id":"model-b"}}}`

// fakeRigWebSrv serves a mutable /api/state body and counts the hits.
type fakeRigWebSrv struct {
	mu     sync.Mutex
	body   string
	hits   atomic.Int32
	server *httptest.Server
}

func newFakeRigWebSrv(t *testing.T, body string) *fakeRigWebSrv {
	t.Helper()
	r := &fakeRigWebSrv{body: body}
	r.server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		r.hits.Add(1)
		if req.URL.Path != "/api/state" {
			t.Errorf("path = %q, want /api/state", req.URL.Path)
		}
		r.mu.Lock()
		b := r.body
		r.mu.Unlock()
		_, _ = io.WriteString(w, b)
	}))
	t.Cleanup(r.server.Close)
	return r
}

// close shuts the state endpoint down (the fetches start failing).
func (r *fakeRigWebSrv) close() { r.server.Close() }

// newRigStack starts the fake rig gateway (GET /v1/models over
// model-a/model-b) and the fake rig-web (GET /api/state); it returns
// the gateway base_url and the state endpoint server.
func newRigStack(t *testing.T) (gwURL string, state *fakeRigWebSrv) {
	t.Helper()
	gw := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/v1/models" {
			http.NotFound(w, r)
			return
		}
		_, _ = io.WriteString(w, `{"object":"list","data":[{"id":"model-a"},{"id":"model-b","context_length":222}]}`)
	}))
	t.Cleanup(gw.Close)
	state = newFakeRigWebSrv(t, loadedRigState)
	return gw.URL + "/v1", state
}

// statusRigVariants returns the model row ids of one gateway as
// GET /api/status lists them.
func statusRigVariants(t *testing.T, ts *testStack, gwID string) []string {
	t.Helper()
	resp := ts.do("GET", "/api/status", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/status = %d, want 200", resp.status)
	}
	var st statusResponse
	decode(t, resp, &st)
	var out []string
	for _, m := range st.Models {
		if m.Gateway == gwID {
			out = append(out, m.ID)
		}
	}
	return out
}

// v1RigVariants returns the model ids of one gateway as GET /v1/models
// lists them.
func v1RigVariants(t *testing.T, ts *testStack, gwID string) []string {
	t.Helper()
	resp := ts.do("GET", "/v1/models", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /v1/models = %d, want 200", resp.status)
	}
	var v1 struct {
		Data []struct {
			ID      string `json:"id"`
			OwnedBy string `json:"owned_by"`
		} `json:"data"`
	}
	if err := json.Unmarshal(resp.body, &v1); err != nil {
		t.Fatalf("decode /v1/models: %v", err)
	}
	var out []string
	for _, m := range v1.Data {
		if m.OwnedBy == gwID {
			out = append(out, m.ID)
		}
	}
	return out
}

// monitorVariants returns the model row ids of one gateway as
// GET /api/monitor/state lists them.
func monitorVariants(t *testing.T, ts *testStack, gwID string) []string {
	t.Helper()
	resp := ts.do("GET", "/api/monitor/state", nil, ts.monitorHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/monitor/state = %d, want 200", resp.status)
	}
	var st monitorState
	decode(t, resp, &st)
	var out []string
	for _, m := range st.Models {
		if m.Gateway == gwID {
			out = append(out, m.ID)
		}
	}
	return out
}

// TestStatusRigActiveOnlyMatchesV1Models: the status projection and the
// /v1/models projection agree on the active-only inventory — the
// resolved loaded model, the fallback pick when the state fetch fails,
// and zero models while the gateway is down. The non-rig rows stay
// untouched.
func TestStatusRigActiveOnlyMatchesV1Models(t *testing.T) {
	gwURL, state := newRigStack(t)
	stateURL := state.server.URL + "/api/state"
	ts := newStack(t, baseConfig(func(cfg *config.Config) {
		cfg.Gateways = append(cfg.Gateways, config.Gateway{
			ID: "local-rig", Name: "Local rig", Kind: "rig",
			BaseURL: gwURL, Enabled: true, StateURL: stateURL,
			TimeoutS: 10, ConnectTimeoutS: 5, Weight: 1,
		})
		// The alias chain makes both rig models known to the router,
		// so the projection has rows to filter either way.
		cfg.Aliases = append(cfg.Aliases, config.Alias{
			ID: "rig-alias", Strategy: "priority",
			Chain: []string{"local-rig/model-a", "local-rig/model-b"},
		})
	}))
	ts.clients.Apply(ts.mgr.Snapshot().Gateways, nil)
	ts.discovery.Refresh(t.Context())

	// Both models carry health rows; the probes last saw model-a
	// healthy (the fallback pick when the state fails).
	ts.router.ReportProbe("local-rig", "model-b", true, 5)
	time.Sleep(2 * time.Millisecond)
	ts.router.ReportProbe("local-rig", "model-a", true, 5)

	// Phase 1 — resolved state: exactly the loaded model on BOTH
	// endpoints (the state wins over the probe history).
	if got := statusRigVariants(t, ts, "local-rig"); len(got) != 1 || got[0] != "local-rig/model-b" {
		t.Fatalf("status rig rows = %v, want [local-rig/model-b]", got)
	}
	if got := v1RigVariants(t, ts, "local-rig"); len(got) != 1 || got[0] != "local-rig/model-b" {
		t.Fatalf("/v1/models rig entries = %v, want [local-rig/model-b]", got)
	}
	// The non-rig rows stay untouched (the alias chain variants).
	if got := statusRigVariants(t, ts, "gateway-a"); len(got) != 1 || got[0] != "gateway-a/model-pro" {
		t.Fatalf("status gateway-a rows = %v, want [gateway-a/model-pro]", got)
	}

	// Phase 2 — state fetch failure (the endpoint is gone): both
	// endpoints fall back to the health-gated discovered list and keep
	// the last-healthy model-a.
	ts.discovery.Refresh(t.Context()) // the cache warms while it still can
	state.close()
	ts.discovery.Refresh(t.Context())
	if got := statusRigVariants(t, ts, "local-rig"); len(got) != 1 || got[0] != "local-rig/model-a" {
		t.Fatalf("status rig rows after the state fetch failed = %v, want [local-rig/model-a] (last healthy)", got)
	}
	if got := v1RigVariants(t, ts, "local-rig"); len(got) != 1 || got[0] != "local-rig/model-a" {
		t.Fatalf("/v1/models rig entries after the state fetch failed = %v, want [local-rig/model-a]", got)
	}

	// Phase 3 — gateway down (fail_threshold failures): both endpoints
	// list zero rig models (engine down).
	ts.router.ReportProbe("local-rig", "model-a", false, 0)
	ts.router.ReportProbe("local-rig", "model-a", false, 0)
	if got := statusRigVariants(t, ts, "local-rig"); len(got) != 0 {
		t.Fatalf("status rig rows with the gateway down = %v, want none", got)
	}
	if got := v1RigVariants(t, ts, "local-rig"); len(got) != 0 {
		t.Fatalf("/v1/models rig entries with the gateway down = %v, want none", got)
	}
}

// TestStatusHiddenExternalParity: the hidden_models filter reaches the
// external dashboard rows (owner decision 2026-12-30): a hidden model
// is absent from BOTH the /api/status rows and GET /v1/models (and
// from the monitor state), every other model of the same gateway stays
// listed, and the rig path is unchanged by the external hidden lists.
// Both entry forms hide: gateway-a hides «gateway-a/model-x» qualified,
// gateway-b hides «model-y» bare.
func TestStatusHiddenExternalParity(t *testing.T) {
	gwURL, state := newRigStack(t)
	// The fake external gateway serves the same catalog to both
	// external gateways: model-x stays visible, model-y hides.
	ext := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/v1/models" {
			http.NotFound(w, r)
			return
		}
		_, _ = io.WriteString(w, `{"object":"list","data":[{"id":"model-x"},{"id":"model-y"}]}`)
	}))
	t.Cleanup(ext.Close)

	ts := newStack(t, baseConfig(func(cfg *config.Config) {
		cfg.Gateways[0].BaseURL = ext.URL + "/v1"
		cfg.Gateways[0].HiddenModels = []string{"gateway-a/model-x"}
		cfg.Gateways[1].BaseURL = ext.URL + "/v1"
		cfg.Gateways[1].HiddenModels = []string{"model-y"}
		cfg.Gateways = append(cfg.Gateways, config.Gateway{
			ID: "local-rig", Name: "Local rig", Kind: "rig",
			BaseURL: gwURL, Enabled: true, StateURL: state.server.URL + "/api/state",
			TimeoutS: 10, ConnectTimeoutS: 5, Weight: 1,
		})
		// The alias chain makes both rig models known to the router;
		// the external rows come from the probes below.
		cfg.Aliases = []config.Alias{
			{ID: "rig-alias", Strategy: "priority",
				Chain: []string{"local-rig/model-a", "local-rig/model-b"}},
		}
	}))
	ts.clients.Apply(ts.mgr.Snapshot().Gateways, nil)
	ts.discovery.Refresh(t.Context())

	// The probes make the discovered external models known to the
	// router (the status rows exist), like the production probes do.
	ts.router.ReportProbe("gateway-a", "model-x", true, 5)
	ts.router.ReportProbe("gateway-a", "model-y", true, 5)
	ts.router.ReportProbe("gateway-b", "model-x", true, 5)
	ts.router.ReportProbe("gateway-b", "model-y", true, 5)

	// The hidden models are absent from the status rows — both entry
	// forms — the visible ones and the rig path stay unchanged.
	if got := statusRigVariants(t, ts, "gateway-a"); len(got) != 1 || got[0] != "gateway-a/model-y" {
		t.Fatalf("status gateway-a rows = %v, want [gateway-a/model-y] (model-x hidden)", got)
	}
	if got := statusRigVariants(t, ts, "gateway-b"); len(got) != 1 || got[0] != "gateway-b/model-x" {
		t.Fatalf("status gateway-b rows = %v, want [gateway-b/model-x] (model-y hidden)", got)
	}
	if got := statusRigVariants(t, ts, "local-rig"); len(got) != 1 || got[0] != "local-rig/model-b" {
		t.Fatalf("status rig rows = %v, want [local-rig/model-b] (unchanged)", got)
	}
	// GET /v1/models agrees: the same models are missing there.
	if got := v1RigVariants(t, ts, "gateway-a"); len(got) != 1 || got[0] != "gateway-a/model-y" {
		t.Fatalf("/v1/models gateway-a entries = %v, want [gateway-a/model-y]", got)
	}
	if got := v1RigVariants(t, ts, "gateway-b"); len(got) != 1 || got[0] != "gateway-b/model-x" {
		t.Fatalf("/v1/models gateway-b entries = %v, want [gateway-b/model-x]", got)
	}
	if got := v1RigVariants(t, ts, "local-rig"); len(got) != 1 || got[0] != "local-rig/model-b" {
		t.Fatalf("/v1/models rig entries = %v, want [local-rig/model-b] (unchanged)", got)
	}
	// The monitor state hides exactly the same models.
	if got := monitorVariants(t, ts, "gateway-a"); len(got) != 1 || got[0] != "gateway-a/model-y" {
		t.Fatalf("monitor gateway-a rows = %v, want [gateway-a/model-y] (model-x hidden)", got)
	}
	if got := monitorVariants(t, ts, "gateway-b"); len(got) != 1 || got[0] != "gateway-b/model-x" {
		t.Fatalf("monitor gateway-b rows = %v, want [gateway-b/model-x] (model-y hidden)", got)
	}
}

// TestStatusHiddenRoutesParity is the routes-block half of the
// hidden-models parity (audit cycle 3, N132): RouteInfo.Model carries
// the variant an alias currently resolves to, refreshed on every
// routing decision — a hidden model an alias routes to must be absent
// from the routes block of BOTH public reads (exactly as its Models
// rows are absent), while the visible routes stay listed and the rig
// path is unchanged. Both entry forms hide: gateway-a hides
// «gateway-a/model-x» qualified, gateway-b hides «model-y» bare.
func TestStatusHiddenRoutesParity(t *testing.T) {
	gwURL, state := newRigStack(t)
	// The fake external gateway serves the same catalog to both
	// external gateways: model-x and model-y.
	ext := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/v1/models" {
			http.NotFound(w, r)
			return
		}
		_, _ = io.WriteString(w, `{"object":"list","data":[{"id":"model-x"},{"id":"model-y"}]}`)
	}))
	t.Cleanup(ext.Close)

	ts := newStack(t, baseConfig(func(cfg *config.Config) {
		cfg.Gateways[0].BaseURL = ext.URL + "/v1"
		cfg.Gateways[0].HiddenModels = []string{"gateway-a/model-x"}
		cfg.Gateways[1].BaseURL = ext.URL + "/v1"
		cfg.Gateways[1].HiddenModels = []string{"model-y"}
		cfg.Gateways = append(cfg.Gateways, config.Gateway{
			ID: "local-rig", Name: "Local rig", Kind: "rig",
			BaseURL: gwURL, Enabled: true, StateURL: state.server.URL + "/api/state",
			TimeoutS: 10, ConnectTimeoutS: 5, Weight: 1,
		})
		// One alias per assertion: two route to a model their gateway
		// hides (both entry forms), one to a visible model, one to the
		// rig.
		cfg.Aliases = []config.Alias{
			{ID: "route-hidden", Strategy: "priority",
				Chain: []string{"gateway-a/model-x"}},
			{ID: "route-hidden-bare", Strategy: "priority",
				Chain: []string{"gateway-b/model-y"}},
			{ID: "route-visible", Strategy: "priority",
				Chain: []string{"gateway-b/model-x"}},
			{ID: "rig-alias", Strategy: "priority",
				Chain: []string{"local-rig/model-b"}},
		}
	}))
	ts.clients.Apply(ts.mgr.Snapshot().Gateways, nil)
	ts.discovery.Refresh(t.Context())

	// Record one routing decision per alias — the call the proxy makes
	// per request — so the routes block carries all four rows before
	// the filter sees them.
	for _, alias := range []string{"route-hidden", "route-hidden-bare", "route-visible", "rig-alias"} {
		if _, err := ts.router.Select(alias, router.SessionKeyResult{}); err != nil {
			t.Fatalf("router.Select(%q): %v", alias, err)
		}
	}

	// Both public reads carry the same filtered routes block and the
	// same hidden-free model rows — anonymously, the leak surface of
	// N132.
	for _, ep := range []string{"/api/status", "/api/monitor/state"} {
		resp := ts.do("GET", ep, nil, nil)
		if resp.status != http.StatusOK {
			t.Fatalf("GET %s = %d, want 200", ep, resp.status)
		}
		var payload struct {
			Routes []router.RouteInfo   `json:"routes"`
			Models []router.ModelStatus `json:"models"`
		}
		decode(t, resp, &payload)

		// The hidden routes are gone — both entry forms.
		for _, row := range payload.Routes {
			if (row.Gateway == "gateway-a" && row.Model == "model-x") ||
				(row.Gateway == "gateway-b" && row.Model == "model-y") {
				t.Errorf("%s routes leak the hidden model: %+v", ep, row)
			}
		}
		aliasOf := map[string]string{}
		for _, row := range payload.Routes {
			aliasOf[row.Alias] = row.Gateway + "/" + row.Model
		}
		if _, ok := aliasOf["route-hidden"]; ok {
			t.Errorf("%s keeps the hidden route-hidden row", ep)
		}
		if _, ok := aliasOf["route-hidden-bare"]; ok {
			t.Errorf("%s keeps the hidden route-hidden-bare row", ep)
		}
		// The visible route stays listed ...
		if got := aliasOf["route-visible"]; got != "gateway-b/model-x" {
			t.Errorf("%s visible route = %q, want gateway-b/model-x", ep, got)
		}
		// ... and the rig path is unchanged.
		if got := aliasOf["rig-alias"]; got != "local-rig/model-b" {
			t.Errorf("%s rig route = %q, want local-rig/model-b (unchanged)", ep, got)
		}

		// The Models rows drop the hidden models too (the existing
		// listing filter, pinned together with the routes block), the
		// visible and the rig models stay listed.
		var seenVisible, seenRig bool
		for _, m := range payload.Models {
			if (m.Gateway == "gateway-a" && m.ID == "gateway-a/model-x") ||
				(m.Gateway == "gateway-b" && m.ID == "gateway-b/model-y") {
				t.Errorf("%s models leak the hidden model: %+v", ep, m)
			}
			seenVisible = seenVisible || m.ID == "gateway-b/model-x"
			seenRig = seenRig || m.ID == "local-rig/model-b"
		}
		if !seenVisible {
			t.Errorf("%s models miss the visible gateway-b/model-x", ep)
		}
		if !seenRig {
			t.Errorf("%s models miss the rig model local-rig/model-b", ep)
		}
	}
}
