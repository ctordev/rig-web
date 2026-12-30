// toolcall_test.go — the tool-policy inspector of §6.4: the rule order
// (limits first, then the first matching rule, then unknown_tool), the
// scope/pattern grammars, the on_blocked behaviors, the per_session_hour
// counter store, the journal field rendering, the strip line rewrite and
// the buffered-answer enforcement.

package proxy

import (
	"encoding/json"
	"strings"
	"testing"

	"llm-hub/internal/config"
)

// ---------------------------------------------------------------------------
// helpers
// ---------------------------------------------------------------------------

// benchInspector builds an inspector over the given policy with the
// standard test context (gateway-a/model-pro under the smart alias).
// onBlocked (optional) overrides the policy on_blocked behavior.
func benchInspector(t *testing.T, tp *config.ToolPolicy, requestTools []string, onBlocked ...string) (*inspector, *recPub, *sessionToolLimits) {
	t.Helper()
	cfg := config.Defaults()
	cfg.ToolPolicy = tp
	if tp != nil && len(onBlocked) > 0 && onBlocked[0] != "" {
		tp.OnBlocked = onBlocked[0]
	}
	pub := &recPub{}
	sess := newSessionToolLimits()
	in := newInspector(&cfg, "enforce", toolCtx{
		gateway:    "gateway-a",
		model:      "model-pro",
		variant:    "gateway-a/model-pro",
		alias:      "smart",
		class:      "implementer",
		sessionKey: "sess-key-1",
	}, requestTools, pub, sess)
	return in, pub, sess
}

func IntPtr(i int) *int { return &i }

// ---------------------------------------------------------------------------
// tool pattern grammar (§5.4)
// ---------------------------------------------------------------------------

func TestToolPatternMatches(t *testing.T) {
	cases := []struct {
		pat, name string
		want      bool
	}{
		{"get_weather", "get_weather", true},
		{"get_weather", "get_time", false},
		{"read*", "read_file", true},
		{"read*", "read", true},
		{"read*", "xread_file", false},
		{"*write", "bash_write", true},
		{"*write", "write", true},
		{"*write", "write_bash", false},
		{"*", "anything", true},
		{"*", "", true},
		{"", "name", false},   // empty pattern matches nothing
		{"a*b", "ab", false},  // a star inside is invalid (§5.4): never matches
		{"a*b", "aXb", false}, //
		{"**", "x", false},    // two stars: invalid
	}
	for _, c := range cases {
		if got := toolPatternMatches(c.pat, c.name); got != c.want {
			t.Fatalf("toolPatternMatches(%q, %q) = %v, want %v", c.pat, c.name, got, c.want)
		}
	}
}

// ---------------------------------------------------------------------------
// rule order: limits → first matching rule → unknown_tool
// ---------------------------------------------------------------------------

func TestInspectorLimitsBeforeRules(t *testing.T) {
	// An explicit allow rule does NOT lift the per_request limit.
	in, _, _ := benchInspector(t, &config.ToolPolicy{
		Mode: "enforce",
		Limits: config.ToolLimits{
			PerRequest: IntPtr(1),
		},
		Rules: []config.ToolRule{{Scope: "*", Tools: []string{"*"}, Action: "allow"}},
	}, []string{"a", "b"})

	if v := in.observe("a"); v.Action != "allow" {
		t.Fatalf("first call = %+v, want allow", v)
	}
	if v := in.observe("b"); v.Action != "deny" || v.Reason != "per_request" {
		t.Fatalf("second call = %+v, want deny/per_request", v)
	}
	if in.blockedTool != "b" || in.blockedRule != "limits" {
		t.Fatalf("blocked = %q/%q", in.blockedTool, in.blockedRule)
	}
}

