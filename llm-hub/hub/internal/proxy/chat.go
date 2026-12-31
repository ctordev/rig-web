// chat.go — POST /v1/chat/completions (§6.1, §6.2, §17.7 step 2): the
// streaming proxy with the pre-first-token failover, the TTFT/usage/
// tok-s measurements, the tool-policy enforcement and the journal hand-
// off. The request body is read into memory ONCE (§6.5: session hash +
// failover retries reuse it); the upstream answer is proxied unchanged
// (SSE included) with an immediate Flush per chunk; failover happens
// only before the first token (§6.2).

package proxy

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync/atomic"
	"time"

	"llm-hub/internal/auth"
	"llm-hub/internal/config"
	"llm-hub/internal/router"
	"llm-hub/internal/usage"
)

// chatBody is the parsed chat request: the structure checks of §6.1
// ran, the session-key inputs and the tool names are extracted.
type chatBody struct {
	Model       string
	User        string
	Messages    []router.DialogMessage
	ToolNames   []string
	PromptChars int64 // the estimate base of the prompt tokens
}

// chatCtx carries everything one chat request needs across the pipeline
// stages.
type chatCtx struct {
	w            http.ResponseWriter
	req          *http.Request
	start        time.Time // the client-first-byte anchor (§6.5)
	snap         *config.Config
	target       string // the resolved target (alias id or "gateway/model")
	key          router.SessionKeyResult
	agentClass   string
	insp         *inspector
	idle         *streamIdleGuard // the current attempt's idle watchdog (set before every Chat call)
	promptChars  int64
	firstFailure string // the first failed variant of this request ("" none)
}

// streamResult is the outcome of one proxied upstream answer.
type streamResult struct {
	status     int           // the client-visible status
	networkErr bool          // a transport failure (the §8.3 health feed)
	errText    string        // the journal error text ("" when clean)
	ttft       time.Duration // first upstream byte − handler entry
	total      time.Duration // handler entry − answer complete
	prompt     int64
	completion int64
	cached     int64
	estimated  bool // the token counts came from the chunk estimate

	// The live-rate calibration sample (SPEED-CAL): rateKey is the
	// live-registry key the stream fed ("" none), rateBase the
	// accumulated (contentChars+argsChars+reasoningChars)/4 estimate
	// the stream's live hook worked with (pre-calibration), rateTrue
	// the upstream usage.completion_tokens (the final SSE chunk or the
	// buffered whole body). rateSample says the upstream reported usage
	// — a sample exists. finalize feeds them to the registry's per-key
	// coefficient (NoteCompletion).
	rateKey    string
	rateBase   int64
	rateTrue   int64
	rateSample bool
}

