// Package web serves the embedded static UI (plan §12). This file is
// the batch-0 placeholder; batch 3B replaces it (handler.go) and adds
// the asset pipeline (web/embed.go + web/assets/).
package web

import "net/http"

// UI implements api.WebPages.
type UI struct{}

// New constructs the static UI. Stub: 503 on every page.
func New() UI { return UI{} }

// Handler serves the static pages (§12.1). Stub: 503.
func (u UI) Handler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusServiceUnavailable)
	})
}
