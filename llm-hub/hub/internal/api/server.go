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
	// writeMu serializes the config read-modify-write cycles so two
	// concurrent admins cannot lose each other's change.
	writeMu sync.Mutex
}

// NewServer constructs the server and registers the route tree.
func NewServer(deps Deps) *Server {
	s := &Server{deps: deps, mux: http.NewServeMux()}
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
// body cap, throttle, scope auth) runs before the route handler.
func (s *Server) register(mux *http.ServeMux) {
	// Web session endpoints (§10.2). Login is public inside the wrap
	// (the body carries the admin token); logout is admin scope.
	mux.HandleFunc("POST /api/login", s.wrap(s.handleLogin))
	mux.HandleFunc("POST /api/logout", s.wrap(s.handleLogout))

	// Gateways (§10.4, B.3).
	mux.HandleFunc("GET /api/gateways", s.wrap(s.handleListGateways))
	mux.HandleFunc("POST /api/gateways", s.wrap(s.handleCreateGateway))
	mux.HandleFunc("PUT /api/gateways/{id}", s.wrap(s.handleUpdateGateway))
	mux.HandleFunc("DELETE /api/gateways/{id}", s.wrap(s.handleDeleteGateway))
	mux.HandleFunc("POST /api/gateways/{id}/test", s.wrap(s.handleTestGateway))

	// Aliases (§10.4, B.4).
	mux.HandleFunc("GET /api/aliases", s.wrap(s.handleListAliases))
	mux.HandleFunc("POST /api/aliases", s.wrap(s.handleCreateAlias))
	mux.HandleFunc("PUT /api/aliases/{id}", s.wrap(s.handleUpdateAlias))
	mux.HandleFunc("DELETE /api/aliases/{id}", s.wrap(s.handleDeleteAlias))

	// Settings: only the health and limits blocks (§10.4, B.5).
	mux.HandleFunc("GET /api/settings", s.wrap(s.handleGetSettings))
	mux.HandleFunc("PUT /api/settings", s.wrap(s.handlePutSettings))

	// Status (§10.4, B.6).
	mux.HandleFunc("GET /api/status", s.wrap(s.handleStatus))

	// SSE hub for the web (§10.5): the injected hub handler under the
	// admin scope auth (cookie or admin Bearer).
	mux.HandleFunc("GET /api/events", s.wrap(s.sseWeb))

	// Sessions (§10.4, B.7).
	mux.HandleFunc("GET /api/sessions", s.wrap(s.handleListSessions))
	mux.HandleFunc("DELETE /api/sessions/{id}", s.wrap(s.handleDropSession))

	// Agent routing and class tokens (§10.4, B.8).
	mux.HandleFunc("GET /api/routing", s.wrap(s.handleGetRouting))
	mux.HandleFunc("PUT /api/routing", s.wrap(s.handlePutRouting))
	mux.HandleFunc("GET /api/routing/tokens", s.wrap(s.handleListRoutingTokens))
	mux.HandleFunc("POST /api/routing/tokens", s.wrap(s.handleCreateRoutingToken))
	mux.HandleFunc("DELETE /api/routing/tokens/{id}", s.wrap(s.handleDeleteRoutingToken))

	// Policy and tool policy (§10.4, B.9, B.10).
	mux.HandleFunc("GET /api/policy", s.wrap(s.handleGetPolicy))
	mux.HandleFunc("PUT /api/policy", s.wrap(s.handlePutPolicy))
	mux.HandleFunc("GET /api/toolpolicy", s.wrap(s.handleGetToolPolicy))
	mux.HandleFunc("PUT /api/toolpolicy", s.wrap(s.handlePutToolPolicy))

	// Statistics, prices, reset, toolcalls (§10.4, B.11, B.12).
	mux.HandleFunc("GET /api/stats", s.wrap(s.handleStats))
	mux.HandleFunc("GET /api/stats/sessions", s.wrap(s.handleStatsSessions))
	mux.HandleFunc("GET /api/stats/speeds", s.wrap(s.handleStatsSpeeds))
	mux.HandleFunc("GET /api/stats/prices", s.wrap(s.handleGetPrices))
	mux.HandleFunc("PUT /api/stats/prices", s.wrap(s.handlePutPrices))
	mux.HandleFunc("POST /api/stats/reset", s.wrap(s.handleStatsReset))
	mux.HandleFunc("GET /api/toolcalls", s.wrap(s.handleToolCalls))

	// History ring seed (§10.4, B.13).
	mux.HandleFunc("GET /api/history", s.wrap(s.handleHistory))

	// Relay status and the provisioning QR (§11.5, §11.6, B.14, B.15).
	mux.HandleFunc("GET /api/relay/status", s.wrap(s.handleRelayStatus))
	mux.HandleFunc("GET /api/qr/lan", s.wrap(s.handleQRLan))
	mux.HandleFunc("GET /api/qr/relay", s.wrap(s.handleQRRelay))

	// Audit trail (§10.3, B.16).
	mux.HandleFunc("GET /api/audit", s.wrap(s.handleAudit))

	// Monitor contract (§10.6, B.18). Every /api/monitor/* route runs
	// the monitor scope inside s.wrap.
	mux.HandleFunc("GET /api/monitor/state", s.wrap(s.handleMonitorState))
	mux.HandleFunc("GET /api/monitor/history", s.wrap(s.handleMonitorHistory))
	mux.HandleFunc("GET /api/monitor/events", s.wrap(s.sseMonitor))
	mux.HandleFunc("GET /api/monitor/version", s.wrap(s.handleMonitorVersion))
	mux.HandleFunc("GET /api/monitor/apk", s.wrap(s.handleMonitorAPK))

	// The /v1 proxy surface (§6.1, B.19): the injected proxy handler
	// behind the proxy scope auth. Both the exact and the subtree form
	// are registered so "/v1" itself reaches the proxy's own 404.
	mux.Handle("/v1", s.wrap(s.handleV1))
	mux.Handle("/v1/", s.wrap(s.handleV1))

	// pprof: admin Bearer token only — never the session cookie (§10.1).
	mux.HandleFunc("GET /debug/pprof/", s.wrap(s.handlePProf))

	// Unknown /api paths answer the B.20 envelope inside the admin
	// scope (method catch-alls; specific patterns always win).
	notFound := s.wrap(s.handleNotFound)
	mux.HandleFunc("GET /api/", notFound)
	mux.HandleFunc("POST /api/", notFound)
	mux.HandleFunc("PUT /api/", notFound)
	mux.HandleFunc("DELETE /api/", notFound)
	mux.HandleFunc("PATCH /api/", notFound)
	for _, method := range []string{http.MethodGet, http.MethodPost, http.MethodPut, http.MethodDelete, http.MethodPatch} {
		mux.HandleFunc(method+" /api", notFound)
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
