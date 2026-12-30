// scheduler.go — the staggered probe scheduler (plan §8.2, §8.4, §17.8).
//
// One background worker sends a single minimal chat request per model of
// every enabled gateway, staggered evenly across
// health.probe_interval_s — no burst at the interval start. Every attempt
// reports its result to health (§8.3), spends probe tokens against the
// daily cap (§8.2) and writes one usage record with source=probe (§9.1);
// probe records never enter user statistic totals. Rig gateways
// additionally pass the routability check of §8.4, and the observed
// generation speed feeds the router's fastest strategy (Q33).
//
// Concurrency: Start runs a single loop goroutine; probes within a cycle
// run sequentially, each at its stagger offset, so a cycle never overlaps
// itself. Stop cancels the internal context and waits for the loop to
// exit; ctx cancellation stops the loop the same way.

package probes

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"sync"
	"time"

	"llm-hub/internal/config"
	"llm-hub/internal/events"
	"llm-hub/internal/router"
	"llm-hub/internal/upstream"
	"llm-hub/internal/usage"
)

const (
	// defaultProbeInterval is the cycle fallback when the configured
	// value is non-positive (§5.2 default: 60 s).
	defaultProbeInterval = 60 * time.Second
	// defaultProbeMaxTokens is the probe body fallback when the
	// configured value is non-positive (§5.2 default: 16).
	defaultProbeMaxTokens = 16
	// probePing is the fixed user content of the minimal probe body
	// (§17.8 step 2).
	probePing = "ping"
	// maxProbeBodyBytes bounds the probe response read: a probe body is
	// a single tiny completion; anything larger is pathological.
	maxProbeBodyBytes = 1 << 18 // 256 KiB
)

// Scheduler runs the staggered probe cycles (A.7 fence). Construct with
// New; the composition root injects the client manager, the discovery
// cache, the router health, the usage journal and the event publisher.
type Scheduler struct {
	cfg       config.Source
	clients   *upstream.Manager
	discovery *upstream.Discovery
	health    router.HealthReporter
	journal   *usage.Journal
	// pub is held for the fence's signature but the scheduler never
	// calls it: §17.8 defines no probe-specific event (the events types
	// carry Point, Status, Switch and ToolCall only), and health
	// transitions publish their own StatusEvents through the router's
	// publisher.
	pub events.Publisher

	mu      sync.Mutex
	started bool               // Start ran (a second Start is a no-op)
	stopped bool               // Stop ran (a later Start never runs)
	cancel  context.CancelFunc // set by Start
	done    chan struct{}      // closed when the Start loop exits
}

// New stores the dependencies (A.7 fence).
func New(cfg config.Source, clients *upstream.Manager, discovery *upstream.Discovery,
	health router.HealthReporter, journal *usage.Journal, pub events.Publisher) *Scheduler {
	return &Scheduler{
		cfg:       cfg,
		clients:   clients,
		discovery: discovery,
		health:    health,
		journal:   journal,
		pub:       pub,
	}
}

// Start runs the staggered cycles of health.probe_interval_s. The first
// cycle fires one interval after Start — probes are periodic (unlike the
// discovery poll, which warms its cache with an immediate cycle); every
// following cycle starts at least one interval after the previous one
// began, and the interval is re-read each cycle, so a reload takes
// effect on the next one. Start blocks until ctx is cancelled or Stop is
// called; calling it twice, or after Stop, is a no-op.
func (s *Scheduler) Start(ctx context.Context) {
	runCtx, cancel := context.WithCancel(ctx)
	s.mu.Lock()
	switch {
	case s.stopped || s.started:
		s.mu.Unlock()
		cancel()
		return
	}
	s.started = true
	s.cancel = cancel
	s.done = make(chan struct{})
	s.mu.Unlock()

	defer func() {
		cancel()
		close(s.done)
	}()

	for {
		interval := s.currentInterval()
		timer := time.NewTimer(interval)
		select {
		case <-runCtx.Done():
			timer.Stop()
			return
		case <-timer.C:
		}
		s.runCycle(runCtx, interval)
	}
}

// Stop halts the scheduler cleanly: it cancels the internal context (the
// loop and every in-flight probe observe the cancellation) and waits for
// the loop to exit. Stop is idempotent; calling it before Start prevents
// a later Start from running.
func (s *Scheduler) Stop() {
	s.mu.Lock()
	s.stopped = true
	cancel, done := s.cancel, s.done
	s.mu.Unlock()
	if cancel != nil {
		cancel()
	}
	if done != nil {
		<-done
	}
}

// currentInterval reads health.probe_interval_s from the current
// snapshot, falling back to the §5.2 default when unset or non-positive.
func (s *Scheduler) currentInterval() time.Duration {
	if snap := s.cfg.Snapshot(); snap != nil && snap.Health.ProbeIntervalS > 0 {
		return time.Duration(snap.Health.ProbeIntervalS * float64(time.Second))
	}
	return defaultProbeInterval
}

