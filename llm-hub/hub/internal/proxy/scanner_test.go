// scanner_test.go — the incremental SSE scanner of §6.5: line splitting
// with the partial-line hold, the byte-equality guarantee (the forwarded
// bytes equal the upstream bytes when no verdict fires), the tracked
// field extraction (content chars, tool-call assembly across chunks,
// usage, finish_reason), the token estimates and the verdict application
// (abort/finish/strip) of §6.4.

package proxy

import (
	"bytes"
	"strings"
	"testing"

	"llm-hub/internal/config"
)

// recSink records everything the scanner forwards.
type recSink struct {
	lines []string
	tail  string
}

func (s *recSink) writeLine(line []byte) { s.lines = append(s.lines, string(line)) }
func (s *recSink) writeTail(b []byte)    { s.tail = string(b) }

// joined returns the forwarded bytes in order.
func (s *recSink) joined() string {
	var b strings.Builder
	for _, l := range s.lines {
		b.WriteString(l)
	}
	b.WriteString(s.tail)
	return b.String()
}

// newScan builds a reset scan state without an inspector.
func newScan(t *testing.T) *streamScan {
	t.Helper()
	st := getStreamScan()
	st.reset(nil, 0)
	t.Cleanup(func() { putStreamScan(st) })
	return st
}

// scanWithInspector builds a scan state with a freshly built inspector
// (mode enforce, the given policy block and request tools).
func scanWithInspector(t *testing.T, tp *config.ToolPolicy, requestTools []string, onBlocked string) (*streamScan, *inspector, *recPub) {
	t.Helper()
	cfg := config.Defaults()
	cfg.ToolPolicy = tp
	if tp != nil && onBlocked != "" {
		tp.OnBlocked = onBlocked
	}
	pub := &recPub{}
	in := newInspector(&cfg, "enforce", toolCtx{
		gateway:    "gateway-a",
		model:      "model-pro",
		variant:    "gateway-a/model-pro",
		alias:      "smart",
		class:      "implementer",
		sessionKey: "sess-1",
	}, requestTools, pub, newSessionToolLimits())
	st := getStreamScan()
	st.reset(in, 40)
	t.Cleanup(func() { putStreamScan(st) })
	return st, in, pub
}

// claimedSlots returns the slots the stream actually claimed: a pooled
// state keeps freed slots (index -1) of earlier streams for reuse, so
// the length of st.slots alone says nothing about one stream.
func claimedSlots(st *streamScan) []*toolSlot {
	var out []*toolSlot
	for _, s := range st.slots {
		if s.index >= 0 {
			out = append(out, s)
		}
	}
	return out
}

// ---------------------------------------------------------------------------
// line splitting and byte equality
// ---------------------------------------------------------------------------

func TestScannerLineSplitting(t *testing.T) {
	st := newScan(t)
	sink := &recSink{}

	// One chunk with two complete lines (plus the empty SSE separator
	// lines, which forward as-is) and a trailing partial line.
	st.feed([]byte("data: one\n\ndata: two\n\ndata: th"), sink)
	if len(sink.lines) != 4 {
		t.Fatalf("lines = %d, want 4 (%q)", len(sink.lines), sink.lines)
	}
	if sink.lines[0] != "data: one\n" || sink.lines[1] != "\n" ||
		sink.lines[2] != "data: two\n" || sink.lines[3] != "\n" {
		t.Fatalf("lines = %q", sink.lines)
	}
	if string(st.hold) != "data: th" {
		t.Fatalf("hold = %q, want %q", st.hold, "data: th")
	}
	// The partial line completes in the next chunk.
	st.feed([]byte("ree\n\n"), sink)
	if len(sink.lines) != 6 {
		t.Fatalf("lines = %d, want 6 (%q)", len(sink.lines), sink.lines)
	}
	if sink.lines[4] != "data: three\n" {
		t.Fatalf("line[4] = %q", sink.lines[4])
	}

	// A trailing partial tail is flushed as-is at the end.
	st.feed([]byte("data: tail-no-newline"), sink)
	st.flushTail(sink)
	if sink.tail != "data: tail-no-newline" {
		t.Fatalf("tail = %q", sink.tail)
	}
}

