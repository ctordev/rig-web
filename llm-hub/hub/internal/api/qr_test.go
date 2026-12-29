// qr_test.go — the provisioning QR payloads (§11.5, B.15): the only
// endpoints that return a credential value in clear, admin scope only.

package api

import (
	"net/http"
	"os"
	"path/filepath"
	"testing"

	"llm-hub/internal/config"
)

func TestQRLan(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	resp := ts.do("GET", "http://example.com/api/qr/lan", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/qr/lan = %d, want 200", resp.status)
	}
	var payload qrLanJSON
	decode(t, resp, &payload)
	if payload.V != 1 {
		t.Fatalf("v = %d, want 1", payload.V)
	}
	// The server origin is the HTTPS origin of the request Host.
	if payload.Server != "https://example.com" {
		t.Fatalf("server = %q, want https://example.com", payload.Server)
	}
	// The token is the monitor token in clear (§11.5: the one place
	// the credential travels).
	if payload.Token != testMonitorToken {
		t.Fatal("qr/lan does not carry the monitor token")
	}
}

func TestQRRelay(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	// No relay configured: 404.
	if r := ts.do("GET", "/api/qr/relay", nil, ts.adminHdr()); r.status != http.StatusNotFound {
		t.Fatalf("qr/relay without relay = %d, want 404", r.status)
	}

	// With a relay URL: the origin derives from the tunnel URL (same
	// host:port, path dropped), the header comes from the config.
	// A configured relay URL requires the tunnel token file (§5.4).
	dir := t.TempDir()
	tunnelToken := filepath.Join(dir, "tunnel.token")
	if err := os.WriteFile(tunnelToken, []byte("test-tunnel-token-value"), 0o600); err != nil {
		t.Fatalf("write tunnel token: %v", err)
	}
	ts2 := newStack(t, stackOpts{mutate: func(cfg *config.Config) {
		cfg.Relay.URL = "wss://relay.example.invalid/tunnel"
		cfg.Relay.TunnelTokenFile = tunnelToken
		cfg.Relay.ClientHeader = "X-Custom-Relay"
	}})
	resp := ts2.do("GET", "/api/qr/relay", nil, ts2.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/qr/relay = %d, want 200 (body %q)", resp.status, resp.body)
	}
	var payload qrRelayJSON
	decode(t, resp, &payload)
	if payload.V != 1 || payload.Relay != "https://relay.example.invalid" {
		t.Fatalf("relay payload = %+v", payload)
	}
	if payload.Token != testMonitorToken {
		t.Fatal("qr/relay does not carry the shared token")
	}
	if payload.Header != "X-Custom-Relay" {
		t.Fatalf("header = %q, want X-Custom-Relay", payload.Header)
	}

	// The default client header is X-Hub-Relay (§5.2).
	ts3 := newStack(t, stackOpts{mutate: func(cfg *config.Config) {
		cfg.Relay.URL = "wss://relay.example.invalid:9443/tunnel"
		cfg.Relay.TunnelTokenFile = tunnelToken
	}})
	resp = ts3.do("GET", "/api/qr/relay", nil, ts3.adminHdr())
	decode(t, resp, &payload)
	if payload.Relay != "https://relay.example.invalid:9443" {
		t.Fatalf("relay origin = %q", payload.Relay)
	}
	if payload.Header != "X-Hub-Relay" {
		t.Fatalf("default header = %q, want X-Hub-Relay", payload.Header)
	}
}

func TestQRRequiresMonitorToken(t *testing.T) {
	ts := newStack(t, stackOpts{noMonitor: true})
	for _, target := range []string{"/api/qr/lan", "/api/qr/relay"} {
		r := ts.do("GET", target, nil, ts.adminHdr())
		if r.status != http.StatusServiceUnavailable {
			t.Fatalf("%s without monitor token = %d, want 503", target, r.status)
		}
		var eb ErrorBody
		decode(t, r, &eb)
		if eb.Error != "no_monitor_token" {
			t.Fatalf("%s error code = %q, want no_monitor_token", target, eb.Error)
		}
	}
}

func TestQRRequiresAdmin(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	// The monitor token never unlocks the QR endpoints.
	if r := ts.do("GET", "/api/qr/lan", nil, ts.monitorHdr()); r.status != http.StatusUnauthorized {
		t.Fatalf("qr/lan with monitor token = %d, want 401", r.status)
	}
	if r := ts.do("GET", "/api/qr/lan", nil, nil); r.status != http.StatusUnauthorized {
		t.Fatalf("qr/lan without credential = %d, want 401", r.status)
	}
}
