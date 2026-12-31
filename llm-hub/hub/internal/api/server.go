// server.go — assembly point (plan §17.9 steps 1, 5): the Deps bundle
// exactly as A.12, the route tree, the wire DTO converters and the
// shared response/audit/diff helpers. The exported surface stays
// inside the A.12 fence: Deps, Server, NewServer, Handler, Mount,
// SessionJSONFrom, SwitchJSONFrom — plus the frozen types of types.go.

package api

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"sort"
	"strings"
	"sync"
	"time"

	"llm-hub/internal/auth"
	"llm-hub/internal/config"
	"llm-hub/internal/events"
	"llm-hub/internal/probes"
	"llm-hub/internal/relay"
	"llm-hub/internal/router"
	"llm-hub/internal/upstream"
	"llm-hub/internal/usage"
)

// Deps is the injected collaborator bundle (Appendix A A.12). Every
// field is required in production; the composition root always provides
// it. Handler() and Mount() register every route of §10.4 and §10.6.
type Deps struct {
	Cfg       config.Source
	Auth      *auth.Checker
	Sessions  *auth.Sessions
	Throttle  *auth.Throttle
	Router    *router.Router
	Usage     *usage.Journal
	Discovery *upstream.Discovery
	Probes    *probes.Scheduler
	Proxy     ProxySource
	V1        http.Handler // the proxy.Handler (/v1/*, §10.1 proxy scope)
	Relay     RelayStatusSource
	Hub       EventsHubs
	History   HistorySource
}

// configStore is the write side of the configuration the CRUD handlers
// need beyond config.Source: the file path for config.WriteAtomic and
// the immediate reload after a write (§5.5: "changes made through the
// REST API ... take effect immediately"). *config.Manager implements
// it; a source without it can serve reads but no mutation.
type configStore interface {
	Path() string
	Reload() error
}

// ctxKey is the unexported request-context key type of the api layer.
type ctxKey int

const (
	ctxKeyActor ctxKey = iota // the audit actor of the resolved credential
	ctxKeyIP                  // the resolved client IP (§10.1)
)

// Server holds the route tree and the collaborators.
type Server struct {
	deps Deps
	mux  *http.ServeMux
	// routes records every registered route pattern (filled by the
	// s.route / s.routeHandle helpers during register) —
	// TestRouteClassificationGuard walks it against the publicReads
	// auth-split table (scopes.go), so every registration must go
	// through those helpers.
	routes []string
	// writeMu serializes the config read-modify-write cycles so two
	// concurrent admins cannot lose each other's change.
	writeMu sync.Mutex
	// readLimiter is the per-IP rate limit of the public reads (audit
	// cycle 3, N129): the publicReads table opens the dashboard and
	// monitor reads anonymously, so successful public reads are counted
	// per source IP over a trailing window. Constructed by NewServer.
	readLimiter *publicReadsLimiter
	// runtimeMu/runtimeAt/runtimeCache cache the status runtime block
	// (ReadMemStats briefly stops the world) for runtimeCacheTTL
	// (audit cycle 3, N129); status.go owns the refresh.
	runtimeMu    sync.Mutex
	runtimeAt    time.Time
	runtimeCache statusRuntime
	// apkMu/apkMtime/apkSize/apkSum cache the monitor APK sha256/size
	// keyed on the file's (mtime, size) (audit cycle 3, N129): the
	// whole-APK hash runs only when the file changes; monitor.go owns
	// the refresh.
	apkMu    sync.Mutex
	apkMtime time.Time
	apkSize  int64
	apkSum   string
}

// route registers one pattern on the mux and records it in s.routes
// (the classification guard walks the recorded tree).
func (s *Server) route(mux *http.ServeMux, pattern string, h http.HandlerFunc) {
	s.routes = append(s.routes, pattern)
	mux.HandleFunc(pattern, h)
}

// routeHandle is route for the method-less registrations (the /v1
// proxy surface answers both "/v1" and "/v1/").
func (s *Server) routeHandle(mux *http.ServeMux, pattern string, h http.Handler) {
	s.routes = append(s.routes, pattern)
	mux.Handle(pattern, h)
}

// NewServer constructs the server and registers the route tree.
func NewServer(deps Deps) *Server {
	s := &Server{deps: deps, mux: http.NewServeMux()}
	s.readLimiter = newPublicReadsLimiter(publicReadsPerMinute)
	s.register(s.mux)
	return s
}

// Handler returns the route tree (/api, /v1, /debug/pprof) with the
// §10.1 auth pipeline already wrapped around every route — used by
// tests and by Mount.
func (s *Server) Handler() *http.ServeMux { return s.mux }

