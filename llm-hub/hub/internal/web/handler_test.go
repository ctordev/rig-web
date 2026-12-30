// handler_test.go — the web handler tests (§17.10 step 9, owner decision
// Q38/Q40 — the SPA rewrite): the index document on the SPA routes, the
// legacy .html 301 redirects, the CSP and no-cache headers on every
// HTML document, the immutable cache on the hashed build assets, the
// no-cache stable public files, the 404 page (including traversal
// attempts), the method gate and HEAD support. Fake values only; the
// handler serves static embedded assets, so every request completes
// synchronously (no streaming, no hang).

package web

import (
	"io/fs"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	webassets "llm-hub/web"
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

// findBuiltAssets walks the embedded filesystem and returns the hashed
// build assets (one .js and one .css under dist/assets/) plus the two
// stable public files. The names carry content hashes, so the test
// discovers them instead of pinning them.
func findBuiltAssets(t *testing.T) (js, css string) {
	t.Helper()
	err := fs.WalkDir(webassets.Assets, "dist", func(p string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if d.IsDir() || !strings.HasPrefix(p, "dist/assets/") {
			return nil
		}
		switch {
		case strings.HasSuffix(p, ".js") && js == "":
			js = strings.TrimPrefix(p, "dist")
		case strings.HasSuffix(p, ".css") && css == "":
			css = strings.TrimPrefix(p, "dist")
		}
		return nil
	})
	if err != nil {
		t.Fatalf("walk the embedded dist: %v", err)
	}
	if js == "" || css == "" {
		t.Fatalf("dist/assets carries no hashed js/css (js=%q css=%q) — run make dev/web-build", js, css)
	}
	return js, css
}

// TestServesIndexAtRoot pins the "/" route: the SPA index document,
// served as HTML with the §12 headers and wired to the built bundle.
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
	if !strings.Contains(body, "<!DOCTYPE html>") || !strings.Contains(body, `id="root"`) {
		t.Fatalf("GET / body is not the SPA index document: %.120q", body)
	}
	// the document references the built bundle and the pre-paint script
	if !strings.Contains(body, `src="/assets/`) || !strings.Contains(body, `src="/prepaint.js"`) {
		t.Fatalf("GET / does not reference the built assets: %.200q", body)
	}
}

// TestSPARoutesServeIndex checks every SPA route answers with the index
// document (the in-app router resolves the route from there).
func TestSPARoutesServeIndex(t *testing.T) {
	paths := []string{"/login", "/dashboard", "/state", "/stats", "/settings", "/index.html"}
	for _, path := range paths {
		rec := do(t, http.MethodGet, path)
		if rec.Code != http.StatusOK {
			t.Fatalf("GET %s = %d, want 200", path, rec.Code)
		}
		if ct := rec.Header().Get("Content-Type"); ct != "text/html; charset=utf-8" {
			t.Fatalf("GET %s Content-Type = %q", path, ct)
		}
		body := rec.Body.String()
		if !strings.Contains(body, "<!DOCTYPE html>") || !strings.Contains(body, `id="root"`) {
			t.Fatalf("GET %s body is not the SPA index document: %.120q", path, body)
		}
	}
}

// TestLegacyHTMLRedirects pins the owner decision Q40 redirect map: the
// five pre-rewrite .html URLs answer 301 with the SPA route, and the
// target itself serves the document.
func TestLegacyHTMLRedirects(t *testing.T) {
	want := map[string]string{
		"/login.html":     "/login",
		"/dashboard.html": "/dashboard",
		"/state.html":     "/state",
		"/stats.html":     "/stats",
		"/settings.html":  "/settings",
	}
	for from, to := range want {
		rec := do(t, http.MethodGet, from)
		if rec.Code != http.StatusMovedPermanently {
			t.Fatalf("GET %s = %d, want 301", from, rec.Code)
		}
		if loc := rec.Header().Get("Location"); loc != to {
			t.Fatalf("GET %s Location = %q, want %q", from, loc, to)
		}
		// the redirect target is a live SPA route
		if rec := do(t, http.MethodGet, to); rec.Code != http.StatusOK {
			t.Fatalf("GET %s (redirect target) = %d, want 200", to, rec.Code)
		}
	}
}

