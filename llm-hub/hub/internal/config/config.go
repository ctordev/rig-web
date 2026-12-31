package config

import (
	"bytes"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/netip"
	"net/url"
	"os"
	"slices"
	"strings"
)

// Enum values used by the §5.4 validation checks. An empty string is
// accepted for the fields that carry a documented §5.2 default
// (tls.min_version, policy.on_exhausted, tool_policy mode/on_blocked/
// unknown_tool) and means "unset — take the default"; a hand-built
// Config may legitimately leave them empty.
var (
	// defaultResolvers is both the §5.2 agent_routing.resolvers default
	// and the allowed set of resolver names (§5.4).
	defaultResolvers = []string{"header_class", "header_tier", "token_class", "user_agent"}

	onExhaustedValues = []string{"fallback", "reject"}
	toolPolicyModes   = []string{"off", "observe", "enforce"}
	onBlockedActions  = []string{"abort", "finish", "strip"}
	unknownToolModes  = []string{"deny", "allow"}
	ruleActions       = []string{"allow", "deny", "filter_request"}
)

// streamIdleDefaultS is the §5.2 default of limits.stream_idle_timeout_s
// (owner directive 2026-12-31): an upstream stream with no chunk
// arriving for this long is cut; every received chunk resets the timer.
// The explicit value 0 disables the idle check (the gateway timeout_s
// stays the outer cap).
const streamIdleDefaultS = 120.0

// Defaults returns the §5.2 default configuration. Fields absent from a
// configuration file keep these values. Every call returns freshly
// allocated slices and maps, so callers may mutate the result freely.
func Defaults() Config {
	return Config{
		Listen: "0.0.0.0:8095",
		// AdminTokenFile and MonitorTokenFile default to nil: with no
		// file and no environment fallback (internal/auth, §5.1) the
		// server runs in the fail-closed mode of §10.1 — a mode, not
		// an error.
		AdminTokenFile:   nil,
		MonitorTokenFile: nil,
		SessionsMax:      10000,
		// Owner directive 2026-12-31: no forced web session expiry by
		// default — the owner sets session_ttl_s when he wants one;
		// revocation (logout / session drop) is the kill switch.
		SessionTTLS:           0,
		MaxConcurrentRequests: 256,
		AdminIPs:              []string{},
		TLS: TLS{
			Enabled:    true,
			MinVersion: "1.2",
		},
		Gateways: []Gateway{},
		Aliases:  []Alias{},
		AgentRouting: AgentRouting{
			Resolvers:         slices.Clone(defaultResolvers),
			ClassDefaultAlias: map[string]string{},
			AgentRegistry:     map[string]string{},
		},
		ProxyTokens: []ProxyToken{},
		Policy: Policy{
			ExternalEnabled: true,
			OnExhausted:     "fallback",
			Budgets:         []Budget{},
			AllowClasses:    map[string][]string{},
		},
		// ToolPolicy nil: an absent block means the feature is off
		// (§5.2); a present block without `mode` means observe
		// (EffectiveToolMode).
		ToolPolicy: nil,
		Health: Health{
			ProbesEnabled:        true,
			ProbeIntervalS:       60,
			ProbeMaxTokens:       16,
			ProbeDailyTokenCap:   20000,
			FailThreshold:        2,
			RecoverThreshold:     2,
			RetryStatuses:        []int{429, 500, 502, 503, 504},
			ModelsRefreshS:       60,
			DegradedErrorRatePct: 25,
			DegradedWindowS:      300,
		},
		Prices: map[string]Price{},
		Monitor: Monitor{
			APKPath: nil,
		},
		Limits: Limits{
			MaxBodyBytes:       10485760,
			ReadHeaderTimeoutS: 10,
			IdleTimeoutS:       120,
			// Owner directive 2026-12-31: cut an upstream stream when no
			// chunk arrives for this long; movement resets the timer.
			StreamIdleTimeoutS: streamIdleDefaultS,
			StreamMaxDurationS: 1800,
			StreamMaxBytes:     268435456,
			SSEClientsMax:      64,
			AuthThrottle: AuthThrottle{
				AttemptsPerMinute: 10,
				RetryAfterS:       60,
			},
		},
		Relay: Relay{
			Enabled:      false,
			HeartbeatS:   15,
			BackoffMinS:  1,
			BackoffMaxS:  60,
			ClientHeader: "X-Hub-Relay",
		},
	}
}

