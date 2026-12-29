// routing_test.go — agent routing settings and class tokens (§10.4,
// B.8): block round-trips, validation fences and the masked token
// listing.

package api

import (
	"net/http"
	"os"
	"path/filepath"
	"testing"

	"llm-hub/internal/config"
)

func TestRoutingBlock(t *testing.T) {
	ts := newStack(t, baseConfig(nil))

	// GET answers the §5.2 defaults.
	resp := ts.do("GET", "/api/routing", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/routing = %d, want 200", resp.status)
	}
	var got config.AgentRouting
	decode(t, resp, &got)
	if len(got.Resolvers) != 4 {
		t.Fatalf("resolvers = %v, want the 4 defaults", got.Resolvers)
	}

	// PUT replaces the block wholesale.
	body := config.AgentRouting{
		Resolvers:         []string{"header_class", "token_class"},
		ClassDefaultAlias: map[string]string{"scout": "smart"},
		AgentRegistry:     map[string]string{},
	}
	resp = ts.do("PUT", "/api/routing", body, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("PUT /api/routing = %d, want 200 (body %q)", resp.status, resp.body)
	}
	snap := ts.mgr.Snapshot()
	if len(snap.AgentRouting.Resolvers) != 2 || snap.AgentRouting.ClassDefaultAlias["scout"] != "smart" {
		t.Fatalf("routing after write = %+v", snap.AgentRouting)
	}
	assertAuditHas(t, ts, "PUT", "/api/routing", func(diff map[string]auditDiffField) bool {
		_, ok := diff["resolvers"]
		return ok
	})

	// Unknown resolver: validation fence, nothing written.
	bad := ts.do("PUT", "/api/routing", config.AgentRouting{
		Resolvers:         []string{"bogus_resolver"},
		ClassDefaultAlias: map[string]string{},
		AgentRegistry:     map[string]string{},
	}, ts.adminHdr())
	if bad.status != http.StatusBadRequest {
		t.Fatalf("unknown resolver = %d, want 400", bad.status)
	}
	if n := len(ts.mgr.Snapshot().AgentRouting.Resolvers); n != 2 {
		t.Fatalf("failed write changed the resolvers: %d", n)
	}
}

func TestRoutingTokens(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	dir := t.TempDir()
	tokenFile := filepath.Join(dir, "tok-scout")
	if err := os.WriteFile(tokenFile, []byte("test-class-token-value"), 0o600); err != nil {
		t.Fatalf("write token file: %v", err)
	}

	// Create without a class: the wire keeps class as JSON null.
	resp := ts.do("POST", "/api/routing/tokens", map[string]any{
		"id":         "tok-a",
		"token_file": tokenFile,
	}, ts.adminHdr())
	if resp.status != http.StatusCreated {
		t.Fatalf("POST token = %d, want 201 (body %q)", resp.status, resp.body)
	}
	if !contains(string(resp.body), `"class":null`) {
		t.Fatalf("class fidelity lost: %s", resp.body)
	}
	assertAuditHas(t, ts, "POST", "/api/routing/tokens", func(diff map[string]auditDiffField) bool {
		f, ok := diff["id"]
		return ok && f.After == "tok-a"
	})

	// The listing masks the token value.
	list := ts.do("GET", "/api/routing/tokens", nil, ts.adminHdr())
	if list.status != http.StatusOK {
		t.Fatalf("GET tokens = %d, want 200", list.status)
	}
	if contains(string(list.body), "test-class-token-value") {
		t.Fatal("token value leaked into the listing")
	}
	var rows []routingTokenJSON
	decode(t, list, &rows)
	if len(rows) != 1 || rows[0].ID != "tok-a" || rows[0].Class != nil {
		t.Fatalf("token rows = %+v", rows)
	}
	if rows[0].TokenMasked != "tes…alue" {
		t.Fatalf("token_masked = %q, want %q", rows[0].TokenMasked, "tes…alue")
	}

	// Missing id / token_file: 400 fences.
	if r := ts.do("POST", "/api/routing/tokens", map[string]any{"token_file": tokenFile}, ts.adminHdr()); r.status != http.StatusBadRequest {
		t.Fatalf("token without id = %d, want 400", r.status)
	}
	if r := ts.do("POST", "/api/routing/tokens", map[string]any{"id": "tok-b"}, ts.adminHdr()); r.status != http.StatusBadRequest {
		t.Fatalf("token without token_file = %d, want 400", r.status)
	}

	// A class that is no key of class_default_alias fails validation.
	badClass := ts.do("POST", "/api/routing/tokens", map[string]any{
		"id":         "tok-b",
		"token_file": tokenFile,
		"class":      "no-such-class",
	}, ts.adminHdr())
	if badClass.status != http.StatusBadRequest {
		t.Fatalf("unknown class = %d, want 400", badClass.status)
	}

	// Delete: 204 + audit; unknown id: 404.
	del := ts.do("DELETE", "/api/routing/tokens/tok-a", nil, ts.adminHdr())
	if del.status != http.StatusNoContent {
		t.Fatalf("DELETE token = %d, want 204", del.status)
	}
	assertAuditHas(t, ts, "DELETE", "/api/routing/tokens/tok-a", func(diff map[string]auditDiffField) bool {
		f, ok := diff["id"]
		return ok && f.After == "tok-a"
	})
	if r := ts.do("DELETE", "/api/routing/tokens/tok-zz", nil, ts.adminHdr()); r.status != http.StatusNotFound {
		t.Fatalf("DELETE unknown token = %d, want 404", r.status)
	}
}
