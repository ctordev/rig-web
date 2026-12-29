// gateways_test.go — the gateway CRUD group (§10.4, B.3): masked keys,
// validation fences, the audit trail and the immediate probe.

package api

import (
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"llm-hub/internal/config"
)

func contains(s, sub string) bool { return strings.Contains(s, sub) }

func TestListGatewaysMasksKeys(t *testing.T) {
	dir := t.TempDir()
	keyFile := filepath.Join(dir, "gw-a-key")
	if err := os.WriteFile(keyFile, []byte("key-value-1234"), 0o600); err != nil {
		t.Fatalf("write key file: %v", err)
	}
	ts := newStack(t, stackOpts{mutate: func(cfg *config.Config) {
		cfg.Gateways = []config.Gateway{
			{
				ID:         "gateway-a",
				Name:       "Gateway A",
				Kind:       "openai",
				BaseURL:    "http://127.0.0.1:9/v1",
				APIKeyFile: ptrS(keyFile),
			},
		}
	}})
	resp := ts.do("GET", "/api/gateways", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/gateways = %d, want 200", resp.status)
	}
	var rows []gatewayJSON
	decode(t, resp, &rows)
	if len(rows) != 1 {
		t.Fatalf("gateway rows = %d, want 1", len(rows))
	}
	// auth.Mask of "key-value-1234" (>= 8 chars): first three + last
	// four, the middle replaced by the ellipsis.
	if rows[0].APIKeyMasked != "key…1234" {
		t.Fatalf("api_key_masked = %q, want %q", rows[0].APIKeyMasked, "key…1234")
	}
	// The key value itself never travels on the wire.
	if contains(string(resp.body), "key-value-1234") {
		t.Fatal("gateway key value leaked into the response")
	}
}

func TestListGatewaysWithoutKeyMasksEllipsis(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	resp := ts.do("GET", "/api/gateways", nil, ts.adminHdr())
	var rows []gatewayJSON
	decode(t, resp, &rows)
	if len(rows) != 2 {
		t.Fatalf("gateway rows = %d, want 2", len(rows))
	}
	for _, row := range rows {
		if row.APIKeyMasked != "…" {
			t.Fatalf("api_key_masked = %q, want …", row.APIKeyMasked)
		}
	}
}

func TestCreateGateway(t *testing.T) {
	ts := newStack(t, stackOpts{})
	body := map[string]any{
		"id":       "gateway-c",
		"name":     "Gateway C",
		"kind":     "openai",
		"base_url": "http://127.0.0.1:9/v1",
	}
	resp := ts.do("POST", "/api/gateways", body, ts.adminHdr())
	if resp.status != http.StatusCreated {
		t.Fatalf("POST /api/gateways = %d, want 201 (body %q)", resp.status, resp.body)
	}
	var row gatewayJSON
	decode(t, resp, &row)
	if row.ID != "gateway-c" || row.APIKeyMasked != "…" {
		t.Fatalf("created row = %+v", row)
	}
	// The config file carries the new gateway.
	snap := ts.mgr.Snapshot()
	if len(snap.Gateways) != 1 || snap.Gateways[0].ID != "gateway-c" {
		t.Fatalf("snapshot gateways = %+v", snap.Gateways)
	}
	// Audit row with the affected id.
	assertAuditHas(t, ts, "POST", "/api/gateways", func(diff map[string]auditDiffField) bool {
		f, ok := diff["id"]
		return ok && f.After == "gateway-c"
	})
}

func TestCreateGatewayValidationFences(t *testing.T) {
	ts := newStack(t, stackOpts{})
	cases := []map[string]any{
		{"id": "gateway-x", "name": "X", "kind": "openai", "base_url": "ftp://example.invalid"}, // bad scheme
		{"id": "", "name": "X", "kind": "openai", "base_url": "http://127.0.0.1:9/v1"},          // no id
		{"id": "gateway-x", "name": "X", "kind": "openai"},                                      // no base_url
	}
	for i, body := range cases {
		resp := ts.do("POST", "/api/gateways", body, ts.adminHdr())
		if resp.status != http.StatusBadRequest {
			t.Fatalf("case %d = %d, want 400 (body %q)", i, resp.status, resp.body)
		}
		var eb ErrorBody
		decode(t, resp, &eb)
		if eb.Error != "malformed_request" {
			t.Fatalf("case %d error code = %q, want malformed_request", i, eb.Error)
		}
	}
	if n := len(ts.mgr.Snapshot().Gateways); n != 0 {
		t.Fatalf("failed creates leaked into the config: %d gateways", n)
	}
	// Duplicate id after a successful create.
	ok := ts.do("POST", "/api/gateways", map[string]any{
		"id": "gateway-x", "name": "X", "kind": "openai", "base_url": "http://127.0.0.1:9/v1",
	}, ts.adminHdr())
	if ok.status != http.StatusCreated {
		t.Fatalf("first create = %d, want 201", ok.status)
	}
	dup := ts.do("POST", "/api/gateways", map[string]any{
		"id": "gateway-x", "name": "Y", "kind": "openai", "base_url": "http://127.0.0.1:9/v1",
	}, ts.adminHdr())
	if dup.status != http.StatusBadRequest {
		t.Fatalf("duplicate id = %d, want 400", dup.status)
	}
}

