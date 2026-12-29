// handler_test.go — shared test helpers (fake config source, fake
// gateways over httptest, recording publisher, journal row queries)
// plus the end-to-end handler tests: the /v1/models listing, the SSE
// and buffered passthrough, the measurements and their journal rows,
// the failover rules, the filter_request rebuild, the error codes and
// bodies of Appendix B B.20.
//
// Every upstream is a fake (httptest); no test touches a live gateway.

package proxy

import (
	"bytes"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	_ "modernc.org/sqlite"

	"llm-hub/internal/auth"
	"llm-hub/internal/config"
	"llm-hub/internal/events"
	"llm-hub/internal/router"
	"llm-hub/internal/upstream"
	"llm-hub/internal/usage"
)

// ---------------------------------------------------------------------------
// helpers
// ---------------------------------------------------------------------------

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

// recPub records the published events.
type recPub struct {
	mu        sync.Mutex
	toolCalls []events.ToolCallEvent
}

func (p *recPub) Point(events.Point)        {}
func (p *recPub) Status(events.StatusEvent) {}
func (p *recPub) Switch(events.SwitchEvent) {}
func (p *recPub) ToolCall(ev events.ToolCallEvent) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.toolCalls = append(p.toolCalls, ev)
}

func (p *recPub) calls() []events.ToolCallEvent {
	p.mu.Lock()
	defer p.mu.Unlock()
	return append([]events.ToolCallEvent{}, p.toolCalls...)
}

// fakeBudgets is a router.BudgetSource over a fixed exhaustion set.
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

// fakeUpstream is one fake gateway: it serves /models (a fixed list)
// and delegates /chat/completions to the scripted handler, counting
// the chat requests and remembering every request body.
type fakeUpstream struct {
	server     *httptest.Server
	mu         sync.Mutex
	chatCount  int
	chatBodies []string
	chatFn     func(w http.ResponseWriter, r *http.Request)
}

func newFakeUpstream(t *testing.T, models []upstream.ModelInfo, chatFn func(w http.ResponseWriter, r *http.Request)) *fakeUpstream {
	t.Helper()
	fu := &fakeUpstream{chatFn: chatFn}
	fu.server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/models":
			w.Header().Set("Content-Type", "application/json")
			list := make([]map[string]any, 0, len(models))
			for _, m := range models {
				entry := map[string]any{"id": m.ID}
				if m.ContextLength > 0 {
					entry["context_length"] = m.ContextLength
				}
				list = append(list, entry)
			}
			body, _ := json.Marshal(map[string]any{"object": "list", "data": list})
			_, _ = w.Write(body)
		case "/chat/completions":
			raw, _ := io.ReadAll(r.Body)
			fu.mu.Lock()
			fu.chatCount++
			fu.chatBodies = append(fu.chatBodies, string(raw))
			fn := fu.chatFn
			fu.mu.Unlock()
			// Restore the body: the scripted handler reads it again.
			r.Body = io.NopCloser(bytes.NewReader(raw))
			fn(w, r)
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(fu.server.Close)
	return fu
}

func (fu *fakeUpstream) requests() int {
	fu.mu.Lock()
	defer fu.mu.Unlock()
	return fu.chatCount
}

func (fu *fakeUpstream) bodies() []string {
	fu.mu.Lock()
	defer fu.mu.Unlock()
	return append([]string{}, fu.chatBodies...)
}

func (fu *fakeUpstream) url() string { return fu.server.URL }

// sseFrame renders one SSE data frame.
func sseFrame(payload string) string {
	return "data: " + payload + "\n\n"
}

// contentChunk renders a chat.completion.chunk carrying a content delta.
func contentChunk(text string) string {
	v, _ := json.Marshal(text)
	return fmt.Sprintf(`{"object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":%s}}]}`, v)
}

// toolChunk renders a chat.completion.chunk carrying a tool-call delta.
func toolChunk(index int, id, name, arguments string) string {
	delta := map[string]any{"index": index}
	if id != "" {
		delta["id"] = id
	}
	fn := map[string]any{}
	if name != "" {
		fn["name"] = name
	}
	if arguments != "" {
		fn["arguments"] = arguments
	}
	delta["function"] = fn
	v, _ := json.Marshal(map[string]any{
		"object":  "chat.completion.chunk",
		"choices": []any{map[string]any{"index": 0, "delta": map[string]any{"tool_calls": []any{delta}}}},
	})
	return string(v)
}

// finishChunk renders a chunk carrying a finish_reason.
func finishChunk(reason string) string {
	return fmt.Sprintf(`{"object":"chat.completion.chunk","choices":[{"index":0,"delta":{},"finish_reason":%q}]}`, reason)
}