func TestScannerByteEquality(t *testing.T) {
	st := newScan(t)
	sink := &recSink{}
	input := "data: {\"a\":1}\n\ndata: {\"b\":2}\n\nevent: ping\ndata: {\"c\":3}\n\n: comment\n\ndata: [DONE]\n\n"
	// Feed one byte at a time: every line must arrive byte-identical and
	// the reconstruction must equal the input exactly.
	for i := 0; i < len(input); i++ {
		st.feed([]byte(input[i:i+1]), sink)
	}
	st.flushTail(sink)
	if got := sink.joined(); got != input {
		t.Fatalf("byte equality broken:\n got %q\nwant %q", got, input)
	}
}

func TestScannerSSEPayload(t *testing.T) {
	cases := []struct {
		line   string
		want   string
		wantOK bool
	}{
		{"data: {\"a\":1}\n", "{\"a\":1}", true},
		{"data:{\"a\":1}\n", "{\"a\":1}", true}, // no space after the colon
		{"data: [DONE]\n", "[DONE]", true},
		{"data:\n", "", true},           // empty payload
		{": keep-alive\n", "", false},   // comment
		{"event: message\n", "", false}, // other field
		{"id: 7\n", "", false},
		{"\n", "", false},
		{"data: crlf\r\n", "crlf", true},
	}
	for _, c := range cases {
		payload, ok := ssePayload([]byte(c.line))
		if ok != c.wantOK || (ok && string(payload) != c.want) {
			t.Fatalf("ssePayload(%q) = (%q, %v), want (%q, %v)", c.line, payload, ok, c.want, c.wantOK)
		}
	}
}

// ---------------------------------------------------------------------------
// tracked field extraction
// ---------------------------------------------------------------------------

func TestScannerContentChars(t *testing.T) {
	st := newScan(t)
	sink := &recSink{}
	st.feed([]byte(sseFrame(contentChunk("hello"))+"\n"), sink)
	st.feed([]byte(sseFrame(contentChunk(" world"))+"\n"), sink)
	// "hello" + " world" = 11 characters.
	if st.contentChars != 11 {
		t.Fatalf("contentChars = %d, want 11", st.contentChars)
	}
	// Without usage the estimate is chars/4 with the flag set.
	if got, est := st.completionTokenCount(); !est || got != 11/4 {
		t.Fatalf("completionTokenCount = (%d, %v), want (2, true)", got, est)
	}
}

func TestScannerUsageExtraction(t *testing.T) {
	st := newScan(t)
	sink := &recSink{}
	st.feed([]byte(sseFrame(usageChunk(123, 45, 7))+"\n"), sink)
	if !st.hasUsage {
		t.Fatalf("hasUsage = false")
	}
	if st.promptTokens != 123 || st.completionTokens != 45 || st.cachedTokens != 7 {
		t.Fatalf("usage = %d/%d/%d, want 123/45/7", st.promptTokens, st.completionTokens, st.cachedTokens)
	}
	if got, est := st.completionTokenCount(); est || got != 45 {
		t.Fatalf("completionTokenCount = (%d, %v), want (45, false)", got, est)
	}
	if got, est := st.promptTokenCount(); est || got != 123 {
		t.Fatalf("promptTokenCount = (%d, %v), want (123, false)", got, est)
	}
}

func TestScannerPromptEstimate(t *testing.T) {
	st := newScan(t)
	st.reset(nil, 400) // 400 request chars → 100 estimated prompt tokens
	if got, est := st.promptTokenCount(); !est || got != 100 {
		t.Fatalf("promptTokenCount = (%d, %v), want (100, true)", got, est)
	}
}

func TestScannerFinishReason(t *testing.T) {
	st := newScan(t)
	sink := &recSink{}
	st.feed([]byte(sseFrame(finishChunk("tool_calls"))+"\n"), sink)
	if st.finishReason != "tool_calls" {
		t.Fatalf("finishReason = %q", st.finishReason)
	}
	st.feed([]byte("data: [DONE]\n\n"), sink)
	if !st.done {
		t.Fatalf("done = false after [DONE]")
	}
}

