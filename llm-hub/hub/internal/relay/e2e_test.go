// e2e_test.go — the hermetic relay end-to-end gate (§15.8, §17.11
// step 5, `make dev/test-relay`): two fake backends registered (this
// project's fake hub under /api/monitor/ and a foreign one under
// /api/other/), the REAL tunnel client against the relaytest reference
// relay and a scripted monitor client. The nine TestRelayE2E* cases
// cover the ten assertions of §15.8 with the two folds of §17.11
// (assertion 1 = the precondition of case 1; assertion 9 = the second
// half of case 5). Token values here are obviously fake and never
// reach test output or logs.

package relay

import (
	"bufio"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/gorilla/websocket"

	"llm-hub/internal/config"
	"llm-hub/internal/relay/relaytest"
)

// Obviously fake credentials for the hermetic gate.
const (
	e2eMonitorTunnelToken = "e2e-fake-monitor-tunnel-token"
	e2eOtherTunnelToken   = "e2e-fake-other-tunnel-token"
	e2eSharedClientToken  = "e2e-fake-shared-client-token"
	e2eMonitorAuthToken   = "e2e-fake-monitor-auth-token"
	e2eWrongToken         = "e2e-fake-wrong-token"
)

// ---------------------------------------------------------------------------
// fixtures
// ---------------------------------------------------------------------------

// fakeHub is the fake hub backend handler: it records what the tunnel
// dispatched (method, URI, the context client IP, the header set) and
// answers a fixed JSON body; /api/monitor/events streams SSE.
type fakeHub struct {
	name string
	mu   sync.Mutex
	seen []hubSeen
}

// hubSeen is one request as the dispatched in-process request carried
// it — ClientIP comes from the tunnel context ONLY (§11.2).
type hubSeen struct {
	Method   string
	URI      string
	ClientIP string
	Header   http.Header
}

func (h *fakeHub) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	h.mu.Lock()
	h.seen = append(h.seen, hubSeen{
		Method:   r.Method,
		URI:      r.URL.RequestURI(),
		ClientIP: ClientIP(r.Context()),
		Header:   r.Header.Clone(),
	})
	h.mu.Unlock()
	if r.URL.Path == "/api/monitor/events" {
		serveSSE(w, r)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(http.StatusOK)
	fmt.Fprintf(w, `{"hub":%q,"path":%q}`, h.name, r.URL.Path)
}

func (h *fakeHub) requests() []hubSeen {
	h.mu.Lock()
	defer h.mu.Unlock()
	return append([]hubSeen(nil), h.seen...)
}

// serveSSE streams three chunks 200 ms apart — the streaming proof of
// case 8: the first chunk must reach the monitor client long before
// the handler ends.
func serveSSE(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("Cache-Control", "no-cache")
	w.WriteHeader(http.StatusOK)
	flusher, _ := w.(http.Flusher)
	msgs := []string{"tick-1", "tick-2", "tick-3"}
	for i, msg := range msgs {
		fmt.Fprintf(w, "data: %s\n\n", msg)
		if flusher != nil {
			flusher.Flush()
		}
		if i < len(msgs)-1 {
			select {
			case <-r.Context().Done():
				return
			case <-time.After(200 * time.Millisecond):
			}
		}
	}
}

// e2eStack is the full gate fixture: the reference relay with two
// backends plus the two fake hub handlers.
type e2eStack struct {
	relay      *relaytest.Relay
	monitorHub *fakeHub
	otherHub   *fakeHub
}

