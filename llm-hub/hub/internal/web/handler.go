// handler.go — the embedded static UI server (plan §12, §17.10 step 3).
//
// New() roots the handler at the embedded assets/ subtree (web/embed.go)
// and serves the five pages plus the landing page with the §12 security
// headers: a strict content-security policy and no-cache on every HTML
// document, explicit MIME types, GET/HEAD only, and an inline 404 page.
// Nothing here reads gateway data — the pages are static; the live data
// arrives over the API and the SSE streams in the browser.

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
// images only (the QR canvas and inline avatars never need remote
// sources).
const cspHeader = "default-src 'self'; img-src 'self' data:; connect-src 'self'"

// notFoundPage is the 404 document (§17.10 step 3: a 404 page, not the
// bare default). It is an inline literal because the sanctioned asset
// set carries no 404.html. Russian stays a product UI string. The theme
// script (the same blocking file the pages load) applies the stored
// theme pre-paint, so a light-theme user's 404 follows the theme (#263);
// it is a same-origin script, compliant with the CSP below.
const notFoundPage = `<!DOCTYPE html>
<html lang="ru">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>llm-hub — страница не найдена</title>
<link rel="stylesheet" href="/css/style.css">
<script src="/js/theme.js"></script>
</head>
<body data-page="404">
<nav class="nav">
  <a class="brand" href="/">llm-hub</a>
</nav>
<main class="landing">
  <h1>404</h1>
  <p class="muted">Такой страницы нет.</p>
  <p><a class="card link-card" href="/">На главную</a></p>
</main>
</body>
</html>
`

// UI serves the embedded static pages. It implements api.WebPages; the
// composition root mounts Handler() at "/" (A.9, §17.10).
type UI struct {
	// files is the asset filesystem rooted at the assets/ subtree.
	files fs.FS
}

// New constructs the static UI (frozen signature, A.9). The assets are
// embedded once (web/embed.go); New only roots the handler at the
// assets/ subtree so request paths map one-to-one onto asset paths.
func New() UI {
	sub, err := fs.Sub(webassets.Assets, "assets")
	if err != nil {
		// Unreachable: the //go:embed assets directive fails the build
		// when the subtree is absent, so a compiled binary always has
		// it. A failure here is a build defect, not a runtime state.
		panic("web: assets subtree is missing: " + err.Error())
	}
	return UI{files: sub}
}

// Handler serves the pages and assets (§12.1).
func (u UI) Handler() http.Handler {
	return http.HandlerFunc(u.serve)
}

// serve handles one request: the method gate, the path-to-asset lookup,
// the response headers and the body (GET) or just the headers (HEAD).
func (u UI) serve(w http.ResponseWriter, r *http.Request) {
	// The UI is read-only: only GET and HEAD are allowed (§12.1).
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		w.Header().Set("Allow", "GET, HEAD")
		w.WriteHeader(http.StatusMethodNotAllowed)
		return
	}

	name := assetName(r.URL.Path)
	data, err := fs.ReadFile(u.files, name)
	if err != nil {
		// Unknown path or asset: the 404 page (an HTML document).
		writeDoc(w, r, http.StatusNotFound, notFoundPage)
		return
	}

	w.Header().Set("Content-Type", mimeType(name, data))
	if isHTML(name) {
		// The security headers belong to the documents, not the assets.
		w.Header().Set("Content-Security-Policy", cspHeader)
		w.Header().Set("Cache-Control", "no-cache")
	}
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

// assetName maps a request path onto an embedded-asset path: "/" serves
// the landing page, and path.Clean collapses any "." / ".." traversal
// (the embedded filesystem cannot escape its subtree regardless).
func assetName(urlPath string) string {
	p := path.Clean(urlPath)
	p = strings.TrimPrefix(p, "/")
	if p == "" {
		return "index.html"
	}
	return p
}

// isHTML reports whether the asset is an HTML document (the pages and
// the landing page), the set that carries the CSP and no-cache headers.
func isHTML(name string) bool {
	return path.Ext(name) == ".html"
}

// mimeType is the explicit MIME table of §17.10 step 3. The three
// extensions cover every embedded asset; the fallback detects the type
// from the content (defensive only).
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
