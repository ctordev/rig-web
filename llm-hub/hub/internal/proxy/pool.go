// pool.go — the hot-path pools and counters of §6.5: sync.Pool for the
// read buffers, the per-stream scan states and the JSON builders, and
// the atomic in-flight semaphore counter. There is NO mutex on the
// per-chunk path: the scanner runs lock-free per request (its state is
// request-local), and the only locks anywhere near the request path are
// the once-per-request ones (the config manager, the router decision,
// the session tool-limit map — the same precedent the router sets:
// per-request state may lock, per-chunk state may not).

package proxy

import (
	"bytes"
	"sync"
)

const (
	// readBufSize is the size of the pooled upstream read buffers: big
	// enough for a burst of small SSE chunks per Read, small enough to
	// keep the pool footprint low (~100 parallel streams ≈ 3 MiB).
	readBufSize = 32 * 1024

	// defaultMaxBodyBytes mirrors the §5.2 default of
	// limits.max_body_bytes; a non-positive configured value falls
	// back to it so the endpoint is never unbounded.
	defaultMaxBodyBytes = 10 * 1024 * 1024 // 10 MiB

	// defaultStreamMaxBytes mirrors the §5.2 default of
	// limits.stream_max_bytes.
	defaultStreamMaxBytes = 256 * 1024 * 1024 // 256 MiB

	// overheadWindowSamples is the rolling window size of the overhead
	// percentiles (§6.5): the last 1024 samples.
	overheadWindowSamples = 1024
)

// readBuf is one pooled upstream read buffer. The pointer wrapper keeps
// sync.Pool from boxing the slice header on every Get.
type readBuf struct{ b []byte }

var (
	// bufPool supplies the upstream chunk read buffers.
	bufPool = sync.Pool{
		New: func() any { return &readBuf{b: make([]byte, readBufSize)} },
	}
	// scanPool supplies the per-stream scan states (the SSE scanner of
	// §17.7 step 3 plus its tool-call assembly).
	scanPool = sync.Pool{
		New: func() any { return &streamScan{} },
	}
	// jsonBufPool supplies the small JSON builders (the tool-policy
	// stream notes, the strip rewrites, the body rebuild): pooled so a
	// request never allocates a fresh builder for them.
	jsonBufPool = sync.Pool{
		New: func() any { return bytes.NewBuffer(make([]byte, 0, 4096)) },
	}
)

func getReadBuf() *readBuf { return bufPool.Get().(*readBuf) }

func putReadBuf(p *readBuf) { bufPool.Put(p) }

func getStreamScan() *streamScan { return scanPool.Get().(*streamScan) }

func putStreamScan(p *streamScan) {
	// Drop the request references so a pooled state never keeps the
	// inspector (and its collaborators) alive between requests.
	p.insp = nil
	p.stripped = nil
	scanPool.Put(p)
}

func getJSONBuf() *bytes.Buffer  { return jsonBufPool.Get().(*bytes.Buffer) }
func putJSONBuf(p *bytes.Buffer) { p.Reset(); jsonBufPool.Put(p) }

// The atomic counters of the handler (§6.5): the global request
// semaphore lives in Handler.inflight (CAS-based, no mutex); the
// overhead tracker keeps its own small lock (once per completed
// attempt, never per chunk).
