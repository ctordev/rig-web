package usage

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"math"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"llm-hub/internal/config"
	"llm-hub/internal/events"
)

// rigTestConfig is the poller test configuration: one enabled rig
// gateway with a state_url (the production shape — local-rig with the
// state pair configured), used by the tests that poll.
func rigTestConfig() *config.Config {
	return &config.Config{
		Gateways: []config.Gateway{
			{
				ID:              "gateway-a",
				Kind:            "rig",
				Enabled:         true,
				StateURL:        "https://rig.invalid/api/state",
				TimeoutS:        5,
				ConnectTimeoutS: 2,
			},
		},
	}
}

// newTestRigPoller builds a poller with the injectable fetch seam and
// a test-scale clock (the production constants stay 1 s / 5 s; the
// pollOnce cycle takes an explicit now, so the expiry math below is
// deterministic without any sleep).
func newTestRigPoller(t *testing.T, cfg config.Source, fetch rigFetcher) *rigPoller {
	t.Helper()
	p := &rigPoller{
		cfg:     cfg,
		fetch:   fetch,
		budget:  time.Second,
		expiry:  100 * time.Millisecond,
		perGW:   make(map[string]rigGwState),
		clients: make(map[string]rigStateClientEntry),
	}
	empty := make(map[string]*float64)
	p.published.Store(&empty)
	return p
}

// rigStateBody builds a minimal /api/state body carrying the engine
// fields and the answer rate; a nil rate emits "answer_tok_s": null
// (the absent-rate shape).
func rigStateBody(up bool, state, modelID string, rate *float64) []byte {
	rates := "null"
	if rate != nil {
		rates = fmt.Sprintf("%g", *rate)
	}
	return []byte(fmt.Sprintf(
		`{"strata":{"engine":{"up":%t,"state":%q,"model_id":%q},"monitor":{"rates":{"answer_tok_s":%s}}}}`,
		up, state, modelID, rates))
}

// setRigRatesForTest installs a published rig snapshot in the
// process-wide registry for the duration of the test and restores the
// previous registry value on cleanup (the buildPoint merge tests read
// it through loadRigRates).
func setRigRatesForTest(t *testing.T, rates map[string]*float64) {
	t.Helper()
	prev := activeRigPoll.Load()
	p := &rigPoller{
		perGW:   make(map[string]rigGwState),
		clients: make(map[string]rigStateClientEntry),
	}
	p.published.Store(&rates)
	activeRigPoll.Store(p)
	t.Cleanup(func() { activeRigPoll.Store(prev) })
}

// TestRigPollPublishesJoinedModelAfterEWMA pins the core contract: the
// first valid sample seeds the EWMA and publishes under the exact
// "gateway/model" join key; later samples blend with α=0.3 (the
// RATE-SMOOTH calming of the gray line).
func TestRigPollPublishesJoinedModelAfterEWMA(t *testing.T) {
	src := &fakeSource{cfg: rigTestConfig()}
	sample := 0.0
	fetch := func(ctx context.Context, gw config.Gateway) ([]byte, error) {
		if gw.ID != "gateway-a" {
			t.Errorf("fetched unexpected gateway %q", gw.ID)
		}
		sample += 100
		return rigStateBody(true, "loaded", "model-pro", &sample), nil
	}
	p := newTestRigPoller(t, src, fetch)
	ctx := context.Background()
	now := time.Now()

	// First sample: the EWMA seeds with the sample itself (100).
	p.pollOnce(ctx, now)
	v, ok := (*p.published.Load())["gateway-a/model-pro"]
	if !ok || v == nil || math.Abs(*v-100) > 1e-9 {
		t.Fatalf("published after seed = %v, want gateway-a/model-pro = 100", p.published.Load())
	}

	// Second sample (200): EWMA α=0.3 → 100 + 0.3×(200−100) = 130.
	p.pollOnce(ctx, now.Add(10*time.Millisecond))
	v, ok = (*p.published.Load())["gateway-a/model-pro"]
	if !ok || v == nil || math.Abs(*v-130) > 1e-9 {
		t.Fatalf("published after blend = %v, want 130 (EWMA α=0.3 toward 200)", p.published.Load())
	}

	// A failed poll holds the last value INSIDE the expiry window.
	calls := 0
	p2 := newTestRigPoller(t, src, func(ctx context.Context, gw config.Gateway) ([]byte, error) {
		calls++
		if calls == 1 {
			return rigStateBody(true, "loaded", "model-pro", ptr(80.0)), nil
		}
		return nil, errors.New("rig down")
	})
	p2.pollOnce(ctx, now)
	p2.pollOnce(ctx, now.Add(10*time.Millisecond))
	if v, ok := (*p2.published.Load())["gateway-a/model-pro"]; !ok || math.Abs(*v-80) > 1e-9 {
		t.Fatalf("hold-last failed: %v, want the held 80 (10 ms < the expiry)", p2.published.Load())
	}
}