// Load reads path, applies it over Defaults() (absent fields keep the
// defaults) with strict decoding (unknown fields are errors) and
// validates the result (§5.2, §5.4).
func Load(path string) (*Config, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, fmt.Errorf("config: read %s: %w", path, err)
	}
	c, err := decodeConfig(data)
	if err != nil {
		return nil, fmt.Errorf("config: %s: %w", path, err)
	}
	if err := c.Validate(); err != nil {
		return nil, fmt.Errorf("config: validate %s: %w", path, err)
	}
	return c, nil
}

// decodeConfig applies data over Defaults() with strict decoding and the
// per-entry defaults of gateways[]/aliases[]. It does NOT validate —
// that is Validate's job (Load calls both; tests exercise the decode
// path directly for fragments that would not survive validation).
func decodeConfig(data []byte) (*Config, error) {
	c := Defaults()
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&c); err != nil {
		if errors.Is(err, io.EOF) {
			return nil, errors.New("empty file")
		}
		return nil, fmt.Errorf("parse: %w", err)
	}
	if dec.More() {
		return nil, errors.New("parse: trailing data after the JSON object")
	}
	if err := applyElementDefaults(data, &c); err != nil {
		return nil, err
	}
	return &c, nil
}

// applyElementDefaults re-decodes the gateways[]/aliases[] elements onto
// defaults templates. json replaces slices wholesale, so the elements
// decoded above carry zero values for every field absent from the file;
// decoding each element onto a template keeps the template values for
// absent fields and lets present fields override them (§5.2: "fields
// not present in the file take the default").
func applyElementDefaults(data []byte, c *Config) error {
	var raw struct {
		Gateways []json.RawMessage `json:"gateways"`
		Aliases  []json.RawMessage `json:"aliases"`
	}
	if err := json.Unmarshal(data, &raw); err != nil {
		// Unreachable in practice: decodeConfig strict-decoded the same
		// document successfully already.
		return fmt.Errorf("re-read gateways/aliases arrays: %w", err)
	}
	if raw.Gateways != nil {
		gws := make([]Gateway, 0, len(raw.Gateways))
		for i, elem := range raw.Gateways {
			gw := gatewayTemplate()
			if err := decodeStrict(elem, &gw); err != nil {
				return fmt.Errorf("gateways[%d]: %w", i, err)
			}
			gws = append(gws, gw)
		}
		c.Gateways = gws
	}
	if raw.Aliases != nil {
		aliases := make([]Alias, 0, len(raw.Aliases))
		for i, elem := range raw.Aliases {
			al := aliasTemplate()
			if err := decodeStrict(elem, &al); err != nil {
				return fmt.Errorf("aliases[%d]: %w", i, err)
			}
			aliases = append(aliases, al)
		}
		c.Aliases = aliases
	}
	return nil
}

// gatewayTemplate returns a Gateway carrying the §5.2 gateways[]
// defaults (kind openai, enabled, timeout_s 120, connect_timeout_s 5,
// weight 1).
func gatewayTemplate() Gateway {
	return Gateway{
		Kind:            "openai",
		Enabled:         true,
		TimeoutS:        120,
		ConnectTimeoutS: 5,
		Weight:          1,
	}
}

// aliasTemplate returns an Alias carrying the §5.2 aliases[] defaults
// (strategy priority, session auto/1800/86400).
func aliasTemplate() Alias {
	return Alias{
		Strategy: "priority",
		Session: Session{
			Affinity: "auto",
			TTLIdleS: 1800,
			TTLMaxS:  86400,
		},
	}
}

// decodeStrict decodes exactly one JSON value into v, rejecting unknown
// fields.
func decodeStrict(data []byte, v any) error {
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.DisallowUnknownFields()
	return dec.Decode(v)
}