func TestInspectorRepeatStreak(t *testing.T) {
	in, _, _ := benchInspector(t, &config.ToolPolicy{
		Mode: "enforce",
		Limits: config.ToolLimits{
			RepeatStreak: IntPtr(3),
		},
		Rules: []config.ToolRule{{Scope: "*", Tools: []string{"*"}, Action: "allow"}},
	}, nil)

	if v := in.observe("a"); v.Action != "allow" {
		t.Fatalf("1st a = %+v", v)
	}
	if v := in.observe("a"); v.Action != "allow" {
		t.Fatalf("2nd a = %+v", v)
	}
	if v := in.observe("a"); v.Action != "deny" || v.Reason != "repeat_streak" {
		t.Fatalf("3rd a = %+v, want deny/repeat_streak", v)
	}
	// A different tool resets the streak.
	if v := in.observe("b"); v.Action != "allow" {
		t.Fatalf("b after streak = %+v, want allow", v)
	}
}

func TestInspectorPerSessionHour(t *testing.T) {
	in, _, sess := benchInspector(t, &config.ToolPolicy{
		Mode: "enforce",
		Limits: config.ToolLimits{
			PerSessionHour: IntPtr(2),
		},
		Rules: []config.ToolRule{{Scope: "*", Tools: []string{"*"}, Action: "allow"}},
	}, nil)

	if v := in.observe("a"); v.Action != "allow" {
		t.Fatalf("1st = %+v", v)
	}
	if v := in.observe("b"); v.Action != "allow" {
		t.Fatalf("2nd = %+v", v)
	}
	if v := in.observe("c"); v.Action != "deny" || v.Reason != "per_session_hour" {
		t.Fatalf("3rd = %+v, want deny/per_session_hour", v)
	}
	// The counter lives in the shared session store: after two allowed
	// calls the store must refuse a third one.
	if sess.allow("sess-key-1", 2) {
		t.Fatalf("session store must refuse a third call, allow says yes")
	}
	// A session without a key skips the limit entirely.
	in2, _, _ := benchInspector(t, &config.ToolPolicy{
		Mode: "enforce",
		Limits: config.ToolLimits{
			PerSessionHour: IntPtr(1),
		},
		Rules: []config.ToolRule{{Scope: "*", Tools: []string{"*"}, Action: "allow"}},
	}, nil)
	in2.ctx.sessionKey = ""
	for i := 0; i < 5; i++ {
		if v := in2.observe("a"); v.Action != "allow" {
			t.Fatalf("no-key session call %d = %+v, want allow", i, v)
		}
	}
}

func TestInspectorRuleOrder(t *testing.T) {
	// The FIRST matching rule wins, even when a later rule would deny.
	in, _, _ := benchInspector(t, &config.ToolPolicy{
		Mode: "enforce",
		Rules: []config.ToolRule{
			{Scope: "*", Tools: []string{"secret*"}, Action: "allow"},
			{Scope: "*", Tools: []string{"*"}, Action: "deny"},
		},
	}, []string{"secret_tool"})
	if v := in.observe("secret_tool"); v.Action != "allow" {
		t.Fatalf("secret_tool = %+v, want allow (first rule wins)", v)
	}
	if v := in.observe("other"); v.Action != "deny" || v.Reason != "deny" {
		t.Fatalf("other = %+v, want deny", v)
	}
}

func TestInspectorFilterRequestIsResponseAllow(t *testing.T) {
	// filter_request is a request-side action: on the response side it
	// behaves like allow (the call never appears if the request was
	// rebuilt, but a model that calls it anyway must not be denied by it).
	in, _, _ := benchInspector(t, &config.ToolPolicy{
		Mode: "enforce",
		Rules: []config.ToolRule{
			{Scope: "*", Tools: []string{"secret*"}, Action: "filter_request"},
		},
	}, nil)
	if v := in.observe("secret_tool"); v.Action != "allow" {
		t.Fatalf("filter_request on response side = %+v, want allow", v)
	}
}

// ---------------------------------------------------------------------------
// scopes
// ---------------------------------------------------------------------------

