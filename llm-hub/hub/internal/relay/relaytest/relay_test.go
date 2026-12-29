// relay_test.go — unit tests for the reference relay itself: the
// client-leg contract (401/404/405/503/413), the tunnel handshake
// (4401), path routing and isolation, the X-Hub-Client-Ip overwrite,
// SSE streaming, the heartbeat both directions and the frame drops.
// Token values here are obviously fake and never reach test output.
//
// The test names avoid the TestRelayE2E prefix: these run with the
// full suite, the hermetic gate runs only the e2e cases.

package relaytest

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

// Obviously fake credentials for the unit tests.
const (
	testTunnelTokenA = "relaytest-fake-tunnel-token-a"
	testTunnelTokenB = "relaytest-fake-tunnel-token-b"
	testClientToken  = "relaytest-fake-client-token"
)

// ---------------------------------------------------------------------------
// helpers
// ---------------------------------------------------------------------------

// startTestRelay starts a reference relay on an ephemeral loopback port.
func startTestRelay(t *testing.T, opts Options, backends ...Backend) *Relay {
	t.Helper()
	if opts.Addr == "" {
		opts.Addr = "127.0.0.1:0"
	}
	r := New(opts, backends...)
	if err := r.Start(context.Background()); err != nil {
		t.Fatalf("Start: %v", err)
	}
	t.Cleanup(r.Stop)
	return r
}

// monitorBackend is the standard registered backend of these tests.
func monitorBackend(handler http.Handler) Backend {
	return Backend{Namespace: "/api/monitor/", TunnelToken: testTunnelTokenA, Handler: handler}
}

// echoHandler answers any request with a fixed JSON body.
func echoHandler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		fmt.Fprintf(w, `{"backend":"test","path":%q}`, r.URL.RequestURI())
	})
}

// authHeader is the client-leg credential header of these tests.
func authHeader() map[string]string {
	return map[string]string{"X-Hub-Relay": testClientToken}
}

// clientGet performs one client-leg request.
func clientGet(t *testing.T, r *Relay, path string, hdr map[string]string) *http.Response {
	t.Helper()
	req, err := http.NewRequest(http.MethodGet, r.HTTPOrigin()+path, nil)
	if err != nil {
		t.Fatalf("build request: %v", err)
	}
	for k, v := range hdr {
		req.Header.Set(k, v)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("client-leg request %s: %v", path, err)
	}
	return resp
}

// tunnelPeer is the test-side hub tunnel peer: it completes the
// hello/welcome handshake and answers tunneled requests. handler takes
// full control of the responses (the default answers 200 with the
// path echoed); it runs on the peer's own goroutine.
type tunnelPeer struct {
	conn *websocket.Conn
	done chan struct{}
}

// newTunnelPeer registers a tunnel peer with the default responder.
func newTunnelPeer(t *testing.T, r *Relay, token string) *tunnelPeer {
	t.Helper()
	return newTunnelPeerWith(t, r, token, defaultPeerHandler)
}

// newTunnelPeerWith registers a tunnel peer with a custom responder.
func newTunnelPeerWith(t *testing.T, r *Relay, token string, handler func(conn *websocket.Conn, f *httpFrame)) *tunnelPeer {
	t.Helper()
	conn, _, err := websocket.DefaultDialer.Dial(r.ClientURL(), nil)
	if err != nil {
		t.Fatalf("peer: dial tunnel: %v", err)
	}
	if err := conn.WriteJSON(helloFrame{Type: "hello", TunnelToken: token}); err != nil {
		t.Fatalf("peer: hello: %v", err)
	}
	_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	_, data, err := conn.ReadMessage()
	if err != nil {
		t.Fatalf("peer: welcome: %v", err)
	}
	var welcome welcomeFrame
	if err := json.Unmarshal(data, &welcome); err != nil || welcome.Type != "welcome" {
		t.Fatal("peer: the first frame is not a welcome")
	}
	p := &tunnelPeer{conn: conn, done: make(chan struct{})}
	go func() {
		defer close(p.done)
		for {
			_, data, rerr := conn.ReadMessage()
			if rerr != nil {
				return
			}
			var f httpFrame
			if json.Unmarshal(data, &f) != nil || f.Type != "http" {
				continue
			}
			handler(conn, &f)
		}
	}()
	t.Cleanup(func() {
		conn.Close()
		<-p.done
	})
	return p
}

