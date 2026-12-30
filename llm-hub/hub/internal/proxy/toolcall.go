// toolcall.go — the toolcall policy inspector of §6.4: rule matching
// (scopes "*", "gateway:", "model:", "alias:", "class:"; tool patterns
// exact, "prefix*", "*suffix", "*"; first match wins), the actions
// allow/deny/filter_request, the limits (per_request, per_session_hour,
// repeat_streak), the unknown_tool handling and the on_blocked
// behaviors. Every observed call and every block publishes an
// events.ToolCallEvent (the blocked flag) and feeds the journal fields
// (tool_calls names, tool_blocked "tool|rule|reason").
//
// Policy source: cfg.Snapshot().ToolPolicy through
// config.EffectiveToolMode (a nil block means off — the handler then
// never builds an inspector).

package proxy

import (
	"bytes"
	"encoding/json"
	"strings"
	"sync"
	"time"

	"llm-hub/internal/config"
	"llm-hub/internal/events"
)

// toolCtx is the request context a rule scope matches against.
type toolCtx struct {
	gateway    string // the selected gateway id
	model      string // the bare model name ("model-pro")
	variant    string // "gateway/model"
	alias      string // the alias id ("" for explicit models)
	class      string // the resolved agent class ("" when none)
	sessionKey string // the full session key ("" when none)
}

// inspector evaluates the tool policy for one request. It is
// request-local (the shared per-session counters live in
// sessionToolLimits); the mutex-free design mirrors §6.5 — the only
// shared state is the hour-keyed session counter map.
type inspector struct {
	mode      string // "observe" | "enforce" (never "off": no inspector then)
	onBlocked string // abort | finish | strip (§6.4 default: abort)
	unknown   string // deny | allow (§6.4 default: deny)
	limits    config.ToolLimits
	rules     []config.ToolRule
	ctx       toolCtx

	// requestTools is the set of tool names the request carried (the
	// unknown_tool basis; filter_request removes names before the send,
	// so a removed tool called anyway is unknown).
	requestTools map[string]bool

	pub  events.Publisher // may be nil
	sess *sessionToolLimits
	now  func() time.Time

	// accumulated results (journal fields)
	calls         []string // every observed call name, in order
	calledCount   int      // allowed calls (the per_request basis)
	blockedTool   string   // the first blocked attempt ("" when none)
	blockedRule   string
	blockedReason string

	// repeat_streak state (allowed calls only)
	lastTool string
	streak   int
}

// newInspector builds the inspector of one request; mode must be
// "observe" or "enforce" (the caller checks EffectiveToolMode first).
func newInspector(cfg *config.Config, mode string, ctx toolCtx, requestTools []string, pub events.Publisher, sess *sessionToolLimits) *inspector {
	in := &inspector{
		mode:      mode,
		onBlocked: "abort",
		unknown:   "deny",
		ctx:       ctx,
		pub:       pub,
		sess:      sess,
		now:       time.Now,
	}
	if tp := cfg.ToolPolicy; tp != nil {
		if tp.OnBlocked != "" {
			in.onBlocked = tp.OnBlocked
		}
		if tp.UnknownTool != "" {
			in.unknown = tp.UnknownTool
		}
		in.limits = tp.Limits
		in.rules = tp.Rules
	}
	if len(requestTools) > 0 {
		in.requestTools = make(map[string]bool, len(requestTools))
		for _, name := range requestTools {
			if name != "" {
				in.requestTools[name] = true
			}
		}
	}
	return in
}

