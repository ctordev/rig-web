// client_test.go — unit tests for the tunnel client (plan §17.11
// step 6): the frame codec, the whitelist table, the backoff sequence,
// the heartbeat timeouts, the URL mask, the config validation of the
// constructor and the dispatch semantics (context client IP, frame
// drops). Token values here are obviously fake and never reach test
// output or logs.

package relay

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/gorilla/websocket"

	"llm-hub/internal/config"
)

// ---------------------------------------------------------------------------
// shared helpers (also used by e2e_test.go)
// ---------------------------------------------------------------------------

// fakeSource is a config.Source over a mutable snapshot (tests only).
type fakeSource struct {
	mu  sync.Mutex
	cfg *config.Config
}

func (s *fakeSource) Snapshot() *config.Config {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.cfg
}

func (s *fakeSource) set(cfg *config.Config) {
	s.mu.Lock()
	s.cfg = cfg
	s.mu.Unlock()
}

// writeTokenFile writes a fake secret file (0600) in the test's temp
// directory — the container scratch, removed with the test.
func writeTokenFile(t *testing.T, content string) string {
	t.Helper()
	p := filepath.Join(t.TempDir(), "token")
	if err := os.WriteFile(p, []byte(content), 0o600); err != nil {
		t.Fatalf("write token file: %v", err)
	}
	return p
}

// discardLogger keeps test output clean; the client logs no secrets.
func discardLogger() *slog.Logger {
	return slog.New(slog.NewTextHandler(io.Discard, nil))
}

// hostileTunnel is a minimal WSS tunnel endpoint for tests: it
// completes the hello handshake and hands the connection to the
// test's onConnect hook, which drives the conversation. It is the
// relaytest counterpart for the cases where a test needs a
// misbehaving or scripted relay leg.
type hostileTunnel struct {
	tunnelURL string

	mu     sync.Mutex
	hellos []string // tunnel tokens received (fake test values only)
	conns  int

	onConnect func(conn *websocket.Conn, hello HelloFrame, attempt int)
}

// newHostileTunnel starts the scripted tunnel endpoint on loopback.
func newHostileTunnel(t *testing.T) *hostileTunnel {
	t.Helper()
	ht := &hostileTunnel{}
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		upgrader := websocket.Upgrader{CheckOrigin: func(*http.Request) bool { return true }}
		conn, err := upgrader.Upgrade(w, r, nil)
		if err != nil {
			return
		}
		defer conn.Close()
		_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
		_, data, err := conn.ReadMessage()
		if err != nil {
			return
		}
		var hello HelloFrame
		if err := json.Unmarshal(data, &hello); err != nil || hello.Type != "hello" {
			return
		}
		ht.mu.Lock()
		ht.conns++
		ht.hellos = append(ht.hellos, hello.TunnelToken)
		attempt := ht.conns
		ht.mu.Unlock()
		if ht.onConnect != nil {
			ht.onConnect(conn, hello, attempt)
		}
	}))
	srv.Start()
	ht.tunnelURL = "ws://" + strings.TrimPrefix(srv.URL, "http://") + "/tunnel"
	t.Cleanup(srv.Close)
	return ht
}

// url is the tunnel endpoint URL.
func (h *hostileTunnel) url() string { return h.tunnelURL }

// attempts is the number of tunnel connections accepted so far.
func (h *hostileTunnel) attempts() int {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.conns
}

// lastHello is the tunnel token of the most recent hello (a fake test
// value — compare it, never log it).
func (h *hostileTunnel) lastHello() string {
	h.mu.Lock()
	defer h.mu.Unlock()
	if len(h.hellos) == 0 {
		return ""
	}
	return h.hellos[len(h.hellos)-1]
}

// closeWithCode answers a tunnel handshake with an application close
// code (4401 = wrong tunnel token, §11.3).
func closeWithCode(conn *websocket.Conn, code int, reason string) {
	_ = conn.WriteControl(websocket.CloseMessage,
		websocket.FormatCloseMessage(code, reason),
		time.Now().Add(5*time.Second))
	conn.Close()
}

// newTestClient builds a real tunnel client over a fake config source
// pointing at the given URL with a fake tunnel token file.
func newTestClient(t *testing.T, url, token string, handler http.Handler, heartbeatS, bMin, bMax float64) (*Client, string) {
	t.Helper()
	tokenFile := writeTokenFile(t, token)
	cfg := config.Defaults()
	cfg.Relay = config.Relay{
		Enabled:         true,
		URL:             url,
		TunnelTokenFile: tokenFile,
		HeartbeatS:      heartbeatS,
		BackoffMinS:     bMin,
		BackoffMaxS:     bMax,
		ClientHeader:    "X-Hub-Relay",
	}
	c := New(&fakeSource{cfg: &cfg}, discardLogger())
	c.SetHandler(handler)
	return c, tokenFile
}

// waitConnected polls until the client reports a connected tunnel.
func waitConnected(t *testing.T, c *Client, timeout time.Duration) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if c.Status().Connected {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("tunnel client not connected within %s (last_error: %q)", timeout, c.Status().LastError)
}

// waitDisconnected polls until the client reports no tunnel.
func waitDisconnected(t *testing.T, c *Client, timeout time.Duration) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if !c.Status().Connected {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("tunnel client still connected after %s", timeout)
}

// waitLastError polls until LastError contains substr. Error texts
// never carry token values (a design guarantee of the client), so the
// failure message below is secret-free.
func waitLastError(t *testing.T, c *Client, substr string, timeout time.Duration) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if strings.Contains(c.Status().LastError, substr) {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("no %q in last_error within %s (last_error: %q)", substr, timeout, c.Status().LastError)
}