// usageChunk renders the final usage chunk.
func usageChunk(prompt, completion, cached int64) string {
	return fmt.Sprintf(`{"object":"chat.completion.chunk","choices":[],"usage":{"prompt_tokens":%d,"completion_tokens":%d,"prompt_tokens_details":{"cached_tokens":%d}}}`,
		prompt, completion, cached)
}

// testConfig builds the shared test configuration: two gateways and
// the "smart" alias over both (§5.3 conventions: gateway-a/gateway-b).
func testConfig() *config.Config {
	cfg := config.Defaults()
	cfg.Gateways = []config.Gateway{
		{ID: "gateway-a", Name: "Gateway A", Kind: "openai", BaseURL: "", Enabled: true},
		{ID: "gateway-b", Name: "Gateway B", Kind: "openai", BaseURL: "", Enabled: true},
	}
	cfg.Aliases = []config.Alias{
		{
			ID:       "smart",
			Strategy: "priority",
			Chain:    []string{"gateway-a/model-pro", "gateway-b/model-pro"},
		},
	}
	return &cfg
}

// testEnv is the wired test environment: config source, router, client
// manager, discovery, journal, recording publisher and the handler.
type testEnv struct {
	cfg     *fakeSource
	budgets *fakeBudgets
	router  *router.Router
	clients *upstream.Manager
	pub     *recPub
	journal *usage.Journal
	dbPath  string
	handler *Handler
}

func newTestEnv(t *testing.T, cfg *config.Config) *testEnv {
	t.Helper()
	src := &fakeSource{cfg: cfg}
	budgets := &fakeBudgets{exhausted: map[string]bool{}}
	pub := &recPub{}
	dbPath := filepath.Join(t.TempDir(), "usage.db")
	j, err := usage.Open(dbPath, src)
	if err != nil {
		t.Fatalf("usage.Open: %v", err)
	}
	t.Cleanup(func() { j.Close() })
	mgr := upstream.NewManager()
	mgr.Apply(cfg.Gateways, nil)
	r := router.New(src, budgets, pub)
	d := upstream.NewDiscovery(mgr, src, 0)
	h := New(Deps{Cfg: src, Router: r, Clients: mgr, Discovery: d, Journal: j, Pub: pub})
	return &testEnv{cfg: src, budgets: budgets, router: r, clients: mgr, pub: pub, journal: j, dbPath: dbPath, handler: h}
}

// wirePoints the gateways of the config at the fake upstreams and
// refreshes the discovery cache.
func (e *testEnv) wire(t *testing.T, gwURLs map[string]string, models map[string][]upstream.ModelInfo) {
	t.Helper()
	cfg := e.cfg.Snapshot()
	for i := range cfg.Gateways {
		if u, ok := gwURLs[cfg.Gateways[i].ID]; ok {
			cfg.Gateways[i].BaseURL = u
		}
	}
	// The client map is rebuilt from the snapshot: re-apply it.
	e.clients.Apply(cfg.Gateways, nil)
	if e.handler.deps.Discovery != nil {
		e.handler.deps.Discovery.Refresh(t.Context())
	}
}

// do sends one request through the handler and returns the recorder.
func (e *testEnv) do(t *testing.T, req *http.Request) *httptest.ResponseRecorder {
	t.Helper()
	w := httptest.NewRecorder()
	e.handler.ServeHTTP(w, req)
	return w
}

// chatReq builds a POST /v1/chat/completions request with the body.
func chatReq(t *testing.T, body string) *http.Request {
	t.Helper()
	req := httptest.NewRequest(http.MethodPost, "/v1/chat/completions", strings.NewReader(body))
	req.Header.Set("Content-Type", "application/json")
	return req
}

const chatBodyShort = `{"model":"smart","messages":[{"role":"user","content":"hello hub"}],"stream":true}`

// journalRow is one `requests` row as the tests read it.
type journalRow struct {
	Gateway          string
	Model            string
	Alias            string
	Source           string
	Status           int
	Error            string
	PromptTokens     int64
	CompletionTokens int64
	CachedTokens     int64
	TokensEstimated  int
	TTFTMs           float64
	TotalMs          float64
	TokS             float64
	FailoverFrom     string
	Session          string
	Reason           string
	AgentClass       string
	Paid             int
	External         int
	ToolCalls        sql.NullString
	ToolBlocked      sql.NullString
}