// startE2EStack registers the two backends (this project's fake hub
// under /api/monitor/, the foreign one under /api/other/) on a fresh
// reference relay.
func startE2EStack(t *testing.T) *e2eStack {
	t.Helper()
	s := &e2eStack{monitorHub: &fakeHub{name: "monitor"}, otherHub: &fakeHub{name: "other"}}
	r := relaytest.New(relaytest.Options{
		Addr:         "127.0.0.1:0",
		ClientToken:  e2eSharedClientToken,
		ClientHeader: "X-Hub-Relay",
	},
		relaytest.Backend{Namespace: "/api/monitor/", TunnelToken: e2eMonitorTunnelToken, Handler: s.monitorHub},
		relaytest.Backend{Namespace: "/api/other/", TunnelToken: e2eOtherTunnelToken, Handler: s.otherHub},
	)
	if err := r.Start(context.Background()); err != nil {
		t.Fatalf("relaytest Start: %v", err)
	}
	t.Cleanup(r.Stop)
	s.relay = r
	return s
}

// startTunnelClients brings up the REAL tunnel client for this
// project's backend and waits until it is connected. The foreign
// backend is served by startOtherTunnel — it is NOT this hub, so the
// hub's fixed whitelist does not apply to its namespace.
func (s *e2eStack) startTunnelClients(t *testing.T, monitorBMin, monitorBMax float64) *Client {
	t.Helper()
	monitorC := startTestClient(t, s.relay.ClientURL(), e2eMonitorTunnelToken, s.monitorHub, 15, monitorBMin, monitorBMax)
	startOtherTunnel(t, s.relay)
	return monitorC
}

// otherBackendTunnel is the foreign backend's tunnel peer: backend B
// is the owner's other kiosk, not this hub — so the gate serves it
// with a minimal protocol peer speaking the wire frames directly (the
// hub-side whitelist would reject its namespace by design).
type otherBackendTunnel struct {
	conn *websocket.Conn
	done chan struct{}
}

// startOtherTunnel registers the foreign backend's tunnel and answers
// its requests with a fixed JSON body.
func startOtherTunnel(t *testing.T, r *relaytest.Relay) *otherBackendTunnel {
	t.Helper()
	conn, _, err := websocket.DefaultDialer.Dial(r.ClientURL(), nil)
	if err != nil {
		t.Fatalf("other backend: dial tunnel: %v", err)
	}
	ot := &otherBackendTunnel{conn: conn, done: make(chan struct{})}
	if err := conn.WriteJSON(HelloFrame{Type: "hello", TunnelToken: e2eOtherTunnelToken}); err != nil {
		t.Fatalf("other backend: hello: %v", err)
	}
	_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	_, data, err := conn.ReadMessage()
	if err != nil {
		t.Fatalf("other backend: welcome: %v", err)
	}
	var welcome WelcomeFrame
	if err := json.Unmarshal(data, &welcome); err != nil || welcome.Type != "welcome" {
		t.Fatal("other backend: the first frame is not a welcome")
	}
	go ot.serve()
	t.Cleanup(func() {
		conn.Close()
		<-ot.done
	})
	return ot
}

// serve answers every tunneled request with http_resp → body → end.
func (ot *otherBackendTunnel) serve() {
	defer close(ot.done)
	for {
		_, data, err := ot.conn.ReadMessage()
		if err != nil {
			return
		}
		var f HTTPFrame
		if err := json.Unmarshal(data, &f); err != nil || f.Type != "http" {
			continue
		}
		body := fmt.Sprintf(`{"hub":"other","path":%q}`, f.Path)
		if err := ot.conn.WriteJSON(RespFrame{
			Type: "http_resp", ID: f.ID, Status: http.StatusOK,
			Headers: map[string]string{"Content-Type": "application/json"},
		}); err != nil {
			return
		}
		if err := ot.conn.WriteJSON(BodyFrame{
			Type: "body", ID: f.ID,
			ChunkB64: base64.StdEncoding.EncodeToString([]byte(body)),
		}); err != nil {
			return
		}
		if err := ot.conn.WriteJSON(EndFrame{Type: "end", ID: f.ID}); err != nil {
			return
		}
	}
}

// clientLegRequest performs one monitor-app request against the relay
// origin.
func clientLegRequest(t *testing.T, origin, method, path string, hdr map[string]string, body io.Reader) *http.Response {
	t.Helper()
	req, err := http.NewRequest(method, origin+path, body)
	if err != nil {
		t.Fatalf("build request %s %s: %v", method, path, err)
	}
	for k, v := range hdr {
		req.Header.Set(k, v)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("client-leg request %s %s: %v", method, path, err)
	}
	return resp
}

