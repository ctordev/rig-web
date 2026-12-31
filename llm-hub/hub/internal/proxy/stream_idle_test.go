// stream_idle_test.go — the stream inactivity timeout (owner directive
// 2026-12-31): the hub cuts an upstream stream when NO chunks arrive
// for limits.stream_idle_timeout_s; every received chunk RESETS the
// timer. The gateway timeout_s stays the outer cap — both apply. Every
// upstream is a fake (httptest); no test touches a live gateway.

package proxy

import (
	"fmt"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"
)

// stallSSE serves the given SSE frames, then goes silent: it holds
// until the client hangs up (r.Context) or hold expires, so the fake
// never outlives the test (httptest.Server.Close waits for handlers).
func stallSSE(frames []string, hold time.Duration) func(w http.ResponseWriter, r *http.Request) {
	return func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		w.WriteHeader(http.StatusOK)
		for _, f := range frames {
			_, _ = io.WriteString(w, f)
		}
		if fl, ok := w.(http.Flusher); ok {
			fl.Flush()
		}
		select {
		case <-r.Context().Done():
		case <-time.After(hold):
		}
	}
}

// TestStreamIdleCutsSilentStream: the upstream sends two chunks and
// then goes silent — the stream is cut ≈ idle after the last chunk (the
// watchdog tick quantizes it to at most idle/2 more) and the journal
// records the idle text.
func TestStreamIdleCutsSilentStream(t *testing.T) {
	cfg := testConfig()
	cfg.Limits.StreamIdleTimeoutS = 0.3
	cfg.Gateways[0].TimeoutS = 60 // the total cap must NOT be the cutter
	env := newTestEnv(t, cfg)
	fuA := newFakeUpstream(t, nil, stallSSE([]string{
		sseFrame(contentChunk("one")), sseFrame(contentChunk("two")),
	}, 10*time.Second))
	fuB := newFakeUpstream(t, nil, func(w http.ResponseWriter, _ *http.Request) {
		t.Error("gateway-b must not be reached: no failover after the first token")
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url(), "gateway-b": fuB.url()}, nil)

	start := time.Now()
	w := env.do(t, chatReq(t, chatBodyShort))
	elapsed := time.Since(start)
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d (body %q)", w.Code, w.Body.String())
	}
	if body := w.Body.String(); !strings.Contains(body, "one") || !strings.Contains(body, "two") {
		t.Fatalf("the chunks before the stall must reach the client: %q", body)
	}
	// The cut lands within idle + one watchdog tick of the last chunk;
	// generous bounds keep the test honest but stable on loaded hosts.
	if elapsed > 3*time.Second {
		t.Fatalf("stream cut took %v, want ≈ idle (0.3s) + tick", elapsed)
	}
	if elapsed < 250*time.Millisecond {
		t.Fatalf("stream cut after %v — earlier than the idle budget allows", elapsed)
	}
	rows := waitForRows(t, env.dbPath, 1)
	if !strings.Contains(rows[0].Error, "stream idle") {
		t.Fatalf("row error = %q, want the idle cut text", rows[0].Error)
	}
	if fuB.requests() != 0 {
		t.Fatalf("gateway-b requests = %d, want 0", fuB.requests())
	}
}

// TestStreamIdleTimerResetsPerChunk: the owner's core requirement —
// chunks arrive every < idle for a total duration > idle: the stream
// survives to completion (every movement resets the timer).
func TestStreamIdleTimerResetsPerChunk(t *testing.T) {
	cfg := testConfig()
	cfg.Limits.StreamIdleTimeoutS = 0.6
	cfg.Gateways[0].TimeoutS = 60
	env := newTestEnv(t, cfg)
	const chunks = 25 // 25 chunks at 100 ms spacing ≈ 2.5 s total > idle
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		w.WriteHeader(http.StatusOK)
		fl, _ := w.(http.Flusher)
		for i := 0; i < chunks; i++ {
			_, _ = io.WriteString(w, sseFrame(contentChunk(fmt.Sprintf("part %d", i))))
			if fl != nil {
				fl.Flush()
			}
			if i < chunks-1 {
				time.Sleep(100 * time.Millisecond)
			}
		}
		_, _ = io.WriteString(w, sseFrame(usageChunk(4, 2, 0)))
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
		if fl != nil {
			fl.Flush()
		}
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url()}, nil)

	start := time.Now()
	w := env.do(t, chatReq(t, chatBodyShort))
	elapsed := time.Since(start)
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d (body %q)", w.Code, w.Body.String())
	}
	body := w.Body.String()
	for i := 0; i < chunks; i++ {
		if !strings.Contains(body, fmt.Sprintf("part %d", i)) {
			t.Fatalf("chunk %d missing after %v: the stream was cut despite "+
				"the movement (body %q)", i, elapsed, body)
		}
	}
	if elapsed < 2*time.Second {
		t.Fatalf("stream ended after %v — it must have survived the full drip", elapsed)
	}
	rows := waitForRows(t, env.dbPath, 1)
	if rows[0].Error != "" {
		t.Fatalf("row error = %q, want clean completion", rows[0].Error)
	}
}

