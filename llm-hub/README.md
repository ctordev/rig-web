# llm-hub

A local LLM hub: an OpenAI-compatible endpoint on the local host that routes
requests to configurable gateways (external services and a local rig), with
health monitoring and failover, usage statistics and speeds, a web UI for
settings and statistics, an Android monitor app, and remote monitor access
through a shared external relay (an outbound tunnel; no inbound ports opened
on the LAN).

Status: planning (development not started). The full work plan is in
[docs/PLAN.md](docs/PLAN.md).
