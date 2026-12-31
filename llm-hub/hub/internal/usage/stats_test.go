package usage

import (
	"math"
	"testing"
	"time"

	"llm-hub/internal/config"
)

func almostEqual(a, b float64) bool {
	return math.Abs(a-b) < 1e-9
}

func TestStatsTotalsBreakdownsCost(t *testing.T) {
	// §17.4 step 9 + acceptance: totals, series, breakdowns, cost and
	// the external share over seeded records. The window "all" keeps the
	// expectations independent of the wall clock.
	j, _ := newTestJournal(t, nil)
	now := time.Now().Unix()
	seedRecords(t, j,
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
			PromptTokens: 1000, CompletionTokens: 500, CachedTokens: 200,
			TTFTMs: 100, TokS: 20, Session: "sess-1", Alias: "alias-1"},
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 500,
			Error: "upstream 500", PromptTokens: 100, FailoverFrom: "gateway-b"},
		Record{TS: now, Gateway: "gateway-b", Model: "model-x", Source: "real", Status: 200,
			PromptTokens: 200, CompletionTokens: 100, AgentClass: "scout",
			External: true, Paid: true, Session: "sess-2"},
	)

	res, err := j.Stats(StatsQuery{Window: "all"})
	if err != nil {
		t.Fatalf("Stats: %v", err)
	}

	// Totals.
	tot := res.Totals
	if tot.Requests != 3 || tot.Errors != 1 || tot.Failovers != 1 {
		t.Errorf("totals r/e/f = %d/%d/%d, want 3/1/1", tot.Requests, tot.Errors, tot.Failovers)
	}
	if tot.PromptTokens != 1300 || tot.CompletionTokens != 600 {
		t.Errorf("totals tokens = %d/%d, want 1300/600", tot.PromptTokens, tot.CompletionTokens)
	}
	// Cost at the snapshot prices: gateway-a/model-pro 3/15/0.3 per M,
	// gateway-b/model-x 1/2/0 per M; cached tokens priced at the cache
	// rate instead of the input rate.
	wantCost := (800*3.0 + 200*0.3 + 500*15.0) / 1e6 // r1
	wantCost += 100 * 3.0 / 1e6                      // r2
	wantCost += (200*1.0 + 100*2.0) / 1e6            // r3
	if !almostEqual(tot.CostUSD, wantCost) {
		t.Errorf("total cost = %v, want %v", tot.CostUSD, wantCost)
	}

	// External share (B.11: the share is the requests share).
	if res.External.Requests != 1 || res.External.Tokens != 300 {
		t.Errorf("external r/t = %d/%d, want 1/300", res.External.Requests, res.External.Tokens)
	}
	if !almostEqual(res.External.SharePct, 100.0/3.0) {
		t.Errorf("external share = %v, want %v", res.External.SharePct, 100.0/3.0)
	}

	// Gateway breakdown.
	if len(res.ByGateway) != 2 {
		t.Fatalf("by_gateway rows = %d, want 2", len(res.ByGateway))
	}
	ga := res.ByGateway[0] // requests desc: gateway-a first
	if ga.Gateway != "gateway-a" || ga.Requests != 2 || ga.Errors != 1 || ga.Tokens != 1600 {
		t.Errorf("gateway-a row = %+v", ga)
	}
	if !almostEqual(ga.TokSAvg, 20) || !almostEqual(ga.TTFTMsAvg, 100) {
		t.Errorf("gateway-a averages = %v/%v, want 20/100", ga.TokSAvg, ga.TTFTMsAvg)
	}
	if ga.External || ga.Paid {
		t.Errorf("gateway-a must not carry external/paid marks")
	}
	gb := res.ByGateway[1]
	if gb.Gateway != "gateway-b" || !gb.External || !gb.Paid || gb.Tokens != 300 {
		t.Errorf("gateway-b row = %+v", gb)
	}

	// Model breakdown ("gateway/model" keys).
	if len(res.ByModel) != 2 {
		t.Fatalf("by_model rows = %d, want 2", len(res.ByModel))
	}
	if res.ByModel[0].Model != "gateway-a/model-pro" || res.ByModel[0].Requests != 2 {
		t.Errorf("by_model[0] = %+v", res.ByModel[0])
	}
	if res.ByModel[1].Model != "gateway-b/model-x" || res.ByModel[1].Requests != 1 {
		t.Errorf("by_model[1] = %+v", res.ByModel[1])
	}

	// Agent-class breakdown (class-less records carry no class row).
	if len(res.ByClass) != 1 {
		t.Fatalf("by_class rows = %d, want 1", len(res.ByClass))
	}
	if res.ByClass[0].AgentClass != "scout" || res.ByClass[0].Requests != 1 || res.ByClass[0].Tokens != 300 {
		t.Errorf("by_class[0] = %+v", res.ByClass[0])
	}

	// Hourly series: all three records share one hour.
	if len(res.Series) != 1 {
		t.Fatalf("series buckets = %d, want 1", len(res.Series))
	}
	sb := res.Series[0]
	if sb.Requests != 3 || sb.Tokens != 1900 {
		t.Errorf("series bucket = %+v, want requests 3 tokens 1900", sb)
	}
	if !almostEqual(sb.TokS, 20) || !almostEqual(sb.TTFTMs, 100) {
		t.Errorf("series bucket averages = %v/%v, want 20/100", sb.TokS, sb.TTFTMs)
	}
	if sb.TS == "" {
		t.Error("series bucket ts must be RFC3339")
	}
	if _, err := time.Parse(time.RFC3339, res.Window.From); err != nil {
		t.Errorf("window from not RFC3339: %v", err)
	}
}

