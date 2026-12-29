// resolve.go — the §7.1 session-key chain (X-Session-Id → user field →
// prefix hash → ephemeral full-body hash, affinity off) and the §7.4
// agent-routing resolvers (header_class, header_tier, token_class,
// user_agent, in configured order). Only hashes are kept; message
// content never stays past the key computation.

package router

import (
	"crypto/sha256"
	"encoding/hex"
	"net/http"
	"strings"
	"unicode/utf8"

	"llm-hub/internal/config"
)

const (
	// sessionIDMaxBytes is the X-Session-Id truncation limit (§7.1
	// item 1: 128 bytes, UTF-8-safe).
	sessionIDMaxBytes = 128
	// prefixCapBytes caps the prefix-hash serialization (§7.1 item 3:
	// "at most 16 KiB") — the cap applies to the opener message.
	prefixCapBytes = 16 * 1024
)

// SessionKey computes the §7.1 chain: X-Session-Id (trim ASCII
// whitespace, 128-byte UTF-8-safe truncation, case preserved) → user
// field → prefix hash (SHA-256 of alias id + the first message of all
// messages except the last user message, role+text, 16 KiB cap —
// consecutive requests of one dialog share the opener) → ephemeral
// full-body hash; "off" when the alias sets affinity off. Only the
// hash leaves this function — never the raw value.
//
// The resolved agent class does NOT travel through this function: the
// proxy hands it to NoteResolvedClass after Resolve (the canonical
// class channel, §7.4).
func (r *Router) SessionKey(aliasID string, hdr http.Header, user string, msgs []DialogMessage) SessionKeyResult {
	cfg := r.cfg.Snapshot()
	if alias := findAlias(cfg, aliasID); alias != nil && alias.Session.Affinity == "off" {
		return SessionKeyResult{Off: true}
	}

	var result SessionKeyResult
	sid := normalizeSessionID(hdrValue(hdr, "X-Session-Id"))
	switch {
	case sid != "":
		result = SessionKeyResult{Key: hashKey("sid:" + sid)}
	case user != "":
		result = SessionKeyResult{Key: hashKey("user:" + user)}
	default:
		opener, hasPrefix := openerMessage(msgs)
		if hasPrefix {
			ser := serializeMessages([]DialogMessage{opener}, prefixCapBytes)
			result = SessionKeyResult{Key: hashKey("prefix:" + aliasID + "\x00" + ser)}
		} else {
			// No prefix (a single message): the key comes from the
			// full body; the session is ephemeral (§7.1 item 4).
			result = SessionKeyResult{
				Key:       hashKey("body:" + serializeMessages(msgs, 0)),
				Ephemeral: true,
			}
		}
	}
	return result
}

// Resolve applies the §7.4 resolvers in configured order: an explicit
// gateway/model or exact alias id wins (the target is never redirected);
// otherwise the first resolver that hits substitutes its tier alias.
// Returns the target and the resolved agent class ("" when none); never
// fails the request — unknown classes, tiers and agent names fall back
// silently to the requested model.
//
// An explicit model still gets its class resolved (for the journal and
// the session record): the resolvers run for the class, but only the
// tier substitution is blocked.
func (r *Router) Resolve(model string, hdr http.Header, user string, tokenClass string) (string, string) {
	cfg := r.cfg.Snapshot()
	if isExplicit(cfg, model) {
		return model, r.resolveClass(cfg, hdr, tokenClass)
	}
	for _, res := range cfg.AgentRouting.Resolvers {
		switch res {
		case "header_class":
			cls := strings.TrimSpace(hdrValue(hdr, "X-Hub-Agent-Class"))
			if cls == "" {
				continue
			}
			if tier, ok := cfg.AgentRouting.ClassDefaultAlias[cls]; ok && findAlias(cfg, tier) != nil {
				return tier, cls
			}
			// Unknown class: silent fallback, try the next resolver.
		case "header_tier":
			tier := strings.TrimSpace(hdrValue(hdr, "X-Hub-Tier"))
			if tier != "" && findAlias(cfg, tier) != nil {
				return tier, ""
			}
		case "token_class":
			if tokenClass == "" {
				continue
			}
			if tier, ok := cfg.AgentRouting.ClassDefaultAlias[tokenClass]; ok && findAlias(cfg, tier) != nil {
				return tier, tokenClass
			}
		case "user_agent":
			if user == "" {
				continue
			}
			if tier, ok := cfg.AgentRouting.AgentRegistry[user]; ok && findAlias(cfg, tier) != nil {
				return tier, ""
			}
		}
	}
	return model, ""
}

