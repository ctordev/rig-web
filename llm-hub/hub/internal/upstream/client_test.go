package upstream

import (
	"context"
	"crypto/tls"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"llm-hub/internal/config"
)

// testGateway builds a gateway entry for tests: enabled, short but
// explicit timeouts, the given base URL.
func testGateway(id, baseURL string) config.Gateway {
	return config.Gateway{
		ID:              id,
		Kind:            "openai",
		BaseURL:         baseURL,
		Enabled:         true,
		TimeoutS:        10,
		ConnectTimeoutS: 5,
	}
}

// TestChatStreamsRawBodyThrough checks the whole chat contract against
// a fake streaming gateway: POST to <base_url>/chat/completions,
// Content-Type and Authorization headers, the raw request body passed
// through byte-for-byte, and the response body streamed through
// incrementally (the first chunk arrives while the gateway is still
// generating).
func TestChatStreamsRawBodyThrough(t *testing.T) {
	first := "data: {\"choices\":[{\"delta\":{\"content\":\"Hello\"}}]}\n\n"
	second := "data: {\"choices\":[{\"delta\":{\"content\":\" world\"}}]}\n\ndata: [DONE]\n\n"
	rawBody := []byte(`{"model":"gateway-a/model-x","messages":[{"role":"user","content":"hi"}],"stream":true}`)

	gotFirst := make(chan struct{}, 1)
	var requests atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		if r.Method != http.MethodPost {
			t.Errorf("method = %s, want POST", r.Method)
		}
		if r.URL.Path != "/v1/chat/completions" {
			t.Errorf("path = %q, want /v1/chat/completions", r.URL.Path)
		}
		if got := r.Header.Get("Content-Type"); got != "application/json" {
			t.Errorf("Content-Type = %q, want application/json", got)
		}
		if got := r.Header.Get("Authorization"); got != "Bearer test-key-123" {
			t.Errorf("Authorization = %q, want %q", got, "Bearer test-key-123")
		}
		body, err := io.ReadAll(r.Body)
		if err != nil {
			t.Errorf("read request body: %v", err)
			return
		}
		if string(body) != string(rawBody) {
			t.Errorf("request body = %q, want the raw body %q", body, rawBody)
		}
		w.Header().Set("Content-Type", "text/event-stream")
		w.WriteHeader(http.StatusOK)
		_, _ = io.WriteString(w, first)
		if f, ok := w.(http.Flusher); ok {
			f.Flush()
		}
		// Hold the stream open until the client signalled it received
		// the first chunk, or the request ends (client gone).
		select {
		case <-gotFirst:
		case <-r.Context().Done():
			return
		}
		_, _ = io.WriteString(w, second)
		if f, ok := w.(http.Flusher); ok {
			f.Flush()
		}
	}))
	defer srv.Close()

	c := NewClient(testGateway("gateway-a", srv.URL+"/v1"), "test-key-123")
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	resp, err := c.Chat(ctx, rawBody)
	if err != nil {
		t.Fatalf("Chat: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("status = %d, want 200", resp.StatusCode)
	}

	// Read exactly the first chunk: it must arrive while the gateway
	// has not finished — proof the body streams through, not buffered.
	buf := make([]byte, len(first))
	if _, err := io.ReadFull(resp.Body, buf); err != nil {
		t.Fatalf("read first chunk: %v", err)
	}
	if string(buf) != first {
		t.Errorf("first chunk = %q, want %q", buf, first)
	}
	gotFirst <- struct{}{} // release the gateway to finish

	rest, err := io.ReadAll(resp.Body)
	if err != nil {
		t.Fatalf("read rest of stream: %v", err)
	}
	if string(rest) != second {
		t.Errorf("rest = %q, want %q", rest, second)
	}
	if got := requests.Load(); got != 1 {
		t.Errorf("upstream requests = %d, want exactly 1", got)
	}
}

