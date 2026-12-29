package config

import (
	"io"
	"log"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// validConfigJSON is a minimal config that passes Validate (TLS off, no
// secret files set).
const validConfigJSON = `{"tls": {"enabled": false}, "listen": "127.0.0.1:8095"}`

// bumpMTime moves the file mtime forward so a following CheckReload
// reliably sees a change (independent of filesystem timestamp
// granularity).
func bumpMTime(t *testing.T, path string) {
	t.Helper()
	future := time.Now().Add(2 * time.Second)
	if err := os.Chtimes(path, future, future); err != nil {
		t.Fatalf("chtimes %s: %v", path, err)
	}
}

// rewrite overwrites an existing config file in place (used to simulate
// config edits between reload checks).
func rewrite(t *testing.T, path, content string) {
	t.Helper()
	if err := os.WriteFile(path, []byte(content), 0o600); err != nil {
		t.Fatalf("write %s: %v", path, err)
	}
}

// silenceLog discards log output for the duration of a test (the
// manager logs deliberate reload failures) and restores it afterwards.
func silenceLog(t *testing.T) {
	t.Helper()
	old := log.Writer()
	log.SetOutput(io.Discard)
	t.Cleanup(func() { log.SetOutput(old) })
}

func TestManagerNewSnapshotPath(t *testing.T) {
	dir := t.TempDir()
	p := writeFile(t, dir, "config.json", validConfigJSON)
	m, err := NewManager(p)
	expectNoErr(t, err)
	if m.Path() != p {
		t.Errorf("Path() = %q, want %q", m.Path(), p)
	}
	snap := m.Snapshot()
	if snap == nil {
		t.Fatal("Snapshot() must not be nil")
	}
	if snap.Listen != "127.0.0.1:8095" {
		t.Errorf("listen = %q, want 127.0.0.1:8095", snap.Listen)
	}
	if snap.TLS.Enabled {
		t.Error("tls.enabled from the file must win over the default")
	}
	if snap.SessionsMax != 10000 {
		t.Errorf("sessions_max = %d, want the default 10000", snap.SessionsMax)
	}
	// A missing file must fail — the caller must not start the server.
	if _, err := NewManager(filepath.Join(dir, "nope.json")); err == nil {
		t.Error("NewManager must fail on a missing file")
	}
	// An invalid config must fail too.
	pb := writeFile(t, dir, "broken.json", `{"bogus": 1}`)
	if _, err := NewManager(pb); err == nil {
		t.Error("NewManager must fail on an invalid config")
	}
}

// TestManagerCheckReload covers the §5.5 reload semantics: mtime-driven
// reloads, a broken config never applied (the old snapshot stays), and
// subscribers notified after every successful reload only.
func TestManagerCheckReload(t *testing.T) {
	silenceLog(t)
	dir := t.TempDir()
	p := writeFile(t, dir, "config.json", validConfigJSON)
	m, err := NewManager(p)
	expectNoErr(t, err)
	snap1 := m.Snapshot()

	var notified []*Config
	m.Subscribe(func(c *Config) { notified = append(notified, c) })

	// No change → no reload, no notification.
	if m.CheckReload() {
		t.Error("CheckReload must report false when the file did not change")
	}
	if len(notified) != 0 {
		t.Error("no reload must not notify subscribers")
	}

	// Broken file → the reload is refused, the old snapshot stays.
	rewrite(t, p, `{"bogus": 1}`)
	bumpMTime(t, p)
	if m.CheckReload() {
		t.Error("CheckReload must report false after a failed reload")
	}
	if m.Snapshot() != snap1 {
		t.Error("a broken config must never be applied")
	}
	if len(notified) != 0 {
		t.Error("a failed reload must not notify subscribers")
	}

	// Another broken revision → still refused (the adopted mtime prevents
	// a retry storm, but a real change is still picked up).
	rewrite(t, p, `{"bogus": 2}`)
	bumpMTime(t, p)
	if m.CheckReload() {
		t.Error("CheckReload must report false after another failed reload")
	}
	if m.Snapshot() != snap1 {
		t.Error("a broken config must never be applied")
	}

	// Fixed file → the reload applies and subscribers fire once.
	rewrite(t, p, `{"tls": {"enabled": false}, "listen": "127.0.0.1:9000"}`)
	bumpMTime(t, p)
	if !m.CheckReload() {
		t.Fatal("CheckReload must report true after a valid change")
	}
	if len(notified) != 1 {
		t.Fatalf("subscriber must be called once, got %d calls", len(notified))
	}
	if notified[0].Listen != "127.0.0.1:9000" {
		t.Errorf("subscriber got listen %q, want 127.0.0.1:9000", notified[0].Listen)
	}
	if m.Snapshot() == snap1 {
		t.Error("a successful reload must install a new snapshot pointer")
	}
	if m.Snapshot().Listen != "127.0.0.1:9000" {
		t.Errorf("Snapshot listen = %q, want 127.0.0.1:9000", m.Snapshot().Listen)
	}

	// Explicit Reload on a broken file returns the error and keeps the
	// previous snapshot (SIGHUP path).
	rewrite(t, p, `{"bogus": 3}`)
	bumpMTime(t, p)
	err = m.Reload()
	expectErr(t, err, "unknown field")
	if m.Snapshot() != notified[0] {
		t.Error("a failed Reload must keep the previous snapshot")
	}

	// Reload does not adopt the mtime on failure, so the next CheckReload
	// retries once (and fails again, then adopts).
	if m.CheckReload() {
		t.Error("the retry of a still-broken file must fail")
	}
	if m.CheckReload() {
		t.Error("an adopted mtime must suppress further retries")
	}
	if len(notified) != 1 {
		t.Errorf("subscriber must still have been called once, got %d calls", len(notified))
	}
}

func TestReadSecretFile(t *testing.T) {
	dir := t.TempDir()
	var buf strings.Builder
	oldOut := log.Writer()
	oldFlags := log.Flags()
	log.SetOutput(&buf)
	log.SetFlags(0)
	t.Cleanup(func() {
		log.SetOutput(oldOut)
		log.SetFlags(oldFlags)
	})

	// 0600 file: value returned, ASCII whitespace trimmed, no warning.
	p := filepath.Join(dir, "tok")
	if err := os.WriteFile(p, []byte("  secret-value\n\t\r\n"), 0o600); err != nil {
		t.Fatalf("write: %v", err)
	}
	got, err := ReadSecretFile(p)
	expectNoErr(t, err)
	if got != "secret-value" {
		t.Errorf("got %q, want %q", got, "secret-value")
	}
	if buf.Len() != 0 {
		t.Errorf("a 0600 file must not warn, got log output %q", buf.String())
	}

	// 0644 file: the value is still returned, a warning is logged —
	// naming the mode only, never the secret itself.
	buf.Reset()
	p2 := filepath.Join(dir, "loose.token")
	if err := os.WriteFile(p2, []byte("other-value\n"), 0o600); err != nil {
		t.Fatalf("write: %v", err)
	}
	if err := os.Chmod(p2, 0o644); err != nil {
		t.Fatalf("chmod: %v", err)
	}
	got, err = ReadSecretFile(p2)
	expectNoErr(t, err)
	if got != "other-value" {
		t.Errorf("got %q, want %q", got, "other-value")
	}
	if !strings.Contains(buf.String(), "0644") {
		t.Errorf("expected a mode warning, got %q", buf.String())
	}
	if strings.Contains(buf.String(), "other-value") {
		t.Error("the secret value must never be logged")
	}

	// Missing file → error.
	if _, err := ReadSecretFile(filepath.Join(dir, "nope")); err == nil {
		t.Error("ReadSecretFile must fail on a missing file")
	}
	// Directory → error.
	if _, err := ReadSecretFile(dir); err == nil {
		t.Error("ReadSecretFile must fail on a directory")
	}
}