// runCycle probes every model of every enabled gateway exactly once
// (§8.2: "probe cost is exactly one request per interval per model"),
// staggered evenly across the interval — probe i fires at
// cycleStart + i×interval/N, so there is no burst at the interval
// start. Before every probe the daily budget is checked; at zero the
// probes stop until the next local day (§8.2).
func (s *Scheduler) runCycle(ctx context.Context, interval time.Duration) {
	snap := s.cfg.Snapshot()
	if snap == nil || !snap.Health.ProbesEnabled {
		return // §8.2: probes obey probes_enabled
	}
	targets := s.cycleTargets(snap)
	if len(targets) == 0 {
		return
	}
	maxTokens := snap.Health.ProbeMaxTokens
	if maxTokens <= 0 {
		maxTokens = defaultProbeMaxTokens
	}
	offsets := staggerOffsets(interval, len(targets))
	start := time.Now()
	for i, t := range targets {
		// Stagger: wait until the offset slot of this probe. A probe
		// that overran its slot fires immediately — the staggering is
		// a minimum spacing, never a delay budget.
		if delay := offsets[i] - time.Since(start); delay > 0 {
			timer := time.NewTimer(delay)
			select {
			case <-ctx.Done():
				timer.Stop()
				return
			case <-timer.C:
			}
		}
		// §8.2 daily cap: checked before every probe; at zero the
		// probes stop until the next local day (a timer to the next
		// local midnight; the cycle continues the next day).
		for s.journal.ProbeBudgetLeft() <= 0 {
			if !s.waitNextLocalDay(ctx) {
				return
			}
		}
		s.probe(ctx, t, maxTokens)
	}
}

// staggerOffsets returns the n stagger offsets of a cycle (§8.2):
// offset i×interval/N — distinct, strictly increasing, inside the
// interval, the last probe strictly before the interval ends.
func staggerOffsets(interval time.Duration, n int) []time.Duration {
	offsets := make([]time.Duration, n)
	for i := range offsets {
		offsets[i] = time.Duration(float64(interval) * float64(i) / float64(n))
	}
	return offsets
}

// probeTarget is one (gateway, model) pair of a cycle, carrying the
// gateway fields the probe outcome needs.
type probeTarget struct {
	gatewayID string
	model     string
	kind      string // "rig" adds the §8.4 routability check
	paid      bool
	external  bool
}

// cycleTargets collects the models of every enabled gateway from the
// discovery cache (§8.1), in config order. A gateway without a cache
// entry (never polled) contributes nothing.
func (s *Scheduler) cycleTargets(snap *config.Config) []probeTarget {
	var targets []probeTarget
	for _, gw := range snap.Gateways {
		if !gw.Enabled {
			continue
		}
		list, ok := s.discovery.List(gw.ID)
		if !ok {
			continue
		}
		for _, m := range list.Models {
			targets = append(targets, probeTarget{
				gatewayID: gw.ID,
				model:     m.ID,
				kind:      gw.Kind,
				paid:      gw.Paid,
				external:  gw.External,
			})
		}
	}
	return targets
}

// probe sends the one minimal chat request of §17.8 step 2 and applies
// the outcome through finish.
func (s *Scheduler) probe(ctx context.Context, t probeTarget, maxTokens int) {
	client, ok := s.clients.Client(t.gatewayID)
	if !ok {
		return // the gateway left the manager between snapshot and probe
	}
	body, err := marshalProbeBody(t.model, maxTokens)
	if err != nil {
		return // unreachable: the probe body is three fixed fields
	}
	start := time.Now()
	resp, chatErr := client.Chat(ctx, body)
	elapsed := time.Since(start)
	out := probeOutcome{elapsed: elapsed, ts: start.Unix()}
	if chatErr != nil {
		out.errText = chatErr.Error()
	} else {
		out.status = resp.StatusCode
		out.ok = resp.StatusCode >= 200 && resp.StatusCode <= 299
		if out.ok {
			out.usage = readProbeUsage(resp.Body)
		} else {
			out.errText = fmt.Sprintf("unexpected status %d", resp.StatusCode)
		}
		resp.Body.Close()
	}
	s.finish(ctx, client, t, out, maxTokens)
}

// probeOutcome is the result of one probe attempt, before the side
// effects: status/errText describe the wire attempt, usage the response
// usage block (nil when the response carried none or it did not parse).
type probeOutcome struct {
	ok      bool
	status  int // HTTP status; 0 on a transport error
	errText string
	elapsed time.Duration
	ts      int64 // attempt start, unix seconds
	usage   *probeUsage
}