// serveChat runs the §6.1 request flow.
func (h *Handler) serveChat(w http.ResponseWriter, req *http.Request) {
	start := time.Now()
	snap := h.deps.Cfg.Snapshot()
	if snap == nil {
		writeV1Error(w, http.StatusBadGateway, "upstream_error",
			"no configuration snapshot is available")
		return
	}

	// 1. The body is read once (§6.1): the size limit answers 413.
	maxBody := snap.Limits.MaxBodyBytes
	if maxBody <= 0 {
		maxBody = defaultMaxBodyBytes
	}
	if req.ContentLength > maxBody {
		writeV1Error(w, http.StatusRequestEntityTooLarge, "body_too_large",
			"request body exceeds the configured limit")
		return
	}
	body, err := io.ReadAll(io.LimitReader(req.Body, maxBody+1))
	if err != nil {
		writeV1Error(w, http.StatusBadRequest, "malformed_request",
			"body is not a valid chat request: "+err.Error())
		return
	}
	if int64(len(body)) > maxBody {
		writeV1Error(w, http.StatusRequestEntityTooLarge, "body_too_large",
			"request body exceeds the configured limit")
		return
	}

	// 2. Structure check + extraction (§6.1: malformed → 400).
	parsed, bad := parseChatBody(body)
	if bad != "" {
		writeV1Error(w, http.StatusBadRequest, "malformed_request", bad)
		return
	}

	// 3. Resolve the target (§7.4): an explicit model always wins, the
	// resolvers substitute tier aliases, the class travels separately.
	_, tokenClass := auth.IdentityFrom(req.Context())
	target, agentClass := h.deps.Router.Resolve(parsed.Model, req.Header, parsed.User, tokenClass)

	c := &chatCtx{
		w:           w,
		req:         req,
		start:       start,
		snap:        snap,
		target:      target,
		agentClass:  agentClass,
		promptChars: parsed.PromptChars,
	}

	// 4. Classify the target: an alias, or an explicit gateway/model.
	var dec router.Decision
	explicit := false
	if findAliasByID(snap, target) == nil {
		gwID, model, ok := splitVariantStr(target)
		gw := findGatewayByID(snap, gwID)
		// An unknown, disabled or kill-switched gateway is not routable:
		// its models are hidden from /v1/models too, so the honest answer
		// is unknown_model (§6.1).
		if !ok || gw == nil || !gw.Enabled || (gw.External && !snap.Policy.ExternalEnabled) {
			writeV1Error(w, http.StatusNotFound, "unknown_model",
				fmt.Sprintf("model %q is not configured", parsed.Model))
			return
		}
		// allow_classes admission (§7.4) with no eligible variant left:
		// the honest refusal of §7.3 step 7.
		if !gatewayClassAllowed(gw, snap, agentClass) {
			writeRetryAfter(w)
			writeV1Error(w, http.StatusTooManyRequests, "saturated",
				"all eligible gateways are saturated; retry later")
			return
		}
		dec = router.Decision{Gateway: gwID, Model: model, Variant: target}
		explicit = true
	}

	// 5. The session key (§7.1) and the resolved class (§7.4): the class
	// is stashed after Resolve and before Select (admission reads it).
	c.key = h.deps.Router.SessionKey(target, req.Header, parsed.User, parsed.Messages)
	h.deps.Router.NoteResolvedClass(c.key, agentClass)

	// 6. The global semaphore (§6.5): exceeded → 429 saturated with
	// Retry-After: 1 (no internal queue, §7.3 step 7).
	if !h.acquire() {
		writeRetryAfter(w)
		writeV1Error(w, http.StatusTooManyRequests, "saturated",
			"all eligible gateways are saturated; retry later")
		return
	}
	defer h.release()

	// 7. Selection (alias path, §7.3). The explicit decision is final.
	if !explicit {
		d, err := h.deps.Router.Select(target, c.key)
		if err != nil {
			h.writeSelectError(w, err)
			return
		}
		dec = d
	}

	// 8. The tool-policy inspector (§6.4) and the filter_request rebuild
	// (§6.1): the body is rebuilt ONCE before the first send, only when
	// a rule actually matches; Content-Length is recalculated by the
	// upstream client from the new body.
	mode := snap.EffectiveToolMode()
	if mode != "off" {
		gwID, modelName, _ := splitVariantStr(dec.Variant)
		c.insp = newInspector(snap, mode, toolCtx{
			gateway:    gwID,
			model:      modelName,
			variant:    dec.Variant,
			alias:      dec.Alias,
			class:      agentClass,
			sessionKey: c.key.Key,
		}, parsed.ToolNames, h.deps.Pub, h.sessTool)
		if mode == "enforce" && len(parsed.ToolNames) > 0 {
			if dropped := c.insp.filterRequestTools(parsed.ToolNames); len(dropped) > 0 {
				if rebuilt, ok := removeToolsFromBody(body, dropped); ok {
					body = rebuilt
				}
			}
		}
	}

	// 9. The attempt loop (§6.2): send, and failover only while nothing
	// of the answer reached the client. Two bounds keep the loop finite:
	// the request context (a disconnected client makes every Chat call
	// fail instantly — without the check the loop would hot-spin forever
	// holding a semaphore slot) and the alias chain length (an
	// affinity-off alias keeps no exclusion ledger, so a persistent
	// pre-first-token failure would otherwise cycle the chain forever).
	maxAttempts := aliasChainCap(snap, c.target, explicit)
	attempts := 0
	lastAttempted := dec // the selection of the current/last attempt
	lastErr := ""
	for {
		if ctxErr := req.Context().Err(); ctxErr != nil {
			// The client is gone (or the request was canceled): no
			// further upstream attempt — journal the request as failed
			// and stop.
			h.finishFailed(c, lastAttempted, c.firstFailure,
				"request canceled before the first token: "+ctxErr.Error(),
				http.StatusBadGateway)
			writeV1Error(c.w, http.StatusBadGateway, "upstream_error",
				"request canceled before the first token")
			return
		}
		if attempts >= maxAttempts {
			// Cap exhausted: the bounded chain failed pre-first-token —
			// journal and answer like the every-eligible-variant-failed
			// path (§6.2).
			h.finishFailed(c, lastAttempted, c.firstFailure, lastErr,
				http.StatusBadGateway)
			writeV1Error(c.w, http.StatusBadGateway, "upstream_error",
				"every eligible variant failed before the first token")
			return
		}
		attempts++
		lastAttempted = dec

		client, ok := h.deps.Clients.Client(dec.Gateway)
		if !ok {
			h.deps.Router.ReportRealRequest(dec.Gateway, 0, true)
			c.firstFailure = firstFailureOr(c.firstFailure, dec.Variant)
			lastErr = "gateway " + dec.Gateway + " is not configured"
			next, continued := h.nextVariant(c, dec, explicit, lastErr)
			if !continued {
				return
			}
			dec = next
			continue
		}

		h.deps.Router.InflightStart(c.key, dec.Variant)
		// The idle watchdog starts before the send (owner directive
		// 2026-12-31): a gateway that answers nothing at all is also
		// "no movement"; a pre-first-token idle cut fails over like any
		// other transport failure. The total gateway timeout stays the
		// outer cap.
		c.idle = newStreamIdleGuard(c.snap, req.Context())
		resp, cerr := client.Chat(c.idle.ctx, body)
		if cerr != nil {
			c.idle.stop()
			// A pre-first-token failure (§6.2): failover along the chain.
			h.deps.Router.InflightDone(c.key, dec.Variant)
			h.deps.Router.ReportRealRequest(dec.Gateway, 0, true)
			c.firstFailure = firstFailureOr(c.firstFailure, dec.Variant)
			lastErr = cerr.Error()
			if c.idle.fired.Load() {
				// The idle watchdog cut the attempt: journal the idle
				// text, distinct from the transport/total-cap error.
				lastErr = c.idle.cutText()
			}
			next, continued := h.nextVariant(c, dec, explicit, lastErr)
			if !continued {
				return
			}
			dec = next
			continue
		}
		if isRetryStatus(snap, resp.StatusCode) {
			c.idle.stop()
			// The status counts as a failure (§6.2): drop the answer and
			// failover while nothing reached the client.
			resp.Body.Close()
			h.deps.Router.InflightDone(c.key, dec.Variant)
			h.deps.Router.ReportRealRequest(dec.Gateway, resp.StatusCode, false)
			c.firstFailure = firstFailureOr(c.firstFailure, dec.Variant)
			lastErr = fmt.Sprintf("upstream status %d", resp.StatusCode)
			next, continued := h.nextVariant(c, dec, explicit, lastErr)
			if !continued {
				return
			}
			dec = next
			continue
		}

		// The answer: proxied unchanged (§6.1) — no failover afterwards.
		h.answerUpstream(c, dec, resp)
		return
	}
}