// Validate checks every rule of §5.4. All findings are collected and
// returned joined (errors.Join); a nil error means the config is valid.
//
// §5.4 checklist (bullet → check function → test):
//
//   - session_ttl_s is not negative; 0 (the default) means no forced
//     web session expiry, a positive value a lifetime in seconds
//     (owner directive 2026-12-31) → checkSessionTTL →
//     TestCheckSessionTTL
//   - uniqueness of gateway ids, alias ids and proxy-token ids (required
//     and unique, §5.2); gateway ids must additionally not contain "/"
//     (the qualified price key and the /api/gateways/{id} addressing) →
//     checkUniqueIDs → TestCheckUniqueIDs
//   - base_url scheme http/https, non-empty host → checkGatewayBaseURLs
//     → TestCheckGatewayBaseURLs
//   - key and token files exist and are readable when set (admin token,
//     monitor token, proxy tokens, relay tunnel token). A missing
//     gateway api_key_file is deliberately NOT an error: it marks that
//     gateway misconfigured while the server keeps running (§5.4); the
//     runtime marks it when it reads the key. → checkSecretFiles →
//     TestCheckSecretFiles
//   - TLS: cert_file/key_file exist and parse when enabled; min_version
//     ≥ 1.2. The plain_listen debug warning is logged by the Manager
//     (manager.go), not an error. → checkTLS → TestCheckTLS
//   - alias chain elements reference existing gateways (and have the
//     "gateway/model" form; chain required, §5.2) → checkAliasChains →
//     TestCheckAliasChains
//   - primary_gateway is an existing gateway id present in the alias
//     chain → checkPrimaryGateways → TestCheckPrimaryGateways
//   - agent_routing: resolver names from the allowed set; every tier in
//     class_default_alias and agent_registry exists among alias ids;
//     every proxy_tokens[].class is a key of class_default_alias or null
//     → checkAgentRouting → TestCheckAgentRouting
//   - policy: budget scopes reference existing gateways; allow_classes
//     keys reference existing gateways; on_exhausted ∈ fallback|reject
//     → checkPolicy → TestCheckPolicy
//   - prices: no component of any entry may be negative — a negative
//     price would make costUSD negative and silently disable the monthly
//     budget cap → checkPrices → TestCheckPrices
//   - tool_policy: mode/on_blocked/unknown_tool enums; rule scopes
//     (gateway:, model:, alias:, class:) reference existing entities;
//     tool patterns parse (exact, prefix*, *suffix, *) → checkToolPolicy
//     → TestCheckToolPolicy
//   - relay: url and tunnel_token_file completeness (a partially filled
//     block is an error even when disabled); when enabled: wss:// (or
//     ws:// loopback-only) and ca_file required unless loopback
//     → checkRelay → TestCheckRelay
//   - admin_ips entries are valid IP addresses or CIDRs →
//     checkAdminIPs → TestCheckAdminIPs
//   - monitor.apk_path: NO validation — a missing or unreadable file is
//     a runtime 404 of the self-update endpoints, never a startup
//     failure (§5.4, §13.8) → TestMonitorAPKPathNoValidation
func (c *Config) Validate() error {
	var errs []error
	errs = append(errs, c.checkSessionTTL()...)
	errs = append(errs, c.checkUniqueIDs()...)
	errs = append(errs, c.checkGatewayBaseURLs()...)
	errs = append(errs, c.checkSecretFiles()...)
	errs = append(errs, c.checkTLS()...)
	errs = append(errs, c.checkAliasChains()...)
	errs = append(errs, c.checkPrimaryGateways()...)
	errs = append(errs, c.checkAgentRouting()...)
	errs = append(errs, c.checkPolicy()...)
	errs = append(errs, c.checkPrices()...)
	errs = append(errs, c.checkToolPolicy()...)
	errs = append(errs, c.checkRelay()...)
	errs = append(errs, c.checkAdminIPs()...)
	return errors.Join(errs...)
}

