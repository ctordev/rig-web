// Package relaytest is a minimal in-process relay implementing the
// tunnel protocol of §11.3–§11.4: path routing to N fake backends, the
// client header check, the whitelist, 401/4401/503/413 and SSE
// streaming. It exists only for tests (§15.8) — the deployed relay is
// external infrastructure outside this repository.
//
// The reference relay declares its OWN wire structs instead of
// importing llm-hub/internal/relay: an independent implementation of
// the protocol is what makes the reference relay a true cross-check —
// the e2e gate runs the real client against it, so any divergence
// fails the gate. The frame field names and JSON tags mirror the
// frozen types of internal/relay/types.go exactly (B.21 is normative).
//
// Its Options.Heartbeat is the interval at which the relay pings the
// hub (§11.3 "both directions"); enforcement of missed pongs is a
// hub-side behaviour (§11.2), not enforced here.
package relaytest

import (
	"context"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"
)

// The tunnel wire frames (§11.3, B.21) — the reference relay's own
// declaration of the normative JSON shapes.
type (
	helloFrame struct {
		Type        string `json:"type"`
		TunnelToken string `json:"tunnel_token"`
	}
	welcomeFrame struct {
		Type string `json:"type"`
	}
	pingFrame struct {
		Type string `json:"type"`
	}
	pongFrame struct {
		Type string `json:"type"`
	}
	httpFrame struct {
		Type    string            `json:"type"`
		ID      uint64            `json:"id"`
		Method  string            `json:"method"`
		Path    string            `json:"path"`
		Headers map[string]string `json:"headers"`
		BodyB64 string            `json:"body_b64"`
	}
	respFrame struct {
		Type    string            `json:"type"`
		ID      uint64            `json:"id"`
		Status  int               `json:"status"`
		Headers map[string]string `json:"headers"`
	}
	bodyFrame struct {
		Type     string `json:"type"`
		ID       uint64 `json:"id"`
		ChunkB64 string `json:"chunk_b64"`
	}
	endFrame struct {
		Type string `json:"type"`
		ID   uint64 `json:"id"`
	}
)

const (
	defaultClientHeader = "X-Hub-Relay" // §5.2 reference name
	defaultMaxBodyBytes = 65536         // §11.4: over 64 KiB → 413
	defaultHeartbeat    = 15 * time.Second
	tunnelPath          = "/tunnel"
	healthzPath         = "/healthz"
	clientIPHeader      = "X-Hub-Client-Ip" // §11.4: the relay sets the TRUE peer IP

	tunnelDownMessage       = "the tunnel to this backend is down" // B.20
	unauthorizedMessage     = "missing or wrong relay client credential"
	methodNotAllowedMessage = "mutations are not allowed on the monitor namespace"
	bodyTooLargeMessage     = "request body exceeds 64 KiB"
	notFoundMessage         = "unknown API path"
)

// Options is the reference relay's test configuration.
type Options struct {
	Addr         string        // listener "127.0.0.1:0"
	ClientToken  string        // the expected shared client-leg token
	ClientHeader string        // default "X-Hub-Relay"
	MaxBodyBytes int64         // default 65536
	Heartbeat    time.Duration // default 15 s
}

// Relay is the in-process reference relay (§11.8).
type Relay struct {
	opts    Options
	byNS    map[string]*recordedBackend
	byToken map[string]*recordedBackend

	mu      sync.Mutex
	tunnels map[string]*tunnel // namespace → live tunnel
	closing chan struct{}      // closed by Stop

	listenMu sync.Mutex
	addr     string
	server   *http.Server
	stopOnce sync.Once
}

// New registers the backends (namespace + tunnel token + handler).
func New(opts Options, backends ...Backend) *Relay {
	if opts.ClientHeader == "" {
		opts.ClientHeader = defaultClientHeader
	}
	if opts.MaxBodyBytes <= 0 {
		opts.MaxBodyBytes = defaultMaxBodyBytes
	}
	if opts.Heartbeat <= 0 {
		opts.Heartbeat = defaultHeartbeat
	}
	r := &Relay{
		opts:    opts,
		byNS:    make(map[string]*recordedBackend, len(backends)),
		byToken: make(map[string]*recordedBackend, len(backends)),
		tunnels: make(map[string]*tunnel, len(backends)),
		closing: make(chan struct{}),
	}
	for _, b := range backends {
		rb := &recordedBackend{Backend: b}
		r.byNS[b.Namespace] = rb
		r.byToken[b.TunnelToken] = rb
	}
	return r
}

