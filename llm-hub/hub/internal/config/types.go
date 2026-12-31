// Package config holds the configuration model, validation, atomic
// writes, hot reload and the secret-file helper (plan §5).
package config

// Source provides the current configuration snapshot. Implemented by
// Manager (batch 1A); consumed by router, proxy, probes, usage, relay
// and api.
type Source interface {
	Snapshot() *Config
}

// Config is the root configuration object (§5.2). Fields absent from the
// file keep the defaults of Defaults().
type Config struct {
	Listen           string  `json:"listen"`
	AdminTokenFile   *string `json:"admin_token_file"`
	MonitorTokenFile *string `json:"monitor_token_file"`
	SessionsMax      int     `json:"sessions_max"`
	// SessionTTLS is the web session TTL in seconds (§10.2, owner
	// directive 2026-12-31): 0 (the default) means NO forced expiry —
	// a session lives until it is revoked (logout / session drop); a
	// positive value expires the session after that many seconds. A
	// negative value is a validation error. The session cookie carries
	// the same TTL as Max-Age (0 → a long fixed Max-Age, login.go).
	SessionTTLS           int              `json:"session_ttl_s"`
	MaxConcurrentRequests int              `json:"max_concurrent_requests"`
	AdminIPs              []string         `json:"admin_ips"`
	TLS                   TLS              `json:"tls"`
	Gateways              []Gateway        `json:"gateways"`
	Aliases               []Alias          `json:"aliases"`
	AgentRouting          AgentRouting     `json:"agent_routing"`
	ProxyTokens           []ProxyToken     `json:"proxy_tokens"`
	Policy                Policy           `json:"policy"`
	ToolPolicy            *ToolPolicy      `json:"tool_policy,omitempty"`
	Health                Health           `json:"health"`
	Prices                map[string]Price `json:"prices"`
	Monitor               Monitor          `json:"monitor"`
	Limits                Limits           `json:"limits"`
	Relay                 Relay            `json:"relay"`
}

// TLS is the `tls` block (§5.2).
type TLS struct {
	Enabled     bool    `json:"enabled"`
	CertFile    string  `json:"cert_file"`
	KeyFile     string  `json:"key_file"`
	MinVersion  string  `json:"min_version"`
	PlainListen *string `json:"plain_listen"`
}

// Gateway is one `gateways[]` entry (§5.2).
type Gateway struct {
	ID      string `json:"id"`
	Name    string `json:"name"`
	Kind    string `json:"kind"`
	BaseURL string `json:"base_url"`
	// StateURL is the optional rig state endpoint (owner decision
	// 2026-12-30): the rig-web /api/state URL the active-only model
	// inventory polls (e.g. https://rig.example:8090/api/state). The
	// active model resolves only when the endpoint reports the engine
	// up with the model loaded; without it the inventory falls back to
	// the health-gated discovered list (upstream.Discovery.ProjectActive).
	StateURL string `json:"state_url"`
	// StateCAFile is the optional CA PEM path that verifies StateURL
	// (the rig-web endpoint is HTTPS with a private CA). Only the state
	// fetch trusts it; the gateway traffic keeps the system trust store.
	StateCAFile     string   `json:"state_ca_file"`
	APIKeyFile      *string  `json:"api_key_file"`
	Paid            bool     `json:"paid"`
	External        bool     `json:"external"`
	Enabled         bool     `json:"enabled"`
	TimeoutS        float64  `json:"timeout_s"`
	ConnectTimeoutS float64  `json:"connect_timeout_s"`
	MaxInflight     *int     `json:"max_inflight"`
	Weight          int      `json:"weight"`
	AllowClasses    []string `json:"allow_classes"`
	AllowModelStart bool     `json:"allow_model_start"`
	// HiddenModels lists the models of this gateway to hide from the
	// model listings (owner decision 2026-12-30: a gateway may carry
	// several aliases of the same physical model). The projection
	// (upstream.Discovery.ProjectActive) drops them, so they disappear
	// from GET /v1/models and from the dashboard model rows; hiding is
	// a listing filter, NOT an admission rule — a hidden model keeps
	// routing when requested by its exact id. Entries are bare model
	// ids or qualified «gateway/model» ids; both forms hide the same
	// model on this gateway. The list lives in the config snapshot, so
	// a SIGHUP reload applies it with no restart and no code change.
	HiddenModels []string `json:"hidden_models"`
}

// Alias is one `aliases[]` entry (§5.2).
type Alias struct {
	ID             string   `json:"id"`
	Strategy       string   `json:"strategy"`
	Chain          []string `json:"chain"`
	PrimaryGateway *string  `json:"primary_gateway"`
	Session        Session  `json:"session"`
}

// Session is the alias `session` block (§5.2).
type Session struct {
	Affinity string  `json:"affinity"`
	TTLIdleS float64 `json:"ttl_idle_s"`
	TTLMaxS  float64 `json:"ttl_max_s"`
}

