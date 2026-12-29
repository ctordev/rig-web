// router.go — the decision core (plan §7, §17.6 step 5): Select and
// Failover run the admission checks (health, saturation, allow_classes,
// budgets, the external kill-switch), the pin affinity and the alias
// strategy; the in-flight counters and the LoadRows ring pull live
// here too.
//
// Concurrency: one mutex guards all mutable state. Select/Failover run
// once per request, never per SSE chunk (the chunk hot path does not
// call the router, §6.5), so the lock stays well inside the latency
// budget.

package router

import (
	"errors"
	"sort"
	"strings"
	"sync"
	"time"

	"llm-hub/internal/config"
	"llm-hub/internal/events"
	"llm-hub/internal/usage"
)

var (
	// ErrSaturated: no eligible variant for health/capacity/kill-switch
	// reasons (§7.3 step 7; the proxy answers 429 saturated with
	// Retry-After: 1).
	ErrSaturated = errors.New("saturated")
	// ErrBudgetExhausted: on_exhausted is "reject" and no eligible
	// fallback exists (§7.5; the proxy answers 429 budget_exhausted
	// with NO Retry-After).
	ErrBudgetExhausted = errors.New("budget_exhausted")
	// ErrNoVariant: the alias itself is unknown (defensive; the proxy
	// answers unknown models with 404 before it selects).
	ErrNoVariant = errors.New("no eligible variant")
)

const (
	defaultSessionsMax = 10000
	// stashTTL bounds the agent-class stash written by
	// NoteResolvedClass: entries older than this are swept (leak
	// backstop; the stash is also deleted with its session row).
	stashTTL = time.Hour
	// failoverTTL bounds the per-key failover ledger (leak backstop
	// for requests abandoned mid-chain; the ledger is also cleared on
	// Select and NoteRequest).
	failoverTTL = 10 * time.Minute
)

// Router holds the health, balancing, pin and counter state of the hub.
// Construct with New; the composition root injects it into the proxy and
// the probes scheduler (A.5, A.6, A.7).
type Router struct {
	cfg     config.Source
	budgets BudgetSource
	pub     events.Publisher
	// now is the injectable clock (tests replace it; production keeps
	// time.Now). Every timestamp inside the router comes from here.
	now func() time.Time

	mu            sync.Mutex
	gwHealth      map[string]*gwState        // gateway id → health
	modelHealth   map[string]*modelState     // "gateway/model" → health
	rows          map[string]*sessRow        // session key → pin/ephemeral row
	classStash    map[string]stashEntry      // session key → resolved agent class
	failovers     map[string]map[string]bool // session key → variants excluded for the in-flight request
	failoverTS    map[string]time.Time       // session key → ledger creation time (sweep backstop)
	routes        map[string]RouteInfo       // alias → current route
	switches      []events.SwitchEvent       // last 100 route switches, chronological
	wrr           map[string]int             // gateway id → smooth-WRR current_weight
	rrPtr         map[string]int             // alias id → round-robin pointer
	ewma          map[string]*ewmaState      // gateway id → EWMA state (fastest)
	inflightGw    map[string]int64           // gateway id → in-flight
	inflightModel map[string]int64           // "gateway/model" → in-flight
	// modelSessions counts the in-flight requests per model and
	// session key: a key contributes to the model's distinct active
	// sessions (§9.2) while its count is above zero.
	modelSessions map[string]map[string]int64
}

// New constructs the Router. budgets may be nil (no budget admission);
// pub may be nil (no events published).
func New(cfg config.Source, budgets BudgetSource, pub events.Publisher) *Router {
	return &Router{
		cfg:           cfg,
		budgets:       budgets,
		pub:           pub,
		now:           time.Now,
		gwHealth:      map[string]*gwState{},
		modelHealth:   map[string]*modelState{},
		rows:          map[string]*sessRow{},
		classStash:    map[string]stashEntry{},
		failovers:     map[string]map[string]bool{},
		failoverTS:    map[string]time.Time{},
		routes:        map[string]RouteInfo{},
		wrr:           map[string]int{},
		rrPtr:         map[string]int{},
		ewma:          map[string]*ewmaState{},
		inflightGw:    map[string]int64{},
		inflightModel: map[string]int64{},
		modelSessions: map[string]map[string]int64{},
	}
}

// stashEntry is one agent-class record written by NoteResolvedClass
// and read by Select for allow_classes admission.
type stashEntry struct {
	class string
	ts    time.Time
}

