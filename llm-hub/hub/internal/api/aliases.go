// aliases.go — alias CRUD (§10.4, B.4). Aliases carry no secrets; the
// objects round-trip verbatim through the §17.9 step-4 cycle.

package api

import (
	"net/http"

	"llm-hub/internal/config"
)

// handleListAliases answers GET /api/aliases: the array of alias
// objects (§5.2).
func (s *Server) handleListAliases(w http.ResponseWriter, _ *http.Request) {
	snap := s.deps.Cfg.Snapshot()
	out := make([]config.Alias, 0, len(snap.Aliases))
	out = append(out, snap.Aliases...)
	writeJSON(w, http.StatusOK, out)
}

// handleCreateAlias answers POST /api/aliases: 201 with the created
// object (audited). Chain elements referencing unknown gateways fail
// validation — the alias is never written (a broken config is never
// applied, §5.5). The response carries the effective state from the
// reloaded snapshot (§5.2 element defaults apply).
func (s *Server) handleCreateAlias(w http.ResponseWriter, r *http.Request) {
	var al config.Alias
	if err := decodeJSONBody(r, &al); err != nil {
		respondError(w, err)
		return
	}
	if he := s.mutate(r, func(next *config.Config) {
		aliases := make([]config.Alias, 0, len(next.Aliases)+1)
		aliases = append(aliases, next.Aliases...)
		aliases = append(aliases, al)
		next.Aliases = aliases
	}); he != nil {
		respondError(w, he)
		return
	}
	s.audit(r, idDiff(al.ID))
	writeJSON(w, http.StatusCreated, s.findAlias(al.ID))
}

// findAlias returns the effective state of one alias from the current
// snapshot (zero value when absent — callers run it right after a
// successful write).
func (s *Server) findAlias(id string) config.Alias {
	for _, a := range s.deps.Cfg.Snapshot().Aliases {
		if a.ID == id {
			return a
		}
	}
	return config.Alias{}
}

// handleUpdateAlias answers PUT /api/aliases/{id}: the body is the
// alias object without id (including primary_gateway); 200 with the
// updated object (audited).
func (s *Server) handleUpdateAlias(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	var al config.Alias
	if err := decodeJSONBody(r, &al); err != nil {
		respondError(w, err)
		return
	}
	al.ID = id // the path value wins

	snap := s.deps.Cfg.Snapshot()
	found := false
	for _, a := range snap.Aliases {
		if a.ID == id {
			found = true
			break
		}
	}
	if !found {
		writeError(w, http.StatusNotFound, "not_found", "unknown alias "+id)
		return
	}

	// `before` is captured inside the write lock, so the diff never
	// mixes two concurrent writers' states.
	var before config.Alias
	if he := s.mutate(r, func(next *config.Config) {
		for _, a := range next.Aliases {
			if a.ID == id {
				before = a
				break
			}
		}
		aliases := make([]config.Alias, 0, len(next.Aliases))
		for _, a := range next.Aliases {
			if a.ID == id {
				aliases = append(aliases, al)
				continue
			}
			aliases = append(aliases, a)
		}
		next.Aliases = aliases
	}); he != nil {
		respondError(w, he)
		return
	}
	after := s.findAlias(id)
	s.audit(r, configDiff(before, after))
	writeJSON(w, http.StatusOK, after)
}

// handleDeleteAlias answers DELETE /api/aliases/{id}: 204 (audited
// with the affected id).
func (s *Server) handleDeleteAlias(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	snap := s.deps.Cfg.Snapshot()
	found := false
	for _, a := range snap.Aliases {
		if a.ID == id {
			found = true
			break
		}
	}
	if !found {
		writeError(w, http.StatusNotFound, "not_found", "unknown alias "+id)
		return
	}
	if he := s.mutate(r, func(next *config.Config) {
		aliases := make([]config.Alias, 0, len(next.Aliases))
		for _, a := range next.Aliases {
			if a.ID == id {
				continue
			}
			aliases = append(aliases, a)
		}
		next.Aliases = aliases
	}); he != nil {
		respondError(w, he)
		return
	}
	s.audit(r, idDiff(id))
	w.WriteHeader(http.StatusNoContent)
}
