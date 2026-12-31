package config

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"math/big"
	"net/url"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"testing"
	"time"
)

// base returns a Config that passes Validate with TLS disabled and no
// secret files set — the base for the mutation tests below.
func base() *Config {
	c := Defaults()
	c.TLS.Enabled = false
	return &c
}

func strPtr(s string) *string { return &s }
func intPtr(i int) *int       { return &i }
func int64Ptr(i int64) *int64 { return &i }
func float64Ptr(f float64) *float64 {
	return &f
}

// writeFile writes content to dir/name (mode 0600) and returns the path.
func writeFile(t *testing.T, dir, name, content string) string {
	t.Helper()
	p := filepath.Join(dir, name)
	if err := os.WriteFile(p, []byte(content), 0o600); err != nil {
		t.Fatalf("write %s: %v", p, err)
	}
	return p
}

// writeSecret writes a secret file (mode 0600) and returns its path.
func writeSecret(t *testing.T, dir, name, content string) string {
	t.Helper()
	return writeFile(t, dir, name, content)
}

// writeCertPair generates a self-signed ECDSA certificate pair in dir
// and returns the cert and key paths.
func writeCertPair(t *testing.T, dir string) (certPath, keyPath string) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("generate key: %v", err)
	}
	tmpl := x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "localhost"},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(24 * time.Hour),
		KeyUsage:              x509.KeyUsageDigitalSignature | x509.KeyUsageCertSign,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		DNSNames:              []string{"localhost"},
		BasicConstraintsValid: true,
		IsCA:                  true,
	}
	der, err := x509.CreateCertificate(rand.Reader, &tmpl, &tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatalf("create certificate: %v", err)
	}
	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	keyDER, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		t.Fatalf("marshal key: %v", err)
	}
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER})
	certPath = writeFile(t, dir, "server.crt", string(certPEM))
	keyPath = writeFile(t, dir, "server.key", string(keyPEM))
	return certPath, keyPath
}

func expectErr(t *testing.T, err error, substr string) {
	t.Helper()
	if err == nil {
		t.Fatalf("expected an error containing %q, got nil", substr)
	}
	if !strings.Contains(err.Error(), substr) {
		t.Fatalf("expected an error containing %q, got: %v", substr, err)
	}
}

func expectNoErr(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
}

func TestDefaults(t *testing.T) {
	d := Defaults()
	if d.Listen != "0.0.0.0:8095" {
		t.Errorf("listen = %q, want 0.0.0.0:8095", d.Listen)
	}
	if d.AdminTokenFile != nil || d.MonitorTokenFile != nil {
		t.Error("token file pointers must default to nil")
	}
	if d.SessionsMax != 10000 {
		t.Errorf("sessions_max = %d, want 10000", d.SessionsMax)
	}
	if d.SessionTTLS != 0 {
		t.Errorf("session_ttl_s = %d, want 0 (no forced expiry by default)", d.SessionTTLS)
	}
	if d.MaxConcurrentRequests != 256 {
		t.Errorf("max_concurrent_requests = %d, want 256", d.MaxConcurrentRequests)
	}
	if len(d.AdminIPs) != 0 {
		t.Errorf("admin_ips = %v, want empty", d.AdminIPs)
	}
	if !d.TLS.Enabled || d.TLS.MinVersion != "1.2" || d.TLS.CertFile != "" || d.TLS.KeyFile != "" || d.TLS.PlainListen != nil {
		t.Errorf("tls defaults wrong: %+v", d.TLS)
	}
	if len(d.Gateways) != 0 || len(d.Aliases) != 0 || len(d.ProxyTokens) != 0 {
		t.Error("gateways/aliases/proxy_tokens must default to empty lists")
	}
	wantResolvers := []string{"header_class", "header_tier", "token_class", "user_agent"}
	if !slices.Equal(d.AgentRouting.Resolvers, wantResolvers) {
		t.Errorf("resolvers = %v, want %v", d.AgentRouting.Resolvers, wantResolvers)
	}
	if d.AgentRouting.ClassDefaultAlias == nil || d.AgentRouting.AgentRegistry == nil {
		t.Error("routing maps must default to empty, non-nil")
	}
	if !d.Policy.ExternalEnabled || d.Policy.OnExhausted != "fallback" {
		t.Errorf("policy defaults wrong: %+v", d.Policy)
	}
	if len(d.Policy.Budgets) != 0 || d.Policy.AllowClasses == nil {
		t.Errorf("policy budget/allow defaults wrong: %+v", d.Policy)
	}
	if d.ToolPolicy != nil {
		t.Error("tool_policy must default to nil (feature off)")
	}
	h := d.Health
	if !h.ProbesEnabled || h.ProbeIntervalS != 60 || h.ProbeMaxTokens != 16 || h.ProbeDailyTokenCap != 20000 ||
		h.FailThreshold != 2 || h.RecoverThreshold != 2 || h.ModelsRefreshS != 60 ||
		h.DegradedErrorRatePct != 25 || h.DegradedWindowS != 300 {
		t.Errorf("health defaults wrong: %+v", h)
	}
	if !slices.Equal(h.RetryStatuses, []int{429, 500, 502, 503, 504}) {
		t.Errorf("retry_statuses = %v", h.RetryStatuses)
	}
	if d.Prices == nil || len(d.Prices) != 0 {
		t.Error("prices must default to an empty, non-nil map")
	}
	if d.Monitor.APKPath != nil {
		t.Error("monitor.apk_path must default to nil")
	}
	l := d.Limits
	if l.MaxBodyBytes != 10485760 || l.ReadHeaderTimeoutS != 10 || l.IdleTimeoutS != 120 ||
		l.StreamIdleTimeoutS != 120 || l.StreamMaxDurationS != 1800 || l.StreamMaxBytes != 268435456 || l.SSEClientsMax != 64 ||
		l.AuthThrottle.AttemptsPerMinute != 10 || l.AuthThrottle.RetryAfterS != 60 {
		t.Errorf("limits defaults wrong: %+v", l)
	}
	r := d.Relay
	if r.Enabled || r.URL != "" || r.TunnelTokenFile != "" || r.CAFile != "" ||
		r.HeartbeatS != 15 || r.BackoffMinS != 1 || r.BackoffMaxS != 60 || r.ClientHeader != "X-Hub-Relay" {
		t.Errorf("relay defaults wrong: %+v", r)
	}
	// Freshness: two calls must not share mutable state.
	d.AgentRouting.Resolvers[0] = "mutated"
	d.AgentRouting.ClassDefaultAlias["x"] = "y"
	d.Policy.Budgets = append(d.Policy.Budgets, Budget{})
	d2 := Defaults()
	if d2.AgentRouting.Resolvers[0] == "mutated" {
		t.Error("Defaults() must not share the resolvers slice")
	}
	if _, ok := d2.AgentRouting.ClassDefaultAlias["x"]; ok {
		t.Error("Defaults() must not share the class_default_alias map")
	}
	if len(d2.Policy.Budgets) != 0 {
		t.Error("Defaults() must not share the budgets slice")
	}
}