func TestInspectorScopes(t *testing.T) {
	cases := []struct {
		name  string
		scope string
		match bool
	}{
		{"universal", "*", true},
		{"gateway hit", "gateway:gateway-a", true},
		{"gateway miss", "gateway:gateway-b", false},
		{"model bare", "model:model-pro", true},
		{"model variant", "model:gateway-a/model-pro", true},
		{"model miss", "model:other", false},
		{"alias hit", "alias:smart", true},
		{"alias miss", "alias:other", false},
		{"class hit", "class:implementer", true},
		{"class miss", "class:scout", false},
		{"unknown scope", "tenant:x", false},
	}
	for _, c := range cases {
		in, _, _ := benchInspector(t, &config.ToolPolicy{
			Mode: "enforce",
			Rules: []config.ToolRule{
				{Scope: c.scope, Tools: []string{"t"}, Action: "deny"},
			},
		}, []string{"t"})
		_, ok := in.matchingRule("t")
		if ok != c.match {
			t.Fatalf("scope %q (%s): matched = %v, want %v", c.scope, c.name, ok, c.match)
		}
	}
}

// ---------------------------------------------------------------------------
// unknown_tool
// ---------------------------------------------------------------------------

func TestInspectorUnknownTool(t *testing.T) {
	t.Run("default denies", func(t *testing.T) {
		in, _, _ := benchInspector(t, nil, nil)
		v := in.observe("mystery")
		if v.Action != "deny" || v.Reason != "unknown_tool" {
			t.Fatalf("verdict = %+v, want deny/unknown_tool", v)
		}
		if in.blockedRule != "unknown_tool" {
			t.Fatalf("rule = %q", in.blockedRule)
		}
	})

	t.Run("request tool is known", func(t *testing.T) {
		in, _, _ := benchInspector(t, nil, []string{"known"})
		if v := in.observe("known"); v.Action != "allow" {
			t.Fatalf("verdict = %+v, want allow", v)
		}
	})

	t.Run("explicit allow rule beats unknown deny", func(t *testing.T) {
		in, _, _ := benchInspector(t, &config.ToolPolicy{
			Mode: "enforce",
			Rules: []config.ToolRule{
				{Scope: "*", Tools: []string{"wild*"}, Action: "allow"},
			},
		}, nil)
		if v := in.observe("wildcard"); v.Action != "allow" {
			t.Fatalf("verdict = %+v, want allow", v)
		}
	})

	t.Run("unknown_tool allow setting", func(t *testing.T) {
		in, _, _ := benchInspector(t, &config.ToolPolicy{
			Mode:        "enforce",
			UnknownTool: "allow",
		}, nil)
		if v := in.observe("mystery"); v.Action != "allow" {
			t.Fatalf("verdict = %+v, want allow", v)
		}
	})
}

// ---------------------------------------------------------------------------
// journal fields and events
// ---------------------------------------------------------------------------

func TestInspectorJournalFields(t *testing.T) {
	in, pub, _ := benchInspector(t, &config.ToolPolicy{
		Mode: "enforce",
		Rules: []config.ToolRule{
			{Scope: "*", Tools: []string{"bad"}, Action: "deny"},
		},
	}, []string{"good", "bad"})

	in.observe("good") // allowed
	in.observe("bad")  // blocked (first)
	in.observe("bad2") // blocked (second — not recorded as THE block)

	if len(in.calls) != 3 || in.calls[0] != "good" || in.calls[1] != "bad" || in.calls[2] != "bad2" {
		t.Fatalf("calls = %v, want all observed names in order", in.calls)
	}
	if in.blockedTool != "bad" {
		t.Fatalf("blockedTool = %q, want the FIRST blocked call", in.blockedTool)
	}
	field := toolBlockedField(in.blockedTool, in.blockedRule, in.blockedReason)
	if field != "bad|*|deny" {
		t.Fatalf("tool_blocked = %q, want %q", field, "bad|*|deny")
	}

	// Events: one per observed call, the blocked flag on the denied ones.
	calls := pub.calls()
	if len(calls) != 3 {
		t.Fatalf("events = %d, want 3", len(calls))
	}
	if calls[0].Blocked || calls[0].Reason != "" {
		t.Fatalf("allow event = %+v", calls[0])
	}
	if !calls[1].Blocked || calls[1].Reason != "deny" {
		t.Fatalf("deny event = %+v", calls[1])
	}
	if !calls[2].Blocked {
		t.Fatalf("second deny event = %+v", calls[2])
	}
	// The event carries the request context.
	if calls[0].Gateway != "gateway-a" || calls[0].Model != "gateway-a/model-pro" ||
		calls[0].Alias != "smart" || calls[0].Class != "implementer" || calls[0].Tool != "good" {
		t.Fatalf("event identity = %+v", calls[0])
	}
}

