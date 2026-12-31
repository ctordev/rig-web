// server_test.go — shared test helpers plus the core assembly tests:
// the route tree registration, the wire DTO converters, the unknown-
// path envelope and the composition-root Mount contract.

package api

import (
	"bytes"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"llm-hub/internal/auth"
	"llm-hub/internal/config"
	"llm-hub/internal/events"
	"llm-hub/internal/probes"
	"llm-hub/internal/proxy"
	"llm-hub/internal/relay"
	"llm-hub/internal/router"
	"llm-hub/internal/upstream"
	"llm-hub/internal/usage"
)

// Obviously fake test credentials (repo rule: fake values only).
const (
	testAdminToken   = "test-admin-token-not-real"
	testMonitorToken = "test-monitor-token-not-real"
)

// stackOpts tunes the shared test stack.
type stackOpts struct {
	// mutate adjusts the base config before the manager loads it.
	mutate func(*config.Config)
	// noAdmin / noMonitor run the hub in the fail-closed mode of the
	// affected credential (§10.1).
	noAdmin   bool
	noMonitor bool
}

// testStack is one fully constructed server with its collaborators.
type testStack struct {
	t         *testing.T
	srv       *Server
	mgr       *config.Manager
	journal   *usage.Journal
	router    *router.Router
	clients   *upstream.Manager
	discovery *upstream.Discovery
	dir       string
}

// newStack builds the whole dependency graph over a temp config file
// and a temp journal database: the same construction order the
// composition root uses (A.13), minus the listeners.
func newStack(t *testing.T, opts stackOpts) *testStack {
	t.Helper()
	dir := t.TempDir()

	cfg := config.Defaults()
	cfg.TLS.Enabled = false // the api tests never serve TLS
	if opts.mutate != nil {
		opts.mutate(&cfg)
	}
	data, err := json.MarshalIndent(&cfg, "", "  ")
	if err != nil {
		t.Fatalf("marshal base config: %v", err)
	}
	cfgPath := filepath.Join(dir, "config.json")
	if err := os.WriteFile(cfgPath, data, 0o600); err != nil {
		t.Fatalf("write config: %v", err)
	}
	mgr, err := config.NewManager(cfgPath)
	if err != nil {
		t.Fatalf("NewManager: %v", err)
	}

	env := func(key string) string {
		switch key {
		case "LLM_HUB_ADMIN_TOKEN":
			if opts.noAdmin {
				return ""
			}
			return testAdminToken
		case "LLM_HUB_MONITOR_TOKEN":
			if opts.noMonitor {
				return ""
			}
			return testMonitorToken
		}
		return ""
	}
	checker := auth.NewChecker(mgr, env)
	// Production default TTL (config.Defaults: session_ttl_s=0): the
	// store treats a non-positive TTL as no forced expiry — sessions
	// live until logout or revocation. The expiry behaviour itself is
	// covered by the auth package tests (both TTL modes).
	sessions := auth.NewSessions(0)
	throttle := auth.NewThrottle(cfg.Limits.AuthThrottle.AttemptsPerMinute)

	journal, err := usage.Open(filepath.Join(dir, "usage.db"), mgr)
	if err != nil {
		t.Fatalf("usage.Open: %v", err)
	}
	t.Cleanup(func() { journal.Close() })

	clients := upstream.NewManager()
	discovery := upstream.NewDiscovery(clients, mgr, 60*time.Second)
	hub := events.NewHub(cfg.Limits.SSEClientsMax)
	pub := hub.Publisher()
	rt := router.New(mgr, journal, pub)
	v1 := proxy.New(proxy.Deps{
		Cfg:       mgr,
		Router:    rt,
		Clients:   clients,
		Discovery: discovery,
		Journal:   journal,
		Pub:       pub,
	})
	scheduler := probes.New(mgr, clients, discovery, rt, journal, pub)
	relayClient := relay.New(mgr, slog.New(slog.NewTextHandler(io.Discard, nil)))

	srv := NewServer(Deps{
		Cfg:       mgr,
		Auth:      checker,
		Sessions:  sessions,
		Throttle:  throttle,
		Router:    rt,
		Usage:     journal,
		Discovery: discovery,
		Probes:    scheduler,
		Proxy:     v1,
		V1:        v1,
		Relay:     relayClient,
		Hub:       hub,
		History:   journal,
	})
	return &testStack{t: t, srv: srv, mgr: mgr, journal: journal, router: rt,
		clients: clients, discovery: discovery, dir: dir}
}

