// relaystatus_test.go — GET /api/relay/status (§11.6, B.14): the safe
// read of the tunnel state, no secrets on the wire.

package api

import (
	"net/http"
	"testing"

	"llm-hub/internal/relay"
)

func TestRelayStatus(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	resp := ts.do("GET", "/api/relay/status", nil, ts.adminHdr())
	if resp.status != http.StatusOK {
		t.Fatalf("GET /api/relay/status = %d, want 200", resp.status)
	}
	var st relay.Status
	decode(t, resp, &st)
	// The batch-0 stub reports disabled; the batch-3C client keeps the
	// same wire shape.
	if st.Enabled || st.Connected {
		t.Fatalf("relay status = %+v, want disabled", st)
	}
	if st.Since != nil {
		t.Fatalf("since = %v, want null", st.Since)
	}
}

func TestRelayStatusRequiresAdmin(t *testing.T) {
	ts := newStack(t, baseConfig(nil))
	if r := ts.do("GET", "/api/relay/status", nil, nil); r.status != http.StatusUnauthorized {
		t.Fatalf("relay status without credential = %d, want 401", r.status)
	}
	// The monitor token does not unlock the relay status (§11.6:
	// admin scope).
	if r := ts.do("GET", "/api/relay/status", nil, ts.monitorHdr()); r.status != http.StatusUnauthorized {
		t.Fatalf("relay status with monitor token = %d, want 401", r.status)
	}
}