// EffectiveToolMode: nil tool_policy → "off"; a present block with an
// empty mode → "observe"; otherwise the configured mode.
func (c *Config) EffectiveToolMode() string {
	if c.ToolPolicy == nil {
		return "off"
	}
	if c.ToolPolicy.Mode == "" {
		return "observe"
	}
	return c.ToolPolicy.Mode
}

// WriteAtomic marshals c (two-space indent) and writes it via a 0600
// temp file + rename (§5.1, §5.5): readers never observe a partial
// config, and the final file keeps mode 0600 even if a stale .tmp file
// existed.
func WriteAtomic(path string, c *Config) error {
	data, err := json.MarshalIndent(c, "", "  ")
	if err != nil {
		return fmt.Errorf("config: marshal: %w", err)
	}
	data = append(data, '\n')
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, data, 0o600); err != nil {
		return fmt.Errorf("config: write %s: %w", tmp, err)
	}
	if err := os.Chmod(tmp, 0o600); err != nil {
		os.Remove(tmp)
		return fmt.Errorf("config: chmod %s: %w", tmp, err)
	}
	if err := os.Rename(tmp, path); err != nil {
		os.Remove(tmp)
		return fmt.Errorf("config: rename %s to %s: %w", tmp, path, err)
	}
	return nil
}

// gatewayIDSet returns the set of non-empty gateway ids (empty ids are
// already flagged by checkUniqueIDs).
func (c *Config) gatewayIDSet() map[string]bool {
	set := make(map[string]bool, len(c.Gateways))
	for _, gw := range c.Gateways {
		if gw.ID != "" {
			set[gw.ID] = true
		}
	}
	return set
}

// aliasIDSet returns the set of non-empty alias ids.
func (c *Config) aliasIDSet() map[string]bool {
	set := make(map[string]bool, len(c.Aliases))
	for _, al := range c.Aliases {
		if al.ID != "" {
			set[al.ID] = true
		}
	}
	return set
}

// enumContains reports whether v is one of values.
func enumContains(values []string, v string) bool {
	for _, x := range values {
		if x == v {
			return true
		}
	}
	return false
}

// checkSessionTTL covers the session_ttl_s field (§10.2): a negative
// value is a config error; 0 is valid and means no forced expiry (the
// owner directive 2026-12-31 default — the session lives until it is
// revoked).
func (c *Config) checkSessionTTL() []error {
	if c.SessionTTLS < 0 {
		return []error{fmt.Errorf("session_ttl_s %d: must not be negative (0 means no forced expiry)", c.SessionTTLS)}
	}
	return nil
}

// checkUniqueIDs covers the §5.4 uniqueness bullet: gateway, alias and
// proxy-token ids are required and unique.
func (c *Config) checkUniqueIDs() []error {
	var errs []error
	check := func(kind string, ids []string) {
		seen := make(map[string]int, len(ids))
		for i, id := range ids {
			if id == "" {
				errs = append(errs, fmt.Errorf("%s[%d]: id is required", kind, i))
				continue
			}
			if prev, ok := seen[id]; ok {
				errs = append(errs, fmt.Errorf("%s[%d]: duplicate id %q (first seen at %s[%d])", kind, i, id, kind, prev))
				continue
			}
			seen[id] = i
		}
	}
	gwIDs := make([]string, len(c.Gateways))
	for i, gw := range c.Gateways {
		gwIDs[i] = gw.ID
	}
	check("gateways", gwIDs)
	// Gateway ids must not contain "/". Two independent reasons:
	// (1) the qualified price key is gateway+"/"+model (usage priceFor),
	//     so an id carrying "/" collides with a different (gateway,
	//     model) pair — gateway "a" serving model "b/c" produces the
	//     same key "a/b/c" as gateway "a/b" serving model "c", silently
	//     mispricing one of them and corrupting the budget math;
	// (2) /api/gateways/{id} addressing treats the id as a single path
	//     segment, so an id with "/" could never be addressed anyway.
	// Alias and proxy-token ids take no part in the pair key and stay
	// unrestricted; model ids come from remote catalogs and stay
	// unrestricted too.
	for i, gw := range c.Gateways {
		if strings.Contains(gw.ID, "/") {
			errs = append(errs, fmt.Errorf("gateways[%d]: id %q must not contain \"/\" (it would collide qualified \"gateway/model\" price keys and cannot be addressed via /api/gateways/{id})", i, gw.ID))
		}
	}
	alIDs := make([]string, len(c.Aliases))
	for i, al := range c.Aliases {
		alIDs[i] = al.ID
	}
	check("aliases", alIDs)
	tokIDs := make([]string, len(c.ProxyTokens))
	for i, tok := range c.ProxyTokens {
		tokIDs[i] = tok.ID
	}
	check("proxy_tokens", tokIDs)
	return errs
}