// testResp is one served response.
type testResp struct {
	status int
	body   []byte
	header http.Header
}

// do serves one request through the route tree. A nil body sends no
// payload; a string body is sent verbatim; anything else is marshalled
// as JSON.
func (ts *testStack) do(method, target string, body any, hdr map[string]string) testResp {
	var rdr io.Reader
	if body != nil {
		switch b := body.(type) {
		case []byte:
			rdr = bytes.NewReader(b)
		case string:
			rdr = strings.NewReader(b)
		default:
			data, err := json.Marshal(b)
			if err != nil {
				ts.t.Fatalf("marshal body: %v", err)
			}
			rdr = bytes.NewReader(data)
		}
	}
	req := httptest.NewRequest(method, target, rdr)
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	for k, v := range hdr {
		req.Header.Set(k, v)
	}
	rec := httptest.NewRecorder()
	ts.srv.Handler().ServeHTTP(rec, req)
	return testResp{status: rec.Code, body: rec.Body.Bytes(), header: rec.Header()}
}

// adminHdr is the admin Bearer credential header set.
func (ts *testStack) adminHdr() map[string]string {
	return map[string]string{"Authorization": "Bearer " + testAdminToken}
}

// monitorHdr is the monitor Bearer credential header set.
func (ts *testStack) monitorHdr() map[string]string {
	return map[string]string{"Authorization": "Bearer " + testMonitorToken}
}

// decode unmarshals the response body into v.
func decode(t *testing.T, resp testResp, v any) {
	t.Helper()
	if err := json.Unmarshal(resp.body, v); err != nil {
		t.Fatalf("decode body %q: %v", string(resp.body), err)
	}
}

// ptrS returns a pointer to s.
func ptrS(s string) *string { return &s }

// ptrI64 returns a pointer to v.
func ptrI64(v int64) *int64 { return &v }

// auditDiffField mirrors usage.DiffField for the test assertions.
type auditDiffField = usage.DiffField

// probeResultView decodes probes.ProbeResult without importing probes
// into the assertion path.
type probeResultView struct {
	OK        bool    `json:"ok"`
	LatencyMs float64 `json:"latency_ms"`
	Error     *string `json:"error"`
}

// assertAuditHas fetches the audit trail and asserts that at least one
// row matches the method, the path and the diff predicate.
func assertAuditHas(t *testing.T, ts *testStack, method, path string, match func(map[string]auditDiffField) bool) {
	t.Helper()
	resp := ts.do("GET", "/api/audit?limit=100", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/audit = %d, want 200", resp.status)
	}
	var rows []auditJSON
	decode(t, resp, &rows)
	for _, row := range rows {
		if row.Method == method && row.Path == path && match(row.Diff) {
			return
		}
	}
	t.Fatalf("no audit row for %s %s matching the diff predicate", method, path)
}

// baseConfig adds the two example gateways and one alias the §5.2
// examples use (gateway-a/gateway-b only — repo naming rule). The
// objects are COMPLETE on purpose: the file format applies the §5.2
// element defaults only to fields absent from the file, and the config
// writer marshals every field — a partial fixture would freeze zero
// values into the loaded snapshot.
func baseConfig(mutate func(*config.Config)) stackOpts {
	return stackOpts{mutate: func(cfg *config.Config) {
		cfg.Gateways = []config.Gateway{
			{
				ID:              "gateway-a",
				Name:            "Gateway A",
				Kind:            "openai",
				BaseURL:         "http://127.0.0.1:9/v1",
				Enabled:         true,
				TimeoutS:        120,
				ConnectTimeoutS: 5,
				Weight:          1,
			},
			{
				ID:              "gateway-b",
				Name:            "Gateway B",
				Kind:            "openai",
				BaseURL:         "http://127.0.0.1:9/v1",
				Paid:            true,
				Enabled:         true,
				TimeoutS:        120,
				ConnectTimeoutS: 5,
				Weight:          1,
			},
		}
		cfg.Aliases = []config.Alias{
			{
				ID:       "smart",
				Strategy: "priority",
				Chain:    []string{"gateway-a/model-pro", "gateway-b/model-pro"},
				Session: config.Session{
					Affinity: "auto",
					TTLIdleS: 1800,
					TTLMaxS:  86400,
				},
			},
		}
		if mutate != nil {
			mutate(cfg)
		}
	}}
}