// Mount registers the route tree onto the composition root's mux
// (§17.9 step 9 / A.13 step 12).
func (s *Server) Mount(mux *http.ServeMux) { s.register(mux) }

// register lists every endpoint of §10.4, §10.5, §10.6 and §14.1.
// Every handler goes through s.wrap: the §10.1 pipeline (header strip,
// body cap, throttle, scope auth) runs before the route handler. The
// scope split is the owner decision 2026-12-30: the publicReads table
// (scopes.go) opens the dashboard and monitor reads without any
// credential; everything else keeps its previous scope (deny-by-
// default). Every registration goes through s.route/s.routeHandle so
// the classification guard sees the whole tree.
func (s *Server) register(mux *http.ServeMux) {
	// Web session endpoints (§10.2). Login is public inside the wrap
	// (the body carries the admin token); logout is admin scope.
	s.route(mux, "POST /api/login", s.wrap(s.handleLogin))
	s.route(mux, "POST /api/logout", s.wrap(s.handleLogout))

	// Gateways (§10.4, B.3): admin scope — configuration.
	s.route(mux, "GET /api/gateways", s.wrap(s.handleListGateways))
	s.route(mux, "POST /api/gateways", s.wrap(s.handleCreateGateway))
	s.route(mux, "PUT /api/gateways/{id}", s.wrap(s.handleUpdateGateway))
	s.route(mux, "DELETE /api/gateways/{id}", s.wrap(s.handleDeleteGateway))
	s.route(mux, "POST /api/gateways/{id}/test", s.wrap(s.handleTestGateway))

	// Aliases (§10.4, B.4): admin scope — configuration.
	s.route(mux, "GET /api/aliases", s.wrap(s.handleListAliases))
	s.route(mux, "POST /api/aliases", s.wrap(s.handleCreateAlias))
	s.route(mux, "PUT /api/aliases/{id}", s.wrap(s.handleUpdateAlias))
	s.route(mux, "DELETE /api/aliases/{id}", s.wrap(s.handleDeleteAlias))

	// Settings: only the health and limits blocks (§10.4, B.5): admin
	// scope — configuration stays behind the token (owner decision
	// 2026-12-30).
	s.route(mux, "GET /api/settings", s.wrap(s.handleGetSettings))
	s.route(mux, "PUT /api/settings", s.wrap(s.handlePutSettings))

	// Status (§10.4, B.6): a public read (owner decision 2026-12-30).
	s.route(mux, "GET /api/status", s.wrap(s.handleStatus))

	// SSE hub for the web (§10.5): the injected hub handler; a public
	// read since the owner decision 2026-12-30 — the dashboard streams
	// without any credential.
	s.route(mux, "GET /api/events", s.wrap(s.sseWeb))

	// Sessions (§10.4, B.7): admin scope (the listing and the manual
	// pin reset stay behind the token).
	s.route(mux, "GET /api/sessions", s.wrap(s.handleListSessions))
	s.route(mux, "DELETE /api/sessions/{id}", s.wrap(s.handleDropSession))
	// Web session revocation (§10.2): admin scope — the kill switch
	// for the no-expiry sessions; the CSRF triple applies to cookies.
	s.route(mux, "POST /api/sessions/revoke", s.wrap(s.handleRevokeSessions))

	// Agent routing and class tokens (§10.4, B.8): admin scope.
	s.route(mux, "GET /api/routing", s.wrap(s.handleGetRouting))
	s.route(mux, "PUT /api/routing", s.wrap(s.handlePutRouting))
	s.route(mux, "GET /api/routing/tokens", s.wrap(s.handleListRoutingTokens))
	s.route(mux, "POST /api/routing/tokens", s.wrap(s.handleCreateRoutingToken))
	s.route(mux, "DELETE /api/routing/tokens/{id}", s.wrap(s.handleDeleteRoutingToken))

	// Policy and tool policy (§10.4, B.9, B.10): admin scope.
	s.route(mux, "GET /api/policy", s.wrap(s.handleGetPolicy))
	s.route(mux, "PUT /api/policy", s.wrap(s.handlePutPolicy))
	s.route(mux, "GET /api/toolpolicy", s.wrap(s.handleGetToolPolicy))
	s.route(mux, "PUT /api/toolpolicy", s.wrap(s.handlePutToolPolicy))

	// Statistics, prices, reset, toolcalls (§10.4, B.11, B.12): the
	// totals reads (stats, stats/sessions, stats/speeds) are public
	// reads of the owner decision 2026-12-30 split; prices (GET+PUT),
	// the reset and the toolcall stats keep the admin scope.
	s.route(mux, "GET /api/stats", s.wrap(s.handleStats))
	s.route(mux, "GET /api/stats/sessions", s.wrap(s.handleStatsSessions))
	s.route(mux, "GET /api/stats/speeds", s.wrap(s.handleStatsSpeeds))
	s.route(mux, "GET /api/stats/prices", s.wrap(s.handleGetPrices))
	s.route(mux, "PUT /api/stats/prices", s.wrap(s.handlePutPrices))
	s.route(mux, "POST /api/stats/reset", s.wrap(s.handleStatsReset))
	s.route(mux, "GET /api/toolcalls", s.wrap(s.handleToolCalls))

	// History ring seed (§10.4, B.13): a public read (owner decision
	// 2026-12-30).
	s.route(mux, "GET /api/history", s.wrap(s.handleHistory))

	// Relay status and the provisioning QR (§11.5, §11.6, B.14, B.15):
	// admin scope — the QR payloads carry provisioning secrets and are
	// NEVER public (the owner decision 2026-12-30 keeps them under the
	// token).
	s.route(mux, "GET /api/relay/status", s.wrap(s.handleRelayStatus))
	s.route(mux, "GET /api/qr/lan", s.wrap(s.handleQRLan))
	s.route(mux, "GET /api/qr/relay", s.wrap(s.handleQRRelay))

	// Audit trail (§10.3, B.16): admin scope.
	s.route(mux, "GET /api/audit", s.wrap(s.handleAudit))

	// Monitor contract (§10.6, B.18): the reads are public since the
	// owner decision 2026-12-30 (publicReads); monitorScope inside
	// s.wrap still rejects every mutation (405) and keeps the old
	// monitor-token scope for any route not classified public.
	s.route(mux, "GET /api/monitor/state", s.wrap(s.handleMonitorState))
	s.route(mux, "GET /api/monitor/history", s.wrap(s.handleMonitorHistory))
	s.route(mux, "GET /api/monitor/events", s.wrap(s.sseMonitor))
	s.route(mux, "GET /api/monitor/version", s.wrap(s.handleMonitorVersion))
	s.route(mux, "GET /api/monitor/apk", s.wrap(s.handleMonitorAPK))

	// The /v1 proxy surface (§6.1, B.19): the injected proxy handler
	// behind the proxy scope auth (unchanged by the owner decision
	// 2026-12-30 split). Both the exact and the subtree form are
	// registered so "/v1" itself reaches the proxy's own 404.
	s.routeHandle(mux, "/v1", s.wrap(s.handleV1))
	s.routeHandle(mux, "/v1/", s.wrap(s.handleV1))

	// pprof: admin Bearer token only — never the session cookie (§10.1).
	s.route(mux, "GET /debug/pprof/", s.wrap(s.handlePProf))

	// Unknown /api paths answer the B.20 envelope inside the admin
	// scope (method catch-alls; specific patterns always win).
	notFound := s.wrap(s.handleNotFound)
	s.route(mux, "GET /api/", notFound)
	s.route(mux, "POST /api/", notFound)
	s.route(mux, "PUT /api/", notFound)
	s.route(mux, "DELETE /api/", notFound)
	s.route(mux, "PATCH /api/", notFound)
	for _, method := range []string{http.MethodGet, http.MethodPost, http.MethodPut, http.MethodDelete, http.MethodPatch} {
		s.route(mux, method+" /api", notFound)
	}
}