// TestChatSingleAttemptNoRetry: a 5xx answer is returned as-is (the
// router decides on failover, §6.2) and the gateway saw exactly one
// request — the client never retries.
func TestChatSingleAttemptNoRetry(t *testing.T) {
	var requests atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		requests.Add(1)
		http.Error(w, `{"error":"boom"}`, http.StatusInternalServerError)
	}))
	defer srv.Close()

	c := NewClient(testGateway("gateway-a", srv.URL), "")
	resp, err := c.Chat(context.Background(), []byte(`{"model":"model-x"}`))
	if err != nil {
		t.Fatalf("Chat: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusInternalServerError {
		t.Errorf("status = %d, want 500 returned as-is", resp.StatusCode)
	}
	if got := requests.Load(); got != 1 {
		t.Errorf("upstream requests = %d, want exactly 1 (no retries)", got)
	}
}

// TestChatAuthHeaderOmittedWithoutKey: an empty key means no
// Authorization header at all.
func TestChatAuthHeaderOmittedWithoutKey(t *testing.T) {
	var sawAuth bool
	var sawContentType bool
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "" {
			sawAuth = true
		}
		sawContentType = r.Header.Get("Content-Type") == "application/json"
		w.WriteHeader(http.StatusOK)
		_, _ = io.WriteString(w, `{}`)
	}))
	defer srv.Close()

	c := NewClient(testGateway("gateway-a", srv.URL+"/v1"), "")
	resp, err := c.Chat(context.Background(), []byte(`{"model":"model-x"}`))
	if err != nil {
		t.Fatalf("Chat: %v", err)
	}
	defer resp.Body.Close()
	if sawAuth {
		t.Error("Authorization header sent with an empty key, want it omitted")
	}
	if !sawContentType {
		t.Error("Content-Type: application/json missing")
	}
}

// TestListModelsParsesData: data[].id and data[].context_length are
// parsed; entries without an id are skipped; a missing context_length
// stays zero.
func TestListModelsParsesData(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet {
			t.Errorf("method = %s, want GET", r.Method)
		}
		if r.URL.Path != "/v1/models" {
			t.Errorf("path = %q, want /v1/models", r.URL.Path)
		}
		if got := r.Header.Get("Authorization"); got != "Bearer list-key" {
			t.Errorf("Authorization = %q, want %q", got, "Bearer list-key")
		}
		_, _ = io.WriteString(w, `{"data":[{"id":"model-a","context_length":8192},{"id":"model-b"},{"id":""}]}`)
	}))
	defer srv.Close()

	c := NewClient(testGateway("gateway-a", srv.URL+"/v1"), "list-key")
	models, err := c.ListModels(context.Background())
	if err != nil {
		t.Fatalf("ListModels: %v", err)
	}
	want := []ModelInfo{{ID: "model-a", ContextLength: 8192}, {ID: "model-b"}}
	if len(models) != len(want) {
		t.Fatalf("models = %+v, want %+v", models, want)
	}
	for i := range want {
		if models[i] != want[i] {
			t.Errorf("models[%d] = %+v, want %+v", i, models[i], want[i])
		}
	}
}

// TestListModelsTreatsFailuresAsErrors covers the error side of the
// contract: 5xx answers and transport errors (connection refused).
func TestListModelsTreatsFailuresAsErrors(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		http.Error(w, `{"error":"boom"}`, http.StatusInternalServerError)
	}))
	baseURL := srv.URL + "/v1"
	srv.Close() // now connections are refused

	c := NewClient(testGateway("gateway-a", baseURL), "")
	if _, err := c.ListModels(context.Background()); err == nil {
		t.Error("ListModels against a closed server: want a transport error, got nil")
	}

	srv2 := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		http.Error(w, `{"error":"boom"}`, http.StatusInternalServerError)
	}))
	defer srv2.Close()
	c2 := NewClient(testGateway("gateway-b", srv2.URL+"/v1"), "")
	if _, err := c2.ListModels(context.Background()); err == nil {
		t.Error("ListModels against a 500 gateway: want an error, got nil")
	}
}