// clientLegGet is the GET convenience of clientLegRequest.
func clientLegGet(t *testing.T, origin, path string, hdr map[string]string) *http.Response {
	t.Helper()
	return clientLegRequest(t, origin, http.MethodGet, path, hdr, nil)
}

// sharedHeader is the monitor app's client-leg credential header.
func sharedHeader() map[string]string {
	return map[string]string{"X-Hub-Relay": e2eSharedClientToken}
}

// errorBody is the B.20 envelope.
type errorBody struct {
	Error   string `json:"error"`
	Message string `json:"message"`
}

// decodeErrorBody reads and closes a B.20 error response.
func decodeErrorBody(t *testing.T, resp *http.Response) errorBody {
	t.Helper()
	defer resp.Body.Close()
	var eb errorBody
	if err := json.NewDecoder(resp.Body).Decode(&eb); err != nil {
		t.Fatalf("decode error body of %d: %v", resp.StatusCode, err)
	}
	return eb
}

// ---------------------------------------------------------------------------
// case 1 — routing isolation in both directions
// ---------------------------------------------------------------------------

// TestRelayE2ERoutingIsolation: two backends registered (the §15.8
// assertion-1 precondition, made operational with both tunnels live);
// a request for one namespace never reaches the other backend.
func TestRelayE2ERoutingIsolation(t *testing.T) {
	s := startE2EStack(t)
	s.startTunnelClients(t, 1, 60)

	// A request for backend A's namespace answers from A ...
	resp := clientLegGet(t, s.relay.HTTPOrigin(), "/api/monitor/state", sharedHeader())
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET /api/monitor/state = %d, want 200", resp.StatusCode)
	}
	body, _ := io.ReadAll(resp.Body)
	if !strings.Contains(string(body), `"hub":"monitor"`) {
		t.Errorf("monitor response body = %q, want the monitor hub", body)
	}

	// ... and backend B's namespace answers from B.
	resp2 := clientLegGet(t, s.relay.HTTPOrigin(), "/api/other/ping", sharedHeader())
	defer resp2.Body.Close()
	if resp2.StatusCode != http.StatusOK {
		t.Fatalf("GET /api/other/ping = %d, want 200", resp2.StatusCode)
	}
	body2, _ := io.ReadAll(resp2.Body)
	if !strings.Contains(string(body2), `"hub":"other"`) {
		t.Errorf("other response body = %q, want the foreign hub", body2)
	}

	// Isolation in BOTH directions: each backend saw exactly its own
	// request; neither saw the other's path.
	if got := s.relay.RequestsSeen("/api/monitor/"); len(got) != 1 || got[0].Path != "/api/monitor/state" {
		t.Errorf("monitor backend requests = %+v, want exactly the monitor request", got)
	}
	if got := s.relay.RequestsSeen("/api/other/"); len(got) != 1 || got[0].Path != "/api/other/ping" {
		t.Errorf("other backend requests = %+v, want exactly the foreign request", got)
	}
	for _, r := range s.monitorHub.requests() {
		if strings.HasPrefix(r.URI, "/api/other") {
			t.Errorf("the monitor hub saw a foreign path: %s", r.URI)
		}
	}
	for _, r := range s.otherHub.requests() {
		if strings.HasPrefix(r.URI, "/api/monitor") {
			t.Errorf("the foreign hub saw a monitor path: %s", r.URI)
		}
	}
}

// ---------------------------------------------------------------------------
// case 2 — 401 without or with a wrong client token
// ---------------------------------------------------------------------------

