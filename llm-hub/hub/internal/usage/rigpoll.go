// rigpoll.go — the gray rig-line rate poller (T-M, owner directive
// 2026-12-31): the hub dashboard chart draws the rig-side answer rate
// as a second (gray) series next to the hub-measured amber line. ONE
// shared loop polls the state_url of every enabled kind=rig gateway at
// 1 s cadence, smooths rates.answer_tok_s per gateway with an EWMA
// (α=0.3), holds the last value between polls and expires it after 5 s
// without a valid sample. buildPoint merges the value into the model
// row the rig currently serves (exact "gateway/model" key match);
// every other row keeps RigTokS nil and the web draws a gap.
//
// No new configuration (T-M contract): the poll reuses the existing
// state_url + state_ca_file pair of each rig gateway — the same pair
// the active-only inventory polls (owner decision 2026-12-30). A
// gateway without state_url (or a disabled/non-rig one) contributes
// nothing; the discovery predicate gates the poll.
//
// Degradation (T-M contract): the poller runs on its own goroutine and
// never touches the request path. Fetch, parse and TLS errors park
// silently — the value simply expires after rigPollExpiry and the
// field is absent (the project rule: engine stopped, never a 500). A
// panic inside a poll cycle is recovered and logged; the hub never
// crashes because of the poller.
//
// Hot path (T-M contract): the merge in buildPoint is the atomic
// snapshot load plus a map lookup and a pointer copy per model row —
// no allocation beyond what the sampler already does. The poller does
// its own HTTP work off the request path and publishes an immutable
// snapshot map (once per cycle) that the sampler reads lock-free.
//
// Wiring: the composition root calls StartRigPoll once (main.go, the
// background starts); the published snapshot is process-wide because
// the composition root constructs exactly one journal.

package usage

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"io"
	"math"
	"net"
	"net/http"
	"os"
	"sync"
	"sync/atomic"
	"time"

	"llm-hub/internal/config"
)

const (
	// rigPollInterval is the poll cadence: 1 s matches the rig's own
	// rate window (strata.monitor.rates.answer_window_s = 1.0) —
	// faster polling adds no information, slower adds lag (T-M design).
	rigPollInterval = time.Second
	// rigPollFetchBudget bounds ONE state fetch (dial, TLS handshake
	// and body included): a hanging rig-web must not stall the shared
	// loop. The hold-last + expiry logic covers the gap a missed poll
	// leaves behind.
	rigPollFetchBudget = 2 * time.Second
	// rigPollExpiry is the staleness deadline: without a VALID sample
	// for this long (fetch failure, malformed body, engine down, state
	// not "loaded") the gateway's rate expires and RigTokS is omitted.
	rigPollExpiry = 5 * time.Second
	// rigEWMAAlpha is the smoothing factor of the hub-side EWMA
	// (α=0.3 → τ ≈ 2.8 s at the 1 s poll cadence). Lowered from 0.5 by
	// the RATE-SMOOTH directive (owner, 2026-12-31) so the gray rig line
	// calms consistently with the amber publish-side smoothing (τ=2 s):
	// the rig value is already a 1 s mean; the EWMA suppresses
	// single-sample spikes without the visible jumps of α=0.5 (T-M design).
	rigEWMAAlpha = 0.3
	// maxRigStatePollBytes bounds the state body read (the
	// maxRigStateBytes precedent of upstream/client.go: the payload is
	// a few small fields — the live one is ~19 KB).
	maxRigStatePollBytes = 1 << 16 // 64 KiB
	// The state client defaults mirror the §5.2 timeout defaults of
	// upstream/client.go (a non-positive gateway value never means "no
	// timeout"); the per-fetch context budget is the effective cap.
	rigStateDefaultTimeoutS        = 120.0
	rigStateDefaultConnectTimeoutS = 5.0
)

// rigStatePayload is the projection of the rig-web /api/state snapshot
// the poller reads — ONLY these fields (T-M contract); everything else
// in the body is ignored. AnswerTokS is a pointer to tell "absent"
// (stale) from a reported 0 (a loaded but idle engine).
type rigStatePayload struct {
	Strata struct {
		Engine struct {
			Up      bool   `json:"up"`
			State   string `json:"state"`
			ModelID string `json:"model_id"`
		} `json:"engine"`
		Monitor struct {
			Rates struct {
				AnswerTokS *float64 `json:"answer_tok_s"`
			} `json:"rates"`
		} `json:"monitor"`
	} `json:"strata"`
}

