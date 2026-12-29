// Package usage holds the SQLite journal, aggregates, prices, budgets,
// the audit log, session aggregates and the history ring with its
// sampler (plan §9).
package usage

// Record is one request attempt for the `requests` table (§9.1).
type Record struct {
	TS               int64    `json:"ts"` // unix seconds
	Gateway          string   `json:"gateway"`
	Model            string   `json:"model"`
	Alias            string   `json:"alias,omitempty"`
	Source           string   `json:"source"` // "real" | "probe"
	Status           int      `json:"status"`
	Error            string   `json:"error,omitempty"`
	PromptTokens     int64    `json:"prompt_tokens"`
	CompletionTokens int64    `json:"completion_tokens"`
	CachedTokens     int64    `json:"cached_tokens"`
	TokensEstimated  bool     `json:"tokens_estimated"`
	TTFTMs           float64  `json:"ttft_ms"`
	TotalMs          float64  `json:"total_ms"`
	TokS             float64  `json:"tok_s"`
	FailoverFrom     string   `json:"failover_from,omitempty"`
	Session          string   `json:"session,omitempty"` // masked hash prefix
	Reason           string   `json:"reason,omitempty"`  // affinity | strategy:<name> | failover
	AgentClass       string   `json:"agent_class,omitempty"`
	Paid             bool     `json:"paid"`
	External         bool     `json:"external"`
	ToolCalls        []string `json:"tool_calls,omitempty"`
	ToolBlocked      string   `json:"tool_blocked,omitempty"`
}

// AuditEntry is one row of `audit_log` (§10.3). Actor is "admin" or
// "web" — never a token value. Diff is the changed fields with their
// before/after values; deletes and resets record the affected id as
// {"id": {"after": "<id>"}}.
type AuditEntry struct {
	TS     int64                `json:"ts"` // unix seconds in SQLite, RFC3339 in API
	Actor  string               `json:"actor"`
	IP     string               `json:"ip"`
	Method string               `json:"method"`
	Path   string               `json:"path"`
	Diff   map[string]DiffField `json:"diff"`
}

// DiffField is one changed field of an audit record.
type DiffField struct {
	Before any `json:"before,omitempty"`
	After  any `json:"after,omitempty"`
}

// BudgetStatus is the remainder view of one budget (§7.5, /api/status).
type BudgetStatus struct {
	Scope               string  `json:"scope"`
	DailyTokensUsed     int64   `json:"daily_tokens_used"`
	DailyTokensLimit    int64   `json:"daily_tokens_limit"` // -1 = unlimited
	MonthlyCostUsedUSD  float64 `json:"monthly_cost_used_usd"`
	MonthlyCostLimitUSD float64 `json:"monthly_cost_limit_usd"` // -1 = unlimited
	Exhausted           bool    `json:"exhausted"`
}

// StatsQuery selects a statistics window (§9.3).
type StatsQuery struct {
	Window        string `json:"window"`         // today|yesterday|week|month|all
	From          string `json:"from,omitempty"` // RFC3339
	To            string `json:"to,omitempty"`   // RFC3339
	IncludeProbes bool   `json:"include_probes,omitempty"`
}

// StatsTotals aggregates one window (§9.3).
type StatsTotals struct {
	Requests         int64   `json:"requests"`
	Errors           int64   `json:"errors"`
	Failovers        int64   `json:"failovers"`
	PromptTokens     int64   `json:"prompt_tokens"`
	CompletionTokens int64   `json:"completion_tokens"`
	CostUSD          float64 `json:"cost_usd"`
}

// ExternalTotals is the external share of one window (§7.5).
type ExternalTotals struct {
	Requests int64   `json:"requests"`
	Tokens   int64   `json:"tokens"`
	CostUSD  float64 `json:"cost_usd"`
	SharePct float64 `json:"share_pct"`
}

// StatsWindow names the covered window (RFC3339 bounds).
type StatsWindow struct {
	Name string `json:"name"`
	From string `json:"from"`
	To   string `json:"to"`
}

// StatsBucket is one point of the /api/stats series (hourly buckets).
type StatsBucket struct {
	TS       string  `json:"ts"` // RFC3339
	Requests int64   `json:"requests"`
	Tokens   int64   `json:"tokens"`
	TokS     float64 `json:"tok_s"`
	TTFTMs   float64 `json:"ttft_ms"`
}