func TestRelayE2EUnauthorized401(t *testing.T) {
	s := startE2EStack(t)
	s.startTunnelClients(t, 1, 60)

	// No client header → 401 with the B.20 envelope.
	resp := clientLegGet(t, s.relay.HTTPOrigin(), "/api/monitor/state", nil)
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("GET without the client header = %d, want 401", resp.StatusCode)
	}
	eb := decodeErrorBody(t, resp)
	if eb.Error != "relay_unauthorized" || eb.Message != "missing or wrong relay client credential" {
		t.Errorf("error body = %+v, want the relay_unauthorized envelope", eb)
	}

	// A wrong client token → 401 as well.
	resp = clientLegGet(t, s.relay.HTTPOrigin(), "/api/monitor/state",
		map[string]string{"X-Hub-Relay": e2eWrongToken})
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("GET with a wrong client header = %d, want 401", resp.StatusCode)
	}
	eb = decodeErrorBody(t, resp)
	if eb.Error != "relay_unauthorized" {
		t.Errorf("error body = %+v, want relay_unauthorized", eb)
	}

	// The check happens BEFORE any dispatch: a foreign path without
	// the header answers 401 too.
	resp = clientLegGet(t, s.relay.HTTPOrigin(), "/api/other/ping", nil)
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("foreign GET without the client header = %d, want 401", resp.StatusCode)
	}
	resp.Body.Close()

	// Nothing reached any backend.
	if got := s.relay.RequestsSeen("/api/monitor/"); len(got) != 0 {
		t.Errorf("monitor backend requests = %+v, want none", got)
	}
	if got := s.relay.RequestsSeen("/api/other/"); len(got) != 0 {
		t.Errorf("other backend requests = %+v, want none", got)
	}
	if got := s.monitorHub.requests(); len(got) != 0 {
		t.Errorf("monitor hub requests = %d, want 0", len(got))
	}
}

// ---------------------------------------------------------------------------
// case 3 — 4401 on a bad tunnel token
// ---------------------------------------------------------------------------

func TestRelayE2EBadTunnelToken4401(t *testing.T) {
	s := startE2EStack(t)

	// A client whose tunnel token file holds the WRONG token.
	c, tokenFile := newTestClient(t, s.relay.ClientURL(), e2eWrongToken, s.monitorHub, 15, 0.05, 0.2)
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(func() {
		cancel()
		c.Stop()
	})
	c.Start(ctx)

	// The relay closes the socket with code 4401 (§11.3) — the client
	// records it; the close reason carries no token.
	waitLastError(t, c, "4401", 5*time.Second)
	if c.Status().Connected {
		t.Error("status reports connected after a 4401 rejection")
	}
	if got := s.relay.RequestsSeen("/api/monitor/"); len(got) != 0 {
		t.Error("the rejected tunnel carried requests")
	}

	// The token file is read at EVERY connect attempt (§11.2):
	// rotating it on disk brings the tunnel up without a restart.
	if err := os.WriteFile(tokenFile, []byte(e2eMonitorTunnelToken), 0o600); err != nil {
		t.Fatalf("rotate token file: %v", err)
	}
	waitConnected(t, c, 10*time.Second)
	resp := clientLegGet(t, s.relay.HTTPOrigin(), "/api/monitor/state", sharedHeader())
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET after token rotation = %d, want 200", resp.StatusCode)
	}
}

// ---------------------------------------------------------------------------
// case 4 — 503 with the JSON error body after DropTunnel
// ---------------------------------------------------------------------------