// parseRigState projects the raw body and validates the sample. A
// sample is valid ONLY when the engine is up, the state is "loaded",
// the model id is non-empty and rates.answer_tok_s is present, finite
// and non-negative; anything else makes the gateway's state stale
// (the expiry clock keeps the previous value until it runs out).
func parseRigState(body []byte) (modelID string, tokS float64, valid bool) {
	var sp rigStatePayload
	if err := json.Unmarshal(body, &sp); err != nil {
		return "", 0, false
	}
	eng := sp.Strata.Engine
	if !eng.Up || eng.State != "loaded" || eng.ModelID == "" {
		return "", 0, false
	}
	rate := sp.Strata.Monitor.Rates.AnswerTokS
	if rate == nil || math.IsNaN(*rate) || math.IsInf(*rate, 0) || *rate < 0 {
		return "", 0, false
	}
	return eng.ModelID, *rate, true
}

// rigGwState is the per-gateway smoothing state of the poller.
type rigGwState struct {
	modelID   string    // the loaded model the EWMA tracks
	ewma      float64   // the smoothed rates.answer_tok_s
	hasSample bool      // at least one valid sample has landed
	lastValid time.Time // arrival of the last valid sample (expiry clock)
}

// rigFetcher fetches the raw body of one gateway's state_url. The
// production implementation is (*rigPoller).fetchState (pinned-CA
// client); tests inject a fake — the single seam of the poller.
type rigFetcher func(ctx context.Context, gw config.Gateway) ([]byte, error)

// rigStateClientEntry is a cached pinned-CA state client plus the
// configuration it was built from; a configuration change rebuilds it.
type rigStateClientEntry struct {
	caFile   string
	timeoutS float64
	connectS float64
	client   *http.Client
}

// rigPoller polls the state_url endpoints of the rig gateways and
// publishes the smoothed joined rates.
type rigPoller struct {
	cfg   config.Source
	fetch rigFetcher

	// interval/budget/expiry default to the package constants; the
	// tests shrink them (the Journal.samplerInterval precedent).
	interval time.Duration
	budget   time.Duration
	expiry   time.Duration

	// published is the latest joined snapshot: "gateway/model" → the
	// smoothed rig rate. The poller REPLACES the map once per cycle
	// and buildPoint loads the pointer — no lock and no allocation on
	// the read side. Published floats are immutable once stored (a new
	// sample allocates a new float), so old ring points keep their
	// value and buildPoint only copies the pointers.
	published atomic.Pointer[map[string]*float64]

	// mu guards perGW (the smoothing state) and clients (the cached
	// pinned-CA state clients).
	mu      sync.Mutex
	perGW   map[string]rigGwState
	clients map[string]rigStateClientEntry
}

// activeRigPoll is the process-wide poller registry: the composition
// root starts exactly one (StartRigPoll); buildPoint reads the latest
// published snapshot through it.
var activeRigPoll atomic.Pointer[rigPoller]

// StartRigPoll starts the gray rig-line poller (T-M): ONE shared loop
// on a 1 s ticker fetching the state_url of every enabled kind=rig
// gateway that configures one (gateways without state_url contribute
// nothing; disabled gateways are never touched — the discovery rule).
// It runs until ctx is done and never crashes the hub: fetch/parse
// errors park (the rate simply expires after rigPollExpiry and the web
// draws a gap). Call it once from the composition root.
func StartRigPoll(ctx context.Context, cfg config.Source) {
	empty := make(map[string]*float64)
	p := &rigPoller{
		cfg:      cfg,
		interval: rigPollInterval,
		budget:   rigPollFetchBudget,
		expiry:   rigPollExpiry,
		perGW:    make(map[string]rigGwState),
		clients:  make(map[string]rigStateClientEntry),
	}
	p.fetch = p.fetchState
	p.published.Store(&empty)
	activeRigPoll.Store(p)
	go p.loop(ctx)
}

// loadRigRates returns the latest published rig rate snapshot
// ("gateway/model" → rate), or nil while no poller was started.
// buildPoint merges it into the model rows; the values are immutable
// once published.
func loadRigRates() map[string]*float64 {
	p := activeRigPoll.Load()
	if p == nil {
		return nil
	}
	if m := p.published.Load(); m != nil {
		return *m
	}
	return nil
}

