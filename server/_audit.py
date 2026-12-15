"""Общий хелпер audit-строк журнала (R3: вынос без изменения поведения).

``_client_host`` используют и хендлеры, оставшиеся в app.py (stats reset,
start/stop моделей, comfy, term), и переехавший в power.py POST /api/power,
поэтому он живёт в отдельном микро-модуле: ни app, ни power его не
дублируют, а циклического импорта нет (модуль не зависит от app).
"""


def _client_host(request) -> str:
    """Peer host for the audit lines. Handlers that tests call directly have
    no ASGI scope behind them — «?» instead of an AttributeError."""
    client = getattr(request, "client", None)
    return client.host if client else "?"
