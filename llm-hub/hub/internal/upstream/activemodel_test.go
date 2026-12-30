// activemodel_test.go — the rig state_url fetch (owner decision
// 2026-12-30): the active-only inventory source of a kind=rig gateway.
// The nested rig-web /api/state shape resolves the loaded model; every
// failure mode parks an error the projection falls back on; the optional
// state_ca_file pins the trust store of the fetch.

package upstream

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"
)

// rigStateClient builds a rig client over the given state URL/CA.
func rigStateClient(stateURL, caFile string) *Client {
	gw := testGateway("local-rig", "http://127.0.0.1:9/v1")
	gw.Kind = "rig"
	gw.StateURL = stateURL
	gw.StateCAFile = caFile
	return NewClient(gw, "")
}

// TestActiveModelParsesLoadedState: the active model is
// strata.engine.model_id, valid only when up=true and state="loaded";
// every other well-formed state resolves to "" with no error (the rig
// holds nothing — a state, not a failure).
func TestActiveModelParsesLoadedState(t *testing.T) {
	cases := []struct {
		name string
		body string
		want string
	}{
		{"loaded", loadedState, "model-b"},
		{"engine down", `{"strata":{"engine":{"up":false,"state":"down","model_id":""}}}`, ""},
		{"up but loading", `{"strata":{"engine":{"up":true,"state":"loading","model_id":"model-b"}}}`, ""},
		{"loaded without model id", `{"strata":{"engine":{"up":true,"state":"loaded","model_id":""}}}`, ""},
		{"no strata block", `{"ts":1.0}`, ""},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			srv := newRigWebServer(t, tc.body)
			c := rigStateClient(srv.server.URL+"/api/state", "")
			got, err := c.ActiveModel(context.Background())
			if err != nil {
				t.Fatalf("ActiveModel: %v", err)
			}
			if got != tc.want {
				t.Fatalf("ActiveModel = %q, want %q", got, tc.want)
			}
		})
	}
}

// TestActiveModelFetchErrors: transport errors, non-2xx statuses and
// malformed bodies are errors — the caller falls back to the
// health-gated discovered list.
func TestActiveModelFetchErrors(t *testing.T) {
	t.Run("transport error", func(t *testing.T) {
		srv := newRigWebServer(t, loadedState)
		url := srv.server.URL + "/api/state"
		srv.server.Close() // connections refused from here on
		if _, err := rigStateClient(url, "").ActiveModel(context.Background()); err == nil {
			t.Fatal("ActiveModel against a closed server: want an error, got nil")
		}
	})
	t.Run("500 status", func(t *testing.T) {
		srv := newRigWebServer(t, loadedState)
		srv.setFail(true)
		if _, err := rigStateClient(srv.server.URL+"/api/state", "").ActiveModel(context.Background()); err == nil {
			t.Fatal("ActiveModel against a 500 endpoint: want an error, got nil")
		}
	})
	t.Run("malformed body", func(t *testing.T) {
		srv := newRigWebServer(t, `{not json`)
		if _, err := rigStateClient(srv.server.URL+"/api/state", "").ActiveModel(context.Background()); err == nil {
			t.Fatal("ActiveModel against a malformed body: want an error, got nil")
		}
	})
}

// TestActiveModelUnconfigured: an empty state_url is a configuration
// gap, not a fetch — it errors without any network call (the base URL
// points at a live server that must stay untouched).
func TestActiveModelUnconfigured(t *testing.T) {
	srv := newRigWebServer(t, loadedState)
	c := rigStateClient("", "")
	c.gw.BaseURL = srv.server.URL + "/v1"
	if _, err := c.ActiveModel(context.Background()); err == nil {
		t.Fatal("ActiveModel without state_url: want an error, got nil")
	}
	if hits := srv.hits.Load(); hits != 0 {
		t.Fatalf("state endpoint hits = %d, want 0 (no state_url, no request)", hits)
	}
}

// TestActiveModelUnreadableCAFile: an unreadable state_ca_file parks
// the build error; every call reports it (the projection falls back).
func TestActiveModelUnreadableCAFile(t *testing.T) {
	srv := newRigWebServer(t, loadedState)
	c := rigStateClient(srv.server.URL+"/api/state", filepath.Join(t.TempDir(), "missing.pem"))
	for i := 0; i < 2; i++ {
		if _, err := c.ActiveModel(context.Background()); err == nil {
			t.Fatal("ActiveModel with an unreadable CA file: want an error, got nil")
		}
	}
	if hits := srv.hits.Load(); hits != 0 {
		t.Fatalf("state endpoint hits = %d, want 0 (the build failed before any request)", hits)
	}
}