// Select picks the variant for an alias request (§7.3): health,
// saturation, budgets, allow_classes, external kill-switch, pin
// affinity, strategy. key is the §7.1 session-key result; an empty or
// Off key means no affinity.
func (r *Router) Select(aliasID string, key SessionKeyResult) (Decision, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	now := r.now()
	cfg := r.cfg.Snapshot()
	alias := findAlias(cfg, aliasID)
	if alias == nil {
		return Decision{}, ErrNoVariant
	}
	// A new request starts with a fresh failover ledger; sweep stale
	// stash and ledger entries (abandoned requests).
	if key.Key != "" {
		delete(r.failovers, key.Key)
		delete(r.failoverTS, key.Key)
	}
	r.sweep(now)

	class := r.classFor(key.Key)
	set, budgetBlocked := r.candidates(cfg, alias, class, nil)

	// Pin affinity (§7.3 step 2): followed when the pin is alive and
	// passes every admission check (it is one of the candidates).
	if pinned := r.pinTarget(key, alias, now); pinned != "" {
		if _, ok := set.byVariant[pinned]; ok {
			c := set.byVariant[pinned]
			d := Decision{
				Alias:   aliasID,
				Gateway: c.gwID,
				Model:   c.model,
				Variant: pinned,
				Reason:  "affinity",
			}
			r.touchRow(key.Key, now)
			r.recordRoute(aliasID, d, now)
			return d, nil
		}
	}

	if len(set.all) == 0 {
		return Decision{}, emptySetError(budgetBlocked, cfg)
	}
	// Manual primary (§7.3 step 6): NEW pins prefer the primary gateway
	// when it is eligible; existing pins (handled above) live out their
	// TTL or stay until their gateway turns unhealthy.
	if createsPin(key) && alias.PrimaryGateway != nil {
		if c, ok := primaryCandidate(&set, *alias.PrimaryGateway); ok {
			d := Decision{
				Alias:   aliasID,
				Gateway: c.gwID,
				Model:   c.model,
				Variant: c.variant,
				Reason:  "strategy:" + strategyName(alias),
			}
			r.noteSelection(key, aliasID, d, class, now)
			r.recordRoute(aliasID, d, now)
			return d, nil
		}
	}
	c := r.pickStrategy(alias, set)
	d := Decision{
		Alias:   aliasID,
		Gateway: c.gwID,
		Model:   c.model,
		Variant: c.variant,
		Reason:  "strategy:" + strategyName(alias),
	}
	r.noteSelection(key, aliasID, d, class, now)
	r.recordRoute(aliasID, d, now)
	return d, nil
}

// Failover picks the next eligible variant after a pre-first-token
// failure and moves the pin to the actual executor (§6.2, §7.3 step 5).
// failed is the decision that failed; its variant is excluded from this
// request's candidate set (together with the variants already excluded
// earlier in the same request). reason carries the caller's failure
// context for its own journal; the decision reason stays "failover".
// The caller enforces the pre-first-token boundary (§6.2).
func (r *Router) Failover(aliasID string, key SessionKeyResult, failed Decision, reason string) (Decision, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	now := r.now()
	cfg := r.cfg.Snapshot()
	alias := findAlias(cfg, aliasID)
	if alias == nil {
		return Decision{}, ErrNoVariant
	}
	_ = reason // journal context of the caller; the router records "failover"
	r.sweep(now)

	// Exclusion ledger: keyed sessions accumulate the failed variants
	// of the whole request (Select clears the entry, NoteRequest clears
	// it); affinity-off requests exclude only the variant passed in.
	excl := map[string]bool{}
	if key.Key != "" {
		for v := range r.failovers[key.Key] {
			excl[v] = true
		}
	}
	excl[failed.Variant] = true
	if key.Key != "" {
		if _, fresh := r.failovers[key.Key]; !fresh {
			r.failoverTS[key.Key] = now
		}
		r.failovers[key.Key] = excl
	}

	class := r.classFor(key.Key)
	set, budgetBlocked := r.candidates(cfg, alias, class, excl)
	if len(set.all) == 0 {
		return Decision{}, emptySetError(budgetBlocked, cfg)
	}
	c := r.pickStrategy(alias, set)
	d := Decision{
		Alias:        aliasID,
		Gateway:      c.gwID,
		Model:        c.model,
		Variant:      c.variant,
		Reason:       "failover",
		FailoverFrom: failed.Variant,
	}
	r.noteSelection(key, aliasID, d, class, now)
	r.recordRoute(aliasID, d, now)
	return d, nil
}

