// handler_test.go — the batch-3B web handler tests (§17.10 step 9):
// the MIME table, the CSP and no-cache headers on every page, the "/"
// landing route, the five pages, the 404 page, the method gate and HEAD
// support. Fake values only; the handler serves static embedded assets,
// so every request completes synchronously (no streaming, no hang).

package web

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// interface guard: UI carries the api.WebPages method set (the
// composition root mounts Handler() at "/"). The api package is not
// imported here — internal/web stays free of an api dependency — so the
// shape is checked structurally.
var _ interface {
	Handler() http.Handler
} = UI{}

// do serves one request through a fresh UI handler.
func do(t *testing.T, method, target string) *httptest.ResponseRecorder {
	t.Helper()
	rec := httptest.NewRecorder()
	New().Handler().ServeHTTP(rec, httptest.NewRequest(method, target, nil))
	return rec
}

// TestServesIndexAtRoot pins the "/" route: the landing page, served as
// an HTML document with the §12 headers.
func TestServesIndexAtRoot(t *testing.T) {
	rec := do(t, http.MethodGet, "/")
	if rec.Code != http.StatusOK {
		t.Fatalf("GET / = %d, want 200", rec.Code)
	}
	if ct := rec.Header().Get("Content-Type"); ct != "text/html; charset=utf-8" {
		t.Fatalf("GET / Content-Type = %q, want text/html; charset=utf-8", ct)
	}
	body := rec.Body.String()
	if rec.Body.Len() == 0 {
		t.Fatal("GET / body is empty (the asset pipeline did not embed)")
	}
	if !strings.Contains(body, "<!DOCTYPE html>") || !strings.Contains(body, `data-page="index"`) {
		t.Fatalf("GET / body is not the landing page: %.120q", body)
	}
}

// TestServesFivePages checks each page route answers its own document
// (the data-page marker proves the right file was served, not a catch).
func TestServesFivePages(t *testing.T) {
	pages := map[string]string{
		"/login.html":     "login",
		"/dashboard.html": "dashboard",
		"/settings.html":  "settings",
		"/stats.html":     "stats",
		"/state.html":     "state",
	}
	for path, marker := range pages {
		rec := do(t, http.MethodGet, path)
		if rec.Code != http.StatusOK {
			t.Fatalf("GET %s = %d, want 200", path, rec.Code)
		}
		if ct := rec.Header().Get("Content-Type"); ct != "text/html; charset=utf-8" {
			t.Fatalf("GET %s Content-Type = %q", path, ct)
		}
		if body := rec.Body.String(); !strings.Contains(body, `data-page="`+marker+`"`) {
			t.Fatalf("GET %s body lacks the %q marker: %.120q", path, marker, body)
		}
	}
}

// TestCSPAndNoCacheOnEveryPage checks the §12 security headers on every
// HTML document: the exact CSP and no-cache.
func TestCSPAndNoCacheOnEveryPage(t *testing.T) {
	paths := []string{"/", "/login.html", "/dashboard.html", "/settings.html", "/stats.html", "/state.html"}
	for _, p := range paths {
		rec := do(t, http.MethodGet, p)
		if csp := rec.Header().Get("Content-Security-Policy"); csp != cspHeader {
			t.Fatalf("GET %s CSP = %q, want %q", p, csp, cspHeader)
		}
		if cc := rec.Header().Get("Cache-Control"); cc != "no-cache" {
			t.Fatalf("GET %s Cache-Control = %q, want no-cache", p, cc)
		}
	}
}

// TestServesAssetsWithMIME checks the explicit MIME table and that the
// document-only headers stay off the assets.
func TestServesAssetsWithMIME(t *testing.T) {
	assets := map[string]string{
		"/css/style.css": "text/css; charset=utf-8",
		"/js/app.js":     "text/javascript; charset=utf-8",
		"/js/charts.js":  "text/javascript; charset=utf-8",
		"/js/qr.js":      "text/javascript; charset=utf-8",
		"/js/sse.js":     "text/javascript; charset=utf-8",
	}
	for path, wantCT := range assets {
		rec := do(t, http.MethodGet, path)
		if rec.Code != http.StatusOK {
			t.Fatalf("GET %s = %d, want 200", path, rec.Code)
		}
		if ct := rec.Header().Get("Content-Type"); ct != wantCT {
			t.Fatalf("GET %s Content-Type = %q, want %q", path, ct, wantCT)
		}
		if rec.Body.Len() == 0 {
			t.Fatalf("GET %s body is empty (asset not embedded)", path)
		}
		if csp := rec.Header().Get("Content-Security-Policy"); csp != "" {
			t.Fatalf("GET %s carries CSP %q, want none on assets", path, csp)
		}
		if cc := rec.Header().Get("Cache-Control"); cc != "" {
			t.Fatalf("GET %s carries Cache-Control %q, want none on assets", path, cc)
		}
	}
}

