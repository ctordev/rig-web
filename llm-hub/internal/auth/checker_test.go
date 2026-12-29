package auth

import (
	"context"
	"os"
	"path/filepath"
	"sync"
	"testing"

	"llm-hub/internal/config"
)

// fakeSource is a config.Source for tests. With subscribers registered
// it mirrors the shape of the batch-1A config.Manager
// (Appendix A.1: Subscribe(func(*config.Config))).
type fakeSource struct {
	mu   sync.Mutex
	cfg  *config.Config
	subs []func(*config.Config)
}

func (f *fakeSource) Snapshot() *config.Config {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.cfg
}

func (f *fakeSource) Subscribe(fn func(*config.Config)) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.subs = append(f.subs, fn)
}

// apply swaps the config and notifies the subscribers — one successful
// reload.
func (f *fakeSource) apply(cfg *config.Config) {
	f.mu.Lock()
	f.cfg = cfg
	subs := make([]func(*config.Config), len(f.subs))
	copy(subs, f.subs)
	f.mu.Unlock()
	for _, fn := range subs {
		fn(cfg)
	}
}

// plainSource is a config.Source WITHOUT the Subscribe hook: the
// checker must still resolve at construction, it just never
// re-resolves.
type plainSource struct {
	cfg *config.Config
}

func (p *plainSource) Snapshot() *config.Config { return p.cfg }

// writeSecretFile writes a 0600 secret file into a fresh temp dir and
// returns its path.
func writeSecretFile(t *testing.T, name, content string) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), name)
	if err := os.WriteFile(path, []byte(content), 0o600); err != nil {
		t.Fatalf("write secret file: %v", err)
	}
	return path
}

// envMap builds the env function NewChecker takes from a fixed map.
func envMap(vals map[string]string) func(string) string {
	return func(key string) string { return vals[key] }
}

func strPtr(s string) *string { return &s }

// classPtr builds the *string of a proxy_tokens[].class value.
func classPtr(s string) *string { return &s }

// requirePanic asserts that fn panics (the fail-fast construction
// error of §5.4 — the contract signature carries no error return).
func requirePanic(t *testing.T, fn func()) {
	t.Helper()
	defer func() {
		t.Helper()
		if recover() == nil {
			t.Error("expected NewChecker to fail fast (panic), it returned normally")
		}
	}()
	fn()
}

func TestMaskFormat(t *testing.T) {
	cases := []struct {
		secret string
		want   string
	}{
		{"", "…"},
		{"abc", "…"},
		{"1234567", "…"},         // 7 chars: the split would reveal everything
		{"12345678", "123…5678"}, // exactly 8: one character stays hidden
		{"sk-1234567890abcd", "sk-…abcd"},
		{"abcdefghijklmnop", "abc…mnop"},
	}
	for _, tc := range cases {
		if got := Mask(tc.secret); got != tc.want {
			t.Errorf("Mask() format mismatch for a secret of length %d", len(tc.secret))
		}
	}
}

func TestIdentityContextRoundTrip(t *testing.T) {
	ctx := context.Background()
	if id, class := IdentityFrom(ctx); id != "" || class != "" {
		t.Error("IdentityFrom on a bare context must return two empty strings")
	}
	ctx = WithIdentity(ctx, "scout", "scout")
	if id, class := IdentityFrom(ctx); id != "scout" || class != "scout" {
		t.Error("IdentityFrom must return the stored token id and class")
	}
	ctx = WithIdentity(ctx, "default", "")
	if id, class := IdentityFrom(ctx); id != "default" || class != "" {
		t.Error("a later WithIdentity must overwrite the stored identity")
	}
	// Values never leak across contexts: a sibling context carries its
	// own value and leaves the first untouched.
	sibling := WithIdentity(context.Background(), "sibling", "sibling-class")
	if id, class := IdentityFrom(sibling); id != "sibling" || class != "sibling-class" {
		t.Error("IdentityFrom must return the value stored in that context")
	}
	if id, class := IdentityFrom(ctx); id != "default" || class != "" {
		t.Error("identity values must not leak across contexts")
	}
}

