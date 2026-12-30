// chat_test.go — the §6.2 attempt-loop bounds (N52): the failover loop
// is capped at the alias chain length and re-checks the request context
// at the top of every iteration, so an affinity-off alias with
// persistent pre-first-token failures cannot cycle the chain forever,
// and a client disconnect ends the request instead of hot-spinning on
// instantly failing Chat calls while holding a semaphore slot.

package proxy

import (
	"bytes"
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"llm-hub/internal/config"
)

// waitForDone waits for the handler goroutine to finish and fails the
// test when it does not return within the deadline (the loop-bounds
// assertion: an unbounded loop never returns).
func waitForDone(t *testing.T, done <-chan *httptest.ResponseRecorder) *httptest.ResponseRecorder {
	t.Helper()
	select {
	case w := <-done:
		return w
	case <-time.After(5 * time.Second):
		t.Fatal("the handler did not return within 5 s — the attempt loop is unbounded")
		return nil
	}
}

// TestChatAffinityOffFailoverBounded: an affinity-off alias (the session
// key is Off — the failover ledger never accumulates) with both variants
// failing pre-first-token ends the request with 502 upstream_error after
// exactly one attempt per chain variant — not an endless A→B→A→B cycle.
func TestChatAffinityOffFailoverBounded(t *testing.T) {
	cfg := testConfig()
	cfg.Aliases[0].Session.Affinity = "off"
	env := newTestEnv(t, cfg)
	fail := func(w http.ResponseWriter, r *http.Request) {
		http.Error(w, `{"error":"boom"}`, http.StatusInternalServerError)
	}
	fuA := newFakeUpstream(t, nil, fail)
	fuB := newFakeUpstream(t, nil, fail)
	env.wire(t, map[string]string{"gateway-a": fuA.url(), "gateway-b": fuB.url()}, nil)

	req := chatReq(t, chatBodyShort)
	done := make(chan *httptest.ResponseRecorder, 1)
	go func() { done <- env.do(t, req) }()

	w := waitForDone(t, done)
	expectV1Error(t, w, http.StatusBadGateway, "upstream_error")
	if !strings.Contains(w.Body.String(), "every eligible variant failed before the first token") {
		t.Fatalf("B.20 message missing: %s", w.Body.String())
	}
	if a, b := fuA.requests(), fuB.requests(); a+b != 2 {
		t.Fatalf("upstream calls = %d (a=%d b=%d), want exactly 2 (the chain length)", a+b, a, b)
	}
	rows := waitForRows(t, env.dbPath, 1)
	row := rows[0]
	if row.Status != 502 || row.FailoverFrom == "" {
		t.Fatalf("row = status %d failover_from %q, want 502 with a failover_from", row.Status, row.FailoverFrom)
	}
}

// TestChatAffinityOffCapFollowsChainLength: the attempt cap is derived
// from the resolved alias chain, not a fixed number — a 3-variant chain
// gets exactly 3 attempts before the 502.
func TestChatAffinityOffCapFollowsChainLength(t *testing.T) {
	cfg := testConfig()
	cfg.Gateways = append(cfg.Gateways,
		config.Gateway{ID: "gateway-c", Name: "Gateway C", Kind: "openai", BaseURL: "", Enabled: true})
	cfg.Aliases[0].Session.Affinity = "off"
	cfg.Aliases[0].Chain = []string{"gateway-a/model-pro", "gateway-b/model-pro", "gateway-c/model-pro"}
	env := newTestEnv(t, cfg)
	fail := func(w http.ResponseWriter, r *http.Request) {
		http.Error(w, `{"error":"boom"}`, http.StatusInternalServerError)
	}
	fuA := newFakeUpstream(t, nil, fail)
	fuB := newFakeUpstream(t, nil, fail)
	fuC := newFakeUpstream(t, nil, fail)
	env.wire(t, map[string]string{
		"gateway-a": fuA.url(),
		"gateway-b": fuB.url(),
		"gateway-c": fuC.url(),
	}, nil)

	req := chatReq(t, chatBodyShort)
	done := make(chan *httptest.ResponseRecorder, 1)
	go func() { done <- env.do(t, req) }()

	w := waitForDone(t, done)
	expectV1Error(t, w, http.StatusBadGateway, "upstream_error")
	total := fuA.requests() + fuB.requests() + fuC.requests()
	if total != 3 {
		t.Fatalf("upstream calls = %d (a=%d b=%d c=%d), want exactly 3 (the chain length)",
			total, fuA.requests(), fuB.requests(), fuC.requests())
	}
}

