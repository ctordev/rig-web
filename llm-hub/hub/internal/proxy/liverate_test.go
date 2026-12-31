// liverate_test.go — the live token-rate hook of the SSE chunk loop
// (owner semantics 2026-12-31, calibration SPEED-CAL): the per-chunk
// estimate feeds the journal registry; after the stream the counter
// equals the estimated completion tokens
// ((contentChars+argsChars+reasoningChars)/4). The first two
// tests run with the idle watchdog ACTIVE: the registry hook and the
// IDLE guard's per-chunk note coexist in the same read loop. The
// calibration tests stream through a hermetic fake SSE gateway with a
// final usage chunk reporting the true token count: the coefficient
// seeds from the first completion, the per-chunk adds are scaled at ADD
// time, and the published rates converge on the engine truth. Every
// upstream is a fake (httptest); no test touches a live gateway.

package proxy

import (
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"llm-hub/internal/events"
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
	// No usage in the body → no calibration sample: the coefficient
	// stays at the default (the estimate-only buffered path trains
	// nothing; TestBufferedStreamCalibratesCoefficient covers the
	// usage branch).
	if _, coeff := env.journal.LiveRate().StreamCounter("gateway-a/model-pro"); coeff != 1000 {
		t.Errorf("coefficient = %d, want 1000 (no usage → no sample)", coeff)
	}
	// The buffered completion still journals (28 chars → estimate 7).
	rows := waitForRows(t, env.dbPath, 1)
	if rows[0].CompletionTokens != 7 {
		t.Errorf("row completion = %d, want 7 (buffered estimate unchanged)", rows[0].CompletionTokens)
	}
}

// TestSSEStreamCalibratesFromUsageChunk: the first completed request
// whose upstream reported usage seeds the per-key coefficient
// (SPEED-CAL). Each of the 10 logical chunks carries 40 content chars
// and 40 reasoning_content chars, so the combined estimate base is 200.
// The final usage chunk reports 360 true tokens (reasoning included),
// so the coefficient seeds at 1800 (1.8). Stream 1's own adds used the
// default 1.0 (the coefficient is read at STREAM START — no sample
// existed yet). Stream 2 reads the seeded coefficient at its start: its
// adds are scaled at ADD time over the combined estimate (the counter
// grows by 360, not the raw 200).
func TestSSEStreamCalibratesFromUsageChunk(t *testing.T) {
	cfg := testConfig()
	env := newTestEnv(t, cfg)
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		w.WriteHeader(http.StatusOK)
		fl, _ := w.(http.Flusher)
		for i := 0; i < 10; i++ {
			_, _ = io.WriteString(w, sseFrame(contentChunk(strings.Repeat("a", 40))))
			_, _ = io.WriteString(w, sseFrame(reasoningChunk("reasoning_content", strings.Repeat("r", 40))))
			if fl != nil {
				fl.Flush()
			}
		}
		_, _ = io.WriteString(w, sseFrame(usageWithReasoningChunk(600, 360, 180)))
		_, _ = io.WriteString(w, sseFrame(finishChunk("stop")))
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
		if fl != nil {
			fl.Flush()
		}
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url()}, nil)

	// Stream 1: coefficient 1.0 at stream start (no sample yet) — the
	// counter grows by the raw combined estimate; the completion seeds
	// 1800.
	w := env.do(t, chatReq(t, chatBodyShort))
	if w.Code != http.StatusOK {
		t.Fatalf("stream 1 status = %d (body %q)", w.Code, w.Body.String())
	}
	if got := env.journal.LiveRate().Counter("gateway-a/model-pro").Load(); got != 200 {
		t.Errorf("counter after stream 1 = %d, want 200 (raw combined estimate: no sample existed at its start)", got)
	}
	if _, coeff := env.journal.LiveRate().StreamCounter("gateway-a/model-pro"); coeff != 1800 {
		t.Fatalf("coefficient = %d, want 1800 (360 true / 200 combined base seeds the key)", coeff)
	}
	rows := waitForRows(t, env.dbPath, 1)
	if rows[0].CompletionTokens != 360 || rows[0].TokensEstimated != 0 {
		t.Errorf("row = %d tokens (estimated %d), want 360 true tokens (usage wins)", rows[0].CompletionTokens, rows[0].TokensEstimated)
	}

	// Stream 2: the stream-start read hands the seeded coefficient
	// (1800) to the chunk loop: the combined adds are calibrated.
	w = env.do(t, chatReq(t, chatBodyShort))
	if w.Code != http.StatusOK {
		t.Fatalf("stream 2 status = %d (body %q)", w.Code, w.Body.String())
	}
	if got := env.journal.LiveRate().Counter("gateway-a/model-pro").Load(); got != 560 {
		t.Errorf("counter after stream 2 = %d, want 560 (200 raw + 360 calibrated)", got)
	}
	// The same-ratio sample keeps the coefficient (EMA of 1.8 toward
	// 1.8 stays 1.8).
	if _, coeff := env.journal.LiveRate().StreamCounter("gateway-a/model-pro"); coeff != 1800 {
		t.Errorf("coefficient = %d, want 1800 (the EMA of equal samples holds)", coeff)
	}
}