// Start starts the client-leg HTTP listener (loopback; the deployed
// relay is HTTPS, §11.4) and the /tunnel endpoint. The context ends
// the relay like Stop does.
func (r *Relay) Start(ctx context.Context) error {
	ln, err := net.Listen("tcp", r.opts.Addr)
	if err != nil {
		return fmt.Errorf("relaytest: listen %s: %w", r.opts.Addr, err)
	}
	srv := &http.Server{Handler: r, ReadHeaderTimeout: 10 * time.Second}
	r.listenMu.Lock()
	r.addr = ln.Addr().String()
	r.server = srv
	r.listenMu.Unlock()
	go srv.Serve(ln)
	go func() {
		select {
		case <-ctx.Done():
			r.Stop()
		case <-r.closing:
		}
	}()
	return nil
}

// ClientURL is the tunnel endpoint URL (ws://127.0.0.1:<port>/tunnel).
// Valid after Start.
func (r *Relay) ClientURL() string {
	r.listenMu.Lock()
	defer r.listenMu.Unlock()
	return "ws://" + r.addr + tunnelPath
}

// HTTPOrigin is the client-leg origin (http://127.0.0.1:<port>).
// Valid after Start.
func (r *Relay) HTTPOrigin() string {
	r.listenMu.Lock()
	defer r.listenMu.Unlock()
	return "http://" + r.addr
}

// Stop closes the listener, every tunnel and every pending response.
// Idempotent.
func (r *Relay) Stop() {
	r.stopOnce.Do(func() {
		close(r.closing)
		r.listenMu.Lock()
		srv := r.server
		r.listenMu.Unlock()
		if srv != nil {
			srv.Close()
		}
		r.mu.Lock()
		live := make([]*tunnel, 0, len(r.tunnels))
		for _, t := range r.tunnels {
			live = append(live, t)
		}
		r.tunnels = make(map[string]*tunnel)
		r.mu.Unlock()
		for _, t := range live {
			t.kill()
		}
	})
}

// DropTunnel closes the namespace's tunnel leg (503 + reconnect tests).
func (r *Relay) DropTunnel(namespace string) {
	r.mu.Lock()
	t := r.tunnels[namespace]
	if t != nil {
		delete(r.tunnels, namespace)
	}
	r.mu.Unlock()
	if t != nil {
		t.kill()
	}
}

// RequestsSeen returns what the namespace's backend has received.
func (r *Relay) RequestsSeen(namespace string) []SeenRequest {
	rb, ok := r.byNS[namespace] // immutable after New
	if !ok {
		return nil
	}
	return rb.requests()
}