// ToolVerdict is the decision for one assembled tool call — observe
// counts the call, publishes the event and applies the limits, the
// unknown_tool rule and the first matching rule. The stream-level
// behavior of a deny (abort/finish/strip) is applied by the caller
// (§17.7 step 4); filter_request never appears here — it is a
// request-side action (filterRequestTools).
func (in *inspector) observe(name string) ToolVerdict {
	if name == "" {
		return ToolVerdict{Action: "allow"}
	}
	in.calls = append(in.calls, name)

	// 1. Limits first — capacity protection regardless of the rules.
	if in.limits.PerRequest != nil && *in.limits.PerRequest >= 0 && in.calledCount >= *in.limits.PerRequest {
		return in.block(name, "limits", "per_request")
	}
	if in.limits.RepeatStreak != nil && *in.limits.RepeatStreak > 0 {
		if name == in.lastTool {
			in.streak++
		} else {
			in.lastTool = name
			in.streak = 1
		}
		if in.streak >= *in.limits.RepeatStreak {
			return in.block(name, "limits", "repeat_streak")
		}
	}
	if in.limits.PerSessionHour != nil && *in.limits.PerSessionHour > 0 && in.sess != nil {
		if key := in.sessionKey(); key != "" {
			if !in.sess.allow(key, *in.limits.PerSessionHour) {
				return in.block(name, "limits", "per_session_hour")
			}
		}
	}

	// 2. The first matching rule wins; an explicit allow beats the
	// unknown_tool default (deliberate admin intent), an explicit deny
	// blocks whatever the tool is.
	if rule, ok := in.matchingRule(name); ok {
		switch rule.Action {
		case "deny":
			return in.block(name, rule.Scope, "deny")
		default: // "allow" and "filter_request" (a request-side action)
			return in.allow(name)
		}
	}

	// 3. No rule matched: the unknown_tool handling.
	if !in.requestTools[name] && in.unknown == "deny" {
		return in.block(name, "unknown_tool", "unknown_tool")
	}
	return in.allow(name)
}

// allow counts one allowed call, updates the streak state, publishes
// the event and returns the allow verdict.
func (in *inspector) allow(name string) ToolVerdict {
	in.calledCount++
	if in.limits.PerSessionHour != nil && *in.limits.PerSessionHour > 0 && in.sess != nil {
		if key := in.sessionKey(); key != "" {
			in.sess.count(key)
		}
	}
	in.publish(name, false, "")
	return ToolVerdict{Action: "allow"}
}

// block records one blocked attempt (the first one feeds the journal),
// publishes the blocked event and returns the deny verdict.
func (in *inspector) block(name, rule, reason string) ToolVerdict {
	if in.blockedTool == "" {
		in.blockedTool = name
		in.blockedRule = rule
		in.blockedReason = reason
	}
	in.publish(name, true, reason)
	return ToolVerdict{Action: "deny", Rule: rule, Reason: reason}
}

// publish emits the live ToolCallEvent (§6.4; a nil publisher is a
// no-op).
func (in *inspector) publish(name string, blocked bool, reason string) {
	if in.pub == nil {
		return
	}
	in.pub.ToolCall(events.ToolCallEvent{
		TS:      in.now().Unix(),
		Gateway: in.ctx.gateway,
		Model:   in.ctx.variant,
		Alias:   in.ctx.alias,
		Class:   in.ctx.class,
		Tool:    name,
		Blocked: blocked,
		Reason:  reason,
	})
}

// sessionKey returns the session key of the request ("" when none —
// the per_session_hour limit then does not apply).
func (in *inspector) sessionKey() string { return in.ctx.sessionKey }

// filterRequestTools returns the names of the request tools whose first
// matching rule is a filter_request (the enforce-mode request rebuild
// of §6.1/§6.4: the model never sees them). Deny rules are response-
// side actions and never filter the request.
func (in *inspector) filterRequestTools(tools []string) []string {
	var dropped []string
	for _, name := range tools {
		rule, ok := in.matchingRule(name)
		if ok && rule.Action == "filter_request" {
			dropped = append(dropped, name)
		}
	}
	return dropped
}

// matchingRule returns the first rule whose scope and tool patterns
// match the tool name (first match wins, §6.4).
func (in *inspector) matchingRule(name string) (*config.ToolRule, bool) {
	for i := range in.rules {
		rule := &in.rules[i]
		if !in.scopeMatches(rule.Scope) {
			continue
		}
		for _, pat := range rule.Tools {
			if toolPatternMatches(pat, name) {
				return rule, true
			}
		}
	}
	return nil, false
}