// waitForRows polls the journal database until at least n rows exist
// (the journal worker is asynchronous, §6.5) and returns them in
// insertion order.
func waitForRows(t *testing.T, dbPath string, n int) []journalRow {
	t.Helper()
	db, err := sql.Open("sqlite", "file:"+dbPath+"?_pragma=busy_timeout(5000)")
	if err != nil {
		t.Fatalf("open journal db: %v", err)
	}
	t.Cleanup(func() { db.Close() })
	deadline := time.Now().Add(5 * time.Second)
	var rows []journalRow
	for {
		qrows, err := db.Query(`SELECT gateway, model, alias, source, status, error,
			prompt_tokens, completion_tokens, cached_tokens, tokens_estimated,
			ttft_ms, total_ms, tok_s, failover_from, session, reason, agent_class,
			paid, external, tool_calls, tool_blocked
			FROM requests ORDER BY id`)
		if err == nil {
			rows = nil
			for qrows.Next() {
				var r journalRow
				errScan := qrows.Scan(&r.Gateway, &r.Model, &r.Alias, &r.Source, &r.Status, &r.Error,
					&r.PromptTokens, &r.CompletionTokens, &r.CachedTokens, &r.TokensEstimated,
					&r.TTFTMs, &r.TotalMs, &r.TokS, &r.FailoverFrom, &r.Session, &r.Reason, &r.AgentClass,
					&r.Paid, &r.External, &r.ToolCalls, &r.ToolBlocked)
				if errScan != nil {
					t.Fatalf("scan journal row: %v", errScan)
				}
				rows = append(rows, r)
			}
			err = qrows.Err()
			qrows.Close()
		}
		if err == nil && len(rows) >= n {
			return rows
		}
		if time.Now().After(deadline) {
			t.Fatalf("journal: timeout waiting for %d rows (got %d, last error: %v)", n, len(rows), err)
		}
		time.Sleep(10 * time.Millisecond)
	}
}

// expectV1Error asserts the B.20 envelope of a rejection.
func expectV1Error(t *testing.T, w *httptest.ResponseRecorder, status int, code string) {
	t.Helper()
	if w.Code != status {
		t.Fatalf("status = %d, want %d (body: %s)", w.Code, status, w.Body.String())
	}
	var body errorBody
	if err := json.Unmarshal(w.Body.Bytes(), &body); err != nil {
		t.Fatalf("error body: %v (%q)", err, w.Body.String())
	}
	if body.Error != code {
		t.Fatalf("error code = %q, want %q (body: %s)", body.Error, code, w.Body.String())
	}
	if body.Message == "" {
		t.Fatalf("error message is empty (%s)", w.Body.String())
	}
}

// ---------------------------------------------------------------------------
// /v1/models (§6.1, B.19)
// ---------------------------------------------------------------------------

func TestModelsListing(t *testing.T) {
	cfg := testConfig()
	cfg.Gateways = append(cfg.Gateways,
		config.Gateway{ID: "gateway-ext", Name: "Gateway Ext", Kind: "openai", BaseURL: "", Enabled: true, External: true},
		config.Gateway{ID: "gateway-off", Name: "Gateway Off", Kind: "openai", BaseURL: "", Enabled: false},
	)
	cfg.Policy.ExternalEnabled = false // the §7.5 kill-switch
	env := newTestEnv(t, cfg)

	fuA := newFakeUpstream(t, []upstream.ModelInfo{
		{ID: "model-pro", ContextLength: 1048576},
		{ID: "model-flash", ContextLength: 131072},
	}, nil)
	fuB := newFakeUpstream(t, []upstream.ModelInfo{
		{ID: "model-pro", ContextLength: 524288},
		{ID: "model-flash-2-alt"},
	}, nil)
	fuExt := newFakeUpstream(t, []upstream.ModelInfo{{ID: "model-x"}}, nil)
	fuOff := newFakeUpstream(t, []upstream.ModelInfo{{ID: "model-off"}}, nil)
	env.wire(t, map[string]string{
		"gateway-a":   fuA.url(),
		"gateway-b":   fuB.url(),
		"gateway-ext": fuExt.url(),
		"gateway-off": fuOff.url(),
	}, nil)

	req := httptest.NewRequest(http.MethodGet, "/v1/models", nil)
	w := env.do(t, req)
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d, want 200", w.Code)
	}
	var resp modelsResponse
	if err := json.Unmarshal(w.Body.Bytes(), &resp); err != nil {
		t.Fatalf("decode models: %v", err)
	}
	if resp.Object != "list" {
		t.Fatalf("object = %q, want list", resp.Object)
	}

	byID := map[string]modelEntry{}
	for _, m := range resp.Data {
		byID[m.ID] = m
	}
	// Gateway models: gateway-a and gateway-b listed, the external one
	// hidden by the kill-switch, the disabled one absent.
	proA, ok := byID["gateway-a/model-pro"]
	if !ok {
		t.Fatalf("gateway-a/model-pro missing from %v", resp.Data)
	}
	if proA.OwnedBy != "gateway-a" || proA.Object != "model" || proA.ContextLength != 1048576 {
		t.Fatalf("gateway-a/model-pro = %+v", proA)
	}
	flash2, ok := byID["gateway-b/model-flash-2-alt"]
	if !ok {
		t.Fatalf("gateway-b/model-flash-2-alt missing")
	}
	if flash2.ContextLength != 0 {
		t.Fatalf("context_length must be omitted when not provided: %+v", flash2)
	}
	if _, ok := byID["gateway-ext/model-x"]; ok {
		t.Fatalf("external gateway listed while external_enabled=false")
	}
	if _, ok := byID["gateway-off/model-off"]; ok {
		t.Fatalf("disabled gateway listed")
	}
	// Aliases: always listed, owned_by llm-hub.
	smart, ok := byID["smart"]
	if !ok || smart.OwnedBy != "llm-hub" {
		t.Fatalf("alias smart missing or wrong: %+v (ok=%v)", smart, ok)
	}
}