// ServeHTTP is the client leg: /healthz, the client header check,
// path routing, the method whitelist, the tunnel state and the body
// cap, then the frame bridge (§11.4).
func (r *Relay) ServeHTTP(w http.ResponseWriter, req *http.Request) {
	// The tunnel endpoint lives on the same listener.
	if req.URL.Path == tunnelPath {
		r.serveTunnel(w, req)
		return
	}

	// §11.4: /healthz is unauthenticated liveness (no data).
	if req.URL.Path == healthzPath &&
		(req.Method == http.MethodGet || req.Method == http.MethodHead) {
		w.WriteHeader(http.StatusOK)
		return
	}

	// §11.4: the client header check is constant-time and happens
	// BEFORE any dispatch. An empty configured token fails closed.
	got := req.Header.Get(r.opts.ClientHeader)
	if r.opts.ClientToken == "" ||
		subtle.ConstantTimeCompare([]byte(got), []byte(r.opts.ClientToken)) != 1 {
		writeJSONError(w, http.StatusUnauthorized, "relay_unauthorized", unauthorizedMessage)
		return
	}

	// Path routing inside the relay's API layer (§11.4): foreign
	// namespaces route to their own backends and never reach this
	// tunnel; unregistered paths answer 404.
	rb := r.route(req.URL.Path)
	if rb == nil {
		writeJSONError(w, http.StatusNotFound, "not_found", notFoundMessage)
		return
	}

	// The whitelist at the relay layer (§11.4): only GET/HEAD under a
	// namespace reach the tunnel; mutations → 405 (B.20 envelope).
	if req.Method != http.MethodGet && req.Method != http.MethodHead {
		writeJSONError(w, http.StatusMethodNotAllowed, "method_not_allowed", methodNotAllowedMessage)
		return
	}

	// Tunnel state: down → 503 with the JSON error body (§11.4).
	r.mu.Lock()
	t := r.tunnels[rb.Namespace]
	r.mu.Unlock()
	if t == nil {
		writeJSONError(w, http.StatusServiceUnavailable, "tunnel_down", tunnelDownMessage)
		return
	}

	// Body cap (§11.4): over MaxBodyBytes → 413 (B.20 envelope).
	var body []byte
	if req.Body != nil {
		var err error
		body, err = io.ReadAll(io.LimitReader(req.Body, r.opts.MaxBodyBytes+1))
		if err != nil {
			writeJSONError(w, http.StatusBadRequest, "malformed_request", "cannot read request body")
			return
		}
		if int64(len(body)) > r.opts.MaxBodyBytes {
			writeJSONError(w, http.StatusRequestEntityTooLarge, "relay_body_too_large", bodyTooLargeMessage)
			return
		}
	}

	// Build the tunnel frame (§11.3): the client header is stripped
	// before the tunnel; any client-supplied X-Hub-Client-Ip is
	// OVERWRITTEN with the true peer IP (§11.4); Authorization is
	// forwarded end-to-end.
	frameHeaders := make(map[string]string, len(req.Header)+1)
	for k, vs := range req.Header {
		if strings.EqualFold(k, r.opts.ClientHeader) || strings.EqualFold(k, clientIPHeader) {
			continue
		}
		if len(vs) > 0 {
			frameHeaders[k] = vs[0]
		}
	}
	frameHeaders[clientIPHeader] = peerHost(req.RemoteAddr)

	frame := httpFrame{
		Type:    "http",
		ID:      t.nextID(),
		Method:  req.Method,
		Path:    req.URL.RequestURI(),
		Headers: frameHeaders,
	}
	if len(body) > 0 {
		frame.BodyB64 = base64.StdEncoding.EncodeToString(body)
	}

	// Register the pending response BEFORE the frame goes out, so the
	// tunnel reader can never miss it.
	p := &pendingResponse{w: w, completeCh: make(chan struct{})}
	t.register(frame.ID, p)
	if err := t.writeFrame(&frame); err != nil {
		t.remove(frame.ID)
		writeJSONError(w, http.StatusServiceUnavailable, "tunnel_down", tunnelDownMessage)
		return
	}
	seenHeaders := make(http.Header, len(frameHeaders))
	for k, v := range frameHeaders {
		seenHeaders.Set(k, v)
	}
	rb.record(SeenRequest{Method: req.Method, Path: frame.Path, Header: seenHeaders})

	// The handler returns only when the response is complete, the
	// tunnel died, or the client leg disconnected. Once the handler
	// returns, the tunnel reader must never touch w again — the
	// exited flag under p.mu closes that window.
	defer func() {
		p.mu.Lock()
		p.exited = true
		p.mu.Unlock()
	}()
	select {
	case <-p.completeCh:
		// The tunnel reader wrote the full response to w.
	case <-t.gone:
		// The tunnel died mid-request: 503 when nothing was written
		// yet, a truncated stream otherwise (§11.4: tunnel down →
		// 503 with the JSON error body).
		p.mu.Lock()
		claim := !p.exited && !p.headerSent && !p.ended
		p.exited = true
		p.mu.Unlock()
		if claim {
			writeJSONError(w, http.StatusServiceUnavailable, "tunnel_down", tunnelDownMessage)
		}
	case <-req.Context().Done():
		// The client leg disconnected; the reader drops later frames.
	}
}

// route returns the backend owning the path (longest prefix match).
func (r *Relay) route(path string) *recordedBackend {
	var best *recordedBackend
	bestLen := -1
	for ns, rb := range r.byNS { // immutable after New
		if strings.HasPrefix(path, ns) && len(ns) > bestLen {
			best, bestLen = rb, len(ns)
		}
	}
	return best
}

// serveTunnel upgrades the client and runs the tunnel handshake: the
// first frame must be hello with a valid tunnel token, else the socket
// closes with code 4401 (§11.3).
func (r *Relay) serveTunnel(w http.ResponseWriter, req *http.Request) {
	upgrader := websocket.Upgrader{
		// Loopback test relay: any Origin is accepted (§11.8 exists
		// only for tests; the deployed relay is external).
		CheckOrigin: func(*http.Request) bool { return true },
	}
	conn, err := upgrader.Upgrade(w, req, nil)
	if err != nil {
		return // Upgrade already answered
	}
	go r.runTunnel(conn)
}

