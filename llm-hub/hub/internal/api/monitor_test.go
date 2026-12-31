// monitor_test.go — the monitor contract (§10.6, B.18): the state
// snapshot, the history seed, the SSE mount, the self-update manifest
// and the APK.

package api

import (
	"crypto/sha256"
	"encoding/hex"
	"net/http"
	"os"
	"path/filepath"
	"testing"

	"llm-hub/internal/config"
	"llm-hub/internal/version"
)

func TestMonitorState(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	resp := ts.do("GET", "/api/monitor/state", nil, ts.monitorHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/monitor/state = %d, want 200", resp.status)
	}
	var st monitorState
	decode(t, resp, &st)
	// The version block carries the subproject version (the
	// llm-hub/VERSION stamp of the binary; "dev" in an unstamped test
	// build) — the kiosk connection header shows it (owner directive
	// 2026-12-31).
	if st.Version != version.Version || st.Version == "" {
		t.Fatalf("monitor state version = %q, want %q", st.Version, version.Version)
	}
	if st.Commit != version.Commit {
		t.Fatalf("monitor state commit = %q, want %q", st.Commit, version.Commit)
	}
	if len(st.Gateways) != 2 {
		t.Fatalf("gateway rows = %d, want 2", len(st.Gateways))
	}
	if st.Models == nil || st.Routes == nil || st.Switches == nil {
		t.Fatal("monitor state arrays marshalled as null")
	}
	// The monitor contract is self-contained: no admin-only blocks.
	if contains(string(resp.body), `"budget"`) {
		t.Fatal("monitor state carries the admin budget block")
	}
}

func TestMonitorHistory(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	resp := ts.do("GET", "/api/monitor/history", nil, ts.monitorHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/monitor/history = %d, want 200", resp.status)
	}
	if r := ts.do("GET", "/api/monitor/history?window_s=abc", nil, ts.monitorHdr()); r.status != http.StatusBadRequest {
		t.Fatalf("bad window_s = %d, want 400", r.status)
	}
}

// TestMonitorEventsSSEStream checks the monitor SSE mount (§10.6): a
// valid monitor token passes the monitor scope and reaches the live hub,
// which opens the stream (200 + text/event-stream) and holds it until
// the client closes. The body is never read — an SSE stream has no EOF.
func TestMonitorEventsSSEStream(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	resp := ts.sseStream("/api/monitor/events", ts.monitorHdr())
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("monitor events = %d, want 200", resp.StatusCode)
	}
	if ct := resp.Header.Get("Content-Type"); ct != "text/event-stream" {
		t.Fatalf("monitor events Content-Type = %q, want text/event-stream", ct)
	}
	_ = resp.Body.Close()
}

func TestMonitorScopeRejectsMutations(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	for _, method := range []string{"POST", "PUT", "DELETE"} {
		r := ts.do(method, "/api/monitor/state", nil, ts.monitorHdr())
		if r.status != http.StatusMethodNotAllowed {
			t.Fatalf("%s monitor state = %d, want 405", method, r.status)
		}
	}
}

func TestMonitorVersionAndAPK(t *testing.T) {
	// No apk_path configured: both endpoints answer 404.
	ts := newStack(t, baseConfig(nil))
	if r := ts.do("GET", "/api/monitor/version", nil, ts.monitorHdr()); r.status != http.StatusNotFound {
		t.Fatalf("version without apk_path = %d, want 404", r.status)
	}
	if r := ts.do("GET", "/api/monitor/apk", nil, ts.monitorHdr()); r.status != http.StatusNotFound {
		t.Fatalf("apk without apk_path = %d, want 404", r.status)
	}

	// A missing sidecar manifest is also a 404 (§5.4: no startup
	// failure).
	dir := t.TempDir()
	apkPath := filepath.Join(dir, "monitor.apk")
	apkBytes := []byte("fake-apk-bytes-for-test")
	if err := os.WriteFile(apkPath, apkBytes, 0o600); err != nil {
		t.Fatalf("write apk: %v", err)
	}
	ts2 := newStack(t, stackOpts{mutate: func(cfg *config.Config) {
		cfg.Monitor.APKPath = ptrS(apkPath)
	}})
	if r := ts2.do("GET", "/api/monitor/version", nil, ts2.monitorHdr()); r.status != http.StatusNotFound {
		t.Fatalf("version without manifest = %d, want 404", r.status)
	}

	// With the sidecar present: the manifest and the APK bytes. The
	// sidecar version_name is informational only — the served
	// version_name carries the embedded subproject version (owner
	// directive 2026-12-31: one version for the whole subproject, the
	// self-update comparison never regresses), so the fixture
	// deliberately names a different one to pin the override.
	manifest := []byte(`{"version_code":3,"version_name":"9.9.9"}`)
	if err := os.WriteFile(apkPath+".json", manifest, 0o600); err != nil {
		t.Fatalf("write manifest: %v", err)
	}
	resp := ts2.do("GET", "/api/monitor/version", nil, ts2.monitorHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("version = %d, want 200 (body %q)", resp.status, resp.body)
	}
	var man struct {
		VersionCode int    `json:"version_code"`
		VersionName string `json:"version_name"`
		Sha256      string `json:"sha256"`
		SizeBytes   int64  `json:"size_bytes"`
	}
	decode(t, resp, &man)
	if man.VersionCode != 3 {
		t.Fatalf("manifest = %+v, want version_code 3", man)
	}
	if man.VersionName != version.Version {
		t.Fatalf("manifest version_name = %q, want the embedded subproject version %q",
			man.VersionName, version.Version)
	}
	sum := sha256.Sum256(apkBytes)
	if man.Sha256 != hex.EncodeToString(sum[:]) {
		t.Fatalf("sha256 = %q, want %x", man.Sha256, sum)
	}
	if man.SizeBytes != int64(len(apkBytes)) {
		t.Fatalf("size_bytes = %d, want %d", man.SizeBytes, len(apkBytes))
	}

	apkResp := ts2.do("GET", "/api/monitor/apk", nil, ts2.monitorHdr())
	if apkResp.status != http.StatusOK {
		t.Fatalf("apk = %d, want 200", apkResp.status)
	}
	if ct := apkResp.header.Get("Content-Type"); ct != "application/octet-stream" {
		t.Fatalf("apk content-type = %q", ct)
	}
	if string(apkResp.body) != string(apkBytes) {
		t.Fatal("apk bytes differ from the file")
	}
}

// TestMonitorReadsArePublic pins the owner decision 2026-12-30 split
// for the monitor reads: they answer every caller — anonymous, a wrong
// bearer and the admin token included — because the classified public
// reads check no credential. (The admin token never unlocked the old
// monitor scope; the split makes the question moot for reads. The
// mutations stay 405 — TestMonitorScopeRejectsMutations.)
func TestMonitorReadsArePublic(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	if r := ts.do("GET", "/api/monitor/state", nil, nil); r.status != http.StatusOK {
		t.Fatalf("monitor state without credential = %d, want 200 (public read)", r.status)
	}
	if r := ts.do("GET", "/api/monitor/state", nil, ts.adminHdr()); r.status != http.StatusOK {
		t.Fatalf("monitor state with admin token = %d, want 200 (public read)", r.status)
	}
}