// aliasChainCap bounds the §6.2 attempt loop at the count of distinct
// variants the alias chain can present. Keyed sessions accumulate the
// failover exclusion ledger and cannot outlive their chain anyway; the
// cap matters for affinity-off aliases (SessionKeyResult.Key == ""),
// where Failover excludes only the variant just passed — a persistent
// pre-first-token failure would otherwise cycle the chain forever. An
// explicit model is single-attempt (nextVariant ends the request on its
// first failure), so its cap is 1; an unknown alias never reaches the
// loop (Select rejects it) — 1 is the defensive floor.
func aliasChainCap(snap *config.Config, target string, explicit bool) int {
	if explicit {
		return 1
	}
	alias := findAliasByID(snap, target)
	if alias == nil {
		return 1
	}
	seen := make(map[string]bool, len(alias.Chain))
	n := 0
	for _, v := range alias.Chain {
		if v != "" && !seen[v] {
			seen[v] = true
			n++
		}
	}
	if n == 0 {
		return 1
	}
	return n
}

// firstFailureOr records the first failed variant of the request (the
// journal failover_from).
func firstFailureOr(first, variant string) string {
	if first == "" {
		return variant
	}
	return first
}

// nextVariant tries the failover of §6.2/§7.3 step 5. On success it
// returns the next decision and true; when the chain is exhausted (or
// the model is explicit — no chain exists) it journals the failed
// request, writes the rejection envelope and returns false. The chain
// is exhausted only after at least one attempt, so the plan §6.2
// answer is 502 upstream_error (a budget rejection stays a 429); the
// Select-time fence errors keep their own mapping in writeSelectError.
func (h *Handler) nextVariant(c *chatCtx, dec router.Decision, explicit bool, errText string) (router.Decision, bool) {
	if explicit {
		h.finishFailed(c, dec, c.firstFailure, errText, http.StatusBadGateway)
		writeV1Error(c.w, http.StatusBadGateway, "upstream_error",
			"every eligible variant failed before the first token")
		return router.Decision{}, false
	}
	next, ferr := h.deps.Router.Failover(c.target, c.key, dec, errText)
	if ferr == nil {
		return next, true
	}
	if errors.Is(ferr, router.ErrBudgetExhausted) {
		h.finishFailed(c, dec, c.firstFailure, errText, http.StatusTooManyRequests)
		writeV1Error(c.w, http.StatusTooManyRequests, "budget_exhausted",
			"paid gateway budget exhausted; no eligible variant")
		return router.Decision{}, false
	}
	h.finishFailed(c, dec, c.firstFailure, errText, http.StatusBadGateway)
	writeV1Error(c.w, http.StatusBadGateway, "upstream_error",
		"every eligible variant failed before the first token")
	return router.Decision{}, false
}

// finishFailed journals one fully failed request; the callers write the
// rejection envelope (they know the code and the Retry-After rule).
func (h *Handler) finishFailed(c *chatCtx, dec router.Decision, firstFailure, errText string, status int) {
	rec := usage.Record{
		TS:           c.start.Unix(),
		Gateway:      dec.Gateway,
		Model:        dec.Model,
		Alias:        dec.Alias,
		Source:       "real",
		Status:       status,
		Error:        errText,
		TotalMs:      float64(time.Since(c.start).Nanoseconds()) / 1e6,
		FailoverFrom: firstFailure,
		Session:      router.MaskKey(c.key.Key),
		Reason:       dec.Reason,
		AgentClass:   c.agentClass,
	}
	if gw := findGatewayByID(c.snap, dec.Gateway); gw != nil {
		rec.Paid = gw.Paid
		rec.External = gw.External
	}
	if h.deps.Journal != nil {
		h.deps.Journal.Record(rec)
	}
}

// answerUpstream proxies one upstream answer (§6.1) and runs the
// post-stream hand-offs (§8.3, §9.1, §7.4).
func (h *Handler) answerUpstream(c *chatCtx, dec router.Decision, resp *http.Response) {
	defer resp.Body.Close()
	if c.idle != nil {
		// The watchdog lives until the answer is fully proxied (owner
		// directive 2026-12-31).
		defer c.idle.stop()
		if c.idle.idle > 0 {
			// Every received chunk resets the idle timer: both the SSE
			// and the buffered paths read through the wrapper, so both
			// note every chunk without touching the loop below.
			resp.Body = &idleNotingBody{ReadCloser: resp.Body, idle: c.idle}
		}
	}
	var res streamResult
	if isSSEResponse(resp) {
		copyResponseHeaders(c.w.Header(), resp.Header)
		c.w.WriteHeader(resp.StatusCode)
		res = h.streamSSE(c, dec, resp)
	} else {
		res = h.streamBuffered(c, dec, resp)
	}
	h.finalize(c, dec, res)
}