// checkGatewayBaseURLs covers the §5.4 base_url bullet: scheme http or
// https only (no other schemes — SSRF surface), host non-empty. The
// optional state_url of the rig gateways (owner decision 2026-12-30)
// carries the same rules whenever it is set.
func (c *Config) checkGatewayBaseURLs() []error {
	var errs []error
	check := func(i int, field, raw string) {
		u, err := url.Parse(raw)
		if err != nil {
			errs = append(errs, fmt.Errorf("gateways[%d].%s %q: %w", i, field, raw, err))
			return
		}
		if u.Scheme != "http" && u.Scheme != "https" {
			errs = append(errs, fmt.Errorf("gateways[%d].%s %q: scheme must be http or https (got %q)", i, field, raw, u.Scheme))
			return
		}
		if u.Host == "" {
			errs = append(errs, fmt.Errorf("gateways[%d].%s %q: host must not be empty", i, field, raw))
		}
	}
	for i, gw := range c.Gateways {
		check(i, "base_url", gw.BaseURL)
		if gw.StateURL != "" {
			check(i, "state_url", gw.StateURL)
		}
	}
	return errs
}

// checkSecretFiles covers the §5.4 key/token files bullet: every
// configured admin/monitor/proxy-token/relay-tunnel token file must
// exist and be readable (fail fast on explicitly configured secrets).
// Gateway api_key_file is intentionally not checked here — see the
// Validate checklist.
func (c *Config) checkSecretFiles() []error {
	var errs []error
	check := func(what, path string) {
		if path == "" {
			return
		}
		f, err := os.Open(path)
		if err != nil {
			errs = append(errs, fmt.Errorf("%s %q: %w", what, path, err))
			return
		}
		if err := f.Close(); err != nil {
			errs = append(errs, fmt.Errorf("%s %q: close: %w", what, path, err))
		}
	}
	if c.AdminTokenFile != nil {
		check("admin_token_file", *c.AdminTokenFile)
	}
	if c.MonitorTokenFile != nil {
		check("monitor_token_file", *c.MonitorTokenFile)
	}
	for i, tok := range c.ProxyTokens {
		check(fmt.Sprintf("proxy_tokens[%d].token_file", i), tok.TokenFile)
	}
	check("relay.tunnel_token_file", c.Relay.TunnelTokenFile)
	return errs
}

// checkTLS covers the §5.4 TLS bullet: when enabled, cert_file/key_file
// must exist and parse; min_version ≥ 1.2 (an empty value means the §5.2
// default). The plain_listen warning is logged by the Manager.
func (c *Config) checkTLS() []error {
	var errs []error
	if c.TLS.Enabled {
		if c.TLS.CertFile == "" {
			errs = append(errs, errors.New("tls.cert_file is required when tls.enabled"))
		}
		if c.TLS.KeyFile == "" {
			errs = append(errs, errors.New("tls.key_file is required when tls.enabled"))
		}
		if c.TLS.CertFile != "" && c.TLS.KeyFile != "" {
			if _, err := tls.LoadX509KeyPair(c.TLS.CertFile, c.TLS.KeyFile); err != nil {
				errs = append(errs, fmt.Errorf("tls: cannot load certificate pair (%s / %s): %w", c.TLS.CertFile, c.TLS.KeyFile, err))
			}
		}
	}
	switch c.TLS.MinVersion {
	case "", "1.2", "1.3":
	default:
		errs = append(errs, fmt.Errorf("tls.min_version %q: must be \"1.2\" or \"1.3\" (below 1.2 is rejected)", c.TLS.MinVersion))
	}
	return errs
}