// defaultPeerHandler answers with http_resp → body → end (200, the
// path echoed); HEAD requests get no body frame.
func defaultPeerHandler(conn *websocket.Conn, f *httpFrame) {
	headers := map[string]string{"Content-Type": "application/json"}
	if err := conn.WriteJSON(respFrame{Type: "http_resp", ID: f.ID, Status: 200, Headers: headers}); err != nil {
		return
	}
	if f.Method != http.MethodHead {
		body := fmt.Sprintf(`{"backend":"test","path":%q}`, f.Path)
		if err := conn.WriteJSON(bodyFrame{
			Type: "body", ID: f.ID,
			ChunkB64: base64.StdEncoding.EncodeToString([]byte(body)),
		}); err != nil {
			return
		}
	}
	_ = conn.WriteJSON(endFrame{Type: "end", ID: f.ID})
}

// decodeError reads a B.20 envelope response.
func decodeError(t *testing.T, resp *http.Response) errorBody {
	t.Helper()
	defer resp.Body.Close()
	var eb errorBody
	if err := json.NewDecoder(resp.Body).Decode(&eb); err != nil {
		t.Fatalf("decode error body of %d: %v", resp.StatusCode, err)
	}
	return eb
}

// errorBody is the B.20 envelope.
type errorBody struct {
	Error   string `json:"error"`
	Message string `json:"message"`
}

// ---------------------------------------------------------------------------
// /healthz and the client-leg auth
// ---------------------------------------------------------------------------

func TestReferenceRelayHealthz(t *testing.T) {
	r := startTestRelay(t, Options{ClientToken: testClientToken}, monitorBackend(echoHandler()))
	resp, err := http.Get(r.HTTPOrigin() + "/healthz") // no client header
	if err != nil {
		t.Fatalf("GET /healthz: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET /healthz = %d, want 200", resp.StatusCode)
	}
}

func TestReferenceRelayClientLegAuth(t *testing.T) {
	r := startTestRelay(t, Options{ClientToken: testClientToken}, monitorBackend(echoHandler()))

	// No client header → 401 with the B.20 envelope.
	resp := clientGet(t, r, "/api/monitor/state", nil)
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("GET without the client header = %d, want 401", resp.StatusCode)
	}
	eb := decodeError(t, resp)
	if eb.Error != "relay_unauthorized" || eb.Message != "missing or wrong relay client credential" {
		t.Errorf("error body = %+v, want the relay_unauthorized envelope", eb)
	}

	// A wrong client token → 401.
	resp = clientGet(t, r, "/api/monitor/state", map[string]string{"X-Hub-Relay": "relaytest-fake-wrong"})
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("GET with a wrong client header = %d, want 401", resp.StatusCode)
	}
	resp.Body.Close()

	// The check happens BEFORE routing: an unknown path without the
	// header answers 401, with it, 404.
	resp = clientGet(t, r, "/api/unknown/path", nil)
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("unknown path without the header = %d, want 401", resp.StatusCode)
	}
	resp.Body.Close()
	resp = clientGet(t, r, "/api/unknown/path", authHeader())
	if resp.StatusCode != http.StatusNotFound {
		t.Fatalf("unknown path with the header = %d, want 404", resp.StatusCode)
	}
	eb = decodeError(t, resp)
	if eb.Error != "not_found" {
		t.Errorf("error body = %+v, want not_found", eb)
	}
}

// ---------------------------------------------------------------------------
// the tunnel handshake: welcome, or close 4401
// ---------------------------------------------------------------------------

func TestReferenceRelayTunnelHandshake(t *testing.T) {
	r := startTestRelay(t, Options{ClientToken: testClientToken}, monitorBackend(echoHandler()))

	// A wrong tunnel token → close code 4401 (§11.3).
	conn, _, err := websocket.DefaultDialer.Dial(r.ClientURL(), nil)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	if err := conn.WriteJSON(helloFrame{Type: "hello", TunnelToken: "relaytest-fake-wrong"}); err != nil {
		t.Fatalf("hello: %v", err)
	}
	_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	_, _, err = conn.ReadMessage()
	conn.Close()
	var closeErr *websocket.CloseError
	if err == nil {
		t.Fatal("the wrong-token tunnel was not closed")
	}
	if ok := asCloseError(err, &closeErr); !ok || closeErr.Code != 4401 {
		t.Fatalf("close error = %v, want code 4401", err)
	}

	// The right token → welcome.
	newTunnelPeer(t, r, testTunnelTokenA) // succeeds or fails the test
}