// TestLoadMergesDefaults covers the §17.2 acceptance case: a file
// setting only tls.min_version keeps tls.enabled and every other
// default. The fragment is checked through decodeConfig — the exact
// decode path Load uses — because the full Load would reject the
// enabled TLS block for the missing certificate pair; the Load-level
// assertion at the end proves the same from the validation side.
func TestLoadMergesDefaults(t *testing.T) {
	c, err := decodeConfig([]byte(`{"tls": {"min_version": "1.3"}}`))
	expectNoErr(t, err)
	if c.TLS.MinVersion != "1.3" {
		t.Errorf("tls.min_version = %q, want 1.3", c.TLS.MinVersion)
	}
	if !c.TLS.Enabled {
		t.Error("a file setting only tls.min_version must keep tls.enabled=true")
	}
	if c.Listen != "0.0.0.0:8095" || c.SessionsMax != 10000 || c.SessionTTLS != 0 || c.MaxConcurrentRequests != 256 {
		t.Errorf("top-level defaults lost: %+v", c)
	}
	if c.Health.ProbeIntervalS != 60 || c.Limits.MaxBodyBytes != 10485760 {
		t.Errorf("block defaults lost: health=%+v limits=%+v", c.Health, c.Limits)
	}
	if c.Relay.ClientHeader != "X-Hub-Relay" || c.Relay.HeartbeatS != 15 {
		t.Errorf("relay defaults lost: %+v", c.Relay)
	}
	if c.ToolPolicy != nil || c.AdminTokenFile != nil {
		t.Error("absent blocks must stay at their defaults")
	}
	if !slices.Equal(c.AgentRouting.Resolvers, defaultResolvers) {
		t.Errorf("resolvers default lost: %v", c.AgentRouting.Resolvers)
	}
	// Load level: the same fragment must fail ONLY because the enabled
	// TLS block has no certificate — proving tls.enabled kept its default.
	dir := t.TempDir()
	p := writeFile(t, dir, "config.json", `{"tls": {"min_version": "1.3"}}`)
	_, err = Load(p)
	expectErr(t, err, "tls.cert_file is required")
}

// TestLoadPerEntryDefaults covers the §5.2 per-entry defaults of
// gateways[]/aliases[] (kind openai, enabled, timeout_s 120,
// connect_timeout_s 5, weight 1; strategy priority, session
// auto/1800/86400).
func TestLoadPerEntryDefaults(t *testing.T) {
	dir := t.TempDir()
	p := writeFile(t, dir, "config.json", `{
		"tls": {"enabled": false},
		"gateways": [
			{"id": "gateway-a", "base_url": "https://gateway-a.example.invalid/v1"}
		],
		"aliases": [
			{"id": "smart", "chain": ["gateway-a/model-pro"]}
		]
	}`)
	c, err := Load(p)
	expectNoErr(t, err)
	if len(c.Gateways) != 1 || len(c.Aliases) != 1 {
		t.Fatalf("expected one gateway and one alias, got %+v", c)
	}
	gw := c.Gateways[0]
	if gw.Kind != "openai" || !gw.Enabled || gw.TimeoutS != 120 || gw.ConnectTimeoutS != 5 || gw.Weight != 1 {
		t.Errorf("gateway entry defaults lost: %+v", gw)
	}
	if gw.Paid || gw.External || gw.AllowModelStart || gw.APIKeyFile != nil || gw.MaxInflight != nil || gw.AllowClasses != nil {
		t.Errorf("gateway entry zero values wrong: %+v", gw)
	}
	al := c.Aliases[0]
	if al.Strategy != "priority" {
		t.Errorf("alias strategy = %q, want priority", al.Strategy)
	}
	if al.Session.Affinity != "auto" || al.Session.TTLIdleS != 1800 || al.Session.TTLMaxS != 86400 {
		t.Errorf("alias session defaults lost: %+v", al.Session)
	}
	if al.PrimaryGateway != nil {
		t.Error("primary_gateway must default to nil")
	}
}

// TestLoadKeepsExplicitEntryValues checks that explicit entry values
// override the per-entry defaults (template decoding must not resurrect
// defaults over present fields).
func TestLoadKeepsExplicitEntryValues(t *testing.T) {
	dir := t.TempDir()
	p := writeFile(t, dir, "config.json", `{
		"tls": {"enabled": false},
		"gateways": [
			{"id": "local-rig", "base_url": "http://127.0.0.1:8080/v1",
			 "kind": "rig", "enabled": false, "weight": 0,
			 "timeout_s": 7, "connect_timeout_s": 2.5}
		],
		"aliases": [
			{"id": "fast", "strategy": "weighted", "chain": ["local-rig/model-small"],
			 "session": {"affinity": "off", "ttl_idle_s": 60}}
		]
	}`)
	c, err := Load(p)
	expectNoErr(t, err)
	gw := c.Gateways[0]
	if gw.Kind != "rig" || gw.Enabled || gw.Weight != 0 || gw.TimeoutS != 7 || gw.ConnectTimeoutS != 2.5 {
		t.Errorf("explicit gateway values overridden: %+v", gw)
	}
	al := c.Aliases[0]
	if al.Strategy != "weighted" {
		t.Errorf("alias strategy = %q, want weighted", al.Strategy)
	}
	if al.Session.Affinity != "off" || al.Session.TTLIdleS != 60 || al.Session.TTLMaxS != 86400 {
		t.Errorf("alias session merge wrong: %+v", al.Session)
	}
}

func TestLoadUnknownField(t *testing.T) {
	cases := map[string]string{
		"top-level":     `{"listen": "127.0.0.1:8095", "bogus": 1}`,
		"gateway":       `{"gateways": [{"id": "gateway-a", "base_url": "https://a.invalid/v1", "bogus": 1}]}`,
		"alias session": `{"aliases": [{"id": "a", "chain": ["gateway-a/m"], "session": {"bogus": 1}}]}`,
		"tool policy":   `{"tool_policy": {"mode": "observe", "bogus": 1}}`,
		"relay":         `{"relay": {"bogus": 1}}`,
	}
	for name, content := range cases {
		t.Run(name, func(t *testing.T) {
			dir := t.TempDir()
			p := writeFile(t, dir, "config.json", content)
			_, err := Load(p)
			expectErr(t, err, "unknown field")
		})
	}
}