// GatewayBreakdown is one row of the /api/stats gateway table.
type GatewayBreakdown struct {
	Gateway   string  `json:"gateway"`
	Requests  int64   `json:"requests"`
	Errors    int64   `json:"errors"`
	Tokens    int64   `json:"tokens"`
	TokSAvg   float64 `json:"tok_s_avg"`
	TTFTMsAvg float64 `json:"ttft_ms_avg"`
	CostUSD   float64 `json:"cost_usd"`
	External  bool    `json:"external"`
	Paid      bool    `json:"paid"`
}

// ModelBreakdown is one row of the /api/stats model table.
type ModelBreakdown struct {
	Model     string  `json:"model"` // "gateway/model"
	Requests  int64   `json:"requests"`
	Errors    int64   `json:"errors"`
	Tokens    int64   `json:"tokens"`
	TokSAvg   float64 `json:"tok_s_avg"`
	TTFTMsAvg float64 `json:"ttft_ms_avg"`
	CostUSD   float64 `json:"cost_usd"`
}

// ClassBreakdown is one row of the /api/stats agent-class table.
type ClassBreakdown struct {
	AgentClass string  `json:"agent_class"`
	Requests   int64   `json:"requests"`
	Tokens     int64   `json:"tokens"`
	CostUSD    float64 `json:"cost_usd"`
	TokSAvg    float64 `json:"tok_s_avg"`
}

// StatsResult is the /api/stats response body (§9.3, Appendix B B.11).
type StatsResult struct {
	Window    StatsWindow        `json:"window"`
	Totals    StatsTotals        `json:"totals"`
	External  ExternalTotals     `json:"external"`
	ByGateway []GatewayBreakdown `json:"by_gateway"`
	ByModel   []ModelBreakdown   `json:"by_model"`
	ByClass   []ClassBreakdown   `json:"by_class"`
	Series    []StatsBucket      `json:"series"`
}

// ModelSpeed is one row of /api/stats/speeds (§9.3).
type ModelSpeed struct {
	Model     string  `json:"model"` // "gateway/model"
	TokS      float64 `json:"tok_s"`
	Estimated bool    `json:"estimated"`
}

// GatewaySpeed is the live per-gateway view of /api/status and
// /api/monitor/state.
type GatewaySpeed struct {
	Gateway string  `json:"gateway"`
	TokS    float64 `json:"tok_s"`
	TTFTMs  float64 `json:"ttft_ms"`
}

// ToolTotals aggregates tool activity of one window.
type ToolTotals struct {
	Calls   int64 `json:"calls"`
	Blocked int64 `json:"blocked"`
}

// ToolByTool is one row of the toolcall breakdowns (the empty fields of
// the unused dimensions are omitted).
type ToolByTool struct {
	Tool    string `json:"tool,omitempty"`
	Model   string `json:"model,omitempty"`
	Gateway string `json:"gateway,omitempty"`
	Class   string `json:"agent_class,omitempty"`
	Calls   int64  `json:"calls"`
	Blocked int64  `json:"blocked"`
}

// ToolBlock is one aggregated block reason.
type ToolBlock struct {
	Tool   string `json:"tool"`
	Count  int64  `json:"count"`
	Rule   string `json:"rule"`
	Reason string `json:"reason"`
}

// ToolCallStats is the /api/toolcalls response body (§9.3).
type ToolCallStats struct {
	Totals    ToolTotals   `json:"totals"`
	ByTool    []ToolByTool `json:"by_tool"`
	ByModel   []ToolByTool `json:"by_model"`
	ByGateway []ToolByTool `json:"by_gateway"`
	ByClass   []ToolByTool `json:"by_class"`
	Top       []ToolByTool `json:"top"`
	Blocks    []ToolBlock  `json:"blocks"`
}

// SessionAggregate is one top-dialog row (§9.1).
type SessionAggregate struct {
	Session  string  `json:"session"` // masked hash prefix
	Requests int64   `json:"requests"`
	Tokens   int64   `json:"tokens"`
	CostUSD  float64 `json:"cost_usd"`
	Alias    string  `json:"alias,omitempty"`
	Class    string  `json:"agent_class,omitempty"`
}

// DayBrief is the today summary of /api/monitor/state (§10.6).
type DayBrief struct {
	Requests         int64   `json:"requests_today"`
	Tokens           int64   `json:"tokens_today"`
	Errors           int64   `json:"errors_today"`
	ExternalSharePct float64 `json:"external_share_pct"`
}

// LoadRow is one model's live counters pulled by the ring sampler.
type LoadRow struct {
	Model          string `json:"model"` // "gateway/model"
	Inflight       int64  `json:"inflight"`
	ActiveSessions int64  `json:"active_sessions"`
}

// LoadSource provides live router counters to the ring sampler;
// implemented by router.Router, injected by the composition root.
type LoadSource interface {
	LoadRows() []LoadRow
}
