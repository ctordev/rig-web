package usage

import (
	"database/sql"
	"encoding/json"
	"fmt"
	"sort"
	"time"
)

// speedsWindowS is the trailing window of Speeds() (§17.4 step 9: the
// last 60 s of records).
const speedsWindowS = 60

// toolTopLimit is the size of the top list of /api/toolcalls (B.12).
const toolTopLimit = 10

// resolveWindow maps a StatsQuery to unix-second bounds [from, to) and
// the window name (§9.3). Empty window names mean "today"; unknown names
// and malformed RFC3339 overrides are errors. from/to override the
// window bounds when set.
//
// Window semantics: today/yesterday are local calendar days, month is
// the local calendar month, week is the trailing 7×24 h (the plan fixes
// no week-start convention), all starts at the beginning of time. The
// bound is half-open: windows ending at "now" end at now+1 so a record
// stamped with the current second belongs to the window (the hourly
// aggregate buckets include the whole current hour; the raw queries must
// agree with them).
func resolveWindow(q StatsQuery, now time.Time) (from, to int64, name string, err error) {
	name = q.Window
	if name == "" {
		name = "today"
	}
	nowS := now.Unix()
	switch name {
	case "today":
		from = localDayStart(now)
		to = nowS + 1
	case "yesterday":
		from = localDayStart(now.AddDate(0, 0, -1))
		to = localDayStart(now)
	case "week":
		from = nowS - 7*24*3600
		to = nowS + 1
	case "month":
		from = localMonthStart(now)
		to = nowS + 1
	case "all":
		from = 0
		to = nowS + 1
	default:
		return 0, 0, "", fmt.Errorf("usage: unknown stats window %q", name)
	}
	if q.From != "" {
		t, err := time.Parse(time.RFC3339, q.From)
		if err != nil {
			return 0, 0, "", fmt.Errorf("usage: invalid from %q: %w", q.From, err)
		}
		from = t.Unix()
	}
	if q.To != "" {
		t, err := time.Parse(time.RFC3339, q.To)
		if err != nil {
			return 0, 0, "", fmt.Errorf("usage: invalid to %q: %w", q.To, err)
		}
		to = t.Unix()
	}
	if from > to {
		return 0, 0, "", fmt.Errorf("usage: invalid window: from after to")
	}
	return from, to, name, nil
}

// rfc3339 renders unix seconds as an RFC3339 string in the local zone
// (§9.3: every API timestamp is RFC3339).
func rfc3339(ts int64) string {
	return time.Unix(ts, 0).Format(time.RFC3339)
}

// Stats answers GET /api/stats (§9.3, B.11): totals, hourly series,
// gateway/model/class breakdowns, cost and the external share. The
// heavy path reads the aggregates (agg_hour), never the raw rows; only
// the dimensions the aggregates do not carry (failovers, external,
// agent class) and the optional probe delta (§9.3 include_probes) come
// from indexed raw queries.
func (j *Journal) Stats(q StatsQuery) (StatsResult, error) {
	now := time.Now()
	from, to, name, err := resolveWindow(q, now)
	if err != nil {
		return StatsResult{}, err
	}
	b := newStatsBuilder(j)

	aggRows, err := j.queryAggHour(from, to)
	if err != nil {
		return StatsResult{}, err
	}
	for i := range aggRows {
		r := &aggRows[i]
		b.foldMeasures(r.hour, r.gateway, r.model,
			r.requests, r.errors, r.prompt, r.completion, r.cached,
			r.ttftSum, r.ttftCount, r.toksSum, r.toksCount)
	}

	// Failovers, external share and the class breakdown need the raw
	// dimensions; one grouped query covers all three (real records).
	// The query describes the same records the aggregates already
	// counted, so it only folds the dimensions — never the measures.
	auxRows, err := j.queryAuxGroups(from, to, []string{sourceReal})
	if err != nil {
		return StatsResult{}, err
	}
	for i := range auxRows {
		g := &auxRows[i]
		b.foldDims(g.gateway, g.model, g.class, g.external, g.paid,
			g.requests, g.prompt, g.completion, g.cached, g.toksSum, g.toksCount, g.failovers)
	}

	if q.IncludeProbes {
		// The probe delta: probes never enter the aggregates (§9.1), so
		// the flag merges the bounded probe rows of the window (§8.2
		// bounds probe volume by design). Probe rows carry both their
		// measures and their dimensions.
		probeRows, err := j.queryProbeRows(from, to)
		if err != nil {
			return StatsResult{}, err
		}
		for i := range probeRows {
			r := &probeRows[i]
			b.foldMeasures(hourStart(r.TS), r.Gateway, r.Model,
				1, boolToInt(isErrRecord(r)), r.PromptTokens, r.CompletionTokens, r.CachedTokens,
				sampleTTFT(r), sampleTTFTN(r), sampleTok(r), sampleTokN(r))
			b.foldDims(r.Gateway, r.Model, r.AgentClass, r.External, r.Paid,
				1, r.PromptTokens, r.CompletionTokens, r.CachedTokens,
				sampleTok(r), sampleTokN(r), failoverCount(r))
		}
	}

	return b.result(name, from, to), nil
}