func TestStatsAggregatesMatchRawSums(t *testing.T) {
	// §17.4 step 4: the aggregates the worker maintains equal the raw
	// sums of the requests table.
	j, _ := newTestJournal(t, nil)
	now := time.Now().Unix()
	seedRecords(t, j,
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
			PromptTokens: 100, CompletionTokens: 50, TTFTMs: 10, TokS: 5},
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 404,
			Error: "not found", PromptTokens: 10},
		Record{TS: now - 7200, Gateway: "gateway-b", Model: "model-x", Source: "real", Status: 200,
			PromptTokens: 5, CompletionTokens: 5, TTFTMs: 20, TokS: 8},
		// Probes stay out of the aggregates.
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "probe", Status: 200,
			PromptTokens: 999, CompletionTokens: 999},
	)

	var rawReqs, rawErrs, rawPT, rawCT int64
	err := j.db.QueryRow(`SELECT COUNT(*),
		SUM(CASE WHEN status >= 400 OR error <> '' THEN 1 ELSE 0 END),
		COALESCE(SUM(prompt_tokens), 0), COALESCE(SUM(completion_tokens), 0)
		FROM requests WHERE source = 'real'`).Scan(&rawReqs, &rawErrs, &rawPT, &rawCT)
	if err != nil {
		t.Fatalf("raw sums: %v", err)
	}
	var aggReqs, aggErrs, aggPT, aggCT int64
	err = j.db.QueryRow(`SELECT COALESCE(SUM(requests), 0), COALESCE(SUM(errors), 0),
		COALESCE(SUM(prompt_tokens), 0), COALESCE(SUM(completion_tokens), 0)
		FROM agg_hour`).Scan(&aggReqs, &aggErrs, &aggPT, &aggCT)
	if err != nil {
		t.Fatalf("agg sums: %v", err)
	}
	if aggReqs != rawReqs || aggErrs != rawErrs || aggPT != rawPT || aggCT != rawCT {
		t.Errorf("agg (r/e/pt/ct) = %d/%d/%d/%d, raw = %d/%d/%d/%d",
			aggReqs, aggErrs, aggPT, aggCT, rawReqs, rawErrs, rawPT, rawCT)
	}
	// agg_day carries the same measures.
	var dayReqs, dayPT int64
	err = j.db.QueryRow(`SELECT COALESCE(SUM(requests), 0), COALESCE(SUM(prompt_tokens), 0) FROM agg_day`).
		Scan(&dayReqs, &dayPT)
	if err != nil {
		t.Fatalf("agg_day sums: %v", err)
	}
	if dayReqs != rawReqs || dayPT != rawPT {
		t.Errorf("agg_day (r/pt) = %d/%d, raw = %d/%d", dayReqs, dayPT, rawReqs, rawPT)
	}
	// Stats reads the aggregates: its totals equal both sides.
	res, err := j.Stats(StatsQuery{Window: "all"})
	if err != nil {
		t.Fatalf("Stats: %v", err)
	}
	if res.Totals.Requests != rawReqs || res.Totals.Errors != rawErrs ||
		res.Totals.PromptTokens != rawPT || res.Totals.CompletionTokens != rawCT {
		t.Errorf("stats totals = %+v, raw = %d/%d/%d/%d", res.Totals, rawReqs, rawErrs, rawPT, rawCT)
	}
}