func TestLoadErrors(t *testing.T) {
	dir := t.TempDir()
	t.Run("missing file", func(t *testing.T) {
		_, err := Load(filepath.Join(dir, "nope.json"))
		expectErr(t, err, "nope.json")
	})
	t.Run("empty file", func(t *testing.T) {
		p := writeFile(t, dir, "empty.json", "")
		_, err := Load(p)
		expectErr(t, err, "empty file")
	})
	t.Run("malformed json", func(t *testing.T) {
		p := writeFile(t, dir, "malformed.json", `{"listen": }`)
		_, err := Load(p)
		expectErr(t, err, "parse")
	})
	t.Run("trailing data", func(t *testing.T) {
		p := writeFile(t, dir, "trailing.json", `{"tls": {"enabled": false}} {"tls": {"enabled": false}}`)
		_, err := Load(p)
		expectErr(t, err, "trailing data")
	})
}

// TestCheckUniqueIDs covers the §5.4 uniqueness bullet.
func TestCheckUniqueIDs(t *testing.T) {
	t.Run("duplicate gateway ids", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{
			{ID: "gateway-a", BaseURL: "https://a.invalid/v1"},
			{ID: "gateway-a", BaseURL: "https://b.invalid/v1"},
		}
		expectErr(t, c.Validate(), "duplicate id")
	})
	t.Run("empty gateway id", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{{ID: "", BaseURL: "https://a.invalid/v1"}}
		expectErr(t, c.Validate(), "id is required")
	})
	t.Run("duplicate alias ids", func(t *testing.T) {
		c := base()
		c.Aliases = []Alias{
			{ID: "smart", Chain: []string{"gateway-a/m"}},
			{ID: "smart", Chain: []string{"gateway-a/m"}},
		}
		expectErr(t, c.Validate(), "duplicate id")
	})
	t.Run("duplicate proxy token ids", func(t *testing.T) {
		c := base()
		c.ProxyTokens = []ProxyToken{{ID: "t", TokenFile: ""}, {ID: "t", TokenFile: ""}}
		expectErr(t, c.Validate(), "duplicate id")
	})
	// N131: the qualified price key is gateway+"/"+model (usage
	// priceFor) — a gateway id carrying "/" collides with another
	// (gateway, model) pair and could never be addressed via
	// /api/gateways/{id} anyway.
	t.Run("gateway id with slash rejected", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{{ID: "a/b", BaseURL: "https://a.invalid/v1"}}
		expectErr(t, c.Validate(), `gateways[0]: id "a/b" must not contain "/"`)
	})
	t.Run("gateway ids without slash accepted", func(t *testing.T) {
		for _, id := range []string{"a-b", "a.b", "a_b", "a1"} {
			c := base()
			c.Gateways = []Gateway{{ID: id, BaseURL: "https://a.invalid/v1"}}
			expectNoErr(t, c.Validate())
		}
	})
	// The slash ban applies to gateway ids only: alias and proxy-token
	// ids take no part in the price pair key. Pinned as-is.
	t.Run("alias id with slash stays accepted", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{{ID: "gateway-a", BaseURL: "https://a.invalid/v1"}}
		c.Aliases = []Alias{{ID: "smart/v2", Chain: []string{"gateway-a/m"}}}
		expectNoErr(t, c.Validate())
	})
	t.Run("proxy token id with slash stays accepted", func(t *testing.T) {
		c := base()
		c.ProxyTokens = []ProxyToken{{ID: "tok/v1"}}
		expectNoErr(t, c.Validate())
	})
	t.Run("clean config passes", func(t *testing.T) {
		expectNoErr(t, base().Validate())
	})
}

// TestCheckGatewayBaseURLs covers the §5.4 base_url bullet.
func TestCheckGatewayBaseURLs(t *testing.T) {
	t.Run("scheme not http/https", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{{ID: "gateway-a", BaseURL: "ftp://host.invalid/v1"}}
		expectErr(t, c.Validate(), "scheme must be http or https")
	})
	t.Run("missing scheme", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{{ID: "gateway-a", BaseURL: "host.invalid/v1"}}
		expectErr(t, c.Validate(), "scheme must be http or https")
	})
	t.Run("empty host", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{{ID: "gateway-a", BaseURL: "https:///v1"}}
		expectErr(t, c.Validate(), "host must not be empty")
	})
	t.Run("http and https pass", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{
			{ID: "gateway-a", BaseURL: "http://127.0.0.1:8080/v1"},
			{ID: "gateway-b", BaseURL: "https://gateway-b.example.invalid/v1"},
		}
		expectNoErr(t, c.Validate())
	})
	// The optional state_url of the rig gateways (owner decision
	// 2026-12-30) carries the same rules whenever it is set.
	t.Run("state_url scheme not http/https", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{{ID: "local-rig", Kind: "rig", BaseURL: "http://127.0.0.1:8080/v1",
			StateURL: "ftp://rig.example.invalid/api/state"}}
		expectErr(t, c.Validate(), "state_url")
	})
	t.Run("state_url empty host", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{{ID: "local-rig", Kind: "rig", BaseURL: "http://127.0.0.1:8080/v1",
			StateURL: "https:///api/state"}}
		expectErr(t, c.Validate(), "host must not be empty")
	})
	t.Run("state_url empty or valid passes", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{
			{ID: "local-rig", Kind: "rig", BaseURL: "http://127.0.0.1:8080/v1"},
			{ID: "local-rig-2", Kind: "rig", BaseURL: "http://127.0.0.1:8081/v1",
				StateURL: "https://127.0.0.1:8090/api/state", StateCAFile: "/etc/llm-hub/rig-ca.pem"},
		}
		expectNoErr(t, c.Validate())
	})
}