// TestStreamTotalTimeoutStillCuts: the total timeout_s stays the outer
// cap — a stream silent long past a LARGE idle is cut by the TOTAL
// timeout, and the journal keeps the interruption text (not the idle
// one): the two cuts must remain distinguishable.
func TestStreamTotalTimeoutStillCuts(t *testing.T) {
	cfg := testConfig()
	cfg.Limits.StreamIdleTimeoutS = 60 // large: the idle check must not fire first
	cfg.Gateways[0].TimeoutS = 0.6     // tiny: the total cap cuts
	env := newTestEnv(t, cfg)
	fuA := newFakeUpstream(t, nil, stallSSE([]string{sseFrame(contentChunk("one"))}, 10*time.Second))
	env.wire(t, map[string]string{"gateway-a": fuA.url()}, nil)

	start := time.Now()
	w := env.do(t, chatReq(t, chatBodyShort))
	elapsed := time.Since(start)
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d (body %q)", w.Code, w.Body.String())
	}
	if elapsed > 3*time.Second {
		t.Fatalf("cut took %v, want ≈ the 0.6 s total cap", elapsed)
	}
	rows := waitForRows(t, env.dbPath, 1)
	if strings.Contains(rows[0].Error, "stream idle") {
		t.Fatalf("row error = %q: the idle text must not appear when the total cap cuts", rows[0].Error)
	}
	if !strings.Contains(rows[0].Error, "stream interrupted") {
		t.Fatalf("row error = %q, want the interruption text", rows[0].Error)
	}
}

// TestStreamIdleDisabledByZero: stream_idle_timeout_s = 0 disables the
// idle check — a stall that any positive idle would cut survives; only
// the total cap applies (generous here: the stream completes).
func TestStreamIdleDisabledByZero(t *testing.T) {
	cfg := testConfig()
	cfg.Limits.StreamIdleTimeoutS = 0 // disabled
	cfg.Gateways[0].TimeoutS = 30
	env := newTestEnv(t, cfg)
	// The stall is 1.2 s: longer than any positive idle a fallback would
	// use, far below the total cap — the stream must complete.
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		w.WriteHeader(http.StatusOK)
		_, _ = io.WriteString(w, sseFrame(contentChunk("before the stall")))
		if fl, ok := w.(http.Flusher); ok {
			fl.Flush()
		}
		select {
		case <-r.Context().Done():
		case <-time.After(1200 * time.Millisecond):
		}
		_, _ = io.WriteString(w, sseFrame(contentChunk("after the stall")))
		_, _ = io.WriteString(w, sseFrame(finishChunk("stop")))
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url()}, nil)

	w := env.do(t, chatReq(t, chatBodyShort))
	body := w.Body.String()
	if !strings.Contains(body, "before the stall") || !strings.Contains(body, "after the stall") {
		t.Fatalf("the stream must survive the stall with idle disabled: %q", body)
	}
	rows := waitForRows(t, env.dbPath, 1)
	if rows[0].Error != "" {
		t.Fatalf("row error = %q, want clean completion", rows[0].Error)
	}
}

// TestStreamIdleCutsBufferedResponse: the idle check covers the
// buffered (non-SSE) path too — a silent body is cut and the read
// failure journals the idle text with a 502.
func TestStreamIdleCutsBufferedResponse(t *testing.T) {
	cfg := testConfig()
	cfg.Limits.StreamIdleTimeoutS = 0.3
	cfg.Gateways[0].TimeoutS = 60
	env := newTestEnv(t, cfg)
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusOK)
		_, _ = io.WriteString(w, `{"id":"x","choices":[{"message":{"content":"par`)
		if fl, ok := w.(http.Flusher); ok {
			fl.Flush()
		}
		select {
		case <-r.Context().Done():
		case <-time.After(10 * time.Second):
		}
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url()}, nil)

	body := strings.Replace(chatBodyShort, `"stream":true`, `"stream":false`, 1)
	w := env.do(t, chatReq(t, body))
	if w.Code != http.StatusBadGateway {
		t.Fatalf("status = %d (body %q)", w.Code, w.Body.String())
	}
	rows := waitForRows(t, env.dbPath, 1)
	if !strings.Contains(rows[0].Error, "stream idle") {
		t.Fatalf("row error = %q, want the idle cut text", rows[0].Error)
	}
	if rows[0].Status != http.StatusBadGateway {
		t.Fatalf("row status = %d, want 502", rows[0].Status)
	}
}

// TestStreamIdleCutsPreFirstTokenStall: a gateway that never sends a
// single byte is also "no movement": the attempt is cut before the
// first token and fails over like any transport failure. Both gateways
// are silent, so the chain ends on the idle cut and the journal keeps
// the idle text (failover_from proves the pre-first-token failover).
func TestStreamIdleCutsPreFirstTokenStall(t *testing.T) {
	cfg := testConfig()
	cfg.Limits.StreamIdleTimeoutS = 0.3
	cfg.Gateways[0].TimeoutS = 60
	env := newTestEnv(t, cfg)
	silent := func(w http.ResponseWriter, r *http.Request) {
		select {
		case <-r.Context().Done():
		case <-time.After(10 * time.Second):
		}
	}
	fuA := newFakeUpstream(t, nil, silent)
	fuB := newFakeUpstream(t, nil, silent)
	env.wire(t, map[string]string{"gateway-a": fuA.url(), "gateway-b": fuB.url()}, nil)

	w := env.do(t, chatReq(t, chatBodyShort))
	expectV1Error(t, w, http.StatusBadGateway, "upstream_error")
	rows := waitForRows(t, env.dbPath, 1)
	if rows[0].Status != http.StatusBadGateway {
		t.Fatalf("row status = %d, want 502", rows[0].Status)
	}
	if !strings.Contains(rows[0].Error, "stream idle") {
		t.Fatalf("row error = %q, want the idle cut text", rows[0].Error)
	}
	if rows[0].FailoverFrom != "gateway-a/model-pro" {
		t.Fatalf("failover_from = %q, want gateway-a/model-pro", rows[0].FailoverFrom)
	}
	if n := fuA.requests() + fuB.requests(); n < 2 || n > 2 {
		t.Fatalf("upstream attempts = %d (a=%d b=%d), want exactly 2 (the chain cap)",
			n, fuA.requests(), fuB.requests())
	}
}