func TestStatsProbeExclusion(t *testing.T) {
	// §9.3: probes are excluded from user totals; include_probes=1
	// includes them.
	j, _ := newTestJournal(t, nil)
	now := time.Now().Unix()
	seedRecords(t, j,
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
			PromptTokens: 100, CompletionTokens: 50},
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
			PromptTokens: 100, CompletionTokens: 50},
		Record{TS: now, Gateway: "gateway-b", Model: "model-x", Source: "probe", Status: 200,
			PromptTokens: 8, CompletionTokens: 8},
	)

	res, err := j.Stats(StatsQuery{Window: "all"})
	if err != nil {
		t.Fatalf("Stats: %v", err)
	}
	if res.Totals.Requests != 2 || res.Totals.PromptTokens != 200 {
		t.Errorf("default stats = %+v, want probes excluded", res.Totals)
	}
	for _, m := range res.ByModel {
		if m.Model == "gateway-b/model-x" {
			t.Error("probe model leaked into the default by_model")
		}
	}

	res, err = j.Stats(StatsQuery{Window: "all", IncludeProbes: true})
	if err != nil {
		t.Fatalf("Stats(include): %v", err)
	}
	if res.Totals.Requests != 3 || res.Totals.PromptTokens != 208 || res.Totals.CompletionTokens != 108 {
		t.Errorf("include_probes stats = %+v, want the probe merged", res.Totals)
	}
	var found bool
	for _, m := range res.ByModel {
		if m.Model == "gateway-b/model-x" && m.Requests == 1 && m.Tokens == 16 {
			found = true
		}
	}
	if !found {
		t.Error("probe model missing from the include_probes by_model")
	}

	// DayBrief stays probe-free (user summary).
	if brief := j.DayBrief(); brief.Requests != 2 {
		t.Errorf("day brief requests = %d, want 2 (probes excluded)", brief.Requests)
	}
}

func TestSpeedsEstimatedFlag(t *testing.T) {
	// §17.4 step 10: tokens_estimated round-trips through requests and
	// surfaces in Speeds; the window is the last 60 s; probes excluded.
	j, _ := newTestJournal(t, nil)
	now := time.Now().Unix()
	seedRecords(t, j,
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
			TokS: 10, TokensEstimated: true},
		Record{TS: now, Gateway: "gateway-b", Model: "model-x", Source: "real", Status: 200,
			TokS: 20},
		// Outside the 60 s window.
		Record{TS: now - 120, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
			TokS: 999},
		// Probe traffic never moves the speeds.
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "probe", Status: 200,
			TokS: 777, TokensEstimated: false},
	)
	speeds := j.Speeds()
	if len(speeds) != 2 {
		t.Fatalf("speeds = %d rows, want 2", len(speeds))
	}
	if speeds[0].Model != "gateway-a/model-pro" || !almostEqual(speeds[0].TokS, 10) || !speeds[0].Estimated {
		t.Errorf("speeds[0] = %+v, want gateway-a/model-pro tok_s 10 estimated", speeds[0])
	}
	if speeds[1].Model != "gateway-b/model-x" || !almostEqual(speeds[1].TokS, 20) || speeds[1].Estimated {
		t.Errorf("speeds[1] = %+v, want gateway-b/model-x tok_s 20 not estimated", speeds[1])
	}
}