// streamIdleGuard implements the stream inactivity timeout (owner
// directive 2026-12-31): cut an upstream stream when NO chunks arrive
// for the configured idle duration; every received chunk RESETS the
// timer. The gateway timeout_s stays the outer cap — both apply: the
// stream dies on idle silence OR on the total cap.
//
// The mechanism is a request-scoped context the watchdog cancels: a
// blocked resp.Body read fails with the context error within microseconds
// of the cancel (probe-verified; the hand-built Transport never
// negotiates HTTP/2, so the cancel path is uniform). Hot-path rules
// (§Performance): the per-chunk note is one atomic store of
// time.Now().UnixNano() — no allocation, no mutex; the watchdog is one
// goroutine per streaming request.
type streamIdleGuard struct {
	idle   time.Duration // the idle budget (<= 0: disabled)
	last   atomic.Int64  // unix nanos of the last received chunk (0: none yet)
	fired  atomic.Bool   // the watchdog cut the stream (idle, not transport)
	ctx    context.Context
	cancel context.CancelFunc // nil when disabled
}

// newStreamIdleGuard starts the idle watchdog for one upstream attempt.
// A non-positive limits.stream_idle_timeout_s disables the check: the
// guard carries the plain parent context, never fires and needs no
// cleanup beyond the no-op stop.
func newStreamIdleGuard(snap *config.Config, parent context.Context) *streamIdleGuard {
	idle := time.Duration(snap.Limits.StreamIdleTimeoutS * float64(time.Second))
	g := &streamIdleGuard{idle: idle}
	if idle <= 0 {
		g.ctx = parent
		return g
	}
	ctx, cancel := context.WithCancel(parent)
	g.ctx = ctx
	g.cancel = cancel
	g.last.Store(time.Now().UnixNano())
	go g.watch()
	return g
}

// watch is the watchdog: it checks every idle/2 (capped at 1 s) and
// cancels the attempt context when the last received chunk is older
// than the idle budget. It ends with the attempt (ctx.Done).
func (g *streamIdleGuard) watch() {
	tick := g.idle / 2
	if tick > time.Second {
		tick = time.Second
	}
	t := time.NewTicker(tick)
	defer t.Stop()
	for {
		select {
		case <-g.ctx.Done():
			return
		case <-t.C:
			if last := g.last.Load(); last > 0 && time.Since(time.Unix(0, last)) > g.idle {
				g.fired.Store(true)
				g.cancel()
				return
			}
		}
	}
}

// stop ends the watchdog; safe to call repeatedly and on a disabled
// guard.
func (g *streamIdleGuard) stop() {
	if g.cancel != nil {
		g.cancel()
	}
}

// note marks one received chunk: movement resets the idle timer (the
// owner semantics — movement resets the timer, silence cuts it). One
// atomic store per chunk: the hot-path rule.
func (g *streamIdleGuard) note() {
	g.last.Store(time.Now().UnixNano())
}

// cutText is the journal error text of an idle cut — distinct from the
// total-timeout error text so the journal records tell them apart.
func (g *streamIdleGuard) cutText() string {
	return fmt.Sprintf("stream idle: no upstream chunks for %s", g.idle)
}

// idleNotingBody wraps a response body and notes every successful read
// on the guard: both the SSE and the buffered paths read through it, so
// both reset the idle timer per chunk (owner directive 2026-12-31).
// One wrapper per request; the per-chunk cost is one atomic store.
type idleNotingBody struct {
	io.ReadCloser
	idle *streamIdleGuard
}

func (b *idleNotingBody) Read(p []byte) (int, error) {
	n, err := b.ReadCloser.Read(p)
	if n > 0 {
		b.idle.note()
	}
	return n, err
}

