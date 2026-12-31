// reasoning_rate_test.go — regression coverage for reasoning text in
// the live token-rate estimate. The engine counts reasoning tokens in
// usage.completion_tokens, so the scanner must count reasoning_content
// and reasoning delta characters alongside content and tool arguments.

package proxy

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"llm-hub/internal/usage"
)

// reasoningChunk renders one chat.completion.chunk carrying a reasoning
// delta under the given OpenAI-compatible field name.
func reasoningChunk(field, text string) string {
	v, _ := json.Marshal(text)
	return fmt.Sprintf(`{"object":"chat.completion.chunk","choices":[{"index":0,"delta":{%q:%s}}]}`, field, v)
}

// usageWithReasoningChunk renders the final usage chunk in the shape
// observed from the local rig: completion_tokens includes reasoning,
// with the reasoning subtotal in completion_tokens_details.
func usageWithReasoningChunk(prompt, completion, reasoning int64) string {
	return fmt.Sprintf(`{"object":"chat.completion.chunk","choices":[],"usage":{"prompt_tokens":%d,"completion_tokens":%d,"completion_tokens_details":{"reasoning_tokens":%d}}}`,
		prompt, completion, reasoning)
}

// TestScannerReasoningChars pins the scanner state used by both live
// estimate sites: reasoning_content and plain reasoning deltas accumulate
// separately from content and tool arguments, and reset clears them.
func TestScannerReasoningChars(t *testing.T) {
	st := newScan(t)
	sink := &recSink{}
	st.feed([]byte(sseFrame(reasoningChunk("reasoning_content", "abc"))+"\n"), sink)
	st.feed([]byte(sseFrame(reasoningChunk("reasoning", "de"))+"\n"), sink)
	st.feed([]byte(sseFrame(contentChunk("f"))+"\n"), sink)
	if st.reasoningChars != 5 || st.contentChars != 1 || st.argsChars != 0 {
		t.Fatalf("counters = reasoning/content/args %d/%d/%d, want 5/1/0",
			st.reasoningChars, st.contentChars, st.argsChars)
	}

	st.reset(nil, 0)
	if st.reasoningChars != 0 {
		t.Fatalf("reasoningChars after reset = %d, want 0", st.reasoningChars)
	}
}

// TestSSEStreamMixedReasoningToolCalibrationSeedsCoefficient proves that
// a combined content + reasoning + tool-argument stream produces a sample
// inside the calibration clamp and seeds the per-model coefficient.
func TestSSEStreamMixedReasoningToolCalibrationSeedsCoefficient(t *testing.T) {
	env := newTestEnv(t, testConfig())
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		w.WriteHeader(http.StatusOK)
		_, _ = io.WriteString(w, sseFrame(contentChunk("abcd")))                            // 4 content chars
		_, _ = io.WriteString(w, sseFrame(reasoningChunk("reasoning_content", "abcdefgh"))) // 8 reasoning chars
		_, _ = io.WriteString(w, sseFrame(toolChunk(0, "call_1", "get_weather", "ijkl")))   // 4 argument chars
		_, _ = io.WriteString(w, sseFrame(usageWithReasoningChunk(100, 8, 6)))
		_, _ = io.WriteString(w, sseFrame(finishChunk("stop")))
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url()}, nil)

	w := env.do(t, chatReq(t, chatBodyShort))
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d (body %q)", w.Code, w.Body.String())
	}
	// Combined base = (4 + 8 + 4) / 4 = 4; reported = 8; sample = 2.0.
	if got := env.journal.LiveRate().Counter("gateway-a/model-pro").Load(); got != 4 {
		t.Errorf("live counter = %d, want 4 (pre-calibration combined estimate)", got)
	}
	if _, coeff := env.journal.LiveRate().StreamCounter("gateway-a/model-pro"); coeff != 2000 {
		t.Errorf("coefficient = %d, want 2000 (mixed sample 8/4 seeds 2.0)", coeff)
	}
	rows := waitForRows(t, env.dbPath, 1)
	if rows[0].CompletionTokens != 8 || rows[0].TokensEstimated != 0 {
		t.Errorf("row = %d tokens (estimated %d), want 8 true tokens", rows[0].CompletionTokens, rows[0].TokensEstimated)
	}
}

