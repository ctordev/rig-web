"""Shared helpers for the journal's audit lines.

``_client_host`` is used by the app.py handlers (stats reset, model
start/stop, comfy, term) and by power.py (POST /api/power), so it lives in
its own micro-module without a dependency on app — no cyclic import.
``_audit_safe`` is the single log-value sanitizer for every audit sink:
app.py, relay.py and strata_ctl.py all import it from here.
"""
import unicodedata

_STRIP_CATEGORIES = frozenset(("Cc", "Cf", "Zl", "Zp"))


def _audit_safe(value: str) -> str:
    """Single-line rendering of an attacker/hub-influenced log value: strip
    Unicode categories Cc (C0, DEL and C1 controls, U+0085 included), Cf
    (bidi and format controls), Zl (U+2028) and Zp (U+2029). Ordinary ASCII
    characters, ids included, render byte-identically."""
    return "".join(c for c in value
                   if unicodedata.category(c) not in _STRIP_CATEGORIES)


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
