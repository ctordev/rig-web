// client.go — the hub-side tunnel client to the shared external relay
// (§11.2). The signatures are frozen (Appendix A A.10): the
// composition root (cmd/llm-hub) never changes. One outbound WSS
// tunnel; tunneled requests dispatch into the hub's own HTTP router
// in-process — a tunneled request is served by exactly the same code
// as a direct request. Tokens never appear in URLs, logs or status.

package relay

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/url"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/gorilla/websocket"

	"llm-hub/internal/config"
)

// clientIPContextKey carries the relay-reported client IP of a
// tunneled request through the request context (§11.2, A.10) — never
// as an HTTP header. The api middleware reads it through ClientIP.
type clientIPContextKey struct{}

// handshakeTimeout bounds the WSS handshake and the welcome wait.
const handshakeTimeout = 10 * time.Second

// errTunnelStopped marks a clean shutdown (Stop or context cancel).
var errTunnelStopped = errors.New("relay: stopped")

// errTunnelDisabled is the sentinel returned by the serve loop when a
// hot reload disables the relay: runConnOnce unwinds (the deferred
// cancel+Close tears the socket down) and supervise parks in its
// disabled wait instead of reconnecting.
var errTunnelDisabled = errors.New("relay: disabled")

// Client is the hub-side tunnel client (§11.2).
type Client struct {
	cfg config.Source
	log *slog.Logger

	stop     chan struct{}
	stopOnce sync.Once

	// constructionErr is set by New when the enabled relay block is
	// invalid (the second line of defense behind config.Validate);
	// written before Start, read-only afterwards.
	constructionErr error

	mu        sync.Mutex
	handler   http.Handler
	connected bool
	since     *time.Time
	lastError string
}

// New constructs the tunnel client. The signatures are frozen (A.10).
// When the relay is enabled, the URL rules of §5.4 are validated here
// as well (defense in depth — config.NewManager already rejects the
// same values at load): an invalid block is recorded and surfaced via
// Status().LastError; Start then refuses to run the supervisor.
func New(cfg config.Source, log *slog.Logger) *Client {
	c := &Client{cfg: cfg, log: log, stop: make(chan struct{})}
	if snap := cfg.Snapshot(); snap != nil && snap.Relay.Enabled {
		if _, err := validateRelayConfig(&snap.Relay); err != nil {
			c.constructionErr = err
			log.Error("relay configuration rejected", "err", err.Error())
		}
	}
	return c
}

// SetHandler sets the hub's own HTTP router — the in-process dispatch
// target of tunneled requests (§11.2).
func (c *Client) SetHandler(h http.Handler) {
	c.mu.Lock()
	c.handler = h
	c.mu.Unlock()
}

// ClientIP returns the relay-reported client IP of a tunneled request
// from the request context, or "" for direct requests (§10.1, §11.2).
func ClientIP(ctx context.Context) string {
	v, _ := ctx.Value(clientIPContextKey{}).(string)
	return v
}

// Start connects (and reconnects with backoff) in a background
// goroutine — the composition root never blocks on it.
func (c *Client) Start(ctx context.Context) {
	if c.constructionErr != nil {
		// The constructor rejected the enabled relay block: refuse to
		// run; Status().LastError carries the reason.
		return
	}
	go c.supervise(ctx)
}

// Stop closes the tunnel and ends the supervisor. Idempotent.
func (c *Client) Stop() {
	c.stopOnce.Do(func() { close(c.stop) })
}