// checkAliasChains covers the §5.4 aliases bullet: every chain element
// must reference an existing gateway ("gateway/model" form); the chain
// is required (§5.2).
func (c *Config) checkAliasChains() []error {
	gwIDs := c.gatewayIDSet()
	var errs []error
	for i, al := range c.Aliases {
		if len(al.Chain) == 0 {
			errs = append(errs, fmt.Errorf("aliases[%d] %q: chain is required and must not be empty", i, al.ID))
			continue
		}
		for j, elem := range al.Chain {
			gw, model, ok := strings.Cut(elem, "/")
			if !ok || gw == "" || model == "" {
				errs = append(errs, fmt.Errorf("aliases[%d].chain[%d] %q: must be \"gateway/model\"", i, j, elem))
				continue
			}
			if !gwIDs[gw] {
				errs = append(errs, fmt.Errorf("aliases[%d].chain[%d] %q: unknown gateway %q", i, j, elem, gw))
			}
		}
	}
	return errs
}

// checkPrimaryGateways covers the §5.4 primary_gateway bullet: it must
// be an existing gateway id that appears in the alias chain.
func (c *Config) checkPrimaryGateways() []error {
	var errs []error
	for i, al := range c.Aliases {
		if al.PrimaryGateway == nil {
			continue
		}
		pg := *al.PrimaryGateway
		inChain := false
		for _, elem := range al.Chain {
			if gw, _, _ := strings.Cut(elem, "/"); gw == pg {
				inChain = true
				break
			}
		}
		if !inChain {
			errs = append(errs, fmt.Errorf("aliases[%d] %q: primary_gateway %q must be an existing gateway id present in the alias chain", i, al.ID, pg))
		}
	}
	return errs
}

// checkAgentRouting covers the §5.4 agent_routing bullet: resolver names
// from the allowed set; tiers in class_default_alias and agent_registry
// exist among alias ids; proxy_tokens[].class is a key of
// class_default_alias or null.
func (c *Config) checkAgentRouting() []error {
	var errs []error
	for i, r := range c.AgentRouting.Resolvers {
		if !enumContains(defaultResolvers, r) {
			errs = append(errs, fmt.Errorf("agent_routing.resolvers[%d] %q: unknown resolver (allowed: %s)", i, r, strings.Join(defaultResolvers, ", ")))
		}
	}
	aliasIDs := c.aliasIDSet()
	for class, alias := range c.AgentRouting.ClassDefaultAlias {
		if !aliasIDs[alias] {
			errs = append(errs, fmt.Errorf("agent_routing.class_default_alias[%q]: unknown tier alias %q", class, alias))
		}
	}
	for agent, alias := range c.AgentRouting.AgentRegistry {
		if !aliasIDs[alias] {
			errs = append(errs, fmt.Errorf("agent_routing.agent_registry[%q]: unknown tier alias %q", agent, alias))
		}
	}
	for i, tok := range c.ProxyTokens {
		if tok.Class == nil {
			continue
		}
		if _, ok := c.AgentRouting.ClassDefaultAlias[*tok.Class]; !ok {
			errs = append(errs, fmt.Errorf("proxy_tokens[%d].class %q: must be a key of agent_routing.class_default_alias (or null)", i, *tok.Class))
		}
	}
	return errs
}

// checkPolicy covers the §5.4 policy bullet: budget scopes and
// allow_classes keys reference existing gateways; on_exhausted is
// fallback or reject (an empty value means the §5.2 default).
func (c *Config) checkPolicy() []error {
	gwIDs := c.gatewayIDSet()
	var errs []error
	for i, b := range c.Policy.Budgets {
		if !gwIDs[b.Scope] {
			errs = append(errs, fmt.Errorf("policy.budgets[%d].scope %q: unknown gateway", i, b.Scope))
		}
	}
	for gw := range c.Policy.AllowClasses {
		if !gwIDs[gw] {
			errs = append(errs, fmt.Errorf("policy.allow_classes[%q]: unknown gateway", gw))
		}
	}
	if c.Policy.OnExhausted != "" && !enumContains(onExhaustedValues, c.Policy.OnExhausted) {
		errs = append(errs, fmt.Errorf("policy.on_exhausted %q: must be one of %s", c.Policy.OnExhausted, strings.Join(onExhaustedValues, ", ")))
	}
	return errs
}