// startTestClient starts a tunnel client against url with a fake token
// and waits until it is connected.
func startTestClient(t *testing.T, url, token string, handler http.Handler, heartbeatS, bMin, bMax float64) *Client {
	t.Helper()
	tokenFile := writeTokenFile(t, token)
	cfg := config.Defaults()
	cfg.Relay = config.Relay{
		Enabled:         true,
		URL:             url,
		TunnelTokenFile: tokenFile,
		HeartbeatS:      heartbeatS,
		BackoffMinS:     bMin,
		BackoffMaxS:     bMax,
		ClientHeader:    "X-Hub-Relay",
	}
	c := New(&fakeSource{cfg: &cfg}, discardLogger())
	c.SetHandler(handler)
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(func() {
		cancel()
		c.Stop()
	})
	c.Start(ctx)
	waitConnected(t, c, 5*time.Second)
	return c
}

// ---------------------------------------------------------------------------
// URL mask (B.14)
// ---------------------------------------------------------------------------

func TestMaskURL(t *testing.T) {
	tests := []struct{ in, want string }{
		// The B.14 example, exactly.
		{"wss://relay.example.invalid/tunnel", "wss://relay…invalid/tunnel"},
		// The port is not a label and carries no secret — kept.
		{"ws://127.0.0.1:8090/tunnel", "ws://127…1:8090/tunnel"},
		// A single-label host stays as it is (nothing to elide).
		{"wss://localhost:9000/t", "wss://localhost:9000/t"},
		// The query is elided (it could carry secrets).
		{"wss://a.b.c.d:123/x?token=q", "wss://a…d:123/x"},
		// Userinfo is elided.
		{"wss://user:pass@relay.example.invalid/t", "wss://relay…invalid/t"},
		// IPv6 keeps its brackets.
		{"wss://[::1]:9000/t", "wss://[::1]:9000/t"},
		{"", ""},
		{"not a url at all", ""},
	}
	for _, tc := range tests {
		if got := maskURL(tc.in); got != tc.want {
			t.Errorf("maskURL(%q) = %q, want %q", tc.in, got, tc.want)
		}
	}
}

// ---------------------------------------------------------------------------
// the fixed whitelist
// ---------------------------------------------------------------------------

func TestTunnelAllowed(t *testing.T) {
	tests := []struct {
		method string
		path   string
		want   bool
	}{
		{http.MethodGet, "/api/monitor/state", true},
		{http.MethodGet, "/api/monitor/events", true},
		{http.MethodGet, "/api/monitor/", true},
		{http.MethodGet, "/api/monitor/history?window_s=3600", true},
		{http.MethodHead, "/api/monitor/state", true},
		{http.MethodPost, "/api/monitor/state", false},
		{http.MethodPut, "/api/monitor/state", false},
		{http.MethodDelete, "/api/monitor/state", false},
		{http.MethodPatch, "/api/monitor/state", false},
		{http.MethodGet, "/api/other/ping", false},
		{http.MethodGet, "/v1/models", false},
		{http.MethodGet, "/api/settings", false},
		{http.MethodGet, "/", false},
		// The prefix requires the trailing slash.
		{http.MethodGet, "/api/monitorx", false},
		{http.MethodGet, "/api/monitor", false},
		// An empty method never passes.
		{"", "/api/monitor/state", false},
	}
	for _, tc := range tests {
		u, err := url.Parse(tc.path)
		if err != nil {
			t.Fatalf("parse %q: %v", tc.path, err)
		}
		if got := tunnelAllowed(tc.method, u); got != tc.want {
			t.Errorf("tunnelAllowed(%q, %q) = %v, want %v", tc.method, tc.path, got, tc.want)
		}
	}
	if tunnelAllowed(http.MethodGet, nil) {
		t.Error("tunnelAllowed(GET, nil) = true, want false")
	}
}

// ---------------------------------------------------------------------------
// the constructor's config validation (§5.4 second line, e2e case 9)
// ---------------------------------------------------------------------------

func TestValidateRelayConfig(t *testing.T) {
	tests := []struct {
		name    string
		relay   config.Relay
		wantErr string // "" = accepted
	}{
		{"ws loopback v4", config.Relay{URL: "ws://127.0.0.1:9000/tunnel"}, ""},
		{"ws loopback localhost", config.Relay{URL: "ws://localhost:9000/tunnel"}, ""},
		{"ws loopback v6", config.Relay{URL: "ws://[::1]:9000/tunnel"}, ""},
		{"ws non-loopback", config.Relay{URL: "ws://relay.example.invalid/tunnel"}, "loopback"},
		{"wss non-loopback without ca", config.Relay{URL: "wss://relay.example.invalid/tunnel"}, "ca_file"},
		{"wss non-loopback with ca", config.Relay{URL: "wss://relay.example.invalid/tunnel", CAFile: "/etc/llm-hub/relay-ca.pem"}, ""},
		{"wss loopback without ca", config.Relay{URL: "wss://127.0.0.1:9000/tunnel"}, ""},
		{"https scheme", config.Relay{URL: "https://relay.example.invalid/tunnel"}, "scheme must be wss"},
		{"empty url", config.Relay{}, "relay.url is required"},
		{"empty host", config.Relay{URL: "wss:///tunnel"}, "host must not be empty"},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			_, err := validateRelayConfig(&tc.relay)
			if tc.wantErr == "" {
				if err != nil {
					t.Fatalf("validateRelayConfig(%+v) = %v, want nil", tc.relay, err)
				}
				return
			}
			if err == nil || !strings.Contains(err.Error(), tc.wantErr) {
				t.Fatalf("validateRelayConfig(%+v) = %v, want error containing %q", tc.relay, err, tc.wantErr)
			}
		})
	}
}

