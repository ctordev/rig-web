// scanner.go — the incremental line-oriented SSE scanner of §6.5 and
// §17.7 step 3. The hot path feeds upstream chunks to feed(); the
// scanner splits SSE lines, holds the trailing partial line, and walks
// each data payload with an index-based JSON walk that extracts ONLY
// the tracked fields — tool_calls (id, name, arguments across chunks),
// usage and finish_reason. There is NO full unmarshal on the hot path
// and no per-chunk allocation in the steady state (the walk is
// allocation-free; the only growth points are the hold buffer and the
// argument buffers, both amortized).
//
// The same state also carries the request-side extraction inputs: the
// prompt character count feeds the token estimate when the gateway
// sends no usage.

package proxy

import (
	"bytes"
)

// streamOp is the stream-level action a tool-policy verdict requested.
type streamOp int

const (
	opNone   streamOp = iota
	opStrip           // drop the stripped tool-call indices from the stream
	opFinish          // end the stream with finish_reason: stop + a note
	opAbort           // break the stream with a clear error
)

// lineSink receives the complete SSE lines (including the trailing
// '\n') of the forwarded stream, plus the final partial tail.
type lineSink interface {
	writeLine(line []byte)
	writeTail(b []byte)
}

// toolSlot is the assembly slot of one tool call (§6.4): the arguments
// arrive across chunks and are concatenated raw (the fragments are
// valid JSON-string fragments, so the assembled bytes stay a valid
// JSON string body).
type toolSlot struct {
	index int
	id    string
	name  string
	args  []byte
}

// streamScan is the per-request scan state of one response stream.
// Pooled (scanPool): reset before use, released when the stream ends.
type streamScan struct {
	insp        *inspector // nil: tool policy off (no analysis)
	promptChars int64      // request text size (the prompt estimate base)

	// hold carries the trailing partial line between chunks; line is
	// the scratch for a hold+chunk combined line.
	hold []byte
	line []byte

	// metrics
	gotFirst         bool
	finishReason     string
	hasUsage         bool
	promptTokens     int64
	completionTokens int64
	cachedTokens     int64
	contentChars     int64 // streamed content characters (estimate base)
	argsChars        int64 // streamed tool-argument characters (estimate base)
	reasoningChars   int64 // streamed reasoning characters (estimate base)
	done             bool  // the [DONE] marker was seen

	// tool-call assembly
	slots   []*toolSlot
	curSlot *toolSlot

	// verdict state
	op            streamOp
	stripped      map[int]bool // stripped tool-call indices (strip action)
	blockedTool   string       // the tool of the first blocked call
	blockedRule   string       // its rule ("" for limit/unknown blocks)
	blockedReason string       // its reason
}

// reset prepares a pooled state for a new stream.
func (st *streamScan) reset(insp *inspector, promptChars int64) {
	st.insp = insp
	st.promptChars = promptChars
	st.hold = st.hold[:0]
	st.line = st.line[:0]
	st.gotFirst = false
	st.finishReason = ""
	st.hasUsage = false
	st.promptTokens = 0
	st.completionTokens = 0
	st.cachedTokens = 0
	st.contentChars = 0
	st.argsChars = 0
	st.reasoningChars = 0
	st.done = false
	// The tool-call slots are kept for reuse across pooled streams:
	// each one is cleared and marked free (index -1), so a new stream
	// claims them without allocating (the steady state of §6.5).
	for i := range st.slots {
		s := st.slots[i]
		s.id = ""
		s.name = ""
		s.args = s.args[:0]
		s.index = -1
	}
	st.curSlot = nil
	st.op = opNone
	st.stripped = nil
	st.blockedTool = ""
	st.blockedRule = ""
	st.blockedReason = ""
}

