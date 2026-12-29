// resolve_test.go — the §7.1 session-key chain (order, normalization:
// trim, 128-byte UTF-8-safe truncation, case preserved; the 16 KiB
// prefix cap; the ephemeral rule; affinity off) and the §7.4 resolvers
// (configured order, explicit model wins, silent fallback).

package router

import (
	"net/http"
	"strings"
	"testing"

	"llm-hub/internal/config"
)

// routingCfg builds a config with the aliases and class map used by
// the resolver tests. A nil resolvers list means the §5.2 default.
func routingCfg(resolvers []string) *config.Config {
	cfg := testCfg([]config.Gateway{testGateway("gateway-a")},
		testAlias("smart", "priority", "gateway-a/m1"),
		testAlias("balanced", "priority", "gateway-a/m1"),
		testAlias("fast", "priority", "gateway-a/m1"))
	if resolvers == nil {
		resolvers = []string{"header_class", "header_tier", "token_class", "user_agent"}
	}
	cfg.AgentRouting.Resolvers = resolvers
	cfg.AgentRouting.ClassDefaultAlias = map[string]string{
		"scout":   "smart",
		"builder": "balanced",
	}
	cfg.AgentRouting.AgentRegistry = map[string]string{
		"agent-x": "fast",
	}
	return cfg
}

func TestSessionKeyChainOrder(t *testing.T) {
	r, _, _, _ := newTestRouter(t, routingCfg(nil))
	msgs := []DialogMessage{
		{Role: "system", Text: "s"},
		{Role: "user", Text: "q1"},
	}

	hdr := http.Header{}
	hdr.Set("X-Session-Id", "abc")

	// 1. The header wins over everything.
	k := r.SessionKey("smart", hdr, "user-field", msgs)
	if want := hashKey("sid:abc"); k.Key != want || k.Ephemeral || k.Off {
		t.Fatalf("header key = %+v, want hash of sid:abc", k)
	}

	// 2. The user field when the header is absent.
	k = r.SessionKey("smart", http.Header{}, "user-field", msgs)
	if want := hashKey("user:user-field"); k.Key != want {
		t.Fatalf("user key = %+v, want hash of user:user-field", k)
	}

	// 3. The prefix hash: alias id + the first message of all messages
	//    except the last user message (here: just the system message,
	//    which is the opener).
	prefix := serializeMessages([]DialogMessage{{Role: "system", Text: "s"}}, prefixCapBytes)
	k = r.SessionKey("smart", http.Header{}, "", msgs)
	if want := hashKey("prefix:smart\x00" + prefix); k.Key != want {
		t.Fatalf("prefix key = %+v, want hash of the prefix serialization", k)
	}
	if k.Ephemeral {
		t.Fatal("prefix key must not be ephemeral")
	}

	// 4. No prefix (a single message): the ephemeral full-body hash.
	k = r.SessionKey("smart", http.Header{}, "", []DialogMessage{{Role: "user", Text: "q"}})
	body := serializeMessages([]DialogMessage{{Role: "user", Text: "q"}}, 0)
	if !k.Ephemeral || k.Key != hashKey("body:"+body) {
		t.Fatalf("ephemeral key = %+v, want hash of the full body", k)
	}

	// 5. Affinity off: no key at all.
	cfg := routingCfg(nil)
	off := testAlias("offish", "priority", "gateway-a/m1")
	off.Session.Affinity = "off"
	cfg.Aliases = append(cfg.Aliases, off)
	r2, _, _, _ := newTestRouter(t, cfg)
	k = r2.SessionKey("offish", hdr, "user-field", msgs)
	if !k.Off || k.Key != "" {
		t.Fatalf("affinity off key = %+v, want Off with no key", k)
	}
}

func TestSessionKeyHeaderNormalization(t *testing.T) {
	r, _, _, _ := newTestRouter(t, routingCfg(nil))
	key := func(sid string) string {
		hdr := http.Header{}
		hdr.Set("X-Session-Id", sid)
		return r.SessionKey("smart", hdr, "", nil).Key
	}

	// ASCII whitespace is trimmed.
	if key("  abc\t\r\n ") != key("abc") {
		t.Fatal("trim: normalized values must share the key")
	}
	// Case is preserved.
	if key("Abc") == key("abc") {
		t.Fatal("case must be preserved")
	}
	// A whitespace-only header falls through the chain (no user, no
	// messages → the ephemeral full-body key of nothing).
	hdr := http.Header{}
	hdr.Set("X-Session-Id", "   \t ")
	k := r.SessionKey("smart", hdr, "", nil)
	if !k.Ephemeral {
		t.Fatal("whitespace-only header must fall through the chain")
	}

	// Truncation to 128 bytes.
	long := strings.Repeat("a", 200)
	if key(long) != key(strings.Repeat("a", 128)) {
		t.Fatal("values sharing the first 128 bytes must share the key")
	}
	if key(long) == key(strings.Repeat("a", 127)) {
		t.Fatal("128 vs 127 bytes must differ")
	}

	// UTF-8-safe truncation: a rune split by the boundary is dropped
	// whole, never half-kept.
	split := strings.Repeat("a", 127) + "é" // 129 bytes; é split at 128
	if key(split) != key(strings.Repeat("a", 127)) {
		t.Fatal("a split UTF-8 sequence must be dropped whole")
	}
	fits := strings.Repeat("a", 126) + "é" // exactly 128 bytes
	if key(fits) == key(strings.Repeat("a", 127)) {
		t.Fatal("a complete 128-byte rune must be kept")
	}
	if key(fits) != key(fits) {
		t.Fatal("the key must be stable")
	}

	// Multi-byte runes: 40 emoji = 160 bytes → 32 emoji fit in 128.
	emoji := strings.Repeat("\U0001F600", 40)
	if key(emoji) != key(strings.Repeat("\U0001F600", 32)) {
		t.Fatal("emoji truncation must respect rune boundaries")
	}
}