func boolToInt(b bool) int64 {
	if b {
		return 1
	}
	return 0
}

func sampleTTFT(r *Record) float64 {
	if r.TTFTMs > 0 {
		return r.TTFTMs
	}
	return 0
}

func sampleTTFTN(r *Record) int64 {
	if r.TTFTMs > 0 {
		return 1
	}
	return 0
}

func sampleTok(r *Record) float64 {
	if r.TokS > 0 {
		return r.TokS
	}
	return 0
}

func sampleTokN(r *Record) int64 {
	if r.TokS > 0 {
		return 1
	}
	return 0
}

func failoverCount(r *Record) int64 {
	if r.FailoverFrom != "" {
		return 1
	}
	return 0
}

// statsBuilder folds aggregate rows, raw dimension groups and probe rows
// into the one StatsResult. The hour dimension is 0 for rows that carry
// no hour (the raw dimension groups); those only feed totals, external,
// failovers and the class breakdown — the series comes from the hourly
// rows alone.
type statsBuilder struct {
	j      *Journal
	totals StatsTotals
	ext    ExternalTotals
	gw     map[string]*gwAcc
	model  map[string]*modelAcc
	class  map[string]*classAcc
	series map[int64]*seriesAcc
}

type gwAcc struct {
	row     GatewayBreakdown
	toksSum float64
	toksN   int64
	ttftSum float64
	ttftN   int64
}

type modelAcc struct {
	row     ModelBreakdown
	toksSum float64
	toksN   int64
	ttftSum float64
	ttftN   int64
}

type classAcc struct {
	row     ClassBreakdown
	toksSum float64
	toksN   int64
}

type seriesAcc struct {
	requests int64
	tokens   int64
	toksSum  float64
	toksN    int64
	ttftSum  float64
	ttftN    int64
}

func newStatsBuilder(j *Journal) *statsBuilder {
	return &statsBuilder{
		j:      j,
		gw:     make(map[string]*gwAcc),
		model:  make(map[string]*modelAcc),
		class:  make(map[string]*classAcc),
		series: make(map[int64]*seriesAcc),
	}
}