// Status reports the tunnel state (§11.6, B.14). Enabled and
// url_masked follow the live configuration snapshot; connected, since
// and last_error are runtime state. The URL is masked exactly per
// B.14; no secret ever appears here.
func (c *Client) Status() Status {
	st := Status{}
	if snap := c.cfg.Snapshot(); snap != nil {
		st.Enabled = snap.Relay.Enabled
		st.URLMasked = maskURL(snap.Relay.URL)
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	st.Connected = c.connected
	st.Since = c.since
	if c.constructionErr != nil {
		st.LastError = c.constructionErr.Error()
	} else {
		st.LastError = c.lastError
	}
	return st
}

// supervise is the reconnect loop: exponential backoff from
// backoff_min_s doubling up to backoff_max_s; the backoff resets after
// a successful welcome (§11.2).
func (c *Client) supervise(ctx context.Context) {
	minS, maxS := c.backoffBounds()
	delay := minS
	for {
		if ctx.Err() != nil || c.isStopped() {
			return
		}
		snap := c.cfg.Snapshot()
		if snap == nil {
			c.setLastError("relay: no configuration snapshot")
			c.setDisconnected()
		} else if !snap.Relay.Enabled {
			// The feature is fully off (relay.enabled=false): the
			// hub never dials — but supervision stays alive. A
			// SIGHUP reload publishes a new snapshot (§5.5) and a
			// hot-enable must resume the tunnel without a process
			// restart, so the loop waits with the reconnect
			// backoff (a long-disabled relay never busy-polls)
			// and re-reads the snapshot.
			c.setDisconnected()
			select {
			case <-ctx.Done():
				return
			case <-c.stop:
				return
			case <-time.After(delay):
			}
			continue
		} else {
			welcomed, err := c.runConnOnce(ctx)
			if ctx.Err() != nil || c.isStopped() {
				return
			}
			if err != nil {
				c.setLastError(err.Error())
				c.setDisconnected()
				c.log.Warn("relay: tunnel failed; reconnecting",
					"err", err.Error(), "url", maskURL(snap.Relay.URL),
					"retry_after_s", delay.Seconds())
			}
			// Wait before the next attempt (exponential backoff).
			select {
			case <-ctx.Done():
				return
			case <-c.stop:
				return
			case <-time.After(delay):
			}
			if welcomed {
				// The backoff resets after a successful welcome.
				delay = minS
			} else {
				delay = nextBackoff(delay, minS, maxS)
			}
		}
	}
}

// runConnOnce performs one connect attempt: validate, read the tunnel
// token (EVERY attempt — §11.2), dial, hello, welcome, then serve the
// tunnel until it drops. It reports whether a welcome was received
// (the backoff reset signal) and the failure reason, if any.
func (c *Client) runConnOnce(ctx context.Context) (welcomed bool, err error) {
	snap := c.cfg.Snapshot()
	if snap == nil {
		return false, errors.New("relay: no configuration snapshot")
	}
	relayCfg := snap.Relay
	if !relayCfg.Enabled {
		return false, errors.New("relay: disabled")
	}
	u, err := validateRelayConfig(&relayCfg)
	if err != nil {
		return false, err
	}
	token, err := c.readTunnelToken(relayCfg.TunnelTokenFile)
	if err != nil {
		return false, err
	}

	dialer := websocket.Dialer{HandshakeTimeout: handshakeTimeout}
	if u.Scheme == "wss" {
		tlsCfg, err := relayTLSConfig(relayCfg.CAFile)
		if err != nil {
			return false, err
		}
		dialer.TLSClientConfig = tlsCfg
	}
	conn, _, err := dialer.DialContext(ctx, u.String(), nil)
	if err != nil {
		return false, fmt.Errorf("relay: dial %s: %w", maskURL(u.String()), err)
	}
	tc := &tunnelConn{conn: conn}
	defer func() { conn.Close() }()

	// The per-connection context: every part of this attempt that can
	// outlive the function body derives from it, and the deferred
	// cancel frees them the moment the attempt ends. The dispatch of
	// serveFrame follows the tunnel lifetime through it (in-flight
	// tunneled requests, SSE streams included, unwind when the
	// connection drops), and the reader below needs it too — a
	// conn.Close() does NOT unblock a channel send, so without it a
	// reader parked on a full event buffer would leak one goroutine
	// per reconnect cycle (heartbeat timeout + flooded buffer).
	connCtx, cancelConn := context.WithCancel(ctx)
	defer cancelConn()

	// The FIRST frame after the handshake is hello with the tunnel
	// token only (§11.2) — no other credentials.
	if err := tc.writeFrame(&HelloFrame{Type: "hello", TunnelToken: token}); err != nil {
		return false, fmt.Errorf("relay: send hello: %w", err)
	}

	// The reader goroutine decodes every message into typed frames;
	// malformed or unknown frames are dropped here (a misbehaving
	// relay cannot force a reconnect loop).
	events := make(chan any, 64)
	var (
		readErrMu sync.Mutex
		readErr   error
	)
	go func() {
		defer close(events)
		for {
			_, data, rerr := conn.ReadMessage()
			if rerr != nil {
				readErrMu.Lock()
				readErr = rerr
				readErrMu.Unlock()
				return
			}
			frame, derr := decodeFrame(data)
			if derr != nil {
				c.log.Debug("relay: dropping malformed frame", "err", derr.Error())
				continue
			}
			select {
			case events <- frame:
			case <-connCtx.Done():
				// The attempt ended (or its context was canceled):
				// free the blocked send instead of leaking.
				return
			case <-ctx.Done():
				return
			case <-c.stop:
				return
			}
		}
	}()
	readerErr := func() error {
		readErrMu.Lock()
		defer readErrMu.Unlock()
		return readErr
	}

	// Await the welcome (or a socket close with code 4401 on a wrong
	// tunnel token — §11.3).
	welcomeTimer := time.NewTimer(handshakeTimeout)
	defer welcomeTimer.Stop()
welcome:
	for {
		select {
		case <-ctx.Done():
			return false, ctx.Err()
		case <-c.stop:
			return false, errTunnelStopped
		case <-welcomeTimer.C:
			return false, errors.New("relay: no welcome within " + handshakeTimeout.String())
		case frame, ok := <-events:
			if !ok {
				return false, classifyReadError(readerErr())
			}
			if _, isWelcome := frame.(*WelcomeFrame); isWelcome {
				break welcome
			}
			// Anything else before the welcome is dropped.
		}
	}

	// Connected: record the state, reset the heartbeat counters.
	welcomed = true
	now := time.Now()
	c.mu.Lock()
	c.connected = true
	c.since = &now
	c.lastError = ""
	c.mu.Unlock()
	c.log.Info("relay: tunnel connected", "url", maskURL(u.String()))

	// Heartbeat: ping every heartbeat_s; 2 missed pongs → drop the
	// connection and reconnect (§11.2).
	heartbeat := time.Duration(relayCfg.HeartbeatS * float64(time.Second))
	if heartbeat <= 0 {
		heartbeat = 15 * time.Second
	}
	ticker := time.NewTicker(heartbeat)
	defer ticker.Stop()
	var missedPongs atomic.Int32

	// The frame id high-water mark: ids are a per-connection monotonic
	// counter (§11.3) and the websocket preserves message order, so an
	// id at or below the mark is unknown-or-finished → dropped.
	var maxID uint64

	for {
		select {
		case <-ctx.Done():
			return welcomed, ctx.Err()
		case <-c.stop:
			return welcomed, errTunnelStopped
		case <-ticker.C:
			if snap := c.cfg.Snapshot(); snap == nil || !snap.Relay.Enabled {
				return welcomed, errTunnelDisabled
			}
			if missedPongs.Load() >= 2 {
				return welcomed, errors.New("relay: heartbeat timeout: two consecutive pings without pong")
			}
			if err := tc.writeFrame(&PingFrame{Type: "ping"}); err != nil {
				return welcomed, fmt.Errorf("relay: send ping: %w", err)
			}
			missedPongs.Add(1)
		case frame, ok := <-events:
			if !ok {
				return welcomed, classifyReadError(readerErr())
			}
			switch f := frame.(type) {
			case *PongFrame:
				missedPongs.Store(0)
			case *PingFrame:
				if err := tc.writeFrame(&PongFrame{Type: "pong"}); err != nil {
					return welcomed, fmt.Errorf("relay: send pong: %w", err)
				}
			case *HTTPFrame:
				if f.ID <= maxID {
					c.log.Debug("relay: dropping frame for a known id", "id", f.ID)
					continue
				}
				maxID = f.ID
				go c.serveFrame(connCtx, tc, relayCfg, f)
			default:
				// http_resp / body / end travel hub → relay only;
				// receiving them here is a protocol violation → drop.
				c.log.Debug("relay: dropping unexpected frame", "type", frameTypeOf(frame))
			}
		}
	}
}

// serveFrame dispatches one tunneled request in-process (§11.2):
// whitelist check BEFORE dispatch, then the injected handler serves
// the request exactly as it would a direct one; the response streams
// back as http_resp → body* → end.
func (c *Client) serveFrame(ctx context.Context, tc *tunnelConn, relayCfg config.Relay, f *HTTPFrame) {
	handler := c.currentHandler()
	if handler == nil {
		c.log.Error("relay: no dispatch handler configured; SetHandler must run before Start")
		writeEnvelope(tc, f.ID, http.StatusInternalServerError, "internal",
			"no dispatch handler configured")
		return
	}

	u, err := url.Parse(f.Path)
	if err != nil {
		writeEnvelope(tc, f.ID, http.StatusBadRequest, "malformed_request",
			"frame path is not a valid URL")
		return
	}

	// The FIXED whitelist is enforced BEFORE dispatch (§11.2) —
	// defense in depth behind the relay's own routing.
	if !tunnelAllowed(f.Method, u) {
		writeRawEnvelope(tc, f.ID, http.StatusForbidden, tunnelForbiddenBody)
		return
	}

	// The relay-reported client IP leaves the header set and travels
	// via the request context (§11.2, A.10). The relay strips the
	// client header before the tunnel (§11.4); the client strips it
	// again defensively.
	clientHeader := relayCfg.ClientHeader
	if clientHeader == "" {
		clientHeader = "X-Hub-Relay"
	}
	clientIP := ""
	hdr := make(http.Header, len(f.Headers))
	for k, v := range f.Headers {
		if strings.EqualFold(k, "X-Hub-Client-Ip") {
			if clientIP == "" {
				clientIP = v
			}
			continue
		}
		if strings.EqualFold(k, clientHeader) {
			continue
		}
		hdr.Add(k, v)
	}

	var body []byte
	if f.BodyB64 != "" {
		body, err = base64.StdEncoding.DecodeString(f.BodyB64)
		if err != nil {
			writeEnvelope(tc, f.ID, http.StatusBadRequest, "malformed_request",
				"frame body is not valid base64")
			return
		}
	}

	req := &http.Request{
		Method:        f.Method,
		URL:           u,
		Proto:         "HTTP/1.1",
		ProtoMajor:    1,
		ProtoMinor:    1,
		Header:        hdr,
		Body:          io.NopCloser(strings.NewReader(string(body))),
		ContentLength: int64(len(body)),
		RequestURI:    f.Path,
	}
	// The dispatch context follows the tunnel lifetime: when the
	// tunnel drops, in-flight tunneled requests (SSE streams included)
	// unwind through their context. RemoteAddr stays empty — the TCP
	// peer of a tunneled request is the relay, never the client; the
	// context value above is the designed channel (§11.2).
	reqCtx := ctx
	if clientIP != "" {
		reqCtx = context.WithValue(ctx, clientIPContextKey{}, clientIP)
	}
	req = req.WithContext(reqCtx)

	w := &frameResponseWriter{tc: tc, id: f.ID}
	// finish runs last: it guarantees exactly one end frame, even when
	// the handler wrote nothing or panicked.
	defer w.finish()
	defer func() {
		if r := recover(); r != nil {
			w.panicked = true
			c.log.Error("relay: tunneled request panicked", "panic", fmt.Sprint(r), "id", f.ID)
		}
	}()
	handler.ServeHTTP(w, req)
}

// currentHandler returns the injected dispatch target, if any.
func (c *Client) currentHandler() http.Handler {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.handler
}

// isStopped reports whether Stop was called.
func (c *Client) isStopped() bool {
	select {
	case <-c.stop:
		return true
	default:
		return false
	}
}

// setDisconnected clears the connected state (since resets to null).
func (c *Client) setDisconnected() {
	c.mu.Lock()
	c.connected = false
	c.since = nil
	c.mu.Unlock()
}

// setLastError records the most recent failure reason (never a token
// value — callers format errors without credentials).
func (c *Client) setLastError(msg string) {
	c.mu.Lock()
	c.lastError = msg
	c.mu.Unlock()
}

// backoffBounds reads the reconnect backoff bounds from the config
// with the §5.2 defaults (1 s … 60 s) for unset or inverted values.
func (c *Client) backoffBounds() (minS, maxS time.Duration) {
	minS, maxS = time.Second, 60*time.Second
	if snap := c.cfg.Snapshot(); snap != nil {
		if snap.Relay.BackoffMinS > 0 {
			minS = time.Duration(snap.Relay.BackoffMinS * float64(time.Second))
		}
		if snap.Relay.BackoffMaxS > 0 {
			maxS = time.Duration(snap.Relay.BackoffMaxS * float64(time.Second))
		}
	}
	if maxS < minS {
		maxS = minS
	}
	return minS, maxS
}

// nextBackoff doubles the delay, capped at max (the exponential
// reconnect backoff of §11.2). An overflowed or already-capped delay
// stays at the cap; a non-positive delay restarts at the minimum.
func nextBackoff(cur, minS, maxS time.Duration) time.Duration {
	if cur <= 0 {
		return minS
	}
	next := cur * 2
	if next <= cur { // overflow: beyond any sane cap
		return maxS
	}
	if next < minS {
		next = minS
	}
	if next > maxS {
		next = maxS
	}
	return next
}

// readTunnelToken reads the tunnel token file at EVERY connect
// attempt (§11.2) — a rotation takes effect on the next attempt. The
// value never reaches logs or status.
func (c *Client) readTunnelToken(path string) (string, error) {
	token, err := config.ReadSecretFile(path)
	if err != nil {
		return "", fmt.Errorf("relay: tunnel token file: %w", err)
	}
	if token == "" {
		return "", errors.New("relay: tunnel token file is empty")
	}
	return token, nil
}

// validateRelayConfig mirrors the §5.4 relay validation for the client
// constructor (defense in depth behind config.Validate — e2e case 9
// exercises this second line): wss:// always; ws:// only for loopback
// hosts; ca_file required for non-loopback wss:// URLs (no system-trust
// fallback).
func validateRelayConfig(r *config.Relay) (*url.URL, error) {
	if r.URL == "" {
		return nil, errors.New("relay.url is required when relay.enabled")
	}
	u, err := url.Parse(r.URL)
	if err != nil {
		return nil, fmt.Errorf("relay.url %q: %w", r.URL, err)
	}
	if u.Host == "" {
		return nil, fmt.Errorf("relay.url %q: host must not be empty", r.URL)
	}
	switch u.Scheme {
	case "wss":
	case "ws":
		if !config.RelayURLLoopback(u) {
			return nil, fmt.Errorf("relay.url %q: ws:// is allowed only for loopback hosts (127.0.0.1, localhost, ::1)", r.URL)
		}
	default:
		return nil, fmt.Errorf("relay.url %q: scheme must be wss (ws:// only for loopback development)", r.URL)
	}
	if u.Scheme == "wss" && !config.RelayURLLoopback(u) && r.CAFile == "" {
		return nil, errors.New("relay.ca_file: required for non-loopback wss:// URLs (the hub pins the relay CA; no system-trust fallback)")
	}
	return u, nil
}

// relayTLSConfig builds the dial TLS config. The CA from ca_file is
// pinned (RootCAs only — no system trust, §11.2). An empty ca_file is
// reachable only for loopback URLs (validateRelayConfig rejects the
// rest), where system trust is the only option.
func relayTLSConfig(caFile string) (*tls.Config, error) {
	cfg := &tls.Config{MinVersion: tls.VersionTLS12}
	if caFile == "" {
		return cfg, nil
	}
	pem, err := os.ReadFile(caFile)
	if err != nil {
		return nil, fmt.Errorf("relay: ca_file %s: %w", caFile, err)
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(pem) {
		return nil, errors.New("relay: ca_file contains no valid PEM certificates")
	}
	cfg.RootCAs = pool
	return cfg, nil
}

// classifyReadError turns a websocket read error into a loggable
// reason. The close code matters (4401 = wrong tunnel token, §11.3);
// no frame payload ever enters the text.
func classifyReadError(err error) error {
	if err == nil {
		return errors.New("relay: tunnel closed")
	}
	var closeErr *websocket.CloseError
	if errors.As(err, &closeErr) {
		return fmt.Errorf("relay: tunnel closed by relay: code %d, reason %q", closeErr.Code, closeErr.Text)
	}
	if websocket.IsUnexpectedCloseError(err) {
		return fmt.Errorf("relay: tunnel closed unexpectedly: %v", err)
	}
	return fmt.Errorf("relay: tunnel read: %w", err)
}

// frameTypeOf names a frame for debug logs (no payload).
func frameTypeOf(v any) string {
	switch v.(type) {
	case *HelloFrame:
		return "hello"
	case *WelcomeFrame:
		return "welcome"
	case *PingFrame:
		return "ping"
	case *PongFrame:
		return "pong"
	case *HTTPFrame:
		return "http"
	case *RespFrame:
		return "http_resp"
	case *BodyFrame:
		return "body"
	case *EndFrame:
		return "end"
	default:
		return "unknown"
	}
}

// tunnelConn serializes frame writes on one websocket connection: the
// heartbeat and every in-flight response stream share it.
type tunnelConn struct {
	conn    *websocket.Conn
	writeMu sync.Mutex
}

// writeFrame encodes and sends one frame (single json.Marshal per
// frame — protocol.go). The write deadline keeps a stalled peer from
// wedging the heartbeat loop (writeMu serializes every writer, so the
// deadline applies to exactly one write at a time).
func (tc *tunnelConn) writeFrame(v any) error {
	data, err := encodeFrame(v)
	if err != nil {
		return err
	}
	tc.writeMu.Lock()
	defer tc.writeMu.Unlock()
	if err := tc.conn.SetWriteDeadline(time.Now().Add(30 * time.Second)); err != nil {
		return err
	}
	return tc.conn.WriteMessage(websocket.TextMessage, data)
}

// frameResponseWriter is the http.ResponseWriter of one tunneled
// request: WriteHeader becomes the http_resp frame, every Write a body
// frame (flush per chunk — SSE works through the tunnel, §11.3), and
// finish closes the sequence with end. Only the dispatch goroutine
// touches it; the connection-level write mutex serializes the frames.
type frameResponseWriter struct {
	tc       *tunnelConn
	id       uint64
	hdr      http.Header
	hdrSent  bool
	ended    bool
	panicked bool
}

// Header returns the response header map accumulated until the first
// WriteHeader (net/http semantics).
func (w *frameResponseWriter) Header() http.Header {
	if w.hdr == nil {
		w.hdr = make(http.Header)
	}
	return w.hdr
}

// WriteHeader sends the http_resp frame with the header snapshot.
func (w *frameResponseWriter) WriteHeader(code int) {
	if w.ended || w.hdrSent {
		return
	}
	w.hdrSent = true
	_ = w.tc.writeFrame(&RespFrame{
		Type:    "http_resp",
		ID:      w.id,
		Status:  code,
		Headers: headerMap(w.hdr),
	})
}

// Write sends one body frame (the chunk boundary is preserved — SSE
// events reach the monitor client as they are written).
func (w *frameResponseWriter) Write(p []byte) (int, error) {
	if w.ended {
		return 0, errors.New("relay: response already finished")
	}
	if !w.hdrSent {
		if len(p) > 0 && w.Header().Get("Content-Type") == "" {
			w.Header().Set("Content-Type", http.DetectContentType(p))
		}
		w.WriteHeader(http.StatusOK)
	}
	if len(p) == 0 {
		return 0, nil
	}
	if err := w.tc.writeFrame(&BodyFrame{
		Type:     "body",
		ID:       w.id,
		ChunkB64: base64.StdEncoding.EncodeToString(p),
	}); err != nil {
		return 0, err
	}
	return len(p), nil
}

// Flush implements http.Flusher: every Write is already a frame, so
// flushing is a no-op.
func (w *frameResponseWriter) Flush() {}

// finish guarantees exactly one end frame per dispatched id (and a
// minimal response when the handler wrote nothing).
func (w *frameResponseWriter) finish() {
	if w.ended {
		return
	}
	w.ended = true
	if !w.hdrSent {
		code := http.StatusOK
		if w.panicked {
			code = http.StatusInternalServerError
		}
		_ = w.tc.writeFrame(&RespFrame{
			Type:    "http_resp",
			ID:      w.id,
			Status:  code,
			Headers: headerMap(w.hdr),
		})
	}
	_ = w.tc.writeFrame(&EndFrame{Type: "end", ID: w.id})
}

// headerMap renders the response headers for the frame's
// map[string]string (multi-value headers join with ", ").
func headerMap(h http.Header) map[string]string {
	m := make(map[string]string, len(h))
	for k, vs := range h {
		m[k] = strings.Join(vs, ", ")
	}
	return m
}

// writeRawEnvelope answers one frame id with a fixed JSON envelope
// (the whitelist's 403 and similar protocol-level answers).
func writeRawEnvelope(tc *tunnelConn, id uint64, status int, body string) {
	w := &frameResponseWriter{tc: tc, id: id}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_, _ = w.Write([]byte(body))
	w.finish()
}

// writeEnvelope answers one frame id with a B.20 error envelope.
func writeEnvelope(tc *tunnelConn, id uint64, status int, code, message string) {
	writeRawEnvelope(tc, id, status,
		fmt.Sprintf(`{"error":%q,"message":%q}`, code, message))
}

// maskURL renders the §11.6/B.14 masked form: scheme + the host's
// first label + "…" + its last label + path. The middle labels, the
// userinfo and the query are elided; the port is kept (it is not a
// label and carries no secret). A single-label host stays as it is;
// an IPv6 host keeps its brackets. Unparsable input masks to "".
func maskURL(raw string) string {
	u, err := url.Parse(raw)
	if err != nil || u.Host == "" {
		return ""
	}
	host := u.Hostname()
	labels := strings.Split(host, ".")
	var masked string
	switch len(labels) {
	case 0:
		masked = host
	case 1:
		masked = labels[0]
	default:
		masked = labels[0] + "…" + labels[len(labels)-1]
	}
	if strings.Contains(host, ":") {
		masked = "[" + masked + "]"
	}
	if port := u.Port(); port != "" {
		masked += ":" + port
	}
	return u.Scheme + "://" + masked + u.Path
}