func TestVerifyAdminConstantTimeBehavior(t *testing.T) {
	file := writeSecretFile(t, "admin.token", "admin-token-value-123\n")
	c := NewChecker(&fakeSource{cfg: &config.Config{AdminTokenFile: strPtr(file)}}, envMap(nil))
	if !c.HasAdmin() {
		t.Fatal("HasAdmin must be true when the admin token file is configured")
	}
	if !c.VerifyAdmin("admin-token-value-123") {
		t.Error("the equal token must verify (trailing whitespace in the file is trimmed)")
	}
	if c.VerifyAdmin("admin-token-value-124") {
		t.Error("an unequal token must not verify")
	}
	if c.VerifyAdmin("") {
		t.Error("an empty presented token must not verify")
	}
	if c.VerifyAdmin("ADMIN-TOKEN-VALUE-123") {
		t.Error("the comparison must be case sensitive")
	}
}

func TestVerifyMonitorConstantTimeBehavior(t *testing.T) {
	file := writeSecretFile(t, "monitor.token", "shared-monitor-value")
	c := NewChecker(&fakeSource{cfg: &config.Config{MonitorTokenFile: strPtr(file)}}, envMap(nil))
	if !c.HasMonitor() {
		t.Fatal("HasMonitor must be true when the monitor token file is configured")
	}
	if !c.VerifyMonitor("shared-monitor-value") {
		t.Error("the equal token must verify")
	}
	if c.VerifyMonitor("shared-monitor-valu") {
		t.Error("an unequal token must not verify")
	}
	if c.VerifyMonitor("") {
		t.Error("an empty presented token must not verify")
	}
}

func TestFailClosedFlags(t *testing.T) {
	c := NewChecker(&fakeSource{cfg: &config.Config{}}, envMap(nil))
	if c.HasAdmin() {
		t.Error("HasAdmin must be false with no file and no env (§10.1 fail-closed)")
	}
	if c.HasMonitor() {
		t.Error("HasMonitor must be false with no file and no env (§10.1 fail-closed)")
	}
	if c.VerifyAdmin("anything") || c.VerifyAdmin("") {
		t.Error("an unconfigured admin token must never verify")
	}
	if c.VerifyMonitor("anything") || c.VerifyMonitor("") {
		t.Error("an unconfigured monitor token must never verify")
	}
	if _, _, ok := c.VerifyProxy("anything"); ok {
		t.Error("no configured proxy token must never verify")
	}
	if c.MonitorToken() != "" {
		t.Error("MonitorToken must be empty when no monitor token is configured")
	}
	if !c.AdminIPAllowed("203.0.113.9") {
		t.Error("an empty admin_ips list must allow any source")
	}
}

func TestNewCheckerNilDefaults(t *testing.T) {
	t.Setenv("LLM_HUB_MONITOR_TOKEN", "env-provided-monitor")
	if os.Getenv("LLM_HUB_ADMIN_TOKEN") != "" {
		t.Skip("LLM_HUB_ADMIN_TOKEN is set in the environment; the nil-env admin assertion would be ambiguous")
	}
	c := NewChecker(nil, nil)
	if !c.HasMonitor() || !c.VerifyMonitor("env-provided-monitor") {
		t.Error("a nil env function must default to os.Getenv")
	}
	if c.HasAdmin() {
		t.Error("with no admin credential anywhere, HasAdmin must stay false")
	}
}

func TestEnvFallbackPrecedence(t *testing.T) {
	// File first: both file and env set → the file value wins and the
	// env value never verifies (§5.1: env applies only when the field
	// is absent).
	file := writeSecretFile(t, "admin.token", "from-file")
	c := NewChecker(&fakeSource{cfg: &config.Config{
		AdminTokenFile: strPtr(file),
	}}, envMap(map[string]string{"LLM_HUB_ADMIN_TOKEN": "from-env"}))
	if !c.VerifyAdmin("from-file") {
		t.Error("the configured file must win over the env variable")
	}
	if c.VerifyAdmin("from-env") {
		t.Error("the env value must not verify while a file is configured")
	}

	// Env only: no file field → the env value configures the credential.
	c = NewChecker(&fakeSource{cfg: &config.Config{}},
		envMap(map[string]string{"LLM_HUB_MONITOR_TOKEN": "from-env"}))
	if !c.HasMonitor() || !c.VerifyMonitor("from-env") {
		t.Error("the env variable must configure the monitor token when no file is set")
	}

	// An empty file-field string counts as absent → env applies.
	c = NewChecker(&fakeSource{cfg: &config.Config{AdminTokenFile: strPtr("")}},
		envMap(map[string]string{"LLM_HUB_ADMIN_TOKEN": "from-env"}))
	if !c.VerifyAdmin("from-env") {
		t.Error("an empty admin_token_file string must fall through to the env variable")
	}

	// A set-but-missing file is NOT rescued by the env variable.
	missing := filepath.Join(t.TempDir(), "absent.token")
	requirePanic(t, func() {
		NewChecker(&fakeSource{cfg: &config.Config{AdminTokenFile: strPtr(missing)}},
			envMap(map[string]string{"LLM_HUB_ADMIN_TOKEN": "from-env"}))
	})
}