func TestToolCallStats(t *testing.T) {
	// §17.4 step 9 + B.12: calls and blocks by tool, model, gateway and
	// class; top list; block reasons.
	j, _ := newTestJournal(t, nil)
	now := time.Now().Unix()
	seedRecords(t, j,
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
			AgentClass: "scout", ToolCalls: []string{"read_file", "read_file", "write_file"}},
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
			AgentClass: "scout", ToolCalls: []string{"shell_exec"},
			ToolBlocked: "shell_exec|class:scout|deny"},
		Record{TS: now, Gateway: "gateway-b", Model: "model-x", Source: "real", Status: 200,
			ToolCalls: []string{"read_file"}},
	)

	st, err := j.ToolCallStats(StatsQuery{Window: "all"})
	if err != nil {
		t.Fatalf("ToolCallStats: %v", err)
	}
	if st.Totals.Calls != 5 || st.Totals.Blocked != 1 {
		t.Errorf("tool totals = %+v, want 5 calls / 1 blocked", st.Totals)
	}
	byTool := toolRow(st.ByTool, "Tool")
	if byTool["read_file"].Calls != 3 || byTool["read_file"].Blocked != 0 {
		t.Errorf("by_tool read_file = %+v", byTool["read_file"])
	}
	if byTool["write_file"].Calls != 1 {
		t.Errorf("by_tool write_file = %+v", byTool["write_file"])
	}
	if byTool["shell_exec"].Calls != 1 || byTool["shell_exec"].Blocked != 1 {
		t.Errorf("by_tool shell_exec = %+v", byTool["shell_exec"])
	}
	byModel := toolRow(st.ByModel, "Model")
	if byModel["gateway-a/model-pro"].Calls != 4 || byModel["gateway-a/model-pro"].Blocked != 1 {
		t.Errorf("by_model gateway-a/model-pro = %+v", byModel["gateway-a/model-pro"])
	}
	if byModel["gateway-b/model-x"].Calls != 1 {
		t.Errorf("by_model gateway-b/model-x = %+v", byModel["gateway-b/model-x"])
	}
	byGateway := toolRow(st.ByGateway, "Gateway")
	if byGateway["gateway-a"].Calls != 4 || byGateway["gateway-a"].Blocked != 1 {
		t.Errorf("by_gateway gateway-a = %+v", byGateway["gateway-a"])
	}
	byClass := toolRow(st.ByClass, "Class")
	if byClass["scout"].Calls != 4 || byClass["scout"].Blocked != 1 {
		t.Errorf("by_class scout = %+v", byClass["scout"])
	}
	if len(st.ByClass) != 1 {
		t.Errorf("by_class rows = %d, want 1 (class-less record excluded)", len(st.ByClass))
	}
	if len(st.Top) == 0 || st.Top[0].Tool != "read_file" || st.Top[0].Calls != 3 {
		t.Errorf("top = %+v, want read_file first", st.Top)
	}
	if len(st.Blocks) != 1 {
		t.Fatalf("blocks = %d, want 1", len(st.Blocks))
	}
	blk := st.Blocks[0]
	if blk.Tool != "shell_exec" || blk.Count != 1 || blk.Rule != "class:scout" || blk.Reason != "deny" {
		t.Errorf("block = %+v", blk)
	}
}