// SessionJSONFrom converts one router session row to its wire form
// (first_ts/last_ts: unix seconds → RFC3339; B.7).
func SessionJSONFrom(s router.SessionInfo) SessionJSON {
	return SessionJSON{
		Key:        s.Key,
		Ephemeral:  s.Ephemeral,
		Alias:      s.Alias,
		Gateway:    s.Gateway,
		Model:      s.Model,
		FirstTS:    rfc3339(s.FirstTS),
		LastTS:     rfc3339(s.LastTS),
		Requests:   s.Requests,
		Tokens:     s.Tokens,
		AgentClass: s.AgentClass,
	}
}

// SwitchJSONFrom converts one switch event to its wire form (ts: unix
// seconds → RFC3339; B.6, B.18).
func SwitchJSONFrom(ev events.SwitchEvent) SwitchJSON {
	return SwitchJSON{
		TS:     rfc3339(ev.TS),
		Alias:  ev.Alias,
		From:   ev.From,
		To:     ev.To,
		Reason: ev.Reason,
	}
}

// ---------------------------------------------------------------------
// shared helpers

// httpError is a typed handler error: the code and message travel to
// the client verbatim (B.20 envelope).
type httpError struct {
	status  int
	code    string
	message string
}

func (e *httpError) Error() string { return e.code + ": " + e.message }