// asCloseError is errors.As specialised to *websocket.CloseError.
func asCloseError(err error, target **websocket.CloseError) bool {
	ce, ok := err.(*websocket.CloseError)
	if ok {
		*target = ce
	}
	return ok
}

// ---------------------------------------------------------------------------
// routing and isolation
// ---------------------------------------------------------------------------

func TestReferenceRelayRoutingAndIsolation(t *testing.T) {
	other := Backend{Namespace: "/api/other/", TunnelToken: testTunnelTokenB, Handler: echoHandler()}
	r := startTestRelay(t, Options{ClientToken: testClientToken}, monitorBackend(echoHandler()), other)
	newTunnelPeer(t, r, testTunnelTokenA)
	newTunnelPeer(t, r, testTunnelTokenB)

	resp := clientGet(t, r, "/api/monitor/state", authHeader())
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET /api/monitor/state = %d, want 200", resp.StatusCode)
	}
	resp = clientGet(t, r, "/api/other/ping", authHeader())
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET /api/other/ping = %d, want 200", resp.StatusCode)
	}

	// Each backend recorded exactly its own request.
	if got := r.RequestsSeen("/api/monitor/"); len(got) != 1 || got[0].Path != "/api/monitor/state" {
		t.Errorf("monitor requests = %+v, want exactly the monitor request", got)
	}
	if got := r.RequestsSeen("/api/other/"); len(got) != 1 || got[0].Path != "/api/other/ping" {
		t.Errorf("other requests = %+v, want exactly the foreign request", got)
	}
	// An unknown namespace records nothing.
	if got := r.RequestsSeen("/api/nope/"); got != nil {
		t.Errorf("RequestsSeen(unknown) = %+v, want nil", got)
	}
}

// ---------------------------------------------------------------------------
// the method whitelist at the relay layer
// ---------------------------------------------------------------------------

func TestReferenceRelayMethodNotAllowed(t *testing.T) {
	r := startTestRelay(t, Options{ClientToken: testClientToken}, monitorBackend(echoHandler()))
	newTunnelPeer(t, r, testTunnelTokenA)

	// Mutations under the namespace → 405 with the B.20 envelope,
	// never forwarded into the tunnel.
	req, err := http.NewRequest(http.MethodPost, r.HTTPOrigin()+"/api/monitor/state", nil)
	if err != nil {
		t.Fatalf("build POST: %v", err)
	}
	for k, v := range authHeader() {
		req.Header.Set(k, v)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("POST: %v", err)
	}
	if resp.StatusCode != http.StatusMethodNotAllowed {
		t.Fatalf("POST under the namespace = %d, want 405", resp.StatusCode)
	}
	eb := decodeError(t, resp)
	if eb.Error != "method_not_allowed" || eb.Message != "mutations are not allowed on the monitor namespace" {
		t.Errorf("error body = %+v, want the method_not_allowed envelope", eb)
	}
	if got := r.RequestsSeen("/api/monitor/"); len(got) != 0 {
		t.Errorf("the mutation reached the backend: %+v", got)
	}

	// HEAD is allowed (no body on the wire).
	headReq, _ := http.NewRequest(http.MethodHead, r.HTTPOrigin()+"/api/monitor/state", nil)
	for k, v := range authHeader() {
		headReq.Header.Set(k, v)
	}
	headResp, err := http.DefaultClient.Do(headReq)
	if err != nil {
		t.Fatalf("HEAD: %v", err)
	}
	headResp.Body.Close()
	if headResp.StatusCode != http.StatusOK {
		t.Fatalf("HEAD under the namespace = %d, want 200", headResp.StatusCode)
	}

	// A mutation on an unregistered path answers 404 (routing first).
	unkReq, _ := http.NewRequest(http.MethodPost, r.HTTPOrigin()+"/api/unknown", nil)
	for k, v := range authHeader() {
		unkReq.Header.Set(k, v)
	}
	unkResp, err := http.DefaultClient.Do(unkReq)
	if err != nil {
		t.Fatalf("POST unknown: %v", err)
	}
	unkResp.Body.Close()
	if unkResp.StatusCode != http.StatusNotFound {
		t.Fatalf("POST on an unregistered path = %d, want 404", unkResp.StatusCode)
	}
}

// ---------------------------------------------------------------------------
// tunnel state: 503 down, recovery after DropTunnel
// ---------------------------------------------------------------------------