// TestClientConstructionRejectsBadURL covers e2e case 9 at unit level:
// an enabled relay block with ws:// for a non-loopback URL is rejected
// by the constructor; Start then refuses to run and Status carries the
// reason.
func TestClientConstructionRejectsBadURL(t *testing.T) {
	cfg := config.Defaults()
	cfg.Relay = config.Relay{
		Enabled:         true,
		URL:             "ws://relay.example.invalid/tunnel",
		TunnelTokenFile: writeTokenFile(t, "fake-tunnel-token"),
	}
	c := New(&fakeSource{cfg: &cfg}, discardLogger())
	c.SetHandler(http.NewServeMux())
	c.Start(context.Background()) // must not panic, must not dial
	st := c.Status()
	if st.Connected {
		t.Fatal("status reports connected for a rejected relay URL")
	}
	if !strings.Contains(st.LastError, "loopback") {
		t.Fatalf("last_error = %q, want it to mention the loopback rule", st.LastError)
	}
	// The masked URL keeps the B.14 shape.
	if st.URLMasked != "ws://relay…invalid/tunnel" {
		t.Fatalf("url_masked = %q, want %q", st.URLMasked, "ws://relay…invalid/tunnel")
	}
}

// ---------------------------------------------------------------------------
// the backoff sequence
// ---------------------------------------------------------------------------

func TestNextBackoff(t *testing.T) {
	const minS, maxS = time.Second, 60 * time.Second
	// The sequence 1 s doubling to the 60 s cap, then capped.
	want := []time.Duration{
		1 * time.Second, 2 * time.Second, 4 * time.Second, 8 * time.Second,
		16 * time.Second, 32 * time.Second, 60 * time.Second, 60 * time.Second,
	}
	cur := minS
	for i, w := range want {
		if cur != w {
			t.Fatalf("step %d: delay = %s, want %s", i, cur, w)
		}
		cur = nextBackoff(cur, minS, maxS)
	}
	// The reset after a welcome starts over at the minimum.
	if got := nextBackoff(minS, minS, maxS); got != 2*minS {
		t.Fatalf("after reset: next = %s, want %s", got, 2*minS)
	}
	// An overflowed delay clamps instead of going negative.
	if got := nextBackoff(time.Duration(1)<<62, minS, maxS); got != maxS {
		t.Fatalf("overflow: next = %s, want %s", got, maxS)
	}
}

// ---------------------------------------------------------------------------
// the frame codec
// ---------------------------------------------------------------------------

func TestDecodeFrame(t *testing.T) {
	frames := []any{
		&HelloFrame{Type: "hello", TunnelToken: "fake"},
		&WelcomeFrame{Type: "welcome"},
		&PingFrame{Type: "ping"},
		&PongFrame{Type: "pong"},
		&HTTPFrame{Type: "http", ID: 7, Method: "GET", Path: "/api/monitor/state",
			Headers: map[string]string{"Authorization": "Bearer fake"}, BodyB64: ""},
		&RespFrame{Type: "http_resp", ID: 7, Status: 200,
			Headers: map[string]string{"Content-Type": "application/json"}},
		&BodyFrame{Type: "body", ID: 7, ChunkB64: base64.StdEncoding.EncodeToString([]byte("chunk"))},
		&EndFrame{Type: "end", ID: 7},
	}
	for _, want := range frames {
		data, err := encodeFrame(want)
		if err != nil {
			t.Fatalf("encodeFrame(%T): %v", want, err)
		}
		got, err := decodeFrame(data)
		if err != nil {
			t.Fatalf("decodeFrame(%T): %v", want, err)
		}
		if jsonRoundTripMismatch(got, want) {
			t.Errorf("roundtrip %T mismatch: got %+v want %+v", want, got, want)
		}
	}
	// Unknown type and malformed JSON are errors (the caller drops).
	if _, err := decodeFrame([]byte(`{"type":"bogus"}`)); err == nil {
		t.Error("decodeFrame(unknown type) = nil error, want error")
	}
	if _, err := decodeFrame([]byte(`not json`)); err == nil {
		t.Error("decodeFrame(malformed) = nil error, want error")
	}
	if _, err := decodeFrame([]byte(`{"type":123}`)); err == nil {
		t.Error("decodeFrame(non-string type) = nil error, want error")
	}
}

// jsonRoundTripMismatch compares two frames by their JSON form (the
// wire truth).
func jsonRoundTripMismatch(got, want any) bool {
	g, err1 := json.Marshal(got)
	w, err2 := json.Marshal(want)
	return err1 != nil || err2 != nil || string(g) != string(w)
}

// ---------------------------------------------------------------------------
// Status of a disabled client
// ---------------------------------------------------------------------------

func TestClientStatusDisabled(t *testing.T) {
	cfg := config.Defaults() // relay disabled, no URL
	c := New(&fakeSource{cfg: &cfg}, discardLogger())
	st := c.Status()
	if st.Enabled || st.Connected || st.Since != nil || st.URLMasked != "" || st.LastError != "" {
		t.Fatalf("disabled status = %+v, want the zero shape", st)
	}
	// A stopped client keeps its last state fields but reports the
	// live config for Enabled/url_masked.
	cfg2 := config.Defaults()
	cfg2.Relay.Enabled = true
	cfg2.Relay.URL = "wss://relay.example.invalid/tunnel"
	c2 := New(&fakeSource{cfg: &cfg2}, discardLogger())
	st2 := c2.Status()
	if !st2.Enabled || st2.Connected || st2.Since != nil {
		t.Fatalf("enabled-not-started status = %+v", st2)
	}
	if st2.URLMasked != "wss://relay…invalid/tunnel" {
		t.Fatalf("url_masked = %q, want the B.14 shape", st2.URLMasked)
	}
}