func TestToolCallStatsWindowRange(t *testing.T) {
	// The toolcalls endpoint honors the same half-open window contract as
	// /api/stats (owner task 2026-12-31 «контроль + ручной диапазон»):
	// from/to are RFC3339 bounds applied after the named window, and the
	// covered range is half-open [from, to).
	j, _ := newTestJournal(t, nil)
	now := time.Now().Unix()
	from := now - 2*86400
	to := now - 86400
	seedRecords(t, j,
		// exactly at the lower bound: included (ts >= from)
		Record{TS: from, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
			ToolCalls: []string{"edge_in"}},
		// one second below the upper bound: included (ts < to)
		Record{TS: to - 1, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
			ToolCalls: []string{"inside"}, ToolBlocked: "inside|class:scout|deny"},
		// exactly at the upper bound: excluded (half-open)
		Record{TS: to, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
			ToolCalls: []string{"edge_out"}},
		// below the lower bound: excluded
		Record{TS: from - 86400, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
			ToolCalls: []string{"older"}},
	)

	q := StatsQuery{Window: "today", From: rfc3339(from), To: rfc3339(to)}
	st, err := j.ToolCallStats(q)
	if err != nil {
		t.Fatalf("ToolCallStats(range): %v", err)
	}
	if st.Totals.Calls != 2 || st.Totals.Blocked != 1 {
		t.Errorf("totals = %+v, want 2 calls / 1 blocked (edge_in + inside)", st.Totals)
	}
	byTool := toolRow(st.ByTool, "Tool")
	if _, ok := byTool["edge_in"]; !ok {
		t.Error("edge_in missing: the lower bound must be inclusive")
	}
	if _, ok := byTool["edge_out"]; ok {
		t.Error("edge_out present: the upper bound must be exclusive")
	}
	if _, ok := byTool["older"]; ok {
		t.Error("older present: a record before from leaked in")
	}

	// from > to: the resolveWindow error path (the API answers 400).
	if _, err := j.ToolCallStats(StatsQuery{Window: "all", From: rfc3339(now), To: rfc3339(now - 10)}); err == nil {
		t.Error("from after to accepted")
	}
	// malformed bounds: same error path.
	if _, err := j.ToolCallStats(StatsQuery{Window: "all", From: "nope"}); err == nil {
		t.Error("malformed from accepted")
	}
	// window-only behavior unchanged: an empty window name resolves to
	// today through resolveWindow (TestToolCallStats covers "all").
	if _, err := j.ToolCallStats(StatsQuery{}); err != nil {
		t.Errorf("ToolCallStats(empty query): %v", err)
	}
}

// toolRow indexes toolcall rows by their identifying field.
func toolRow(rows []ToolByTool, field string) map[string]ToolByTool {
	out := make(map[string]ToolByTool, len(rows))
	for _, r := range rows {
		switch field {
		case "Tool":
			out[r.Tool] = r
		case "Model":
			out[r.Model] = r
		case "Gateway":
			out[r.Gateway] = r
		case "Class":
			out[r.Class] = r
		}
	}
	return out
}

func TestDayBrief(t *testing.T) {
	j, _ := newTestJournal(t, nil)
	now := time.Now().Unix()
	seedRecords(t, j,
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
			PromptTokens: 100, CompletionTokens: 100},
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 500,
			Error: "boom", PromptTokens: 50},
		Record{TS: now, Gateway: "gateway-b", Model: "model-x", Source: "real", Status: 200,
			External: true, PromptTokens: 200, CompletionTokens: 200},
		// Probes and yesterday never enter the brief.
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "probe", Status: 200,
			PromptTokens: 9999},
		Record{TS: now - 86400, Gateway: "gateway-a", Model: "model-pro", Source: "real",
			Status: 200, PromptTokens: 8888},
	)
	brief := j.DayBrief()
	if brief.Requests != 3 || brief.Errors != 1 {
		t.Errorf("brief requests/errors = %d/%d, want 3/1", brief.Requests, brief.Errors)
	}
	// 200 (r1) + 50 (r2) + 400 (r3) = 650.
	if brief.Tokens != 650 {
		t.Errorf("brief tokens = %d, want 650", brief.Tokens)
	}
	if !almostEqual(brief.ExternalSharePct, 100.0/3.0) {
		t.Errorf("brief external share = %v, want %v", brief.ExternalSharePct, 100.0/3.0)
	}
}