// TestActiveModelPinnedCA: the state fetch trusts state_ca_file — the
// private rig CA. Against a server whose certificate the CA issued the
// fetch succeeds; against the same server with an unrelated CA it fails
// (the pin replaces the system trust for this fetch only).
func TestActiveModelPinnedCA(t *testing.T) {
	srvURL, caPath, wrongCAPath := newPinnedCAServer(t, loadedState)

	got, err := rigStateClient(srvURL, caPath).ActiveModel(context.Background())
	if err != nil {
		t.Fatalf("ActiveModel with the issuing CA: %v", err)
	}
	if got != "model-b" {
		t.Fatalf("ActiveModel = %q, want model-b", got)
	}
	if _, err := rigStateClient(srvURL, wrongCAPath).ActiveModel(context.Background()); err == nil {
		t.Fatal("ActiveModel with an unrelated CA: want a TLS error, got nil")
	}
}

// newPinnedCAServer starts an HTTPS server serving body at /api/state
// over a certificate issued by a freshly generated self-signed CA. It
// returns the server URL, the CA PEM path and the PEM path of an
// unrelated CA (for the negative pin test).
func newPinnedCAServer(t *testing.T, body string) (srvURL, caPath, wrongCAPath string) {
	t.Helper()
	caKey, caCert, caDER := newSelfSignedCA(t, "test-rig-ca")
	leafKey, leafDER := newServerLeaf(t, caKey, caCert)

	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/state" {
			t.Errorf("path = %q, want /api/state", r.URL.Path)
		}
		_, _ = io.WriteString(w, body)
	}))
	srv.TLS = &tls.Config{Certificates: []tls.Certificate{{
		Certificate: [][]byte{leafDER},
		PrivateKey:  leafKey,
	}}}
	srv.StartTLS()
	t.Cleanup(srv.Close)

	dir := t.TempDir()
	caPath = filepath.Join(dir, "rig-ca.pem")
	writePEM(t, caPath, caDER)
	wrongCAPath = filepath.Join(dir, "wrong-ca.pem")
	_, _, wrongDER := newSelfSignedCA(t, "unrelated-ca")
	writePEM(t, wrongCAPath, wrongDER)
	return srv.URL + "/api/state", caPath, wrongCAPath
}

// newSelfSignedCA generates a self-signed CA certificate; it returns
// its key, the parsed certificate and the DER encoding (for the PEM).
func newSelfSignedCA(t *testing.T, cn string) (*ecdsa.PrivateKey, *x509.Certificate, []byte) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("generate CA key: %v", err)
	}
	tmpl := x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: cn},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(24 * time.Hour),
		IsCA:                  true,
		KeyUsage:              x509.KeyUsageCertSign,
		BasicConstraintsValid: true,
	}
	der, err := x509.CreateCertificate(rand.Reader, &tmpl, &tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatalf("create CA certificate: %v", err)
	}
	cert, err := x509.ParseCertificate(der)
	if err != nil {
		t.Fatalf("parse CA certificate: %v", err)
	}
	return key, cert, der
}

// newServerLeaf generates a server certificate for 127.0.0.1 issued by
// the given CA; it returns the leaf key and the DER certificate.
func newServerLeaf(t *testing.T, caKey *ecdsa.PrivateKey, caCert *x509.Certificate) (*ecdsa.PrivateKey, []byte) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("generate leaf key: %v", err)
	}
	tmpl := x509.Certificate{
		SerialNumber: big.NewInt(2),
		Subject:      pkix.Name{CommonName: "127.0.0.1"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(24 * time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		IPAddresses:  []net.IP{net.ParseIP("127.0.0.1")},
	}
	der, err := x509.CreateCertificate(rand.Reader, &tmpl, caCert, &key.PublicKey, caKey)
	if err != nil {
		t.Fatalf("create leaf certificate: %v", err)
	}
	return key, der
}

// writePEM writes der as a PEM CERTIFICATE block at path.
func writePEM(t *testing.T, path string, der []byte) {
	t.Helper()
	if err := os.WriteFile(path, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}), 0o600); err != nil {
		t.Fatalf("write PEM %s: %v", path, err)
	}
}