// streamSSE forwards one SSE answer with an immediate Flush per chunk
// (§6.1): the scanner runs ahead of the forwarder so a verdict lands
// before the bytes of its line reach the client.
func (h *Handler) streamSSE(c *chatCtx, dec router.Decision, resp *http.Response) (res streamResult) {
	res.status = resp.StatusCode

	// The live token-rate registry (owner semantics 2026-12-31,
	// calibration SPEED-CAL): the cumulative estimated completion
	// tokens of this stream feed the model card and the chart with the
	// current aggregate throughput (the sum over all parallel
	// connections of the model). The counter AND the calibration
	// coefficient are looked up ONCE here — the only mutex touch of the
	// registry for the whole request; the chunk loop below stays
	// allocation-free and mutex-free (one atomic add per chunk,
	// §Performance). The coefficient stays fixed for the whole stream
	// (a mid-stream completion must not rescale tokens already added).
	// The buffered path has no incremental emission and contributes
	// nothing until completion.
	var rate *atomic.Int64
	var rateCoeff int64 = 1000 // fixed-point 1.0: the raw chars/4 estimate
	var rateKey string
	if h.deps.Journal != nil {
		if lr := h.deps.Journal.LiveRate(); lr != nil {
			rateKey = dec.Gateway + "/" + dec.Model
			rate, rateCoeff = lr.StreamCounter(rateKey)
		}
	}
	var rateLast int64 // the per-request estimate already added (monotonic)

	st := getStreamScan()
	defer putStreamScan(st)
	st.reset(c.insp, c.promptChars)
	// The metrics fill runs BEFORE putStreamScan (LIFO): every exit
	// path (clean end, verdict kill, limit cut) journals the upstream
	// usage when present, else the chunk estimate (§6.1).
	defer func() {
		res.cached = st.cachedTokens
		cTok, cEst := st.completionTokenCount()
		pTok, pEst := st.promptTokenCount()
		res.completion = cTok
		res.prompt = pTok
		res.estimated = cEst || pEst
		// The calibration sample (SPEED-CAL): when the upstream
		// reported usage, its completion_tokens is the engine truth
		// (reasoning tokens included) the per-key coefficient learns
		// from; rateBase is the accumulated content + tool-argument +
		// reasoning estimate the live hook worked with
		// (pre-calibration). No usage → no sample (the coefficient
		// keeps its current value).
		if rate != nil && st.hasUsage && st.completionTokens > 0 {
			res.rateKey = rateKey
			res.rateBase = (st.contentChars + st.argsChars + st.reasoningChars) / 4
			res.rateTrue = st.completionTokens
			res.rateSample = true
		}
	}()

	maxBytes := c.snap.Limits.StreamMaxBytes
	if maxBytes <= 0 {
		maxBytes = defaultStreamMaxBytes
	}
	maxDuration := time.Duration(c.snap.Limits.StreamMaxDurationS * float64(time.Second))
	flusher, _ := c.w.(http.Flusher)

	fw := &lineForwarder{w: c.w, st: st}
	buf := getReadBuf()
	defer putReadBuf(buf)

	forwarded := int64(0)
	for {
		n, rerr := resp.Body.Read(buf.b)
		if n > 0 {
			if !st.gotFirst {
				st.gotFirst = true
				res.ttft = time.Since(c.start)
				h.overhead.add(float64(res.ttft.Nanoseconds()) / 1e6)
			}
			st.feed(buf.b[:n], fw)
			if rate != nil {
				// Per-chunk live-rate contribution: the estimate is
				// (contentChars+argsChars+reasoningChars)/4, matching
				// the engine's completion_tokens (which counts
				// reasoning), monotonic across chunks — scaled by the
				// stream-start calibration coefficient (fixed point
				// ×1000, SPEED-CAL) and carried to the registry as a
				// non-negative delta with ONE atomic add (no
				// allocation, no mutex, §Performance).
				// ADD-time multiplication (not read-time): the
				// cumulative counter mixes segments of different
				// requests, so a read-time coefficient could only
				// scale it with the CURRENT coefficient — wrongly
				// re-scaling tokens already added under older ones;
				// add-time keeps every published rate directly in
				// true tokens and every consumer coefficient-blind.
				// The coefficient is fixed per stream (read once at
				// stream start), so the scaled estimate stays
				// monotonic across chunks. Tokens fed before a
				// verdict kill stay counted.
				est := (st.contentChars + st.argsChars + st.reasoningChars) / 4
				est = est * rateCoeff / 1000
				if d := est - rateLast; d > 0 {
					rate.Add(d)
					rateLast = est
				}
			}
			if flusher != nil {
				flusher.Flush()
			}
			forwarded += int64(n)

			switch st.op {
			case opAbort:
				h.writeSSEAbort(c, st)
				res.errText = blockedErrorText(st.blockedTool, st.blockedRule, st.blockedReason)
				res.total = time.Since(c.start)
				return res
			case opFinish:
				h.writeSSEFinish(c, st)
				res.total = time.Since(c.start)
				return res
			}
			if maxBytes > 0 && forwarded > maxBytes {
				// §6.1 limits: cancel upstream, close the client stream.
				res.errText = "response exceeds the configured stream limit"
				res.total = time.Since(c.start)
				return res
			}
			if maxDuration > 0 && time.Since(c.start) > maxDuration {
				res.errText = "stream exceeded the configured duration limit"
				res.total = time.Since(c.start)
				return res
			}
		}
		if rerr != nil {
			if !errors.Is(rerr, io.EOF) {
				if g := c.idle; g != nil && g.fired.Load() {
					// The idle watchdog cut a silent stream (owner
					// directive 2026-12-31): the journal records the
					// idle text, distinct from the total-cap error.
					res.errText = g.cutText()
				} else {
					res.errText = "stream interrupted: " + rerr.Error()
				}
			}
			break
		}
	}
	st.flushTail(fw)
	if flusher != nil {
		flusher.Flush()
	}
	res.total = time.Since(c.start)
	return res
}

// writeSSEAbort breaks the stream with a clear error (§6.4 abort): one
// in-band error event, then the end marker.
func (h *Handler) writeSSEAbort(c *chatCtx, st *streamScan) {
	msg := struct {
		Error struct {
			Message string `json:"message"`
			Type    string `json:"type"`
		} `json:"error"`
	}{}
	msg.Error.Message = blockedErrorText(st.blockedTool, st.blockedRule, st.blockedReason)
	msg.Error.Type = "tool_policy_blocked"
	body := getJSONBuf()
	_ = json.NewEncoder(body).Encode(msg)
	writeSSEData(c.w, bytes.TrimSuffix(body.Bytes(), []byte("\n")))
	putJSONBuf(body)
	writeSSEData(c.w, doneMarker)
	if flusher, ok := c.w.(http.Flusher); ok {
		flusher.Flush()
	}
}

// writeSSEFinish ends the stream with finish_reason: stop and a textual
// note (§6.4 finish).
func (h *Handler) writeSSEFinish(c *chatCtx, st *streamScan) {
	note := blockedNote(st.blockedTool, st.blockedRule, st.blockedReason)
	noteJSON := getJSONBuf()
	_ = json.NewEncoder(noteJSON).Encode(note)
	chunk := getJSONBuf()
	chunk.WriteString(`{"object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":`)
	chunk.Write(bytes.TrimSuffix(noteJSON.Bytes(), []byte("\n")))
	chunk.WriteString(`},"finish_reason":"stop"}]}`)
	putJSONBuf(noteJSON)
	writeSSEData(c.w, chunk.Bytes())
	putJSONBuf(chunk)
	writeSSEData(c.w, doneMarker)
	if flusher, ok := c.w.(http.Flusher); ok {
		flusher.Flush()
	}
}

// writeSSEData writes one SSE data frame.
func writeSSEData(w io.Writer, payload []byte) {
	_, _ = w.Write(dataPrefix)
	_, _ = w.Write(payload)
	_, _ = w.Write(sseFrameEnd)
}