// checkPrices covers the prices block: no component of any price entry
// may be negative. A negative InPerM/CachePerM/OutPerM makes costUSD
// negative (usage prices), which lowers monthlyCost — the budget
// admission test u.monthlyCost >= *b.MonthlyCostUSD (usage budgets)
// would then never fire and the monthly spend cap would be silently
// disabled. Validate is the single choke point — both the
// PUT /api/stats/prices write path (api mutate) and file reloads (Load)
// run it — so no handler needs its own check.
func (c *Config) checkPrices() []error {
	var errs []error
	for key, p := range c.Prices {
		for _, comp := range []struct {
			name  string
			value float64
		}{
			{"in_per_m", p.InPerM},
			{"out_per_m", p.OutPerM},
			{"cache_per_m", p.CachePerM},
		} {
			if comp.value < 0 {
				errs = append(errs, fmt.Errorf("prices[%q]: negative %s — negative prices would silently disable the monthly budget cap", key, comp.name))
			}
		}
	}
	return errs
}

// checkToolPolicy covers the §5.4 tool_policy bullet: the mode/on_blocked/
// unknown_tool enums, rule scopes referencing existing entities and tool
// patterns that parse. A rule action is required (§5.2 defines no default
// for it).
func (c *Config) checkToolPolicy() []error {
	tp := c.ToolPolicy
	if tp == nil {
		return nil
	}
	var errs []error
	checkEnum := func(field, value string, allowed []string) {
		if value == "" || enumContains(allowed, value) {
			return
		}
		errs = append(errs, fmt.Errorf("tool_policy.%s %q: must be one of %s", field, value, strings.Join(allowed, ", ")))
	}
	checkEnum("mode", tp.Mode, toolPolicyModes)
	checkEnum("on_blocked", tp.OnBlocked, onBlockedActions)
	checkEnum("unknown_tool", tp.UnknownTool, unknownToolModes)

	gwIDs := c.gatewayIDSet()
	aliasIDs := c.aliasIDSet()
	classIDs := make(map[string]bool, len(c.AgentRouting.ClassDefaultAlias))
	for class := range c.AgentRouting.ClassDefaultAlias {
		if class != "" {
			classIDs[class] = true
		}
	}
	for i, rule := range tp.Rules {
		if err := checkRuleScope(i, rule.Scope, gwIDs, aliasIDs, classIDs); err != nil {
			errs = append(errs, err)
		}
		for j, pat := range rule.Tools {
			if !validToolPattern(pat) {
				errs = append(errs, fmt.Errorf("tool_policy.rules[%d].tools[%d] %q: invalid pattern (exact, prefix*, *suffix or * only)", i, j, pat))
			}
		}
		if !enumContains(ruleActions, rule.Action) {
			errs = append(errs, fmt.Errorf("tool_policy.rules[%d].action %q: must be one of %s", i, rule.Action, strings.Join(ruleActions, ", ")))
		}
	}
	return errs
}