// ---------------------------------------------------------------------------
// supervise survives a disabled snapshot: hot-enable resumes (§5.5)
// ---------------------------------------------------------------------------

// TestClientSuperviseResumesOnHotEnable covers registry N54: supervise()
// used to return permanently while relay.enabled=false, so a SIGHUP
// reload that hot-enabled the relay left it dead (enabled=true,
// connected=false, no error) until a process restart. Supervision now
// waits on the reconnect backoff and re-reads the snapshot, so flipping
// the config to enabled must resume the tunnel without a restart. The
// dial target is the in-process loopback tunnel double — no real
// network.
func TestClientSuperviseResumesOnHotEnable(t *testing.T) {
	ht := newHostileTunnel(t)
	ht.onConnect = func(conn *websocket.Conn, _ HelloFrame, _ int) {
		if err := conn.WriteJSON(WelcomeFrame{Type: "welcome"}); err != nil {
			return
		}
		// Hold the tunnel open: the client must not reconnect and
		// rerun the script while the test asserts.
		_ = conn.SetReadDeadline(time.Now().Add(10 * time.Second))
		for {
			if _, _, err := conn.ReadMessage(); err != nil {
				return
			}
		}
	}
	off := config.Defaults() // relay disabled, no URL
	off.Relay.BackoffMinS = 0.05
	off.Relay.BackoffMaxS = 0.2
	src := &fakeSource{cfg: &off}
	c := New(src, discardLogger())
	c.SetHandler(http.NewServeMux())
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(func() {
		cancel()
		c.Stop()
	})
	c.Start(ctx)

	// While the snapshot says disabled the supervisor waits — it
	// never dials, and the wait is the backoff (no busy-polling).
	time.Sleep(200 * time.Millisecond)
	if n := ht.attempts(); n != 0 {
		t.Fatalf("dial attempts while disabled = %d, want 0", n)
	}
	if c.Status().Connected {
		t.Fatal("status reports connected while the relay is disabled")
	}

	// The hot-enable: a config reload publishes the new snapshot
	// (SIGHUP → mgr.Reload in the composition root); the running
	// supervisor must pick it up and proceed to dial.
	on := config.Defaults()
	on.Relay = config.Relay{
		Enabled:         true,
		URL:             ht.url(),
		TunnelTokenFile: writeTokenFile(t, "fake-tunnel-token"),
		HeartbeatS:      15,
		BackoffMinS:     0.05,
		BackoffMaxS:     0.2,
		ClientHeader:    "X-Hub-Relay",
	}
	src.set(&on)
	waitConnected(t, c, 5*time.Second)
}

// TestClientHotDisableTearsDownTunnel covers registry N81: a hot
// disable (relay.enabled=false published by a config reload) must tear
// down the active tunnel within one heartbeat instead of leaving the
// socket open with enabled=false and connected=true. The serve loop
// re-reads the snapshot on each heartbeat tick and returns on disabled;
// supervise then parks in its disabled wait — no reconnect while
// disabled. The loopback tunnel double answers pings so the heartbeat
// timeout cannot mask the disable path.
func TestClientHotDisableTearsDownTunnel(t *testing.T) {
	ht := newHostileTunnel(t)
	ht.onConnect = func(conn *websocket.Conn, _ HelloFrame, _ int) {
		if err := conn.WriteJSON(WelcomeFrame{Type: "welcome"}); err != nil {
			return
		}
		_ = conn.SetReadDeadline(time.Now().Add(10 * time.Second))
		for {
			_, data, err := conn.ReadMessage()
			if err != nil {
				return
			}
			var env struct {
				Type string `json:"type"`
			}
			if json.Unmarshal(data, &env) == nil && env.Type == "ping" {
				if err := conn.WriteJSON(PongFrame{Type: "pong"}); err != nil {
					return
				}
			}
		}
	}
	on := config.Defaults()
	on.Relay = config.Relay{
		Enabled:         true,
		URL:             ht.url(),
		TunnelTokenFile: writeTokenFile(t, "fake-tunnel-token"),
		HeartbeatS:      0.1,
		BackoffMinS:     0.05,
		BackoffMaxS:     0.2,
		ClientHeader:    "X-Hub-Relay",
	}
	src := &fakeSource{cfg: &on}
	c := New(src, discardLogger())
	c.SetHandler(http.NewServeMux())
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(func() {
		cancel()
		c.Stop()
	})
	c.Start(ctx)
	waitConnected(t, c, 5*time.Second)

	// Hot-disable: the snapshot flips to disabled while the tunnel is
	// connected. One heartbeat (100 ms) is enough to tear it down.
	off := config.Defaults()
	off.Relay.BackoffMinS = 0.05
	off.Relay.BackoffMaxS = 0.2
	src.set(&off)
	waitDisconnected(t, c, 2*time.Second)
	if st := c.Status(); st.Enabled || st.Connected {
		t.Fatalf("status after hot-disable = %+v, want enabled=false connected=false", st)
	}

	// No reconnect storm and no busy-poll: the supervisor parks in the
	// disabled wait and never dials while the snapshot stays disabled.
	attempts := ht.attempts()
	time.Sleep(300 * time.Millisecond)
	if got := ht.attempts(); got != attempts {
		t.Fatalf("dial attempts while disabled = %d, want %d", got, attempts)
	}
	if c.Status().Connected {
		t.Fatal("status reports connected while the relay is disabled")
	}
}

// ---------------------------------------------------------------------------
// heartbeat: 2 missed pongs → drop the connection and reconnect
// ---------------------------------------------------------------------------