// scopeMatches applies the §6.4 scope grammar: "*", "gateway:<id>",
// "model:<id>", "alias:<id>", "class:<name>". The model scope matches
// both the bare model name and the "gateway/model" variant (the config
// validation does not pin the form — models are discovered at runtime).
func (in *inspector) scopeMatches(scope string) bool {
	switch {
	case scope == "*":
		return true
	case strings.HasPrefix(scope, "gateway:"):
		return in.ctx.gateway == scope[len("gateway:"):]
	case strings.HasPrefix(scope, "model:"):
		id := scope[len("model:"):]
		return in.ctx.model == id || in.ctx.variant == id
	case strings.HasPrefix(scope, "alias:"):
		return in.ctx.alias == scope[len("alias:"):]
	case strings.HasPrefix(scope, "class:"):
		return in.ctx.class == scope[len("class:"):]
	default:
		return false
	}
}

// toolPatternMatches applies the §5.4 tool pattern grammar: exact,
// "prefix*", "*suffix" or "*". A pattern with a star inside (invalid
// per §5.4 validation) never matches.
func toolPatternMatches(pat, name string) bool {
	if pat == "*" {
		return true
	}
	stars := strings.Count(pat, "*")
	switch stars {
	case 0:
		return pat == name
	case 1:
		if pat[0] == '*' {
			return strings.HasSuffix(name, pat[1:])
		}
		if pat[len(pat)-1] == '*' {
			return strings.HasPrefix(name, pat[:len(pat)-1])
		}
		return false
	default:
		return false
	}
}

// toolBlockedField renders the journal tool_blocked value: the
// "tool|rule|reason" format parseToolBlocked in usage/record.go expects
// (split on the first two pipes).
func toolBlockedField(name, rule, reason string) string {
	if name == "" {
		return ""
	}
	return name + "|" + rule + "|" + reason
}

// The buffered (non-SSE) answer types of enforceBuffered: the minimal
// chat.completion shape the policy enforcement needs. Re-marshalling
// happens ONLY when a rule blocked something (the untouched answer
// passes through byte-identical); unknown fields of a blocked answer
// are then dropped — the deliberate cost of the enforcement path.
type bufferedFunction struct {
	Name      string `json:"name"`
	Arguments string `json:"arguments"`
}

type bufferedToolCall struct {
	ID       string           `json:"id,omitempty"`
	Type     string           `json:"type,omitempty"`
	Function bufferedFunction `json:"function"`
}

type bufferedMessage struct {
	Content   json.RawMessage    `json:"content"`
	ToolCalls []bufferedToolCall `json:"tool_calls,omitempty"`
}

type bufferedChoice struct {
	FinishReason string           `json:"finish_reason,omitempty"`
	Message      *bufferedMessage `json:"message,omitempty"`
}

type bufferedUsage struct {
	PromptTokens     int64 `json:"prompt_tokens"`
	CompletionTokens int64 `json:"completion_tokens"`
	CachedTokens     int64 `json:"cached_tokens"`
	Details          *struct {
		CachedTokens int64 `json:"cached_tokens"`
	} `json:"prompt_tokens_details"`
}

type bufferedResponse struct {
	Choices []bufferedChoice `json:"choices"`
	Usage   *bufferedUsage   `json:"usage,omitempty"`
}

