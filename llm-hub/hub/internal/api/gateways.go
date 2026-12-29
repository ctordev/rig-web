// gateways.go — gateway CRUD and the immediate probe (§10.4, B.3).
// Every mutation runs the §17.9 step-4 cycle (read → apply → validate
// → WriteAtomic → reload → audit) and answers the created/updated
// object with the key masked (auth.Mask); the key value itself is
// never returned (§5.5).

package api

import (
	"net/http"

	"llm-hub/internal/auth"
	"llm-hub/internal/config"
)

// gatewayJSON is the wire form of a gateway: the §5.2 object plus the
// response-only masked key (§10.4).
type gatewayJSON struct {
	config.Gateway
	APIKeyMasked string `json:"api_key_masked"`
}

// gatewayRequest is the write-side body. APIKeyMasked is response-only
// and accepted so a round-tripped GET object passes the strict decoder
// (§10.4); the handler never reads it. ID is declared for the same
// round-trip reason on PUT; the path value wins there.
type gatewayRequest struct {
	config.Gateway
	APIKeyMasked string `json:"api_key_masked"`
}

func newGatewayJSON(gw config.Gateway) gatewayJSON {
	return gatewayJSON{Gateway: gw, APIKeyMasked: maskGatewayKey(gw)}
}

// maskGatewayKey masks the gateway key file value (auth.Mask); an
// absent or unreadable file masks to "…".
func maskGatewayKey(gw config.Gateway) string {
	if gw.APIKeyFile == nil || *gw.APIKeyFile == "" {
		return "…"
	}
	raw, err := config.ReadSecretFile(*gw.APIKeyFile)
	if err != nil {
		return "…"
	}
	return auth.Mask(raw)
}

// handleListGateways answers GET /api/gateways: the array of gateway
// objects as in §5.2, keys masked.
func (s *Server) handleListGateways(w http.ResponseWriter, _ *http.Request) {
	snap := s.deps.Cfg.Snapshot()
	out := make([]gatewayJSON, 0, len(snap.Gateways))
	for _, gw := range snap.Gateways {
		out = append(out, newGatewayJSON(gw))
	}
	writeJSON(w, http.StatusOK, out)
}

// handleCreateGateway answers POST /api/gateways: 201 with the
// created object (audited). The response carries the effective state
// from the reloaded snapshot — the §5.2 element defaults apply on the
// next load, exactly as they would for a hand-edited file.
func (s *Server) handleCreateGateway(w http.ResponseWriter, r *http.Request) {
	var req gatewayRequest
	if err := decodeJSONBody(r, &req); err != nil {
		respondError(w, err)
		return
	}
	gw := req.Gateway
	if he := s.mutate(r, func(next *config.Config) {
		gws := make([]config.Gateway, 0, len(next.Gateways)+1)
		gws = append(gws, next.Gateways...)
		gws = append(gws, gw)
		next.Gateways = gws
	}); he != nil {
		respondError(w, he)
		return
	}
	s.audit(r, idDiff(gw.ID))
	writeJSON(w, http.StatusCreated, newGatewayJSON(s.findGateway(gw.ID)))
}

// findGateway returns the effective state of one gateway from the
// current snapshot (zero value when absent — callers run it right
// after a successful write).
func (s *Server) findGateway(id string) config.Gateway {
	for _, g := range s.deps.Cfg.Snapshot().Gateways {
		if g.ID == id {
			return g
		}
	}
	return config.Gateway{}
}

// handleUpdateGateway answers PUT /api/gateways/{id}: the body is the
// gateway object without id (the path value wins); 200 with the
// updated object (audited).
func (s *Server) handleUpdateGateway(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	var req gatewayRequest
	if err := decodeJSONBody(r, &req); err != nil {
		respondError(w, err)
		return
	}
	gw := req.Gateway
	gw.ID = id

	snap := s.deps.Cfg.Snapshot()
	found := false
	for _, g := range snap.Gateways {
		if g.ID == id {
			found = true
			break
		}
	}
	if !found {
		writeError(w, http.StatusNotFound, "not_found", "unknown gateway "+id)
		return
	}

	// `before` is captured inside the write lock, so the diff never
	// mixes two concurrent writers' states.
	var before config.Gateway
	if he := s.mutate(r, func(next *config.Config) {
		for _, g := range next.Gateways {
			if g.ID == id {
				before = g
				break
			}
		}
		gws := make([]config.Gateway, 0, len(next.Gateways))
		for _, g := range next.Gateways {
			if g.ID == id {
				gws = append(gws, gw)
				continue
			}
			gws = append(gws, g)
		}
		next.Gateways = gws
	}); he != nil {
		respondError(w, he)
		return
	}
	// The diff and the response carry the effective state from the
	// reloaded snapshot, so only genuinely changed fields appear.
	after := s.findGateway(id)
	s.audit(r, configDiff(before, after))
	writeJSON(w, http.StatusOK, newGatewayJSON(after))
}

// handleDeleteGateway answers DELETE /api/gateways/{id}: 204 (audited
// with the affected id). Aliases referencing the gateway make the
// write fail validation — the gateway stays (a broken config is never
// applied, §5.5).
func (s *Server) handleDeleteGateway(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	snap := s.deps.Cfg.Snapshot()
	found := false
	for _, g := range snap.Gateways {
		if g.ID == id {
			found = true
			break
		}
	}
	if !found {
		writeError(w, http.StatusNotFound, "not_found", "unknown gateway "+id)
		return
	}
	if he := s.mutate(r, func(next *config.Config) {
		gws := make([]config.Gateway, 0, len(next.Gateways))
		for _, g := range next.Gateways {
			if g.ID == id {
				continue
			}
			gws = append(gws, g)
		}
		next.Gateways = gws
	}); he != nil {
		respondError(w, he)
		return
	}
	s.audit(r, idDiff(id))
	w.WriteHeader(http.StatusNoContent)
}

// handleTestGateway answers POST /api/gateways/{id}/test with the
// immediate probe result (§8.2): probes.ProbeResult verbatim. NOT
// audited — an operator-triggered probe with no state change (§10.3).
func (s *Server) handleTestGateway(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	snap := s.deps.Cfg.Snapshot()
	found := false
	for _, g := range snap.Gateways {
		if g.ID == id {
			found = true
			break
		}
	}
	if !found {
		writeError(w, http.StatusNotFound, "not_found", "unknown gateway "+id)
		return
	}
	result := s.deps.Probes.TestGateway(r.Context(), id)
	writeJSON(w, http.StatusOK, result)
}