// foldMeasures folds one measure group (aggregate rows and probe rows)
// into the totals, the hourly series, the gateway and model breakdowns.
// The hour dimension is 0 for rows without one (those skip the series).
func (b *statsBuilder) foldMeasures(hour int64, gateway, model string,
	requests, errors, prompt, completion, cached int64,
	ttftSum float64, ttftN int64, toksSum float64, toksN int64,
) {
	key := gateway + "/" + model
	cost := costUSD(prompt, cached, completion, b.j.priceFor(gateway, model))
	tokens := prompt + completion

	b.totals.Requests += requests
	b.totals.Errors += errors
	b.totals.PromptTokens += prompt
	b.totals.CompletionTokens += completion
	b.totals.CostUSD += cost

	g := b.gw[gateway]
	if g == nil {
		g = &gwAcc{row: GatewayBreakdown{Gateway: gateway}}
		b.gw[gateway] = g
	}
	g.row.Requests += requests
	g.row.Errors += errors
	g.row.Tokens += tokens
	g.row.CostUSD += cost
	g.toksSum += toksSum
	g.toksN += toksN
	g.ttftSum += ttftSum
	g.ttftN += ttftN

	m := b.model[key]
	if m == nil {
		m = &modelAcc{row: ModelBreakdown{Model: key}}
		b.model[key] = m
	}
	m.row.Requests += requests
	m.row.Errors += errors
	m.row.Tokens += tokens
	m.row.CostUSD += cost
	m.toksSum += toksSum
	m.toksN += toksN
	m.ttftSum += ttftSum
	m.ttftN += ttftN

	if hour > 0 {
		s := b.series[hour]
		if s == nil {
			s = &seriesAcc{}
			b.series[hour] = s
		}
		s.requests += requests
		s.tokens += tokens
		s.toksSum += toksSum
		s.toksN += toksN
		s.ttftSum += ttftSum
		s.ttftN += ttftN
	}
}

// foldDims folds one dimension group (the raw grouped query and probe
// rows) into the dimensions the aggregates do not carry: failovers, the
// external share, the class breakdown and the gateway marks. It never
// touches the totals' measure sums — those come from foldMeasures, which
// already counted the same records exactly once.
func (b *statsBuilder) foldDims(gateway, model, class string, external, paid bool,
	requests, prompt, completion, cached int64, toksSum float64, toksN int64, failovers int64,
) {
	b.totals.Failovers += failovers

	if external {
		cost := costUSD(prompt, cached, completion, b.j.priceFor(gateway, model))
		b.ext.Requests += requests
		b.ext.Tokens += prompt + completion
		b.ext.CostUSD += cost
	}

	if g := b.gw[gateway]; g != nil {
		g.row.External = g.row.External || external
		g.row.Paid = g.row.Paid || paid
	}

	if class != "" {
		cost := costUSD(prompt, cached, completion, b.j.priceFor(gateway, model))
		c := b.class[class]
		if c == nil {
			c = &classAcc{row: ClassBreakdown{AgentClass: class}}
			b.class[class] = c
		}
		c.row.Requests += requests
		c.row.Tokens += prompt + completion
		c.row.CostUSD += cost
		c.toksSum += toksSum
		c.toksN += toksN
	}
}

