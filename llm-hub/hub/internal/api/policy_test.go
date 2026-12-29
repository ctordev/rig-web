// policy_test.go — the paid/external policy and the toolcall policy
// (§10.4, B.9, B.10): block round-trips and the validation fences.

package api

import (
	"net/http"
	"testing"

	"llm-hub/internal/config"
)

func TestPolicyBlock(t *testing.T) {
	ts := newStack(t, baseConfig(nil))

	// GET answers the stored block (the §5.2 defaults here).
	resp := ts.do("GET", "/api/policy", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/policy = %d, want 200", resp.status)
	}
	var got config.Policy
	decode(t, resp, &got)
	if !got.ExternalEnabled || got.OnExhausted != "fallback" {
		t.Fatalf("policy = %+v, want the defaults", got)
	}

	// PUT replaces the block.
	body := config.Policy{
		ExternalEnabled: false,
		OnExhausted:     "reject",
		Budgets:         []config.Budget{{Scope: "gateway-a", DailyTokens: ptrI64(1000)}},
		AllowClasses:    map[string][]string{},
	}
	resp = ts.do("PUT", "/api/policy", body, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("PUT /api/policy = %d, want 200 (body %q)", resp.status, resp.body)
	}
	snap := ts.mgr.Snapshot()
	if snap.Policy.ExternalEnabled || snap.Policy.OnExhausted != "reject" {
		t.Fatalf("policy after write = %+v", snap.Policy)
	}
	assertAuditHas(t, ts, "PUT", "/api/policy", func(diff map[string]auditDiffField) bool {
		_, ok := diff["on_exhausted"]
		return ok
	})

	// A budget scope referencing an unknown gateway fails validation.
	bad := config.Policy{
		ExternalEnabled: true,
		OnExhausted:     "fallback",
		Budgets:         []config.Budget{{Scope: "gateway-zz"}},
		AllowClasses:    map[string][]string{},
	}
	if r := ts.do("PUT", "/api/policy", bad, ts.adminHdr()); r.status != http.StatusBadRequest {
		t.Fatalf("unknown budget scope = %d, want 400", r.status)
	}
}

func TestToolPolicyBlock(t *testing.T) {
	ts := newStack(t, baseConfig(nil))

	// GET with an absent block answers 200 null (the feature is off).
	resp := ts.do("GET", "/api/toolpolicy", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/toolpolicy = %d, want 200", resp.status)
	}
	if string(resp.body) != "null\n" && string(resp.body) != "null" {
		t.Fatalf("absent tool_policy body = %q, want null", resp.body)
	}

	// PUT stores the block.
	block := &config.ToolPolicy{
		Mode:        "observe",
		OnBlocked:   "abort",
		UnknownTool: "deny",
		Rules: []config.ToolRule{
			{Scope: "alias:smart", Tools: []string{"shell_exec"}, Action: "deny"},
		},
	}
	resp = ts.do("PUT", "/api/toolpolicy", block, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("PUT /api/toolpolicy = %d, want 200 (body %q)", resp.status, resp.body)
	}
	if ts.mgr.Snapshot().ToolPolicy == nil || ts.mgr.Snapshot().ToolPolicy.Mode != "observe" {
		t.Fatal("tool_policy not stored")
	}
	assertAuditHas(t, ts, "PUT", "/api/toolpolicy", func(diff map[string]auditDiffField) bool {
		_, ok := diff["tool_policy"]
		return ok
	})

	// PUT null turns the feature off.
	resp = ts.do("PUT", "/api/toolpolicy", "null", ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("PUT null toolpolicy = %d, want 200", resp.status)
	}
	resp = ts.do("GET", "/api/toolpolicy", nil, ts.adminHdr())
	if string(resp.body) != "null\n" && string(resp.body) != "null" {
		t.Fatalf("tool_policy after disable = %q, want null", resp.body)
	}

	// An invalid mode fails validation.
	bad := ts.do("PUT", "/api/toolpolicy", map[string]any{"mode": "bogus"}, ts.adminHdr())
	if bad.status != http.StatusBadRequest {
		t.Fatalf("invalid tool mode = %d, want 400", bad.status)
	}
}