// feed consumes one upstream chunk: it splits the lines (holding the
// trailing partial line), scans every complete line for the tracked
// fields and passes it to the sink. A verdict that aborts or finishes
// the stream stops the scan of the remaining lines of the chunk.
func (st *streamScan) feed(chunk []byte, sink lineSink) {
	if st.op == opAbort || st.op == opFinish {
		return // the stream was already killed by a verdict
	}
	if len(st.hold) > 0 {
		idx := bytes.IndexByte(chunk, '\n')
		if idx < 0 {
			st.hold = append(st.hold, chunk...)
			return
		}
		st.line = append(st.line[:0], st.hold...)
		st.line = append(st.line, chunk[:idx+1]...)
		st.processLine(st.line, sink)
		chunk = chunk[idx+1:]
		st.hold = st.hold[:0]
		if st.op == opAbort || st.op == opFinish {
			return
		}
	}
	start := 0
	for i := 0; i < len(chunk); i++ {
		if chunk[i] != '\n' {
			continue
		}
		st.processLine(chunk[start:i+1], sink)
		start = i + 1
		if st.op == opAbort || st.op == opFinish {
			st.hold = st.hold[:0]
			return
		}
	}
	if start < len(chunk) {
		st.hold = append(st.hold[:0], chunk[start:]...)
	}
}

// flushTail writes the held partial tail as-is at the end of the stream
// (byte equality with the upstream bytes).
func (st *streamScan) flushTail(sink lineSink) {
	if len(st.hold) > 0 {
		sink.writeTail(st.hold)
		st.hold = st.hold[:0]
	}
}

// processLine forwards one complete SSE line (with its terminator)
// after scanning it. A line that carries a killing verdict is not
// forwarded: the verdict replaces the stream tail.
func (st *streamScan) processLine(line []byte, sink lineSink) {
	if payload, ok := ssePayload(line); ok {
		if bytes.Equal(payload, doneMarker) {
			st.done = true
			sink.writeLine(line)
			return
		}
		st.scanPayload(payload)
	}
	if st.op == opAbort || st.op == opFinish {
		return
	}
	sink.writeLine(line)
}

// ssePayload returns the payload of one SSE data line (the line without
// its terminators); ok is false for comments, other SSE fields and
// empty lines.
func ssePayload(line []byte) (payload []byte, ok bool) {
	if len(line) > 0 && line[len(line)-1] == '\n' {
		line = line[:len(line)-1]
	}
	if len(line) > 0 && line[len(line)-1] == '\r' {
		line = line[:len(line)-1]
	}
	if len(line) == 0 || line[0] == ':' {
		return nil, false
	}
	if !bytes.HasPrefix(line, dataPrefix) {
		return nil, false
	}
	payload = line[len(dataPrefix):]
	if len(payload) > 0 && payload[0] == ' ' {
		payload = payload[1:]
	}
	return payload, true
}

// setOp escalates the stream operation: abort wins over everything,
// finish wins over strip.
func (st *streamScan) setOp(op streamOp) {
	switch op {
	case opAbort:
		st.op = opAbort
	case opFinish:
		if st.op != opAbort {
			st.op = opFinish
		}
	case opStrip:
		if st.op != opAbort && st.op != opFinish {
			st.op = opStrip
		}
	}
}

// addStripped marks one tool-call index for removal from the stream.
func (st *streamScan) addStripped(index int) {
	if st.stripped == nil {
		st.stripped = make(map[int]bool)
	}
	st.stripped[index] = true
}

// noteToolName runs the inspector verdict for one assembled tool name
// and applies the on_blocked behavior to the stream state.
func (st *streamScan) noteToolName(slot *toolSlot) {
	if st.insp == nil {
		return
	}
	verdict := st.insp.observe(slot.name)
	if verdict.Action != "deny" {
		return
	}
	st.blockedTool = slot.name
	st.blockedRule = verdict.Rule
	st.blockedReason = verdict.Reason
	switch st.insp.onBlocked {
	case "finish":
		st.setOp(opFinish)
	case "strip":
		st.addStripped(slot.index)
		st.setOp(opStrip)
	default: // "abort" is the §6.4 default
		st.setOp(opAbort)
	}
}

// slotFor returns the assembly slot of one tool-call index, claiming a
// freed slot or creating one on first sight.
func (st *streamScan) slotFor(index int) *toolSlot {
	if index < 0 {
		index = 0 // a malformed negative index cannot collide with the free marker
	}
	for _, s := range st.slots {
		if s.index == index {
			st.curSlot = s
			return s
		}
	}
	for _, s := range st.slots {
		if s.index < 0 { // reuse a slot freed by an earlier stream
			s.index = index
			st.curSlot = s
			return s
		}
	}
	s := &toolSlot{index: index}
	st.slots = append(st.slots, s)
	st.curSlot = s
	return s
}