func TestClientHeartbeatDrop(t *testing.T) {
	ht := newHostileTunnel(t)
	var pings atomic.Int32
	ht.onConnect = func(conn *websocket.Conn, _ HelloFrame, _ int) {
		defer conn.Close()
		if err := conn.WriteJSON(WelcomeFrame{Type: "welcome"}); err != nil {
			return
		}
		_ = conn.SetReadDeadline(time.Now().Add(10 * time.Second))
		for {
			_, data, err := conn.ReadMessage()
			if err != nil {
				return
			}
			var env struct {
				Type string `json:"type"`
			}
			if json.Unmarshal(data, &env) == nil && env.Type == "ping" {
				pings.Add(1)
				// Deliberately no pong: the client must drop after
				// two missed pongs (§11.2).
			}
		}
	}
	// Heartbeat 100 ms, backoff 500 ms: the drop window stays wide.
	c, _ := newTestClient(t, ht.url(), "fake-tunnel-token", http.NewServeMux(), 0.1, 0.5, 1.0)
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(func() {
		cancel()
		c.Stop()
	})
	c.Start(ctx)
	// The hostile leg never pongs: the client must record the
	// heartbeat failure.
	waitLastError(t, c, "heartbeat", 5*time.Second)
	if pings.Load() < 2 {
		t.Errorf("pings received by the relay = %d, want >= 2", pings.Load())
	}
}

// ---------------------------------------------------------------------------
// the reader goroutine exits when the connection attempt ends (N59)
// ---------------------------------------------------------------------------

// TestClientReaderExitsAfterHeartbeatDrop is the B20 A/B guard (registry
// N59): the reader goroutine parks on `events <- frame` whenever the
// 64-slot event buffer is full, and a conn.Close() does NOT unblock a
// channel send — before the per-connection context fix one goroutine
// leaked per reconnect cycle under a heartbeat timeout with a full
// buffer. The scripted leg welcomes, floods the buffer and then goes
// silent: the client drops after two missed pings while the flood is
// still draining (the pong writes keep the main loop slower than the
// frame arrival), and the reader must be gone by the time the attempt
// ends. The tunnel double is in-process loopback — no real network.
func TestClientReaderExitsAfterHeartbeatDrop(t *testing.T) {
	const floodFrames = 6000
	ht := newHostileTunnel(t)
	ht.onConnect = func(conn *websocket.Conn, _ HelloFrame, _ int) {
		// The scripted leg's sole reader (gorilla allows one
		// concurrent reader per conn): it drains the client's
		// pings and pongs so the client's writes never block.
		_ = conn.SetReadDeadline(time.Now().Add(30 * time.Second))
		gone := make(chan struct{})
		go func() {
			defer close(gone)
			for {
				if _, _, err := conn.ReadMessage(); err != nil {
					return
				}
			}
		}()
		if err := conn.WriteJSON(WelcomeFrame{Type: "welcome"}); err != nil {
			return
		}
		// Flood: far more frames than the event buffer and the
		// drop window can absorb.
		for i := 0; i < floodFrames; i++ {
			if err := conn.WriteJSON(PingFrame{Type: "ping"}); err != nil {
				return
			}
		}
		// Hold until the connection dies: the client's drop closes
		// it (the drainer's read fails, gone fires), and the test
		// teardown closes the server.
		<-gone
	}
	// Heartbeat 10 ms: the drop fires ~30 ms in, while the flood is
	// still draining. Backoff 60 s: no reconnect inside the window.
	c, _ := newTestClient(t, ht.url(), "fake-tunnel-token", http.NewServeMux(), 0.01, 60, 60)
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(func() {
		cancel()
		c.Stop()
	})
	// Baseline before Start: the test goroutine, the tunnel server
	// (listener included — it is already up) and the runtime's own.
	// After the drop exactly the supervisor may remain (it sleeps on
	// the 60 s backoff); pre-fix the leaked reader keeps the count
	// one higher, forever.
	base := runtime.NumGoroutine()
	c.Start(ctx)

	waitLastError(t, c, "heartbeat", 5*time.Second)
	// Settle: every goroutine the attempt spawned either exited
	// already or is doomed — a reader parked on a full-buffer send
	// cannot free itself (only the per-connection cancel can).
	time.Sleep(500 * time.Millisecond)

	deadline := time.Now().Add(2 * time.Second)
	for n := runtime.NumGoroutine(); n > base+1 && time.Now().Before(deadline); {
		time.Sleep(10 * time.Millisecond)
		n = runtime.NumGoroutine()
	}
	if n := runtime.NumGoroutine(); n > base+1 {
		t.Fatalf("goroutine count = %d, want <= %d (baseline + the supervisor): "+
			"the reader goroutine leaked — it survived the connection close "+
			"while blocked on the full event buffer", n, base+1)
	}
}

// ---------------------------------------------------------------------------
// the tunnel token is read at EVERY connect attempt
// ---------------------------------------------------------------------------

