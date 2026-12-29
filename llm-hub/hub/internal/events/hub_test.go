// hub_test.go — the batch-3B hub tests (§17.10 step 9): the combined
// client cap (the 65th client gets 503), the heartbeat, the event
// payload format (B.17), the publisher drop of a slow subscriber and
// the not-on-the-wire rule of switch events. Fake values only.

package events

import (
	"bufio"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

// waitClients polls the combined subscriber count until it reaches
// want or the deadline expires (the handlers register before they
// stream, so the count is the deterministic sync point).
func waitClients(t *testing.T, h *Hub, want int) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if h.clients() == want {
			return
		}
		time.Sleep(2 * time.Millisecond)
	}
	t.Fatalf("subscriber count = %d, want %d", h.clients(), want)
}

// openStream starts one SSE handler in a goroutine over a recorder and
// returns its cancel function.
func openStream(t *testing.T, handler http.Handler) context.CancelFunc {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	req := httptest.NewRequest(http.MethodGet, "/api/events", nil).WithContext(ctx)
	go handler.ServeHTTP(httptest.NewRecorder(), req)
	return cancel
}

// TestHubCap65thClientGets503 is the §17.10 step 9 cap test: with the
// default cap of 64 the 65th connection (either scope) gets 503 with
// the B.20 envelope; cancelling frees the slots.
func TestHubCap65thClientGets503(t *testing.T) {
	h := NewHub(64)
	var cancels []context.CancelFunc
	for i := 0; i < 64; i++ {
		// Alternate the scopes: the cap is combined (§10.5).
		if i%2 == 0 {
			cancels = append(cancels, openStream(t, h.WebHandler()))
		} else {
			cancels = append(cancels, openStream(t, h.MonitorHandler()))
		}
	}
	waitClients(t, h, 64)

	rec := httptest.NewRecorder()
	req := httptest.NewRequest(http.MethodGet, "/api/events", nil)
	h.WebHandler().ServeHTTP(rec, req)
	if rec.Code != http.StatusServiceUnavailable {
		t.Fatalf("65th client = %d, want 503", rec.Code)
	}
	if ct := rec.Header().Get("Content-Type"); ct != "application/json" {
		t.Fatalf("503 Content-Type = %q, want application/json", ct)
	}
	var body map[string]string
	if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil {
		t.Fatalf("decode 503 body: %v", err)
	}
	if body["error"] != "sse_clients_max" {
		t.Fatalf("503 error code = %q, want sse_clients_max", body["error"])
	}
	if body["message"] == "" {
		t.Fatal("503 body carries no message (B.20 envelope)")
	}

	for _, cancel := range cancels {
		cancel()
	}
	deadline := time.Now().Add(5 * time.Second)
	for h.clients() != 0 && time.Now().Before(deadline) {
		time.Sleep(2 * time.Millisecond)
	}
	if n := h.clients(); n != 0 {
		t.Fatalf("subscribers after cancel = %d, want 0", n)
	}
}

// TestHubCapCombinedScopes checks the cap arithmetic directly: with a
// cap of 2 one web and one monitor client fill the hub; the next
// connection of either scope is refused.
func TestHubCapCombinedScopes(t *testing.T) {
	h := NewHub(2)
	c1 := openStream(t, h.WebHandler())
	c2 := openStream(t, h.MonitorHandler())
	waitClients(t, h, 2)

	rec := httptest.NewRecorder()
	h.MonitorHandler().ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/api/events", nil))
	if rec.Code != http.StatusServiceUnavailable {
		t.Fatalf("3rd client at cap 2 = %d, want 503", rec.Code)
	}
	c1()
	c2()
}

// TestHubZeroCapRejectsEverything pins the defensive non-positive cap.
func TestHubZeroCapRejectsEverything(t *testing.T) {
	h := NewHub(0)
	rec := httptest.NewRecorder()
	h.WebHandler().ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/api/events", nil))
	if rec.Code != http.StatusServiceUnavailable {
		t.Fatalf("cap 0 = %d, want 503", rec.Code)
	}
	if n := h.clients(); n != 0 {
		t.Fatalf("subscribers after refusal = %d, want 0", n)
	}
}