func TestToolBlockedFieldEmpty(t *testing.T) {
	if f := toolBlockedField("", "*", "deny"); f != "" {
		t.Fatalf("empty name must render an empty field, got %q", f)
	}
}

func TestInspectorNilPublisher(t *testing.T) {
	cfg := config.Defaults()
	in := newInspector(&cfg, "enforce", toolCtx{}, nil, nil, nil)
	if v := in.observe("x"); v.Action != "deny" {
		t.Fatalf("nil publisher must not panic, verdict = %+v", v)
	}
}

// ---------------------------------------------------------------------------
// sessionToolLimits store
// ---------------------------------------------------------------------------

func TestSessionToolLimitsStore(t *testing.T) {
	s := newSessionToolLimits()
	if !s.allow("k", 2) {
		t.Fatalf("fresh session must be allowed")
	}
	s.count("k")
	s.count("k")
	if s.allow("k", 2) {
		t.Fatalf("limit reached but allow says yes")
	}
	// A different session is unaffected.
	if !s.allow("other", 2) {
		t.Fatalf("other session must be allowed")
	}
	// The hour rollover resets the count.
	s.mu.Lock()
	for _, st := range s.m {
		st.hour-- // pretend the state belongs to the previous hour
	}
	s.mu.Unlock()
	if !s.allow("k", 2) {
		t.Fatalf("hour rollover must reset the count")
	}
	// The lazy sweep drops the stale entries.
	s.mu.Lock()
	n := len(s.m)
	s.mu.Unlock()
	if n > 2 { // "k" (fresh) + "other" (same hour, kept)
		t.Fatalf("map grew stale entries: %d", n)
	}
}

// ---------------------------------------------------------------------------
// rewriteStrip
// ---------------------------------------------------------------------------

func TestRewriteStrip(t *testing.T) {
	t.Run("removes stripped indices", func(t *testing.T) {
		line := []byte(`data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"c1","function":{"name":"bad","arguments":"{}"}},{"index":1,"id":"c2","function":{"name":"good","arguments":"{}"}}]}}]}` + "\n")
		out := rewriteStrip(line, map[int]bool{0: true})
		s := string(out)
		if strings.Contains(s, `"bad"`) || strings.Contains(s, "c1") {
			t.Fatalf("stripped element leaked: %s", s)
		}
		if !strings.Contains(s, `"good"`) || !strings.Contains(s, "c2") {
			t.Fatalf("kept element missing: %s", s)
		}
		// The result must still be valid JSON after the data: prefix.
		assertValidJSON(t, s[len("data: "):])
	})

	t.Run("no strip set returns the original bytes", func(t *testing.T) {
		line := []byte(`data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"x"}}]}}]}` + "\n")
		out := rewriteStrip(line, map[int]bool{})
		if &out[0] != &line[0] {
			t.Fatalf("an unchanged line must be returned as-is")
		}
	})

	t.Run("stripped index absent returns original", func(t *testing.T) {
		line := []byte(`data: {"delta":{"tool_calls":[{"index":5,"function":{"name":"x"}}]}}]}` + "\n")
		// (trailing brace mismatch is fine: nothing is removed anyway)
		out := rewriteStrip(line, map[int]bool{0: true})
		if len(out) != len(line) {
			t.Fatalf("line changed although nothing was stripped")
		}
	})

	t.Run("multiple arrays in one line", func(t *testing.T) {
		line := []byte(`{"a":{"tool_calls":[{"index":0,"function":{"name":"x"}}]},"b":{"tool_calls":[{"index":0,"function":{"name":"y"}}]}}`)
		out := rewriteStrip(line, map[int]bool{0: true})
		if strings.Contains(string(out), `"x"`) || strings.Contains(string(out), `"y"`) {
			t.Fatalf("both arrays must be rewritten: %s", out)
		}
		if string(out) != `{"a":{"tool_calls":[]},"b":{"tool_calls":[]}}` {
			t.Fatalf("rewritten = %s", out)
		}
	})

	t.Run("malformed tool_calls value passes through", func(t *testing.T) {
		line := []byte(`{"tool_calls": "not-an-array"}`)
		out := rewriteStrip(line, map[int]bool{0: true})
		if string(out) != string(line) {
			t.Fatalf("malformed line changed: %s", out)
		}
	})

	t.Run("non-array occurrence before a stripped array keeps the prefix", func(t *testing.T) {
		// A malformed (non-array) "tool_calls" occurrence must not eat
		// the line prefix when a later occurrence is a strippable array.
		line := []byte(`data: {"tool_calls": "not-an-array", "tool_calls": [{"index":0,"function":{"name":"x"}}]}`)
		out := rewriteStrip(line, map[int]bool{0: true})
		s := string(out)
		if !strings.HasPrefix(s, `data: {"tool_calls": "not-an-array", "tool_calls":`) {
			t.Fatalf("the line prefix was lost: %s", s)
		}
		if strings.Contains(s, `"x"`) {
			t.Fatalf("the stripped element leaked: %s", s)
		}
		assertValidJSON(t, s[len("data: "):])
	})
}