func (b *statsBuilder) result(name string, from, to int64) StatsResult {
	res := StatsResult{
		Window:    StatsWindow{Name: name, From: rfc3339(from), To: rfc3339(to)},
		Totals:    b.totals,
		ByGateway: make([]GatewayBreakdown, 0, len(b.gw)),
		ByModel:   make([]ModelBreakdown, 0, len(b.model)),
		ByClass:   make([]ClassBreakdown, 0, len(b.class)),
		Series:    make([]StatsBucket, 0, len(b.series)),
	}
	if b.totals.Requests > 0 {
		b.ext.SharePct = float64(b.ext.Requests) * 100 / float64(b.totals.Requests)
	}
	res.External = b.ext

	for _, g := range b.gw {
		if g.toksN > 0 {
			g.row.TokSAvg = g.toksSum / float64(g.toksN)
		}
		if g.ttftN > 0 {
			g.row.TTFTMsAvg = g.ttftSum / float64(g.ttftN)
		}
		res.ByGateway = append(res.ByGateway, g.row)
	}
	sort.Slice(res.ByGateway, func(i, k int) bool {
		if res.ByGateway[i].Requests != res.ByGateway[k].Requests {
			return res.ByGateway[i].Requests > res.ByGateway[k].Requests
		}
		return res.ByGateway[i].Gateway < res.ByGateway[k].Gateway
	})

	for _, m := range b.model {
		if m.toksN > 0 {
			m.row.TokSAvg = m.toksSum / float64(m.toksN)
		}
		if m.ttftN > 0 {
			m.row.TTFTMsAvg = m.ttftSum / float64(m.ttftN)
		}
		res.ByModel = append(res.ByModel, m.row)
	}
	sort.Slice(res.ByModel, func(i, k int) bool {
		if res.ByModel[i].Requests != res.ByModel[k].Requests {
			return res.ByModel[i].Requests > res.ByModel[k].Requests
		}
		return res.ByModel[i].Model < res.ByModel[k].Model
	})

	for _, c := range b.class {
		if c.toksN > 0 {
			c.row.TokSAvg = c.toksSum / float64(c.toksN)
		}
		res.ByClass = append(res.ByClass, c.row)
	}
	sort.Slice(res.ByClass, func(i, k int) bool {
		if res.ByClass[i].Requests != res.ByClass[k].Requests {
			return res.ByClass[i].Requests > res.ByClass[k].Requests
		}
		return res.ByClass[i].AgentClass < res.ByClass[k].AgentClass
	})

	hours := make([]int64, 0, len(b.series))
	for h := range b.series {
		hours = append(hours, h)
	}
	sort.Slice(hours, func(i, k int) bool { return hours[i] < hours[k] })
	for _, h := range hours {
		s := b.series[h]
		bk := StatsBucket{TS: rfc3339(h), Requests: s.requests, Tokens: s.tokens}
		if s.toksN > 0 {
			bk.TokS = s.toksSum / float64(s.toksN)
		}
		if s.ttftN > 0 {
			bk.TTFTMs = s.ttftSum / float64(s.ttftN)
		}
		res.Series = append(res.Series, bk)
	}
	return res
}

// Speeds answers GET /api/stats/speeds (§9.3): the per-model speed over
// the last 60 s of real records. Estimated is true when any contributing
// record carried estimated token counts (§6.1 chunk estimation).
func (j *Journal) Speeds() []ModelSpeed {
	nowS := time.Now().Unix()
	rows, err := j.db.Query(`SELECT gateway, model,
		AVG(CASE WHEN tok_s > 0 THEN tok_s END),
		MAX(tokens_estimated)
		FROM requests
		WHERE ts >= ? AND ts <= ? AND source = 'real'
		GROUP BY gateway, model`, nowS-speedsWindowS, nowS)
	if err != nil {
		logf("usage: speeds query: %v", err)
		return []ModelSpeed{}
	}
	defer rows.Close()
	out := make([]ModelSpeed, 0, 8)
	for rows.Next() {
		var (
			gateway, model string
			avg            sql.NullFloat64
			estimated      int
		)
		if err := rows.Scan(&gateway, &model, &avg, &estimated); err != nil {
			logf("usage: speeds scan: %v", err)
			return []ModelSpeed{}
		}
		ms := ModelSpeed{Model: gateway + "/" + model, Estimated: estimated != 0}
		if avg.Valid {
			ms.TokS = avg.Float64
		}
		out = append(out, ms)
	}
	if err := rows.Err(); err != nil {
		logf("usage: speeds rows: %v", err)
	}
	sort.Slice(out, func(i, k int) bool { return out[i].Model < out[k].Model })
	return out
}

