// Package web carries the built static UI assets, embedded into the
// binary (plan §4.1, §12). The //go:embed directive lives in this file
// because a directive cannot reference parent directories — this is
// the fixed embed layout of the plan.
package web

import "embed"

// Assets embeds the built static files (web/assets/). internal/web
// serves them through http.FS — nothing else reads this variable.
//
//go:embed assets
var Assets embed.FS