// ---------------------------------------------------------------------
// core assembly tests

func TestHandlerReturnsRouteTree(t *testing.T) {
	ts := newStack(t, stackOpts{})
	if ts.srv.Handler() == nil {
		t.Fatal("Handler() = nil")
	}
	// Mount registers the same tree onto a composition-root mux.
	mux := http.NewServeMux()
	ts.srv.Mount(mux)
	rec := httptest.NewRecorder()
	mux.ServeHTTP(rec, httptest.NewRequest("GET", "/api/nope", nil))
	if rec.Code != http.StatusUnauthorized {
		t.Fatalf("Mount'd mux GET /api/nope = %d, want 401 (admin scope first)", rec.Code)
	}
}

func TestSessionJSONFrom(t *testing.T) {
	got := SessionJSONFrom(router.SessionInfo{
		Key:        "abcd1234",
		Ephemeral:  true,
		Alias:      "smart",
		Gateway:    "gateway-a",
		Model:      "model-pro",
		FirstTS:    1798766400,
		LastTS:     1798766500,
		Requests:   7,
		Tokens:     350,
		AgentClass: "scout",
	})
	want := SessionJSON{
		Key:        "abcd1234",
		Ephemeral:  true,
		Alias:      "smart",
		Gateway:    "gateway-a",
		Model:      "model-pro",
		FirstTS:    time.Unix(1798766400, 0).Format(time.RFC3339),
		LastTS:     time.Unix(1798766500, 0).Format(time.RFC3339),
		Requests:   7,
		Tokens:     350,
		AgentClass: "scout",
	}
	if got != want {
		t.Fatalf("SessionJSONFrom = %+v, want %+v", got, want)
	}
	// AgentClass is never omitempty: an empty class marshals as "".
	empty := got
	empty.AgentClass = ""
	data, err := json.Marshal(empty)
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	if !strings.Contains(string(data), `"agent_class":""`) {
		t.Fatalf("agent_class missing on the wire: %s", data)
	}
}

func TestSwitchJSONFrom(t *testing.T) {
	got := SwitchJSONFrom(events.SwitchEvent{
		TS:     1798766400,
		Alias:  "smart",
		From:   "gateway-b/model-pro",
		To:     "gateway-a/model-pro",
		Reason: "failover",
	})
	if got.TS != time.Unix(1798766400, 0).Format(time.RFC3339) {
		t.Fatalf("TS = %q, want RFC3339", got.TS)
	}
	if got.Alias != "smart" || got.From != "gateway-b/model-pro" ||
		got.To != "gateway-a/model-pro" || got.Reason != "failover" {
		t.Fatalf("SwitchJSONFrom lost fields: %+v", got)
	}
}

func TestUnknownAPIPathAnswers404(t *testing.T) {
	ts := newStack(t, stackOpts{})
	// The catch-alls sit in the admin scope: an unauthenticated probe
	// answers 401 before the envelope.
	rec := httptest.NewRecorder()
	ts.srv.Handler().ServeHTTP(rec, httptest.NewRequest("GET", "/api/definitely-not-here", nil))
	if rec.Code != http.StatusUnauthorized {
		t.Fatalf("unauthenticated unknown path = %d, want 401", rec.Code)
	}
	// Authenticated: the B.20 envelope answers 404.
	resp := ts.do("GET", "/api/definitely-not-here", nil, ts.adminHdr())
	if resp.status != http.StatusNotFound {
		t.Fatalf("unknown path = %d, want 404", resp.status)
	}
	var eb ErrorBody
	decode(t, resp, &eb)
	if eb.Error != "not_found" {
		t.Fatalf("error code = %q, want not_found", eb.Error)
	}
	// Wrong method on a known path lands in the catch-all too.
	resp = ts.do("PUT", "/api/gateways", map[string]any{}, ts.adminHdr())
	if resp.status != http.StatusNotFound {
		t.Fatalf("PUT /api/gateways = %d, want 404 (catch-all)", resp.status)
	}
}