// TestRigStateParsesEngineUp checks the rig contract (§8.4): the state
// request goes to <scheme+host of base_url>/api/state — the host root,
// not under the base_url path — and engine_up/loaded_model are parsed.
func TestRigStateParsesEngineUp(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/state" {
			t.Errorf("path = %q, want /api/state (host root)", r.URL.Path)
		}
		_, _ = io.WriteString(w, `{"engine_up":true,"loaded_model":"qwen-model"}`)
	}))
	defer srv.Close()

	gw := testGateway("local-rig", srv.URL+"/v1")
	gw.Kind = "rig"
	c := NewClient(gw, "")
	state, err := c.RigState(context.Background())
	if err != nil {
		t.Fatalf("RigState: %v", err)
	}
	if !state.EngineUp {
		t.Error("EngineUp = false, want true")
	}
	if state.LoadedModel != "qwen-model" {
		t.Errorf("LoadedModel = %q, want %q", state.LoadedModel, "qwen-model")
	}
}

// TestRigStateEngineDownParsed: engine_up=false parses cleanly with no
// error — the engine being down is a state, not a failure.
func TestRigStateEngineDownParsed(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = io.WriteString(w, `{"engine_up":false,"loaded_model":""}`)
	}))
	defer srv.Close()

	gw := testGateway("local-rig", srv.URL+"/v1")
	gw.Kind = "rig"
	c := NewClient(gw, "")
	state, err := c.RigState(context.Background())
	if err != nil {
		t.Fatalf("RigState: %v", err)
	}
	if state.EngineUp {
		t.Error("EngineUp = true, want false")
	}
	if state.LoadedModel != "" {
		t.Errorf("LoadedModel = %q, want empty", state.LoadedModel)
	}
}

// TestRigStateTransportErrorIsEngineDown: any transport error yields
// the engine-down state together with the error.
func TestRigStateTransportErrorIsEngineDown(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = io.WriteString(w, `{"engine_up":true}`)
	}))
	baseURL := srv.URL + "/v1"
	srv.Close() // now connections are refused

	gw := testGateway("local-rig", baseURL)
	gw.Kind = "rig"
	c := NewClient(gw, "")
	state, err := c.RigState(context.Background())
	if err == nil {
		t.Error("RigState against a closed server: want a transport error, got nil")
	}
	if state.EngineUp {
		t.Error("EngineUp = true on transport error, want the engine-down state")
	}
	if state.LoadedModel != "" {
		t.Errorf("LoadedModel = %q, want empty on transport error", state.LoadedModel)
	}
}

// TestClientTransportSettings checks the tuned transport of §17.3:
// keep-alive pool per host 8, TLS 1.2 floor (§14.1), total timeout
// from timeout_s, dialer timeout from connect_timeout_s, and the §5.2
// defaults when the entry carries non-positive values.
func TestClientTransportSettings(t *testing.T) {
	gw := testGateway("gateway-a", "https://gateway-a.example.invalid/v1")
	gw.TimeoutS = 3
	gw.ConnectTimeoutS = 2
	c := NewClient(gw, "k")

	tr, ok := c.http.Transport.(*http.Transport)
	if !ok {
		t.Fatalf("Transport = %T, want *http.Transport", c.http.Transport)
	}
	if tr.MaxIdleConnsPerHost != 8 {
		t.Errorf("MaxIdleConnsPerHost = %d, want 8", tr.MaxIdleConnsPerHost)
	}
	if tr.TLSClientConfig == nil {
		t.Fatal("TLSClientConfig is nil, want a TLS 1.2 floor (§14.1)")
	}
	if tr.TLSClientConfig.MinVersion != tls.VersionTLS12 {
		t.Errorf("TLS MinVersion = %d, want %d", tr.TLSClientConfig.MinVersion, tls.VersionTLS12)
	}
	if tr.DialContext == nil {
		t.Error("DialContext is nil, want a dialer with the connect timeout")
	}
	if c.http.Timeout != 3*time.Second {
		t.Errorf("client Timeout = %v, want 3s (timeout_s)", c.http.Timeout)
	}

	// Non-positive values fall back to the §5.2 defaults, never to
	// "no timeout".
	gw2 := testGateway("gateway-b", "https://gateway-b.example.invalid/v1")
	gw2.TimeoutS = 0
	gw2.ConnectTimeoutS = 0
	c2 := NewClient(gw2, "")
	if c2.http.Timeout != 120*time.Second {
		t.Errorf("client Timeout = %v, want the 120s default", c2.http.Timeout)
	}
}