func TestUpdateGateway(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	body := map[string]any{
		"id":       "gateway-a", // the path value wins; declared for round-trips
		"name":     "Gateway A renamed",
		"kind":     "openai",
		"base_url": "http://127.0.0.1:9/v1",
	}
	resp := ts.do("PUT", "/api/gateways/gateway-a", body, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("PUT gateway = %d, want 200 (body %q)", resp.status, resp.body)
	}
	var row gatewayJSON
	decode(t, resp, &row)
	if row.Name != "Gateway A renamed" {
		t.Fatalf("updated name = %q", row.Name)
	}
	// Audit diff narrows to the changed field.
	assertAuditHas(t, ts, "PUT", "/api/gateways/gateway-a", func(diff map[string]auditDiffField) bool {
		f, ok := diff["name"]
		if !ok {
			return false
		}
		before, ok1 := f.Before.(string)
		after, ok2 := f.After.(string)
		return ok1 && ok2 && before == "Gateway A" && after == "Gateway A renamed"
	})
	// Unknown id: 404.
	if r := ts.do("PUT", "/api/gateways/gateway-zz", body, ts.adminHdr()); r.status != http.StatusNotFound {
		t.Fatalf("PUT unknown gateway = %d, want 404", r.status)
	}
}

func TestDeleteGateway(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	// Deleting a gateway an alias chain references fails validation —
	// the broken config is never written (§5.5).
	r := ts.do("DELETE", "/api/gateways/gateway-b", nil, ts.adminHdr())
	if r.status != http.StatusBadRequest {
		t.Fatalf("DELETE referenced gateway = %d, want 400", r.status)
	}
	if n := len(ts.mgr.Snapshot().Gateways); n != 2 {
		t.Fatalf("referenced gateway deleted anyway: %d", n)
	}
	// Once the alias is gone, the gateway deletes cleanly.
	if r := ts.do("DELETE", "/api/aliases/smart", nil, ts.adminHdr()); r.status != http.StatusNoContent {
		t.Fatalf("DELETE alias = %d, want 204", r.status)
	}
	resp := ts.do("DELETE", "/api/gateways/gateway-b", nil, ts.adminHdr())
	if resp.status != http.StatusNoContent {
		t.Fatalf("DELETE gateway = %d, want 204", resp.status)
	}
	if n := len(ts.mgr.Snapshot().Gateways); n != 1 {
		t.Fatalf("gateways after delete = %d, want 1", n)
	}
	assertAuditHas(t, ts, "DELETE", "/api/gateways/gateway-b", func(diff map[string]auditDiffField) bool {
		f, ok := diff["id"]
		return ok && f.After == "gateway-b"
	})
	// Unknown id: 404.
	if r := ts.do("DELETE", "/api/gateways/gateway-zz", nil, ts.adminHdr()); r.status != http.StatusNotFound {
		t.Fatalf("DELETE unknown gateway = %d, want 404", r.status)
	}
}

func TestTestGateway(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	// Unknown id: 404 before the probe runs.
	if r := ts.do("POST", "/api/gateways/gateway-zz/test", nil, ts.adminHdr()); r.status != http.StatusNotFound {
		t.Fatalf("test unknown gateway = %d, want 404", r.status)
	}
	// Known id with no registered client (the test stack never runs
	// clients.Apply): the probe result answers 200 with ok=false.
	resp := ts.do("POST", "/api/gateways/gateway-a/test", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("test gateway = %d, want 200 (body %q)", resp.status, resp.body)
	}
	var result probeResultView
	decode(t, resp, &result)
	if result.OK {
		t.Fatalf("probe of an unreachable gateway reported ok")
	}
	if result.Error == nil || *result.Error == "" {
		t.Fatal("probe result carries no error text")
	}
}
