"""uvicorn access-log filter for the dashboard's poll endpoints.

Every open tab polls a handful of status endpoints a few times per second;
uvicorn's access log turns each hit into a journald + syslog line, so the
rig would spend the journal journaling its own polling. High-frequency
status GETs are dropped from the access log — errors (4xx/5xx) on them and
every action, login and page load stay logged.

The records arrive from uvicorn's HTTP protocols still unformatted:
h11_impl/httptools_impl/zttp_h2 call
``access_logger.info('%s - "%s %s HTTP/%s" %d', client_addr, method, path,
http_version, status)``, so method/path/status live in ``record.args``.
The old filter read a ``status_code`` attribute that only AccessFormatter
creates — on a COPY of the record inside formatMessage (uvicorn/logging.py),
which runs after Logger.handle(), i.e. after the filters; getattr on the
original record was always None and nothing was ever dropped. Records
without the 5-tuple args fall back to the formatted message; anything that
matches neither (uvicorn's WebSocket lines, foreign loggers) is kept."""
import logging
import re

# The exact endpoints the UI polls, compared against the path with the query
# string stripped.  Exact matching on purpose: a prefix match used to swallow
# the low-frequency GETs that share a prefix (/api/stats/prices,
# /api/models/<id>/log, /api/models/<id>/settings) and hide them from the
# access log for no reason.
_SKIP = (
    "/api/state",
    "/api/vpn/status",
    "/api/comfy/status",
    "/api/term/sessions",
    "/api/models",
    "/api/stats",
)

# The formatted form of an access line: «127.0.0.1:52344 - "GET /api/stats?
# window=day HTTP/1.1" 200». For records that carry no args.
_LINE_RE = re.compile(
    r'"(GET|POST|PUT|DELETE|PATCH|HEAD) (\S+) HTTP/[\d.]+" (\d{3})')


def _endpoint(path: str) -> str:
    """The path without query/fragment: «/api/stats?window=day» -> «/api/stats»."""
    cut = len(path)
    for sep in ("?", "#"):
        idx = path.find(sep)
        if 0 <= idx < cut:
            cut = idx
    return path[:cut]


def _access_line(record: logging.LogRecord):
    """(method, path, status) of a uvicorn access record, or None when the
    record is not one we can read."""
    args = record.args
    if isinstance(args, tuple) and len(args) == 5:
        method, path, status = args[1], args[2], args[4]
        if (isinstance(method, str) and isinstance(path, str)
                and isinstance(status, int) and not isinstance(status, bool)):
            return method, path, status
    match = _LINE_RE.search(record.getMessage())
    if match:
        return match.group(1), match.group(2), int(match.group(3))
    return None


class PollFilter(logging.Filter):
    """Drop access lines for the poll endpoints, keep their errors."""

    def filter(self, record: logging.LogRecord) -> bool:
        line = _access_line(record)
        if line is None:
            return True  # not a readable access line: never drop on a guess
        method, path, status = line
        # only the read-only poll GETs go; every mutation (POST/PUT/...) and
        # every 4xx/5xx stays in the journal even on a poll endpoint
        if (method in ("GET", "HEAD") and status < 400
                and _endpoint(path) in _SKIP):
            return False
        return True