// runTunnel is the tunnel side of one backend connection.
func (r *Relay) runTunnel(conn *websocket.Conn) {
	// Handshake deadline for the hello frame.
	if err := conn.SetReadDeadline(time.Now().Add(10 * time.Second)); err != nil {
		conn.Close()
		return
	}
	_, data, err := conn.ReadMessage()
	if err != nil {
		conn.Close()
		return
	}
	var hello helloFrame
	if err := json.Unmarshal(data, &hello); err != nil || hello.Type != "hello" {
		closeWithCode(conn, 4401, "unauthorized")
		return
	}
	rb, ok := r.byToken[hello.TunnelToken]
	if !ok {
		// Wrong or unknown tunnel token: close 4401 (§11.3). The
		// comparison above is a map lookup on the exact token value —
		// the reference relay keeps it simple; the deployed relay's
		// constant-time requirement is a contract note (§11.2).
		closeWithCode(conn, 4401, "unauthorized")
		return
	}
	if err := conn.SetReadDeadline(time.Time{}); err != nil {
		conn.Close()
		return
	}

	t := &tunnel{
		ns:      rb.Namespace,
		conn:    conn,
		pending: make(map[uint64]*pendingResponse),
		gone:    make(chan struct{}),
	}
	// Register; a previous tunnel for the namespace (a reconnect) is
	// superseded — its handler legs answer 503/abort through its gone.
	r.mu.Lock()
	old := r.tunnels[rb.Namespace]
	r.tunnels[rb.Namespace] = t
	r.mu.Unlock()
	if old != nil {
		old.kill()
	}

	if err := t.writeFrame(&welcomeFrame{Type: "welcome"}); err != nil {
		t.kill()
		return
	}
	if r.opts.Heartbeat > 0 {
		go r.tunnelPinger(t)
	}
	r.tunnelLoop(t)
}

// tunnelLoop reads frames from the hub until the tunnel dies: pings
// answer pongs; http_resp/body/end stream into the pending client-leg
// responses (§11.3).
func (r *Relay) tunnelLoop(t *tunnel) {
	defer func() {
		// Unregister (only if this tunnel is still the live one) and
		// wake every waiting handler leg.
		r.mu.Lock()
		if cur, ok := r.tunnels[t.ns]; ok && cur == t {
			delete(r.tunnels, t.ns)
		}
		r.mu.Unlock()
		t.kill()
	}()
	for {
		_, data, err := t.conn.ReadMessage()
		if err != nil {
			return
		}
		frame, err := decodeTunnelFrame(data)
		if err != nil {
			continue // malformed or unknown: dropped, no reply (§11.3)
		}
		switch f := frame.(type) {
		case *pingFrame:
			if err := t.writeFrame(&pongFrame{Type: "pong"}); err != nil {
				return
			}
		case *pongFrame:
			// The hub's pong to a relay ping — no enforcement here.
		case *respFrame:
			t.lookup(f.ID).writeHeader(f.Status, f.Headers)
		case *bodyFrame:
			chunk, err := base64.StdEncoding.DecodeString(f.ChunkB64)
			if err != nil {
				continue
			}
			t.lookup(f.ID).writeBody(chunk)
		case *endFrame:
			t.lookup(f.ID).complete()
		default:
			// hello / http frames from the hub travel the other way;
			// anything else is a protocol violation → dropped.
		}
	}
}

// tunnelPinger sends the relay-side heartbeat pings (§11.3 "both
// directions"); the reference relay does not enforce missed pongs.
func (r *Relay) tunnelPinger(t *tunnel) {
	tick := time.NewTicker(r.opts.Heartbeat)
	defer tick.Stop()
	for {
		select {
		case <-t.gone:
			return
		case <-r.closing:
			return
		case <-tick.C:
			if err := t.writeFrame(&pingFrame{Type: "ping"}); err != nil {
				return
			}
		}
	}
}

// tunnel is one live hub tunnel connection.
type tunnel struct {
	ns      string
	conn    *websocket.Conn
	writeMu sync.Mutex

	mu      sync.Mutex
	pending map[uint64]*pendingResponse
	next    uint64

	gone     chan struct{} // closed when the tunnel dies
	killOnce sync.Once
}

// nextID allocates the per-connection request id (§11.3).
func (t *tunnel) nextID() uint64 {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.next++
	return t.next
}

func (t *tunnel) register(id uint64, p *pendingResponse) {
	t.mu.Lock()
	t.pending[id] = p
	t.mu.Unlock()
}

func (t *tunnel) remove(id uint64) {
	t.mu.Lock()
	delete(t.pending, id)
	t.mu.Unlock()
}

func (t *tunnel) lookup(id uint64) *pendingResponse {
	t.mu.Lock()
	p := t.pending[id]
	t.mu.Unlock()
	return p
}