// InflightStart increments the per-gateway and per-model in-flight
// counters for one started request and records the session key in the
// per-model distinct-session counters (§7.4, §9.2). A key without
// identity (empty or Off) contributes to the in-flight counters only.
func (r *Router) InflightStart(key SessionKeyResult, variant string) {
	gwID, _, ok := splitVariant(variant)
	if !ok {
		return
	}
	r.mu.Lock()
	r.inflightGw[gwID]++
	r.inflightModel[variant]++
	if key.Key != "" {
		sessions := r.modelSessions[variant]
		if sessions == nil {
			sessions = map[string]int64{}
			r.modelSessions[variant] = sessions
		}
		sessions[key.Key]++
	}
	r.mu.Unlock()
}

// InflightDone decrements the counters for one completed (or failed)
// request; the counters never go below zero.
func (r *Router) InflightDone(key SessionKeyResult, variant string) {
	gwID, _, ok := splitVariant(variant)
	if !ok {
		return
	}
	r.mu.Lock()
	if v := r.inflightGw[gwID]; v > 0 {
		r.inflightGw[gwID] = v - 1
	}
	if v := r.inflightModel[variant]; v > 0 {
		r.inflightModel[variant] = v - 1
	}
	if key.Key != "" {
		if sessions, ok := r.modelSessions[variant]; ok {
			if v := sessions[key.Key]; v > 1 {
				sessions[key.Key] = v - 1
			} else {
				delete(sessions, key.Key)
			}
			if len(sessions) == 0 {
				delete(r.modelSessions, variant)
			}
		}
	}
	r.mu.Unlock()
}

// NoteResolvedClass carries the resolved agent class on the session
// (§7.4): Select reads it for allow_classes admission, Sessions()
// reports it as AgentClass. The proxy calls it after Resolve and
// before Select. Only keys with an identity stash a class (empty and
// Off keys are no-ops); an empty class clears a stashed one.
func (r *Router) NoteResolvedClass(key SessionKeyResult, class string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if key.Key == "" || key.Off {
		return
	}
	class = strings.TrimSpace(class)
	if class == "" {
		delete(r.classStash, key.Key)
	} else {
		r.classStash[key.Key] = stashEntry{class: class, ts: r.now()}
	}
	// The session row mirrors the stash so the listing keeps the
	// class after the stash entry is swept (the row lives longer).
	if row, ok := r.rows[key.Key]; ok {
		row.class = class
	}
}

// ReportSpeed feeds the fastest strategy (§7.3) with the observed
// generation speed (tok/s) of a completed request — real (proxy) or
// probe (probes). The per-gateway EWMA keeps the §7.3 update rule
// with a 60 s half-life, at the router clock of the call.
func (r *Router) ReportSpeed(gatewayID string, tokS float64) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if tokS < 0 {
		return // defensive: an observed speed is never negative
	}
	r.noteSpeed(gatewayID, tokS, r.now())
}

// NoteRequest updates the pin/ephemeral counters after a completed
// request (§7.2). An unknown key is a no-op (the row may have expired
// mid-request).
func (r *Router) NoteRequest(key SessionKeyResult, variant string, tokens int64) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if key.Key == "" {
		return
	}
	now := r.now()
	delete(r.failovers, key.Key) // the request is over
	delete(r.failoverTS, key.Key)
	row := r.rows[key.Key]
	if row == nil {
		return
	}
	row.requests++
	row.tokens += tokens
	row.lastTS = now
	if ent, ok := r.classStash[key.Key]; ok && ent.class != "" {
		row.class = ent.class
	}
}

// LoadRows implements usage.LoadSource (the ring sampler pull, §9.2).
// ActiveSessions counts the distinct sessions with at least one
// in-flight request on the model (the per-model session counters fed
// by InflightStart/InflightDone).
func (r *Router) LoadRows() []usage.LoadRow {
	r.mu.Lock()
	defer r.mu.Unlock()
	models := r.knownModels()
	rows := make([]usage.LoadRow, 0, len(models))
	for _, m := range models {
		rows = append(rows, usage.LoadRow{
			Model:          m,
			Inflight:       r.inflightModel[m],
			ActiveSessions: int64(len(r.modelSessions[m])),
		})
	}
	return rows
}

