// pins_test.go — the §7.2 pin table: affinity, idle/total TTLs, the
// sessions_max LRU, the ephemeral rules (statistics-only rows, 600 s
// expiry, no pin), NoteRequest counters, DropSession and the masked
// session listing.

package router

import (
	"net/http"
	"strings"
	"testing"
	"time"

	"llm-hub/internal/config"
)

// pinRouter builds a router with one priority alias over two gateways
// and a configurable session block.
func pinRouter(t *testing.T, session config.Session) (*Router, *testClock) {
	t.Helper()
	a, b := testGateway("gateway-a"), testGateway("gateway-b")
	al := testAlias("smart", "priority", "gateway-a/m", "gateway-b/m")
	al.Session = session
	cfg := testCfg([]config.Gateway{a, b}, al)
	r, clk, _, _ := newTestRouter(t, cfg)
	return r, clk
}

func TestPinIdleTTL(t *testing.T) {
	r, clk := pinRouter(t, config.Session{Affinity: "auto", TTLIdleS: 100, TTLMaxS: 1000})
	key := testKey("idle")

	d, err := r.Select("smart", key)
	if err != nil || d.Gateway != "gateway-a" {
		t.Fatalf("first: %+v err = %v", d, err)
	}
	clk.Advance(50 * time.Second)
	d, err = r.Select("smart", key)
	if err != nil || d.Reason != "affinity" {
		t.Fatalf("within idle TTL: %+v err = %v, want affinity", d, err)
	}

	// Past the idle TTL the pin is dropped and the request rebalances
	// (observable in the reason). The last touch was at t=50 s, so the
	// pin dies at t > 150 s; the total age stays under ttl_max_s.
	clk.Advance(110 * time.Second) // t = 160 s, idle age 110 > 100
	d, err = r.Select("smart", key)
	if err != nil || d.Reason != "strategy:priority" {
		t.Fatalf("idle-expired pin: %+v err = %v, want strategy:priority (rebuilt)", d, err)
	}
}

func TestPinTotalTTL(t *testing.T) {
	r, clk := pinRouter(t, config.Session{Affinity: "auto", TTLIdleS: 1000, TTLMaxS: 100})
	key := testKey("total")

	if _, err := r.Select("smart", key); err != nil {
		t.Fatal(err)
	}
	// Keep touching the pin (idle TTL never fires) but age past the
	// total TTL.
	clk.Advance(50 * time.Second)
	if d, err := r.Select("smart", key); err != nil || d.Reason != "affinity" {
		t.Fatalf("touched at 50 s: %+v err = %v, want affinity", d, err)
	}
	clk.Advance(40 * time.Second) // 90 s total, still alive
	if d, err := r.Select("smart", key); err != nil || d.Reason != "affinity" {
		t.Fatalf("touched at 90 s: %+v err = %v, want affinity", d, err)
	}
	clk.Advance(20 * time.Second) // 110 s total > ttl_max_s
	d, err := r.Select("smart", key)
	if err != nil || d.Reason != "strategy:priority" {
		t.Fatalf("total-expired pin: %+v err = %v, want strategy:priority (rebuilt)", d, err)
	}
}

func TestPinLRU(t *testing.T) {
	// sessions_max = 2: the third pin evicts the least recently used.
	a, b := testGateway("gateway-a"), testGateway("gateway-b")
	cfg := testCfg([]config.Gateway{a, b},
		testAlias("smart", "priority", "gateway-a/m", "gateway-b/m"))
	cfg.SessionsMax = 2
	r, clk, _, _ := newTestRouter(t, cfg)

	k1, k2, k3, k4 := testKey("lru-1"), testKey("lru-2"), testKey("lru-3"), testKey("lru-4")
	if _, err := r.Select("smart", k1); err != nil { // t0: pin k1
		t.Fatal(err)
	}
	if _, err := r.Select("smart", k2); err != nil { // t0: pin k2
		t.Fatal(err)
	}
	clk.Advance(time.Second)
	if _, err := r.Select("smart", k1); err != nil { // t1: touch k1 (affinity)
		t.Fatal(err)
	}
	clk.Advance(time.Second)
	if _, err := r.Select("smart", k3); err != nil { // t2: pin k3 → evict k2 (t0)
		t.Fatal(err)
	}
	keys := map[string]bool{}
	for _, s := range r.Sessions(0) {
		keys[s.Key] = true
	}
	if len(keys) != 2 {
		t.Fatalf("session rows = %d, want 2 (sessions_max)", len(keys))
	}
	if !keys[MaskKey(k1.Key)] || !keys[MaskKey(k3.Key)] || keys[MaskKey(k2.Key)] {
		t.Fatalf("rows = %+v, want k1 and k3 (k2 evicted as LRU)", keys)
	}

	// k4 evicts the next LRU: k1 (t1) is older than k3 (t2).
	clk.Advance(time.Second)
	if _, err := r.Select("smart", k4); err != nil { // t3
		t.Fatal(err)
	}
	keys = map[string]bool{}
	for _, s := range r.Sessions(0) {
		keys[s.Key] = true
	}
	if !keys[MaskKey(k3.Key)] || !keys[MaskKey(k4.Key)] || keys[MaskKey(k1.Key)] {
		t.Fatalf("rows = %+v, want k3 and k4 (k1 evicted)", keys)
	}
}