// GatewaySpeeds returns the live per-gateway view (the same values the
// ring sampler publishes — real records only, §9.2). The gateway tok_s
// prefers the LIVE registry: the sum of the gateway's models' LAST
// PUBLISHED rates. The read is NON-CONSUMING (single-consumer rule,
// SPEED-CAL): it never advances the Δ/Δt windows, so the status/monitor
// tok_s equals the last published chart value by construction — card
// and chart from one source. Gateways without live entries fall back
// to the commit-driven rolling mean; ttft_ms stays commit-driven. A
// gateway with only live entries (busy before any completion landed)
// is listed too.
func (j *Journal) GatewaySpeeds() []GatewaySpeed {
	now := time.Now()
	vals := j.win.gatewayValues(now.Unix())
	live := gatewayRateSums(j.publishedRates())
	out := make([]GatewaySpeed, 0, len(vals)+len(live))
	seen := make(map[string]bool, len(vals)+len(live))
	for id, gs := range vals {
		seen[id] = true
		g := GatewaySpeed{Gateway: id, TokS: gs.tokS, TTFTMs: gs.ttftMs}
		if rate, ok := live[id]; ok {
			g.TokS = rate
		}
		out = append(out, g)
	}
	for id, rate := range live {
		if seen[id] {
			continue
		}
		out = append(out, GatewaySpeed{Gateway: id, TokS: rate})
	}
	sort.Slice(out, func(i, k int) bool { return out[i].Gateway < out[k].Gateway })
	return out
}

// ToolCallStats answers GET /api/toolcalls (§9.3, B.12): calls and
// blocks by tool, model, gateway and agent class, the top list and the
// aggregated block reasons. Real records only (the method carries no
// include_probes flag). The window contract is the shared one of
// resolveWindow: a named window plus the optional RFC3339 from/to
// overrides, bounds half-open [from, to) — the same window /api/stats
// answers, so every stats section honors one period.
func (j *Journal) ToolCallStats(q StatsQuery) (ToolCallStats, error) {
	now := time.Now()
	from, to, _, err := resolveWindow(q, now)
	if err != nil {
		return ToolCallStats{}, err
	}
	rows, err := j.db.Query(`SELECT gateway, model, agent_class, tool_calls, tool_blocked
		FROM requests
		WHERE ts >= ? AND ts < ? AND source = 'real'
		  AND (tool_calls IS NOT NULL OR tool_blocked IS NOT NULL)`, from, to)
	if err != nil {
		return ToolCallStats{}, fmt.Errorf("usage: toolcalls query: %w", err)
	}
	defer rows.Close()

	out := ToolCallStats{
		ByTool:    make([]ToolByTool, 0, 8),
		ByModel:   make([]ToolByTool, 0, 8),
		ByGateway: make([]ToolByTool, 0, 8),
		ByClass:   make([]ToolByTool, 0, 8),
		Top:       make([]ToolByTool, 0, toolTopLimit),
		Blocks:    make([]ToolBlock, 0, 8),
	}
	byTool := make(map[string]*toolAcc)
	byModel := make(map[string]*toolAcc)
	byGateway := make(map[string]*toolAcc)
	byClass := make(map[string]*toolAcc)
	type blockKey struct{ tool, rule, reason string }
	blocks := make(map[blockKey]int64)

	for rows.Next() {
		var (
			gateway, model, class  string
			toolCalls, toolBlocked *string
		)
		if err := rows.Scan(&gateway, &model, &class, &toolCalls, &toolBlocked); err != nil {
			return ToolCallStats{}, fmt.Errorf("usage: toolcalls scan: %w", err)
		}
		var calls []string
		if toolCalls != nil && *toolCalls != "" {
			if err := json.Unmarshal([]byte(*toolCalls), &calls); err != nil {
				logf("usage: toolcalls decode for %s/%s: %v", gateway, model, err)
				continue
			}
		}
		modelKey := gateway + "/" + model
		for _, tool := range calls {
			out.Totals.Calls++
			addToolCall(byTool, tool, 1, 0)
			addToolCall(byModel, modelKey, 1, 0)
			addToolCall(byGateway, gateway, 1, 0)
			if class != "" {
				addToolCall(byClass, class, 1, 0)
			}
		}
		if toolBlocked != nil && *toolBlocked != "" {
			tool, rule, reason := parseToolBlocked(*toolBlocked)
			out.Totals.Blocked++
			if tool != "" {
				addToolCall(byTool, tool, 0, 1)
				addToolCall(byModel, modelKey, 0, 1)
				addToolCall(byGateway, gateway, 0, 1)
				if class != "" {
					addToolCall(byClass, class, 0, 1)
				}
			}
			blocks[blockKey{tool, rule, reason}]++
		}
	}
	if err := rows.Err(); err != nil {
		return ToolCallStats{}, fmt.Errorf("usage: toolcalls rows: %w", err)
	}

	out.ByTool = toolRows(byTool, func(k string) ToolByTool { return ToolByTool{Tool: k} })
	out.ByModel = toolRows(byModel, func(k string) ToolByTool { return ToolByTool{Model: k} })
	out.ByGateway = toolRows(byGateway, func(k string) ToolByTool { return ToolByTool{Gateway: k} })
	out.ByClass = toolRows(byClass, func(k string) ToolByTool { return ToolByTool{Class: k} })
	top := toolRows(byTool, func(k string) ToolByTool { return ToolByTool{Tool: k} })
	if len(top) > toolTopLimit {
		top = top[:toolTopLimit]
	}
	out.Top = top
	for k, count := range blocks {
		out.Blocks = append(out.Blocks, ToolBlock{Tool: k.tool, Count: count, Rule: k.rule, Reason: k.reason})
	}
	sort.Slice(out.Blocks, func(i, k int) bool {
		if out.Blocks[i].Count != out.Blocks[k].Count {
			return out.Blocks[i].Count > out.Blocks[k].Count
		}
		return out.Blocks[i].Tool < out.Blocks[k].Tool
	})
	return out, nil
}