func TestClientTokenReadEveryAttempt(t *testing.T) {
	ht := newHostileTunnel(t)
	ht.onConnect = func(conn *websocket.Conn, _ HelloFrame, attempt int) {
		defer conn.Close()
		if attempt == 1 {
			// First attempt: reject with close 4401 (§11.3).
			closeWithCode(conn, 4401, "unauthorized")
			return
		}
		if err := conn.WriteJSON(WelcomeFrame{Type: "welcome"}); err != nil {
			return
		}
		// Hold the connection open until the test ends.
		_ = conn.SetReadDeadline(time.Now().Add(10 * time.Second))
		for {
			if _, _, err := conn.ReadMessage(); err != nil {
				return
			}
		}
	}
	tokenFile := writeTokenFile(t, "fake-tunnel-token-v1")
	cfg := config.Defaults()
	cfg.Relay = config.Relay{
		Enabled:         true,
		URL:             ht.url(),
		TunnelTokenFile: tokenFile,
		HeartbeatS:      15,
		BackoffMinS:     0.05,
		BackoffMaxS:     0.2,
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

	// The first attempt failed with 4401 — recorded, no token inside.
	waitLastError(t, c, "4401", 5*time.Second)

	// Rotate the token on disk: the next attempt must carry the new
	// value (the file is read at every connect attempt, §11.2).
	if err := os.WriteFile(tokenFile, []byte("fake-tunnel-token-v2"), 0o600); err != nil {
		t.Fatalf("rotate token file: %v", err)
	}
	deadline := time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) && ht.lastHello() != "fake-tunnel-token-v2" {
		time.Sleep(10 * time.Millisecond)
	}
	if ht.lastHello() != "fake-tunnel-token-v2" {
		t.Fatal("the rotated token never reached a hello frame")
	}
	// With the right token the tunnel comes up.
	waitConnected(t, c, 5*time.Second)
}

// ---------------------------------------------------------------------------
// dispatch semantics: streaming, context client IP, frame drops
// ---------------------------------------------------------------------------

// dispatchFixture is the captured view of the dispatched requests.
type dispatchFixture struct {
	mu       sync.Mutex
	calls    int
	methods  []string
	uris     []string
	clientIP []string
	headers  []http.Header
}

func (f *dispatchFixture) record(r *http.Request) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.calls++
	f.methods = append(f.methods, r.Method)
	f.uris = append(f.uris, r.URL.RequestURI())
	f.clientIP = append(f.clientIP, ClientIP(r.Context()))
	f.headers = append(f.headers, r.Header.Clone())
}

// newDispatchHandler answers every tunneled request with two flushed
// chunks and records what arrived.
func newDispatchHandler(f *dispatchFixture) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		f.record(r)
		w.Header().Set("Content-Type", "text/plain")
		w.WriteHeader(http.StatusOK)
		_, _ = io.WriteString(w, "chunk-1")
		if fl, ok := w.(http.Flusher); ok {
			fl.Flush()
		}
		_, _ = io.WriteString(w, "chunk-2")
	})
}

// readFramesUntilEnd reads frames from the scripted tunnel until the
// end frame of id; it returns the frame types, the decoded body chunks
// and the http_resp status. Errors are returned, not fatal (the
// helper runs on the scripted tunnel's goroutine).
func readFramesUntilEnd(conn *websocket.Conn, id uint64) (types, chunks []string, status int, err error) {
	_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	for {
		_, data, rerr := conn.ReadMessage()
		if rerr != nil {
			return types, chunks, status, rerr
		}
		var env struct {
			Type     string `json:"type"`
			ID       uint64 `json:"id"`
			Status   int    `json:"status"`
			ChunkB64 string `json:"chunk_b64"`
		}
		if jerr := json.Unmarshal(data, &env); jerr != nil {
			return types, chunks, status, jerr
		}
		if env.ID != id {
			continue
		}
		types = append(types, env.Type)
		if env.Type == "body" {
			chunk, derr := base64.StdEncoding.DecodeString(env.ChunkB64)
			if derr != nil {
				return types, chunks, status, derr
			}
			chunks = append(chunks, string(chunk))
		}
		if env.Type == "http_resp" {
			status = env.Status
		}
		if env.Type == "end" {
			return types, chunks, status, nil
		}
	}
}