// TestCSPAndNoCacheOnDocuments checks the §12 security headers on every
// HTML document: the exact CSP and no-cache.
func TestCSPAndNoCacheOnDocuments(t *testing.T) {
	paths := []string{"/", "/login", "/dashboard", "/state", "/stats", "/settings", "/nope"}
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

// TestServesBuiltAssetsWithCachePolicy checks the built asset serving:
// the hashed /assets/* files carry the explicit MIME types and the
// immutable cache; the stable public files revalidate; the document-only
// headers stay off the assets.
func TestServesBuiltAssetsWithCachePolicy(t *testing.T) {
	js, css := findBuiltAssets(t)
	for _, path := range []string{js, css} {
		rec := do(t, http.MethodGet, path)
		if rec.Code != http.StatusOK {
			t.Fatalf("GET %s = %d, want 200", path, rec.Code)
		}
		if rec.Body.Len() == 0 {
			t.Fatalf("GET %s body is empty (asset not embedded)", path)
		}
		if cc := rec.Header().Get("Cache-Control"); cc != "public, max-age=31536000, immutable" {
			t.Fatalf("GET %s Cache-Control = %q, want the immutable policy", path, cc)
		}
		if csp := rec.Header().Get("Content-Security-Policy"); csp != "" {
			t.Fatalf("GET %s carries CSP %q, want none on assets", path, csp)
		}
	}
	if ct := do(t, http.MethodGet, js).Header().Get("Content-Type"); ct != "text/javascript; charset=utf-8" {
		t.Fatalf("GET %s Content-Type = %q", js, ct)
	}
	if ct := do(t, http.MethodGet, css).Header().Get("Content-Type"); ct != "text/css; charset=utf-8" {
		t.Fatalf("GET %s Content-Type = %q", css, ct)
	}

	// the stable public files: served, but revalidated every time
	for path, wantCT := range map[string]string{
		"/prepaint.js": "text/javascript; charset=utf-8",
		"/404.css":     "text/css; charset=utf-8",
	} {
		rec := do(t, http.MethodGet, path)
		if rec.Code != http.StatusOK {
			t.Fatalf("GET %s = %d, want 200", path, rec.Code)
		}
		if ct := rec.Header().Get("Content-Type"); ct != wantCT {
			t.Fatalf("GET %s Content-Type = %q, want %q", path, ct, wantCT)
		}
		if cc := rec.Header().Get("Cache-Control"); cc != "no-cache" {
			t.Fatalf("GET %s Cache-Control = %q, want no-cache", path, cc)
		}
		if csp := rec.Header().Get("Content-Security-Policy"); csp != "" {
			t.Fatalf("GET %s carries CSP %q, want none on assets", path, csp)
		}
	}
}

// TestNotFoundPage checks the inline 404 document for unknown paths,
// unknown assets and traversal attempts (path.Clean collapses the ".."
// segments; the embedded FS cannot serve anything outside dist/ anyway).
func TestNotFoundPage(t *testing.T) {
	paths := []string{"/nope", "/assets/nope-abc123.js", "/css/style.css", "/js/app.js", "/dashboard.html/extra", "/../go.mod", "/../../etc/passwd"}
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
		for _, path := range []string{"/", "/dashboard", "/dashboard.html", "/prepaint.js"} {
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
// body, on a document, a redirect and a missing path.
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

	recRedir := do(t, http.MethodHead, "/dashboard.html")
	if recRedir.Code != http.StatusMovedPermanently {
		t.Fatalf("HEAD /dashboard.html = %d, want 301", recRedir.Code)
	}
	if loc := recRedir.Header().Get("Location"); loc != "/dashboard" {
		t.Fatalf("HEAD /dashboard.html Location = %q, want /dashboard", loc)
	}

	rec404 := do(t, http.MethodHead, "/nope")
	if rec404.Code != http.StatusNotFound {
		t.Fatalf("HEAD /nope = %d, want 404", rec404.Code)
	}
	if rec404.Body.Len() != 0 {
		t.Fatalf("HEAD /nope body = %.80q, want empty", rec404.Body.String())
	}
}