// ---------------------------------------------------------------------------
// tool-call assembly across chunks
// ---------------------------------------------------------------------------

func TestScannerToolCallAssembly(t *testing.T) {
	st, in, pub := scanWithInspector(t, &config.ToolPolicy{
		Mode: "enforce",
	}, []string{"get_weather"}, "abort")
	sink := &recSink{}

	// The stream carries one tool call assembled across several chunks:
	// index+id, then the name, then arguments in three fragments. The
	// scanner never unescapes: the fragments stay valid JSON string
	// bodies, so they carry no escape sequences here.
	chunks := []string{
		toolChunk(0, "call_1", "", ""),
		toolChunk(0, "", "get_weather", ""),
		toolChunk(0, "", "", "part"),
		toolChunk(0, "", "", "one_"),
		toolChunk(0, "", "", "args"),
	}
	for _, c := range chunks {
		st.feed([]byte(sseFrame(c)+"\n"), sink)
	}
	if len(claimedSlots(st)) != 1 {
		t.Fatalf("slots = %d, want 1", len(claimedSlots(st)))
	}
	slot := claimedSlots(st)[0]
	if slot.index != 0 || slot.id != "call_1" || slot.name != "get_weather" {
		t.Fatalf("slot = %+v", slot)
	}
	if string(slot.args) != "partone_args" {
		t.Fatalf("args = %q, want %q", slot.args, "partone_args")
	}
	if st.argsChars != int64(len("part")+len("one_")+len("args")) {
		t.Fatalf("argsChars = %d", st.argsChars)
	}
	// The verdict fired exactly once for the assembled name.
	if len(in.calls) != 1 || in.calls[0] != "get_weather" {
		t.Fatalf("calls = %v", in.calls)
	}
	calls := pub.calls()
	if len(calls) != 1 || calls[0].Tool != "get_weather" || calls[0].Blocked {
		t.Fatalf("events = %+v", calls)
	}
	if calls[0].Gateway != "gateway-a" || calls[0].Alias != "smart" || calls[0].Class != "implementer" {
		t.Fatalf("event identity = %+v", calls[0])
	}
}

func TestScannerToolCallMultipleIndices(t *testing.T) {
	st, _, _ := scanWithInspector(t, &config.ToolPolicy{Mode: "enforce"},
		[]string{"a", "b"}, "abort")
	sink := &recSink{}
	// Two parallel tool calls interleaved across chunks (the argument
	// fragments carry no escapes: the scanner keeps the raw wire bytes).
	st.feed([]byte(sseFrame(toolChunk(0, "c1", "a", ""))+"\n"), sink)
	st.feed([]byte(sseFrame(toolChunk(1, "c2", "b", ""))+"\n"), sink)
	st.feed([]byte(sseFrame(toolChunk(0, "", "", "[1,"))+"\n"), sink)
	st.feed([]byte(sseFrame(toolChunk(1, "", "", "7"))+"\n"), sink)
	st.feed([]byte(sseFrame(toolChunk(0, "", "", "2]"))+"\n"), sink)
	st.feed([]byte(sseFrame(toolChunk(1, "", "", "8"))+"\n"), sink)
	if len(claimedSlots(st)) != 2 {
		t.Fatalf("slots = %d, want 2", len(claimedSlots(st)))
	}
	byIdx := map[int]*toolSlot{}
	for _, s := range claimedSlots(st) {
		byIdx[s.index] = s
	}
	if byIdx[0].id != "c1" || byIdx[0].name != "a" || string(byIdx[0].args) != "[1,2]" {
		t.Fatalf("slot 0 = %+v args %q", byIdx[0], byIdx[0].args)
	}
	if byIdx[1].id != "c2" || byIdx[1].name != "b" || string(byIdx[1].args) != "78" {
		t.Fatalf("slot 1 = %+v args %q", byIdx[1], byIdx[1].args)
	}
}