// TestRigPollExpiresAfterStaleWindow pins the expiry contract: a
// gateway without a VALID sample for the expiry window (fetch failures
// AND engine up=false / state!="loaded") publishes nothing — the row
// keeps RigTokS omitted and the web draws a gap.
func TestRigPollExpiresAfterStaleWindow(t *testing.T) {
	src := &fakeSource{cfg: rigTestConfig()}
	body := rigStateBody(true, "loaded", "model-pro", ptr(80.0))
	down := rigStateBody(false, "loaded", "model-pro", ptr(80.0))
	loading := rigStateBody(true, "loading", "model-pro", ptr(80.0))
	fail := false
	fetch := func(ctx context.Context, gw config.Gateway) ([]byte, error) {
		if fail {
			return nil, errors.New("dial tcp: connection refused")
		}
		return body, nil
	}
	p := newTestRigPoller(t, src, fetch)
	ctx := context.Background()
	t0 := time.Now()

	p.pollOnce(ctx, t0) // valid: seeds 80
	if v, ok := (*p.published.Load())["gateway-a/model-pro"]; !ok || math.Abs(*v-80) > 1e-9 {
		t.Fatalf("published = %v, want 80", p.published.Load())
	}

	// Fetch failures: the value holds inside the window (30 ms < 100 ms)
	// and expires once past it (150 ms ≥ 100 ms since the last valid
	// sample).
	fail = true
	p.pollOnce(ctx, t0.Add(30*time.Millisecond))
	if _, ok := (*p.published.Load())["gateway-a/model-pro"]; !ok {
		t.Fatal("value expired too early (30 ms < the expiry window)")
	}
	p.pollOnce(ctx, t0.Add(150*time.Millisecond))
	if got := *p.published.Load(); len(got) != 0 {
		t.Fatalf("published = %v, want empty (expired after the stale window)", got)
	}

	// up=false makes the state stale the same way: it never publishes,
	// and a previously published value expires once the window runs out
	// (the fetch-failure path above pins the expiry clock).
	p3 := newTestRigPoller(t, src, func(ctx context.Context, gw config.Gateway) ([]byte, error) {
		return down, nil
	})
	p3.pollOnce(ctx, t0)
	if got := *p3.published.Load(); len(got) != 0 {
		t.Fatalf("published = %v, want empty (engine up=false never publishes)", got)
	}
	// state!="loaded" likewise.
	p4 := newTestRigPoller(t, src, func(ctx context.Context, gw config.Gateway) ([]byte, error) {
		return loading, nil
	})
	p4.pollOnce(ctx, t0)
	if got := *p4.published.Load(); len(got) != 0 {
		t.Fatalf("published = %v, want empty (state!=loaded never publishes)", got)
	}
}

// TestRigPollModelSwapResetsEWMA pins the model-swap rule: when the
// rig loads a different model, the new model's first sample seeds a
// fresh EWMA (no inheritance of the old rate) and the old join key
// disappears from the snapshot.
func TestRigPollModelSwapResetsEWMA(t *testing.T) {
	src := &fakeSource{cfg: rigTestConfig()}
	model := "model-pro"
	fetch := func(ctx context.Context, gw config.Gateway) ([]byte, error) {
		rate := 50.0
		if model == "model-new" {
			rate = 10.0 // the new model's own rate
		}
		return rigStateBody(true, "loaded", model, ptr(rate)), nil
	}
	p := newTestRigPoller(t, src, fetch)
	ctx := context.Background()
	now := time.Now()

	p.pollOnce(ctx, now)
	if v, ok := (*p.published.Load())["gateway-a/model-pro"]; !ok || math.Abs(*v-50) > 1e-9 {
		t.Fatalf("published = %v, want gateway-a/model-pro = 50", p.published.Load())
	}

	// Swap: the rig now serves model-new at 10 — the first sample of
	// the new model seeds exactly 10 (not a blend of 50).
	model = "model-new"
	p.pollOnce(ctx, now.Add(10*time.Millisecond))
	got := *p.published.Load()
	if v, ok := got["gateway-a/model-new"]; !ok || math.Abs(*v-10) > 1e-9 {
		t.Fatalf("published = %v, want gateway-a/model-new = 10 (the swap resets the EWMA)", got)
	}
	if _, ok := got["gateway-a/model-pro"]; ok {
		t.Fatalf("published = %v, want the old key gone after the swap", got)
	}
}