// TestSSEStreamReasoningHeavyPublishedRateConverges is the regression
// pin for the owner-reported mismatch: three quarters of every chunk is
// reasoning_content, while final usage.completion_tokens includes it.
// The old content-only estimate produces a reported/estimated sample far
// above the [0.5, 4.0] clamp, never seeds the coefficient, and publishes
// a rate far below the engine truth. With reasoning characters included,
// the combined estimate seeds the same 1.8 coefficient and the calibrated
// ADD path converges on the true rate over at least three publish ticks.
func TestSSEStreamReasoningHeavyPublishedRateConverges(t *testing.T) {
	env := newTestEnv(t, testConfig())
	const (
		contentChars   = 20 // content characters per logical chunk
		reasoningChars = 60 // reasoning characters per logical chunk (75% of text)
		pace           = 20 * time.Millisecond
		nChunks        = 150
		trueRate       = 1800.0 // 5400 reported tokens / 3.0 s
	)
	var reqNo int32
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, _ *http.Request) {
		n := atomic.AddInt32(&reqNo, 1)
		w.Header().Set("Content-Type", "text/event-stream")
		w.WriteHeader(http.StatusOK)
		fl, _ := w.(http.Flusher)
		chunks, trueToks := 10, int64(360) // warm-up: base 200, ratio 1.8
		if n >= 2 {
			chunks, trueToks = nChunks, int64(5400) // base 3000, ratio 1.8
		}
		for i := 0; i < chunks; i++ {
			if n >= 2 {
				time.Sleep(pace)
			}
			_, _ = io.WriteString(w, sseFrame(contentChunk(strings.Repeat("a", contentChars))))
			_, _ = io.WriteString(w, sseFrame(reasoningChunk("reasoning_content", strings.Repeat("r", reasoningChars))))
			if fl != nil {
				fl.Flush()
			}
		}
		_, _ = io.WriteString(w, sseFrame(usageWithReasoningChunk(600, trueToks, trueToks*3/4)))
		_, _ = io.WriteString(w, sseFrame(finishChunk("stop")))
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
		if fl != nil {
			fl.Flush()
		}
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url()}, nil)

	rec := &pointRecorder{}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	env.journal.StartSampler(ctx, env.router, rec)

	// Warm-up completes and seeds coefficient 1.8 before measurement.
	w := env.do(t, chatReq(t, chatBodyShort))
	if w.Code != http.StatusOK {
		t.Fatalf("stream 1 status = %d (body %q)", w.Code, w.Body.String())
	}
	if _, coeff := env.journal.LiveRate().StreamCounter("gateway-a/model-pro"); coeff != 1800 {
		t.Fatalf("coefficient after warm-up = %d, want 1800 (360 true / 200 combined base)", coeff)
	}
	time.Sleep(600 * time.Millisecond)

	start := time.Now()
	resCh := make(chan *httptest.ResponseRecorder, 1)
	go func() {
		resCh <- env.do(t, chatReq(t, chatBodyShort))
	}()
	w2 := <-resCh
	if w2.Code != http.StatusOK {
		t.Fatalf("stream 2 status = %d (body %q)", w2.Code, w2.Body.String())
	}

	rec.mu.Lock()
	defer rec.mu.Unlock()
	inTol, total := 0, 0
	for i := range rec.at {
		off := rec.at[i].Sub(start)
		if off < 600*time.Millisecond || off > 2900*time.Millisecond {
			continue
		}
		total++
		rate, ok := modelTokSAgg(rec.pts[i], "gateway-a/model-pro")
		if !ok {
			continue
		}
		if rate > trueRate*0.85 && rate < trueRate*1.15 {
			inTol++
		} else {
			t.Logf("steady tick at +%v: published %.1f tok/s (true %.0f)", off, rate, trueRate)
		}
	}
	if total < 3 {
		t.Fatalf("only %d steady publish ticks in the measurement window; want >= 3", total)
	}
	if inTol < 3 {
		t.Errorf("reasoning-heavy published rate converged in only %d of %d steady ticks (tolerance ±15%% of %.0f tok/s)", inTol, total, trueRate)
	}
	// Stream 1 adds its raw combined base 200; stream 2 adds the
	// calibrated combined estimate 3000 * 1.8 = 5400.
	if got := env.journal.LiveRate().Counter("gateway-a/model-pro").Load(); got != 5600 {
		t.Errorf("counter = %d, want 5600 (200 raw + 5400 calibrated)", got)
	}
}

// BenchmarkLiveRateReasoningChunkTransit supplements the existing
// content-only hot-path benchmark with the reasoning delta shape and the
// combined estimate formula used by streamSSE. It pins 0 allocs/op for
// the added package-level key comparisons and arithmetic.
func BenchmarkLiveRateReasoningChunkTransit(b *testing.B) {
	lr := usage.NewLiveRate()
	rate, rateCoeff := lr.StreamCounter("gateway-a/model-pro")
	var rateLast int64
	st := getStreamScan()
	st.reset(nil, 40)
	fw := &lineForwarder{w: io.Discard, st: st}
	chunk := []byte(sseFrame(reasoningChunk("reasoning_content", "The quick brown fox jumps over the lazy dog")))
	st.feed(chunk, fw)
	st.reset(nil, 40)

	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		st.feed(chunk, fw)
		est := (st.contentChars + st.argsChars + st.reasoningChars) / 4
		est = est * rateCoeff / 1000
		if d := est - rateLast; d > 0 {
			rate.Add(d)
			rateLast = est
		}
	}
	b.StopTimer()
	putStreamScan(st)
}