// TestCheckSecretFiles covers the §5.4 key/token files bullet.
func TestCheckSecretFiles(t *testing.T) {
	dir := t.TempDir()
	t.Run("missing admin token file", func(t *testing.T) {
		c := base()
		c.AdminTokenFile = strPtr(filepath.Join(dir, "admin.token"))
		expectErr(t, c.Validate(), "admin_token_file")
	})
	t.Run("missing monitor token file", func(t *testing.T) {
		c := base()
		c.MonitorTokenFile = strPtr(filepath.Join(dir, "monitor.token"))
		expectErr(t, c.Validate(), "monitor_token_file")
	})
	t.Run("missing proxy token file", func(t *testing.T) {
		c := base()
		c.ProxyTokens = []ProxyToken{{ID: "t", TokenFile: filepath.Join(dir, "proxy.token")}}
		expectErr(t, c.Validate(), "proxy_tokens[0].token_file")
	})
	t.Run("missing relay tunnel token file", func(t *testing.T) {
		c := base()
		c.Relay.URL = "wss://relay.example.invalid/tunnel"
		c.Relay.TunnelTokenFile = filepath.Join(dir, "relay.key")
		expectErr(t, c.Validate(), "relay.tunnel_token_file")
	})
	t.Run("existing files pass", func(t *testing.T) {
		c := base()
		c.AdminTokenFile = strPtr(writeSecret(t, dir, "admin.token", "admin-value"))
		c.MonitorTokenFile = strPtr(writeSecret(t, dir, "monitor.token", "monitor-value"))
		c.ProxyTokens = []ProxyToken{{ID: "t", TokenFile: writeSecret(t, dir, "proxy.token", "proxy-value")}}
		c.Relay.URL = "wss://relay.example.invalid/tunnel"
		c.Relay.TunnelTokenFile = writeSecret(t, dir, "relay.key", "relay-value")
		expectNoErr(t, c.Validate())
	})
	t.Run("missing gateway key file is not an error", func(t *testing.T) {
		// §5.4: a missing gateway api_key_file marks that gateway
		// misconfigured while the server keeps running — the runtime
		// marks it, config validation must not fail.
		c := base()
		c.Gateways = []Gateway{{ID: "gateway-a", BaseURL: "https://a.invalid/v1", APIKeyFile: strPtr(filepath.Join(dir, "no.key"))}}
		expectNoErr(t, c.Validate())
	})
}

// TestCheckTLS covers the §5.4 TLS bullet.
func TestCheckTLS(t *testing.T) {
	dir := t.TempDir()
	t.Run("enabled without cert/key", func(t *testing.T) {
		c := base()
		c.TLS.Enabled = true
		err := c.Validate()
		expectErr(t, err, "tls.cert_file is required")
		expectErr(t, err, "tls.key_file is required")
	})
	t.Run("enabled with missing files", func(t *testing.T) {
		c := base()
		c.TLS.Enabled = true
		c.TLS.CertFile = filepath.Join(dir, "no.crt")
		c.TLS.KeyFile = filepath.Join(dir, "no.key")
		expectErr(t, c.Validate(), "cannot load certificate pair")
	})
	t.Run("enabled with unparseable pair", func(t *testing.T) {
		d := t.TempDir()
		c := base()
		c.TLS.Enabled = true
		c.TLS.CertFile = writeFile(t, d, "server.crt", "not a certificate")
		c.TLS.KeyFile = writeFile(t, d, "server.key", "not a key")
		expectErr(t, c.Validate(), "cannot load certificate pair")
	})
	t.Run("enabled with a valid pair", func(t *testing.T) {
		d := t.TempDir()
		cert, key := writeCertPair(t, d)
		c := base()
		c.TLS.Enabled = true
		c.TLS.CertFile = cert
		c.TLS.KeyFile = key
		expectNoErr(t, c.Validate())
	})
	t.Run("min_version below 1.2 rejected", func(t *testing.T) {
		c := base()
		c.TLS.MinVersion = "1.1"
		expectErr(t, c.Validate(), "min_version")
	})
	t.Run("min_version 1.2/1.3/empty accepted", func(t *testing.T) {
		for _, v := range []string{"1.2", "1.3", ""} {
			c := base()
			c.TLS.MinVersion = v
			expectNoErr(t, c.Validate())
		}
	})
}

// TestCheckAliasChains covers the §5.4 aliases bullet.
func TestCheckAliasChains(t *testing.T) {
	gw := Gateway{ID: "gateway-a", BaseURL: "https://a.invalid/v1"}
	t.Run("unknown gateway in chain", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{gw}
		c.Aliases = []Alias{{ID: "smart", Chain: []string{"gateway-b/model"}}}
		expectErr(t, c.Validate(), `unknown gateway "gateway-b"`)
	})
	t.Run("malformed chain element", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{gw}
		c.Aliases = []Alias{{ID: "smart", Chain: []string{"model-only"}}}
		expectErr(t, c.Validate(), `must be "gateway/model"`)
	})
	t.Run("empty chain", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{gw}
		c.Aliases = []Alias{{ID: "smart"}}
		expectErr(t, c.Validate(), "chain is required")
	})
	t.Run("valid chain passes", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{gw}
		c.Aliases = []Alias{{ID: "smart", Chain: []string{"gateway-a/model-pro", "gateway-a/model-flash"}}}
		expectNoErr(t, c.Validate())
	})
}

// TestCheckPrimaryGateways covers the §5.4 primary_gateway bullet.
func TestCheckPrimaryGateways(t *testing.T) {
	c := base()
	c.Gateways = []Gateway{
		{ID: "gateway-a", BaseURL: "https://a.invalid/v1"},
		{ID: "gateway-b", BaseURL: "https://b.invalid/v1"},
	}
	t.Run("primary in chain passes", func(t *testing.T) {
		c.Aliases = []Alias{{ID: "smart", Chain: []string{"gateway-a/m", "gateway-b/m"}, PrimaryGateway: strPtr("gateway-b")}}
		expectNoErr(t, c.Validate())
	})
	t.Run("primary not an existing gateway", func(t *testing.T) {
		c.Aliases = []Alias{{ID: "smart", Chain: []string{"gateway-a/m"}, PrimaryGateway: strPtr("gateway-x")}}
		expectErr(t, c.Validate(), "primary_gateway")
	})
	t.Run("existing gateway but not in chain", func(t *testing.T) {
		c.Aliases = []Alias{{ID: "smart", Chain: []string{"gateway-a/m"}, PrimaryGateway: strPtr("gateway-b")}}
		expectErr(t, c.Validate(), "primary_gateway")
	})
	t.Run("nil primary passes", func(t *testing.T) {
		c.Aliases = []Alias{{ID: "smart", Chain: []string{"gateway-a/m"}}}
		expectNoErr(t, c.Validate())
	})
}