func TestClientDispatchStreamsAndDrops(t *testing.T) {
	ht := newHostileTunnel(t)
	fixture := &dispatchFixture{}
	var (
		resp1Types, resp1Chunks []string
		resp1Status             int
		resp2Types              []string
	)
	done := make(chan struct{})
	ht.onConnect = func(conn *websocket.Conn, _ HelloFrame, _ int) {
		script := func() {
			if err := conn.WriteJSON(WelcomeFrame{Type: "welcome"}); err != nil {
				t.Errorf("script: welcome: %v", err)
				return
			}
			// One allowed request, with a query string.
			req := HTTPFrame{
				Type: "http", ID: 1, Method: "GET",
				Path:    "/api/monitor/state?window_s=60",
				Headers: map[string]string{"Authorization": "Bearer fake-monitor-token"},
			}
			if err := conn.WriteJSON(req); err != nil {
				t.Errorf("script: send id-1 request: %v", err)
				return
			}
			var err error
			resp1Types, resp1Chunks, resp1Status, err = readFramesUntilEnd(conn, 1)
			if err != nil {
				t.Errorf("script: read id-1 response: %v", err)
				return
			}

			// Frames for unknown ids and a duplicate id: dropped, no
			// reply, no redispatch.
			junk := [][]byte{
				mustJSON(t, BodyFrame{Type: "body", ID: 99, ChunkB64: "eA=="}),
				mustJSON(t, EndFrame{Type: "end", ID: 99}),
				mustJSON(t, RespFrame{Type: "http_resp", ID: 99, Status: 200}),
				mustJSON(t, HTTPFrame{Type: "http", ID: 1, Method: "GET", Path: "/api/monitor/state"}),
			}
			for _, b := range junk {
				if err := conn.WriteMessage(websocket.TextMessage, b); err != nil {
					t.Errorf("script: send junk: %v", err)
					return
				}
			}
			// A fresh id dispatches normally — the next frame the
			// client writes belongs to id 2 (nothing is emitted for
			// the junk).
			if err := conn.WriteJSON(HTTPFrame{Type: "http", ID: 2, Method: "HEAD", Path: "/api/monitor/ping"}); err != nil {
				t.Errorf("script: send id-2 request: %v", err)
				return
			}
			resp2Types, _, _, err = readFramesUntilEnd(conn, 2)
			if err != nil {
				t.Errorf("script: read id-2 response: %v", err)
				return
			}
		}
		script()
		close(done)
		// Hold the tunnel open: the client must not reconnect and
		// rerun the script while the test asserts.
		for {
			if _, _, err := conn.ReadMessage(); err != nil {
				return
			}
		}
	}
	startTestClient(t, ht.url(), "fake-tunnel-token", newDispatchHandler(fixture), 15, 1, 60)

	select {
	case <-done:
	case <-time.After(10 * time.Second):
		t.Fatal("the scripted tunnel did not finish within 10s")
	}
	// Response sequence: http_resp → body* → end (§11.3).
	wantTypes := []string{"http_resp", "body", "body", "end"}
	if strings.Join(resp1Types, ",") != strings.Join(wantTypes, ",") {
		t.Errorf("response frames for id 1 = %v, want %v", resp1Types, wantTypes)
	}
	if resp1Status != http.StatusOK {
		t.Errorf("http_resp status = %d, want 200", resp1Status)
	}
	if strings.Join(resp1Chunks, "|") != "chunk-1|chunk-2" {
		t.Errorf("body chunks = %q, want %q", strings.Join(resp1Chunks, "|"), "chunk-1|chunk-2")
	}
	// The second request answered too (the junk emitted nothing).
	if strings.Join(resp2Types, ",") != strings.Join(wantTypes, ",") {
		t.Errorf("response frames for id 2 = %v, want %v", resp2Types, wantTypes)
	}
	// The duplicate id was not redispatched; the fresh one was.
	fixture.mu.Lock()
	calls := fixture.calls
	uris := append([]string(nil), fixture.uris...)
	methods := append([]string(nil), fixture.methods...)
	ips := append([]string(nil), fixture.clientIP...)
	fixture.mu.Unlock()
	if calls != 2 {
		t.Errorf("handler calls = %d, want 2 (the duplicate id must drop)", calls)
	}
	if len(uris) == 2 && (uris[0] != "/api/monitor/state?window_s=60" || uris[1] != "/api/monitor/ping") {
		t.Errorf("dispatched URIs = %q, want the query preserved and the second request", uris)
	}
	if len(methods) == 2 && (methods[0] != "GET" || methods[1] != "HEAD") {
		t.Errorf("dispatched methods = %q, want GET then HEAD", methods)
	}
	for i, ip := range ips {
		if ip != "" {
			t.Errorf("request %d: ClientIP = %q, want empty (no X-Hub-Client-Ip in the frame)", i, ip)
		}
	}
}

// TestClientDispatchClientIPContext covers §11.2/A.10 at unit level:
// the frame's X-Hub-Client-Ip leaves the header set and travels via
// the request context; the configured client header is stripped
// defensively; Authorization is forwarded.
func TestClientDispatchClientIPContext(t *testing.T) {
	ht := newHostileTunnel(t)
	fixture := &dispatchFixture{}
	done := make(chan struct{})
	ht.onConnect = func(conn *websocket.Conn, _ HelloFrame, _ int) {
		if err := conn.WriteJSON(WelcomeFrame{Type: "welcome"}); err != nil {
			t.Errorf("script: welcome: %v", err)
			close(done)
			return
		}
		req := HTTPFrame{
			Type: "http", ID: 1, Method: "GET", Path: "/api/monitor/state",
			Headers: map[string]string{
				"X-Hub-Client-Ip": "203.0.113.99",
				"X-Hub-Relay":     "fake-client-leg-token",
				"Authorization":   "Bearer fake-monitor-token",
				"Content-Type":    "application/json",
			},
		}
		if err := conn.WriteJSON(req); err != nil {
			t.Errorf("script: send request: %v", err)
			close(done)
			return
		}
		_, _, _, _ = readFramesUntilEnd(conn, 1)
		close(done)
		// Hold the tunnel open: the client must not reconnect and
		// rerun the script while the test asserts.
		for {
			if _, _, err := conn.ReadMessage(); err != nil {
				return
			}
		}
	}
	startTestClient(t, ht.url(), "fake-tunnel-token", newDispatchHandler(fixture), 15, 1, 60)

	select {
	case <-done:
	case <-time.After(10 * time.Second):
		t.Fatal("the scripted tunnel did not finish within 10s")
	}
	fixture.mu.Lock()
	defer fixture.mu.Unlock()
	if fixture.calls != 1 {
		t.Fatalf("handler calls = %d, want 1", fixture.calls)
	}
	if got := fixture.clientIP[0]; got != "203.0.113.99" {
		t.Errorf("ClientIP(context) = %q, want the frame value", got)
	}
	h := fixture.headers[0]
	if got := h.Get("X-Hub-Client-Ip"); got != "" {
		t.Errorf("dispatched request carries X-Hub-Client-Ip header %q, want none", got)
	}
	if got := h.Get("X-Hub-Relay"); got != "" {
		t.Errorf("dispatched request carries the client header %q, want it stripped", got)
	}
	if got := h.Get("Authorization"); got != "Bearer fake-monitor-token" {
		t.Errorf("Authorization = %q, want it forwarded", got)
	}
}