// AgentRouting is the `agent_routing` block (§5.2, §7.4).
type AgentRouting struct {
	Resolvers         []string          `json:"resolvers"`
	ClassDefaultAlias map[string]string `json:"class_default_alias"`
	AgentRegistry     map[string]string `json:"agent_registry"`
}

// ProxyToken is one `proxy_tokens[]` entry (§5.2).
type ProxyToken struct {
	ID        string  `json:"id"`
	TokenFile string  `json:"token_file"`
	Class     *string `json:"class"`
}

// Policy is the `policy` block (§5.2, §7.5).
type Policy struct {
	ExternalEnabled bool                `json:"external_enabled"`
	OnExhausted     string              `json:"on_exhausted"`
	Budgets         []Budget            `json:"budgets"`
	AllowClasses    map[string][]string `json:"allow_classes"`
}

// Budget is one `policy.budgets[]` entry (§7.5).
type Budget struct {
	Scope          string   `json:"scope"`
	DailyTokens    *int64   `json:"daily_tokens"`
	MonthlyCostUSD *float64 `json:"monthly_cost_usd"`
}

// ToolPolicy is the `tool_policy` block (§5.2, §6.4). A nil block means
// the feature is OFF; a present block without `mode` means `observe`.
type ToolPolicy struct {
	Mode        string     `json:"mode"`
	OnBlocked   string     `json:"on_blocked"`
	UnknownTool string     `json:"unknown_tool"`
	Limits      ToolLimits `json:"limits"`
	Rules       []ToolRule `json:"rules"`
}

// ToolLimits is the `tool_policy.limits` block (§6.4).
type ToolLimits struct {
	PerRequest     *int `json:"per_request"`
	PerSessionHour *int `json:"per_session_hour"`
	RepeatStreak   *int `json:"repeat_streak"`
}

// ToolRule is one `tool_policy.rules[]` entry (§6.4).
type ToolRule struct {
	Scope  string   `json:"scope"`
	Tools  []string `json:"tools"`
	Action string   `json:"action"`
}

// Health is the `health` block (§5.2, §8).
type Health struct {
	ProbesEnabled        bool    `json:"probes_enabled"`
	ProbeIntervalS       float64 `json:"probe_interval_s"`
	ProbeMaxTokens       int     `json:"probe_max_tokens"`
	ProbeDailyTokenCap   int64   `json:"probe_daily_token_cap"`
	FailThreshold        int     `json:"fail_threshold"`
	RecoverThreshold     int     `json:"recover_threshold"`
	RetryStatuses        []int   `json:"retry_statuses"`
	ModelsRefreshS       float64 `json:"models_refresh_s"`
	DegradedErrorRatePct float64 `json:"degraded_error_rate_pct"`
	DegradedWindowS      float64 `json:"degraded_window_s"`
}

// Price is one entry of the `prices` map (§5.2, §9) — USD per million
// tokens.
type Price struct {
	InPerM    float64 `json:"in_per_m"`
	OutPerM   float64 `json:"out_per_m"`
	CachePerM float64 `json:"cache_per_m"`
}

// Monitor is the `monitor` block (§5.2, §13.8).
type Monitor struct {
	APKPath *string `json:"apk_path"`
}

// Limits is the `limits` block (§5.2, §6.1, §10.1).
type Limits struct {
	MaxBodyBytes       int64   `json:"max_body_bytes"`
	ReadHeaderTimeoutS float64 `json:"read_header_timeout_s"`
	IdleTimeoutS       float64 `json:"idle_timeout_s"`
	// StreamIdleTimeoutS is the stream inactivity timeout (owner
	// directive 2026-12-31): an upstream stream with no chunk arriving
	// for this long is cut; every received chunk RESETS the timer. The
	// gateway timeout_s stays the outer cap — both apply. 0 disables the
	// idle check (total timeout only).
	StreamIdleTimeoutS float64      `json:"stream_idle_timeout_s"`
	StreamMaxDurationS float64      `json:"stream_max_duration_s"`
	StreamMaxBytes     int64        `json:"stream_max_bytes"`
	SSEClientsMax      int          `json:"sse_clients_max"`
	AuthThrottle       AuthThrottle `json:"auth_throttle"`
}

// AuthThrottle is the `limits.auth_throttle` block (§10.1).
type AuthThrottle struct {
	AttemptsPerMinute int `json:"attempts_per_minute"`
	RetryAfterS       int `json:"retry_after_s"`
}

// Relay is the `relay` block (§5.2, §11). The tunnel token is the ONLY
// credential the hub sends on the tunnel; the client-leg credential is
// the shared monitor token, which belongs to the relay (§11.5).
type Relay struct {
	Enabled         bool    `json:"enabled"`
	URL             string  `json:"url"`
	TunnelTokenFile string  `json:"tunnel_token_file"`
	CAFile          string  `json:"ca_file"`
	HeartbeatS      float64 `json:"heartbeat_s"`
	BackoffMinS     float64 `json:"backoff_min_s"`
	BackoffMaxS     float64 `json:"backoff_max_s"`
	ClientHeader    string  `json:"client_header"`
}