// resolveClass resolves the agent class without substituting the target
// (header_class, then token_class, in configured order); "" when no
// resolver hits.
func (r *Router) resolveClass(cfg *config.Config, hdr http.Header, tokenClass string) string {
	for _, res := range cfg.AgentRouting.Resolvers {
		switch res {
		case "header_class":
			if cls := strings.TrimSpace(hdrValue(hdr, "X-Hub-Agent-Class")); cls != "" {
				if _, ok := cfg.AgentRouting.ClassDefaultAlias[cls]; ok {
					return cls
				}
			}
		case "token_class":
			if tokenClass != "" {
				if _, ok := cfg.AgentRouting.ClassDefaultAlias[tokenClass]; ok {
					return tokenClass
				}
			}
		}
	}
	return ""
}

// isExplicit reports whether the model is a deliberate client choice
// (§7.4): an exact alias id or a "gateway/model" with a known gateway.
func isExplicit(cfg *config.Config, model string) bool {
	if model == "" {
		return false
	}
	if findAlias(cfg, model) != nil {
		return true
	}
	gwID, _, ok := splitVariant(model)
	return ok && findGateway(cfg, gwID) != nil
}

// normalizeSessionID applies the §7.1 item-1 normalization: trim ASCII
// whitespace, then truncate to 128 bytes without splitting a UTF-8
// sequence. Case is preserved.
func normalizeSessionID(s string) string {
	s = strings.Trim(s, " \t\n\v\f\r") // ASCII whitespace only
	return truncateUTF8(s, sessionIDMaxBytes)
}

// truncateUTF8 truncates s to at most n bytes without splitting a UTF-8
// sequence: a trailing partial rune is dropped whole.
func truncateUTF8(s string, n int) string {
	if len(s) <= n {
		return s
	}
	s = s[:n]
	for len(s) > 0 {
		r, size := utf8.DecodeLastRuneInString(s)
		if r != utf8.RuneError || size > 1 {
			break // the trailing rune is complete
		}
		s = s[:len(s)-1]
	}
	return s
}

// serializeMessages serializes the messages for the key hash: each
// message contributes role\x1F text\x1E (unambiguous separators; the
// exact format is internal to the key chain). capBytes > 0 caps the
// total output at capBytes bytes (UTF-8-safe); 0 means no cap.
func serializeMessages(msgs []DialogMessage, capBytes int) string {
	var b strings.Builder
	for _, m := range msgs {
		b.WriteString(m.Role)
		b.WriteByte(0x1F)
		b.WriteString(m.Text)
		b.WriteByte(0x1E)
		if capBytes > 0 && b.Len() >= capBytes {
			break
		}
	}
	s := b.String()
	if capBytes > 0 && len(s) > capBytes {
		s = truncateUTF8(s, capBytes)
	}
	return s
}

// openerMessage returns the first message of the set of all messages
// except the last user message (§7.1 item 3). Hashing only the opener
// keeps the digest stable across dialog turns: a growing history never
// changes it, so consecutive requests of one dialog derive the same
// key. hasPrefix is false when the set is empty (no prefix — a single
// message): the caller then uses the ephemeral full-body key. When the
// dialog holds no user message at all, nothing is excluded (defensive
// edge; valid chat requests always end with the user message).
func openerMessage(msgs []DialogMessage) (opener DialogMessage, hasPrefix bool) {
	if len(msgs) == 0 {
		return DialogMessage{}, false
	}
	last := -1
	for i := len(msgs) - 1; i >= 0; i-- {
		if msgs[i].Role == "user" {
			last = i
			break
		}
	}
	switch {
	case last < 0:
		return msgs[0], true // no user message: nothing excluded
	case last > 0:
		return msgs[0], true // the set starts at the first message
	case len(msgs) > 1:
		return msgs[1], true // the first message is the excluded one
	default:
		return DialogMessage{}, false // a single user message: no prefix
	}
}

// hashKey returns the hex SHA-256 of the input — the session-key form
// (§7.1: only the hash is stored).
func hashKey(s string) string {
	sum := sha256.Sum256([]byte(s))
	return hex.EncodeToString(sum[:])
}

// hdrValue returns the first header value ("" when absent).
func hdrValue(hdr http.Header, name string) string {
	if hdr == nil {
		return ""
	}
	return hdr.Get(name)
}