// TestRigPollSkipsNonRigGateways pins the poll predicate: only enabled
// kind=rig gateways with a state_url are polled; a disabled rig, a
// non-rig gateway with a state_url and a rig without a state_url are
// never fetched and never publish.
func TestRigPollSkipsNonRigGateways(t *testing.T) {
	src := &fakeSource{cfg: &config.Config{Gateways: []config.Gateway{
		{ID: "rig-disabled", Kind: "rig", Enabled: false, StateURL: "https://rig.invalid/api/state"},
		{ID: "gateway-b", Kind: "llama.cpp", Enabled: true, StateURL: "https://gw.invalid/api/state"},
		{ID: "rig-no-url", Kind: "rig", Enabled: true},
	}}}
	calls := 0
	fetch := func(ctx context.Context, gw config.Gateway) ([]byte, error) {
		calls++
		return rigStateBody(true, "loaded", "model-pro", ptr(1.0)), nil
	}
	p := newTestRigPoller(t, src, fetch)
	p.pollOnce(context.Background(), time.Now())
	if calls != 0 {
		t.Fatalf("fetch calls = %d, want 0 (no pollable gateway)", calls)
	}
	if got := *p.published.Load(); len(got) != 0 {
		t.Fatalf("published = %v, want empty", got)
	}

	// A gateway leaving the config drops its smoothing state: the
	// previously published row must not publish forever.
	src2 := &fakeSource{cfg: rigTestConfig()}
	p2 := newTestRigPoller(t, src2, func(ctx context.Context, gw config.Gateway) ([]byte, error) {
		return rigStateBody(true, "loaded", "model-pro", ptr(70.0)), nil
	})
	now := time.Now()
	p2.pollOnce(context.Background(), now)
	if _, ok := (*p2.published.Load())["gateway-a/model-pro"]; !ok {
		t.Fatal("gateway-a missing before the removal")
	}
	src2.cfg.Gateways = nil
	p2.pollOnce(context.Background(), now.Add(10*time.Millisecond))
	if got := *p2.published.Load(); len(got) != 0 {
		t.Fatalf("published = %v, want empty (the gateway left the config)", got)
	}
}

// TestParseRigStateValidity pins the parse contract: ONLY
// strata.engine.up / .state / .model_id and
// strata.monitor.rates.answer_tok_s are read; everything else makes
// the sample invalid (the gateway's state goes stale).
func TestParseRigStateValidity(t *testing.T) {
	cases := []struct {
		name  string
		body  string
		valid bool
	}{
		{"valid", `{"strata":{"engine":{"up":true,"state":"loaded","model_id":"m"},"monitor":{"rates":{"answer_tok_s":12.5}}}}`, true},
		{"idle engine publishes a reported 0", `{"strata":{"engine":{"up":true,"state":"loaded","model_id":"m"},"monitor":{"rates":{"answer_tok_s":0}}}}`, true},
		{"engine down", `{"strata":{"engine":{"up":false,"state":"loaded","model_id":"m"},"monitor":{"rates":{"answer_tok_s":12.5}}}}`, false},
		{"still loading", `{"strata":{"engine":{"up":true,"state":"loading","model_id":"m"},"monitor":{"rates":{"answer_tok_s":12.5}}}}`, false},
		{"no model id", `{"strata":{"engine":{"up":true,"state":"loaded","model_id":""},"monitor":{"rates":{"answer_tok_s":12.5}}}}`, false},
		{"rates absent", `{"strata":{"engine":{"up":true,"state":"loaded","model_id":"m"}}}`, false},
		{"rate absent", `{"strata":{"engine":{"up":true,"state":"loaded","model_id":"m"},"monitor":{"rates":{"answer_tok_s":null}}}}`, false},
		{"negative rate", `{"strata":{"engine":{"up":true,"state":"loaded","model_id":"m"},"monitor":{"rates":{"answer_tok_s":-1}}}}`, false},
		{"malformed body", `not json`, false},
		{"empty body", ``, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			_, _, valid := parseRigState([]byte(tc.body))
			if valid != tc.valid {
				t.Errorf("parseRigState(%s) valid = %v, want %v", tc.body, valid, tc.valid)
			}
		})
	}
}