// TestCheckAgentRouting covers the §5.4 agent_routing bullet.
func TestCheckAgentRouting(t *testing.T) {
	gw := Gateway{ID: "gateway-a", BaseURL: "https://a.invalid/v1"}
	al := Alias{ID: "smart", Chain: []string{"gateway-a/m"}}
	t.Run("unknown resolver name", func(t *testing.T) {
		c := base()
		c.AgentRouting.Resolvers = []string{"header_class", "bogus_resolver"}
		expectErr(t, c.Validate(), "unknown resolver")
	})
	t.Run("unknown tier in class_default_alias", func(t *testing.T) {
		c := base()
		c.Aliases = []Alias{al}
		c.AgentRouting.ClassDefaultAlias = map[string]string{"scout": "nosuch"}
		expectErr(t, c.Validate(), "unknown tier alias")
	})
	t.Run("unknown tier in agent_registry", func(t *testing.T) {
		c := base()
		c.Aliases = []Alias{al}
		c.AgentRouting.AgentRegistry = map[string]string{"explore": "nosuch"}
		expectErr(t, c.Validate(), "unknown tier alias")
	})
	t.Run("unknown proxy token class", func(t *testing.T) {
		c := base()
		c.ProxyTokens = []ProxyToken{{ID: "t", Class: strPtr("scout")}}
		expectErr(t, c.Validate(), "must be a key of agent_routing.class_default_alias")
	})
	t.Run("valid routing passes", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{gw}
		c.Aliases = []Alias{al}
		c.AgentRouting.ClassDefaultAlias = map[string]string{"scout": "smart"}
		c.AgentRouting.AgentRegistry = map[string]string{"explore": "smart"}
		c.ProxyTokens = []ProxyToken{
			{ID: "scout", Class: strPtr("scout")},
			{ID: "plain"}, // class nil = no class
		}
		expectNoErr(t, c.Validate())
	})
}

// TestCheckPolicy covers the §5.4 policy bullet.
func TestCheckPolicy(t *testing.T) {
	gw := Gateway{ID: "gateway-a", BaseURL: "https://a.invalid/v1"}
	t.Run("unknown budget scope", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{gw}
		c.Policy.Budgets = []Budget{{Scope: "gateway-x", DailyTokens: int64Ptr(1000)}}
		expectErr(t, c.Validate(), "unknown gateway")
	})
	t.Run("unknown allow_classes key", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{gw}
		c.Policy.AllowClasses = map[string][]string{"gateway-x": {"scout"}}
		expectErr(t, c.Validate(), "unknown gateway")
	})
	t.Run("bad on_exhausted", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{gw}
		c.Policy.OnExhausted = "explode"
		expectErr(t, c.Validate(), "on_exhausted")
	})
	t.Run("valid policy passes", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{gw}
		c.Policy = Policy{
			ExternalEnabled: true,
			OnExhausted:     "reject",
			Budgets:         []Budget{{Scope: "gateway-a", DailyTokens: int64Ptr(2000000), MonthlyCostUSD: float64Ptr(50)}},
			AllowClasses:    map[string][]string{"gateway-a": {"scout"}},
		}
		expectNoErr(t, c.Validate())
	})
	t.Run("empty on_exhausted means the default", func(t *testing.T) {
		c := base()
		c.Gateways = []Gateway{gw}
		c.Policy.OnExhausted = ""
		expectNoErr(t, c.Validate())
	})
}

// TestCheckPrices covers the prices bullet (N130): negative components
// are rejected on both bare and qualified keys — a negative price would
// make costUSD negative, lower monthlyCost and silently disable the
// monthly budget cap. Zero, positive and an empty map pass.
func TestCheckPrices(t *testing.T) {
	t.Run("negative components rejected on bare and qualified keys", func(t *testing.T) {
		cases := []struct {
			key   string
			price Price
			want  string
		}{
			{"model-pro", Price{InPerM: -1, OutPerM: 15, CachePerM: 0.3}, `prices["model-pro"]: negative in_per_m`},
			{"model-pro", Price{InPerM: 3, OutPerM: -15, CachePerM: 0.3}, `prices["model-pro"]: negative out_per_m`},
			{"model-pro", Price{InPerM: 3, OutPerM: 15, CachePerM: -0.3}, `prices["model-pro"]: negative cache_per_m`},
			{"gateway-a/model-pro", Price{InPerM: -1, OutPerM: 15, CachePerM: 0.3}, `prices["gateway-a/model-pro"]: negative in_per_m`},
			{"gateway-a/model-pro", Price{InPerM: 3, OutPerM: -15, CachePerM: 0.3}, `prices["gateway-a/model-pro"]: negative out_per_m`},
			{"gateway-a/model-pro", Price{InPerM: 3, OutPerM: 15, CachePerM: -0.3}, `prices["gateway-a/model-pro"]: negative cache_per_m`},
		}
		for _, tc := range cases {
			c := base()
			c.Prices = map[string]Price{tc.key: tc.price}
			expectErr(t, c.Validate(), tc.want)
		}
	})
	t.Run("error names the budget-cap consequence", func(t *testing.T) {
		c := base()
		c.Prices = map[string]Price{"gateway-a/model-pro": {InPerM: -1}}
		expectErr(t, c.Validate(), "negative prices would silently disable the monthly budget cap")
	})
	t.Run("multiple negative components all reported", func(t *testing.T) {
		c := base()
		c.Prices = map[string]Price{"gateway-a/model-pro": {InPerM: -1, OutPerM: -2, CachePerM: 0.3}}
		err := c.Validate()
		expectErr(t, err, `prices["gateway-a/model-pro"]: negative in_per_m`)
		expectErr(t, err, `prices["gateway-a/model-pro"]: negative out_per_m`)
	})
	t.Run("zero and positive accepted", func(t *testing.T) {
		c := base()
		c.Prices = map[string]Price{
			"gateway-a/model-pro":  {InPerM: 3, OutPerM: 15, CachePerM: 0.3},
			"gateway-b/model-free": {InPerM: 0, OutPerM: 0, CachePerM: 0},
			"model-small":          {InPerM: 0.05, OutPerM: 0.2},
		}
		expectNoErr(t, c.Validate())
	})
	t.Run("empty price map accepted", func(t *testing.T) {
		c := base()
		c.Prices = map[string]Price{}
		expectNoErr(t, c.Validate())
	})
}

