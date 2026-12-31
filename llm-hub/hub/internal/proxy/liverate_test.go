// liverate_test.go — the live token-rate hook of the SSE chunk loop
// (owner semantics 2026-12-31): the per-chunk estimate feeds the
// journal registry; after the stream the counter equals the estimated
// completion tokens ((contentChars+argsChars)/4 — the documented
// estimate rule of completionTokenCount). The first two tests run with
// the idle watchdog ACTIVE: the registry hook and the IDLE guard's
// per-chunk note coexist in the same read loop. Every upstream is a
// fake (httptest); no test touches a live gateway.

package proxy

import (
	"io"
	"net/http"
	"strings"
	"testing"
)

// TestSSEStreamFeedsLiveRateRegistry streams three 5-char content
// chunks (15 chars → estimate 15/4 = 3 tokens) through the handler with
// the idle guard active (StreamIdleTimeoutS > 0 wraps resp.Body): the
// registry counter equals the estimate, the same estimate reaches the
// journal row and the stream completes without an idle cut.
func TestSSEStreamFeedsLiveRateRegistry(t *testing.T) {
	cfg := testConfig()
	cfg.Limits.StreamIdleTimeoutS = 30 // the idle guard is ACTIVE
	env := newTestEnv(t, cfg)
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		w.WriteHeader(http.StatusOK)
		fl, _ := w.(http.Flusher)
		for _, text := range []string{"hello", "hello", "hello"} {
			_, _ = io.WriteString(w, sseFrame(contentChunk(text)))
			if fl != nil {
				fl.Flush()
			}
		}
		_, _ = io.WriteString(w, sseFrame(finishChunk("stop")))
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
		if fl != nil {
			fl.Flush()
		}
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url()}, nil)

	w := env.do(t, chatReq(t, chatBodyShort))
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d (body %q)", w.Code, w.Body.String())
	}
	const want = int64(15 / 4) // (contentChars+argsChars)/4 over 15 content chars
	if got := env.journal.LiveRate().Counter("gateway-a/model-pro").Load(); got != want {
		t.Errorf("live counter = %d, want %d (the estimate rule over 15 chars)", got, want)
	}
	// The same estimate rule feeds the journal row, and the idle guard
	// must not have fired (the chunks arrived well within the budget).
	rows := waitForRows(t, env.dbPath, 1)
	if rows[0].CompletionTokens != want {
		t.Errorf("row completion = %d, want %d", rows[0].CompletionTokens, want)
	}
	if rows[0].Error != "" {
		t.Errorf("row error = %q, want a clean completion (idle guard coexistence)", rows[0].Error)
	}
}

// TestSSEStreamFeedsLiveRateRegistryToolArgs mixes content chars and
// tool-argument fragments: both feed the estimate ((contentChars +
// argsChars)/4); the tool id/name do not. The idle guard stays
// disabled here — the hook works without the resp.Body wrapper too.
func TestSSEStreamFeedsLiveRateRegistryToolArgs(t *testing.T) {
	cfg := testConfig()
	cfg.Limits.StreamIdleTimeoutS = 0 // the wrapper stays off
	env := newTestEnv(t, cfg)
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		w.WriteHeader(http.StatusOK)
		_, _ = io.WriteString(w, sseFrame(contentChunk("abcdefgh"))) // 8 content chars
		_, _ = io.WriteString(w, sseFrame(toolChunk(0, "call_1", "get_weather", "")))
		_, _ = io.WriteString(w, sseFrame(toolChunk(0, "", "", "xyz"))) // 3 args chars
		_, _ = io.WriteString(w, sseFrame(toolChunk(0, "", "", "uvw"))) // 3 args chars
		_, _ = io.WriteString(w, sseFrame(finishChunk("stop")))
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url()}, nil)

	w := env.do(t, chatReq(t, chatBodyShort))
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d (body %q)", w.Code, w.Body.String())
	}
	const want = int64((8 + 3 + 3) / 4) // = 3
	if got := env.journal.LiveRate().Counter("gateway-a/model-pro").Load(); got != want {
		t.Errorf("live counter = %d, want %d ((contentChars+argsChars)/4 = 14/4)", got, want)
	}
}

// TestBufferedStreamNoLiveRate: the buffered (non-SSE) path has no
// incremental emission — it never enters the live registry (the
// completion tokens still reach the journal, which feeds the
// commit-driven fallback window).
func TestBufferedStreamNoLiveRate(t *testing.T) {
	cfg := testConfig()
	env := newTestEnv(t, cfg)
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusOK)
		_, _ = io.WriteString(w, `{"id":"x","choices":[{"message":{"content":"hello from the buffered path"}}]}`)
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url()}, nil)

	body := strings.Replace(chatBodyShort, `"stream":true`, `"stream":false`, 1)
	w := env.do(t, chatReq(t, body))
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d (body %q)", w.Code, w.Body.String())
	}
	if got := env.journal.LiveRate().Counter("gateway-a/model-pro").Load(); got != 0 {
		t.Errorf("live counter = %d, want 0 (the buffered path contributes nothing)", got)
	}
	// The buffered completion still journals (28 chars → estimate 7).
	rows := waitForRows(t, env.dbPath, 1)
	if rows[0].CompletionTokens != 7 {
		t.Errorf("row completion = %d, want 7 (buffered estimate unchanged)", rows[0].CompletionTokens)
	}
}
