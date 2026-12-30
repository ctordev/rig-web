package upstream

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"strings"
	"sync"
	"time"

	"llm-hub/internal/config"
)

// Fallbacks for the §5.2 timeout defaults: a non-positive value in a
// gateway entry must never mean "no timeout" on the proxy path.
const (
	defaultTimeoutS        = 120.0
	defaultConnectTimeoutS = 5.0
)

// maxModelListBytes bounds the /models response read during discovery;
// a model list larger than this is pathological, not a real gateway.
const maxModelListBytes = 1 << 20 // 1 MiB

// maxRigStateBytes bounds the /api/state response read for a rig
// gateway (§8.4); the payload is two small fields.
const maxRigStateBytes = 1 << 16 // 64 KiB

// Client is one HTTP client for one gateway (plan §3.2): its own
// transport (keep-alive, tuned idle pool, TLS 1.2 floor per §14.1),
// its own timeouts and its own API key.
//
// Every call makes exactly one attempt: retries and failover belong to
// the router (§6.2), never to this client.
type Client struct {
	gw   config.Gateway
	key  string
	http *http.Client

	// stateOnce guards the lazy build of the state client (the
	// state_url fetch, owner decision 2026-12-30); stateErr carries
	// the build error (an unreadable state_ca_file) when set.
	stateOnce sync.Once
	state     *http.Client
	stateErr  error
}

// NewClient builds one HTTP client for a gateway (keep-alive, tuned
// transport, timeouts from the gateway entry).
func NewClient(gw config.Gateway, key string) *Client {
	transport := &http.Transport{
		DialContext: (&net.Dialer{
			// connect_timeout_s bounds connection establishment (§5.2).
			Timeout:   secondsOr(gw.ConnectTimeoutS, defaultConnectTimeoutS),
			KeepAlive: 30 * time.Second,
		}).DialContext,
		MaxIdleConns:          64,
		MaxIdleConnsPerHost:   8,
		IdleConnTimeout:       90 * time.Second,
		TLSHandshakeTimeout:   10 * time.Second,
		ExpectContinueTimeout: time.Second,
		TLSClientConfig: &tls.Config{
			// §14.1: TLS 1.2 is the floor; nothing older is negotiated.
			MinVersion: tls.VersionTLS12,
		},
	}
	return &Client{
		gw:  gw,
		key: key,
		http: &http.Client{
			Transport: transport,
			// timeout_s is the total request timeout, body reads
			// included (§5.2); streaming is cut off at the deadline.
			Timeout: secondsOr(gw.TimeoutS, defaultTimeoutS),
		},
	}
}

// Chat sends POST <base_url>/chat/completions with the raw body —
// exactly one attempt, no retries. Authorization is set from key
// (omitted when empty).
//
// The caller owns the returned response and must close resp.Body; the
// body streams straight through from the gateway (SSE included).
// Non-2xx statuses are returned as-is — retry and failover decisions
// (health.retry_statuses, §6.2) are the router's job.
func (c *Client) Chat(ctx context.Context, body []byte) (*http.Response, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.urlFor("chat/completions"), bytes.NewReader(body))
	if err != nil {
		return nil, fmt.Errorf("upstream: build chat request for %s: %w", c.gw.ID, err)
	}
	req.Header.Set("Content-Type", "application/json")
	if c.key != "" {
		req.Header.Set("Authorization", "Bearer "+c.key)
	}
	resp, err := c.http.Do(req)
	if err != nil {
		return nil, fmt.Errorf("upstream: chat %s: %w", c.gw.ID, err)
	}
	return resp, nil
}