// completionTokenCount returns the completion token count: the upstream
// usage when present, else the chunk estimate (content + arguments
// characters / 4) with the estimated flag set.
func (st *streamScan) completionTokenCount() (tokens int64, estimated bool) {
	if st.hasUsage {
		return st.completionTokens, false
	}
	return (st.contentChars + st.argsChars) / 4, true
}

// promptTokenCount returns the prompt token count: the upstream usage
// when present, else the estimate from the request text size.
func (st *streamScan) promptTokenCount() (tokens int64, estimated bool) {
	if st.hasUsage {
		return st.promptTokens, false
	}
	return st.promptChars / 4, true
}

// scanPayload walks one SSE data payload and extracts the tracked
// fields: choices[].delta|message.tool_calls, choices[].finish_reason
// and usage. Index-based recursive walk — no unmarshal, no allocation
// in the steady state.
func (st *streamScan) scanPayload(p []byte) {
	i := skipWS(p, 0)
	if i >= len(p) || p[i] != '{' {
		return
	}
	st.walkTopObject(p, i+1)
}

// walkTopObject walks one top-level JSON object (p[i] is just after
// '{'), dispatching the tracked keys.
func (st *streamScan) walkTopObject(p []byte, i int) {
	for {
		i = skipWS(p, i)
		if i >= len(p) {
			return
		}
		switch p[i] {
		case '}':
			return
		case ',':
			i++
			continue
		}
		if p[i] != '"' {
			i++ // defensive: skip an unexpected byte
			continue
		}
		key, next, ok := scanJSONString(p, i)
		if !ok {
			return
		}
		i = skipWS(p, next)
		if i >= len(p) || p[i] != ':' {
			i = next
			continue
		}
		i = skipWS(p, i+1)
		switch {
		case bytes.Equal(key, keyChoices):
			i = st.walkChoicesArray(p, i)
		case bytes.Equal(key, keyUsage):
			i = st.walkUsage(p, i)
		default:
			i = skipJSONValue(p, i)
		}
	}
}

// walkChoicesArray walks the choices array of one chunk.
func (st *streamScan) walkChoicesArray(p []byte, i int) int {
	if i >= len(p) || p[i] != '[' {
		return skipJSONValue(p, i)
	}
	i++
	for {
		i = skipWS(p, i)
		if i >= len(p) {
			return i
		}
		switch p[i] {
		case ']':
			return i + 1
		case ',':
			i++
			continue
		case '{':
			i = st.walkChoice(p, i)
		default:
			i = skipValueAdv(p, i)
		}
	}
}

// walkChoice walks one choice object: the delta/message content and the
// finish_reason.
func (st *streamScan) walkChoice(p []byte, i int) int {
	i++ // '{'
	for {
		i = skipWS(p, i)
		if i >= len(p) {
			return i
		}
		switch p[i] {
		case '}':
			return i + 1
		case ',':
			i++
			continue
		}
		if p[i] != '"' {
			i++
			continue
		}
		key, next, ok := scanJSONString(p, i)
		if !ok {
			return i + 1
		}
		i = skipWS(p, next)
		if i >= len(p) || p[i] != ':' {
			i = next
			continue
		}
		i = skipWS(p, i+1)
		switch {
		case bytes.Equal(key, keyDelta), bytes.Equal(key, keyMessage):
			i = st.walkMessage(p, i)
		case bytes.Equal(key, keyFinishReason):
			if raw, next2, ok2 := scanJSONString(p, i); ok2 {
				st.finishReason = string(raw)
				i = next2
			} else {
				i = skipJSONValue(p, i)
			}
		default:
			i = skipJSONValue(p, i)
		}
	}
}