func TestScannerEscapedStrings(t *testing.T) {
	st, _, _ := scanWithInspector(t, &config.ToolPolicy{Mode: "enforce"},
		[]string{"quote"}, "abort")
	sink := &recSink{}
	// Content with escaped quotes and backslashes must not desync the
	// walk (the scanner never unescapes — it measures the raw bytes).
	payload := `{"object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":"say \"hi\" now"}}]}`
	st.feed([]byte(sseFrame(payload)+"\n"), sink)
	// Raw fragment between the quotes: say \"hi\" now = 14 bytes.
	if st.contentChars != 14 {
		t.Fatalf("contentChars = %d, want 14", st.contentChars)
	}
	// A tool-call name with an escape still assembles — the scanner
	// never unescapes, so the assembled name keeps the raw wire bytes
	// (the JSON escape `\\` stays two backslash bytes).
	st.feed([]byte(sseFrame(`{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"name":"quote\\tool"}}]}}]}`)+"\n"), sink)
	claimed := claimedSlots(st)
	if len(claimed) != 1 || claimed[0].name != `quote\\tool` {
		t.Fatalf("slots = %+v", claimed)
	}
}

func TestScannerMalformedPayload(t *testing.T) {
	st := newScan(t)
	sink := &recSink{}
	// Garbage payloads must never panic and never poison the state.
	for _, p := range []string{
		`{"choices":[`,
		`{"choices":[{"delta":{"tool_calls":[{"function":`,
		`{"usage":{"prompt_tokens":`,
		`not json at all`,
		`{"choices":"wrong-type"}`,
		`{"usage":[1,2]}`,
	} {
		st.feed([]byte(sseFrame(p)+"\n"), sink)
	}
	st.flushTail(sink)
	if st.hasUsage || len(claimedSlots(st)) != 0 {
		t.Fatalf("state poisoned: usage %v slots %d", st.hasUsage, len(claimedSlots(st)))
	}
}

// ---------------------------------------------------------------------------
// verdict application (§6.4 on_blocked behaviors)
// ---------------------------------------------------------------------------

func TestScannerVerdictAbort(t *testing.T) {
	st, _, _ := scanWithInspector(t, &config.ToolPolicy{
		Mode:  "enforce",
		Rules: []config.ToolRule{{Scope: "*", Tools: []string{"danger*"}, Action: "deny"}},
	}, []string{"danger_tool"}, "abort")
	sink := &recSink{}
	st.feed([]byte(sseFrame(contentChunk("before"))+"\n"), sink)
	st.feed([]byte(sseFrame(toolChunk(0, "c1", "danger_tool", ""))+"\n"), sink)
	// The blocked line is NOT forwarded; further chunks stop the scan.
	st.feed([]byte(sseFrame(contentChunk("after"))+"\n"), sink)

	if st.op != opAbort {
		t.Fatalf("op = %d, want opAbort", st.op)
	}
	if st.blockedTool != "danger_tool" || st.blockedRule != "*" || st.blockedReason != "deny" {
		t.Fatalf("blocked = %q/%q/%q", st.blockedTool, st.blockedRule, st.blockedReason)
	}
	for _, l := range sink.lines {
		if strings.Contains(l, "danger_tool") || strings.Contains(l, "after") {
			t.Fatalf("blocked content leaked into the forward: %q", l)
		}
	}
}

func TestScannerVerdictFinish(t *testing.T) {
	st, _, _ := scanWithInspector(t, &config.ToolPolicy{
		Mode:  "enforce",
		Rules: []config.ToolRule{{Scope: "*", Tools: []string{"secret*"}, Action: "deny"}},
	}, []string{"secret_tool"}, "finish")
	sink := &recSink{}
	st.feed([]byte(sseFrame(toolChunk(0, "c1", "secret_tool", ""))+"\n"), sink)
	if st.op != opFinish {
		t.Fatalf("op = %d, want opFinish", st.op)
	}
	if st.blockedReason != "deny" {
		t.Fatalf("reason = %q", st.blockedReason)
	}
}