// loop is the shared poll loop: an immediate first cycle (a restarted
// hub shows the gray line at once instead of waiting one interval —
// the discovery precedent) and then the 1 s ticker.
func (p *rigPoller) loop(ctx context.Context) {
	p.pollOnce(ctx, time.Now())
	ticker := time.NewTicker(p.interval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			p.pollOnce(ctx, time.Now())
		}
	}
}

// pollOnce runs one poll cycle: refresh the smoothing state of every
// pollable gateway, drop the state of gateways that left the config,
// then publish the fresh joined snapshot. A panic anywhere in the
// cycle is recovered and logged — the poller never crashes the hub
// (T-M degradation rule); the next cycle simply retries.
func (p *rigPoller) pollOnce(ctx context.Context, now time.Time) {
	defer func() {
		if r := recover(); r != nil {
			logf("usage: rig poll cycle recovered: %v", r)
		}
	}()

	var gateways []config.Gateway
	pollable := make(map[string]struct{})
	if p.cfg != nil {
		if snap := p.cfg.Snapshot(); snap != nil {
			for _, gw := range snap.Gateways {
				// The discovery predicate (owner decision 2026-12-30):
				// only enabled kind=rig gateways with a state_url are
				// polled; everything else contributes nothing.
				if !gw.Enabled || gw.Kind != "rig" || gw.StateURL == "" {
					continue
				}
				pollable[gw.ID] = struct{}{}
				gateways = append(gateways, gw)
			}
		}
	}

	p.prune(pollable)

	for _, gw := range gateways {
		fetchCtx, cancel := context.WithTimeout(ctx, p.budget)
		body, err := p.fetch(fetchCtx, gw)
		cancel()
		if err != nil {
			continue // parked: the expiry clock drops the value later on
		}
		if modelID, tokS, valid := parseRigState(body); valid {
			p.noteSample(gw.ID, modelID, tokS, now)
		}
		// An invalid state (engine down, still loading, malformed
		// body) changes nothing: the previous value holds until the
		// expiry runs out.
	}

	p.publish(now)
}

// prune drops the smoothing state and the cached client of gateways
// that left the pollable set (removed, disabled or state_url cleared):
// a stale row must not publish forever, and a dropped client releases
// its idle connections (the upstream closeIdle discipline).
func (p *rigPoller) prune(pollable map[string]struct{}) {
	p.mu.Lock()
	defer p.mu.Unlock()
	for id := range p.perGW {
		if _, ok := pollable[id]; !ok {
			delete(p.perGW, id)
		}
	}
	for id, e := range p.clients {
		if _, ok := pollable[id]; !ok {
			delete(p.clients, id)
			if tr, ok := e.client.Transport.(*http.Transport); ok {
				tr.CloseIdleConnections()
			}
		}
	}
}

// noteSample folds one valid sample into the gateway's smoothing state:
// the first sample SEEDS the EWMA, a model swap RESETS it (the new
// model's rate must not inherit the old one) and later samples blend
// with α=0.3.
func (p *rigPoller) noteSample(gwID, modelID string, tokS float64, now time.Time) {
	p.mu.Lock()
	defer p.mu.Unlock()
	st := p.perGW[gwID]
	if st.modelID != modelID || !st.hasSample {
		st = rigGwState{modelID: modelID, ewma: tokS, hasSample: true, lastValid: now}
	} else {
		st.ewma = rigEWMAAlpha*tokS + (1-rigEWMAAlpha)*st.ewma
		st.lastValid = now
	}
	p.perGW[gwID] = st
}

// publish rebuilds the joined snapshot from the non-expired smoothing
// states and swaps it atomically. The join is the exact gateway-scoped
// key: a snapshot key "<gateway>/<model>" equals the hub row key
// verbatim (both sides build it the same way), so buildPoint only
// looks the row id up — alias ids never join (they are routing
// variants, never physical rows). A value expires once no valid sample
// arrived within p.expiry (fetch failures included): the row then
// simply carries no rig rate (RigTokS omitted on the wire).
func (p *rigPoller) publish(now time.Time) {
	p.mu.Lock()
	out := make(map[string]*float64, len(p.perGW))
	for gwID, st := range p.perGW {
		if !st.hasSample || now.Sub(st.lastValid) >= p.expiry {
			continue
		}
		v := st.ewma
		out[gwID+"/"+st.modelID] = &v
	}
	p.mu.Unlock()
	p.published.Store(&out)
}