// ListModels sends GET <base_url>/models and parses the model list
// (§8.1): data[].id plus data[].context_length when present.
// Non-2xx statuses (5xx included) and transport errors are errors;
// the discovery loop turns them into the stale marker of the cache.
func (c *Client) ListModels(ctx context.Context) ([]ModelInfo, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.urlFor("models"), nil)
	if err != nil {
		return nil, fmt.Errorf("upstream: build models request for %s: %w", c.gw.ID, err)
	}
	if c.key != "" {
		req.Header.Set("Authorization", "Bearer "+c.key)
	}
	resp, err := c.http.Do(req)
	if err != nil {
		return nil, fmt.Errorf("upstream: models %s: %w", c.gw.ID, err)
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		return nil, fmt.Errorf("upstream: models %s: unexpected status %d", c.gw.ID, resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, maxModelListBytes+1))
	if err != nil {
		return nil, fmt.Errorf("upstream: read models %s: %w", c.gw.ID, err)
	}
	if len(body) > maxModelListBytes {
		return nil, fmt.Errorf("upstream: models %s: response exceeds %d bytes", c.gw.ID, maxModelListBytes)
	}
	var payload struct {
		Data []struct {
			ID            string `json:"id"`
			ContextLength int64  `json:"context_length"`
		} `json:"data"`
	}
	if err := json.Unmarshal(body, &payload); err != nil {
		return nil, fmt.Errorf("upstream: parse models %s: %w", c.gw.ID, err)
	}
	models := make([]ModelInfo, 0, len(payload.Data))
	for _, item := range payload.Data {
		if item.ID == "" {
			continue // an entry without an id is not routable
		}
		models = append(models, ModelInfo{ID: item.ID, ContextLength: item.ContextLength})
	}
	return models, nil
}

// RigState sends GET <scheme+host of base_url>/api/state (rig only,
// plan §8.4): the rig engine state lives at the host root, not under
// the base_url path. The state endpoint is unauthenticated; no key is
// sent with it.
//
// Any transport error yields the engine-down state (EngineUp=false)
// together with the error; a non-2xx status or a malformed body does
// the same. The caller can use the state alone: EngineUp=false means
// the rig engine is down.
func (c *Client) RigState(ctx context.Context) (RigState, error) {
	base, err := url.Parse(c.gw.BaseURL)
	if err != nil {
		return RigState{}, fmt.Errorf("upstream: rig state %s: parse base_url: %w", c.gw.ID, err)
	}
	stateURL := base.Scheme + "://" + base.Host + "/api/state"
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, stateURL, nil)
	if err != nil {
		return RigState{}, fmt.Errorf("upstream: rig state %s: build request: %w", c.gw.ID, err)
	}
	resp, err := c.http.Do(req)
	if err != nil {
		// Transport error: the engine is treated as down (§8.4).
		return RigState{}, fmt.Errorf("upstream: rig state %s: %w", c.gw.ID, err)
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		return RigState{}, fmt.Errorf("upstream: rig state %s: unexpected status %d", c.gw.ID, resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, maxRigStateBytes))
	if err != nil {
		return RigState{}, fmt.Errorf("upstream: rig state %s: read body: %w", c.gw.ID, err)
	}
	var state struct {
		EngineUp    bool   `json:"engine_up"`
		LoadedModel string `json:"loaded_model"`
	}
	if err := json.Unmarshal(body, &state); err != nil {
		return RigState{}, fmt.Errorf("upstream: rig state %s: parse body: %w", c.gw.ID, err)
	}
	return RigState{EngineUp: state.EngineUp, LoadedModel: state.LoadedModel}, nil
}

