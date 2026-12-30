// handler.go — the embedded SPA server (plan §12, §17.10 step 3;
// owner decision Q38/Q40 — the React rewrite).
//
// New() roots the handler at the built dist/ subtree (web/embed.go) and
// serves the single-page app with the §12 security headers: the SPA
// routes and "/" answer with the index document (strict CSP, no-cache),
// the hashed build assets under /assets/ are served immutable, the two
// stable public files (/prepaint.js, /404.css) are no-cache, the five
// legacy .html URLs 301-redirect onto the SPA routes, and everything
// else gets the inline 404 document. Nothing here reads gateway data —
// the pages are static; the live data arrives over the API and the SSE
// streams in the browser.

package web

import (
	"io/fs"
	"net/http"
	"path"
	"strconv"
	"strings"

	webassets "llm-hub/web"
)

// cspHeader is the §12 content-security policy, set on every HTML
// document the UI serves. 'self' for scripts/styles/connections, data:
// images only (the QR image is a data: URL; nothing remote is ever
// referenced). There are no inline scripts or styles anywhere in the
// built output — the theme applies from the external prepaint.js.
const cspHeader = "default-src 'self'; img-src 'self' data:; connect-src 'self'"

// legacyRedirects maps the five pre-rewrite .html URLs onto the SPA
// routes (owner decision Q40): old bookmarks and links keep working, and
// the 301 makes the new URL stick. The map is the whole redirect layer —
// no per-page logic lives here.
var legacyRedirects = map[string]string{
	"/login.html":     "/login",
	"/dashboard.html": "/dashboard",
	"/state.html":     "/state",
	"/stats.html":     "/stats",
	"/settings.html":  "/settings",
}

// spaRoutes are the client-side routes of the SPA; each answers with the
// index document and the in-app router takes over from there. "/" is the
// landing route. "/index.html" joins them in serve() as the direct
// document path.
var spaRoutes = map[string]bool{
	"/": true, "/login": true, "/dashboard": true,
	"/state": true, "/stats": true, "/settings": true,
}

// notFoundPage is the 404 document (§17.10 step 3: a 404 page, not the
// bare default). It is an inline literal because the sanctioned asset
// set carries no 404.html. Russian stays a product UI string. The theme
// script (the same external file the SPA loads) applies the stored
// theme pre-paint, so a light-theme user's 404 follows the theme; the
// self-contained /404.css keeps it readable even if the app bundle
// fails to load — both are same-origin, compliant with the CSP below.
const notFoundPage = `<!DOCTYPE html>
<html lang="ru">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>llm-hub — страница не найдена</title>
<link rel="stylesheet" href="/404.css">
<script src="/prepaint.js"></script>
</head>
<body data-page="404">
<nav class="nav404">
  <a class="brand404" href="/">llm-hub</a>
</nav>
<main class="main404">
  <h1>404</h1>
  <p class="muted404">Такой страницы нет.</p>
  <p><a class="home404" href="/">На главную</a></p>
</main>
</body>
</html>
`

// UI serves the embedded SPA. It implements api.WebPages; the
// composition root mounts Handler() at "/" (A.9, §17.10).
type UI struct {
	// files is the asset filesystem rooted at the dist/ subtree.
	files fs.FS
}

// New constructs the static UI (frozen signature, A.9). The assets are
// embedded once (web/embed.go); New only roots the handler at the dist/
// subtree so request paths map one-to-one onto asset paths.
func New() UI {
	sub, err := fs.Sub(webassets.Assets, "dist")
	if err != nil {
		// Unreachable: the //go:embed dist directive fails the build
		// when the subtree is absent, so a compiled binary always has
		// it. A failure here is a build defect, not a runtime state.
		panic("web: dist subtree is missing: " + err.Error())
	}
	return UI{files: sub}
}

// Handler serves the SPA routes, the assets and the 404 page (§12.1).
func (u UI) Handler() http.Handler {
	return http.HandlerFunc(u.serve)
}

// serve handles one request: the method gate, the legacy redirects, the
// SPA document routes, the asset lookup and the response headers.
func (u UI) serve(w http.ResponseWriter, r *http.Request) {
	// The UI is read-only: only GET and HEAD are allowed (§12.1).
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		w.Header().Set("Allow", "GET, HEAD")
		w.WriteHeader(http.StatusMethodNotAllowed)
		return
	}

	// path.Clean collapses any "." / ".." traversal and trailing
	// slashes (the embedded filesystem cannot escape its subtree
	// regardless); the legacy map and the route set match clean paths.
	p := path.Clean(r.URL.Path)

	// Legacy .html URLs: a 301 onto the SPA route (owner decision Q40).
	if target, ok := legacyRedirects[p]; ok {
		w.Header().Set("Location", target)
		writeBody(w, r, http.StatusMovedPermanently, nil)
		return
	}

	// SPA document routes: the index document carries the security
	// headers; the in-app router resolves the route from there.
	if spaRoutes[p] || p == "/index.html" {
		u.serveIndex(w, r)
		return
	}

	name := strings.TrimPrefix(p, "/")
	data, err := fs.ReadFile(u.files, name)
	if err != nil {
		// Unknown path or asset: the 404 page (an HTML document).
		writeDoc(w, r, http.StatusNotFound, notFoundPage)
		return
	}

	w.Header().Set("Content-Type", mimeType(name, data))
	switch {
	case strings.HasPrefix(name, "assets/"):
		// Hashed build output: the filename changes with the content,
		// so the browser may cache it forever.
		w.Header().Set("Cache-Control", "public, max-age=31536000, immutable")
	case name == "prepaint.js" || name == "404.css":
		// Stable public files: revalidate every time (the 404 must not
		// serve a stale stylesheet after a redesign).
		w.Header().Set("Cache-Control", "no-cache")
	}
	writeBody(w, r, http.StatusOK, data)
}

// serveIndex serves the SPA index document (the built index.html) with
// the document security headers. A missing index is a build defect; the
// 404 page is the graceful degradation.
func (u UI) serveIndex(w http.ResponseWriter, r *http.Request) {
	data, err := fs.ReadFile(u.files, "index.html")
	if err != nil {
		writeDoc(w, r, http.StatusNotFound, notFoundPage)
		return
	}
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Content-Security-Policy", cspHeader)
	w.Header().Set("Cache-Control", "no-cache")
	writeBody(w, r, http.StatusOK, data)
}

// writeDoc serves an inline HTML document (the 404 page) with the HTML
// document headers.
func writeDoc(w http.ResponseWriter, r *http.Request, status int, html string) {
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Content-Security-Policy", cspHeader)
	w.Header().Set("Cache-Control", "no-cache")
	writeBody(w, r, status, []byte(html))
}

// writeBody sets the length, writes the status header and — for GET —
// the body. A HEAD request answers with the headers only.
func writeBody(w http.ResponseWriter, r *http.Request, status int, data []byte) {
	w.Header().Set("Content-Length", strconv.Itoa(len(data)))
	w.WriteHeader(status)
	if r.Method == http.MethodHead {
		return
	}
	_, _ = w.Write(data)
}

// mimeType is the explicit MIME table of §17.10 step 3. The extensions
// cover the build output; the fallback detects the type from the content
// (defensive only).
func mimeType(name string, data []byte) string {
	switch path.Ext(name) {
	case ".html":
		return "text/html; charset=utf-8"
	case ".css":
		return "text/css; charset=utf-8"
	case ".js":
		return "text/javascript; charset=utf-8"
	default:
		if len(data) > 0 {
			return http.DetectContentType(data)
		}
		return "application/octet-stream"
	}
}
