// inventory.go — the active-only model projection (owner decision
// 2026-12-30, overriding the §6.1 «health does NOT affect the
// listing» rule): the hub's model inventory — what GET /v1/models
// serves AND what the dashboard model list shows — is active-only.
// External gateways (paid/external) keep the full catalog of models as
// discovered today; a kind=rig gateway lists EXACTLY ONE model — the
// one the rig currently holds. The enabled / external kill-switch /
// class rules stay untouched: they are per-request admission decisions
// applied by the callers (proxy.serveModels, the status projection),
// never by this projection.
//
// The hidden-models filter (owner decision 2026-12-30) sits on top of
// the projection: the models listed in the gateway's hidden_models
// config disappear from the listing (a gateway may carry several
// aliases of the same physical model). Hiding is a listing filter, NOT
// an admission rule — routing keeps working for hidden ids; see
// ModelHidden.

package upstream

import (
	"strings"

	"llm-hub/internal/config"
)

// ModelHidden reports whether one model id of the gateway is in the
// gateway's hidden_models list. Entries match either the bare model id
// or the qualified «gateway/model» id — both forms hide the same model
// on this gateway. Exported for the listing consumers: hiding removes
// a model from GET /v1/models and from the dashboard projection, never
// from the routing admission (a hidden model keeps working when
// requested by its exact id).
func ModelHidden(gw config.Gateway, modelID string) bool {
	if len(gw.HiddenModels) == 0 || modelID == "" {
		return false
	}
	qualified := gw.ID + "/" + modelID
	for _, h := range gw.HiddenModels {
		h = strings.TrimSpace(h)
		if h == "" {
			continue
		}
		if h == modelID || h == qualified {
			return true
		}
	}
	return false
}

// dropHidden applies the hidden_models filter to a projection result:
// the hidden models disappear, everything else keeps its order and
// shape. A gateway without a hidden list returns the slice untouched —
// the no-configuration path neither allocates nor changes anything.
func dropHidden(gw config.Gateway, models []ModelInfo) []ModelInfo {
	if len(gw.HiddenModels) == 0 {
		return models
	}
	out := make([]ModelInfo, 0, len(models))
	for _, m := range models {
		if ModelHidden(gw, m.ID) {
			continue
		}
		out = append(out, m)
	}
	return out
}

// ProjectActive returns the models of one gateway as the hub lists
// them: the active-only projection below minus the gateway's hidden
// models (owner decision 2026-12-30). A nil Discovery lists nothing
// (the feature degrades silently, like every other discovery consumer).
//
// Non-rig gateways (including the external ones) keep the full
// discovered catalog, unchanged: the §8.1 cache as it stands — minus
// the hidden models.
//
// A rig gateway keeps exactly one model, selected in this order
// (owner decision 2026-12-30):
//
//  1. the resolved state poll (state_url, refreshed on the discovery
//     cadence): the loaded model — taken from the discovered list so
//     the context_length survives, or a bare entry when the list has
//     not seen it yet. A resolved state with an empty model (engine
//     down, still loading) lists ZERO rig models.
//  2. the state fetch failed (TLS/timeout/5xx) or state_url is not
//     configured: the discovered Strata list, gated by gateway health —
//     a down gateway means the engine is down, which lists ZERO rig
//     models.
//  3. a discovered list with several models keeps the one probes last
//     saw healthy (facts.LastHealthy); when no probe of the gateway
//     ever succeeded it keeps the first model.
//
// The hidden filter applies to the projected result, never as a
// substitute: when the single projected rig model is hidden the
// projection lists ZERO models (the rig holds it — it stays routable,
// it is only not listed).
func (d *Discovery) ProjectActive(gw config.Gateway, facts ProjectionFacts) []ModelInfo {
	return dropHidden(gw, d.projectActive(gw, facts))
}

func (d *Discovery) projectActive(gw config.Gateway, facts ProjectionFacts) []ModelInfo {
	if d == nil {
		return nil
	}
	if gw.Kind != "rig" {
		// External gateways and every other kind: the full catalog as
		// discovered today, unchanged.
		list, ok := d.List(gw.ID)
		if !ok {
			return nil // never polled yet: nothing to list (§8.1)
		}
		return list.Models
	}
	if st, ok := d.activeOf(gw.ID); ok && st.Resolved {
		if st.Model == "" {
			return nil // the engine holds no loaded model
		}
		return []ModelInfo{d.modelInfoFor(gw.ID, st.Model)}
	}
	// Fallback order (owner decision 2026-12-30): the state fetch
	// failed or state_url is not configured — the discovered list,
	// gated by gateway health.
	if facts.GatewayDown {
		return nil // engine down ⇒ zero rig models
	}
	list, ok := d.List(gw.ID)
	if !ok || len(list.Models) == 0 {
		return nil // never polled (or polled empty): nothing to project
	}
	if len(list.Models) == 1 {
		return list.Models
	}
	// Several discovered models: keep the one probes last saw healthy,
	// else the first.
	if facts.LastHealthy != "" {
		for _, m := range list.Models {
			if m.ID == facts.LastHealthy {
				return []ModelInfo{m}
			}
		}
	}
	return list.Models[:1]
}

// modelInfoFor returns the discovered ModelInfo of a model id, or a
// bare entry when the discovered list does not carry it (the state
// poll resolved a model the /models list has not seen yet).
func (d *Discovery) modelInfoFor(gatewayID, modelID string) ModelInfo {
	if list, ok := d.List(gatewayID); ok {
		for _, m := range list.Models {
			if m.ID == modelID {
				return m
			}
		}
	}
	return ModelInfo{ID: modelID}
}