// ActiveModel fetches the gateway's state_url endpoint and resolves
// the model the rig currently holds (owner decision 2026-12-30 — the
// active-only inventory source of a kind=rig gateway).
//
// The endpoint is the rig-web /api/state snapshot: the active model is
// strata.engine.model_id, valid only when strata.engine.up is true and
// strata.engine.state is "loaded"; every other well-formed state (the
// engine down, still loading, no model id) resolves to "" — the rig
// holds nothing. Transport errors, TLS failures, timeouts, non-2xx
// statuses and malformed bodies are errors: the caller falls back to
// the health-gated discovered list (Discovery.ProjectActive documents
// the order).
//
// state_ca_file pins the trust store of this fetch only (the private
// rig CA, pinned like the relay CA); an empty state_ca_file keeps the
// system trust. An empty state_url is a configuration gap, not a
// fetch: it errors without any network call. No API key is sent — the
// state endpoint is unauthenticated.
func (c *Client) ActiveModel(ctx context.Context) (string, error) {
	if c.gw.StateURL == "" {
		return "", fmt.Errorf("upstream: rig state %s: state_url is not configured", c.gw.ID)
	}
	c.stateOnce.Do(c.buildStateClient)
	if c.stateErr != nil {
		return "", fmt.Errorf("upstream: rig state %s: %w", c.gw.ID, c.stateErr)
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.gw.StateURL, nil)
	if err != nil {
		return "", fmt.Errorf("upstream: rig state %s: build request: %w", c.gw.ID, err)
	}
	resp, err := c.state.Do(req)
	if err != nil {
		return "", fmt.Errorf("upstream: rig state %s: %w", c.gw.ID, err)
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		return "", fmt.Errorf("upstream: rig state %s: unexpected status %d", c.gw.ID, resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, maxRigStateBytes))
	if err != nil {
		return "", fmt.Errorf("upstream: rig state %s: read body: %w", c.gw.ID, err)
	}
	var state struct {
		Strata struct {
			Engine struct {
				Up      bool   `json:"up"`
				State   string `json:"state"`
				ModelID string `json:"model_id"`
			} `json:"engine"`
		} `json:"strata"`
	}
	if err := json.Unmarshal(body, &state); err != nil {
		return "", fmt.Errorf("upstream: rig state %s: parse body: %w", c.gw.ID, err)
	}
	eng := state.Strata.Engine
	if !eng.Up || eng.State != "loaded" {
		return "", nil // the engine holds no loaded model
	}
	return eng.ModelID, nil
}

// buildStateClient builds the dedicated state fetch client: the same
// timeout discipline as the gateway client, plus the pinned CA pool
// when state_ca_file is set (the private rig CA; the system trust
// store stays untouched for the gateway traffic). The build runs once,
// lazily, on the first ActiveModel call; a failure parks in stateErr
// and every later call reports it (the projection falls back).
func (c *Client) buildStateClient() {
	tlsCfg := &tls.Config{
		// §14.1: TLS 1.2 is the floor; nothing older is negotiated.
		MinVersion: tls.VersionTLS12,
	}
	if c.gw.StateCAFile != "" {
		pem, err := os.ReadFile(c.gw.StateCAFile)
		if err != nil {
			c.stateErr = fmt.Errorf("read state_ca_file: %w", err)
			return
		}
		pool := x509.NewCertPool()
		if !pool.AppendCertsFromPEM(pem) {
			c.stateErr = errors.New("state_ca_file carries no PEM certificate")
			return
		}
		tlsCfg.RootCAs = pool
	}
	c.state = &http.Client{
		Transport: &http.Transport{
			DialContext: (&net.Dialer{
				Timeout:   secondsOr(c.gw.ConnectTimeoutS, defaultConnectTimeoutS),
				KeepAlive: 30 * time.Second,
			}).DialContext,
			MaxIdleConnsPerHost:   4,
			IdleConnTimeout:       90 * time.Second,
			TLSHandshakeTimeout:   10 * time.Second,
			ExpectContinueTimeout: time.Second,
			TLSClientConfig:       tlsCfg,
		},
		Timeout: secondsOr(c.gw.TimeoutS, defaultTimeoutS),
	}
}

// urlFor joins the gateway base URL with a path segment, tolerating a
// trailing slash on base_url.
func (c *Client) urlFor(path string) string {
	return strings.TrimRight(c.gw.BaseURL, "/") + "/" + path
}

// closeIdle releases the idle keep-alive connections of the client
// transport; the manager calls it when a client is dropped or replaced
// by Apply.
func (c *Client) closeIdle() {
	if tr, ok := c.http.Transport.(*http.Transport); ok {
		tr.CloseIdleConnections()
	}
}

// secondsOr converts a §5.2 seconds field to a duration, falling back
// to def when the value is non-positive.
func secondsOr(seconds, def float64) time.Duration {
	if seconds <= 0 {
		seconds = def
	}
	return time.Duration(seconds * float64(time.Second))
}
