// bench_test.go — the hot-path benchmarks of §15.6 / §17.7 step 7:
// chunk transit, the field scanner, the session hash, the tool-call
// assembly and the journal hand-off. Run with -benchmem: the per-chunk
// paths target zero allocations in the steady state (the pooled buffers
// are warmed before the timer starts); the per-request paths (session
// hash, journal hand-off) report their honest cost.

package proxy

import (
	"database/sql"
	"io"
	"net/http"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"llm-hub/internal/router"
	"llm-hub/internal/usage"
)

// discardSink drops the scanned lines: the scanner benches measure the
// walk, not the socket.
type discardSink struct{}

func (discardSink) writeLine([]byte) {}
func (discardSink) writeTail([]byte) {}

// BenchmarkChunkTransit measures the full per-chunk hot path (§6.5):
// one SSE frame through the pooled scanner, the verdict-free walk and
// the line forwarder. Steady state: zero allocations per chunk.
func BenchmarkChunkTransit(b *testing.B) {
	st := getStreamScan()
	st.reset(nil, 40)
	fw := &lineForwarder{w: io.Discard, st: st}
	chunk := []byte(sseFrame(contentChunk("The quick brown fox jumps over the lazy dog")))
	st.feed(chunk, fw) // warm the pooled buffers
	st.reset(nil, 40)

	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		st.feed(chunk, fw)
	}
	b.StopTimer()
	putStreamScan(st)
}

// BenchmarkScanner measures the line-splitting + field walk on one read
// burst carrying 32 complete SSE frames (the TCP coalescing case).
// Steady state: zero allocations per chunk.
func BenchmarkScanner(b *testing.B) {
	st := getStreamScan()
	st.reset(nil, 40)
	var burst strings.Builder
	for i := 0; i < 32; i++ {
		burst.WriteString(sseFrame(contentChunk("The quick brown fox jumps over the lazy dog")))
	}
	chunk := []byte(burst.String())
	st.feed(chunk, discardSink{}) // warm the buffers
	st.reset(nil, 40)

	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		st.feed(chunk, discardSink{})
	}
	b.StopTimer()
	putStreamScan(st)
}

// BenchmarkLiveRateChunkTransit measures the per-chunk hot path WITH
// the live token-rate hook (owner semantics 2026-12-31, calibration
// SPEED-CAL): the scanner walk plus the per-chunk estimate delta, the
// add-time calibration multiply (the coefficient is read ONCE at
// stream start into a local fixed-point value — the exact shape of the
// streamSSE contribution) and ONE atomic add on the shared per-model
// counter. Steady state: zero allocations per chunk.
func BenchmarkLiveRateChunkTransit(b *testing.B) {
	lr := usage.NewLiveRate()
	// The stream-start read (once per stream): counter + coefficient.
	rate, rateCoeff := lr.StreamCounter("gateway-a/model-pro")
	var rateLast int64
	st := getStreamScan()
	st.reset(nil, 40)
	fw := &lineForwarder{w: io.Discard, st: st}
	chunk := []byte(sseFrame(contentChunk("The quick brown fox jumps over the lazy dog")))
	st.feed(chunk, fw) // warm the pooled buffers
	st.reset(nil, 40)

	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		st.feed(chunk, fw)
		// The streamSSE hook: monotonic estimate delta, calibrated at
		// ADD time (fixed point ×1000), + one atomic add.
		est := (st.contentChars + st.argsChars) / 4
		est = est * rateCoeff / 1000
		if d := est - rateLast; d > 0 {
			rate.Add(d)
			rateLast = est
		}
	}
	b.StopTimer()
	putStreamScan(st)
}

// BenchmarkSessionHash measures the per-request session-key computation
// (§7.1) the proxy runs once per chat request: the header branch of the
// router chain (normalize + SHA-256 + hex).
func BenchmarkSessionHash(b *testing.B) {
	cfg := testConfig()
	src := &fakeSource{cfg: cfg}
	r := router.New(src, &fakeBudgets{exhausted: map[string]bool{}}, &recPub{})
	hdr := http.Header{}
	hdr.Set("X-Session-Id", "bench-session-42")
	msgs := []router.DialogMessage{
		{Role: "system", Text: "You are a helpful assistant."},
		{Role: "user", Text: "hello hub"},
	}

	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		_ = r.SessionKey("smart", hdr, "", msgs)
	}
}

// BenchmarkToolCallAssembly measures the cross-chunk tool-call assembly
// (§6.4): five chunks (index+id, name, three argument fragments) through
// one pooled stream state. The slots are reused across streams, so the
// steady state allocates only the assembled name/id strings.
func BenchmarkToolCallAssembly(b *testing.B) {
	st := getStreamScan()
	chunks := [][]byte{
		[]byte(sseFrame(toolChunk(0, "call_1", "", ""))),
		[]byte(sseFrame(toolChunk(0, "", "get_weather", ""))),
		[]byte(sseFrame(toolChunk(0, "", "", "part"))),
		[]byte(sseFrame(toolChunk(0, "", "", "one_"))),
		[]byte(sseFrame(toolChunk(0, "", "", "args"))),
	}
	for _, c := range chunks { // warm the slot capacities
		st.feed(c, discardSink{})
	}

	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		st.reset(nil, 40)
		for _, c := range chunks {
			st.feed(c, discardSink{})
		}
	}
	b.StopTimer()
	putStreamScan(st)
}

// BenchmarkJournalHandoff measures the request-path journal cost (§6.5,
// §9.1): the Record hand-off plus the SQLite transaction the async
// worker runs for the burst, amortized per record (the worker is polled
// until it caught up, so nothing is dropped and the write cost is real).
func BenchmarkJournalHandoff(b *testing.B) {
	dbPath := filepath.Join(b.TempDir(), "usage.db")
	j, err := usage.Open(dbPath, nil)
	if err != nil {
		b.Fatalf("usage.Open: %v", err)
	}
	b.Cleanup(func() { _ = j.Close() })
	// A second connection counts the committed rows (the journal worker
	// writes through its own).
	db, err := sql.Open("sqlite", "file:"+dbPath+"?_pragma=busy_timeout(5000)")
	if err != nil {
		b.Fatalf("open counter db: %v", err)
	}
	b.Cleanup(func() { _ = db.Close() })

	rec := usage.Record{
		TS:               1700000000,
		Gateway:          "gateway-a",
		Model:            "model-pro",
		Alias:            "smart",
		Source:           "real",
		Status:           200,
		PromptTokens:     120,
		CompletionTokens: 45,
		TTFTMs:           12.5,
		TotalMs:          840.2,
		TokS:             53.6,
		ToolCalls:        []string{"get_weather", "get_time"},
	}
	const burst = 64
	done := 0

	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		for k := 0; k < burst; k++ {
			j.Record(rec)
		}
		done += burst
		// Wait until the worker flushed this burst.
		deadline := time.Now().Add(10 * time.Second)
		for {
			var n int64
			qerr := db.QueryRow("SELECT COUNT(*) FROM requests").Scan(&n)
			if qerr == nil && n >= int64(done) {
				break
			}
			if time.Now().After(deadline) {
				b.Fatalf("journal worker did not catch up (%d/%d, err %v)", n, done, qerr)
			}
			time.Sleep(time.Millisecond)
		}
	}
}