func TestBudgetsByDayAndMonth(t *testing.T) {
	// §17.4 step 6 + §7.5: daily tokens (real + probe) and monthly cost
	// against the policy limits; null limits are unlimited.
	cfg := testConfig()
	cfg.Policy.Budgets = []config.Budget{
		{Scope: "gateway-a", DailyTokens: ptr(int64(1000)), MonthlyCostUSD: ptr(5.0)},
		{Scope: "gateway-b"}, // both limits null: unlimited
	}
	j, _ := newTestJournal(t, cfg)
	now := time.Now()
	nowTS := now.Unix()
	yesterdayTS := nowTS - 86400
	lastMonthTS := time.Date(now.Year(), now.Month()-1, 1, 12, 0, 0, 0, now.Location()).Unix()

	// Yesterday and last month must not count toward the daily budget;
	// yesterday is inside the current month, so it counts toward the
	// monthly cost (5000 in + 5000 out at 3/15 per M = 0.09 USD), while
	// last month does not.
	seedRecords(t, j,
		Record{TS: yesterdayTS, Gateway: "gateway-a", Model: "model-pro", Source: "real",
			Status: 200, PromptTokens: 5000, CompletionTokens: 5000},
		Record{TS: lastMonthTS, Gateway: "gateway-a", Model: "model-pro", Source: "real",
			Status: 200, PromptTokens: 5_000_000},
	)
	if j.Exhausted("gateway-a") {
		t.Fatal("gateway-a exhausted by stale rows")
	}
	st := budgetFor(t, j, "gateway-a")
	if st.DailyTokensUsed != 0 {
		t.Errorf("daily used = %d, want 0 (stale rows excluded)", st.DailyTokensUsed)
	}
	if !almostEqual(st.MonthlyCostUsedUSD, 0.09) {
		t.Errorf("monthly cost = %v, want 0.09 (yesterday counts, last month does not)", st.MonthlyCostUsedUSD)
	}

	// Today: 600 real tokens + 500 probe tokens = 1100 >= 1000 cap.
	seedRecords(t, j,
		Record{TS: nowTS, Gateway: "gateway-a", Model: "model-pro", Source: "real",
			Status: 200, PromptTokens: 600},
		Record{TS: nowTS, Gateway: "gateway-a", Model: "model-pro", Source: "probe",
			Status: 200, PromptTokens: 500},
	)
	if !j.Exhausted("gateway-a") {
		t.Error("gateway-a must be exhausted by daily tokens (real + probe)")
	}
	st = budgetFor(t, j, "gateway-a")
	if st.DailyTokensUsed != 1100 {
		t.Errorf("daily used = %d, want 1100 (real + probe)", st.DailyTokensUsed)
	}
	if st.DailyTokensLimit != 1000 {
		t.Errorf("daily limit = %d, want 1000", st.DailyTokensLimit)
	}

	// The monthly cost cap alone: 2M input tokens at 3 USD/M = 6 USD >= 5.
	cfg2 := testConfig()
	cfg2.Policy.Budgets = []config.Budget{
		{Scope: "gateway-a", MonthlyCostUSD: ptr(5.0)},
	}
	j2, _ := newTestJournal(t, cfg2)
	seedRecords(t, j2,
		Record{TS: nowTS, Gateway: "gateway-a", Model: "model-pro", Source: "real",
			Status: 200, PromptTokens: 2_000_000},
	)
	if !j2.Exhausted("gateway-a") {
		t.Error("gateway-a must be exhausted by monthly cost")
	}
	st = budgetFor(t, j2, "gateway-a")
	if !almostEqual(st.MonthlyCostUsedUSD, 6.0) {
		t.Errorf("monthly cost = %v, want 6", st.MonthlyCostUsedUSD)
	}
	if st.DailyTokensLimit != -1 {
		t.Errorf("daily limit = %d, want -1 (unlimited)", st.DailyTokensLimit)
	}

	// A gateway without a budget entry is unlimited.
	if j2.Exhausted("gateway-zz") {
		t.Error("gateway without budget must never be exhausted")
	}
	// Null limits: unlimited, -1 on the wire view.
	if j.Exhausted("gateway-b") {
		t.Error("gateway-b with null limits must never be exhausted")
	}
	st = budgetFor(t, j, "gateway-b")
	if st.DailyTokensLimit != -1 || st.MonthlyCostLimitUSD != -1 {
		t.Errorf("gateway-b limits = %d/%v, want -1/-1", st.DailyTokensLimit, st.MonthlyCostLimitUSD)
	}
	if st.Exhausted {
		t.Error("gateway-b must not report exhausted")
	}
}