// pointRecorder records the points the ring sampler publishes with
// their arrival times: the convergence test asserts the published
// rates against the stream's true rate over the publish ticks.
type pointRecorder struct {
	mu  sync.Mutex
	pts []events.Point
	at  []time.Time
}

func (p *pointRecorder) Point(pt events.Point) {
	p.mu.Lock()
	p.pts = append(p.pts, pt)
	p.at = append(p.at, time.Now())
	p.mu.Unlock()
}

func (p *pointRecorder) Status(events.StatusEvent)     {}
func (p *pointRecorder) Switch(events.SwitchEvent)     {}
func (p *pointRecorder) ToolCall(events.ToolCallEvent) {}

// modelTokSAgg returns the tok_s_agg of one model of a recorded point.
func modelTokSAgg(pt events.Point, id string) (float64, bool) {
	for _, m := range pt.Models {
		if m.ID == id {
			return m.TokSAgg, true
		}
	}
	return 0, false
}

// TestSSEStreamPublishedRateConverges: the hermetic end-to-end shape
// of the owner complaint about incorrect tok/s (SPEED-CAL). A fake SSE
// gateway streams chunks of 40 content chars plus 20 reasoning chars at
// a known pace and reports the true token count in the final usage
// chunk. Stream 1 (unpaced) completes first and seeds the per-key
// coefficient at 1.8 (270 true over the 150-token combined base).
// Stream 2 streams 150 chunks (base estimate 2250) at a 20 ms pace —
// 3.0 s — while the REAL ring sampler publishes at its default 500 ms
// cadence; its usage chunk reports 4050 true tokens (ratio 1.8 → true
// rate 1350 tok/s). The calibrated adds are 27 tokens per chunk —
// exactly the engine truth — so the published model rates of the steady
// phase converge within ±15% of the true rate over ≥3 publish ticks. An
// uncalibrated stream would publish ≈500 tok/s (content-only rate),
// 63% below the truth.
func TestSSEStreamPublishedRateConverges(t *testing.T) {
	cfg := testConfig()
	env := newTestEnv(t, cfg)
	const (
		chunkChars          = 40                    // content chars per chunk
		reasoningChunkChars = 20                    // reasoning chars per chunk (combined base 15)
		pace                = 20 * time.Millisecond // the known chunk pace of stream 2
		nChunks             = 150                   // stream 2 chunk count (3.0 s at the pace)
		trueToks2           = 4050                  // stream 2 usage: 2250 base × 1.8
		trueRate            = 1350.0                // 4050 tokens / 3.0 s
	)
	var reqNo int32
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, _ *http.Request) {
		n := atomic.AddInt32(&reqNo, 1)
		w.Header().Set("Content-Type", "text/event-stream")
		w.WriteHeader(http.StatusOK)
		fl, _ := w.(http.Flusher)
		chunks, trueToks := 10, int64(270) // stream 1: unpaced warm-up
		if n >= 2 {
			chunks, trueToks = nChunks, trueToks2 // stream 2: paced measurement
		}
		for i := 0; i < chunks; i++ {
			if n >= 2 {
				time.Sleep(pace) // the known pace
			}
			_, _ = io.WriteString(w, sseFrame(contentChunk(strings.Repeat("a", chunkChars))))
			_, _ = io.WriteString(w, sseFrame(reasoningChunk("reasoning_content", strings.Repeat("r", reasoningChunkChars))))
			if fl != nil {
				fl.Flush()
			}
		}
		_, _ = io.WriteString(w, sseFrame(usageWithReasoningChunk(600, trueToks, trueToks/3)))
		_, _ = io.WriteString(w, sseFrame(finishChunk("stop")))
		_, _ = io.WriteString(w, "data: [DONE]\n\n")
		if fl != nil {
			fl.Flush()
		}
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url()}, nil)

	// The real ring sampler at its default cadences (500 ms live
	// publish, 2 s ring append): the ONLY consumer of the Δ/Δt windows.
	rec := &pointRecorder{}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	env.journal.StartSampler(ctx, env.router, rec)

	// Stream 1 (warm-up): completes and seeds the coefficient at 1.8.
	w := env.do(t, chatReq(t, chatBodyShort))
	if w.Code != http.StatusOK {
		t.Fatalf("stream 1 status = %d (body %q)", w.Code, w.Body.String())
	}
	if _, coeff := env.journal.LiveRate().StreamCounter("gateway-a/model-pro"); coeff != 1800 {
		t.Fatalf("coefficient after the first completion = %d, want 1800 (seeded)", coeff)
	}
	// Let the sampler consume the decay windows (Δ=0 reads) so stream
	// 2 starts from a settled window state.
	time.Sleep(600 * time.Millisecond)

	// Stream 2 (measurement): paced chunks while the sampler publishes.
	start := time.Now()
	resCh := make(chan *httptest.ResponseRecorder, 1)
	go func() {
		resCh <- env.do(t, chatReq(t, chatBodyShort))
	}()
	w2 := <-resCh
	if w2.Code != http.StatusOK {
		t.Fatalf("stream 2 status = %d (body %q)", w2.Code, w2.Body.String())
	}

	// The steady phase: publish ticks whose Δ/Δt window sits fully
	// inside the chunk flow — from 600 ms (past the stream-start
	// boundary window) to 2900 ms (before the stream tail).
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
		t.Errorf("published rate converged on the true rate in only %d of %d steady ticks (tolerance ±15%% of %.0f tok/s); the uncalibrated estimate would read ≈500", inTol, total, trueRate)
	}
	// The calibrated adds landed in the counter: 150 (stream 1, raw
	// combined base) + 4050 (stream 2, calibrated at ADD time).
	if got := env.journal.LiveRate().Counter("gateway-a/model-pro").Load(); got != 4200 {
		t.Errorf("counter = %d, want 4200 (150 raw + 4050 calibrated)", got)
	}
}