// toolAcc is one dimension key's call/block counters.
type toolAcc struct {
	calls   int64
	blocked int64
}

func addToolCall(m map[string]*toolAcc, key string, calls, blocked int64) {
	a := m[key]
	if a == nil {
		a = &toolAcc{}
		m[key] = a
	}
	a.calls += calls
	a.blocked += blocked
}

// toolRows converts one dimension map to sorted rows; newKey fills the
// identifying field of the dimension (B.12: the empty fields of the
// unused dimensions are omitted).
func toolRows(m map[string]*toolAcc, newKey func(string) ToolByTool) []ToolByTool {
	out := make([]ToolByTool, 0, len(m))
	for k, a := range m {
		row := newKey(k)
		row.Calls = a.calls
		row.Blocked = a.blocked
		out = append(out, row)
	}
	sort.Slice(out, func(i, k int) bool {
		if out[i].Calls != out[k].Calls {
			return out[i].Calls > out[k].Calls
		}
		return toolRowKey(out[i]) < toolRowKey(out[k])
	})
	return out
}

func toolRowKey(r ToolByTool) string {
	switch {
	case r.Tool != "":
		return r.Tool
	case r.Model != "":
		return r.Model
	case r.Gateway != "":
		return r.Gateway
	default:
		return r.Class
	}
}

// DayBrief answers the stats_brief of /api/monitor/state (§10.6): today's
// requests, tokens and errors (real records) plus the external share.
func (j *Journal) DayBrief() DayBrief {
	now := time.Now()
	// Half-open day bound, same convention as resolveWindow: the record
	// stamped with the current second belongs to today.
	from, to := localDayStart(now), now.Unix()+1
	var brief DayBrief
	aggRows, err := j.queryAggHour(from, to)
	if err != nil {
		logf("usage: day brief aggregates: %v", err)
	}
	var externalRequests int64
	for i := range aggRows {
		r := &aggRows[i]
		brief.Requests += r.requests
		brief.Tokens += r.prompt + r.completion
		brief.Errors += r.errors
	}
	// The external share needs the per-record mark; one grouped query
	// over today's rows carries it.
	auxRows, err := j.queryAuxGroups(from, to, []string{sourceReal})
	if err != nil {
		logf("usage: day brief external share: %v", err)
	} else {
		for i := range auxRows {
			if auxRows[i].external {
				externalRequests += auxRows[i].requests
			}
		}
	}
	if brief.Requests > 0 {
		brief.ExternalSharePct = float64(externalRequests) * 100 / float64(brief.Requests)
	}
	return brief
}