// TestHubStreamHeadersAndHeartbeat checks the stream headers (§10.5)
// and the heartbeat comment within ~3 s (the interval is 2 s).
func TestHubStreamHeadersAndHeartbeat(t *testing.T) {
	h := NewHub(4)
	srv := httptest.NewServer(h.WebHandler())
	defer srv.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, srv.URL+"/api/events", nil)
	if err != nil {
		t.Fatalf("new request: %v", err)
	}
	resp, err := srv.Client().Do(req)
	if err != nil {
		t.Fatalf("open SSE stream: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("stream status = %d, want 200", resp.StatusCode)
	}
	if ct := resp.Header.Get("Content-Type"); ct != "text/event-stream" {
		t.Fatalf("Content-Type = %q, want text/event-stream", ct)
	}
	if cc := resp.Header.Get("Cache-Control"); cc != "no-cache" {
		t.Fatalf("Cache-Control = %q, want no-cache", cc)
	}

	scanner := bufio.NewScanner(resp.Body)
	deadline := time.After(3500 * time.Millisecond)
	for {
		select {
		case <-deadline:
			t.Fatal("no heartbeat comment within 3.5 s")
		default:
		}
		if !scanner.Scan() {
			t.Fatalf("stream closed before the heartbeat: %v", scanner.Err())
		}
		line := scanner.Text()
		if strings.HasPrefix(line, ":") {
			if strings.TrimSpace(strings.TrimPrefix(line, ":")) != "heartbeat" {
				t.Fatalf("comment line = %q, want the heartbeat comment", line)
			}
			return
		}
	}
}

// recordWriter is an http.ResponseWriter that records every written
// chunk on frames. When release is non-nil, Write blocks until release
// is closed — the slow-subscriber simulation; with a nil release the
// writes never block.
type recordWriter struct {
	frames  chan string
	release chan struct{}

	mu       sync.Mutex
	header   http.Header
	headDone bool
}

func (w *recordWriter) Header() http.Header {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.header == nil {
		w.header = http.Header{}
	}
	return w.header
}

func (w *recordWriter) WriteHeader(int) {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.headDone = true
}

func (w *recordWriter) Write(p []byte) (int, error) {
	if w.release != nil {
		<-w.release
	}
	select {
	case w.frames <- string(p):
	default: // recording overflow is irrelevant to the assertions
	}
	return len(p), nil
}

var _ http.ResponseWriter = (*recordWriter)(nil)

// collectEventFrames reads want named-event frames from w, skipping the
// heartbeat comments; it fails the test on a timeout.
func collectEventFrames(t *testing.T, w *recordWriter, want int) []string {
	t.Helper()
	var frames []string
	timeout := time.After(2 * time.Second)
	for len(frames) < want {
		select {
		case f := <-w.frames:
			if strings.HasPrefix(f, ":") || strings.TrimSpace(f) == "" {
				continue // heartbeat comment
			}
			frames = append(frames, f)
		case <-timeout:
			t.Fatalf("only %d event frames after 2 s, want %d", len(frames), want)
		}
	}
	return frames
}

// TestHubEventPayloadFormat checks the wire frames of B.17: the named
// events point/status/toolcall, the "event: X\ndata: {...}\n\n" shape
// and the JSON field names of the payloads.
func TestHubEventPayloadFormat(t *testing.T) {
	h := NewHub(4)
	rec := &recordWriter{frames: make(chan string, 16)}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	req := httptest.NewRequest(http.MethodGet, "/api/events", nil).WithContext(ctx)
	go h.WebHandler().ServeHTTP(rec, req)
	waitClients(t, h, 1)

	pub := h.Publisher()
	pub.Point(Point{
		TS: 1798766400,
		Models: []ModelValues{
			{ID: "gateway-a/model-pro", Inflight: 2, ActiveSessions: 1, TokSAgg: 38.4},
		},
		Gateways: []GatewayValues{
			{ID: "gateway-a", TokS: 41.5, TTFTMs: 380.2, ReqMin: 6.0, ErrMin: 0.5},
		},
	})
	pub.Status(StatusEvent{TS: 1798766402, Kind: "gateway", Target: "gateway-b", Status: "down"})
	pub.ToolCall(ToolCallEvent{TS: 1798766403, Gateway: "gateway-a", Model: "gateway-a/model-pro",
		Alias: "smart", Class: "scout", Tool: "shell_exec", Blocked: true, Reason: "class:scout deny"})

	frames := collectEventFrames(t, rec, 3)
	wantNames := []string{"point", "status", "toolcall"}
	for i, f := range frames {
		if !strings.HasPrefix(f, "event: "+wantNames[i]+"\ndata: ") || !strings.HasSuffix(f, "\n\n") {
			t.Fatalf("frame %d shape = %q, want %q", i, f, "event: "+wantNames[i]+"\ndata: {...}\n\n")
		}
	}

	pointData := strings.TrimSuffix(strings.TrimPrefix(frames[0], "event: point\ndata: "), "\n\n")
	var pt Point
	if err := json.Unmarshal([]byte(pointData), &pt); err != nil {
		t.Fatalf("point payload: %v", err)
	}
	if pt.TS != 1798766400 || len(pt.Models) != 1 || pt.Models[0].ID != "gateway-a/model-pro" ||
		pt.Models[0].Inflight != 2 || pt.Models[0].ActiveSessions != 1 || pt.Models[0].TokSAgg != 38.4 ||
		len(pt.Gateways) != 1 || pt.Gateways[0].ID != "gateway-a" || pt.Gateways[0].TokS != 41.5 ||
		pt.Gateways[0].TTFTMs != 380.2 || pt.Gateways[0].ReqMin != 6.0 || pt.Gateways[0].ErrMin != 0.5 {
		t.Fatalf("point payload mismatch: %+v", pt)
	}
	// The wire field names of B.13/B.17 (snake_case).
	for _, field := range []string{`"ts"`, `"models"`, `"gateways"`, `"active_sessions"`, `"tok_s_agg"`, `"ttft_ms"`, `"req_min"`, `"err_min"`} {
		if !strings.Contains(pointData, field) {
			t.Fatalf("point payload misses the field %s: %s", field, pointData)
		}
	}

	statusData := strings.TrimSuffix(strings.TrimPrefix(frames[1], "event: status\ndata: "), "\n\n")
	var st StatusEvent
	if err := json.Unmarshal([]byte(statusData), &st); err != nil ||
		st.TS != 1798766402 || st.Kind != "gateway" || st.Target != "gateway-b" || st.Status != "down" {
		t.Fatalf("status payload mismatch: %v %+v", err, st)
	}

	toolData := strings.TrimSuffix(strings.TrimPrefix(frames[2], "event: toolcall\ndata: "), "\n\n")
	var tc ToolCallEvent
	if err := json.Unmarshal([]byte(toolData), &tc); err != nil ||
		tc.TS != 1798766403 || tc.Gateway != "gateway-a" || tc.Model != "gateway-a/model-pro" ||
		tc.Alias != "smart" || tc.Class != "scout" || tc.Tool != "shell_exec" ||
		!tc.Blocked || tc.Reason != "class:scout deny" {
		t.Fatalf("toolcall payload mismatch: %v %+v", err, tc)
	}
	for _, field := range []string{`"agent_class"`, `"blocked"`, `"tool"`} {
		if !strings.Contains(toolData, field) {
			t.Fatalf("toolcall payload misses the field %s: %s", field, toolData)
		}
	}
}