func TestMissingSecretFileIsConstructionError(t *testing.T) {
	missing := filepath.Join(t.TempDir(), "absent.token")

	requirePanic(t, func() {
		NewChecker(&fakeSource{cfg: &config.Config{AdminTokenFile: strPtr(missing)}}, envMap(nil))
	})
	requirePanic(t, func() {
		NewChecker(&fakeSource{cfg: &config.Config{MonitorTokenFile: strPtr(missing)}}, envMap(nil))
	})
	requirePanic(t, func() {
		NewChecker(&fakeSource{cfg: &config.Config{ProxyTokens: []config.ProxyToken{
			{ID: "default", TokenFile: missing},
		}}}, envMap(nil))
	})
	requirePanic(t, func() {
		NewChecker(&fakeSource{cfg: &config.Config{ProxyTokens: []config.ProxyToken{
			{ID: "default", TokenFile: ""},
		}}}, envMap(nil))
	})
}

func TestEmptySecretFileIsFailClosed(t *testing.T) {
	empty := writeSecretFile(t, "empty.token", "   \n")
	c := NewChecker(&fakeSource{cfg: &config.Config{AdminTokenFile: strPtr(empty)}}, envMap(nil))
	if c.HasAdmin() {
		t.Error("an empty secret file must not configure the admin credential")
	}
	if c.VerifyAdmin("") || c.VerifyAdmin("x") {
		t.Error("an empty credential must never verify")
	}
}

func TestProxyTokens(t *testing.T) {
	f1 := writeSecretFile(t, "default.token", "default-token-value")
	f2 := writeSecretFile(t, "scout.token", "scout-token-value\n")
	src := &fakeSource{cfg: &config.Config{ProxyTokens: []config.ProxyToken{
		{ID: "default", TokenFile: f1}, // Class nil → ""
		{ID: "scout", TokenFile: f2, Class: classPtr("scout")},
	}}}
	c := NewChecker(src, envMap(nil))
	if id, class, ok := c.VerifyProxy("default-token-value"); !ok || id != "default" || class != "" {
		t.Error("the default proxy token must resolve to its id with an empty class")
	}
	if id, class, ok := c.VerifyProxy("scout-token-value"); !ok || id != "scout" || class != "scout" {
		t.Error("the scout proxy token must resolve to its id and class (trailing newline trimmed)")
	}
	if _, _, ok := c.VerifyProxy("unknown-token-value"); ok {
		t.Error("an unconfigured proxy token must not verify")
	}
	if _, _, ok := c.VerifyProxy(""); ok {
		t.Error("an empty presented token must not verify")
	}
	// The admin token is not a proxy credential and vice versa.
	if c.VerifyAdmin("scout-token-value") {
		t.Error("a proxy token must not verify as the admin token")
	}
}

func TestProxyTokenEmptyFileSkipsEntry(t *testing.T) {
	empty := writeSecretFile(t, "empty.token", "\n")
	full := writeSecretFile(t, "full.token", "working-token-value")
	src := &fakeSource{cfg: &config.Config{ProxyTokens: []config.ProxyToken{
		{ID: "empty", TokenFile: empty},
		{ID: "full", TokenFile: full},
	}}}
	c := NewChecker(src, envMap(nil))
	if _, _, ok := c.VerifyProxy(""); ok {
		t.Error("an entry with an empty token file must be skipped, not mapped to the empty token")
	}
	if id, _, ok := c.VerifyProxy("working-token-value"); !ok || id != "full" {
		t.Error("the other entries must stay resolvable")
	}
}

func TestAdminIPAllowed(t *testing.T) {
	// Empty list = any (§5.2).
	c := NewChecker(&fakeSource{cfg: &config.Config{}}, envMap(nil))
	if !c.AdminIPAllowed("203.0.113.9") || !c.AdminIPAllowed("::1") {
		t.Error("an empty admin_ips list must allow any source")
	}

	src := &fakeSource{cfg: &config.Config{AdminIPs: []string{
		"192.0.2.10",      // bare IPv4 → /32
		"198.51.100.0/24", // CIDR
		"2001:db8::/32",   // IPv6 CIDR
		"2001:db8::42",    // bare IPv6 → /128
	}}}
	c = NewChecker(src, envMap(nil))
	for _, ip := range []string{"192.0.2.10", "198.51.100.7", "2001:db8::dead", "2001:db8::42"} {
		if !c.AdminIPAllowed(ip) {
			t.Errorf("AdminIPAllowed must accept a configured source (%s)", ip)
		}
	}
	for _, ip := range []string{"192.0.2.11", "198.51.101.7", "2001:db9::1", "2001:dba::42", "garbage", ""} {
		if c.AdminIPAllowed(ip) {
			t.Errorf("AdminIPAllowed must reject a source outside admin_ips (%s)", ip)
		}
	}
}