// TestApplyRebuildsClientMap: Apply swaps the whole map — removed
// gateways disappear, changed entries get a fresh client.
func TestApplyRebuildsClientMap(t *testing.T) {
	m := NewManager()
	m.Apply([]config.Gateway{
		testGateway("gateway-a", "https://gateway-a.example.invalid/v1"),
		testGateway("gateway-b", "https://gateway-b.example.invalid/v1"),
	}, map[string]string{"gateway-a": "key-a"})

	a1, ok := m.Client("gateway-a")
	if !ok {
		t.Fatal("Client(gateway-a) missing after first Apply")
	}
	b1, ok := m.Client("gateway-b")
	if !ok {
		t.Fatal("Client(gateway-b) missing after first Apply")
	}
	if a1 == nil || b1 == nil {
		t.Fatal("nil client returned")
	}

	// Reload: gateway-a removed, gateway-b changed, gateway-c added.
	m.Apply([]config.Gateway{
		testGateway("gateway-b", "https://gateway-b.example.invalid/v2"),
		testGateway("gateway-c", "https://gateway-c.example.invalid/v1"),
	}, nil)

	if _, ok := m.Client("gateway-a"); ok {
		t.Error("removed gateway-a still in the client map")
	}
	b2, ok := m.Client("gateway-b")
	if !ok {
		t.Fatal("Client(gateway-b) missing after rebuild")
	}
	if b2 == b1 {
		t.Error("changed gateway-b returned the old client object")
	}
	if _, ok := m.Client("gateway-c"); !ok {
		t.Error("Client(gateway-c) missing after rebuild")
	}
}

// TestApplyClosesIdleConnections: dropping a client through Apply
// closes its idle keep-alive connections (observable server-side as a
// closed connection).
func TestApplyClosesIdleConnections(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	var closed atomic.Int32
	srv := &http.Server{
		Handler: http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
			w.WriteHeader(http.StatusOK)
			_, _ = io.WriteString(w, `{}`)
		}),
		ConnState: func(_ net.Conn, state http.ConnState) {
			if state == http.StateClosed {
				closed.Add(1)
			}
		},
	}
	go func() { _ = srv.Serve(ln) }()
	defer srv.Close()

	m := NewManager()
	gw := testGateway("gateway-a", "http://"+ln.Addr().String()+"/v1")
	m.Apply([]config.Gateway{gw}, nil)
	c, ok := m.Client("gateway-a")
	if !ok {
		t.Fatal("Client(gateway-a) missing")
	}

	// One full request-response round: the keep-alive connection goes
	// back to the idle pool when the body is closed.
	resp, err := c.Chat(context.Background(), []byte(`{"model":"model-x"}`))
	if err != nil {
		t.Fatalf("Chat: %v", err)
	}
	if _, err := io.ReadAll(resp.Body); err != nil {
		t.Fatalf("read body: %v", err)
	}
	resp.Body.Close()

	// Drop the gateway: its idle connection must be closed.
	m.Apply(nil, nil)
	deadline := time.Now().Add(5 * time.Second)
	for closed.Load() == 0 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if closed.Load() == 0 {
		t.Error("idle connection of the dropped client was not closed")
	}
}