// selfSignedCert generates a self-signed P-256 certificate for
// 127.0.0.1 (it acts as both leaf and pinned root — the same plumbing
// as the production CA-signed pair) and returns its PEM pair.
func selfSignedCert(t *testing.T) (certPEM, keyPEM []byte) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("generate key: %v", err)
	}
	tmpl := x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "rig-web test"},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(time.Hour),
		KeyUsage:              x509.KeyUsageDigitalSignature | x509.KeyUsageCertSign,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		BasicConstraintsValid: true,
		IsCA:                  true,
		IPAddresses:           []net.IP{net.ParseIP("127.0.0.1")},
	}
	der, err := x509.CreateCertificate(rand.Reader, &tmpl, &tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatalf("create certificate: %v", err)
	}
	keyDER, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		t.Fatalf("marshal key: %v", err)
	}
	certPEM = pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	keyPEM = pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER})
	return certPEM, keyPEM
}

// TestRigStateHTTPPinnedCA exercises the production fetcher against a
// local TLS server with a GENERATED CA (the self-signed certificate
// pins as its own root): the pinned-CA plumbing of
// upstream.Client.buildStateClient works end to end, and an
// untrusted CA file parks a fetch error (no crash, no body).
func TestRigStateHTTPPinnedCA(t *testing.T) {
	certPEM, keyPEM := selfSignedCert(t)
	keyPair, err := tls.X509KeyPair(certPEM, keyPEM)
	if err != nil {
		t.Fatalf("key pair: %v", err)
	}
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/state" {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		fmt.Fprint(w, `{"strata":{"engine":{"up":true,"state":"loaded","model_id":"m"},"monitor":{"rates":{"answer_tok_s":12.5}}}}`)
	}))
	srv.TLS = &tls.Config{
		Certificates: []tls.Certificate{keyPair},
		MinVersion:   tls.VersionTLS12,
	}
	srv.StartTLS()
	defer srv.Close()

	dir := t.TempDir()
	caPath := filepath.Join(dir, "ca.pem")
	if err := os.WriteFile(caPath, certPEM, 0o600); err != nil {
		t.Fatalf("write ca: %v", err)
	}
	gw := config.Gateway{ID: "gateway-a", StateURL: srv.URL + "/api/state", StateCAFile: caPath, TimeoutS: 5, ConnectTimeoutS: 2}
	p := &rigPoller{clients: make(map[string]rigStateClientEntry)}

	body, err := p.fetchState(context.Background(), gw)
	if err != nil {
		t.Fatalf("fetchState with the pinned CA: %v", err)
	}
	if _, tokS, valid := parseRigState(body); !valid || tokS != 12.5 {
		t.Fatalf("fetched body = %s (valid=%v, rate=%v), want valid with rate 12.5", body, valid, tokS)
	}

	// An untrusted CA file fails the handshake: a parked error, not a
	// crash (the expiry logic drops the value).
	otherCert, _ := selfSignedCert(t)
	wrongPath := filepath.Join(dir, "wrong.pem")
	if err := os.WriteFile(wrongPath, otherCert, 0o600); err != nil {
		t.Fatalf("write wrong ca: %v", err)
	}
	gw.StateCAFile = wrongPath
	if _, err := p.fetchState(context.Background(), gw); err == nil {
		t.Fatal("fetchState with an untrusted CA: want an error, got nil")
	}

	// An unreadable CA file parks like any other configuration error.
	gw.StateCAFile = filepath.Join(dir, "missing.pem")
	if _, err := p.fetchState(context.Background(), gw); err == nil {
		t.Fatal("fetchState with a missing CA file: want an error, got nil")
	}
}

// TestRigTokSOmitemptyAbsentWhenStale pins the wire contract of the
// new field: a stale rig state omits rig_tok_s entirely (absent ≠ 0 —
// old consumers read fields by name and see nothing), while a reported
// 0 (a loaded but idle engine) publishes as 0.
func TestRigTokSOmitemptyAbsentWhenStale(t *testing.T) {
	body, err := json.Marshal(events.ModelValues{ID: "gateway-a/model-pro"})
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	if strings.Contains(string(body), "rig_tok_s") {
		t.Fatalf("marshalled = %s, want no rig_tok_s key when stale", body)
	}

	zero := 0.0
	body, err = json.Marshal(events.ModelValues{ID: "gateway-a/model-pro", RigTokS: &zero})
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	if !strings.Contains(string(body), `"rig_tok_s":0`) {
		t.Fatalf("marshalled = %s, want rig_tok_s:0 for a reported zero", body)
	}
}