// TestCheckToolPolicy covers the §5.4 tool_policy bullet.
func TestCheckToolPolicy(t *testing.T) {
	gw := Gateway{ID: "gateway-a", BaseURL: "https://a.invalid/v1"}
	al := Alias{ID: "smart", Chain: []string{"gateway-a/m"}}
	// full references a valid tool policy needs
	full := func() *Config {
		c := base()
		c.Gateways = []Gateway{gw}
		c.Aliases = []Alias{al}
		c.AgentRouting.ClassDefaultAlias = map[string]string{"scout": "smart"}
		return c
	}
	t.Run("nil tool policy passes", func(t *testing.T) {
		expectNoErr(t, base().Validate())
	})
	t.Run("bad mode", func(t *testing.T) {
		c := full()
		c.ToolPolicy = &ToolPolicy{Mode: "turbo"}
		expectErr(t, c.Validate(), "tool_policy.mode")
	})
	t.Run("bad on_blocked", func(t *testing.T) {
		c := full()
		c.ToolPolicy = &ToolPolicy{OnBlocked: "explode"}
		expectErr(t, c.Validate(), "tool_policy.on_blocked")
	})
	t.Run("bad unknown_tool", func(t *testing.T) {
		c := full()
		c.ToolPolicy = &ToolPolicy{UnknownTool: "panic"}
		expectErr(t, c.Validate(), "tool_policy.unknown_tool")
	})
	t.Run("empty enums mean the defaults", func(t *testing.T) {
		c := full()
		c.ToolPolicy = &ToolPolicy{}
		expectNoErr(t, c.Validate())
	})
	t.Run("rule scope gateway reference", func(t *testing.T) {
		c := full()
		c.ToolPolicy = &ToolPolicy{Rules: []ToolRule{{Scope: "gateway:nope", Tools: []string{"*"}, Action: "deny"}}}
		expectErr(t, c.Validate(), "unknown gateway")
	})
	t.Run("rule scope alias reference", func(t *testing.T) {
		c := full()
		c.ToolPolicy = &ToolPolicy{Rules: []ToolRule{{Scope: "alias:nope", Tools: []string{"*"}, Action: "deny"}}}
		expectErr(t, c.Validate(), "unknown alias")
	})
	t.Run("rule scope class reference", func(t *testing.T) {
		c := full()
		c.ToolPolicy = &ToolPolicy{Rules: []ToolRule{{Scope: "class:nope", Tools: []string{"*"}, Action: "deny"}}}
		expectErr(t, c.Validate(), "unknown class")
	})
	t.Run("rule scope unknown prefix", func(t *testing.T) {
		c := full()
		c.ToolPolicy = &ToolPolicy{Rules: []ToolRule{{Scope: "nonsense:x", Tools: []string{"*"}, Action: "deny"}}}
		expectErr(t, c.Validate(), "unknown scope prefix")
	})
	t.Run("rule scope without colon", func(t *testing.T) {
		c := full()
		c.ToolPolicy = &ToolPolicy{Rules: []ToolRule{{Scope: "gateway", Tools: []string{"*"}, Action: "deny"}}}
		expectErr(t, c.Validate(), "must be *")
	})
	t.Run("bad tool patterns", func(t *testing.T) {
		// The grammar is exact, prefix*, *suffix or * — a star inside
		// the name (the "*_delete*" shape used in the §5.3 example) is
		// NOT parseable per §5.4 and must be rejected.
		for _, pat := range []string{"fo*o", "**", "", "*a*", "*_delete*"} {
			c := full()
			c.ToolPolicy = &ToolPolicy{Rules: []ToolRule{{Scope: "*", Tools: []string{pat}, Action: "deny"}}}
			expectErr(t, c.Validate(), "invalid pattern")
		}
	})
	t.Run("bad rule action", func(t *testing.T) {
		c := full()
		c.ToolPolicy = &ToolPolicy{Rules: []ToolRule{{Scope: "*", Tools: []string{"*"}, Action: "destroy"}}}
		expectErr(t, c.Validate(), "action")
	})
	t.Run("valid policy passes", func(t *testing.T) {
		c := full()
		c.ToolPolicy = &ToolPolicy{
			Mode:        "enforce",
			OnBlocked:   "abort",
			UnknownTool: "deny",
			Limits: ToolLimits{
				PerRequest:     intPtr(50),
				PerSessionHour: intPtr(500),
				RepeatStreak:   intPtr(5),
			},
			Rules: []ToolRule{
				{Scope: "*", Tools: []string{"*"}, Action: "deny"},
				{Scope: "gateway:gateway-a", Tools: []string{"rm*", "*delete", "ssh"}, Action: "filter_request"},
				{Scope: "alias:smart", Tools: []string{"x*"}, Action: "allow"},
				{Scope: "class:scout", Tools: []string{"y"}, Action: "deny"},
				{Scope: "model:model-pro", Tools: []string{"z*"}, Action: "allow"},
			},
		}
		expectNoErr(t, c.Validate())
	})
}

// TestRelayURLLoopback pins the single §5.4 loopback predicate shared
// by the config validation and the relay client (registry N57 — the
// two enforcement points must not drift apart): the exact three-host
// set, with ports and IPv6 brackets transparent.
func TestRelayURLLoopback(t *testing.T) {
	tests := []struct {
		raw  string
		want bool
	}{
		{"ws://127.0.0.1:9000/tunnel", true},
		{"ws://localhost/tunnel", true},
		{"ws://[::1]:9000/tunnel", true},
		{"wss://relay.example.invalid/tunnel", false},
		{"ws://10.0.0.1:9000/tunnel", false},
		// Only 127.0.0.1 is in the set — not the whole 127/8.
		{"ws://127.0.0.2:9000/tunnel", false},
		{"ws://relay.local/tunnel", false},
		// An empty host is not a loopback host.
		{"ws:///tunnel", false},
	}
	for _, tc := range tests {
		u, err := url.Parse(tc.raw)
		if err != nil {
			t.Fatalf("parse %q: %v", tc.raw, err)
		}
		if got := RelayURLLoopback(u); got != tc.want {
			t.Errorf("RelayURLLoopback(%q) = %v, want %v", tc.raw, got, tc.want)
		}
	}
}

