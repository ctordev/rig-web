// Package web carries the built static UI assets, embedded into the
// binary (plan §4.1, §12; owner decision Q38/Q40 — the React rewrite).
// The //go:embed directive lives in this file because a directive cannot
// reference parent directories — this is the fixed embed layout of the
// plan.
package web

import "embed"

// Assets embeds the built frontend (web/dist/, produced by `npm run
// build` in web/ — the dev/web-build Makefile target is a prerequisite
// of every Go gate). internal/web serves it through http.FS — nothing
// else reads this variable.
//
//go:embed dist
var Assets embed.FS