// walkMessage walks one delta (or non-stream message) object: the
// tool-call deltas and the content length (the estimate base).
func (st *streamScan) walkMessage(p []byte, i int) int {
	if i >= len(p) || p[i] != '{' {
		return skipJSONValue(p, i)
	}
	i++
	for {
		i = skipWS(p, i)
		if i >= len(p) {
			return i
		}
		switch p[i] {
		case '}':
			return i + 1
		case ',':
			i++
			continue
		}
		if p[i] != '"' {
			i++
			continue
		}
		key, next, ok := scanJSONString(p, i)
		if !ok {
			return i + 1
		}
		i = skipWS(p, next)
		if i >= len(p) || p[i] != ':' {
			i = next
			continue
		}
		i = skipWS(p, i+1)
		switch {
		case bytes.Equal(key, keyToolCalls):
			i = st.walkToolCalls(p, i)
		case bytes.Equal(key, keyContent):
			if raw, next2, ok2 := scanJSONString(p, i); ok2 {
				st.contentChars += int64(len(raw))
				i = next2
			} else {
				i = skipJSONValue(p, i)
			}
		case bytes.Equal(key, keyReasoningContent) || bytes.Equal(key, keyReasoning):
			// OpenCode's compatibility layer uses reasoning_content;
			// other OpenAI-compatible servers use reasoning. Both carry
			// generated reasoning text counted by the engine's
			// completion_tokens, so both belong in the estimate base.
			if raw, next2, ok2 := scanJSONString(p, i); ok2 {
				st.reasoningChars += int64(len(raw))
				i = next2
			} else {
				i = skipJSONValue(p, i)
			}
		default:
			i = skipJSONValue(p, i)
		}
	}
}

// walkToolCalls walks the tool_calls delta array of one message.
func (st *streamScan) walkToolCalls(p []byte, i int) int {
	if i >= len(p) || p[i] != '[' {
		return skipJSONValue(p, i)
	}
	i++
	for {
		i = skipWS(p, i)
		if i >= len(p) {
			return i
		}
		switch p[i] {
		case ']':
			return i + 1
		case ',':
			i++
			continue
		case '{':
			i = st.walkToolCallDelta(p, i)
		default:
			i = skipJSONValue(p, i)
		}
	}
}

// walkToolCallDelta walks one tool-call delta object: index, id and
// the function (name completes the assembly and runs the verdict;
// arguments concatenate across chunks). The key order is NOT assumed
// (a key-sorted gateway serializes "function" before "index"): the
// index is located first so every fragment lands on the right slot.
func (st *streamScan) walkToolCallDelta(p []byte, i int) int {
	i++ // '{'
	if end := skipJSONObject(p, i-1); end > i-1 {
		if idx, found := toolCallElementIndex(p, i-1, end); found {
			st.slotFor(idx) // a truncated delta without an index claims nothing
		}
	}
	for {
		i = skipWS(p, i)
		if i >= len(p) {
			return i
		}
		switch p[i] {
		case '}':
			return i + 1
		case ',':
			i++
			continue
		}
		if p[i] != '"' {
			i++
			continue
		}
		key, next, ok := scanJSONString(p, i)
		if !ok {
			return i + 1
		}
		i = skipWS(p, next)
		if i >= len(p) || p[i] != ':' {
			i = next
			continue
		}
		i = skipWS(p, i+1)
		switch {
		case bytes.Equal(key, keyIndex):
			if n, next2, ok2 := scanJSONInt(p, i); ok2 {
				st.slotFor(int(n))
				i = next2
			} else {
				i = skipJSONValue(p, i)
			}
		case bytes.Equal(key, keyID):
			if raw, next2, ok2 := scanJSONString(p, i); ok2 {
				if st.curSlot == nil {
					st.slotFor(0)
				}
				if st.curSlot.id == "" && len(raw) > 0 {
					st.curSlot.id = string(raw)
				}
				i = next2
			} else {
				i = skipJSONValue(p, i)
			}
		case bytes.Equal(key, keyFunction):
			i = st.walkFunction(p, i)
		default:
			i = skipJSONValue(p, i)
		}
	}
}