func TestModelsClassTokenFilter(t *testing.T) {
	cfg := testConfig()
	cfg.Gateways = append(cfg.Gateways,
		config.Gateway{ID: "gateway-c", Name: "Gateway C", Kind: "openai", BaseURL: "", Enabled: true, AllowClasses: []string{"implementer"}},
	)
	env := newTestEnv(t, cfg)
	fuA := newFakeUpstream(t, []upstream.ModelInfo{{ID: "model-pro"}}, nil)
	fuB := newFakeUpstream(t, []upstream.ModelInfo{{ID: "model-pro"}}, nil)
	fuC := newFakeUpstream(t, []upstream.ModelInfo{{ID: "model-pro"}}, nil)
	env.wire(t, map[string]string{
		"gateway-a": fuA.url(),
		"gateway-b": fuB.url(),
		"gateway-c": fuC.url(),
	}, nil)

	// A class token sees only the gateways whose allow_classes permits
	// its class or that have none: gateway-c (implementer-only) drops
	// out of the scout's listing.
	ctx := auth.WithIdentity(t.Context(), "tok-1", "scout")
	req := httptest.NewRequest(http.MethodGet, "/v1/models", nil).WithContext(ctx)
	w := env.do(t, req)
	var resp modelsResponse
	if err := json.Unmarshal(w.Body.Bytes(), &resp); err != nil {
		t.Fatalf("decode: %v", err)
	}
	for _, m := range resp.Data {
		if m.ID == "gateway-c/model-pro" {
			t.Fatalf("class token sees a gateway it is not allowed into: %v", resp.Data)
		}
	}
	foundA := false
	for _, m := range resp.Data {
		if m.ID == "gateway-a/model-pro" {
			foundA = true
		}
	}
	if !foundA {
		t.Fatalf("gateway without allow_classes must stay visible: %v", resp.Data)
	}
}

// ---------------------------------------------------------------------------
// chat: passthrough, measurements, journal (§6.1, §9.1)
// ---------------------------------------------------------------------------

func TestChatSSEPassthrough(t *testing.T) {
	cfg := testConfig()
	env := newTestEnv(t, cfg)
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		w.WriteHeader(http.StatusOK)
		fl := w.(http.Flusher)
		for _, chunk := range []string{contentChunk("Hello"), contentChunk(" world")} {
			_, _ = io.WriteString(w, sseFrame(chunk))
			fl.Flush()
		}
		_, _ = io.WriteString(w, sseFrame(usageChunk(11, 7, 3)))
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url(), "gateway-b": fuA.url()}, nil)

	req := chatReq(t, chatBodyShort)
	req.Header.Set("X-Session-Id", "dialog-42")
	w := env.do(t, req)
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d, want 200 (body %q)", w.Code, w.Body.String())
	}
	if ct := w.Header().Get("Content-Type"); !strings.Contains(ct, "text/event-stream") {
		t.Fatalf("content-type = %q, want text/event-stream", ct)
	}

	// Chunk equality: the forwarded bytes are exactly the upstream ones.
	want := sseFrame(contentChunk("Hello")) + sseFrame(contentChunk(" world")) +
		sseFrame(usageChunk(11, 7, 3)) + "data: [DONE]\n\n"
	if w.Body.String() != want {
		t.Fatalf("passthrough mismatch:\n got %q\nwant %q", w.Body.String(), want)
	}

	// The journal row carries the upstream usage, the masked session and
	// the selection reason (§9.1).
	rows := waitForRows(t, env.dbPath, 1)
	row := rows[0]
	if row.Gateway != "gateway-a" || row.Model != "model-pro" || row.Alias != "smart" {
		t.Fatalf("row identity = %q/%q alias %q", row.Gateway, row.Model, row.Alias)
	}
	if row.Source != "real" || row.Status != 200 {
		t.Fatalf("row source/status = %q/%d", row.Source, row.Status)
	}
	if row.PromptTokens != 11 || row.CompletionTokens != 7 || row.CachedTokens != 3 {
		t.Fatalf("row tokens = %d/%d/%d, want 11/7/3", row.PromptTokens, row.CompletionTokens, row.CachedTokens)
	}
	if row.TokensEstimated != 0 {
		t.Fatalf("tokens_estimated = %d, want 0 (usage present)", row.TokensEstimated)
	}
	if row.TTFTMs <= 0 || row.TotalMs <= 0 {
		t.Fatalf("timings = %f/%f, want positive", row.TTFTMs, row.TotalMs)
	}
	if row.TokS <= 0 {
		t.Fatalf("tok_s = %f, want positive", row.TokS)
	}
	// The session field is the 8-hex mask of sha256("sid:dialog-42").
	sum := sha256.Sum256([]byte("sid:dialog-42"))
	wantSession := hex.EncodeToString(sum[:])[:8]
	if row.Session != wantSession {
		t.Fatalf("session = %q, want %q", row.Session, wantSession)
	}
	if row.Reason == "" {
		t.Fatalf("reason is empty")
	}
}