func TestSessionKeyPrefix16KiBCap(t *testing.T) {
	r, _, _, _ := newTestRouter(t, routingCfg(nil))

	// The serialization of the opener is capped at 16 KiB: content
	// beyond the cap cannot change the key.
	text1 := strings.Repeat("x", 20000)
	text2 := strings.Repeat("x", 19000) + strings.Repeat("y", 1000)
	msgs1 := []DialogMessage{{Role: "system", Text: text1}, {Role: "user", Text: "q"}}
	msgs2 := []DialogMessage{{Role: "system", Text: text2}, {Role: "user", Text: "q"}}

	k1 := r.SessionKey("smart", http.Header{}, "", msgs1)
	k2 := r.SessionKey("smart", http.Header{}, "", msgs2)
	if k1.Key != k2.Key {
		t.Fatal("opener content beyond the 16 KiB cap must not change the key")
	}

	// Early content does change it.
	text3 := "z" + strings.Repeat("x", 19999)
	msgs3 := []DialogMessage{{Role: "system", Text: text3}, {Role: "user", Text: "q"}}
	k3 := r.SessionKey("smart", http.Header{}, "", msgs3)
	if k3.Key == k1.Key {
		t.Fatal("early opener content must change the key")
	}

	// The cap applies to the first message of the prefix set: history
	// growing behind a capped opener never changes the key.
	msgs4 := []DialogMessage{
		{Role: "system", Text: text1}, {Role: "user", Text: "q"},
		{Role: "assistant", Text: "a"}, {Role: "user", Text: "q2"},
	}
	k4 := r.SessionKey("smart", http.Header{}, "", msgs4)
	if k4.Key != k1.Key {
		t.Fatal("growing history behind a capped opener must not change the key")
	}
}

// TestSessionKeyPrefixStability asserts the §7.1 opener recipe: two
// consecutive turns of a growing dialog derive the SAME prefix key
// (the digest covers the opener only, never the growing history).
func TestSessionKeyPrefixStability(t *testing.T) {
	r, _, _, _ := newTestRouter(t, routingCfg(nil))

	// Turn 1: [system, user q1, assistant a1, user q2] — the prefix set
	// is [system, user q1, assistant a1], the opener is the system
	// message.
	turn1 := []DialogMessage{
		{Role: "system", Text: "s"},
		{Role: "user", Text: "q1"},
		{Role: "assistant", Text: "a1"},
		{Role: "user", Text: "q2"},
	}
	// Turn 2: the dialog grew — [.., assistant a2, user q3] appended.
	turn2 := []DialogMessage{
		{Role: "system", Text: "s"},
		{Role: "user", Text: "q1"},
		{Role: "assistant", Text: "a1"},
		{Role: "user", Text: "q2"},
		{Role: "assistant", Text: "a2"},
		{Role: "user", Text: "q3"},
	}

	k1 := r.SessionKey("smart", http.Header{}, "", turn1)
	k2 := r.SessionKey("smart", http.Header{}, "", turn2)
	if k1.Ephemeral || k2.Ephemeral {
		t.Fatalf("prefix keys must not be ephemeral: %+v / %+v", k1, k2)
	}
	if k1.Key != k2.Key {
		t.Fatalf("consecutive dialog turns must share the prefix key: %q != %q", k1.Key, k2.Key)
	}

	// The digest is the opener serialization (§7.1 recipe).
	opener := serializeMessages([]DialogMessage{{Role: "system", Text: "s"}}, prefixCapBytes)
	if want := hashKey("prefix:smart\x00" + opener); k1.Key != want {
		t.Fatalf("prefix key = %q, want the opener digest %q", k1.Key, want)
	}

	// A different opener derives a different key.
	turn3 := append([]DialogMessage{{Role: "system", Text: "other"}}, turn1[1:]...)
	k3 := r.SessionKey("smart", http.Header{}, "", turn3)
	if k3.Key == k1.Key {
		t.Fatal("a different opener must change the key")
	}
}

