// scopes.go — the auth-split classification table (owner decision
// 2026-12-30, rendered in English per the repository language rule):
// the dashboard must be reachable without a token; only configuration
// stays behind the token — the kiosk follows the same split: reads
// open, a token is needed only for changing settings. The web
// dashboard therefore loads and streams without any credential,
// everything that is configuration stays behind the admin scope, and
// the monitor surface follows the same split (reads open, mutations
// need a token).
//
// publicReads is THE single table that opens a route: deny-by-default —
// a route not listed here keeps its previous scope. Server.wrap
// consults the table at request time and TestRouteClassificationGuard
// walks the registered route tree against the same table (the
// rig-web route-guard spirit), so the two can never disagree. The
// routes this table opens are NEVER blocked by the §10.1 auth
// throttle: the throttle guards the credential surface only (owner
// decision 2026-12-31 — the public dashboard and the kiosk reads must
// keep answering even when a source burned its throttle budget).

package api

import (
	"net/http"
	"strings"
)

// publicReads maps the "METHOD /path" patterns that need NO credential
// at all. Keys must match the registration patterns of Server.register
// exactly — the classification guard pins that.
var publicReads = map[string]bool{
	// Dashboard reads (§10.4, §10.5): the web dashboard loads and
	// streams without any credential.
	"GET /api/status":         true,
	"GET /api/events":         true, // SSE dashboard stream (§10.5)
	"GET /api/history":        true,
	"GET /api/stats":          true,
	"GET /api/stats/sessions": true,
	"GET /api/stats/speeds":   true,

	// Monitor contract reads (§10.6): the kiosk surface follows the
	// same split — reads open, mutations stay rejected (monitorScope
	// answers 405) and the auth throttle never blocks the monitor
	// namespace (owner decision 2026-12-31). The QR
	// provisioning payloads (GET /api/qr/*) carry credential values
	// and stay behind the admin scope — never public here.
	"GET /api/monitor/state":   true,
	"GET /api/monitor/history": true,
	"GET /api/monitor/events":  true,
	"GET /api/monitor/version": true,
	"GET /api/monitor/apk":     true,
}

// Auth scope names of the §10.1 split (the Server.wrap dispatch).
const (
	scopePublic  = "public"  // no credential at all (publicReads)
	scopeAdmin   = "admin"   // cookie session or admin Bearer (§10.1)
	scopeLogin   = "login"   // the login entry (loginScope, unchanged)
	scopeMonitor = "monitor" // monitor namespace mutations: 405 only
	scopePProf   = "pprof"   // admin Bearer only (§10.1)
	scopeProxy   = "proxy"   // the proxy token surface (/v1/*)
)

// isPublicRead reports whether a method+path pair is one of the public
// reads above. Deny-by-default: everything else keeps its previous
// scope — the table is the only place that opens a route.
// HEAD counts as its GET twin (audit cycle 3, N153): ServeMux routes a
// HEAD request to a GET pattern, and the relay tunnel whitelist
// (relay/whitelist.go tunnelAllowed) promises GET or HEAD under
// /api/monitor/ — without this normalization a tunneled anonymous HEAD
// on a public read would answer 401 where the GET twin answers 200.
func isPublicRead(method, path string) bool {
	if method == http.MethodHead {
		method = http.MethodGet
	}
	return publicReads[method+" "+path]
}

// routeScopeOf classifies one registered route pattern ("GET
// /api/status", or the method-less "/v1") into its auth scope. It
// mirrors the dispatch order of Server.wrap exactly, so the walk guard
// and the runtime can never disagree. The empty scope means
// "unclassified" — TestRouteClassificationGuard fails on those.
func routeScopeOf(pattern string) string {
	method, path, hasMethod := strings.Cut(pattern, " ")
	if !hasMethod {
		method, path = "", pattern
	}
	if isPublicRead(method, path) {
		return scopePublic
	}
	switch {
	case strings.HasPrefix(path, "/api/monitor/"):
		return scopeMonitor
	case path == "/api/login":
		return scopeLogin
	case path == "/debug/pprof" || strings.HasPrefix(path, "/debug/pprof/"):
		return scopePProf
	case path == "/v1" || strings.HasPrefix(path, "/v1/"):
		return scopeProxy
	case strings.HasPrefix(path, "/api"):
		return scopeAdmin
	default:
		return ""
	}
}
