"""B17/N17 regression: the SSE hub caps concurrent subscribers.

subscribe() used to append unconditionally; it now refuses beyond a NAMED
CONSTANT cap (not a config key) with the llm-hub shape — the app answers
503 {"error": "sse_clients_max"} (cf. llm-hub hub/internal/events/hub.go).
The cap is read at call time, so a test can shrink it; the endpoint test
fills the hub to the real cap and pins the 503 shape.
"""
import json
import unittest
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

import config  # noqa: E402
import events  # noqa: E402
from harness import http_asgi, http_scope  # noqa: E402

import app as app_module  # noqa: E402


class SubscribeCapTests(unittest.TestCase):
    def test_subscribe_beyond_the_cap_is_refused(self):
        hub = events.Hub()
        with mock.patch.object(events, "SSE_CLIENTS_MAX", 2):
            first, second = hub.subscribe(), hub.subscribe()
            with self.assertRaises(events.SseClientsMaxError):
                hub.subscribe()  # cap+1: refused, nothing registered
            self.assertEqual(len(hub._subscribers), 2)
            hub.unsubscribe(first)
            third = hub.subscribe()  # a freed slot admits the next client
            self.assertEqual(len(hub._subscribers), 2)
            hub.unsubscribe(second)
            hub.unsubscribe(third)

    def test_cap_is_a_named_constant_not_a_config_key(self):
        self.assertIsInstance(events.SSE_CLIENTS_MAX, int)
        self.assertGreater(events.SSE_CLIENTS_MAX, 0)
        self.assertFalse(hasattr(config, "SSE_CLIENTS_MAX"))
        self.assertEqual([k for k in vars(config) if "SSE_CLIENTS" in k], [])


class EventsEndpointCapTests(unittest.TestCase):
    def test_full_hub_answers_503_sse_clients_max(self):
        hub = events.hub  # the singleton app.py serves
        queues = [hub.subscribe() for _ in range(events.SSE_CLIENTS_MAX)]
        try:
            status, _headers, body = http_asgi(
                app_module.app, http_scope("/api/events"))
            self.assertEqual(status, 503)
            payload = json.loads(body)
            self.assertEqual(payload["error"], "sse_clients_max")
            self.assertEqual(payload["message"],
                             "too many concurrent SSE clients")
        finally:
            for q in queues:
                hub.unsubscribe(q)


if __name__ == "__main__":
    unittest.main()
