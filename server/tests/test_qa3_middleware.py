#!/usr/bin/env python3
"""LocalNetOnly / SameOriginWrites via custom ASGI scopes.

No socket is opened: scopes are constructed directly, so a foreign peer and
an IPv4-mapped IPv6 peer are deterministic.
"""
import ast
import ipaddress
import json
import logging
import os
import socket
import time
import types
import unittest
from pathlib import Path
from unittest import mock
from urllib.parse import urlsplit

import _bootstrap

_bootstrap.ensure_test_env()

import config  # noqa: E402
import psutil  # noqa: E402
from fastapi.responses import JSONResponse, PlainTextResponse  # noqa: E402
from harness import call_asgi, http_asgi, http_scope, ws_scope  # noqa: E402


def _load_middleware_namespace():
    """Execute the middleware definitions from middleware.py without its
    imports.

    app.py imports every collector at module import; extracting just the ASGI
    classes avoids depending on unrelated, concurrently edited collectors.
    """
    path = _bootstrap.SERVER_DIR / "middleware.py"
    tree = ast.parse(path.read_text(encoding="utf-8"), filename=str(path))
    keep_funcs = {
        "_normalize_ip", "_host_and_port", "_is_loopback_host",
        "_iface_host", "_static_allowed_hosts", "_allowed_hosts",
        "_host_allowed", "_allowed_nets",
    }
    keep_classes = {"LocalNetOnly", "SameOriginWrites"}
    keep_assign = {
        "_MUTATING_METHODS", "_SAFE_FETCH_SITES", "_STATIC_ALLOWED_HOSTS",
        "_IFACE_ALLOWED_HOSTS", "_IFACE_ALLOWED_TTL_SEC",
    }
    body = []
    for node in tree.body:
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)) \
                and node.name in keep_funcs:
            node.decorator_list = []
            body.append(node)
        elif isinstance(node, ast.ClassDef) and node.name in keep_classes:
            body.append(node)
        elif isinstance(node, ast.Assign) and any(
                isinstance(t, ast.Name) and t.id in keep_assign
                for t in node.targets):
            body.append(node)
        elif isinstance(node, ast.AnnAssign) and isinstance(
                node.target, ast.Name) and node.target.id in keep_assign:
            body.append(node)
    module = ast.Module(body=body, type_ignores=[])
    ast.fix_missing_locations(module)
    ns = {
        "ipaddress": ipaddress, "json": json, "logging": logging, "os": os,
        "socket": socket, "time": time, "psutil": psutil, "config": config,
        "JSONResponse": JSONResponse, "PlainTextResponse": PlainTextResponse,
        "urlsplit": urlsplit,
    }
    exec(compile(module, str(path), "exec"), ns)
    return types.SimpleNamespace(**ns)


try:
    import app as app_module  # noqa: E402,F811
except Exception:
    # Fallback: exercise the real class source without importing unrelated
    # collectors (app.py may be mid-edit by concurrent work).
    app_module = _load_middleware_namespace()


async def _ok_app(scope, receive, send):
    if scope["type"] == "http":
        await send({"type": "http.response.start", "status": 204, "headers": []})
        await send({"type": "http.response.body", "body": b""})
    else:
        await send({"type": "websocket.accept"})


def _nets(*cidrs):
    return [ipaddress.ip_network(c) for c in cidrs]


class LocalNetOnlyTests(unittest.TestCase):
    def test_foreign_http_peer_gets_403(self):
        mw = app_module.LocalNetOnly(_ok_app, _nets("192.168.1.0/24",
                                                   "127.0.0.0/8", "::1/128"))
        status, _headers, body = http_asgi(
            mw, http_scope(peer=("203.0.113.9", 5555)))
        self.assertEqual(status, 403)
        self.assertIn(b"only local network", body)

    def test_foreign_websocket_peer_gets_close_1008(self):
        mw = app_module.LocalNetOnly(_ok_app, _nets("192.168.1.0/24",
                                                   "127.0.0.0/8", "::1/128"))
        messages = call_asgi(mw, ws_scope(peer=("203.0.113.9", 5555)))
        self.assertEqual(messages[0], {"type": "websocket.close", "code": 1008})

    def test_ipv4_mapped_ipv6_loopback_is_normalised(self):
        mw = app_module.LocalNetOnly(_ok_app, _nets("127.0.0.0/8", "::1/128"))
        status, _headers, _body = http_asgi(
            mw, http_scope(peer=("::ffff:127.0.0.1", 5555)))
        self.assertEqual(status, 204)
        messages = call_asgi(
            mw, ws_scope(peer=("::ffff:127.0.0.1", 5555)))
        self.assertEqual(messages[0], {"type": "websocket.accept"})

    def test_invalid_cidr_fails_fast_with_variable_name(self):
        with mock.patch.object(app_module.config, "ALLOWED_NETS",
                               "192.168.1.0/24,not-a-cidr"):
            with self.assertRaises(SystemExit) as caught:
                app_module._allowed_nets()
        self.assertIn("RIG_WEB_ALLOWED_NET", str(caught.exception))
        self.assertIn("not-a-cidr", str(caught.exception))