// TestBufferedStreamCalibratesCoefficient: the buffered (non-SSE) path
// emits nothing to the live registry during the stream, but its
// whole-body usage trains the per-key coefficient at completion
// (SPEED-CAL): 40 content chars → base estimate 10; the body usage
// reports 20 true completion tokens → sample 2.0 → the coefficient
// seeds at 2000 for the NEXT streams of the key.
func TestBufferedStreamCalibratesCoefficient(t *testing.T) {
	cfg := testConfig()
	env := newTestEnv(t, cfg)
	fuA := newFakeUpstream(t, nil, func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusOK)
		_, _ = io.WriteString(w, `{"id":"x","choices":[{"message":{"content":"`+strings.Repeat("a", 40)+`"}}],"usage":{"prompt_tokens":100,"completion_tokens":20}}`)
	})
	env.wire(t, map[string]string{"gateway-a": fuA.url()}, nil)

	body := strings.Replace(chatBodyShort, `"stream":true`, `"stream":false`, 1)
	w := env.do(t, chatReq(t, body))
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d (body %q)", w.Code, w.Body.String())
	}
	if got := env.journal.LiveRate().Counter("gateway-a/model-pro").Load(); got != 0 {
		t.Errorf("live counter = %d, want 0 (the buffered path contributes nothing during the stream)", got)
	}
	if _, coeff := env.journal.LiveRate().StreamCounter("gateway-a/model-pro"); coeff != 2000 {
		t.Errorf("coefficient = %d, want 2000 (buffered usage seeds: 20 true / 10 base)", coeff)
	}
	rows := waitForRows(t, env.dbPath, 1)
	if rows[0].CompletionTokens != 20 {
		t.Errorf("row completion = %d, want 20 (the whole-body usage is the truth)", rows[0].CompletionTokens)
	}
}