// TestClientDispatchPanicAnswers500AndSurvives guards the panic path
// of the dispatch (interpretation 132): a handler that panics is
// recovered, answered with a bare 500 (no body — the handler wrote
// nothing before panicking), terminated by EXACTLY ONE end frame, and
// the tunnel survives for the next request on the same connection.
func TestClientDispatchPanicAnswers500AndSurvives(t *testing.T) {
	ht := newHostileTunnel(t)
	fixture := &dispatchFixture{}
	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fixture.record(r)
		if r.URL.Path == "/api/monitor/panic" {
			panic("test panic: the dispatch must recover")
		}
		w.Header().Set("Content-Type", "text/plain")
		w.WriteHeader(http.StatusOK)
		_, _ = io.WriteString(w, "ok")
	})

	var (
		resp1Types  []string
		resp1Status int
		resp2Types  []string
		resp2Status int
		resp2Chunks []string
		strayID1    []string // frames for the finished id 1 after its end
		scriptErr   error
	)
	done := make(chan struct{})
	ht.onConnect = func(conn *websocket.Conn, _ HelloFrame, _ int) {
		if err := conn.WriteJSON(WelcomeFrame{Type: "welcome"}); err != nil {
			t.Errorf("script: welcome: %v", err)
			close(done)
			return
		}
		// Phase A: a handler that panics before writing anything.
		if err := conn.WriteJSON(HTTPFrame{
			Type: "http", ID: 1, Method: "GET", Path: "/api/monitor/panic",
		}); err != nil {
			t.Errorf("script: send id-1: %v", err)
			close(done)
			return
		}
		types, _, status, err := readFramesUntilEnd(conn, 1)
		resp1Types, resp1Status = types, status
		if err != nil {
			t.Errorf("script: read id-1 response: %v", err)
			close(done)
			return
		}
		// Phase B right after phase A's end: the tunnel must
		// survive. Every frame up to id-2's end is collected, so
		// the exactly-one-end guard for id 1 covers the whole
		// stream — a second end (or any other frame for the
		// finished id) is a violation. The guard is folded into
		// this stream on purpose: gorilla read errors are
		// permanent for a Conn, so a separate timed-out probe
		// read would poison this connection.
		if err := conn.WriteJSON(HTTPFrame{
			Type: "http", ID: 2, Method: "GET", Path: "/api/monitor/state",
		}); err != nil {
			t.Errorf("script: send id-2: %v", err)
			close(done)
			return
		}
		_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	stream:
		for {
			_, data, rerr := conn.ReadMessage()
			if rerr != nil {
				scriptErr = rerr
				break
			}
			var env struct {
				Type     string `json:"type"`
				ID       uint64 `json:"id"`
				Status   int    `json:"status"`
				ChunkB64 string `json:"chunk_b64"`
			}
			if jerr := json.Unmarshal(data, &env); jerr != nil {
				scriptErr = jerr
				break
			}
			switch {
			case env.ID == 1:
				// The finished id must never emit again.
				strayID1 = append(strayID1, env.Type)
			case env.ID != 2:
				// Ping/pong (id 0) or other noise: ignored.
			case env.Type == "http_resp":
				resp2Status = env.Status
				resp2Types = append(resp2Types, env.Type)
			case env.Type == "body":
				chunk, derr := base64.StdEncoding.DecodeString(env.ChunkB64)
				if derr != nil {
					scriptErr = derr
					break stream
				}
				resp2Chunks = append(resp2Chunks, string(chunk))
				resp2Types = append(resp2Types, env.Type)
			case env.Type == "end":
				resp2Types = append(resp2Types, env.Type)
				break stream
			default:
				resp2Types = append(resp2Types, env.Type)
			}
		}
		close(done)
		// Hold the tunnel open: the client must not reconnect and
		// rerun the script while the test asserts.
		for {
			if _, _, rerr := conn.ReadMessage(); rerr != nil {
				return
			}
		}
	}
	startTestClient(t, ht.url(), "fake-tunnel-token", handler, 15, 1, 60)

	select {
	case <-done:
	case <-time.After(10 * time.Second):
		t.Fatal("the scripted tunnel did not finish within 10s")
	}
	if scriptErr != nil {
		t.Fatalf("scripted tunnel: %v", scriptErr)
	}

	// (a) The panic is answered with a bare 500 — no body frame,
	// because the handler wrote nothing before panicking.
	if strings.Join(resp1Types, ",") != "http_resp,end" {
		t.Errorf("panic response frames = %v, want [http_resp end]", resp1Types)
	}
	if resp1Status != http.StatusInternalServerError {
		t.Errorf("panic response status = %d, want 500", resp1Status)
	}
	// (b) Exactly one end frame terminated the response: nothing at
	// all followed for the finished id 1.
	if len(strayID1) != 0 {
		t.Errorf("frames for the finished id 1 arrived after its end: %v", strayID1)
	}
	// (c) The tunnel survived: the next request on the SAME
	// connection answers normally.
	if strings.Join(resp2Types, ",") != "http_resp,body,end" {
		t.Errorf("post-panic response frames = %v, want [http_resp body end]", resp2Types)
	}
	if resp2Status != http.StatusOK {
		t.Errorf("post-panic response status = %d, want 200", resp2Status)
	}
	if strings.Join(resp2Chunks, "|") != "ok" {
		t.Errorf("post-panic body chunks = %q, want %q", strings.Join(resp2Chunks, "|"), "ok")
	}
	// Both handlers ran: the panicking one was invoked (and
	// recovered), the normal one afterwards.
	fixture.mu.Lock()
	calls := fixture.calls
	uris := append([]string(nil), fixture.uris...)
	fixture.mu.Unlock()
	if calls != 2 {
		t.Errorf("handler calls = %d, want 2", calls)
	}
	if len(uris) == 2 && (uris[0] != "/api/monitor/panic" || uris[1] != "/api/monitor/state") {
		t.Errorf("dispatched URIs = %q, want the panic request then the normal one", uris)
	}
}

// mustJSON marshals a frame or fails the test.
func mustJSON(t *testing.T, v any) []byte {
	t.Helper()
	data, err := json.Marshal(v)
	if err != nil {
		t.Fatalf("marshal frame: %v", err)
	}
	return data
}