// knownModels returns the sorted union of the models the router knows:
// alias chain variants, models with health state and models with
// in-flight state. Callers hold the lock.
func (r *Router) knownModels() []string {
	seen := map[string]bool{}
	add := func(variant string) {
		gwID, model, ok := splitVariant(variant)
		if ok && gwID != "" && model != "" {
			seen[variant] = true
		}
	}
	for m := range r.modelHealth {
		add(m)
	}
	for m := range r.inflightModel {
		add(m)
	}
	for _, alias := range r.cfg.Snapshot().Aliases {
		for _, elem := range alias.Chain {
			add(elem)
		}
	}
	out := make([]string, 0, len(seen))
	for m := range seen {
		out = append(out, m)
	}
	sort.Strings(out)
	return out
}

// sweep drops stale class-stash and failover-ledger entries (leak
// backstop for abandoned requests). Callers hold the lock.
func (r *Router) sweep(now time.Time) {
	for k, ent := range r.classStash {
		if now.Sub(ent.ts) > stashTTL {
			delete(r.classStash, k)
		}
	}
	for k, ts := range r.failoverTS {
		if ts.Add(failoverTTL).Before(now) {
			delete(r.failovers, k)
			delete(r.failoverTS, k)
		}
	}
}

// classFor returns the agent class stashed by NoteResolvedClass for
// the key ("" when none). Callers hold the lock.
func (r *Router) classFor(key string) string {
	if key == "" {
		return ""
	}
	return r.classStash[key].class
}

// cand is one eligible chain variant after admission.
type cand struct {
	gwID     string
	model    string
	variant  string
	weight   int
	inflight int64
	degraded bool
}

// candSet is the eligible candidate set in chain order, with a variant
// index for the pin check.
type candSet struct {
	all       []cand
	byVariant map[string]*cand
}

// candidates returns the eligible variants of the alias chain in chain
// order after every admission check (§7.3 step 1, §7.4, §7.5): gateway
// present and enabled, the external kill-switch, gateway/model health,
// saturation (max_inflight), allow_classes and budgets. exclude lists
// variants to skip (the failover ledger). budgetBlocked reports whether
// at least one variant was dropped by budget exhaustion.
func (r *Router) candidates(cfg *config.Config, alias *config.Alias, class string, exclude map[string]bool) (candSet, bool) {
	set := candSet{byVariant: map[string]*cand{}}
	budgetCache := map[string]bool{}
	budgetBlocked := false
	for _, elem := range alias.Chain {
		gwID, model, ok := splitVariant(elem)
		if !ok {
			continue
		}
		if exclude[elem] {
			continue
		}
		gw := findGateway(cfg, gwID)
		if gw == nil || !gw.Enabled {
			continue
		}
		if gw.External && !cfg.Policy.ExternalEnabled {
			continue
		}
		if !r.variantHealthy(gwID, elem) {
			continue
		}
		if gw.MaxInflight != nil && r.inflightGw[gwID] >= int64(*gw.MaxInflight) {
			continue
		}
		if !classAllowed(gw, cfg, class) {
			continue
		}
		exh, cached := budgetCache[gwID]
		if !cached {
			exh = r.budgets != nil && r.budgets.Exhausted(gwID)
			budgetCache[gwID] = exh
		}
		if exh {
			budgetBlocked = true
			continue
		}
		set.all = append(set.all, cand{
			gwID:     gwID,
			model:    model,
			variant:  elem,
			weight:   gwWeight(gw),
			inflight: r.inflightGw[gwID],
			degraded: r.gwStatus(gwID) == StatusDegraded,
		})
	}
	for i := range set.all {
		set.byVariant[set.all[i].variant] = &set.all[i]
	}
	return set, budgetBlocked
}

// variantHealthy reports whether the gateway and the model are both
// routable (§8.3): down and misconfigured elements are dropped.
func (r *Router) variantHealthy(gwID, variant string) bool {
	switch r.gwStatus(gwID) {
	case StatusDown, StatusMisconfigured:
		return false
	}
	if m, ok := r.modelHealth[variant]; ok {
		switch m.status {
		case StatusDown, StatusMisconfigured:
			return false
		}
	}
	return true
}

// gwStatus returns the gateway status; a gateway without health state
// is up (optimistic default until probes prove otherwise).
func (r *Router) gwStatus(gwID string) Status {
	if g, ok := r.gwHealth[gwID]; ok {
		return g.status
	}
	return StatusUp
}

// emptySetError maps an empty eligible set to the fence error (§7.3
// step 7, §7.5): budget reject without fallback → ErrBudgetExhausted,
// everything else → ErrSaturated.
func emptySetError(budgetBlocked bool, cfg *config.Config) error {
	if budgetBlocked && onExhausted(cfg) == "reject" {
		return ErrBudgetExhausted
	}
	return ErrSaturated
}