// kill ends the tunnel exactly once: waiting handler legs wake through
// gone, the reader unblocks through the closed connection.
func (t *tunnel) kill() {
	t.killOnce.Do(func() {
		close(t.gone)
		t.conn.Close()
	})
}

// writeFrame encodes and sends one frame (single json.Marshal per
// frame; writeMu serializes the heartbeat and the request frames).
func (t *tunnel) writeFrame(v any) error {
	data, err := json.Marshal(v)
	if err != nil {
		return err
	}
	t.writeMu.Lock()
	defer t.writeMu.Unlock()
	if err := t.conn.SetWriteDeadline(time.Now().Add(30 * time.Second)); err != nil {
		return err
	}
	return t.conn.WriteMessage(websocket.TextMessage, data)
}

// pendingResponse is one in-flight client-leg request waiting for its
// tunnel response. The tunnel reader writes into w while the handler
// leg is blocked in its select; the exited flag (under mu) guarantees
// the reader never touches w after the handler returned.
type pendingResponse struct {
	mu         sync.Mutex
	w          http.ResponseWriter
	exited     bool // handler returned; later frames for this id drop
	headerSent bool
	ended      bool
	completeCh chan struct{} // closed by the reader on the end frame
}

// writeHeader applies the http_resp frame to the client leg.
func (p *pendingResponse) writeHeader(status int, headers map[string]string) {
	if p == nil {
		return
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.exited || p.ended || p.headerSent {
		return // unknown or finished id: dropped, no reply (§11.3)
	}
	for k, v := range headers {
		p.w.Header().Set(k, v)
	}
	p.w.WriteHeader(status)
	p.headerSent = true
}

// writeBody applies one body frame to the client leg (flush per chunk
// — SSE streams through the tunnel, §11.3).
func (p *pendingResponse) writeBody(chunk []byte) {
	if p == nil {
		return
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.exited || p.ended || !p.headerSent || len(chunk) == 0 {
		return
	}
	_, _ = p.w.Write(chunk)
	if f, ok := p.w.(http.Flusher); ok {
		f.Flush()
	}
}

// complete closes the handler leg's wait after the end frame.
func (p *pendingResponse) complete() {
	if p == nil {
		return
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.exited || p.ended {
		return
	}
	p.ended = true
	close(p.completeCh)
}

// decodeTunnelFrame parses one hub → relay message into the typed
// frame (§11.3). Unknown types and malformed JSON are errors; the
// caller drops them.
func decodeTunnelFrame(data []byte) (any, error) {
	var env struct {
		Type string `json:"type"`
	}
	if err := json.Unmarshal(data, &env); err != nil {
		return nil, err
	}
	var (
		v   any
		err error
	)
	switch env.Type {
	case "hello":
		var f helloFrame
		err = json.Unmarshal(data, &f)
		v = &f
	case "welcome":
		var f welcomeFrame
		err = json.Unmarshal(data, &f)
		v = &f
	case "ping":
		var f pingFrame
		err = json.Unmarshal(data, &f)
		v = &f
	case "pong":
		var f pongFrame
		err = json.Unmarshal(data, &f)
		v = &f
	case "http":
		var f httpFrame
		err = json.Unmarshal(data, &f)
		v = &f
	case "http_resp":
		var f respFrame
		err = json.Unmarshal(data, &f)
		v = &f
	case "body":
		var f bodyFrame
		err = json.Unmarshal(data, &f)
		v = &f
	case "end":
		var f endFrame
		err = json.Unmarshal(data, &f)
		v = &f
	default:
		return nil, fmt.Errorf("relaytest: unknown frame type %q", env.Type)
	}
	if err != nil {
		return nil, err
	}
	return v, nil
}

// closeWithCode answers a tunnel handshake with an application close
// code (4401 = wrong/missing tunnel token, §11.3).
func closeWithCode(conn *websocket.Conn, code int, reason string) {
	_ = conn.WriteControl(websocket.CloseMessage,
		websocket.FormatCloseMessage(code, reason),
		time.Now().Add(5*time.Second))
	conn.Close()
}

// peerHost returns the bare IP of a RemoteAddr ("host:port").
func peerHost(remoteAddr string) string {
	if host, _, err := net.SplitHostPort(remoteAddr); err == nil {
		return host
	}
	return remoteAddr
}

// writeJSONError answers the client leg with a B.20 envelope.
func writeJSONError(w http.ResponseWriter, status int, code, message string) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	fmt.Fprintf(w, `{"error":%q,"message":%q}`, code, message)
}