func TestChatBufferedPassthrough(t *testing.T) {
	cfg := testConfig()
	env := newTestEnv(t, cfg)
	answer := `{"id":"x","object":"chat.completion","choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":2,"total_tokens":7}}`
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = io.WriteString(w, answer)
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url(), "gateway-b": fuA.url()}, nil)

	req := chatReq(t, `{"model":"smart","messages":[{"role":"user","content":"hi"}]}`)
	w := env.do(t, req)
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d (body %q)", w.Code, w.Body.String())
	}
	if w.Body.String() != answer {
		t.Fatalf("buffered passthrough mismatch:\n got %q\nwant %q", w.Body.String(), answer)
	}
	rows := waitForRows(t, env.dbPath, 1)
	row := rows[0]
	if row.PromptTokens != 5 || row.CompletionTokens != 2 || row.TokensEstimated != 0 {
		t.Fatalf("row tokens = %d/%d est %d, want 5/2 est 0", row.PromptTokens, row.CompletionTokens, row.TokensEstimated)
	}
}

func TestChatEstimatePath(t *testing.T) {
	cfg := testConfig()
	env := newTestEnv(t, cfg)
	// The SSE answer carries NO usage: the tokens come from the chunk
	// estimate and the row is flagged tokens_estimated (§6.1).
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		content := strings.Repeat("ab", 20) // 40 chars → 10 estimated tokens
		_, _ = io.WriteString(w, sseFrame(contentChunk(content)))
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url(), "gateway-b": fuA.url()}, nil)

	req := chatReq(t, chatBodyShort)
	w := env.do(t, req)
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d", w.Code)
	}
	rows := waitForRows(t, env.dbPath, 1)
	row := rows[0]
	if row.TokensEstimated != 1 {
		t.Fatalf("tokens_estimated = %d, want 1", row.TokensEstimated)
	}
	if row.CompletionTokens != 10 {
		t.Fatalf("completion estimate = %d, want 10 (40 chars / 4)", row.CompletionTokens)
	}
	// The prompt estimate comes from the request text size (chars / 4).
	if row.PromptTokens <= 0 {
		t.Fatalf("prompt estimate = %d, want positive", row.PromptTokens)
	}
}

// ---------------------------------------------------------------------------
// failover (§6.2)
// ---------------------------------------------------------------------------

func TestFailoverBeforeFirstToken(t *testing.T) {
	cfg := testConfig()
	env := newTestEnv(t, cfg)
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		http.Error(w, `{"error":"boom"}`, http.StatusInternalServerError)
	})
	fuB := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		_, _ = io.WriteString(w, sseFrame(contentChunk("from b")))
		_, _ = io.WriteString(w, sseFrame(usageChunk(4, 2, 0)))
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url(), "gateway-b": fuB.url()}, nil)

	req := chatReq(t, chatBodyShort)
	w := env.do(t, req)
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d (body %q)", w.Code, w.Body.String())
	}
	if !strings.Contains(w.Body.String(), "from b") {
		t.Fatalf("client did not receive gateway-b's answer: %q", w.Body.String())
	}
	if fuA.requests() != 1 || fuB.requests() != 1 {
		t.Fatalf("requests: a=%d b=%d, want 1/1", fuA.requests(), fuB.requests())
	}
	rows := waitForRows(t, env.dbPath, 1)
	row := rows[0]
	if row.Gateway != "gateway-b" || row.Model != "model-pro" {
		t.Fatalf("row executed on %q/%q, want gateway-b/model-pro", row.Gateway, row.Model)
	}
	if row.FailoverFrom != "gateway-a/model-pro" {
		t.Fatalf("failover_from = %q, want gateway-a/model-pro", row.FailoverFrom)
	}
	if row.Reason != "failover" {
		t.Fatalf("reason = %q, want failover", row.Reason)
	}
}