// sseFrameEnd is the blank line that terminates one SSE frame.
var sseFrameEnd = []byte("\n\n")

// lineForwarder forwards the scanned SSE lines to the client (the strip
// action rewrites the lines carrying stripped tool calls).
type lineForwarder struct {
	w  io.Writer
	st *streamScan
}

func (f *lineForwarder) writeLine(line []byte) {
	if len(f.st.stripped) > 0 && bytes.Contains(line, markerToolCalls) {
		line = rewriteStrip(line, f.st.stripped)
	}
	_, _ = f.w.Write(line)
}

func (f *lineForwarder) writeTail(b []byte) {
	if len(f.st.stripped) > 0 && bytes.Contains(b, markerToolCalls) {
		b = rewriteStrip(b, f.st.stripped)
	}
	_, _ = f.w.Write(b)
}

// streamBuffered handles one non-SSE answer: the body is read whole
// (bounded by stream_max_bytes), the tool policy runs over the parsed
// answer and the result is written once (§6.1: proxied unchanged unless
// a rule matched).
func (h *Handler) streamBuffered(c *chatCtx, dec router.Decision, resp *http.Response) streamResult {
	var res streamResult
	res.status = resp.StatusCode

	maxBytes := c.snap.Limits.StreamMaxBytes
	if maxBytes <= 0 {
		maxBytes = defaultStreamMaxBytes
	}
	data, rerr := io.ReadAll(io.LimitReader(resp.Body, maxBytes+1))
	res.ttft = time.Since(c.start)
	h.overhead.add(float64(res.ttft.Nanoseconds()) / 1e6)
	if int64(len(data)) > maxBytes {
		res.errText = "response exceeds the configured stream limit"
		res.total = time.Since(c.start)
		res.status = http.StatusBadGateway
		writeV1Error(c.w, http.StatusBadGateway, "upstream_error",
			"upstream response exceeds the configured stream limit")
		return res
	}
	if rerr != nil {
		if g := c.idle; g != nil && g.fired.Load() {
			// The idle watchdog cut a silent body (owner directive
			// 2026-12-31): the journal records the idle text, distinct
			// from the transport/total-cap error.
			res.errText = g.cutText()
		} else {
			res.errText = "upstream read failed: " + rerr.Error()
		}
		res.networkErr = true
		res.total = time.Since(c.start)
		res.status = http.StatusBadGateway
		writeV1Error(c.w, http.StatusBadGateway, "upstream_error",
			"upstream response read failed")
		return res
	}

	out, aborted, abortText := enforceBuffered(c, data, &res)
	if aborted {
		res.status = http.StatusBadGateway
		res.errText = abortText
		res.total = time.Since(c.start)
		writeV1Error(c.w, http.StatusBadGateway, "upstream_error", abortText)
		return res
	}
	// Calibration sample from the whole-body usage (SPEED-CAL): when
	// enforceBuffered took the usage branch (res.completion is the
	// upstream truth, not an estimate), the base is the whole-body
	// chars/4 estimate over content and tool arguments; the buffered
	// path deliberately keeps its whole-body logic. It emits nothing to
	// the live registry during the stream — the sample only trains the
	// coefficient the NEXT streams of the key multiply by. An aborted
	// answer never trains.
	if res.completion > 0 && !res.estimated && h.deps.Journal != nil {
		if base := bufferedEstimateBase(data); base > 0 {
			res.rateKey = dec.Gateway + "/" + dec.Model
			res.rateBase = base
			res.rateTrue = res.completion
			res.rateSample = true
		}
	}
	copyResponseHeaders(c.w.Header(), resp.Header)
	c.w.WriteHeader(res.status)
	_, _ = c.w.Write(out)
	if flusher, ok := c.w.(http.Flusher); ok {
		flusher.Flush()
	}
	res.total = time.Since(c.start)
	return res
}

// bufferedEstimateBase returns the accumulated estimate base of one
// buffered chat answer: the content + tool-argument characters over 4 —
// the same rule enforceBuffered applies when the upstream reports no
// usage (toolcall.go). The buffered path deliberately keeps this
// whole-body rule. It re-parses the body minimally with the shared
// bufferedResponse shape: the calibration sample (SPEED-CAL) needs the
// base even when usage IS present — enforceBuffered does not compute
// it in that branch — and the buffered path is not the chunk hot path,
// so one extra parse per buffered completion is acceptable. The two
// buffered estimate rules must stay in sync (toolcall.go
// enforceBuffered).
func bufferedEstimateBase(data []byte) int64 {
	var br bufferedResponse
	if err := json.Unmarshal(data, &br); err != nil {
		return 0
	}
	var chars int64
	for i := range br.Choices {
		msg := br.Choices[i].Message
		if msg == nil {
			continue
		}
		if len(msg.Content) > 0 && msg.Content[0] == '"' {
			var s string
			if json.Unmarshal(msg.Content, &s) == nil {
				chars += int64(len(s))
			}
		}
		for _, tc := range msg.ToolCalls {
			chars += int64(len(tc.Function.Arguments))
		}
	}
	return chars / 4
}