func TestRelayE2ETunnelDown503(t *testing.T) {
	s := startE2EStack(t)
	// The monitor tunnel uses a huge backoff: once dropped, it stays
	// down for the whole test (a deterministic 503 window).
	s.startTunnelClients(t, 30, 60)

	// Sanity: the monitor namespace answers while the tunnel is up.
	resp := clientLegGet(t, s.relay.HTTPOrigin(), "/api/monitor/state", sharedHeader())
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET before the drop = %d, want 200", resp.StatusCode)
	}

	// Drop the tunnel leg: client-leg requests get 503 with the JSON
	// error body (§11.4, B.20).
	s.relay.DropTunnel("/api/monitor/")
	resp = clientLegGet(t, s.relay.HTTPOrigin(), "/api/monitor/state", sharedHeader())
	if resp.StatusCode != http.StatusServiceUnavailable {
		t.Fatalf("GET after the drop = %d, want 503", resp.StatusCode)
	}
	eb := decodeErrorBody(t, resp)
	if eb.Error != "tunnel_down" || eb.Message != "the tunnel to this backend is down" {
		t.Errorf("error body = %+v, want the tunnel_down envelope", eb)
	}

	// The foreign namespace is unaffected (isolation under failure).
	resp = clientLegGet(t, s.relay.HTTPOrigin(), "/api/other/ping", sharedHeader())
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("foreign GET during the monitor outage = %d, want 200", resp.StatusCode)
	}

	// The dropped tunnel does not silently come back within the test
	// window (the client waits out its 30 s backoff).
	time.Sleep(300 * time.Millisecond)
	resp = clientLegGet(t, s.relay.HTTPOrigin(), "/api/monitor/state", sharedHeader())
	resp.Body.Close()
	if resp.StatusCode != http.StatusServiceUnavailable {
		t.Fatalf("GET 300 ms after the drop = %d, want 503 (the tunnel must stay down)", resp.StatusCode)
	}
}

// ---------------------------------------------------------------------------
// case 5 — the whitelist rejects mutations and foreign paths; the hub
// answers 403 even when a relay leg forwards them deliberately
// (defense in depth, §15.8 assertion 9)
// ---------------------------------------------------------------------------

func TestRelayE2EWhitelistRejectsMutationsAndForeignPaths(t *testing.T) {
	s := startE2EStack(t)
	s.startTunnelClients(t, 1, 60)

	// Relay layer (§11.4): mutations under the namespace → 405 with
	// the B.20 envelope, never forwarded into the tunnel.
	resp := clientLegRequest(t, s.relay.HTTPOrigin(), http.MethodPost, "/api/monitor/state", sharedHeader(), nil)
	if resp.StatusCode != http.StatusMethodNotAllowed {
		t.Fatalf("POST under the namespace = %d, want 405", resp.StatusCode)
	}
	eb := decodeErrorBody(t, resp)
	if eb.Error != "method_not_allowed" || eb.Message != "mutations are not allowed on the monitor namespace" {
		t.Errorf("error body = %+v, want the method_not_allowed envelope", eb)
	}
	if got := s.relay.RequestsSeen("/api/monitor/"); len(got) != 0 {
		t.Errorf("the mutation reached the backend: %+v", got)
	}
	if got := s.monitorHub.requests(); len(got) != 0 {
		t.Errorf("the mutation reached the hub handler: %d request(s)", len(got))
	}

	// Defense in depth: a hostile tunnel leg that deliberately
	// forwards forbidden frames — the hub-side FIXED whitelist answers
	// 403 tunnel_forbidden even then (§15.8 assertion 9). The A.11
	// fence has no frame-injection control, so the hostile leg is a
	// scripted endpoint of this test file.
	ht := newHostileTunnel(t)
	done := make(chan struct{})
	type verdict struct {
		status int
		body   string
	}
	var verdicts []verdict
	ht.onConnect = func(conn *websocket.Conn, _ HelloFrame, _ int) {
		if err := conn.WriteJSON(WelcomeFrame{Type: "welcome"}); err != nil {
			t.Errorf("hostile: welcome: %v", err)
			close(done)
			return
		}
		forbidden := []HTTPFrame{
			{Type: "http", ID: 1, Method: "POST", Path: "/api/monitor/state"},
			{Type: "http", ID: 2, Method: "GET", Path: "/api/admin/settings"},
			{Type: "http", ID: 3, Method: "GET", Path: "/api/other/ping"},
			{Type: "http", ID: 4, Method: "GET", Path: "/v1/models"},
		}
		// One frame at a time, waiting for its full reply: the hub
		// dispatches concurrently, so parallel frames would interleave
		// their response streams on the tunnel.
		for _, f := range forbidden {
			if err := conn.WriteJSON(f); err != nil {
				t.Errorf("hostile: send frame id %d: %v", f.ID, err)
				close(done)
				return
			}
			types, chunks, status, err := readFramesUntilEnd(conn, f.ID)
			if err != nil {
				t.Errorf("hostile: read reply to id %d: %v", f.ID, err)
				close(done)
				return
			}
			if strings.Join(types, ",") != "http_resp,body,end" {
				t.Errorf("hostile: id %d frames = %v, want [http_resp body end]", f.ID, types)
				continue
			}
			verdicts = append(verdicts, verdict{status: status, body: strings.Join(chunks, "")})
		}
		close(done)
		// Hold the tunnel so the client does not reconnect.
		for {
			if _, _, err := conn.ReadMessage(); err != nil {
				return
			}
		}
	}
	// A real client against the hostile leg; its dispatch handler must
	// never be invoked (the whitelist answers before dispatch).
	var dispatched atomic.Int32
	counting := http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		dispatched.Add(1)
	})
	c, _ := newTestClient(t, ht.url(), "fake-tunnel-token", counting, 15, 1, 60)
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(func() {
		cancel()
		c.Stop()
	})
	c.Start(ctx)
	select {
	case <-done:
	case <-time.After(10 * time.Second):
		t.Fatal("the hostile tunnel did not finish within 10s")
	}
	if len(verdicts) != forbiddenFrameCount {
		t.Fatalf("verdicts = %d, want %d", len(verdicts), forbiddenFrameCount)
	}
	for i, v := range verdicts {
		if v.status != http.StatusForbidden {
			t.Errorf("forbidden frame %d: status = %d, want 403", i+1, v.status)
		}
		if !strings.Contains(v.body, "tunnel_forbidden") {
			t.Errorf("forbidden frame %d: body = %q, want the tunnel_forbidden envelope", i+1, v.body)
		}
	}
	if got := dispatched.Load(); got != 0 {
		t.Errorf("the whitelist dispatched %d forbidden request(s); want 0", got)
	}
}