// finish applies the side effects of one probe attempt in the plan's
// order: the health report (§8.3), the fastest-strategy speed feed
// (Q33), the probe token spend (§8.2) and the source=probe journal
// record (§9.1).
func (s *Scheduler) finish(ctx context.Context, client *upstream.Client, t probeTarget, out probeOutcome, maxTokens int) {
	healthOK := out.ok
	if healthOK && t.kind == "rig" && !s.rigRoutable(ctx, client, t) {
		// §8.4: engine down or the model not loaded — the probe is
		// reported as failed for that model even though the wire
		// attempt succeeded. The check runs only after a successful
		// probe (a failed probe is already failed); the journal record
		// keeps the wire attempt as it happened (§9.1: one row per
		// request attempt), availability lives in the health state.
		healthOK = false
	}

	// Token spend (§17.8 step 2): the response usage when present, the
	// estimate when a successful probe carried none. A failed attempt
	// consumed no completion, so it spends nothing against the cap.
	var promptTokens, completionTokens, cachedTokens int64
	var estimated bool
	switch {
	case out.usage != nil:
		promptTokens = out.usage.PromptTokens
		completionTokens = out.usage.CompletionTokens
		cachedTokens = out.usage.cachedTokens()
	case out.ok:
		promptTokens, completionTokens = estimateProbeTokens(maxTokens)
		estimated = true
	}

	// The observable generation speed (Q33): the completion tokens of
	// the response usage over the elapsed seconds. An estimate never
	// feeds the speed — only an observed speed counts.
	speed := 0.0
	if out.usage != nil && out.usage.CompletionTokens > 0 && out.elapsed > 0 {
		speed = float64(out.usage.CompletionTokens) / out.elapsed.Seconds()
	}

	latencyMs := out.elapsed.Seconds() * 1000
	s.health.ReportProbe(t.gatewayID, t.model, healthOK, latencyMs)
	if sp, ok := s.health.(interface {
		ReportSpeed(gatewayID string, tokS float64)
	}); ok && speed > 0 {
		sp.ReportSpeed(t.gatewayID, speed)
	}
	if spend := promptTokens + completionTokens; spend > 0 {
		s.journal.SpendProbeTokens(spend)
	}
	s.journal.Record(usage.Record{
		TS:               out.ts,
		Gateway:          t.gatewayID,
		Model:            t.model,
		Source:           "probe",
		Status:           out.status,
		Error:            out.errText,
		PromptTokens:     promptTokens,
		CompletionTokens: completionTokens,
		CachedTokens:     cachedTokens,
		TokensEstimated:  estimated,
		TotalMs:          latencyMs,
		TokS:             speed,
		Paid:             t.paid,
		External:         t.external,
	})
}

// rigRoutable applies the §8.4 routability check of a kind=rig gateway:
// the probed model must be the one the engine currently holds. The
// routability source is the gateway's state_url through ActiveModel —
// the same fetch the inventory projection uses (owner decision
// 2026-12-30): a state-fetch failure counts as engine down, and a
// kind=rig gateway without state_url is a configuration gap — not
// routable.
func (s *Scheduler) rigRoutable(ctx context.Context, client *upstream.Client, t probeTarget) bool {
	model, err := client.ActiveModel(ctx)
	if err != nil {
		return false
	}
	return model == t.model
}

// probeUsage is the usage block of a chat completion response. Cached
// tokens follow the OpenAI nesting (prompt_tokens_details.cached_tokens);
// a top-level cached_tokens is accepted as a gateway variant.
type probeUsage struct {
	PromptTokens     int64 `json:"prompt_tokens"`
	CompletionTokens int64 `json:"completion_tokens"`

	PromptTokensDetails struct {
		CachedTokens int64 `json:"cached_tokens"`
	} `json:"prompt_tokens_details"`

	CachedTokens int64 `json:"cached_tokens"`
}

// cachedTokens returns the cached-token count: the nested value when
// present, otherwise the top-level variant.
func (u *probeUsage) cachedTokens() int64 {
	if u.PromptTokensDetails.CachedTokens > 0 {
		return u.PromptTokensDetails.CachedTokens
	}
	return u.CachedTokens
}

// readProbeUsage reads the bounded probe response body and extracts the
// usage block. nil when the body cannot be read, exceeds the bound or
// carries no (parsable) usage — the caller falls back to the estimate.
func readProbeUsage(body io.Reader) *probeUsage {
	data, err := io.ReadAll(io.LimitReader(body, maxProbeBodyBytes+1))
	if err != nil || len(data) > maxProbeBodyBytes {
		return nil
	}
	var payload struct {
		Usage *probeUsage `json:"usage"`
	}
	if err := json.Unmarshal(data, &payload); err != nil {
		return nil
	}
	return payload.Usage
}