func TestV1OpenModeWithoutCredentials(t *testing.T) {
	// /v1 without any credential configured is the documented local
	// mode (§6.1): the proxy answers its own envelope.
	ts := newStack(t, stackOpts{noAdmin: true, noMonitor: true})
	rec := httptest.NewRecorder()
	ts.srv.Handler().ServeHTTP(rec, httptest.NewRequest("GET", "/v1/models", nil))
	if rec.Code != http.StatusOK {
		t.Fatalf("open-mode /v1/models = %d, want 200 (body %q)", rec.Code, rec.Body.String())
	}
}

// ---------------------------------------------------------------------
// the route-table walk guard (the rig-web test_qa13_auth.py spirit)

// TestRouteClassificationGuard walks EVERY registered route pattern and
// pins the owner decision 2026-12-30 auth split in one place: each
// route must classify against the publicReads table (scopes.go); every
// /api route lands on public or admin (the login entry keeps its
// dedicated credential scope — the owner decision keeps it unchanged);
// an unclassified pattern fails the test. The sweep then probes every
// registered /api GET route anonymously: a public route must not answer
// 401, a non-public route must answer 401 — a new route can never slip
// into either side unnoticed.
func TestRouteClassificationGuard(t *testing.T) {
	// The anonymous sweep carries NO credential, so under the passive
	// rule (owner decision 2026-12-31) it never feeds the §10.1
	// throttle: the default budget cannot be tripped by the walk.
	ts := newStack(t, stackOpts{})

	// 1. Classification of the registered tree.
	registered := map[string]bool{}
	for _, pattern := range ts.srv.routes {
		if registered[pattern] {
			t.Fatalf("route %q registered twice", pattern)
		}
		registered[pattern] = true

		scope := routeScopeOf(pattern)
		if scope == "" {
			t.Fatalf("route %q is unclassified by the auth-split table (scopes.go)", pattern)
		}
		_, path, _ := strings.Cut(pattern, " ")
		if !strings.HasPrefix(path, "/api") {
			continue // /v1 (proxy) and /debug/pprof keep their dedicated scopes
		}
		switch scope {
		case scopePublic, scopeAdmin:
			// classified by the split table
		case scopeLogin:
			// the login entry keeps its dedicated credential scope —
			// the owner decision keeps it on the admin side, unchanged
		default:
			t.Fatalf("route %q classifies as %q: the split admits only "+
				"public or admin /api routes — classify it explicitly in "+
				"publicReads or keep it locked", pattern, scope)
		}
	}

	// 2. The table pins against the tree: every publicReads entry must
	// be a registered route (a renamed route fails here until the
	// table follows).
	for key := range publicReads {
		if !registered[key] {
			t.Fatalf("publicReads carries %q, which is not a registered route", key)
		}
	}

	// 3. The anonymous sweep of every registered /api GET route.
	for _, pattern := range ts.srv.routes {
		method, path, hasMethod := strings.Cut(pattern, " ")
		if !hasMethod || method != http.MethodGet || !strings.HasPrefix(path, "/api") {
			continue
		}
		// The two SSE streams are swept by TestPublicEventsStreamHeaders
		// in middleware_test.go (a recorder would block on the stream).
		if path == "/api/events" || path == "/api/monitor/events" {
			continue
		}
		target := strings.ReplaceAll(path, "{id}", "x1")
		r := ts.do("GET", target, nil, nil)
		if publicReads[pattern] {
			if r.status == http.StatusUnauthorized {
				t.Fatalf("public route %q answered 401 anonymously, want a public outcome", pattern)
			}
		} else if r.status != http.StatusUnauthorized {
			t.Fatalf("route %q keeps the admin scope but answered %d anonymously, want 401",
				pattern, r.status)
		}
	}
}