// fetchState is the production fetcher: GET the gateway's state_url
// with the pinned-CA client plumbing. No API key is sent — the state
// endpoint is unauthenticated (T-M, scout report §1/§2). The body read
// is bounded by maxRigStatePollBytes (the maxRigStateBytes precedent).
func (p *rigPoller) fetchState(ctx context.Context, gw config.Gateway) ([]byte, error) {
	client, err := p.clientFor(gw)
	if err != nil {
		return nil, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, gw.StateURL, nil)
	if err != nil {
		return nil, fmt.Errorf("usage: rig state %s: build request: %w", gw.ID, err)
	}
	resp, err := client.Do(req)
	if err != nil {
		return nil, fmt.Errorf("usage: rig state %s: %w", gw.ID, err)
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		return nil, fmt.Errorf("usage: rig state %s: unexpected status %d", gw.ID, resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, maxRigStatePollBytes+1))
	if err != nil {
		return nil, fmt.Errorf("usage: rig state %s: read body: %w", gw.ID, err)
	}
	if len(body) > maxRigStatePollBytes {
		return nil, fmt.Errorf("usage: rig state %s: response exceeds %d bytes", gw.ID, maxRigStatePollBytes)
	}
	return body, nil
}

// clientFor returns the cached pinned-CA state client of the gateway,
// rebuilding it when the CA file or the timeouts changed in the config
// (a SIGHUP reload applies without a restart). The build mirrors
// upstream.Client.buildStateClient: PEM → CertPool → TLS 1.2+ RootCAs;
// an empty state_ca_file keeps the system trust. An unreadable or
// certificate-less CA file is a parked per-cycle error — the rate
// expires, the hub keeps running.
func (p *rigPoller) clientFor(gw config.Gateway) (*http.Client, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if e, ok := p.clients[gw.ID]; ok &&
		e.caFile == gw.StateCAFile && e.timeoutS == gw.TimeoutS && e.connectS == gw.ConnectTimeoutS {
		return e.client, nil
	}
	tlsCfg := &tls.Config{
		// §14.1: TLS 1.2 is the floor; nothing older is negotiated.
		MinVersion: tls.VersionTLS12,
	}
	if gw.StateCAFile != "" {
		pem, err := os.ReadFile(gw.StateCAFile)
		if err != nil {
			return nil, fmt.Errorf("usage: rig state %s: read state_ca_file: %w", gw.ID, err)
		}
		pool := x509.NewCertPool()
		if !pool.AppendCertsFromPEM(pem) {
			return nil, fmt.Errorf("usage: rig state %s: state_ca_file carries no PEM certificate", gw.ID)
		}
		tlsCfg.RootCAs = pool
	}
	client := &http.Client{
		Transport: &http.Transport{
			DialContext: (&net.Dialer{
				Timeout:   secondsOrDef(gw.ConnectTimeoutS, rigStateDefaultConnectTimeoutS),
				KeepAlive: 30 * time.Second,
			}).DialContext,
			MaxIdleConnsPerHost:   4,
			IdleConnTimeout:       90 * time.Second,
			TLSHandshakeTimeout:   10 * time.Second,
			ExpectContinueTimeout: time.Second,
			TLSClientConfig:       tlsCfg,
		},
		// The per-fetch context budget is the effective cap; this is
		// the same timeout discipline as the gateway state client.
		Timeout: secondsOrDef(gw.TimeoutS, rigStateDefaultTimeoutS),
	}
	p.clients[gw.ID] = rigStateClientEntry{
		caFile:   gw.StateCAFile,
		timeoutS: gw.TimeoutS,
		connectS: gw.ConnectTimeoutS,
		client:   client,
	}
	return client, nil
}

// secondsOrDef converts a §5.2 seconds field to a duration, falling
// back to def when the value is non-positive (the secondsOr discipline
// of upstream/client.go).
func secondsOrDef(seconds, def float64) time.Duration {
	if seconds <= 0 {
		seconds = def
	}
	return time.Duration(seconds * float64(time.Second))
}