// onExhausted normalises policy.on_exhausted ("" means the §5.2
// default "fallback").
func onExhausted(cfg *config.Config) string {
	if cfg.Policy.OnExhausted == "" {
		return "fallback"
	}
	return cfg.Policy.OnExhausted
}

// classAllowed applies the allow_classes admission (§7.4): a request
// with a resolved class not in the gateway's list skips the gateway; a
// request with no resolved class bypasses the check. The per-gateway
// list overrides the policy-level list (§5.2 policy.allow_classes).
func classAllowed(gw *config.Gateway, cfg *config.Config, class string) bool {
	if class == "" {
		return true
	}
	var list []string
	switch {
	case gw.AllowClasses != nil:
		list = gw.AllowClasses
	default:
		if l, ok := cfg.Policy.AllowClasses[gw.ID]; ok {
			list = l
		} else {
			return true
		}
	}
	for _, c := range list {
		if c == class {
			return true
		}
	}
	return false
}

// gwWeight returns the effective WRR weight (the §7.3 pseudocode
// assumes w > 0; a non-positive configured weight counts as 1).
func gwWeight(gw *config.Gateway) int {
	if gw.Weight > 0 {
		return gw.Weight
	}
	return 1
}

// recordRoute stores the current route of the alias and publishes the
// SwitchEvent when the variant actually changed (§10.4 feeds).
func (r *Router) recordRoute(aliasID string, d Decision, now time.Time) {
	prev, had := r.routes[aliasID]
	if had && prev.Gateway == d.Gateway && prev.Model == d.Model {
		// Same variant: no switch (the reason update stays internal).
		prev.Reason = d.Reason
		r.routes[aliasID] = prev
		return
	}
	from := ""
	if had {
		from = prev.Gateway + "/" + prev.Model
	}
	r.routes[aliasID] = RouteInfo{
		Alias:   aliasID,
		Gateway: d.Gateway,
		Model:   d.Model,
		Reason:  d.Reason,
	}
	r.switches = append(r.switches, events.SwitchEvent{
		TS:     now.Unix(),
		Alias:  aliasID,
		From:   from,
		To:     d.Variant,
		Reason: d.Reason,
	})
	if len(r.switches) > 100 {
		r.switches = append([]events.SwitchEvent{}, r.switches[len(r.switches)-100:]...)
	}
	if r.pub != nil {
		r.pub.Switch(events.SwitchEvent{
			TS:     now.Unix(),
			Alias:  aliasID,
			From:   from,
			To:     d.Variant,
			Reason: d.Reason,
		})
	}
}

// touchRow refreshes the last-touch of a session row (pin affinity
// followed; the LRU order and the idle TTL both use lastTS).
func (r *Router) touchRow(key string, now time.Time) {
	if row, ok := r.rows[key]; ok {
		row.lastTS = now
	}
}

// createsPin reports whether the selection creates (or refreshes) a
// pin: a keyed, non-Off, non-ephemeral session (§7.2: ephemeral
// sessions never create pins, affinity-off sessions never pin).
func createsPin(key SessionKeyResult) bool {
	return key.Key != "" && !key.Off && !key.Ephemeral
}

// primaryCandidate returns the first eligible variant of the primary
// gateway (chain order), when the alias sets one (§7.3 step 6).
func primaryCandidate(set *candSet, gwID string) (cand, bool) {
	for _, c := range set.all {
		if c.gwID == gwID {
			return c, true
		}
	}
	return cand{}, false
}

// splitVariant splits a "gateway/model" element at the first "/"
// (the config format, §5.4 chain elements).
func splitVariant(v string) (gwID, model string, ok bool) {
	gwID, model, ok = strings.Cut(v, "/")
	if !ok || gwID == "" || model == "" {
		return "", "", false
	}
	return gwID, model, true
}

// findAlias returns the alias with the given id, or nil.
func findAlias(cfg *config.Config, id string) *config.Alias {
	for i := range cfg.Aliases {
		if cfg.Aliases[i].ID == id {
			return &cfg.Aliases[i]
		}
	}
	return nil
}

// findGateway returns the gateway with the given id, or nil.
func findGateway(cfg *config.Config, id string) *config.Gateway {
	for i := range cfg.Gateways {
		if cfg.Gateways[i].ID == id {
			return &cfg.Gateways[i]
		}
	}
	return nil
}