class SameOriginWritesTests(unittest.TestCase):
    def setUp(self):
        self.mw = app_module.SameOriginWrites(_ok_app)

    def test_foreign_origin_write_is_refused(self):
        status, _headers, _body = http_asgi(
            self.mw, http_scope("/api/stats/reset", "POST", host="localhost",
                                headers={"Origin": "http://evil.example"}))
        self.assertEqual(status, 403)

    def test_cross_site_fetch_metadata_is_refused(self):
        status, _headers, _body = http_asgi(
            self.mw, http_scope("/api/stats/reset", "POST", host="localhost",
                                headers={"Sec-Fetch-Site": "cross-site"}))
        self.assertEqual(status, 403)

    def test_same_origin_websocket_is_allowed(self):
        messages = call_asgi(
            self.mw, ws_scope(host="localhost:8090",
                              headers={"Origin": "http://localhost:8090"}))
        self.assertEqual(messages[0], {"type": "websocket.accept"})

    def test_foreign_host_read_is_refused(self):
        status, _headers, _body = http_asgi(
            self.mw, http_scope("/api/state", "GET", host="evil.example"))
        self.assertEqual(status, 403)

    def test_websocket_rejection_is_ws_close_not_http_response(self):
        messages = call_asgi(
            self.mw, ws_scope(host="localhost:8090",
                              headers={"Origin": "http://evil.example"}))
        self.assertTrue(messages, "middleware sent no ASGI message")
        self.assertEqual(messages[0].get("type"), "websocket.close")
        self.assertEqual(messages[0].get("code"), 1008)


class AllowedHostsConfigTests(unittest.TestCase):
    def test_static_allowed_hosts_read_config(self):
        # RIG_WEB_ALLOWED_HOSTS is read through config.py (the single env
        # layer), not os.environ inside app.py
        with mock.patch.object(config, "ALLOWED_HOSTS",
                               "rig.example, Extra.Example ,"):
            hosts = app_module._static_allowed_hosts()
        self.assertIn("rig.example", hosts)
        self.assertIn("extra.example", hosts)
        # the static core is always there
        self.assertIn("localhost", hosts)
        self.assertIn("127.0.0.1", hosts)


def _saddr(family, address):
    return types.SimpleNamespace(family=family, address=address)


class HostAllowlistRegressionTests(unittest.TestCase):
    """The Host allowlist must not be narrower than the network check:
    interface addresses of both families and the whole loopback."""

    def setUp(self):
        self.mw = app_module.SameOriginWrites(_ok_app)
        self._globals = app_module._allowed_hosts.__globals__
        saved = self._globals["_IFACE_ALLOWED_HOSTS"]
        self.addCleanup(lambda: self._globals.__setitem__(
            "_IFACE_ALLOWED_HOSTS", saved))

    def _stub_ifaces(self, entries):
        """Force the dynamic cache to rebuild from a stubbed interface list."""
        self._globals["_IFACE_ALLOWED_HOSTS"] = (0.0, frozenset())
        return mock.patch.object(psutil, "net_if_addrs",
                                 return_value={"eth0": list(entries)})

    def _get(self, host):
        return http_asgi(self.mw, http_scope("/api/state", host=host))[0]

    def test_ipv6_interface_address_passes_host_check(self):
        with self._stub_ifaces([_saddr(socket.AF_INET6, "2001:db8::10")]):
            self.assertEqual(self._get("[2001:db8::10]"), 204)

    def test_ipv6_scope_id_is_stripped_from_the_allowlist(self):
        with self._stub_ifaces([_saddr(socket.AF_INET6, "fe80::1%eth0")]):
            self.assertIn("fe80::1", app_module._allowed_hosts())
            self.assertEqual(self._get("[fe80::1]"), 204)

    def test_loopback_beyond_dot_one_passes(self):
        # LocalNetOnly passes the whole 127.0.0.0/8, so the Host check must
        # not reject 127.0.0.2 either
        for host in ("127.0.0.2", "127.42.7.9"):
            with self.subTest(host=host):
                self.assertEqual(self._get(host), 204)
        # IPv4-mapped loopback normalises to plain IPv4 before the check
        self.assertTrue(app_module._host_allowed("::ffff:127.0.0.7"))

    def test_unknown_non_loopback_ip_is_refused(self):
        with self._stub_ifaces([_saddr(socket.AF_INET, "192.168.1.50")]):
            self.assertEqual(self._get("203.0.113.9"), 403)
            self.assertEqual(self._get("192.168.1.50"), 204)


if __name__ == "__main__":
    unittest.main(verbosity=2)