func TestInvalidAdminIPsIsConstructionError(t *testing.T) {
	requirePanic(t, func() {
		NewChecker(&fakeSource{cfg: &config.Config{AdminIPs: []string{"not-an-ip"}}}, envMap(nil))
	})
}

func TestMonitorTokenRaw(t *testing.T) {
	file := writeSecretFile(t, "monitor.token", "shared-token-value\n")
	c := NewChecker(&fakeSource{cfg: &config.Config{MonitorTokenFile: strPtr(file)}}, envMap(nil))
	if got := c.MonitorToken(); got != "shared-token-value" {
		t.Error("MonitorToken must return the trimmed raw value (QR endpoints of batch 3A)")
	}
}

func TestReloadReResolves(t *testing.T) {
	oldFile := writeSecretFile(t, "old.token", "old-admin-value")
	newFile := writeSecretFile(t, "new.token", "new-admin-value\n")
	monFile := writeSecretFile(t, "monitor.token", "new-monitor-value")
	src := &fakeSource{cfg: &config.Config{AdminTokenFile: strPtr(oldFile)}}
	c := NewChecker(src, envMap(nil))
	if !c.VerifyAdmin("old-admin-value") {
		t.Fatal("the initial credential set must resolve at construction")
	}

	src.apply(&config.Config{
		AdminTokenFile:   strPtr(newFile),
		MonitorTokenFile: strPtr(monFile),
	})

	if c.VerifyAdmin("old-admin-value") {
		t.Error("the rotated-out admin token must stop verifying after a reload")
	}
	if !c.VerifyAdmin("new-admin-value") {
		t.Error("the reloaded admin token must verify")
	}
	if !c.HasMonitor() || !c.VerifyMonitor("new-monitor-value") {
		t.Error("the monitor token added by the reload must verify")
	}
	if got := c.MonitorToken(); got != "new-monitor-value" {
		t.Error("MonitorToken must reflect the reloaded value")
	}
}

func TestReloadFailureKeepsPreviousCredentials(t *testing.T) {
	file := writeSecretFile(t, "admin.token", "stable-admin-value")
	src := &fakeSource{cfg: &config.Config{AdminTokenFile: strPtr(file)}}
	c := NewChecker(src, envMap(nil))

	// A reload whose token file vanished: logged, previous set stays.
	src.apply(&config.Config{AdminTokenFile: strPtr(filepath.Join(t.TempDir(), "gone.token"))})

	if !c.VerifyAdmin("stable-admin-value") {
		t.Error("a failed re-resolution must keep the previous credentials in effect (§5.5)")
	}
}

func TestCheckerWithoutSubscribeHook(t *testing.T) {
	file := writeSecretFile(t, "admin.token", "plain-source-value")
	c := NewChecker(&plainSource{cfg: &config.Config{AdminTokenFile: strPtr(file)}}, envMap(nil))
	if !c.VerifyAdmin("plain-source-value") {
		t.Error("a source without the Subscribe hook must still resolve at construction")
	}
}

func TestCheckerConcurrentVerify(t *testing.T) {
	file := writeSecretFile(t, "admin.token", "admin-token-value")
	src := &fakeSource{cfg: &config.Config{AdminTokenFile: strPtr(file)}}
	c := NewChecker(src, envMap(nil))
	var wg sync.WaitGroup
	for g := 0; g < 8; g++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := 0; i < 100; i++ {
				c.VerifyAdmin("admin-token-value")
				c.HasAdmin()
				c.AdminIPAllowed("192.0.2.1")
			}
		}()
	}
	// Concurrent reloads while readers verify: the atomic snapshot must
	// never tear.
	newFile := writeSecretFile(t, "new.token", "new-admin-value")
	for i := 0; i < 50; i++ {
		src.apply(&config.Config{AdminTokenFile: strPtr(newFile)})
	}
	wg.Wait()
}
