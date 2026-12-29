// handler.go — the /v1 endpoint router and the handler dependencies
// (plan §6.1, Appendix A A.6): ServeHTTP routes /v1/models and
// /v1/chat/completions; everything else answers the B.20 envelope.
//
// Authentication is NOT done here: the api-layer middleware (batch 3A,
// §10.1) verifies the proxy/admin tokens and stores the resolved
// identity on the request context; the proxy reads it with
// auth.IdentityFrom (the class token drives the /v1/models filter and
// the agent-class resolution).

package proxy

import (
	"encoding/json"
	"net/http"
	"sync/atomic"

	"llm-hub/internal/config"
	"llm-hub/internal/events"
	"llm-hub/internal/router"
	"llm-hub/internal/upstream"
	"llm-hub/internal/usage"
)

const (
	pathModels = "/v1/models"
	pathChat   = "/v1/chat/completions"

	// defaultMaxConcurrent mirrors the §5.2 default of
	// max_concurrent_requests for a non-positive configured value.
	defaultMaxConcurrent = 256

	// sessionMaskLen is the masked session-key prefix length written to
	// the journal (§7.2: the router keeps 8-hex masked prefixes; the
	// router does not export its mask helper, so the proxy applies the
	// same rule to the key it receives).
	sessionMaskLen = 8
)

// Deps are the injected collaborators of the handler (Appendix A A.6).
// Cfg, Router and Clients must be non-nil (the composition root always
// injects them); Discovery, Journal and Pub may be nil — the affected
// feature degrades silently (no discovery cache → gateway models stay
// unlisted; no journal → no records; no publisher → no live events).
type Deps struct {
	Cfg       config.Source
	Router    *router.Router
	Clients   *upstream.Manager
	Discovery *upstream.Discovery
	Journal   *usage.Journal
	Pub       events.Publisher
}

// errorBody is the /v1/* rejection envelope (Appendix B B.20).
type errorBody struct {
	Error   string `json:"error"`
	Message string `json:"message"`
}

// Handler serves the /v1 endpoints. Construct with New; the composition
// root mounts it behind the §10.1 scope middleware (batch 3A).
type Handler struct {
	deps Deps

	// inflight is the global request semaphore (§6.5,
	// limits.max_concurrent_requests): a CAS counter, no mutex, read
	// fresh from the config snapshot on every acquire so a reload takes
	// effect immediately.
	inflight atomic.Int64

	overhead *overheadTracker
	sessTool *sessionToolLimits
}

// New constructs the Handler from its dependencies.
func New(deps Deps) *Handler {
	return &Handler{
		deps:     deps,
		overhead: newOverheadTracker(overheadWindowSamples),
		sessTool: newSessionToolLimits(),
	}
}

// ServeHTTP routes /v1/models and /v1/chat/completions (§6.1). Any
// other path answers 404 not_found; a known path with the wrong method
// answers 405 method_not_allowed.
func (h *Handler) ServeHTTP(w http.ResponseWriter, req *http.Request) {
	switch req.URL.Path {
	case pathModels:
		if req.Method != http.MethodGet {
			writeV1Error(w, http.StatusMethodNotAllowed, "method_not_allowed",
				"only GET is allowed on /v1/models")
			return
		}
		h.serveModels(w, req)
	case pathChat:
		if req.Method != http.MethodPost {
			writeV1Error(w, http.StatusMethodNotAllowed, "method_not_allowed",
				"only POST is allowed on /v1/chat/completions")
			return
		}
		h.serveChat(w, req)
	default:
		writeV1Error(w, http.StatusNotFound, "not_found", "unknown API path")
	}
}

// Overhead reports the p50/p99 hub overhead (§6.5); implements
// api.ProxySource.
func (h *Handler) Overhead() Overhead { return h.overhead.percentiles() }

// acquire takes one slot of the global request semaphore; it reports
// false when max_concurrent_requests is already reached (§6.1: the
// caller answers 429 saturated — an honest refusal, no queue).
func (h *Handler) acquire() bool {
	limit := int64(defaultMaxConcurrent)
	if snap := h.deps.Cfg.Snapshot(); snap != nil && snap.MaxConcurrentRequests > 0 {
		limit = int64(snap.MaxConcurrentRequests)
	}
	for {
		cur := h.inflight.Load()
		if cur >= limit {
			return false
		}
		if h.inflight.CompareAndSwap(cur, cur+1) {
			return true
		}
	}
}

// release gives one semaphore slot back.
func (h *Handler) release() { h.inflight.Add(-1) }

// writeV1Error writes one B.20 rejection envelope.
func writeV1Error(w http.ResponseWriter, status int, code, message string) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(errorBody{Error: code, Message: message})
}

// writeV1JSON writes one 200 JSON body.
func writeV1JSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

// writeRetryAfter sets the Retry-After header of a saturated refusal
// (§7.3 step 7: always 1 second).
func writeRetryAfter(w http.ResponseWriter) {
	w.Header().Set("Retry-After", "1")
}

// maskSessionKey applies the §7.2 masked-prefix rule to a session key:
// the first 8 hex characters (the keys are 64-char hex digests). An
// empty key masks to "" (no session).
func maskSessionKey(key string) string {
	if len(key) <= sessionMaskLen {
		return key
	}
	return key[:sessionMaskLen]
}