// walkFunction walks the function object of one tool-call delta.
func (st *streamScan) walkFunction(p []byte, i int) int {
	if i >= len(p) || p[i] != '{' {
		return skipJSONValue(p, i)
	}
	i++
	for {
		i = skipWS(p, i)
		if i >= len(p) {
			return i
		}
		switch p[i] {
		case '}':
			return i + 1
		case ',':
			i++
			continue
		}
		if p[i] != '"' {
			i++
			continue
		}
		key, next, ok := scanJSONString(p, i)
		if !ok {
			return i + 1
		}
		i = skipWS(p, next)
		if i >= len(p) || p[i] != ':' {
			i = next
			continue
		}
		i = skipWS(p, i+1)
		switch {
		case bytes.Equal(key, keyName):
			if raw, next2, ok2 := scanJSONString(p, i); ok2 {
				if st.curSlot == nil {
					st.slotFor(0)
				}
				if st.curSlot.name == "" && len(raw) > 0 {
					st.curSlot.name = string(raw)
					st.noteToolName(st.curSlot)
				}
				i = next2
			} else {
				i = skipJSONValue(p, i)
			}
		case bytes.Equal(key, keyArguments):
			if raw, next2, ok2 := scanJSONString(p, i); ok2 {
				if st.curSlot == nil {
					st.slotFor(0)
				}
				if len(raw) > 0 {
					st.curSlot.args = append(st.curSlot.args, raw...)
					st.argsChars += int64(len(raw))
				}
				i = next2
			} else {
				i = skipJSONValue(p, i)
			}
		default:
			i = skipJSONValue(p, i)
		}
	}
}

// walkUsage walks one usage object (top level or inside a chunk).
// hasUsage is set only when a token count actually parsed: a truncated
// or empty usage object must not mask the estimate path.
func (st *streamScan) walkUsage(p []byte, i int) int {
	if i >= len(p) || p[i] != '{' {
		return skipJSONValue(p, i)
	}
	i++
	for {
		i = skipWS(p, i)
		if i >= len(p) {
			return i
		}
		switch p[i] {
		case '}':
			return i + 1
		case ',':
			i++
			continue
		}
		if p[i] != '"' {
			i++
			continue
		}
		key, next, ok := scanJSONString(p, i)
		if !ok {
			return i + 1
		}
		i = skipWS(p, next)
		if i >= len(p) || p[i] != ':' {
			i = next
			continue
		}
		i = skipWS(p, i+1)
		switch {
		case bytes.Equal(key, keyPromptTokens):
			if n, next2, ok2 := scanJSONInt(p, i); ok2 {
				st.promptTokens = n
				st.hasUsage = true
				i = next2
			} else {
				i = skipJSONValue(p, i)
			}
		case bytes.Equal(key, keyCompletionTokens):
			if n, next2, ok2 := scanJSONInt(p, i); ok2 {
				st.completionTokens = n
				st.hasUsage = true
				i = next2
			} else {
				i = skipJSONValue(p, i)
			}
		case bytes.Equal(key, keyPromptTokensDetails):
			i = st.walkUsageDetails(p, i)
		default:
			i = skipJSONValue(p, i)
		}
	}
}

// walkUsageDetails walks the prompt_tokens_details object (the cached
// token count).
func (st *streamScan) walkUsageDetails(p []byte, i int) int {
	if i >= len(p) || p[i] != '{' {
		return skipJSONValue(p, i)
	}
	i++
	for {
		i = skipWS(p, i)
		if i >= len(p) {
			return i
		}
		switch p[i] {
		case '}':
			return i + 1
		case ',':
			i++
			continue
		}
		if p[i] != '"' {
			i++
			continue
		}
		key, next, ok := scanJSONString(p, i)
		if !ok {
			return i + 1
		}
		i = skipWS(p, next)
		if i >= len(p) || p[i] != ':' {
			i = next
			continue
		}
		i = skipWS(p, i+1)
		if bytes.Equal(key, keyCachedTokens) {
			if n, next2, ok2 := scanJSONInt(p, i); ok2 {
				st.cachedTokens = n
				i = next2
				continue
			}
		}
		i = skipValueAdv(p, i)
	}
}

// skipWS advances past JSON whitespace.
func skipWS(p []byte, i int) int {
	for i < len(p) {
		switch p[i] {
		case ' ', '\t', '\r', '\n':
			i++
		default:
			return i
		}
	}
	return i
}

