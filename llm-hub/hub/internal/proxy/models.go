// models.go — GET /v1/models (§6.1, Appendix B B.19): the union of the
// discovered gateway models (as "gateway/model", owned_by = gateway id,
// context_length when the gateway provides it) plus the aliases (owned_by
// "llm-hub"). Routability rules: only enabled gateways; external gateways
// hidden while policy.external_enabled=false; a class-token request sees
// only gateways whose allow_classes permits its class or that have none.
//
// Inventory (owner decision 2026-12-30, overriding the old §6.1
// «health does NOT affect the listing» rule): the listing is
// ACTIVE-ONLY. External gateways (paid/external) keep the full catalog of
// models as discovered today; a kind=rig gateway lists EXACTLY ONE model —
// the one the rig currently holds (the active-only projection of
// upstream.Discovery.ProjectActive: the resolved state_url poll, with the
// health-gated discovered-list fallback documented there).

package proxy

import (
	"net/http"

	"llm-hub/internal/auth"
	"llm-hub/internal/config"
)

// modelsResponse is the B.19 response shape.
type modelsResponse struct {
	Object string       `json:"object"`
	Data   []modelEntry `json:"data"`
}

// modelEntry is one listed model (B.19).
type modelEntry struct {
	ID            string `json:"id"`
	Object        string `json:"object"`
	OwnedBy       string `json:"owned_by"`
	ContextLength int64  `json:"context_length,omitempty"`
}

// serveModels answers GET /v1/models.
func (h *Handler) serveModels(w http.ResponseWriter, req *http.Request) {
	snap := h.deps.Cfg.Snapshot()
	if snap == nil {
		writeV1JSON(w, http.StatusOK, modelsResponse{Object: "list", Data: []modelEntry{}})
		return
	}
	_, class := auth.IdentityFrom(req.Context())

	data := make([]modelEntry, 0, len(snap.Gateways)+len(snap.Aliases))
	for i := range snap.Gateways {
		gw := &snap.Gateways[i]
		if !gw.Enabled {
			continue // disabled gateways are not routable and not listed
		}
		if gw.External && !snap.Policy.ExternalEnabled {
			continue // the §7.5 kill-switch hides external gateways
		}
		if !gatewayClassAllowed(gw, snap, class) {
			continue // a class token sees only the gateways it may use
		}
		if h.deps.Discovery == nil {
			continue // no discovery cache: the gateway has no known models
		}
		// The active-only inventory (owner decision 2026-12-30): a rig
		// gateway lists exactly the model the rig holds; every other
		// kind keeps the full discovered catalog. The health facts of
		// the fallback come from the router under one lock.
		models := h.deps.Discovery.ProjectActive(*gw,
			h.deps.Router.GatewayProjectionFacts(gw.ID))
		for _, m := range models {
			if m.ID == "" {
				continue
			}
			data = append(data, modelEntry{
				ID:            gw.ID + "/" + m.ID,
				Object:        "model",
				OwnedBy:       gw.ID,
				ContextLength: m.ContextLength,
			})
		}
	}
	// Aliases are always listed as ordinary models (§6.1).
	for _, alias := range snap.Aliases {
		data = append(data, modelEntry{
			ID:      alias.ID,
			Object:  "model",
			OwnedBy: "llm-hub",
		})
	}
	writeV1JSON(w, http.StatusOK, modelsResponse{Object: "list", Data: data})
}

// gatewayClassAllowed applies the allow_classes admission of §7.4 to the
// listing: a request with no resolved class sees everything; a gateway
// with a per-gateway allow_classes list admits only those classes;
// otherwise the policy-level list applies; neither set → no restriction.
// (The precedence mirrors router.classAllowed — the admission of the
// listing and of the routing must agree.)
func gatewayClassAllowed(gw *config.Gateway, cfg *config.Config, class string) bool {
	if class == "" {
		return true
	}
	var list []string
	switch {
	case gw.AllowClasses != nil:
		list = gw.AllowClasses
	default:
		l, ok := cfg.Policy.AllowClasses[gw.ID]
		if !ok {
			return true
		}
		list = l
	}
	for _, c := range list {
		if c == class {
			return true
		}
	}
	return false
}