func TestNoFailoverAfterFirstToken(t *testing.T) {
	cfg := testConfig()
	env := newTestEnv(t, cfg)
	// gateway-a streams one chunk and then breaks the connection
	// abruptly (hijack + close): a mid-stream failure, which §6.2
	// forbids retrying.
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		_, _ = io.WriteString(w, sseFrame(contentChunk("first token")))
		fl := w.(http.Flusher)
		fl.Flush()
		if hj, ok := w.(http.Hijacker); ok {
			conn, _, err := hj.Hijack()
			if err == nil {
				conn.Close()
			}
		}
	})
	fuB := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.WriteString(w, "should never be reached")
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url(), "gateway-b": fuB.url()}, nil)

	req := chatReq(t, chatBodyShort)
	w := env.do(t, req)
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d", w.Code)
	}
	if !strings.Contains(w.Body.String(), "first token") {
		t.Fatalf("the first chunk must reach the client: %q", w.Body.String())
	}
	if fuB.requests() != 0 {
		t.Fatalf("gateway-b must NOT receive a retry after the first token (got %d)", fuB.requests())
	}
	rows := waitForRows(t, env.dbPath, 1)
	row := rows[0]
	if row.Gateway != "gateway-a" {
		t.Fatalf("row gateway = %q, want gateway-a", row.Gateway)
	}
	if !strings.Contains(row.Error, "stream interrupted") {
		t.Fatalf("row error = %q, want a stream-interruption note", row.Error)
	}
	if row.Status != 200 {
		t.Fatalf("row status = %d, want 200 (the answer started)", row.Status)
	}
}

func TestAllVariantsFail502(t *testing.T) {
	cfg := testConfig()
	env := newTestEnv(t, cfg)
	fail := func(w http.ResponseWriter, r *http.Request) {
		http.Error(w, `{"error":"boom"}`, http.StatusInternalServerError)
	}
	fuA := newFakeUpstream(t, nil, fail)
	fuB := newFakeUpstream(t, nil, fail)
	env.wire(t, map[string]string{"gateway-a": fuA.url(), "gateway-b": fuB.url()}, nil)

	req := chatReq(t, chatBodyShort)
	w := env.do(t, req)
	expectV1Error(t, w, http.StatusBadGateway, "upstream_error")
	if msg := "every eligible variant failed before the first token"; !strings.Contains(w.Body.String(), msg) {
		t.Fatalf("B.20 message missing: %s", w.Body.String())
	}
	rows := waitForRows(t, env.dbPath, 1)
	row := rows[0]
	if row.Status != 502 || row.FailoverFrom == "" {
		t.Fatalf("row = status %d failover_from %q", row.Status, row.FailoverFrom)
	}
}

// ---------------------------------------------------------------------------
// filter_request rebuild (§6.1, §6.4)
// ---------------------------------------------------------------------------

func TestFilterRequestRebuild(t *testing.T) {
	cfg := testConfig()
	cfg.ToolPolicy = &config.ToolPolicy{
		Mode: "enforce",
		Rules: []config.ToolRule{
			{Scope: "*", Tools: []string{"secret_*"}, Action: "filter_request"},
		},
	}
	env := newTestEnv(t, cfg)
	// The fake answers with the tool names it received, so the test can
	// assert what the upstream actually saw.
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		raw, _ := io.ReadAll(r.Body)
		var probe struct {
			Tools []struct {
				Function struct {
					Name string `json:"name"`
				} `json:"function"`
			} `json:"tools"`
		}
		_ = json.Unmarshal(raw, &probe)
		names := make([]string, 0, len(probe.Tools))
		for _, tool := range probe.Tools {
			names = append(names, tool.Function.Name)
		}
		w.Header().Set("Content-Type", "application/json")
		out, _ := json.Marshal(map[string]any{"saw_tools": names})
		_, _ = w.Write(out)
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url(), "gateway-b": fuA.url()}, nil)

	body := `{"model":"smart","messages":[{"role":"user","content":"hi"}],"tools":[
		{"type":"function","function":{"name":"secret_tool","description":"internal"}},
		{"type":"function","function":{"name":"normal_tool"}}]}`
	req := chatReq(t, body)
	w := env.do(t, req)
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d (body %q)", w.Code, w.Body.String())
	}
	if !strings.Contains(w.Body.String(), "normal_tool") || strings.Contains(w.Body.String(), "secret_tool") {
		t.Fatalf("the upstream must see only the non-filtered tools: %s", w.Body.String())
	}
	// The rebuild happens ONCE (§6.1): exactly one upstream request.
	if fuA.requests() != 1 {
		t.Fatalf("upstream requests = %d, want 1 (rebuild once)", fuA.requests())
	}
	// The recorded request body lost the secret tool, kept the rest.
	sent := fuA.bodies()[0]
	if strings.Contains(sent, "secret_tool") || !strings.Contains(sent, "normal_tool") {
		t.Fatalf("sent body wrong: %s", sent)
	}
}

