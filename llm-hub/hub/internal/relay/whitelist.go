// whitelist.go — the FIXED hub-side tunnel whitelist (§11.2, §17.11
// step 1). NOT configurable, no config reads: only GET/HEAD under
// /api/monitor/ may pass; everything else is answered 403 with the
// B.20 tunnel_forbidden envelope. This is defense in depth — the
// relay's own path routing is the first line (§11.4), and the hub
// answers 403 even when a relay deliberately forwards a forbidden
// request (§15.8 assertion 9).

package relay

import (
	"net/http"
	"net/url"
	"strings"
)

// monitorNamespace is the only path prefix this project owns on the
// shared relay (§11.1).
const monitorNamespace = "/api/monitor/"

// tunnelForbiddenBody is the B.20 error envelope the whitelist
// answers with (exact wire text).
const tunnelForbiddenBody = `{"error":"tunnel_forbidden","message":"path not allowed through the relay tunnel"}`

// tunnelAllowed reports whether a tunneled request passes the fixed
// whitelist: method GET or HEAD and the path prefix /api/monitor/.
// The check runs on the PARSED path — a query string never widens the
// prefix.
func tunnelAllowed(method string, u *url.URL) bool {
	if u == nil {
		return false
	}
	if method != http.MethodGet && method != http.MethodHead {
		return false
	}
	return strings.HasPrefix(u.Path, monitorNamespace)
}
