"""uvicorn access-log filter for the dashboard's poll endpoints.

Every open tab polls a handful of status endpoints a few times per second;
uvicorn's access log turns each hit into a journald + syslog line, so the
rig would spend the journal journaling its own polling. High-frequency
status GETs are dropped from the access log — errors (4xx/5xx) on them and
every action, login and page load stay logged."""
import logging

_SKIP = (
    "/api/vpn/status",
    "/api/comfy/status",
    "/api/term/sessions",
    "/api/models",
    "/api/stats",
)


class PollFilter(logging.Filter):
    """Drop access lines for the poll endpoints, keep their errors."""

    def filter(self, record: logging.LogRecord) -> bool:
        msg = record.getMessage()
        if not any(p in msg for p in _SKIP):
            return True
        code = getattr(record, "status_code", None)
        return code is None or code < 400