func assertValidJSON(t *testing.T, s string) {
	t.Helper()
	var v any
	if err := json.Unmarshal([]byte(s), &v); err != nil {
		t.Fatalf("rewritten line is not valid JSON: %v (%s)", err, s)
	}
}

// ---------------------------------------------------------------------------
// filter_request request rebuild
// ---------------------------------------------------------------------------

func TestFilterRequestTools(t *testing.T) {
	in, _, _ := benchInspector(t, &config.ToolPolicy{
		Mode: "enforce",
		Rules: []config.ToolRule{
			{Scope: "*", Tools: []string{"secret_*"}, Action: "filter_request"},
			{Scope: "*", Tools: []string{"denied"}, Action: "deny"},
		},
	}, nil)
	dropped := in.filterRequestTools([]string{"secret_a", "secret_b", "normal", "denied"})
	if len(dropped) != 2 || dropped[0] != "secret_a" || dropped[1] != "secret_b" {
		t.Fatalf("dropped = %v, want [secret_a secret_b]", dropped)
	}
}

// ---------------------------------------------------------------------------
// buffered answer enforcement
// ---------------------------------------------------------------------------

func TestEnforceBufferedPassthrough(t *testing.T) {
	in, _, _ := benchInspector(t, &config.ToolPolicy{Mode: "enforce"},
		[]string{"get_weather"}, "abort")
	c := &chatCtx{promptChars: 40, insp: in}
	answer := []byte(`{"id":"x","choices":[{"index":0,"message":{"role":"assistant","content":"hi","tool_calls":[{"id":"c1","function":{"name":"get_weather","arguments":"{}"}}]}}],"usage":{"prompt_tokens":5,"completion_tokens":2}}`)
	var res streamResult
	out, aborted, _ := enforceBuffered(c, answer, &res)
	if aborted {
		t.Fatalf("allowed answer must not abort")
	}
	if string(out) != string(answer) {
		t.Fatalf("untouched answer must pass through byte-identical")
	}
	if res.prompt != 5 || res.completion != 2 || res.estimated {
		t.Fatalf("metrics = %+v", res)
	}
}