// TestNotFoundPage checks the inline 404 document for unknown paths and
// unknown assets.
func TestNotFoundPage(t *testing.T) {
	paths := []string{"/nope", "/css/nope.css", "/js/nope.js", "/dashboard.html/extra"}
	for _, p := range paths {
		rec := do(t, http.MethodGet, p)
		if rec.Code != http.StatusNotFound {
			t.Fatalf("GET %s = %d, want 404", p, rec.Code)
		}
		if ct := rec.Header().Get("Content-Type"); ct != "text/html; charset=utf-8" {
			t.Fatalf("GET %s 404 Content-Type = %q", p, ct)
		}
		body := rec.Body.String()
		if !strings.Contains(body, "<!DOCTYPE html>") || !strings.Contains(body, "404") {
			t.Fatalf("GET %s body is not the 404 page: %.120q", p, body)
		}
		// The 404 page is a document: it carries the security headers.
		if csp := rec.Header().Get("Content-Security-Policy"); csp != cspHeader {
			t.Fatalf("GET %s 404 CSP = %q, want %q", p, csp, cspHeader)
		}
		if cc := rec.Header().Get("Cache-Control"); cc != "no-cache" {
			t.Fatalf("GET %s 404 Cache-Control = %q, want no-cache", p, cc)
		}
	}
}

// TestMethodNotAllowed pins the read-only gate: a mutating method gets
// 405 with the Allow header, whatever the path.
func TestMethodNotAllowed(t *testing.T) {
	for _, method := range []string{http.MethodPost, http.MethodPut, http.MethodDelete, http.MethodPatch} {
		for _, path := range []string{"/", "/dashboard.html", "/js/app.js"} {
			rec := do(t, method, path)
			if rec.Code != http.StatusMethodNotAllowed {
				t.Fatalf("%s %s = %d, want 405", method, path, rec.Code)
			}
			if allow := rec.Header().Get("Allow"); allow != "GET, HEAD" {
				t.Fatalf("%s %s Allow = %q, want %q", method, path, allow, "GET, HEAD")
			}
		}
	}
}

// TestHeadServesHeadersOnly checks HEAD answers with the headers and no
// body, on both an existing and a missing path.
func TestHeadServesHeadersOnly(t *testing.T) {
	rec := do(t, http.MethodHead, "/")
	if rec.Code != http.StatusOK {
		t.Fatalf("HEAD / = %d, want 200", rec.Code)
	}
	if ct := rec.Header().Get("Content-Type"); ct != "text/html; charset=utf-8" {
		t.Fatalf("HEAD / Content-Type = %q", ct)
	}
	if cl := rec.Header().Get("Content-Length"); cl == "" || cl == "0" {
		t.Fatalf("HEAD / Content-Length = %q, want the document length", cl)
	}
	if rec.Body.Len() != 0 {
		t.Fatalf("HEAD / body = %.80q, want empty", rec.Body.String())
	}

	rec404 := do(t, http.MethodHead, "/nope")
	if rec404.Code != http.StatusNotFound {
		t.Fatalf("HEAD /nope = %d, want 404", rec404.Code)
	}
	if rec404.Body.Len() != 0 {
		t.Fatalf("HEAD /nope body = %.80q, want empty", rec404.Body.String())
	}
}

// TestPathTraversalIsRefused checks that ".." segments cannot escape the
// asset subtree (path.Clean collapses them; the embedded FS cannot serve
// anything outside assets/ regardless).
func TestPathTraversalIsRefused(t *testing.T) {
	for _, p := range []string{"/../go.mod", "/css/../../handler.go", "/../../etc/passwd"} {
		rec := do(t, http.MethodGet, p)
		if rec.Code != http.StatusNotFound {
			t.Fatalf("GET %s = %d, want 404 (traversal refused)", p, rec.Code)
		}
	}
}