func errf(status int, code, format string, args ...any) *httpError {
	return &httpError{status: status, code: code, message: fmt.Sprintf(format, args...)}
}

// writeJSON writes v with the given status (the B.1 conventions).
func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	enc := json.NewEncoder(w)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(v); err != nil {
		log.Printf("api: encode response: %v", err)
	}
}

// writeError writes the frozen ErrorBody envelope (§10, B.20).
func writeError(w http.ResponseWriter, status int, code, message string) {
	writeJSON(w, status, ErrorBody{Error: code, Message: message})
}

// writeErrorf writes the envelope with a formatted message.
func writeErrorf(w http.ResponseWriter, status int, code, format string, args ...any) {
	writeError(w, status, code, fmt.Sprintf(format, args...))
}

// respondError maps an error to its envelope: *httpError verbatim,
// everything else as a 500 internal error (the detail stays in the log).
func respondError(w http.ResponseWriter, err error) {
	var he *httpError
	if errors.As(err, &he) {
		writeError(w, he.status, he.code, he.message)
		return
	}
	log.Printf("api: internal error: %v", err)
	writeError(w, http.StatusInternalServerError, "internal", "internal error")
}

// decodeJSONBody decodes exactly one strict JSON value from the request
// body. The body is capped by the middleware's MaxBytesReader; an
// exceeded cap surfaces as *http.MaxBytesError and maps to 413
// body_too_large (§10.4).
func decodeJSONBody(r *http.Request, v any) error {
	defer r.Body.Close()
	dec := json.NewDecoder(r.Body)
	dec.DisallowUnknownFields()
	if err := dec.Decode(v); err != nil {
		if errors.Is(err, io.EOF) {
			return errf(http.StatusBadRequest, "malformed_request", "empty request body")
		}
		var mbe *http.MaxBytesError
		if errors.As(err, &mbe) {
			return errf(http.StatusRequestEntityTooLarge, "body_too_large",
				"request body exceeds the configured limit")
		}
		return errf(http.StatusBadRequest, "malformed_request", "body is not valid JSON: %v", err)
	}
	return nil
}

// bearerToken returns the Authorization Bearer value of the request
// ("" when the header is absent or not a Bearer credential).
func bearerToken(r *http.Request) string {
	const prefix = "Bearer "
	h := r.Header.Get("Authorization")
	if len(h) > len(prefix) && strings.EqualFold(h[:len(prefix)], prefix) {
		return strings.TrimSpace(h[len(prefix):])
	}
	return ""
}

// tcpPeerIP returns the bare IP of a RemoteAddr ("host:port").
func tcpPeerIP(remoteAddr string) string {
	if host, _, err := net.SplitHostPort(remoteAddr); err == nil {
		return host
	}
	return remoteAddr
}

// clientIP resolves the request source per §10.1: the tunnel context
// value for tunneled traffic (§11.2), else the TCP peer.
func clientIP(r *http.Request) string {
	if v := relay.ClientIP(r.Context()); v != "" {
		return v
	}
	return tcpPeerIP(r.RemoteAddr)
}

// rfc3339 renders unix seconds as an RFC3339 string (B.1).
func rfc3339(ts int64) string {
	return time.Unix(ts, 0).Format(time.RFC3339)
}

// actorFrom returns the audit actor stored by the middleware ("admin"
// or "web"; "" when the route carried no credential — public routes).
func actorFrom(ctx context.Context) string {
	v, _ := ctx.Value(ctxKeyActor).(string)
	return v
}

// ipFrom returns the resolved client IP stored by the middleware.
func ipFrom(ctx context.Context) string {
	v, _ := ctx.Value(ctxKeyIP).(string)
	return v
}

// audit writes one audit row (§10.3): actor and IP come from the
// resolved credential, never from a token value.
func (s *Server) audit(r *http.Request, diff map[string]usage.DiffField) {
	if s.deps.Usage == nil {
		return
	}
	s.deps.Usage.Audit(usage.AuditEntry{
		Actor:  actorFrom(r.Context()),
		IP:     ipFrom(r.Context()),
		Method: r.Method,
		Path:   r.URL.Path,
		Diff:   diff,
	})
}

// idDiff is the audit diff of deletes, resets and creates: the
// affected id (§10.3).
func idDiff(id string) map[string]usage.DiffField {
	return map[string]usage.DiffField{"id": {After: id}}
}