// TestHubSwitchNotOnTheWire pins the B.17 rule: switch information does
// not reach the SSE streams (it travels through the switches feed of
// /api/status and /api/monitor/state).
func TestHubSwitchNotOnTheWire(t *testing.T) {
	h := NewHub(4)
	rec := &recordWriter{frames: make(chan string, 16)}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	req := httptest.NewRequest(http.MethodGet, "/api/events", nil).WithContext(ctx)
	go h.WebHandler().ServeHTTP(rec, req)
	waitClients(t, h, 1)

	pub := h.Publisher()
	pub.Switch(SwitchEvent{TS: 1, Alias: "smart", From: "gateway-b/model-pro",
		To: "gateway-a/model-pro", Reason: "failover"})
	pub.Point(Point{TS: 2})

	// The fan-out is synchronous under the hub lock: when the point
	// frame arrives, everything published before it has already been
	// delivered or dropped, so no switch frame can appear afterwards.
	for _, f := range collectEventFrames(t, rec, 1) {
		if strings.HasPrefix(f, "event: switch") {
			t.Fatal("a switch event reached the wire (B.17: exactly point/status/toolcall)")
		}
		if !strings.HasPrefix(f, "event: point") {
			t.Fatalf("first frame = %q, want the point frame", f)
		}
	}
}

// TestHubPublisherDropsSlowSubscriber is the §17.10 step 9 drop test:
// a subscriber whose queue is full (its writer is stuck) never blocks
// the publisher, and the events beyond the buffer are dropped.
func TestHubPublisherDropsSlowSubscriber(t *testing.T) {
	h := NewHub(4)
	rec := &recordWriter{frames: make(chan string, 16), release: make(chan struct{})}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	req := httptest.NewRequest(http.MethodGet, "/api/events", nil).WithContext(ctx)
	go h.WebHandler().ServeHTTP(rec, req)
	waitClients(t, h, 1)

	pub := h.Publisher()
	// The streaming loop takes the first frame and blocks writing it, so
	// the buffer holds sendBuffer frames and every further publish must
	// be dropped without blocking.
	done := make(chan struct{})
	go func() {
		defer close(done)
		for i := 0; i < sendBuffer+10; i++ {
			pub.Point(Point{TS: int64(i)})
		}
	}()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("the publisher blocked on a slow subscriber")
	}
	if d := h.drops.Load(); d == 0 {
		t.Fatal("no events were dropped for the slow subscriber")
	}

	close(rec.release) // let the writer drain; the stream ends on cancel
}

// interface guards: the hub satisfies the api.EventsHubs shape and the
// publisher the Publisher contract (both structural; the api package
// cannot be imported here — that would be an import cycle — so the
// shapes are checked by method sets).
var (
	_ interface {
		WebHandler() http.Handler
		MonitorHandler() http.Handler
	} = (*Hub)(nil)
	_ Publisher = (*publisher)(nil)
)
