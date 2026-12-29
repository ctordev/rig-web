// aliases_test.go — the alias CRUD group (§10.4, B.4): validation
// fences, the path-id rule and the audit trail.

package api

import (
	"net/http"
	"testing"

	"llm-hub/internal/config"
)

func TestAliasCRUD(t *testing.T) {
	ts := newStack(t, baseConfig(nil))

	// List: the seeded alias.
	resp := ts.do("GET", "/api/aliases", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/aliases = %d, want 200", resp.status)
	}
	var rows []config.Alias
	decode(t, resp, &rows)
	if len(rows) != 1 || rows[0].ID != "smart" {
		t.Fatalf("alias rows = %+v", rows)
	}

	// Create: the request carries the full object (B.4: "one alias
	// object as above"); the response returns it.
	create := ts.do("POST", "/api/aliases", map[string]any{
		"id":       "backup",
		"strategy": "priority",
		"chain":    []string{"gateway-b/model-x"},
		"session": map[string]any{
			"affinity":   "auto",
			"ttl_idle_s": 1800,
			"ttl_max_s":  86400,
		},
	}, ts.adminHdr())
	if create.status != http.StatusCreated {
		t.Fatalf("POST /api/aliases = %d, want 201 (body %q)", create.status, create.body)
	}
	var created config.Alias
	decode(t, create, &created)
	if created.Strategy != "priority" || created.Session.Affinity != "auto" ||
		created.Session.TTLIdleS != 1800 || created.Session.TTLMaxS != 86400 {
		t.Fatalf("created alias did not round-trip: %+v", created)
	}
	assertAuditHas(t, ts, "POST", "/api/aliases", func(diff map[string]auditDiffField) bool {
		f, ok := diff["id"]
		return ok && f.After == "backup"
	})

	// Update: the path id wins; the diff narrows to the changed keys.
	update := ts.do("PUT", "/api/aliases/backup", map[string]any{
		"id":    "backup",
		"chain": []string{"gateway-b/model-x", "gateway-a/model-pro"},
	}, ts.adminHdr())
	if update.status != http.StatusOK {
		t.Fatalf("PUT /api/aliases/backup = %d, want 200", update.status)
	}
	var updated config.Alias
	decode(t, update, &updated)
	if len(updated.Chain) != 2 {
		t.Fatalf("updated chain = %+v", updated.Chain)
	}
	assertAuditHas(t, ts, "PUT", "/api/aliases/backup", func(diff map[string]auditDiffField) bool {
		_, ok := diff["chain"]
		return ok
	})

	// Delete: 204 + audit row.
	del := ts.do("DELETE", "/api/aliases/backup", nil, ts.adminHdr())
	if del.status != http.StatusNoContent {
		t.Fatalf("DELETE /api/aliases/backup = %d, want 204", del.status)
	}
	assertAuditHas(t, ts, "DELETE", "/api/aliases/backup", func(diff map[string]auditDiffField) bool {
		f, ok := diff["id"]
		return ok && f.After == "backup"
	})
}

func TestAliasValidationFences(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	cases := []map[string]any{
		{"id": "x", "chain": []string{}},                       // empty chain
		{"id": "x", "chain": []string{"gateway-zz/model-pro"}}, // unknown gateway
		{"id": "x", "chain": []string{"no-slash"}},             // malformed element
	}
	for i, body := range cases {
		resp := ts.do("POST", "/api/aliases", body, ts.adminHdr())
		if resp.status != http.StatusBadRequest {
			t.Fatalf("case %d = %d, want 400 (body %q)", i, resp.status, resp.body)
		}
	}
	if n := len(ts.mgr.Snapshot().Aliases); n != 1 {
		t.Fatalf("failed creates leaked into the config: %d aliases", n)
	}
	// Unknown id on PUT/DELETE: 404.
	if r := ts.do("PUT", "/api/aliases/zz", map[string]any{"chain": []string{"gateway-a/model-pro"}}, ts.adminHdr()); r.status != http.StatusNotFound {
		t.Fatalf("PUT unknown alias = %d, want 404", r.status)
	}
	if r := ts.do("DELETE", "/api/aliases/zz", nil, ts.adminHdr()); r.status != http.StatusNotFound {
		t.Fatalf("DELETE unknown alias = %d, want 404", r.status)
	}
	// Malformed JSON: 400.
	if r := ts.do("POST", "/api/aliases", "not json", ts.adminHdr()); r.status != http.StatusBadRequest {
		t.Fatalf("malformed alias body = %d, want 400", r.status)
	}
}

func TestAliasPrimaryGatewayFence(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	// primary_gateway must be a gateway of the chain (§5.4).
	resp := ts.do("POST", "/api/aliases", map[string]any{
		"id":              "pinned",
		"chain":           []string{"gateway-a/model-pro"},
		"primary_gateway": "gateway-b",
	}, ts.adminHdr())
	if resp.status != http.StatusBadRequest {
		t.Fatalf("foreign primary_gateway = %d, want 400", resp.status)
	}
}