func TestReferenceRelayTunnelDown(t *testing.T) {
	r := startTestRelay(t, Options{ClientToken: testClientToken}, monitorBackend(echoHandler()))

	// No tunnel yet → 503 with the JSON error body.
	resp := clientGet(t, r, "/api/monitor/state", authHeader())
	if resp.StatusCode != http.StatusServiceUnavailable {
		t.Fatalf("GET without a tunnel = %d, want 503", resp.StatusCode)
	}
	eb := decodeError(t, resp)
	if eb.Error != "tunnel_down" || eb.Message != "the tunnel to this backend is down" {
		t.Errorf("error body = %+v, want the tunnel_down envelope", eb)
	}

	// A tunnel comes up → 200.
	newTunnelPeer(t, r, testTunnelTokenA)
	resp = clientGet(t, r, "/api/monitor/state", authHeader())
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET with a tunnel = %d, want 200", resp.StatusCode)
	}

	// DropTunnel → 503 again; a fresh tunnel → 200.
	r.DropTunnel("/api/monitor/")
	resp = clientGet(t, r, "/api/monitor/state", authHeader())
	if resp.StatusCode != http.StatusServiceUnavailable {
		t.Fatalf("GET after DropTunnel = %d, want 503", resp.StatusCode)
	}
	resp.Body.Close()
	newTunnelPeer(t, r, testTunnelTokenA)
	resp = clientGet(t, r, "/api/monitor/state", authHeader())
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET after re-registering = %d, want 200", resp.StatusCode)
	}
}

// ---------------------------------------------------------------------------
// the body cap: over 64 KiB → 413
// ---------------------------------------------------------------------------

func TestReferenceRelayBodyTooLarge(t *testing.T) {
	r := startTestRelay(t, Options{ClientToken: testClientToken}, monitorBackend(echoHandler()))
	newTunnelPeer(t, r, testTunnelTokenA)

	// Exactly at the cap: forwarded.
	resp := clientGetBody(t, r, strings.Repeat("a", defaultMaxBodyBytes))
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET at the body cap = %d, want 200", resp.StatusCode)
	}

	// One byte over: 413 with the B.20 envelope.
	resp = clientGetBody(t, r, strings.Repeat("a", defaultMaxBodyBytes+1))
	if resp.StatusCode != http.StatusRequestEntityTooLarge {
		t.Fatalf("GET over the body cap = %d, want 413", resp.StatusCode)
	}
	eb := decodeError(t, resp)
	if eb.Error != "relay_body_too_large" || eb.Message != "request body exceeds 64 KiB" {
		t.Errorf("error body = %+v, want the relay_body_too_large envelope", eb)
	}
}

// clientGetBody performs a GET that carries a request body.
func clientGetBody(t *testing.T, r *Relay, body string) *http.Response {
	t.Helper()
	req, err := http.NewRequest(http.MethodGet, r.HTTPOrigin()+"/api/monitor/state", strings.NewReader(body))
	if err != nil {
		t.Fatalf("build request: %v", err)
	}
	for k, v := range authHeader() {
		req.Header.Set(k, v)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("client-leg request: %v", err)
	}
	return resp
}

// ---------------------------------------------------------------------------
// the client header, X-Hub-Client-Ip and Authorization
// ---------------------------------------------------------------------------

func TestReferenceRelayClientIPAndHeaders(t *testing.T) {
	r := startTestRelay(t, Options{ClientToken: testClientToken}, monitorBackend(echoHandler()))

	var (
		mu       sync.Mutex
		captured *httpFrame
	)
	newTunnelPeerWith(t, r, testTunnelTokenA, func(conn *websocket.Conn, f *httpFrame) {
		mu.Lock()
		captured = f
		mu.Unlock()
		defaultPeerHandler(conn, f)
	})

	hdr := map[string]string{
		"X-Hub-Relay":     testClientToken,
		"Authorization":   "Bearer relaytest-fake-monitor-token",
		"X-Hub-Client-Ip": "203.0.113.99", // forged — must be overwritten
	}
	resp := clientGet(t, r, "/api/monitor/state?window_s=60", hdr)
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET = %d, want 200", resp.StatusCode)
	}

	mu.Lock()
	f := captured
	mu.Unlock()
	if f == nil {
		t.Fatal("the backend never received a frame")
	}
	// The query survives in the frame path.
	if f.Path != "/api/monitor/state?window_s=60" {
		t.Errorf("frame path = %q, want the full request URI", f.Path)
	}
	// The client header is stripped before the tunnel.
	if _, ok := f.Headers["X-Hub-Relay"]; ok {
		t.Error("the frame carries the client header, want it stripped")
	}
	// A client-supplied X-Hub-Client-Ip is OVERWRITTEN with the true
	// peer IP (§11.4) — the forged value is gone.
	if v := f.Headers["X-Hub-Client-Ip"]; v != "127.0.0.1" {
		t.Errorf("frame X-Hub-Client-Ip = %q, want the true peer 127.0.0.1", v)
	}
	// Authorization is forwarded end-to-end.
	if v := f.Headers["Authorization"]; v != "Bearer relaytest-fake-monitor-token" {
		t.Errorf("frame Authorization = %q, want it forwarded", v)
	}
	// The recording agrees with the frame.
	got := r.RequestsSeen("/api/monitor/")
	if len(got) != 1 {
		t.Fatalf("requests seen = %d, want 1", len(got))
	}
	if v := got[0].Header.Get("X-Hub-Client-Ip"); v != "127.0.0.1" {
		t.Errorf("recorded X-Hub-Client-Ip = %q, want 127.0.0.1", v)
	}
	if v := got[0].Header.Get("X-Hub-Relay"); v != "" {
		t.Errorf("recorded client header = %q, want it stripped", v)
	}
}