func TestResolveExplicitWins(t *testing.T) {
	r, _, _, _ := newTestRouter(t, routingCfg(nil))

	hdr := http.Header{}
	hdr.Set("X-Hub-Agent-Class", "scout")

	// An exact alias id is never redirected — but the class is still
	// resolved for the journal.
	target, class := r.Resolve("smart", hdr, "", "")
	if target != "smart" || class != "scout" {
		t.Fatalf("Resolve(alias) = (%q, %q), want (smart, scout)", target, class)
	}

	// A gateway/model id is never redirected either.
	target, class = r.Resolve("gateway-a/m1", hdr, "", "")
	if target != "gateway-a/m1" || class != "scout" {
		t.Fatalf("Resolve(variant) = (%q, %q), want (gateway-a/m1, scout)", target, class)
	}

	// An unknown model is not explicit: the resolvers substitute.
	target, class = r.Resolve("unknown-model", hdr, "", "")
	if target != "smart" || class != "scout" {
		t.Fatalf("Resolve(unknown) = (%q, %q), want (smart, scout)", target, class)
	}
}

func TestResolveOrder(t *testing.T) {
	hdr := http.Header{}
	hdr.Set("X-Hub-Agent-Class", "scout")
	hdr.Set("X-Hub-Tier", "fast")

	// header_class first (the default order): the header class wins.
	r, _, _, _ := newTestRouter(t, routingCfg([]string{"header_class", "header_tier", "token_class", "user_agent"}))
	target, class := r.Resolve("whatever", hdr, "agent-x", "builder")
	if target != "smart" || class != "scout" {
		t.Fatalf("default order = (%q, %q), want (smart, scout)", target, class)
	}

	// Reversed order: the token class wins over the header class.
	r, _, _, _ = newTestRouter(t, routingCfg([]string{"token_class", "header_class", "header_tier", "user_agent"}))
	target, class = r.Resolve("whatever", hdr, "agent-x", "builder")
	if target != "balanced" || class != "builder" {
		t.Fatalf("token first = (%q, %q), want (balanced, builder)", target, class)
	}

	// header_tier substitutes the alias directly, no class.
	r, _, _, _ = newTestRouter(t, routingCfg([]string{"header_tier"}))
	target, class = r.Resolve("whatever", hdr, "", "")
	if target != "fast" || class != "" {
		t.Fatalf("header_tier = (%q, %q), want (fast, \"\")", target, class)
	}

	// user_agent resolves through the registry.
	r, _, _, _ = newTestRouter(t, routingCfg([]string{"user_agent"}))
	target, class = r.Resolve("whatever", http.Header{}, "agent-x", "")
	if target != "fast" || class != "" {
		t.Fatalf("user_agent = (%q, %q), want (fast, \"\")", target, class)
	}
}

func TestResolveUnknownFallsBackSilently(t *testing.T) {
	// An unknown class does not hit: the next resolver gets its turn.
	hdr := http.Header{}
	hdr.Set("X-Hub-Agent-Class", "ghost")
	r, _, _, _ := newTestRouter(t, routingCfg([]string{"header_class", "token_class"}))
	target, class := r.Resolve("whatever", hdr, "", "builder")
	if target != "balanced" || class != "builder" {
		t.Fatalf("unknown class: (%q, %q), want (balanced, builder)", target, class)
	}

	// Nothing hits: the requested model stands, no class, no error.
	r, _, _, _ = newTestRouter(t, routingCfg([]string{"header_class"}))
	target, class = r.Resolve("whatever", hdr, "", "")
	if target != "whatever" || class != "" {
		t.Fatalf("no hit: (%q, %q), want (whatever, \"\")", target, class)
	}

	// An unknown tier header falls through as well.
	hdr2 := http.Header{}
	hdr2.Set("X-Hub-Tier", "no-such-tier")
	r, _, _, _ = newTestRouter(t, routingCfg([]string{"header_tier"}))
	target, class = r.Resolve("whatever", hdr2, "", "")
	if target != "whatever" || class != "" {
		t.Fatalf("unknown tier: (%q, %q), want (whatever, \"\")", target, class)
	}
}

func TestResolveEmptyResolversDisableRouting(t *testing.T) {
	r, _, _, _ := newTestRouter(t, routingCfg(nil)) // nil → default list
	hdr := http.Header{}
	hdr.Set("X-Hub-Agent-Class", "scout")
	target, class := r.Resolve("whatever", hdr, "", "builder")
	if target != "smart" || class != "scout" {
		t.Fatalf("sanity (default resolvers) = (%q, %q), want (smart, scout)", target, class)
	}

	r, _, _, _ = newTestRouter(t, routingCfg([]string{}))
	target, class = r.Resolve("whatever", hdr, "", "builder")
	if target != "whatever" || class != "" {
		t.Fatalf("empty resolvers = (%q, %q), want (whatever, \"\")", target, class)
	}
}