func TestScannerVerdictStrip(t *testing.T) {
	st, _, _ := scanWithInspector(t, &config.ToolPolicy{
		Mode:  "enforce",
		Rules: []config.ToolRule{{Scope: "*", Tools: []string{"bad"}, Action: "deny"}},
	}, []string{"bad", "good"}, "strip")
	sink := &recSink{}
	// Index 0 blocked, index 1 allowed: the strip marks index 0 only.
	st.feed([]byte(sseFrame(toolChunk(0, "c1", "bad", ""))+"\n"), sink)
	st.feed([]byte(sseFrame(toolChunk(1, "c2", "good", ""))+"\n"), sink)
	if st.op != opStrip {
		t.Fatalf("op = %d, want opStrip", st.op)
	}
	if !st.stripped[0] || st.stripped[1] {
		t.Fatalf("stripped = %v, want {0}", st.stripped)
	}
	// The stream keeps flowing after a strip.
	st.feed([]byte(sseFrame(contentChunk("still going"))+"\n"), sink)
	if st.op != opStrip {
		t.Fatalf("op escalated after strip: %d", st.op)
	}
}

func TestScannerVerdictUnknownToolDefault(t *testing.T) {
	// No rules, no request tools: the unknown_tool default denies.
	st, in, _ := scanWithInspector(t, &config.ToolPolicy{Mode: "enforce"},
		nil, "abort")
	sink := &recSink{}
	st.feed([]byte(sseFrame(toolChunk(0, "c1", "mystery", ""))+"\n"), sink)
	if st.op != opAbort {
		t.Fatalf("op = %d, want opAbort", st.op)
	}
	if in.blockedReason != "unknown_tool" {
		t.Fatalf("reason = %q, want unknown_tool", in.blockedReason)
	}
}

func TestScannerNoInspectorNoAnalysis(t *testing.T) {
	st := newScan(t) // insp == nil
	sink := &recSink{}
	st.feed([]byte(sseFrame(toolChunk(0, "c1", "anything", ""))), sink)
	if st.op != opNone {
		t.Fatalf("op = %d without an inspector, want opNone", st.op)
	}
	// The data line and its empty separator both forward.
	if len(sink.lines) != 2 {
		t.Fatalf("lines must still forward: %q", sink.lines)
	}
}

// ---------------------------------------------------------------------------
// pools
// ---------------------------------------------------------------------------

func TestScanPoolReset(t *testing.T) {
	st := getStreamScan()
	st.feed([]byte("data: x\n\n"), &recSink{})
	putStreamScan(st)
	// A recycled state must come back clean.
	st2 := getStreamScan()
	if st2.insp != nil || st2.stripped != nil || st2.hold != nil && len(st2.hold) > 0 {
		t.Fatalf("pooled state not cleaned: insp %v stripped %v hold %q", st2.insp, st2.stripped, st2.hold)
	}
	st2.reset(nil, 0)
	putStreamScan(st2)
}

// ---------------------------------------------------------------------------
// low-level JSON scanners
// ---------------------------------------------------------------------------

func TestJSONScanHelpers(t *testing.T) {
	p := []byte(`{"key": "value with \"escape\"", "n": -42, "arr": [1,2,3]}`)
	// scanJSONString over the escaped string: the raw key and the index
	// just after its closing quote.
	raw, next, ok := scanJSONString(p, bytes.IndexByte(p, '"'))
	if !ok || string(raw) != `key` || p[next-1] != '"' {
		t.Fatalf("scanJSONString key = (%q, %d, %v)", raw, next, ok)
	}
	// scanJSONInt over the negative number.
	i := bytes.Index(p, []byte("-42"))
	n, _, ok := scanJSONInt(p, i)
	if !ok || n != -42 {
		t.Fatalf("scanJSONInt = (%d, %v)", n, ok)
	}
	// skipJSONObject over the whole object.
	if end := skipJSONObject(p, 0); end != len(p) {
		t.Fatalf("skipJSONObject end = %d, want %d", end, len(p))
	}
	// skipJSONArray over the inner array.
	ai := bytes.Index(p, []byte("[1,2,3]"))
	if end := skipJSONArray(p, ai); end != ai+len("[1,2,3]") {
		t.Fatalf("skipJSONArray end = %d", end)
	}
	// skipJSONValue over a string value: it lands just past the closing
	// quote, right before the comma that follows the value.
	si := bytes.Index(p, []byte(`"value with`))
	if end := skipJSONValue(p, si); end >= len(p) || p[end] != ',' {
		t.Fatalf("skipJSONValue end = %d, must land on the comma after the value", end)
	}
}