// forbiddenFrameCount is the number of deliberately forwarded frames
// of case 5's hostile leg.
const forbiddenFrameCount = 4

// ---------------------------------------------------------------------------
// case 6 — the client header is stripped; the frame's client IP is the
// true peer, delivered via the tunnel context only
// ---------------------------------------------------------------------------

func TestRelayE2EClientHeaderStrippedAndClientIPFromContext(t *testing.T) {
	s := startE2EStack(t)
	s.startTunnelClients(t, 1, 60)

	// The monitor app sends the shared client header, forwards its
	// Authorization end-to-end — and forges X-Hub-Client-Ip, which
	// the relay must OVERWRITE with the true peer IP (§11.4).
	hdr := map[string]string{
		"X-Hub-Relay":     e2eSharedClientToken,
		"Authorization":   "Bearer " + e2eMonitorAuthToken,
		"X-Hub-Client-Ip": "203.0.113.99",
	}
	resp := clientLegGet(t, s.relay.HTTPOrigin(), "/api/monitor/state", hdr)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET = %d, want 200", resp.StatusCode)
	}
	resp.Body.Close()

	// What the fake hub received via the tunnel:
	seen := s.monitorHub.requests()
	if len(seen) != 1 {
		t.Fatalf("monitor hub requests = %d, want 1", len(seen))
	}
	got := seen[0]
	if got.Method != http.MethodGet || got.URI != "/api/monitor/state" {
		t.Errorf("dispatched request = %s %s, want GET /api/monitor/state", got.Method, got.URI)
	}
	// The true peer IP arrived via the tunnel CONTEXT ...
	if got.ClientIP != "127.0.0.1" {
		t.Errorf("ClientIP(context) = %q, want the true peer 127.0.0.1", got.ClientIP)
	}
	// ... never as an HTTP header; the forged value is gone.
	if h := got.Header.Get("X-Hub-Client-Ip"); h != "" {
		t.Errorf("dispatched request carries X-Hub-Client-Ip header %q, want none", h)
	}
	if got.ClientIP == "203.0.113.99" {
		t.Error("the forged X-Hub-Client-Ip value survived")
	}
	// The client header was stripped before the tunnel and never
	// reached the hub.
	if h := got.Header.Get("X-Hub-Relay"); h != "" {
		t.Errorf("dispatched request carries the client header %q, want it stripped", h)
	}
	// The monitor Authorization is forwarded end-to-end.
	if h := got.Header.Get("Authorization"); h != "Bearer "+e2eMonitorAuthToken {
		t.Errorf("Authorization = %q, want it forwarded", h)
	}

	// The relay's own recording (the frame headers as forwarded)
	// agrees: true peer IP set, client header absent, Authorization
	// present.
	fr := s.relay.RequestsSeen("/api/monitor/")
	if len(fr) != 1 {
		t.Fatalf("relaytest recording = %d requests, want 1", len(fr))
	}
	if v := fr[0].Header.Get("X-Hub-Client-Ip"); v != "127.0.0.1" {
		t.Errorf("frame X-Hub-Client-Ip = %q, want the true peer 127.0.0.1", v)
	}
	if v := fr[0].Header.Get("X-Hub-Relay"); v != "" {
		t.Errorf("frame carries the client header %q, want it stripped", v)
	}
	if v := fr[0].Header.Get("Authorization"); v != "Bearer "+e2eMonitorAuthToken {
		t.Errorf("frame Authorization = %q, want it forwarded", v)
	}
}