func TestEnforceBufferedStrip(t *testing.T) {
	in, _, _ := benchInspector(t, &config.ToolPolicy{
		Mode: "enforce",
		Rules: []config.ToolRule{
			{Scope: "*", Tools: []string{"bad"}, Action: "deny"},
		},
	}, []string{"ok"}, "strip")
	c := &chatCtx{promptChars: 8, insp: in}
	answer := []byte(`{"choices":[{"index":0,"message":{"role":"assistant","content":null,"tool_calls":[{"id":"c1","function":{"name":"bad","arguments":"{}"}},{"id":"c2","function":{"name":"ok","arguments":"{}"}}]}}]}`)
	var res streamResult
	out, aborted, _ := enforceBuffered(c, answer, &res)
	if aborted {
		t.Fatalf("strip must not abort")
	}
	s := string(out)
	if strings.Contains(s, `"bad"`) {
		t.Fatalf("blocked call leaked: %s", s)
	}
	if !strings.Contains(s, `"ok"`) {
		t.Fatalf("allowed call missing: %s", s)
	}
	if res.estimated != true || res.completion != 1 {
		// arguments "{}" of both calls (the estimate counts the raw
		// argument bytes BEFORE the enforcement): 2+2 = 4 → 4/4 = 1.
		t.Fatalf("estimate metrics = %+v", res)
	}
}

func TestEnforceBufferedFinish(t *testing.T) {
	in, _, _ := benchInspector(t, &config.ToolPolicy{
		Mode: "enforce",
		Rules: []config.ToolRule{
			{Scope: "*", Tools: []string{"bad"}, Action: "deny"},
		},
	}, nil, "finish")
	c := &chatCtx{promptChars: 8, insp: in}
	answer := []byte(`{"choices":[{"index":0,"message":{"role":"assistant","content":"work","tool_calls":[{"id":"c1","function":{"name":"bad","arguments":"{}"}}]}}]}`)
	var res streamResult
	out, aborted, _ := enforceBuffered(c, answer, &res)
	if aborted {
		t.Fatalf("finish must not abort")
	}
	s := string(out)
	// The blocked call is dropped (the note names the tool, so the check
	// is the absence of the tool_calls array, not of the name).
	if strings.Contains(s, "tool_calls") {
		t.Fatalf("blocked call leaked: %s", s)
	}
	if !strings.Contains(s, "blocked by tool policy") {
		t.Fatalf("finish note missing: %s", s)
	}
	if !strings.Contains(s, `"finish_reason":"stop"`) {
		t.Fatalf("finish_reason stop missing: %s", s)
	}
}

func TestEnforceBufferedAbort(t *testing.T) {
	in, _, _ := benchInspector(t, &config.ToolPolicy{
		Mode: "enforce",
		Rules: []config.ToolRule{
			{Scope: "*", Tools: []string{"bad"}, Action: "deny"},
		},
	}, nil, "abort")
	c := &chatCtx{promptChars: 8, insp: in}
	answer := []byte(`{"choices":[{"index":0,"message":{"tool_calls":[{"id":"c1","function":{"name":"bad","arguments":"{}"}}]}}]}`)
	var res streamResult
	_, aborted, text := enforceBuffered(c, answer, &res)
	if !aborted {
		t.Fatalf("abort action must abort")
	}
	if !strings.Contains(text, "blocked by tool policy") {
		t.Fatalf("abort text = %q", text)
	}
}

func TestEnforceBufferedEstimate(t *testing.T) {
	c := &chatCtx{promptChars: 40} // no inspector: metrics only
	answer := []byte(`{"choices":[{"index":0,"message":{"role":"assistant","content":"0123456789"}}]}`)
	var res streamResult
	out, aborted, _ := enforceBuffered(c, answer, &res)
	if aborted {
		t.Fatalf("no inspector must not abort")
	}
	if string(out) != string(answer) {
		t.Fatalf("no inspector must pass through")
	}
	if !res.estimated || res.completion != 10/4 || res.prompt != 40/4 {
		t.Fatalf("metrics = %+v, want estimated 2/10", res)
	}
}

func TestEnforceBufferedNonChat(t *testing.T) {
	c := &chatCtx{promptChars: 4}
	answer := []byte(`{"not":"a chat answer"}`)
	var res streamResult
	out, aborted, _ := enforceBuffered(c, answer, &res)
	if aborted || string(out) != string(answer) {
		t.Fatalf("non-chat answer must pass through untouched")
	}
}
