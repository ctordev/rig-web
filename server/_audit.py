"""Общий хелпер audit-строк журнала.

``_client_host`` используют хендлеры app.py (stats reset, start/stop моделей,
comfy, term) и power.py (POST /api/power), поэтому он живёт в отдельном
микро-модуле без зависимости от app — циклического импорта нет.
"""


def _client_host(request) -> str:
    """Peer host for the audit lines. Handlers that tests call directly have
    no ASGI scope behind them — «?» instead of an AttributeError."""
    client = getattr(request, "client", None)
    return client.host if client else "?"