func budgetFor(t *testing.T, j *Journal, scope string) BudgetStatus {
	t.Helper()
	for _, st := range j.Budgets() {
		if st.Scope == scope {
			return st
		}
	}
	t.Fatalf("budget %q missing from Budgets()", scope)
	return BudgetStatus{}
}

func TestSessionAggregates(t *testing.T) {
	// §17.4 step 7: top dialogs over masked hash prefixes — requests,
	// tokens, cost, latest alias/class; no content.
	j, _ := newTestJournal(t, nil)
	now := time.Now().Unix()
	seedRecords(t, j,
		// sess-A: three requests across two models and an alias change.
		Record{TS: now - 2, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
			PromptTokens: 1000, CompletionTokens: 500, CachedTokens: 200,
			Session: "sess-A", Alias: "alias-1", AgentClass: "scout"},
		Record{TS: now - 1, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
			PromptTokens: 100, Session: "sess-A", Alias: "alias-2"},
		Record{TS: now, Gateway: "gateway-b", Model: "model-x", Source: "real", Status: 200,
			PromptTokens: 200, CompletionTokens: 100,
			Session: "sess-A", Alias: "alias-2", AgentClass: "scout"},
		// sess-B: a single request.
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
			PromptTokens: 10, CompletionTokens: 10, Session: "sess-B"},
		// Session-less rows never appear.
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "real", Status: 200,
			PromptTokens: 99999},
		// Probe sessions stay out unless asked for.
		Record{TS: now, Gateway: "gateway-a", Model: "model-pro", Source: "probe", Status: 200,
			PromptTokens: 7777, Session: "sess-C"},
	)

	sessions := j.SessionAggregates(StatsQuery{Window: "all"})
	if len(sessions) != 2 {
		t.Fatalf("sessions = %d rows, want 2", len(sessions))
	}
	top := sessions[0]
	if top.Session != "sess-A" || top.Requests != 3 {
		t.Errorf("top session = %+v, want sess-A with 3 requests", top)
	}
	if top.Tokens != 1900 {
		t.Errorf("sess-A tokens = %d, want 1900", top.Tokens)
	}
	// Cost over the three records at the snapshot prices.
	wantCost := (800*3.0 + 200*0.3 + 500*15.0) / 1e6 // gateway-a/model-pro r1
	wantCost += 100 * 3.0 / 1e6                      // gateway-a/model-pro r2
	wantCost += (200*1.0 + 100*2.0) / 1e6            // gateway-b/model-x r3
	if !almostEqual(top.CostUSD, wantCost) {
		t.Errorf("sess-A cost = %v, want %v", top.CostUSD, wantCost)
	}
	// Alias and class come from the most recent row (r3).
	if top.Alias != "alias-2" || top.Class != "scout" {
		t.Errorf("sess-A alias/class = %q/%q, want alias-2/scout", top.Alias, top.Class)
	}
	if sessions[1].Session != "sess-B" || sessions[1].Requests != 1 {
		t.Errorf("second session = %+v, want sess-B", sessions[1])
	}

	// include_probes merges the probe sessions.
	sessions = j.SessionAggregates(StatsQuery{Window: "all", IncludeProbes: true})
	var found bool
	for _, s := range sessions {
		if s.Session == "sess-C" && s.Requests == 1 {
			found = true
		}
	}
	if !found {
		t.Error("sess-C missing from include_probes sessions")
	}
}

