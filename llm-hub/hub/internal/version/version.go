// Package version carries the version of the whole llm-hub subproject
// (owner directive 2026-12-31: one version makes the rolled build
// identifiable everywhere — the hub binary, the web bundle contract,
// the monitor API payloads and the kiosk APK).
//
// The single source of truth is the llm-hub/VERSION file (one semver
// line) at the subproject root — the Android kiosk reads the same file
// for its versionName (android/llm-hub-kiosk/app/build.gradle.kts).
// The value reaches the binary through -X ldflags instead of
// //go:embed: the Go module root is hub/ and an embed directive cannot
// reference a parent directory, while the llm-hub/Makefile dev/build
// target reads the file at build time — so no second copy of the number
// exists anywhere in the tree.
package version

// Version is the semver of the llm-hub subproject: the trimmed content
// of llm-hub/VERSION, stamped at build time via -X
// (llm-hub/internal/version.Version). An unstamped build (a bare
// `go build`, the test binaries) keeps the "dev" default.
var Version = "dev"

// Commit is the short git hash of the build, stamped via -X
// (llm-hub/internal/version.Commit). Empty when the build could not
// resolve one (no git, a stripped checkout); the consumers render the
// absence ("no-commit" on the -version line, an omitted "commit" field
// on the wire).
var Commit = ""