// TestChatContextCanceledMidLoop: the client disconnects while the first
// attempt is in flight; the loop-top context check ends the request
// through the finishFailed path WITHOUT calling any further upstream.
func TestChatContextCanceledMidLoop(t *testing.T) {
	cfg := testConfig()
	cfg.Aliases[0].Session.Affinity = "off"
	env := newTestEnv(t, cfg)
	arrived := make(chan struct{}, 8)
	proceed := make(chan struct{})
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		select {
		case arrived <- struct{}{}:
		default: // the loop must not reach gateway-a again; ignore extras
		}
		select {
		case <-proceed:
		case <-time.After(5 * time.Second): // never block the test cleanup
		}
		http.Error(w, `{"error":"boom"}`, http.StatusInternalServerError)
	})
	fuB := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		// The requests() count assertion below pins that this handler is
		// never reached; no t.* call here (a leaked loop must not log
		// after the test completed).
		http.Error(w, `{"error":"boom"}`, http.StatusInternalServerError)
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url(), "gateway-b": fuB.url()}, nil)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	req := chatReq(t, chatBodyShort).WithContext(ctx)
	done := make(chan *httptest.ResponseRecorder, 1)
	go func() { done <- env.do(t, req) }()

	select {
	case <-arrived: // the first attempt is in flight at gateway-a
	case <-time.After(5 * time.Second):
		t.Fatal("the first upstream attempt never arrived")
	}
	cancel()       // the client goes away mid-loop
	close(proceed) // let the in-flight attempt finish

	w := waitForDone(t, done)
	expectV1Error(t, w, http.StatusBadGateway, "upstream_error")
	if fuB.requests() != 0 {
		t.Fatalf("gateway-b received %d request(s) after the cancel, want 0", fuB.requests())
	}
	rows := waitForRows(t, env.dbPath, 1)
	row := rows[0]
	if row.Status != 502 || !strings.Contains(row.Error, "canceled") {
		t.Fatalf("row = status %d error %q, want 502 with a cancellation note", row.Status, row.Error)
	}
}

// TestChatExplicitModelSingleAttempt pins the explicit-model path of the
// bounded loop: an explicit model is a single attempt (nextVariant ends
// the request on its first failure), so the cap and the context check
// must not change it — exactly one upstream call, then 502.
func TestChatExplicitModelSingleAttempt(t *testing.T) {
	cfg := testConfig()
	env := newTestEnv(t, cfg)
	fail := func(w http.ResponseWriter, r *http.Request) {
		http.Error(w, `{"error":"boom"}`, http.StatusInternalServerError)
	}
	fuA := newFakeUpstream(t, nil, fail)
	fuB := newFakeUpstream(t, nil, fail)
	env.wire(t, map[string]string{"gateway-a": fuA.url(), "gateway-b": fuB.url()}, nil)

	req := chatReq(t, `{"model":"gateway-a/model-pro","messages":[{"role":"user","content":"hi"}]}`)
	w := env.do(t, req)
	expectV1Error(t, w, http.StatusBadGateway, "upstream_error")
	if fuA.requests() != 1 || fuB.requests() != 0 {
		t.Fatalf("upstream calls a=%d b=%d, want 1/0 (the explicit single attempt)", fuA.requests(), fuB.requests())
	}
}

// TestLineForwarderWriteTailStripsToolCalls covers registry N82: the
// truncated SSE tail flushed at the end of a stream must pass through
// the same rewriteStrip guard as complete lines. A stripped tool call
// in the tail is removed; an incomplete array copies through unchanged
// (rewriteStrip is truncation-safe).
func TestLineForwarderWriteTailStripsToolCalls(t *testing.T) {
	st := &streamScan{stripped: map[int]bool{0: true}}

	t.Run("complete tool call in truncated tail is stripped", func(t *testing.T) {
		tail := []byte(`data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"shell","arguments":"{}"}}]}}]}`)
		var out bytes.Buffer
		f := &lineForwarder{w: &out, st: st}
		f.writeTail(tail)
		if bytes.Contains(out.Bytes(), []byte(`"id":"call_1"`)) {
			t.Fatalf("stripped tool call leaked through writeTail: %s", out.String())
		}
		want := rewriteStrip(tail, st.stripped)
		if !bytes.Equal(out.Bytes(), want) {
			t.Fatalf("writeTail = %s, want %s", out.String(), want)
		}
	})

	t.Run("incomplete array in truncated tail copies through unchanged", func(t *testing.T) {
		tail := []byte(`data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1"`)
		var out bytes.Buffer
		f := &lineForwarder{w: &out, st: st}
		f.writeTail(tail)
		if !bytes.Equal(out.Bytes(), tail) {
			t.Fatalf("incomplete tail rewritten: got %q, want %q", out.String(), tail)
		}
	})
}
