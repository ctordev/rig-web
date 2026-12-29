// apidocs_test.go — the contract guard: every ```json block of
// docs/API.md must be valid JSON, and the document must carry the
// examples the monitor builds against (a self-contained contract,
// §1.3 / §10.6).

package api

import (
	"encoding/json"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
)

// jsonBlockRe captures every fenced ```json block of the document.
var jsonBlockRe = regexp.MustCompile("(?s)```json\n(.*?)```")

func TestAPIDocsJSONBlocksAreValid(t *testing.T) {
	path := filepath.Join("..", "..", "..", "docs", "API.md")
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read %s: %v", path, err)
	}
	blocks := jsonBlockRe.FindAllStringSubmatch(string(data), -1)
	if len(blocks) == 0 {
		t.Fatalf("%s carries no ```json block", path)
	}
	for i, b := range blocks {
		var v any
		if err := json.Unmarshal([]byte(b[1]), &v); err != nil {
			t.Fatalf("json block %d of %s is invalid: %v\nblock:\n%s", i+1, path, err, b[1])
		}
	}
	// The document must cover the monitor endpoints and the QR
	// payloads — the contract the Android app builds against.
	doc := string(data)
	for _, want := range []string{
		"/api/monitor/state",
		"/api/monitor/history",
		"/api/monitor/events",
		"/api/monitor/version",
		"/api/monitor/apk",
		"Authorization: Bearer",
		`"v": 1`,
	} {
		if !strings.Contains(doc, want) {
			t.Fatalf("%s is missing %q", path, want)
		}
	}
}