func TestEphemeralRules(t *testing.T) {
	r, clk := pinRouter(t, config.Session{Affinity: "auto", TTLIdleS: 1800, TTLMaxS: 86400})

	// A single-message request gets the ephemeral full-body key.
	hdr := http.Header{}
	key := r.SessionKey("smart", hdr, "", []DialogMessage{{Role: "user", Text: "hi"}})
	if !key.Ephemeral || key.Key == "" {
		t.Fatalf("session key = %+v, want ephemeral with a key", key)
	}

	d, err := r.Select("smart", key)
	if err != nil {
		t.Fatal(err)
	}
	r.NoteRequest(key, d.Variant, 42)

	sessions := r.Sessions(0)
	if len(sessions) != 1 {
		t.Fatalf("sessions = %+v, want one row", sessions)
	}
	row := sessions[0]
	if !row.Ephemeral || row.Key != MaskKey(key.Key) || row.Requests != 1 || row.Tokens != 42 {
		t.Fatalf("session row = %+v, want ephemeral with counters", row)
	}
	// The ephemeral row never becomes a pin: the same request again
	// rebalances from scratch (no affinity reason).
	d2, err := r.Select("smart", key)
	if err != nil {
		t.Fatal(err)
	}
	if d2.Reason != "strategy:priority" {
		t.Fatalf("ephemeral selection reason = %q, want strategy:priority", d2.Reason)
	}

	// Expiry: visible within 600 s of the last request, gone after.
	clk.Advance(599 * time.Second)
	if got := r.Sessions(0); len(got) != 1 {
		t.Fatalf("sessions at 599 s = %+v, want the row", got)
	}
	clk.Advance(2 * time.Second) // 601 s since the last NoteRequest
	if got := r.Sessions(0); len(got) != 0 {
		t.Fatalf("sessions at 601 s = %+v, want empty (600 s expiry)", got)
	}
}

func TestNoteRequestCounters(t *testing.T) {
	r, _ := pinRouter(t, config.Session{Affinity: "auto", TTLIdleS: 1800, TTLMaxS: 86400})
	key := testKey("counters")

	d, err := r.Select("smart", key)
	if err != nil {
		t.Fatal(err)
	}
	r.NoteRequest(key, d.Variant, 100)
	r.NoteRequest(key, d.Variant, 250)
	r.NoteRequest(SessionKeyResult{Key: hashKey("test:unknown")}, d.Variant, 10) // no row: no-op

	rows := r.Sessions(0)
	if len(rows) != 1 {
		t.Fatalf("rows = %+v, want one", rows)
	}
	if rows[0].Requests != 2 || rows[0].Tokens != 350 {
		t.Fatalf("row = %+v, want requests=2 tokens=350", rows[0])
	}
}

func TestDropSession(t *testing.T) {
	r, _ := pinRouter(t, config.Session{Affinity: "auto", TTLIdleS: 1800, TTLMaxS: 86400})
	key := testKey("drop-me")

	d, err := r.Select("smart", key)
	if err != nil {
		t.Fatal(err)
	}
	r.NoteRequest(key, d.Variant, 7)

	// The masked prefix (the id shown by Sessions) drops the row.
	if err := r.DropSession(MaskKey(key.Key)); err != nil {
		t.Fatalf("DropSession(masked): %v", err)
	}
	if got := r.Sessions(0); len(got) != 0 {
		t.Fatalf("sessions after drop = %+v, want empty", got)
	}
	// The full key works too.
	if _, err := r.Select("smart", key); err != nil {
		t.Fatal(err)
	}
	if err := r.DropSession(key.Key); err != nil {
		t.Fatalf("DropSession(full): %v", err)
	}
	// Unknown ids are errors.
	if err := r.DropSession(hashKey("test:nope")); err == nil {
		t.Fatal("DropSession(unknown) = nil, want an error")
	}
}

func TestSessionsWindowAndMask(t *testing.T) {
	r, clk := pinRouter(t, config.Session{Affinity: "auto", TTLIdleS: 1800, TTLMaxS: 86400})
	old := testKey("win-old")
	fresh := testKey("win-fresh")

	if _, err := r.Select("smart", old); err != nil {
		t.Fatal(err)
	}
	clk.Advance(100 * time.Second)
	if _, err := r.Select("smart", fresh); err != nil {
		t.Fatal(err)
	}

	rows := r.Sessions(50) // only the fresh row
	if len(rows) != 1 || rows[0].Key != MaskKey(fresh.Key) {
		t.Fatalf("window rows = %+v, want only the fresh row", rows)
	}
	if len(rows[0].Key) != keyMaskLen || !isHex(rows[0].Key) {
		t.Fatalf("masked key = %q, want %d hex chars", rows[0].Key, keyMaskLen)
	}
	if strings.Contains(rows[0].Key, fresh.Key) {
		t.Fatal("the masked key must not leak the full key")
	}

	// Most recent first.
	rows = r.Sessions(0)
	if len(rows) != 2 || rows[0].Key != MaskKey(fresh.Key) {
		t.Fatalf("rows = %+v, want fresh first", rows)
	}
}

// isHex reports whether s is hex-encoded (test helper).
func isHex(s string) bool {
	for _, c := range s {
		if !((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')) {
			return false
		}
	}
	return len(s) > 0
}