// ---------------------------------------------------------------------------
// case 7 — reconnect after a relay restart
// ---------------------------------------------------------------------------

func TestRelayE2EReconnectAfterRelayRestart(t *testing.T) {
	s := startE2EStack(t)
	// Fast backoff so the reconnect window stays short (the
	// exponential sequence itself is unit-tested: TestNextBackoff).
	c := startTestClient(t, s.relay.ClientURL(), e2eMonitorTunnelToken, s.monitorHub, 0.2, 0.05, 0.5)

	// Stop the whole relay.
	addr := strings.TrimPrefix(s.relay.HTTPOrigin(), "http://")
	s.relay.Stop()

	// The client detects the drop ...
	waitDisconnected(t, c, 5*time.Second)

	// ... and a fresh relay on the same address comes back up (the
	// listener may need a moment to release the port).
	r2 := relaytest.New(relaytest.Options{
		Addr:         addr,
		ClientToken:  e2eSharedClientToken,
		ClientHeader: "X-Hub-Relay",
	},
		relaytest.Backend{Namespace: "/api/monitor/", TunnelToken: e2eMonitorTunnelToken, Handler: s.monitorHub},
		relaytest.Backend{Namespace: "/api/other/", TunnelToken: e2eOtherTunnelToken, Handler: s.otherHub},
	)
	var startErr error
	for i := 0; i < 20; i++ {
		startErr = r2.Start(context.Background())
		if startErr == nil {
			break
		}
		time.Sleep(50 * time.Millisecond)
	}
	if startErr != nil {
		t.Fatalf("restart the relay on %s: %v", addr, startErr)
	}
	t.Cleanup(r2.Stop)

	// Backoff, then a working tunnel again.
	waitConnected(t, c, 15*time.Second)
	resp := clientLegGet(t, r2.HTTPOrigin(), "/api/monitor/state", sharedHeader())
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET after the restart = %d, want 200", resp.StatusCode)
	}
	if got := r2.RequestsSeen("/api/monitor/"); len(got) != 1 {
		t.Errorf("restarted relay requests = %d, want 1", len(got))
	}
}

// ---------------------------------------------------------------------------
// case 8 — SSE streams through the tunnel
// ---------------------------------------------------------------------------