func TestResolveWindow(t *testing.T) {
	now := time.Date(2026, 12, 29, 15, 4, 5, 0, time.Local)
	dayStart := time.Date(2026, 12, 29, 0, 0, 0, 0, time.Local).Unix()
	prevDayStart := time.Date(2026, 12, 28, 0, 0, 0, 0, time.Local).Unix()
	monthStart := time.Date(2026, 12, 1, 0, 0, 0, 0, time.Local).Unix()

	cases := []struct {
		q        StatsQuery
		from, to int64
		name     string
	}{
		// Windows ending at "now" end at now+1 (half-open bound that
		// includes the current second — see resolveWindow).
		{StatsQuery{Window: "today"}, dayStart, now.Unix() + 1, "today"},
		{StatsQuery{}, dayStart, now.Unix() + 1, "today"}, // empty name defaults to today
		{StatsQuery{Window: "yesterday"}, prevDayStart, dayStart, "yesterday"},
		{StatsQuery{Window: "week"}, now.Unix() - 7*24*3600, now.Unix() + 1, "week"},
		{StatsQuery{Window: "month"}, monthStart, now.Unix() + 1, "month"},
		{StatsQuery{Window: "all"}, 0, now.Unix() + 1, "all"},
		{StatsQuery{Window: "today", From: "2026-12-01T00:00:00Z"},
			time.Date(2026, 12, 1, 0, 0, 0, 0, time.UTC).Unix(), now.Unix() + 1, "today"},
		{StatsQuery{Window: "today", To: "2026-12-29T12:00:00Z"},
			dayStart, time.Date(2026, 12, 29, 12, 0, 0, 0, time.UTC).Unix(), "today"},
	}
	for _, c := range cases {
		from, to, name, err := resolveWindow(c.q, now)
		if err != nil {
			t.Errorf("resolveWindow(%+v): %v", c.q, err)
			continue
		}
		if from != c.from || to != c.to || name != c.name {
			t.Errorf("resolveWindow(%+v) = %d,%d,%q; want %d,%d,%q", c.q, from, to, name, c.from, c.to, c.name)
		}
	}

	// Error paths.
	if _, _, _, err := resolveWindow(StatsQuery{Window: "decade"}, now); err == nil {
		t.Error("unknown window accepted")
	}
	if _, _, _, err := resolveWindow(StatsQuery{Window: "today", From: "nope"}, now); err == nil {
		t.Error("malformed from accepted")
	}
	if _, _, _, err := resolveWindow(StatsQuery{Window: "today", To: "nope"}, now); err == nil {
		t.Error("malformed to accepted")
	}
	if _, _, _, err := resolveWindow(StatsQuery{Window: "today", From: "2026-12-29T12:00:00Z", To: "2026-12-29T00:00:00Z"}, now); err == nil {
		t.Error("from after to accepted")
	}

	// Stats rejects the same windows.
	j, _ := newTestJournal(t, nil)
	if _, err := j.Stats(StatsQuery{Window: "decade"}); err == nil {
		t.Error("Stats accepted an unknown window")
	}
}

func TestStatsEmptyWindow(t *testing.T) {
	j, _ := newTestJournal(t, nil)
	res, err := j.Stats(StatsQuery{Window: "all"})
	if err != nil {
		t.Fatalf("Stats: %v", err)
	}
	if res.Totals != (StatsTotals{}) {
		t.Errorf("empty totals = %+v", res.Totals)
	}
	// Wire-safe empty slices (never null).
	if res.ByGateway == nil || res.ByModel == nil || res.ByClass == nil || res.Series == nil {
		t.Error("empty result slices must be non-nil")
	}
	if len(res.ByGateway) != 0 || len(res.ByModel) != 0 || len(res.ByClass) != 0 || len(res.Series) != 0 {
		t.Error("empty result must carry no rows")
	}
	if st, err := j.ToolCallStats(StatsQuery{Window: "all"}); err != nil {
		t.Errorf("ToolCallStats: %v", err)
	} else if st.ByTool == nil || st.ByModel == nil || st.ByGateway == nil || st.ByClass == nil || st.Top == nil || st.Blocks == nil {
		t.Error("empty toolcall result slices must be non-nil")
	}
	if sessions := j.SessionAggregates(StatsQuery{Window: "all"}); sessions == nil || len(sessions) != 0 {
		t.Errorf("empty sessions = %v, want empty non-nil", sessions)
	}
}