// enforceBuffered runs the tool policy over one buffered answer and
// fills the metric fields of res. It returns the bytes to write and
// whether the abort action replaced the answer (the caller writes the
// rejection then). The original bytes pass through untouched when no
// rule blocked anything (§6.1: proxied unchanged).
func enforceBuffered(c *chatCtx, data []byte, res *streamResult) ([]byte, bool, string) {
	var br bufferedResponse
	if err := json.Unmarshal(data, &br); err != nil {
		return data, false, "" // not a chat answer: pass through, no metrics
	}

	// Metrics: the upstream usage when present, else the chunk-style
	// estimate (the same chars/4 rule as the SSE path).
	if br.Usage != nil {
		res.prompt = br.Usage.PromptTokens
		res.completion = br.Usage.CompletionTokens
		res.cached = br.Usage.CachedTokens
		if br.Usage.Details != nil {
			res.cached = br.Usage.Details.CachedTokens
		}
	} else {
		res.estimated = true
		res.prompt = c.promptChars / 4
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
		res.completion = chars / 4
	}

	if c.insp == nil {
		return data, false, ""
	}

	anyBlocked := false
	note := ""
	finishAction := false
	for i := range br.Choices {
		msg := br.Choices[i].Message
		if msg == nil || len(msg.ToolCalls) == 0 {
			continue
		}
		kept := make([]bufferedToolCall, 0, len(msg.ToolCalls))
		for _, tc := range msg.ToolCalls {
			verdict := c.insp.observe(tc.Function.Name)
			if verdict.Action != "deny" {
				kept = append(kept, tc)
				continue
			}
			anyBlocked = true
			note = blockedNote(tc.Function.Name, verdict.Rule, verdict.Reason)
			switch c.insp.onBlocked {
			case "abort":
				return nil, true, blockedErrorText(tc.Function.Name, verdict.Rule, verdict.Reason)
			case "finish":
				finishAction = true // the call is dropped; the finish marker follows
			case "strip":
				// the call is dropped (the deliberate incomplete assembly, §6.4)
			}
		}
		msg.ToolCalls = kept
	}
	if !anyBlocked {
		return data, false, "" // untouched: the original bytes pass through
	}
	if finishAction {
		for i := range br.Choices {
			br.Choices[i].FinishReason = "stop"
			msg := br.Choices[i].Message
			if msg != nil && len(msg.Content) > 0 && msg.Content[0] == '"' {
				var s string
				if json.Unmarshal(msg.Content, &s) == nil {
					if reb, err := json.Marshal(s + note); err == nil {
						msg.Content = reb
					}
				}
			}
		}
	}
	out, err := json.Marshal(&br)
	if err != nil {
		return data, false, "" // defensive: pass the original through
	}
	return out, false, ""
}

// blockedNote is the textual note of the finish action (§6.4: "end the
// stream with finish_reason: stop and a textual note").
func blockedNote(name, rule, reason string) string {
	if rule != "" {
		return " [tool call \"" + name + "\" blocked by tool policy: " + reason + " (rule " + rule + ")]"
	}
	return " [tool call \"" + name + "\" blocked by tool policy: " + reason + "]"
}

// blockedErrorText is the clear error of the abort action (§6.4: "break
// the stream with a clear error").
func blockedErrorText(name, rule, reason string) string {
	if rule != "" {
		return "tool call \"" + name + "\" blocked by tool policy (" + reason + ", rule " + rule + "); stream aborted"
	}
	return "tool call \"" + name + "\" blocked by tool policy (" + reason + "); stream aborted"
}

// sessionToolLimits is the in-memory per_session_hour counter store
// (§6.4): one hour-keyed count per session key. The mutex guards the
// map — it is touched once per tool call, never per chunk (the §6.5
// per-request lock precedent of the router).
type sessionToolLimits struct {
	mu sync.Mutex
	m  map[string]*sessHourState
}

// sessHourState is one session's count inside one clock hour.
type sessHourState struct {
	hour  int64 // the hour start (unix seconds) the count belongs to
	count int
}

func newSessionToolLimits() *sessionToolLimits {
	return &sessionToolLimits{m: map[string]*sessHourState{}}
}

// allow reports whether the session may make one more call inside the
// current hour (limit = the configured per_session_hour).
func (s *sessionToolLimits) allow(key string, limit int) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.stateLocked(key)
	return st.count < limit
}

// count records one allowed call of the session.
func (s *sessionToolLimits) count(key string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.stateLocked(key).count++
}

// stateLocked returns the current-hour state of the session, resetting
// it on the hour rollover. Callers hold the lock.
func (s *sessionToolLimits) stateLocked(key string) *sessHourState {
	hour := time.Now().Truncate(time.Hour).Unix()
	st, ok := s.m[key]
	if !ok || st.hour != hour {
		if !ok {
			// Lazy sweep: a fresh entry drops the entries of older
			// hours (the map stays bounded by the live sessions).
			for k, old := range s.m {
				if old.hour < hour {
					delete(s.m, k)
				}
			}
		}
		st = &sessHourState{hour: hour}
		s.m[key] = st
	}
	return st
}

