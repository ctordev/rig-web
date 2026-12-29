# llm-hub — agent map

How agent CLIs connect to the hub and how agent classes route to model
tiers (plan §7.4, §5.3 `agent_routing`). This document is the recommended
default map; the hub itself reads only your configuration, never an agent
CLI's configuration (plan §1.1).

## Tiers

Tiers are ordinary aliases (`smart`, `balanced`, `fast`) with their own
chains and balancing; they appear in `/v1/models` as ordinary models, so
agent rules can reference them directly. The tiers themselves are defined
in the hub configuration (`aliases`); this map only says which tier each
agent class should use.

## Recommended class → tier defaults

| Agent class | Tier | Rationale |
| --- | --- | --- |
| `scout` (research, read-only exploration) | `smart` | research quality pays off |
| `rework` (implementers) | `balanced` | most work; balancing and failover matter |
| `verify` (verifiers) | `balanced` | independent check on capable models |
| `release` (releaser, simple tasks) | `fast` | short, mechanical work |

This is the recommended default map of plan §7.4 (scouts → `smart`,
implementers and the verifier → `balanced`, the releaser and simple tasks
→ `fast`), expressed as the `class_default_alias` map:

```json
"class_default_alias": {
  "scout": "smart",
  "rework": "balanced",
  "verify": "balanced",
  "release": "fast"
}
```

An `agent_registry` maps known agent names (the body `user` field) to
tiers, e.g. `{"explore": "smart", "general": "balanced"}`.

## Resolvers

`agent_routing.resolvers` is a list; list order = priority; any can be
removed; an empty list disables routing (plan §7.4):

1. `header_class` — header `X-Hub-Agent-Class: <class>`; the class is
   looked up in `class_default_alias`.
2. `header_tier` — header `X-Hub-Tier: <tier>`; the tier is an alias id,
   used directly.
3. `token_class` — the proxy token resolves to a class
   (`proxy_tokens[].class`), then the same class → tier map applies.
4. `user_agent` — the `user` field of the body as an agent name, looked up
   in `agent_registry`.

Resolution rules that matter when wiring clients:

- An explicit model (`gateway/model` or an exact alias id) always wins — a
  deliberate client choice is never redirected.
- A resolver that hits substitutes the tier alias; from there the normal
  flow (balancing, affinity, failover) applies.
- Unknown class, tier or agent name falls back silently to the model as
  requested — a request never fails on routing.
- The resolved class is written to the journal and carried on the session,
  so per-agent-class statistics work out of the box.

## Agent CLI wiring notes

- Point the CLI's OpenAI provider at `baseURL https://<host>:8095/v1` with
  a proxy token as `apiKey` (see `deploy/README.md`, «Client connection»).
- Prefer `token_class`: issue one proxy token per class
  (`proxy_tokens[].class`) — 0600 files outside the repository, masked in
  the API, managed via `/api/routing/tokens`. No client-side header
  configuration is needed, and the token itself identifies the class.
- If the CLI can set custom headers, `header_class` works with a single
  shared token: send `X-Hub-Agent-Class: scout|rework|verify|release`.
  `X-Hub-Tier` bypasses the class map and picks a tier alias directly.
- If the CLI sends a stable `user` field, register the agent name in
  `agent_registry` instead of issuing per-class tokens.
- `allow_classes` of a gateway is checked before routing into it: a request
  whose resolved class is not in the list skips that gateway (e.g. restrict
  a paid/external gateway to `scout`); a request with no resolved class
  bypasses the check. Class tokens see only their permitted gateways in
  `/v1/models`.
- The hub does not read the agent CLI's configuration; all wiring
  (baseURL, apiKey, headers, `user` field) happens on the CLI side.
