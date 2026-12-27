"""Shared helper for the journal's audit lines.

``_client_host`` is used by the app.py handlers (stats reset, model
start/stop, comfy, term) and by power.py (POST /api/power), so it lives in
its own micro-module without a dependency on app — no cyclic import.
"""


def _client_host(request) -> str:
    """Peer host for the audit lines. A request dispatched through the relay
    tunnel carries the real kiosk IP the hub saw in scope["extensions"]
    (rigweb.relay_peer_ip, validated by the dispatcher — plan D9); without
    it the TCP peer answers. Handlers that tests call directly have no ASGI
    scope behind them — «?» instead of an AttributeError."""
    scope = getattr(request, "scope", None) or {}
    peer = (scope.get("extensions") or {}).get("rigweb.relay_peer_ip")
    if peer:
        return peer
    client = getattr(request, "client", None)
    return client.host if client else "?"