// mutate runs the §17.9 step-4 config write cycle: read the current
// config, apply the change through fn, validate, write atomically and
// reload for immediate effect (§5.5). fn receives a SHALLOW COPY of the
// snapshot and must replace whole fields (slices and maps are rebuilt,
// never mutated in place — the snapshot is shared with every reader).
// A validation failure never reaches the disk (§5.5: a broken config is
// never applied) and answers 400.
func (s *Server) mutate(r *http.Request, fn func(next *config.Config)) *httpError {
	s.writeMu.Lock()
	defer s.writeMu.Unlock()

	snap := s.deps.Cfg.Snapshot()
	if snap == nil {
		return errf(http.StatusInternalServerError, "internal", "no configuration snapshot")
	}
	next := *snap
	fn(&next)
	if err := next.Validate(); err != nil {
		return errf(http.StatusBadRequest, "malformed_request", "%v", err)
	}
	store, ok := s.deps.Cfg.(configStore)
	if !ok {
		return errf(http.StatusInternalServerError, "internal",
			"the configuration source does not support writes")
	}
	if err := config.WriteAtomic(store.Path(), &next); err != nil {
		return errf(http.StatusInternalServerError, "internal", "config write failed")
	}
	// Immediate effect (§5.5): the manager re-reads and re-validates the
	// file just written; subscribers (auth credentials, gateway clients,
	// discovery) re-resolve through it. A failed reload cannot happen for
	// a config validated above unless the file changed underneath — the
	// write stands and the log carries the reason.
	if err := store.Reload(); err != nil {
		log.Printf("api: reload after config write: %v", err)
	}
	return nil
}

// ---------------------------------------------------------------------
// audit diff helpers (§10.3: changed fields with before/after values)

// configDiff compares two config values (marshalled through their JSON
// form) and returns the changed top-level fields. When both sides of a
// field are objects the before/after values narrow to the changed keys
// only (B.16: {"health": {"before": {"probe_interval_s": 60}, ...}}).
func configDiff(before, after any) map[string]usage.DiffField {
	bm := toJSONMap(before)
	am := toJSONMap(after)
	if bm == nil && am == nil {
		return map[string]usage.DiffField{}
	}
	if bm == nil {
		bm = map[string]any{}
	}
	if am == nil {
		am = map[string]any{}
	}
	out := map[string]usage.DiffField{}
	for _, k := range unionKeys(bm, am) {
		bval, inB := bm[k]
		aval, inA := am[k]
		if inB && inA && jsonEqual(bval, aval) {
			continue
		}
		field := usage.DiffField{Before: bval, After: aval}
		if bmap, ok1 := bval.(map[string]any); ok1 {
			if amap, ok2 := aval.(map[string]any); ok2 {
				if nb, na, changed := narrowedDiff(bmap, amap); changed {
					field = usage.DiffField{Before: nb, After: na}
				}
			}
		}
		out[k] = field
	}
	return out
}

// narrowedDiff compares two decoded JSON objects and returns the
// changed keys with their narrowed before/after values; changed is
// false when the objects are deeply equal.
func narrowedDiff(b, a map[string]any) (map[string]any, map[string]any, bool) {
	nb := map[string]any{}
	na := map[string]any{}
	for _, k := range unionKeys(b, a) {
		bval, inB := b[k]
		aval, inA := a[k]
		switch {
		case inB && inA && jsonEqual(bval, aval):
			// unchanged
		case inB && inA:
			if bmap, ok1 := bval.(map[string]any); ok1 {
				if amap, ok2 := aval.(map[string]any); ok2 {
					if subB, subA, changed := narrowedDiff(bmap, amap); changed {
						nb[k], na[k] = subB, subA
						continue
					}
				}
			}
			nb[k], na[k] = bval, aval
		case inB:
			nb[k] = bval // removed: After stays absent (omitempty)
		default:
			na[k] = aval // added: Before stays absent (omitempty)
		}
	}
	return nb, na, len(nb) > 0 || len(na) > 0
}

func toJSONMap(v any) map[string]any {
	data, err := json.Marshal(v)
	if err != nil {
		return nil
	}
	var m map[string]any
	if err := json.Unmarshal(data, &m); err != nil {
		return nil
	}
	return m
}

func jsonEqual(a, b any) bool {
	ab, err1 := json.Marshal(a)
	bb, err2 := json.Marshal(b)
	return err1 == nil && err2 == nil && bytes.Equal(ab, bb)
}

func unionKeys(a, b map[string]any) []string {
	seen := make(map[string]bool, len(a)+len(b))
	out := make([]string, 0, len(a)+len(b))
	for _, m := range []map[string]any{a, b} {
		for k := range m {
			if !seen[k] {
				seen[k] = true
				out = append(out, k)
			}
		}
	}
	sort.Strings(out)
	return out
}