// TestCheckRelay covers the §5.4 relay bullet.
func TestCheckRelay(t *testing.T) {
	dir := t.TempDir()
	tok := writeSecret(t, dir, "relay.key", "relay-value")
	t.Run("url without tunnel token file", func(t *testing.T) {
		c := base()
		c.Relay.URL = "wss://relay.example.invalid/tunnel"
		expectErr(t, c.Validate(), "must both be set")
	})
	t.Run("tunnel token file without url", func(t *testing.T) {
		c := base()
		c.Relay.TunnelTokenFile = tok
		expectErr(t, c.Validate(), "must both be set")
	})
	t.Run("both set while disabled passes", func(t *testing.T) {
		c := base()
		c.Relay.URL = "ws://relay.example.invalid/tunnel"
		c.Relay.TunnelTokenFile = tok
		expectNoErr(t, c.Validate())
	})
	t.Run("enabled ws non-loopback rejected", func(t *testing.T) {
		c := base()
		c.Relay = Relay{Enabled: true, URL: "ws://relay.example.invalid/tunnel", TunnelTokenFile: tok, CAFile: "/etc/llm-hub/relay-ca.pem"}
		expectErr(t, c.Validate(), "loopback")
	})
	t.Run("enabled ws loopback accepted", func(t *testing.T) {
		for _, u := range []string{"ws://127.0.0.1:9000/tunnel", "ws://localhost:9000/tunnel", "ws://[::1]:9000/tunnel"} {
			c := base()
			c.Relay = Relay{Enabled: true, URL: u, TunnelTokenFile: tok}
			expectNoErr(t, c.Validate())
		}
	})
	t.Run("enabled wss without ca_file rejected", func(t *testing.T) {
		c := base()
		c.Relay = Relay{Enabled: true, URL: "wss://relay.example.invalid/tunnel", TunnelTokenFile: tok}
		expectErr(t, c.Validate(), "ca_file")
	})
	t.Run("enabled wss with ca_file accepted", func(t *testing.T) {
		c := base()
		c.Relay = Relay{Enabled: true, URL: "wss://relay.example.invalid/tunnel", TunnelTokenFile: tok, CAFile: "/etc/llm-hub/relay-ca.pem"}
		expectNoErr(t, c.Validate())
	})
	t.Run("enabled wss loopback needs no ca_file", func(t *testing.T) {
		c := base()
		c.Relay = Relay{Enabled: true, URL: "wss://127.0.0.1:9000/tunnel", TunnelTokenFile: tok}
		expectNoErr(t, c.Validate())
	})
	t.Run("enabled without url rejected", func(t *testing.T) {
		c := base()
		c.Relay = Relay{Enabled: true, TunnelTokenFile: tok}
		expectErr(t, c.Validate(), "relay.url is required")
	})
	t.Run("enabled non-ws scheme rejected", func(t *testing.T) {
		c := base()
		c.Relay = Relay{Enabled: true, URL: "https://relay.example.invalid/tunnel", TunnelTokenFile: tok}
		expectErr(t, c.Validate(), "scheme must be wss")
	})
}

// TestCheckAdminIPs covers the §5.4 admin_ips bullet.
func TestCheckAdminIPs(t *testing.T) {
	t.Run("invalid entries", func(t *testing.T) {
		for _, entry := range []string{"999.1.1.1", "not-an-ip", "", "10.0.0.0/33"} {
			c := base()
			c.AdminIPs = []string{entry}
			if entry == "" {
				expectErr(t, c.Validate(), "empty entry")
			} else {
				expectErr(t, c.Validate(), "not a valid IP address or CIDR")
			}
		}
	})
	t.Run("valid entries pass", func(t *testing.T) {
		c := base()
		c.AdminIPs = []string{"127.0.0.1", "10.0.0.0/8", "::1", "::1/128", "192.168.1.0/24"}
		expectNoErr(t, c.Validate())
	})
}

// TestCheckSessionTTL covers the §5.4 session_ttl_s rule: a negative
// value is a config error; 0 (the default — no forced expiry, owner
// directive 2026-12-31) and positive values pass.
func TestCheckSessionTTL(t *testing.T) {
	t.Run("negative rejected", func(t *testing.T) {
		c := base()
		c.SessionTTLS = -1
		expectErr(t, c.Validate(), "session_ttl_s -1: must not be negative")
	})
	t.Run("zero and positive pass", func(t *testing.T) {
		for _, ttl := range []int{0, 1, 3600, 43200} {
			c := base()
			c.SessionTTLS = ttl
			expectNoErr(t, c.Validate())
		}
	})
}

// TestMonitorAPKPathNoValidation covers the §5.4 monitor.apk_path
// bullet: a missing file is a runtime 404, never a startup failure.
func TestMonitorAPKPathNoValidation(t *testing.T) {
	c := base()
	c.Monitor.APKPath = strPtr("/nonexistent/llm-hub-monitor.apk")
	expectNoErr(t, c.Validate())
}

func TestEffectiveToolMode(t *testing.T) {
	c := base()
	if got := c.EffectiveToolMode(); got != "off" {
		t.Errorf("nil tool_policy: got %q, want off", got)
	}
	c.ToolPolicy = &ToolPolicy{}
	if got := c.EffectiveToolMode(); got != "observe" {
		t.Errorf("empty mode: got %q, want observe", got)
	}
	c.ToolPolicy = &ToolPolicy{Mode: "enforce"}
	if got := c.EffectiveToolMode(); got != "enforce" {
		t.Errorf("configured mode: got %q, want enforce", got)
	}
	c.ToolPolicy = &ToolPolicy{Mode: "off"}
	if got := c.EffectiveToolMode(); got != "off" {
		t.Errorf("configured off: got %q, want off", got)
	}
}