// checkRuleScope validates one tool rule scope: "*", "gateway:<id>",
// "model:<id>", "alias:<id>" or "class:<name>", with gateway/alias/class
// references checked against existing entities. Model ids cannot be
// checked against the config — models are discovered at runtime (§8.1) —
// so only a non-empty id is required (enforced above).
func checkRuleScope(i int, scope string, gwIDs, aliasIDs, classIDs map[string]bool) error {
	if scope == "*" {
		return nil
	}
	prefix, id, ok := strings.Cut(scope, ":")
	if !ok || id == "" {
		return fmt.Errorf("tool_policy.rules[%d].scope %q: must be *, gateway:<id>, model:<id>, alias:<id> or class:<name>", i, scope)
	}
	switch prefix {
	case "gateway":
		if !gwIDs[id] {
			return fmt.Errorf("tool_policy.rules[%d].scope %q: unknown gateway %q", i, scope, id)
		}
	case "alias":
		if !aliasIDs[id] {
			return fmt.Errorf("tool_policy.rules[%d].scope %q: unknown alias %q", i, scope, id)
		}
	case "class":
		if !classIDs[id] {
			return fmt.Errorf("tool_policy.rules[%d].scope %q: unknown class %q (classes are defined by agent_routing.class_default_alias)", i, scope, id)
		}
	case "model":
		// Models are discovered at runtime; nothing to check against.
		return nil
	default:
		return fmt.Errorf("tool_policy.rules[%d].scope %q: unknown scope prefix %q", i, scope, prefix)
	}
	return nil
}

// validToolPattern reports whether p is a valid tool name pattern: an
// exact name, "prefix*", "*suffix" or "*" (a single star at either end,
// never inside; §5.2, §6.4).
func validToolPattern(p string) bool {
	if p == "" {
		return false
	}
	stars := strings.Count(p, "*")
	switch stars {
	case 0:
		return true
	case 1:
		return p[0] == '*' || p[len(p)-1] == '*'
	default:
		return false
	}
}

// checkRelay covers the §5.4 relay bullet: url and tunnel_token_file
// completeness (even when disabled); when enabled, wss:// (or ws:// for
// loopback hosts only) and ca_file required unless the URL is loopback.
func (c *Config) checkRelay() []error {
	var errs []error
	r := c.Relay
	if (r.URL != "") != (r.TunnelTokenFile != "") {
		errs = append(errs, errors.New("relay: url and tunnel_token_file must both be set (partially filled relay block)"))
	}
	if !r.Enabled {
		return errs
	}
	if r.URL == "" {
		errs = append(errs, errors.New("relay.url is required when relay.enabled"))
		return errs
	}
	u, err := url.Parse(r.URL)
	if err != nil {
		errs = append(errs, fmt.Errorf("relay.url %q: %w", r.URL, err))
		return errs
	}
	if u.Host == "" {
		errs = append(errs, fmt.Errorf("relay.url %q: host must not be empty", r.URL))
		return errs
	}
	switch u.Scheme {
	case "wss":
	case "ws":
		if !RelayURLLoopback(u) {
			errs = append(errs, fmt.Errorf("relay.url %q: ws:// is allowed only for loopback hosts (127.0.0.1, localhost, ::1)", r.URL))
		}
	default:
		errs = append(errs, fmt.Errorf("relay.url %q: scheme must be wss (ws:// only for loopback development)", r.URL))
		return errs
	}
	if u.Scheme == "wss" && !RelayURLLoopback(u) && r.CAFile == "" {
		errs = append(errs, errors.New("relay.ca_file: required for non-loopback wss:// URLs (the hub pins the relay CA; no system-trust fallback)"))
	}
	return errs
}

// RelayURLLoopback reports whether u points at a loopback host — the
// exact set allowed for ws:// development URLs (§5.4). This is the
// single source of the rule: the relay client validates with the same
// predicate, so the ws:// allowance and the non-loopback wss:// CA
// requirement can never drift apart between the two enforcement
// points.
func RelayURLLoopback(u *url.URL) bool {
	switch u.Hostname() {
	case "127.0.0.1", "localhost", "::1":
		return true
	}
	return false
}

// checkAdminIPs covers the §5.4 admin_ips bullet: every entry is a valid
// IP address or CIDR.
func (c *Config) checkAdminIPs() []error {
	var errs []error
	for i, entry := range c.AdminIPs {
		if entry == "" {
			errs = append(errs, errors.New("admin_ips: empty entry"))
			continue
		}
		if _, err := netip.ParseAddr(entry); err == nil {
			continue
		}
		if _, err := netip.ParsePrefix(entry); err != nil {
			errs = append(errs, fmt.Errorf("admin_ips[%d] %q: not a valid IP address or CIDR", i, entry))
		}
	}
	return errs
}