// ---------------------------------------------------------------------------
// SSE streaming through the tunnel
// ---------------------------------------------------------------------------

func TestReferenceRelaySSEStreams(t *testing.T) {
	r := startTestRelay(t, Options{ClientToken: testClientToken}, monitorBackend(echoHandler()))

	// The peer streams two chunks 200 ms apart.
	newTunnelPeerWith(t, r, testTunnelTokenA, func(conn *websocket.Conn, f *httpFrame) {
		_ = conn.WriteJSON(respFrame{
			Type: "http_resp", ID: f.ID, Status: 200,
			Headers: map[string]string{"Content-Type": "text/event-stream"},
		})
		for i, chunk := range []string{"chunk-1", "chunk-2"} {
			_ = conn.WriteJSON(bodyFrame{
				Type: "body", ID: f.ID,
				ChunkB64: base64.StdEncoding.EncodeToString([]byte(chunk)),
			})
			if i == 0 {
				time.Sleep(200 * time.Millisecond)
			}
		}
		_ = conn.WriteJSON(endFrame{Type: "end", ID: f.ID})
	})

	resp := clientGet(t, r, "/api/monitor/events", authHeader())
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET = %d, want 200", resp.StatusCode)
	}
	// The chunks must arrive spread over time, not buffered to the end.
	buf := make([]byte, 7)
	start := time.Now()
	if _, err := io.ReadFull(resp.Body, buf); err != nil {
		t.Fatalf("read first chunk: %v", err)
	}
	first := time.Since(start)
	if _, err := io.ReadFull(resp.Body, buf); err != nil {
		t.Fatalf("read second chunk: %v", err)
	}
	spread := time.Since(start)
	if string(buf) != "chunk-2" {
		t.Errorf("second chunk = %q, want chunk-2", buf)
	}
	if spread < 150*time.Millisecond {
		t.Errorf("chunks arrived within %s — the stream looks buffered", spread)
	}
	if first > 100*time.Millisecond {
		t.Errorf("first chunk arrived at %s — expected it early", first)
	}
}

// ---------------------------------------------------------------------------
// the heartbeat, both directions
// ---------------------------------------------------------------------------

func TestReferenceRelayPingPong(t *testing.T) {
	r := startTestRelay(t, Options{ClientToken: testClientToken, Heartbeat: 50 * time.Millisecond},
		monitorBackend(echoHandler()))

	conn, _, err := websocket.DefaultDialer.Dial(r.ClientURL(), nil)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer conn.Close()
	if err := conn.WriteJSON(helloFrame{Type: "hello", TunnelToken: testTunnelTokenA}); err != nil {
		t.Fatalf("hello: %v", err)
	}
	_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	_, data, err := conn.ReadMessage()
	if err != nil {
		t.Fatalf("welcome: %v", err)
	}
	var welcome welcomeFrame
	if err := json.Unmarshal(data, &welcome); err != nil || welcome.Type != "welcome" {
		t.Fatal("the first frame is not a welcome")
	}

	// Hub → relay ping: the relay answers a pong.
	if err := conn.WriteJSON(pingFrame{Type: "ping"}); err != nil {
		t.Fatalf("send ping: %v", err)
	}
	var sawPong, sawRelayPing bool
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) && !(sawPong && sawRelayPing) {
		_ = conn.SetReadDeadline(time.Now().Add(deadline.Sub(time.Now())))
		_, data, rerr := conn.ReadMessage()
		if rerr != nil {
			t.Fatalf("read frame: %v", rerr)
		}
		var env struct {
			Type string `json:"type"`
		}
		if json.Unmarshal(data, &env) != nil {
			continue
		}
		switch env.Type {
		case "pong":
			sawPong = true
		case "ping":
			// The relay's own heartbeat (§11.3 "both directions");
			// answer it like the hub does.
			sawRelayPing = true
			_ = conn.WriteJSON(pongFrame{Type: "pong"})
		}
	}
	if !sawPong {
		t.Error("the relay never answered the hub's ping")
	}
	if !sawRelayPing {
		t.Error("the relay never sent its own heartbeat ping")
	}
}

