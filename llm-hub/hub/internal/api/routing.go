// routing.go — agent routing settings and class tokens (§10.4, B.8).
// Tokens never leave as values: the wire carries the id, the class and
// the masked token only.

package api

import (
	"net/http"

	"llm-hub/internal/auth"
	"llm-hub/internal/config"
)

// handleGetRouting answers GET /api/routing.
func (s *Server) handleGetRouting(w http.ResponseWriter, _ *http.Request) {
	snap := s.deps.Cfg.Snapshot()
	writeJSON(w, http.StatusOK, snap.AgentRouting)
}

// handlePutRouting answers PUT /api/routing: the same shape replaces
// the block wholesale (audited).
func (s *Server) handlePutRouting(w http.ResponseWriter, r *http.Request) {
	var req config.AgentRouting
	if err := decodeJSONBody(r, &req); err != nil {
		respondError(w, err)
		return
	}
	snap := s.deps.Cfg.Snapshot()
	before := snap.AgentRouting
	if he := s.mutate(r, func(next *config.Config) {
		next.AgentRouting = req
	}); he != nil {
		respondError(w, he)
		return
	}
	s.audit(r, configDiff(before, req))
	writeJSON(w, http.StatusOK, req)
}

// routingTokenJSON is the B.8 wire form of a class token.
type routingTokenJSON struct {
	ID          string  `json:"id"`
	Class       *string `json:"class"`
	TokenMasked string  `json:"token_masked"`
}

// routingTokenRequest is the POST /api/routing/tokens body.
// TokenMasked is response-only and ignored on write (§10.4).
type routingTokenRequest struct {
	ID          string  `json:"id"`
	TokenFile   string  `json:"token_file"`
	Class       *string `json:"class"`
	TokenMasked string  `json:"token_masked"`
}

// handleListRoutingTokens answers GET /api/routing/tokens.
func (s *Server) handleListRoutingTokens(w http.ResponseWriter, _ *http.Request) {
	snap := s.deps.Cfg.Snapshot()
	out := make([]routingTokenJSON, 0, len(snap.ProxyTokens))
	for _, tok := range snap.ProxyTokens {
		out = append(out, routingTokenJSON{
			ID:          tok.ID,
			Class:       tok.Class,
			TokenMasked: maskTokenFile(tok.TokenFile),
		})
	}
	writeJSON(w, http.StatusOK, out)
}

// handleCreateRoutingToken answers POST /api/routing/tokens: 201 with
// the created entry (audited). An empty id or token_file is a 400; an
// existing id or a class that is no key of class_default_alias fails
// config validation — nothing is written (§5.5).
func (s *Server) handleCreateRoutingToken(w http.ResponseWriter, r *http.Request) {
	var req routingTokenRequest
	if err := decodeJSONBody(r, &req); err != nil {
		respondError(w, err)
		return
	}
	if req.ID == "" {
		writeError(w, http.StatusBadRequest, "malformed_request", "id is required")
		return
	}
	if req.TokenFile == "" {
		writeError(w, http.StatusBadRequest, "malformed_request", "token_file is required")
		return
	}
	tok := config.ProxyToken{ID: req.ID, TokenFile: req.TokenFile, Class: req.Class}
	var created routingTokenJSON
	if he := s.mutate(r, func(next *config.Config) {
		tokens := make([]config.ProxyToken, 0, len(next.ProxyTokens)+1)
		tokens = append(tokens, next.ProxyTokens...)
		tokens = append(tokens, tok)
		next.ProxyTokens = tokens
		created = routingTokenJSON{ID: tok.ID, Class: tok.Class, TokenMasked: maskTokenFile(tok.TokenFile)}
	}); he != nil {
		respondError(w, he)
		return
	}
	s.audit(r, idDiff(tok.ID))
	writeJSON(w, http.StatusCreated, created)
}

// handleDeleteRoutingToken answers DELETE /api/routing/tokens/{id}:
// 204 (audited with the affected id).
func (s *Server) handleDeleteRoutingToken(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	snap := s.deps.Cfg.Snapshot()
	found := false
	for _, tok := range snap.ProxyTokens {
		if tok.ID == id {
			found = true
			break
		}
	}
	if !found {
		writeError(w, http.StatusNotFound, "not_found", "unknown routing token "+id)
		return
	}
	if he := s.mutate(r, func(next *config.Config) {
		tokens := make([]config.ProxyToken, 0, len(next.ProxyTokens))
		for _, tok := range next.ProxyTokens {
			if tok.ID == id {
				continue
			}
			tokens = append(tokens, tok)
		}
		next.ProxyTokens = tokens
	}); he != nil {
		respondError(w, he)
		return
	}
	s.audit(r, idDiff(id))
	w.WriteHeader(http.StatusNoContent)
}

// maskTokenFile masks the token value of a token file (auth.Mask); an
// unreadable file masks to "…" — the value never leaves.
func maskTokenFile(path string) string {
	if path == "" {
		return "…"
	}
	raw, err := config.ReadSecretFile(path)
	if err != nil {
		return "…"
	}
	return auth.Mask(raw)
}