// finalize runs the post-stream hand-offs (§17.7 step 2): the journal
// row (§9.1), the session counters, the health feed (§8.3) and the
// fastest-strategy speed feed (Q33).
func (h *Handler) finalize(c *chatCtx, dec router.Decision, res streamResult) {
	tokS := 0.0
	if res.completion > 0 && res.total > 0 {
		gen := res.total - res.ttft
		if gen <= 0 {
			gen = res.total
		}
		if secs := gen.Seconds(); secs > 0 {
			tokS = float64(res.completion) / secs
		}
	}
	rec := usage.Record{
		TS:               c.start.Unix(),
		Gateway:          dec.Gateway,
		Model:            dec.Model,
		Alias:            dec.Alias,
		Source:           "real",
		Status:           res.status,
		Error:            res.errText,
		PromptTokens:     res.prompt,
		CompletionTokens: res.completion,
		CachedTokens:     res.cached,
		TokensEstimated:  res.estimated,
		TTFTMs:           float64(res.ttft.Nanoseconds()) / 1e6,
		TotalMs:          float64(res.total.Nanoseconds()) / 1e6,
		TokS:             tokS,
		FailoverFrom:     c.firstFailure,
		Session:          router.MaskKey(c.key.Key),
		Reason:           dec.Reason,
		AgentClass:       c.agentClass,
	}
	if gw := findGatewayByID(c.snap, dec.Gateway); gw != nil {
		rec.Paid = gw.Paid
		rec.External = gw.External
	}
	if c.insp != nil {
		rec.ToolCalls = c.insp.calls
		rec.ToolBlocked = toolBlockedField(c.insp.blockedTool, c.insp.blockedRule, c.insp.blockedReason)
	}
	if h.deps.Journal != nil {
		h.deps.Journal.Record(rec)
	}
	// Live-rate calibration (SPEED-CAL): the completed request's
	// upstream usage against its accumulated base estimate feeds the
	// per-key coefficient the next streams of the model multiply their
	// per-chunk estimates by (the first accepted sample seeds it,
	// later ones blend with EMA α=0.3, samples outside [0.5, 4.0] are
	// ignored — the registry holds the rule).
	if res.rateSample {
		if h.deps.Journal != nil {
			if lr := h.deps.Journal.LiveRate(); lr != nil {
				lr.NoteCompletion(res.rateKey, res.rateBase, res.rateTrue)
			}
		}
	}
	h.deps.Router.NoteRequest(c.key, dec.Variant, res.prompt+res.completion)
	h.deps.Router.InflightDone(c.key, dec.Variant)
	h.deps.Router.ReportRealRequest(dec.Gateway, res.status, res.networkErr)
	if tokS > 0 {
		h.deps.Router.ReportSpeed(dec.Gateway, tokS)
	}
}

// writeSelectError maps a Select/Failover fence error to the B.20
// rejection (§7.3 step 7, §7.5).
func (h *Handler) writeSelectError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, router.ErrSaturated):
		writeRetryAfter(w)
		writeV1Error(w, http.StatusTooManyRequests, "saturated",
			"all eligible gateways are saturated; retry later")
	case errors.Is(err, router.ErrBudgetExhausted):
		writeV1Error(w, http.StatusTooManyRequests, "budget_exhausted",
			"paid gateway budget exhausted; no eligible variant")
	default:
		writeV1Error(w, http.StatusBadGateway, "upstream_error",
			"every eligible variant failed before the first token")
	}
}

// isSSEResponse reports whether the answer is an SSE stream (§6.1).
func isSSEResponse(resp *http.Response) bool {
	return strings.Contains(resp.Header.Get("Content-Type"), "text/event-stream")
}

// hopResponseHeaders are the response headers never copied (§6.1:
// hop-by-hop per HTTP semantics; Content-Length/Content-Encoding are
// managed by the local transport, which already decompressed the body).
var hopResponseHeaders = map[string]bool{
	"Connection":          true,
	"Keep-Alive":          true,
	"Proxy-Connection":    true,
	"Proxy-Authenticate":  true,
	"Proxy-Authorization": true,
	"Te":                  true,
	"Trailer":             true,
	"Transfer-Encoding":   true,
	"Upgrade":             true,
	"Content-Length":      true,
	"Content-Encoding":    true,
}

// copyResponseHeaders copies the upstream answer headers to the client
// except the hop-by-hop and transport-managed ones.
func copyResponseHeaders(dst, src http.Header) {
	for name, vals := range src {
		if hopResponseHeaders[name] {
			continue
		}
		for _, v := range vals {
			dst.Add(name, v)
		}
	}
}

// isRetryStatus reports whether the status counts as a failure for the
// failover (§6.2: health.retry_statuses).
func isRetryStatus(snap *config.Config, status int) bool {
	for _, s := range snap.Health.RetryStatuses {
		if s == status {
			return true
		}
	}
	return false
}

// findAliasByID returns the alias with the given id, or nil.
func findAliasByID(cfg *config.Config, id string) *config.Alias {
	for i := range cfg.Aliases {
		if cfg.Aliases[i].ID == id {
			return &cfg.Aliases[i]
		}
	}
	return nil
}

// findGatewayByID returns the gateway with the given id, or nil.
func findGatewayByID(cfg *config.Config, id string) *config.Gateway {
	for i := range cfg.Gateways {
		if cfg.Gateways[i].ID == id {
			return &cfg.Gateways[i]
		}
	}
	return nil
}

// splitVariantStr splits a "gateway/model" id at the first "/".
func splitVariantStr(v string) (gwID, model string, ok bool) {
	gwID, model, ok = strings.Cut(v, "/")
	if !ok || gwID == "" || model == "" {
		return "", "", false
	}
	return gwID, model, true
}