// estimateProbeTokens estimates the token spend of a successful probe
// whose response carried no usage (§17.8 step 2: "from the response
// usage or the estimate"): the fixed "ping" prompt at the
// four-characters-per-token heuristic and the completion bounded by
// probe_max_tokens — the conservative side of the daily cap. Estimated
// counts are marked tokens_estimated (§9.1).
func estimateProbeTokens(maxTokens int) (prompt, completion int64) {
	p := (int64(len(probePing)) + 3) / 4
	if p < 1 {
		p = 1
	}
	return p, int64(maxTokens)
}

// probeRequest is the §17.8 minimal chat body: one "ping" user message
// and the configured max_tokens cap.
type probeRequest struct {
	Model     string         `json:"model"`
	MaxTokens int            `json:"max_tokens"`
	Messages  []probeMessage `json:"messages"`
}

// probeMessage is one message of a probe body.
type probeMessage struct {
	Role    string `json:"role"`
	Content string `json:"content"`
}

// marshalProbeBody builds the minimal probe body (§17.8 step 2).
func marshalProbeBody(model string, maxTokens int) ([]byte, error) {
	return json.Marshal(probeRequest{
		Model:     model,
		MaxTokens: maxTokens,
		Messages:  []probeMessage{{Role: "user", Content: probePing}},
	})
}

// TestGateway runs one immediate probe of the gateway's first discovered
// model — or a ListModels call when the discovery list is empty (§17.8
// step 5) — for POST /api/gateways/{id}/test. It never touches the
// health state or the journal (§10.3: the test is not a mutation).
func (s *Scheduler) TestGateway(ctx context.Context, gatewayID string) ProbeResult {
	snap := s.cfg.Snapshot()
	if snap == nil {
		return failedProbeResult("gateway not found")
	}
	found := false
	for _, g := range snap.Gateways {
		if g.ID == gatewayID {
			found = true
			break
		}
	}
	if !found {
		return failedProbeResult("gateway not found")
	}
	client, ok := s.clients.Client(gatewayID)
	if !ok {
		return failedProbeResult("no client for gateway " + gatewayID)
	}
	model, err := s.firstModel(ctx, client, gatewayID)
	if err != nil {
		return failedProbeResult(err.Error())
	}
	maxTokens := defaultProbeMaxTokens
	if snap.Health.ProbeMaxTokens > 0 {
		maxTokens = snap.Health.ProbeMaxTokens
	}
	body, err := marshalProbeBody(model, maxTokens)
	if err != nil {
		return failedProbeResult(err.Error())
	}
	start := time.Now()
	resp, chatErr := client.Chat(ctx, body)
	elapsed := time.Since(start)
	latencyMs := elapsed.Seconds() * 1000
	if chatErr != nil {
		return ProbeResult{OK: false, LatencyMs: latencyMs, Error: strPtr(chatErr.Error())}
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		return ProbeResult{
			OK:        false,
			LatencyMs: latencyMs,
			Error:     strPtr(fmt.Sprintf("unexpected status %d", resp.StatusCode)),
		}
	}
	// The body is read (bounded) so a successful test also confirms the
	// gateway answered; its content carries no health signal here.
	_, _ = io.ReadAll(io.LimitReader(resp.Body, maxProbeBodyBytes+1))
	return ProbeResult{OK: true, LatencyMs: latencyMs}
}

// firstModel returns the first model of the gateway's discovery list; an
// empty or missing list falls back to a ListModels call (§17.8 step 5).
func (s *Scheduler) firstModel(ctx context.Context, client *upstream.Client, gatewayID string) (string, error) {
	if list, ok := s.discovery.List(gatewayID); ok && len(list.Models) > 0 {
		return list.Models[0].ID, nil
	}
	models, err := client.ListModels(ctx)
	if err != nil {
		return "", err
	}
	if len(models) == 0 {
		return "", errors.New("no models discovered for " + gatewayID)
	}
	return models[0].ID, nil
}

// waitNextLocalDay blocks until the next local midnight (§8.2: probes
// stop until the next local day) or ctx is cancelled; it reports whether
// the day changed (false = cancelled).
func (s *Scheduler) waitNextLocalDay(ctx context.Context) bool {
	next := nextLocalMidnight(time.Now())
	timer := time.NewTimer(time.Until(next))
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}

// nextLocalMidnight returns the local midnight that starts the day
// after t's local day.
func nextLocalMidnight(t time.Time) time.Time {
	return time.Date(t.Year(), t.Month(), t.Day()+1, 0, 0, 0, 0, t.Location())
}

// failedProbeResult builds the error ProbeResult of a gateway test that
// could not run or failed.
func failedProbeResult(msg string) ProbeResult {
	return ProbeResult{OK: false, Error: strPtr(msg)}
}

// strPtr returns a pointer to v.
func strPtr(v string) *string { return &v }