func TestRelayE2ESSEStreamsThroughTunnel(t *testing.T) {
	s := startE2EStack(t)
	s.startTunnelClients(t, 1, 60)

	// A client with a generous overall timeout: the stream itself
	// lasts ~600 ms.
	sseClient := &http.Client{Timeout: 10 * time.Second}
	req, err := http.NewRequest(http.MethodGet, s.relay.HTTPOrigin()+"/api/monitor/events", nil)
	if err != nil {
		t.Fatalf("build SSE request: %v", err)
	}
	for k, v := range sharedHeader() {
		req.Header.Set(k, v)
	}
	resp, err := sseClient.Do(req)
	if err != nil {
		t.Fatalf("SSE request: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("SSE status = %d, want 200", resp.StatusCode)
	}
	if ct := resp.Header.Get("Content-Type"); !strings.HasPrefix(ct, "text/event-stream") {
		t.Errorf("SSE Content-Type = %q, want text/event-stream", ct)
	}

	// Collect the three chunks with their arrival times.
	br := bufio.NewReader(resp.Body)
	start := time.Now()
	var ticks []string
	var arrivals []time.Duration
	for len(ticks) < 3 {
		line, rerr := br.ReadString('\n')
		if rerr != nil {
			t.Fatalf("SSE read after %d ticks: %v", len(ticks), rerr)
		}
		line = strings.TrimSpace(line)
		if strings.HasPrefix(line, "data: ") {
			ticks = append(ticks, strings.TrimPrefix(line, "data: "))
			arrivals = append(arrivals, time.Since(start))
		}
	}

	want := []string{"tick-1", "tick-2", "tick-3"}
	for i := range want {
		if ticks[i] != want[i] {
			t.Fatalf("SSE ticks = %q, want %q", ticks, want)
		}
	}
	// The streaming proof: chunks are 200 ms apart; a buffering leg
	// would deliver all three at once near the end (~600 ms). The
	// first chunk must arrive early, and the spread must span the
	// handler's sleeps.
	if arrivals[0] > 150*time.Millisecond {
		t.Errorf("first SSE chunk arrived at %s — the stream looks buffered", arrivals[0])
	}
	if spread := arrivals[2] - arrivals[0]; spread < 300*time.Millisecond {
		t.Errorf("SSE chunks arrived within %s — expected ~400 ms of streaming", spread)
	}
}

// ---------------------------------------------------------------------------
// case 9 — ws:// for non-loopback URLs is rejected at startup
// ---------------------------------------------------------------------------

func TestRelayE2EStartupRejectsNonLoopbackWS(t *testing.T) {
	// The config validation of §5.4 is the first line (config.
	// Validate); the client constructor is the second — exercised
	// here through the constructor itself (§17.11 case 9).
	cfg := config.Defaults()
	cfg.Relay = config.Relay{
		Enabled:         true,
		URL:             "ws://relay.example.invalid/tunnel",
		TunnelTokenFile: writeTokenFile(t, "fake-tunnel-token"),
		HeartbeatS:      15,
		BackoffMinS:     1,
		BackoffMaxS:     60,
		ClientHeader:    "X-Hub-Relay",
	}
	c := New(&fakeSource{cfg: &cfg}, discardLogger())
	c.SetHandler(http.NewServeMux())
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(func() {
		cancel()
		c.Stop()
	})
	c.Start(ctx)

	st := c.Status()
	if st.Connected {
		t.Fatal("status reports connected for a rejected relay URL")
	}
	if !st.Enabled {
		t.Error("status reports the relay disabled")
	}
	if !strings.Contains(st.LastError, "loopback") {
		t.Errorf("last_error = %q, want it to mention the loopback rule", st.LastError)
	}
	if st.URLMasked != "ws://relay…invalid/tunnel" {
		t.Errorf("url_masked = %q, want the B.14 shape", st.URLMasked)
	}

	// A disabled relay never even validates: no error, no dial.
	disabled := config.Defaults()
	c2 := New(&fakeSource{cfg: &disabled}, discardLogger())
	c2.Start(context.Background())
	if st2 := c2.Status(); st2.LastError != "" || st2.Enabled {
		t.Errorf("disabled status = %+v, want the zero shape", st2)
	}
}