// parseChatBody validates the chat structure (§6.1: "not valid JSON for
// the OpenAI chat shape, missing model, messages not a list" → 400) and
// extracts the session-key inputs and the tool names. The returned
// string is the malformed message ("" when the body is valid).
func parseChatBody(body []byte) (*chatBody, string) {
	var raw struct {
		Model    json.RawMessage `json:"model"`
		User     json.RawMessage `json:"user"`
		Messages json.RawMessage `json:"messages"`
		Tools    json.RawMessage `json:"tools"`
		Stream   json.RawMessage `json:"stream"`
	}
	if err := json.Unmarshal(body, &raw); err != nil {
		return nil, "body is not a valid chat request"
	}
	if len(raw.Model) == 0 || isJSONNull(raw.Model) {
		return nil, "malformed request: model is missing"
	}
	var model string
	if err := json.Unmarshal(raw.Model, &model); err != nil {
		return nil, "malformed request: model is not a string"
	}
	if len(raw.Messages) == 0 || isJSONNull(raw.Messages) {
		return nil, "malformed request: messages is missing"
	}
	var msgsRaw []json.RawMessage
	if err := json.Unmarshal(raw.Messages, &msgsRaw); err != nil {
		return nil, "malformed request: messages is not a list"
	}
	msgs := make([]router.DialogMessage, 0, len(msgsRaw))
	var promptChars int64
	for _, m := range msgsRaw {
		var msg struct {
			Role    string          `json:"role"`
			Content json.RawMessage `json:"content"`
		}
		if err := json.Unmarshal(m, &msg); err != nil {
			return nil, "malformed request: a message is not an object"
		}
		if msg.Role == "" {
			return nil, "malformed request: a message has no role"
		}
		text, err := contentText(msg.Content)
		if err != nil {
			return nil, "malformed request: a message content is neither a string nor a list"
		}
		msgs = append(msgs, router.DialogMessage{Role: msg.Role, Text: text})
		promptChars += int64(len(msg.Role)) + int64(len(text))
	}

	var toolNames []string
	if len(raw.Tools) > 0 && !isJSONNull(raw.Tools) {
		var toolsRaw []json.RawMessage
		if err := json.Unmarshal(raw.Tools, &toolsRaw); err != nil {
			return nil, "malformed request: tools is not a list"
		}
		for _, t := range toolsRaw {
			name := toolEntryName(t)
			if name != "" {
				toolNames = append(toolNames, name)
			}
		}
	}

	if len(raw.Stream) > 0 && !isJSONNull(raw.Stream) {
		var stream bool
		if err := json.Unmarshal(raw.Stream, &stream); err != nil {
			return nil, "malformed request: stream is not a boolean"
		}
	}

	user := ""
	if len(raw.User) > 0 && !isJSONNull(raw.User) {
		// A non-string user degrades to "" (the session key falls through
		// to the next link of the §7.1 chain).
		_ = json.Unmarshal(raw.User, &user)
	}

	return &chatBody{
		Model:       model,
		User:        user,
		Messages:    msgs,
		ToolNames:   toolNames,
		PromptChars: promptChars,
	}, ""
}

// toolEntryName extracts the tool name of one request tools[] entry
// (the OpenAI shape function.name, tolerating a top-level name).
func toolEntryName(t json.RawMessage) string {
	var tool struct {
		Name     string `json:"name"`
		Function *struct {
			Name string `json:"name"`
		} `json:"function"`
	}
	if err := json.Unmarshal(t, &tool); err != nil {
		return ""
	}
	if tool.Function != nil && tool.Function.Name != "" {
		return tool.Function.Name
	}
	return tool.Name
}

// contentText extracts the text of one message content: a plain string
// or the concatenation of the "text" parts of a content list.
func contentText(content json.RawMessage) (string, error) {
	if len(content) == 0 || isJSONNull(content) {
		return "", nil
	}
	if content[0] == '"' {
		var s string
		if err := json.Unmarshal(content, &s); err != nil {
			return "", err
		}
		return s, nil
	}
	if content[0] == '[' {
		var parts []struct {
			Type string `json:"type"`
			Text string `json:"text"`
		}
		if err := json.Unmarshal(content, &parts); err != nil {
			return "", err
		}
		var b strings.Builder
		for _, p := range parts {
			if p.Type == "text" {
				b.WriteString(p.Text)
			}
		}
		return b.String(), nil
	}
	return "", errors.New("content is neither a string nor a list")
}

// isJSONNull reports whether the raw JSON value is null.
func isJSONNull(raw json.RawMessage) bool {
	return len(raw) == 4 && string(raw) == "null"
}

// removeToolsFromBody rebuilds the request body without the dropped
// tools (§6.1 filter_request: the rebuild happens once, before the
// upstream call, and only when a rule actually matches). The upstream
// client sets Content-Length from the rebuilt body. ok is false when
// the body cannot be rebuilt or nothing was dropped — the original body
// stays.
func removeToolsFromBody(body []byte, dropped []string) ([]byte, bool) {
	drop := make(map[string]bool, len(dropped))
	for _, n := range dropped {
		drop[n] = true
	}
	var obj map[string]json.RawMessage
	if err := json.Unmarshal(body, &obj); err != nil {
		return nil, false
	}
	toolsRaw, ok := obj["tools"]
	if !ok {
		return nil, false
	}
	var tools []json.RawMessage
	if err := json.Unmarshal(toolsRaw, &tools); err != nil {
		return nil, false
	}
	kept := make([]json.RawMessage, 0, len(tools))
	for _, t := range tools {
		if name := toolEntryName(t); name != "" && drop[name] {
			continue
		}
		kept = append(kept, t)
	}
	if len(kept) == len(tools) {
		return nil, false // nothing matched: no rebuild (§6.1)
	}
	rebuilt, err := json.Marshal(kept)
	if err != nil {
		return nil, false
	}
	obj["tools"] = rebuilt
	out, err := json.Marshal(obj)
	if err != nil {
		return nil, false
	}
	return out, true
}