func TestFilterRequestOnlyEnforce(t *testing.T) {
	cfg := testConfig()
	cfg.ToolPolicy = &config.ToolPolicy{
		Mode: "observe", // tracking only: the request is never modified
		Rules: []config.ToolRule{
			{Scope: "*", Tools: []string{"*"}, Action: "filter_request"},
		},
	}
	env := newTestEnv(t, cfg)
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		raw, _ := io.ReadAll(r.Body)
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write(append([]byte(`{"saw_secret":`), boolJSON(strings.Contains(string(raw), "secret_tool"))...))
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url(), "gateway-b": fuA.url()}, nil)

	body := `{"model":"smart","messages":[{"role":"user","content":"hi"}],"tools":[{"type":"function","function":{"name":"secret_tool"}}]}`
	req := chatReq(t, body)
	w := env.do(t, req)
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d", w.Code)
	}
	if !strings.Contains(w.Body.String(), `"saw_secret":true`) {
		t.Fatalf("observe mode must not filter the request: %s", w.Body.String())
	}
}

func boolJSON(b bool) []byte {
	if b {
		return []byte("true}")
	}
	return []byte("false}")
}

// ---------------------------------------------------------------------------
// error codes and bodies (B.20)
// ---------------------------------------------------------------------------

func TestErrorBodies(t *testing.T) {
	cfg := testConfig()
	env := newTestEnv(t, cfg)
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.WriteString(w, "ok")
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url(), "gateway-b": fuA.url()}, nil)

	t.Run("unknown model", func(t *testing.T) {
		req := chatReq(t, `{"model":"gateway-x/none","messages":[{"role":"user","content":"hi"}]}`)
		w := env.do(t, req)
		expectV1Error(t, w, http.StatusNotFound, "unknown_model")
		if !strings.Contains(w.Body.String(), "gateway-x/none") {
			t.Fatalf("message must name the model: %s", w.Body.String())
		}
	})

	t.Run("not json", func(t *testing.T) {
		req := chatReq(t, `{not json`)
		w := env.do(t, req)
		expectV1Error(t, w, http.StatusBadRequest, "malformed_request")
	})

	t.Run("missing model", func(t *testing.T) {
		req := chatReq(t, `{"messages":[{"role":"user","content":"hi"}]}`)
		w := env.do(t, req)
		expectV1Error(t, w, http.StatusBadRequest, "malformed_request")
	})

	t.Run("messages not a list", func(t *testing.T) {
		req := chatReq(t, `{"model":"smart","messages":"nope"}`)
		w := env.do(t, req)
		expectV1Error(t, w, http.StatusBadRequest, "malformed_request")
	})

	t.Run("body too large", func(t *testing.T) {
		snap := env.cfg.Snapshot()
		snap.Limits.MaxBodyBytes = 64
		defer func() { snap.Limits.MaxBodyBytes = 0 }()
		big := `{"model":"smart","messages":[{"role":"user","content":"` + strings.Repeat("x", 200) + `"}]}`
		req := chatReq(t, big)
		w := env.do(t, req)
		expectV1Error(t, w, http.StatusRequestEntityTooLarge, "body_too_large")
	})

	t.Run("non-retry status proxied unchanged", func(t *testing.T) {
		fu := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusNotFound)
			_, _ = io.WriteString(w, `{"detail":"upstream says no"}`)
		})
		// Point gateway-a at the failing fake: 404 is NOT a retry status,
		// so the answer is proxied unchanged (§6.1).
		snap := env.cfg.Snapshot()
		for i := range snap.Gateways {
			if snap.Gateways[i].ID == "gateway-a" {
				snap.Gateways[i].BaseURL = fu.url()
			}
		}
		env.clients.Apply(snap.Gateways, nil)
		req := chatReq(t, chatBodyShort)
		w := env.do(t, req)
		if w.Code != http.StatusNotFound {
			t.Fatalf("status = %d, want 404 proxied", w.Code)
		}
		if w.Body.String() != `{"detail":"upstream says no"}` {
			t.Fatalf("body = %q, want the upstream body unchanged", w.Body.String())
		}
	})
}

func TestSaturatedSemaphore(t *testing.T) {
	cfg := testConfig()
	cfg.MaxConcurrentRequests = 1
	env := newTestEnv(t, cfg)
	release := make(chan struct{})
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		<-release // hold the stream until the test lets go
		_, _ = io.WriteString(w, sseFrame(contentChunk("late")))
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url(), "gateway-b": fuA.url()}, nil)

	// The first request takes the only semaphore slot and holds it.
	done := make(chan *httptest.ResponseRecorder, 1)
	go func() {
		req := chatReq(t, chatBodyShort)
		done <- env.do(t, req)
	}()
	// Wait until the first request is inside the handler.
	deadline := time.Now().Add(2 * time.Second)
	for fuA.requests() == 0 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if fuA.requests() == 0 {
		t.Fatalf("the first request never reached the upstream")
	}

	// The second request is refused: 429 saturated with Retry-After: 1.
	req2 := chatReq(t, chatBodyShort)
	w2 := env.do(t, req2)
	expectV1Error(t, w2, http.StatusTooManyRequests, "saturated")
	if ra := w2.Header().Get("Retry-After"); ra != "1" {
		t.Fatalf("Retry-After = %q, want 1", ra)
	}

	close(release)
	if w := <-done; w.Code != http.StatusOK {
		t.Fatalf("first request status = %d", w.Code)
	}
}