// richConfig builds a config exercising every block, for the atomic
// write round-trip.
func richConfig(t *testing.T) *Config {
	t.Helper()
	dir := t.TempDir()
	c := Defaults()
	c.TLS.Enabled = false
	c.Listen = "127.0.0.1:8095"
	c.SessionsMax = 42
	c.SessionTTLS = 3600
	c.MaxConcurrentRequests = 7
	c.AdminIPs = []string{"127.0.0.1", "10.0.0.0/8"}
	c.AdminTokenFile = strPtr(writeSecret(t, dir, "admin.token", "admin-value"))
	c.Gateways = []Gateway{{
		ID: "gateway-a", Name: "Gateway A", Kind: "openai",
		BaseURL:    "https://gateway-a.example.invalid/v1",
		APIKeyFile: strPtr(writeSecret(t, dir, "gateway-a.key", "gw-value")),
		Paid:       true, External: true, Enabled: true,
		TimeoutS: 30, ConnectTimeoutS: 3, MaxInflight: intPtr(8), Weight: 100,
		AllowClasses: []string{"scout"},
		// The hidden-models list (owner decision 2026-12-30) rides the
		// config snapshot: the round-trip tests below cover it verbatim.
		HiddenModels: []string{"gateway-a/model-alias-2", "model-alias-3"},
	}}
	c.Aliases = []Alias{{
		ID: "smart", Strategy: "weighted", Chain: []string{"gateway-a/model-pro"},
		PrimaryGateway: strPtr("gateway-a"),
		Session:        Session{Affinity: "off", TTLIdleS: 60, TTLMaxS: 3600},
	}}
	c.AgentRouting.ClassDefaultAlias = map[string]string{"scout": "smart"}
	c.AgentRouting.AgentRegistry = map[string]string{"explore": "smart"}
	c.ProxyTokens = []ProxyToken{{ID: "scout", TokenFile: writeSecret(t, dir, "scout.token", "scout-value"), Class: strPtr("scout")}}
	c.Policy.Budgets = []Budget{{Scope: "gateway-a", DailyTokens: int64Ptr(2000000), MonthlyCostUSD: float64Ptr(50)}}
	c.Policy.AllowClasses = map[string][]string{"gateway-a": {"scout"}}
	c.ToolPolicy = &ToolPolicy{
		Mode: "enforce", OnBlocked: "abort", UnknownTool: "deny",
		Limits: ToolLimits{PerRequest: intPtr(50), RepeatStreak: intPtr(5)},
		Rules:  []ToolRule{{Scope: "*", Tools: []string{"rm*"}, Action: "deny"}},
	}
	c.Prices = map[string]Price{"gateway-a/model-pro": {InPerM: 3, OutPerM: 15, CachePerM: 0.3}}
	c.Relay = Relay{
		Enabled: false, URL: "wss://relay.example.invalid/tunnel",
		TunnelTokenFile: writeSecret(t, dir, "relay.key", "relay-value"),
		CAFile:          "/etc/llm-hub/relay-ca.pem",
		HeartbeatS:      15, BackoffMinS: 1, BackoffMaxS: 60,
		ClientHeader: "X-Hub-Relay",
	}
	expectNoErr(t, c.Validate())
	return &c
}

// TestWriteAtomicRoundTrip covers the §17.2 acceptance case: atomic
// write round-trip (mode 0600, two-space indent, no leftover temp file,
// Load reproduces the config exactly).
func TestWriteAtomicRoundTrip(t *testing.T) {
	dir := t.TempDir()
	p := filepath.Join(dir, "config.json")
	c := richConfig(t)
	if err := WriteAtomic(p, c); err != nil {
		t.Fatalf("WriteAtomic: %v", err)
	}
	info, err := os.Stat(p)
	if err != nil {
		t.Fatalf("stat: %v", err)
	}
	if perm := info.Mode().Perm(); perm != 0o600 {
		t.Errorf("config file mode = %04o, want 0600", perm)
	}
	data, err := os.ReadFile(p)
	if err != nil {
		t.Fatalf("read: %v", err)
	}
	if !strings.Contains(string(data), "\n  \"listen\"") {
		t.Error("output is not two-space indented")
	}
	if len(data) == 0 || data[len(data)-1] != '\n' {
		t.Error("output does not end with a newline")
	}
	if _, err := os.Stat(p + ".tmp"); !os.IsNotExist(err) {
		t.Errorf("temp file left behind: %v", err)
	}
	c2, err := Load(p)
	expectNoErr(t, err)
	if !reflect.DeepEqual(c, c2) {
		t.Errorf("round-trip mismatch:\n got %+v\nwant %+v", c2, c)
	}
}

// TestWriteAtomicDefaultsRoundTrip checks that Defaults() survives a
// write + decode unchanged (empty slices/maps stay non-nil, nil pointers
// stay nil). decodeConfig is used because Defaults() itself does not
// pass Validate (TLS enabled without a certificate pair).
func TestWriteAtomicDefaultsRoundTrip(t *testing.T) {
	dir := t.TempDir()
	p := filepath.Join(dir, "config.json")
	c := Defaults()
	if err := WriteAtomic(p, &c); err != nil {
		t.Fatalf("WriteAtomic: %v", err)
	}
	data, err := os.ReadFile(p)
	expectNoErr(t, err)
	c2, err := decodeConfig(data)
	expectNoErr(t, err)
	if !reflect.DeepEqual(&c, c2) {
		t.Errorf("defaults round-trip mismatch:\n got %+v\nwant %+v", c2, c)
	}
	// The fragment must also decode cleanly through the strict path used
	// by Load for user files.
	_, err = decodeConfig(bytes.TrimSpace(data))
	expectNoErr(t, err)
}

// TestStreamIdleTimeoutField covers limits.stream_idle_timeout_s (owner
// directive 2026-12-31): the default when absent, the explicit value
// and the explicit 0 (disabled) through the decode path Load uses. The
// limits block carries no validation check (the existing pattern: the
// runtime reads the value — non-positive disables the idle cut, the
// gateway timeout_s stays the outer cap), so a negative value decodes
// cleanly and behaves as disabled.
func TestStreamIdleTimeoutField(t *testing.T) {
	// Absent: the default.
	c, err := decodeConfig([]byte(`{}`))
	expectNoErr(t, err)
	if c.Limits.StreamIdleTimeoutS != 120 {
		t.Errorf("stream_idle_timeout_s absent = %v, want the 120 default", c.Limits.StreamIdleTimeoutS)
	}
	// Explicit value.
	c, err = decodeConfig([]byte(`{"limits": {"stream_idle_timeout_s": 45}}`))
	expectNoErr(t, err)
	if c.Limits.StreamIdleTimeoutS != 45 {
		t.Errorf("stream_idle_timeout_s = %v, want 45", c.Limits.StreamIdleTimeoutS)
	}
	// Explicit 0: disabled — the decode keeps 0 (the runtime reads a
	// non-positive value as "idle check off").
	c, err = decodeConfig([]byte(`{"limits": {"stream_idle_timeout_s": 0}}`))
	expectNoErr(t, err)
	if c.Limits.StreamIdleTimeoutS != 0 {
		t.Errorf("stream_idle_timeout_s = %v, want 0 (disabled)", c.Limits.StreamIdleTimeoutS)
	}
	// Negative: decodes cleanly, behaves as disabled at runtime (the
	// limits block carries no validation check; a full Validate on the
	// defaults needs a TLS certificate pair, which this fragment has
	// none of — the existing decode-level pattern).
	c, err = decodeConfig([]byte(`{"limits": {"stream_idle_timeout_s": -5}}`))
	expectNoErr(t, err)
	if c.Limits.StreamIdleTimeoutS != -5 {
		t.Errorf("stream_idle_timeout_s = %v, want -5", c.Limits.StreamIdleTimeoutS)
	}
}