// rewriteStrip removes the tool_calls array elements whose index is in
// the stripped set from one SSE line (the strip action of §6.4). It
// returns the original line when nothing was removed. The rewrite is
// the rare path (strip is "deliberate use only"), so it allocates
// plainly instead of touching the hot-path pools.
func rewriteStrip(line []byte, stripped map[int]bool) []byte {
	var out []byte // built lazily: only when something is removed
	i := 0
	changed := false
	for {
		rel := bytes.Index(line[i:], markerToolCalls)
		if rel < 0 {
			break
		}
		marker := i + rel
		after := marker + len(markerToolCalls)
		k := skipWS(line, after)
		if k < len(line) && line[k] == ':' {
			k = skipWS(line, k+1) // the key/value colon precedes the array
		}
		if k >= len(line) || line[k] != '[' {
			// Not an array (malformed line): copy through the marker.
			// The append is UNCONDITIONAL: when nothing is stripped the
			// `if !changed` guard at the end discards `out` anyway, so
			// a non-array occurrence before a stripped array keeps the
			// whole line prefix instead of losing it.
			out = append(out, line[i:after]...)
			i = after
			continue
		}
		arrayEnd := skipJSONArray(line, k) // just past ']'
		newArr, removed := stripToolCallsArray(line, k, stripped)
		if removed {
			changed = true
			out = append(out, line[i:k]...) // through the key and colon
			out = append(out, newArr...)
		} else {
			out = append(out, line[i:arrayEnd]...)
		}
		i = arrayEnd
	}
	if !changed {
		return line
	}
	return append(out, line[i:]...)
}

// stripToolCallsArray rewrites the tool_calls array starting at p[start]
// ('['), dropping the elements whose index is stripped. It returns the
// rewritten array and whether anything was removed.
func stripToolCallsArray(p []byte, start int, stripped map[int]bool) ([]byte, bool) {
	type elem struct {
		start, end, idx int
	}
	var elems []elem
	removedAny := false
	i := start + 1 // past '['
loop:
	for {
		i = skipWS(p, i)
		if i >= len(p) {
			return nil, false
		}
		switch p[i] {
		case ']':
			break loop
		case ',':
			i++
			continue
		case '{':
			end := skipJSONObject(p, i)
			idx, _ := toolCallElementIndex(p, i, end) // absent index: 0 (§6.4)
			elems = append(elems, elem{i, end, idx})
			if stripped[idx] {
				removedAny = true
			}
			i = end
			continue
		default:
			i = skipJSONValue(p, i)
		}
	}
	if !removedAny {
		return nil, false
	}
	out := make([]byte, 0, len(p)-i)
	out = append(out, '[')
	wrote := false
	for _, el := range elems {
		if stripped[el.idx] {
			continue
		}
		if wrote {
			out = append(out, ',')
		}
		out = append(out, p[el.start:el.end]...)
		wrote = true
	}
	out = append(out, ']')
	return out, true
}

// toolCallElementIndex returns the "index" value of one tool-call
// element object (p[start] == '{', end just after '}'); found is false
// when the element carries no index key (the callers decide the
// default: the strip treats an absent index as 0, the scanner claims
// no slot at all).
func toolCallElementIndex(p []byte, start, end int) (idx int, found bool) {
	i := start + 1
	idx = 0
	for {
		i = skipWS(p, i)
		if i >= end {
			return idx, found
		}
		switch p[i] {
		case '}':
			return idx, found
		case ',':
			i++
			continue
		}
		if p[i] != '"' {
			return idx, found
		}
		key, next, ok := scanJSONString(p, i)
		if !ok {
			return idx, found
		}
		i = skipWS(p, next)
		if i >= end || p[i] != ':' {
			i = next
			continue
		}
		i = skipWS(p, i+1)
		if bytes.Equal(key, keyIndex) {
			if n, next2, ok2 := scanJSONInt(p, i); ok2 {
				idx = int(n)
				i = next2
				found = true
				continue
			}
		}
		i = skipJSONValue(p, i)
	}
}