// scanJSONString scans the JSON string starting at p[i] (which must be
// '"') and returns the raw bytes between the quotes (escapes are NOT
// unescaped — the raw fragments stay valid JSON) and the index just
// after the closing quote.
func scanJSONString(p []byte, i int) (raw []byte, next int, ok bool) {
	if i >= len(p) || p[i] != '"' {
		return nil, i, false
	}
	j := i + 1
	for j < len(p) {
		switch p[j] {
		case '\\':
			j += 2
		case '"':
			return p[i+1 : j], j + 1, true
		default:
			j++
		}
	}
	return nil, i, false // unterminated — defensive
}

// scanJSONInt scans a JSON integer at p[i].
func scanJSONInt(p []byte, i int) (n int64, next int, ok bool) {
	j := i
	neg := false
	if j < len(p) && p[j] == '-' {
		neg = true
		j++
	}
	digits := false
	for j < len(p) && p[j] >= '0' && p[j] <= '9' {
		n = n*10 + int64(p[j]-'0')
		j++
		digits = true
	}
	if !digits {
		return 0, i, false
	}
	if neg {
		return -n, j, true
	}
	return n, j, true
}

// skipJSONValue skips one JSON value starting at p[i].
func skipJSONValue(p []byte, i int) int {
	if i >= len(p) {
		return i
	}
	switch p[i] {
	case '"':
		_, next, ok := scanJSONString(p, i)
		if !ok {
			return len(p)
		}
		return next
	case '{':
		return skipJSONObject(p, i)
	case '[':
		return skipJSONArray(p, i)
	default:
		// number / true / false / null: up to the next structural byte
		j := i
		for j < len(p) && p[j] != ',' && p[j] != '}' && p[j] != ']' {
			j++
		}
		return j
	}
}

// skipValueAdv skips one JSON value and guarantees progress: the walk
// helpers run over untrusted upstream bytes, so a malformed byte must
// never stall the scan (§6.5 robustness).
func skipValueAdv(p []byte, i int) int {
	next := skipJSONValue(p, i)
	if next <= i {
		return i + 1
	}
	return next
}

// skipJSONObject skips one JSON object (p[i] must be '{') and returns
// the index just after its closing '}'.
func skipJSONObject(p []byte, i int) int {
	i++ // '{'
	for {
		i = skipWS(p, i)
		if i >= len(p) {
			return i
		}
		switch p[i] {
		case '}':
			return i + 1
		case ',':
			i++
			continue
		case '"':
			_, next, ok := scanJSONString(p, i)
			if !ok {
				return len(p)
			}
			i = skipWS(p, next)
			if i < len(p) && p[i] == ':' {
				i = skipWS(p, i+1)
				i = skipJSONValue(p, i)
			}
		default:
			i = skipValueAdv(p, i)
		}
	}
}

// skipJSONArray skips one JSON array (p[i] must be '[') and returns the
// index just after its closing ']'.
func skipJSONArray(p []byte, i int) int {
	i++ // '['
	for {
		i = skipWS(p, i)
		if i >= len(p) {
			return i
		}
		switch p[i] {
		case ']':
			return i + 1
		case ',':
			i++
			continue
		default:
			i = skipValueAdv(p, i)
		}
	}
}

// Wire-format markers and keys of the tracked fields (package-level so
// the byte comparisons never convert a constant to []byte on the hot
// path).
var (
	dataPrefix             = []byte("data:")
	doneMarker             = []byte("[DONE]")
	markerToolCalls        = []byte(`"tool_calls"`)
	keyChoices             = []byte("choices")
	keyUsage               = []byte("usage")
	keyDelta               = []byte("delta")
	keyMessage             = []byte("message")
	keyFinishReason        = []byte("finish_reason")
	keyContent             = []byte("content")
	keyReasoningContent    = []byte("reasoning_content")
	keyReasoning           = []byte("reasoning")
	keyToolCalls           = []byte("tool_calls")
	keyIndex               = []byte("index")
	keyID                  = []byte("id")
	keyFunction            = []byte("function")
	keyName                = []byte("name")
	keyArguments           = []byte("arguments")
	keyPromptTokens        = []byte("prompt_tokens")
	keyCompletionTokens    = []byte("completion_tokens")
	keyPromptTokensDetails = []byte("prompt_tokens_details")
	keyCachedTokens        = []byte("cached_tokens")
)