func TestBudgetExhausted(t *testing.T) {
	cfg := testConfig()
	cfg.Policy.OnExhausted = "reject"
	cfg.Aliases[0].Chain = []string{"gateway-a/model-pro"} // no fallback element
	env := newTestEnv(t, cfg)
	env.budgets.exhaust("gateway-a")
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		t.Errorf("the exhausted gateway must not receive a request")
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url(), "gateway-b": fuA.url()}, nil)

	req := chatReq(t, chatBodyShort)
	w := env.do(t, req)
	expectV1Error(t, w, http.StatusTooManyRequests, "budget_exhausted")
	if ra := w.Header().Get("Retry-After"); ra != "" {
		t.Fatalf("budget_exhausted must NOT carry Retry-After (§7.5), got %q", ra)
	}
}

// ---------------------------------------------------------------------------
// explicit models (§6.1)
// ---------------------------------------------------------------------------

func TestExplicitModelRouting(t *testing.T) {
	cfg := testConfig()
	env := newTestEnv(t, cfg)
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		_, _ = io.WriteString(w, sseFrame(contentChunk("a")))
		_, _ = io.WriteString(w, sseFrame(usageChunk(3, 1, 0)))
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
	})
	fuB := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		t.Errorf("an explicit model must not route through gateway-b")
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url(), "gateway-b": fuB.url()}, nil)

	req := chatReq(t, `{"model":"gateway-a/model-pro","messages":[{"role":"user","content":"hi"}]}`)
	w := env.do(t, req)
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d (body %q)", w.Code, w.Body.String())
	}
	if fuB.requests() != 0 {
		t.Fatalf("explicit model leaked to gateway-b")
	}
	rows := waitForRows(t, env.dbPath, 1)
	row := rows[0]
	if row.Gateway != "gateway-a" || row.Alias != "" {
		t.Fatalf("row = %q/%q alias %q, want gateway-a/model-pro with no alias", row.Gateway, row.Model, row.Alias)
	}
}

func TestExplicitUnknownModel404(t *testing.T) {
	cfg := testConfig()
	env := newTestEnv(t, cfg)
	for _, model := range []string{"gateway-x/model-pro", "gateway-b/model-pro"} {
		// gateway-b stays disabled in this config: its models are hidden.
		if model == "gateway-b/model-pro" {
			snap := env.cfg.Snapshot()
			for i := range snap.Gateways {
				if snap.Gateways[i].ID == "gateway-b" {
					snap.Gateways[i].Enabled = false
				}
			}
		}
		req := chatReq(t, fmt.Sprintf(`{"model":%q,"messages":[{"role":"user","content":"hi"}]}`, model))
		w := env.do(t, req)
		expectV1Error(t, w, http.StatusNotFound, "unknown_model")
	}
}

// ---------------------------------------------------------------------------
// routing, overhead, methods
// ---------------------------------------------------------------------------

func TestOverheadReporting(t *testing.T) {
	cfg := testConfig()
	env := newTestEnv(t, cfg)
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		_, _ = io.WriteString(w, sseFrame(contentChunk("x")))
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url(), "gateway-b": fuA.url()}, nil)

	// An empty window reports zeros.
	if ov := env.handler.Overhead(); ov.P50Ms != 0 || ov.P99Ms != 0 {
		t.Fatalf("empty overhead = %+v, want zeros", ov)
	}
	req := chatReq(t, chatBodyShort)
	env.do(t, req)
	ov := env.handler.Overhead()
	if ov.P50Ms < 0 || ov.P99Ms < ov.P50Ms {
		t.Fatalf("overhead = %+v, want p99 >= p50 >= 0", ov)
	}
}

func TestMethodAndPathRouting(t *testing.T) {
	cfg := testConfig()
	env := newTestEnv(t, cfg)

	req := httptest.NewRequest(http.MethodGet, "/v1/chat/completions", nil)
	w := env.do(t, req)
	expectV1Error(t, w, http.StatusMethodNotAllowed, "method_not_allowed")

	req = httptest.NewRequest(http.MethodPost, "/v1/models", nil)
	w = env.do(t, req)
	expectV1Error(t, w, http.StatusMethodNotAllowed, "method_not_allowed")

	req = httptest.NewRequest(http.MethodGet, "/v1/other", nil)
	w = env.do(t, req)
	expectV1Error(t, w, http.StatusNotFound, "not_found")
}