// ---------------------------------------------------------------------------
// malformed and wrong-direction frames are dropped
// ---------------------------------------------------------------------------

func TestReferenceRelayDropsBadFrames(t *testing.T) {
	r := startTestRelay(t, Options{ClientToken: testClientToken}, monitorBackend(echoHandler()))

	conn, _, err := websocket.DefaultDialer.Dial(r.ClientURL(), nil)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer conn.Close()
	if err := conn.WriteJSON(helloFrame{Type: "hello", TunnelToken: testTunnelTokenA}); err != nil {
		t.Fatalf("hello: %v", err)
	}
	_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, _, err := conn.ReadMessage(); err != nil {
		t.Fatalf("welcome: %v", err)
	}

	// The junk battery: malformed JSON, an unknown type and a
	// wrong-direction http frame — all dropped, no reply, the tunnel
	// survives.
	junk := []string{
		`not json at all`,
		`{"type":"bogus"}`,
		`{"type":"http","id":1,"method":"GET","path":"/api/monitor/evil"}`,
	}
	for _, j := range junk {
		if err := conn.WriteMessage(websocket.TextMessage, []byte(j)); err != nil {
			t.Fatalf("send junk: %v", err)
		}
	}

	// A real request still flows through the tunnel.
	result := make(chan int, 1)
	go func() {
		req, _ := http.NewRequest(http.MethodGet, r.HTTPOrigin()+"/api/monitor/state", nil)
		for k, v := range authHeader() {
			req.Header.Set(k, v)
		}
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			result <- -1
			return
		}
		resp.Body.Close()
		result <- resp.StatusCode
	}()
	_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	for {
		_, data, rerr := conn.ReadMessage()
		if rerr != nil {
			t.Fatalf("read forwarded frame: %v", rerr)
		}
		var f httpFrame
		if json.Unmarshal(data, &f) != nil || f.Type != "http" {
			continue
		}
		defaultPeerHandler(conn, &f)
		break
	}
	if code := <-result; code != http.StatusOK {
		t.Errorf("GET after the junk battery = %d, want 200 (the tunnel must survive)", code)
	}
}

// ---------------------------------------------------------------------------
// Stop wakes the pending handler legs
// ---------------------------------------------------------------------------

func TestReferenceRelayStopWakesPending(t *testing.T) {
	r := startTestRelay(t, Options{ClientToken: testClientToken}, monitorBackend(echoHandler()))

	// A peer that never answers: the handler leg waits for the tunnel
	// response.
	blocked := make(chan struct{})
	newTunnelPeerWith(t, r, testTunnelTokenA, func(conn *websocket.Conn, f *httpFrame) {
		<-blocked // hold until the test releases it
		defaultPeerHandler(conn, f)
	})

	// -1 = the request itself failed (the listener died): also fine,
	// hanging is what must not happen. The request is issued without
	// t.Fatalf because it runs on a non-test goroutine.
	done := make(chan int, 1)
	go func() {
		req, err := http.NewRequest(http.MethodGet, r.HTTPOrigin()+"/api/monitor/state", nil)
		if err != nil {
			done <- -1
			return
		}
		for k, v := range authHeader() {
			req.Header.Set(k, v)
		}
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			done <- -1
			return
		}
		resp.Body.Close()
		done <- resp.StatusCode
	}()
	// Give the request time to reach the tunnel, then stop the relay:
	// the waiting handler leg must not hang.
	time.Sleep(100 * time.Millisecond)
	r.Stop()
	close(blocked)
	select {
	case status := <-done:
		if status != http.StatusServiceUnavailable {
			t.Logf("pending request finished with status %d (acceptable: the listener is closed)", status)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("Stop did not wake the pending handler leg")
	}
}
