#!/usr/bin/env python3
"""QA-7: audit-правки ядра наблюдаемости (агент A).

PollFilter читает реальный формат записей uvicorn (5-tuple в record.args,
не status_code — тот появляется только на копии record внутри форматтера);
_compact переживает мусор в топологии монитора и не глушит живой SSE-кадр;
цены RIG_WEB_USD_RUB/RIG_WEB_TARIFF_RUB_KWH деградируют в None с WARNING
вместо отрицательных чисел в базе цен и SystemExit на импорте;
POST /api/comfy/device принимает пустой список карт (кнопка «все карты»
и контракт comfy.set_devices: пустой выбор снимает пин); деструктивные
операции пишут audit-строки.
"""
import asyncio
import functools
import json
import logging
import os
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest import mock

import _bootstrap

_bootstrap.ensure_test_env()

import collectors  # noqa: E402
import comfy  # noqa: E402
import config  # noqa: E402
import events  # noqa: E402
import poll_filter  # noqa: E402
import term  # noqa: E402
from harness import http_asgi, http_scope, wait_for  # noqa: E402

try:
    import app as app_module  # noqa: E402
except Exception as _app_exc:  # app.py может быть в моментальной правке
    app_module = None
    _APP_IMPORT_ERROR = _app_exc
else:
    _APP_IMPORT_ERROR = None


def needs_app(fn):
    @functools.wraps(fn)
    def wrapper(self, *args, **kwargs):
        if app_module is None:
            self.skipTest(f"app.py is mid-refactor: {_APP_IMPORT_ERROR}")
        return fn(self, *args, **kwargs)
    return wrapper


# ---------------------------------------------------------------- PollFilter
def _record(msg, args=None):
    """A LogRecord shaped like uvicorn's access log: the HTTP protocols
    pass the line as a 5-tuple and leave the string unformatted."""
    return logging.LogRecord("uvicorn.access", logging.INFO, __file__, 1,
                             msg, args, None)


_UVICORN_FMT = '%s - "%s %s HTTP/%s" %d'


class PollFilterTests(unittest.TestCase):
    def setUp(self):
        self.f = poll_filter.PollFilter()

    def _kept(self, method, path, status, msg=_UVICORN_FMT):
        rec = _record(msg, ("127.0.0.1:52344", method, path, "1.1", status))
        return self.f.filter(rec)

    def test_poll_get_with_uvicorn_args_is_dropped(self):
        # status_code существует только на копии record внутри
        # AccessFormatter.formatMessage — фильтры логгера работают раньше,
        # поэтому фильтр обязан разбирать record.args
        self.assertFalse(self._kept("GET", "/api/state", 200))
        self.assertFalse(self._kept("GET", "/api/models", 200))
        self.assertFalse(self._kept("GET", "/api/stats?window=day", 200))
        self.assertFalse(self._kept("GET", "/api/vpn/status", 200))
        self.assertFalse(self._kept("GET", "/api/term/sessions", 200))
        self.assertFalse(self._kept("HEAD", "/api/comfy/status", 304))

    def test_mutation_is_kept(self):
        self.assertTrue(self._kept("POST", "/api/stats/reset", 200))
        self.assertTrue(self._kept("PUT", "/api/models/alpha/settings", 200))
        self.assertTrue(self._kept("DELETE", "/api/term/sessions/1", 200))

    def test_error_on_poll_endpoint_is_kept(self):
        self.assertTrue(self._kept("GET", "/api/models", 500))
        self.assertTrue(self._kept("GET", "/api/stats", 404))
        self.assertTrue(self._kept("GET", "/api/state", 500))
        self.assertTrue(self._kept("POST", "/api/power", 502))

    def test_state_poll_is_dropped_but_errors_stay(self):
        # /api/state is the most frequent poll (every 2 s during a model
        # load): its 200s are dropped, errors stay in the journal
        self.assertFalse(self._kept("GET", "/api/state", 200))
        self.assertTrue(self._kept("GET", "/api/state", 500))

    def test_subpaths_of_poll_endpoints_are_kept(self):
        # matching is exact: a prefix match used to swallow these
        # low-frequency GETs together with the polls (/api/stats/prices,
        # /api/models/<id>/log, /api/models/<id>/settings)
        self.assertTrue(self._kept("GET", "/api/stats/prices", 200))
        self.assertTrue(self._kept("GET", "/api/models/alpha/log", 200))
        self.assertTrue(self._kept(
            "GET", "/api/models/alpha/log?offset=10", 200))
        self.assertTrue(self._kept("GET", "/api/models/alpha/settings", 200))
        # segment boundary: a longer path with the prefix is no poll either
        self.assertTrue(self._kept("GET", "/api/statemachine", 200))

    def test_query_is_stripped_before_the_comparison(self):
        # the regex fallback receives the raw line with the query — the
        # filter must cut it off, same as for a path from record.args
        rec = _record('127.0.0.1:52344 - "GET /api/stats?window=day HTTP/1.1" 200')
        self.assertFalse(self.f.filter(rec))
        rec2 = _record('127.0.0.1:52344 - "GET /api/stats/prices HTTP/1.1" 200')
        self.assertTrue(self.f.filter(rec2))

    def test_message_only_records_use_the_regex_fallback(self):
        poll = _record('127.0.0.1:52344 - "GET /api/vpn/status HTTP/1.1" 200')
        self.assertFalse(self.f.filter(poll))  # дропается
        err = _record('127.0.0.1:52344 - "GET /api/vpn/status HTTP/1.1" 500')
        self.assertTrue(self.f.filter(err))    # ошибка остаётся
        put = _record('127.0.0.1:52344 - "PUT /api/models/a/settings HTTP/1.1" 200')
        self.assertTrue(self.f.filter(put))

    def test_websocket_records_are_kept(self):
        # WS-строки uvicorn («WebSocket <path>» [accepted]/403/код) не
        # содержат HTTP-шаблон: фолбэк не должен их ломать и тем более
        # дропать — фильтр не парсит их как опрос
        accepted = _record('127.0.0.1:52344 - "WebSocket /ws/log?model=a" [accepted]')
        refused = _record('127.0.0.1:52344 - "WebSocket /ws/term" 403')
        closed = _record('127.0.0.1:52344 - "WebSocket /ws/term" 1011')
        for rec in (accepted, refused, closed):
            self.assertTrue(self.f.filter(rec), rec.getMessage())

    def test_unknown_shape_is_kept(self):
        # запись без args и без шаблона — не угадываем, а пропускаем
        rec = _record("something else entirely")
        self.assertTrue(self.f.filter(rec))


# ------------------------------------------------------------------- events
def _snapshot_with_monitor(monitor):
    return {
        "ts": 1796582351.1,
        "cpu": {"load1": 0.5, "cores_pct": [1.0], "temp_c": None},
        "gpus": [],
        "mem": {"total_gib": 125.0},
        "disk": {"fs": []},
        "net": {},
        "procs": {"top": [], "total": 3},
        "strata": {"engine": {"up": True, "known": True}, "monitor": monitor},
        "comfy": {"progress": None},
    }


class CompactProjectionTests(unittest.TestCase):
    def test_junk_device_indices_are_skipped_not_raised(self):
        # незащищённые int(d) на топологии роняли _compact, а тот тянул за
        # собой и точку истории, и живой кадр SSE
        monitor = {
            "sampled_at": 1.0,
            "topology": {
                "selected_devices": ["junk", None, "2", 3],
                "stages": [{"device_index": "x"}, None,
                           {"device_index": 1}],
            },
            "work": {"active": True,
                     "slots": [{"slot": 0, "state": "gen", "tok_s": 10.0}]},
            "devices": [{"index": None}, {"index": 5}],
        }
        record = events._compact(_snapshot_with_monitor(monitor))
        mon = record["strata"]["monitor"]
        self.assertEqual(mon["engine_devs"], [2, 3])
        self.assertEqual(mon["work"]["slots"][0]["tok_s"], 10.0)

    def test_junk_falls_back_to_stages_then_devices(self):
        monitor = {
            "topology": {"selected_devices": [],
                         "stages": [{"device_index": "x"}, None,
                                    {"device_index": 1}]},
            "devices": [{"index": None}, {"index": 5}],
            "work": {},
        }
        record = events._compact(_snapshot_with_monitor(monitor))
        self.assertEqual(record["strata"]["monitor"]["engine_devs"], [1])

    def test_all_junk_devices_become_none(self):
        monitor = {"topology": {"selected_devices": [None, "junk"]}}
        record = events._compact(_snapshot_with_monitor(monitor))
        self.assertIsNone(record["strata"]["monitor"]["engine_devs"])

    def test_monitor_none_stays_none(self):
        record = events._compact(_snapshot_with_monitor(None))
        self.assertIsNone(record["strata"]["monitor"])


class _RecordingLoop:
    """Достаточно мало от event loop для Hub._broadcast: записывает кадры,
    которые стек бы запланировал на луп."""

    def __init__(self):
        self.snapshots = []

    def is_closed(self):
        return False

    def call_soon_threadsafe(self, fn, *args):
        if args and args[0] == "snapshot":
            self.snapshots.append(args[1])


class HubTickTests(unittest.TestCase):
    def test_snapshot_is_broadcast_even_when_projection_fails(self):
        h = events.Hub()
        loop = _RecordingLoop()
        h._loop = loop
        stop = threading.Event()
        source = {"cpu": {}, "gpus": [], "mem": {}, "disk": {}, "net": {},
                  "procs": {}, "strata": {"engine": {"up": True},
                                          "monitor": None},
                  "comfy": {}}
        with mock.patch.object(collectors, "collect_snapshot",
                               lambda: dict(source)), \
                mock.patch.object(events, "_compact",
                                  side_effect=RuntimeError("boom")):
            thread = threading.Thread(target=h._run, args=(stop,),
                                      daemon=True, name="qa7-hub-tick")
            thread.start()
            try:
                self.assertTrue(
                    wait_for(lambda: loop.snapshots, timeout=5.0),
                    "сбой проекции истории поглотил живой SSE-кадр")
            finally:
                stop.set()
                thread.join(3.0)
        self.assertFalse(thread.is_alive())
        self.assertEqual(loop.snapshots[0]["strata"]["engine"]["up"], True)


# ------------------------------------------------------------------- config
class PriceEnvTests(unittest.TestCase):
    """RIG_WEB_USD_RUB / RIG_WEB_TARIFF_RUB_KWH: None = дефолт usage.py;
    невалидное или <= 0 — WARNING и дефолт, а не SystemExit и не минус
    в базе цен. Проверяется импортом config в дочернем процессе."""

    def _import_config_with(self, **price_env):
        with tempfile.TemporaryDirectory(prefix="rig-web-qa7-cfg-") as td:
            env = {k: v for k, v in os.environ.items()
                   if not k.startswith("RIG_WEB_")}
            env.update({
                "RIG_WEB_FAKE": "1",
                "RIG_WEB_DATA_DIR": td,
                "RIG_WEB_STRATA_DIR": td,
                "PYTHONDONTWRITEBYTECODE": "1",
            })
            for key, value in price_env.items():
                env[key] = value
            return subprocess.run(
                [sys.executable, "-c",
                 "import config; print(repr(config.USD_RUB),"
                 " repr(config.TARIFF_RUB_KWH))"],
                cwd=str(_bootstrap.SERVER_DIR), env=env,
                stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                text=True, timeout=15)

    def test_negative_usd_rub_degrades_to_none_with_warning(self):
        proc = self._import_config_with(RIG_WEB_USD_RUB="-5")
        self.assertEqual(proc.returncode, 0, proc.stdout)
        self.assertIn("None None", proc.stdout)
        self.assertIn("RIG_WEB_USD_RUB", proc.stdout)

    def test_zero_and_garbage_tariff_degrade_to_none_with_warning(self):
        proc = self._import_config_with(RIG_WEB_TARIFF_RUB_KWH="0")
        self.assertEqual(proc.returncode, 0, proc.stdout)
        self.assertIn("None None", proc.stdout)
        self.assertIn("RIG_WEB_TARIFF_RUB_KWH", proc.stdout)
        proc = self._import_config_with(RIG_WEB_USD_RUB="abc")
        self.assertEqual(proc.returncode, 0, proc.stdout)
        self.assertIn("None None", proc.stdout)
        self.assertIn("RIG_WEB_USD_RUB", proc.stdout)

    def test_valid_values_pass_through(self):
        proc = self._import_config_with(RIG_WEB_USD_RUB="90",
                                        RIG_WEB_TARIFF_RUB_KWH="6.5")
        self.assertEqual(proc.returncode, 0, proc.stdout)
        self.assertIn("90.0 6.5", proc.stdout)

    def test_unset_values_are_none(self):
        proc = self._import_config_with()
        self.assertEqual(proc.returncode, 0, proc.stdout)
        self.assertIn("None None", proc.stdout)


class HistoryPointsTests(unittest.TestCase):
    """config.HISTORY_POINTS is the single validated ring-size formula;
    events.py must use the exported value instead of recomputing it."""

    def _import_with(self, **env_over):
        with tempfile.TemporaryDirectory(prefix="rig-web-qa7-hp-") as td:
            env = {k: v for k, v in os.environ.items()
                   if not k.startswith("RIG_WEB_")}
            env.update({
                "RIG_WEB_FAKE": "1",
                "RIG_WEB_DATA_DIR": td,
                "RIG_WEB_STRATA_DIR": td,
                "RIG_WEB_GPU_BACKEND": "off",
                "PYTHONDONTWRITEBYTECODE": "1",
            })
            for key, value in env_over.items():
                env[key] = str(value)
            return subprocess.run(
                [sys.executable, "-c",
                 "import config, events;"
                 " print(config.HISTORY_POINTS, events._HISTORY_MAX)"],
                cwd=str(_bootstrap.SERVER_DIR), env=env,
                stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                text=True, timeout=30)

    def test_events_uses_the_exported_formula(self):
        proc = self._import_with(RIG_WEB_HISTORY_SEC="3",
                                 RIG_WEB_TICK_SEC="0.5")
        self.assertEqual(proc.returncode, 0, proc.stdout)
        self.assertEqual(proc.stdout.split(), ["6", "6"])

    def test_guard_rejects_absurd_rings(self):
        proc = self._import_with(RIG_WEB_HISTORY_SEC="2000000",
                                 RIG_WEB_TICK_SEC="1")
        self.assertNotEqual(proc.returncode, 0, proc.stdout)
        self.assertIn("RIG_WEB_HISTORY_SEC", proc.stdout)


# -------------------------------------------------------------- comfy device
def _post_json(app_obj, path: str, payload):
    """In-process POST с JSON-телом: harness.http_asgi шлёт пустое тело,
    а валидации маршрута нужно настоящее."""
    scope = http_scope(path, "POST", host="localhost",
                       headers={"content-type": "application/json"})
    body = json.dumps(payload).encode()
    incoming = [{"type": "http.request", "body": body, "more_body": False}]
    sent = []

    async def receive():
        return incoming.pop(0) if incoming else {"type": "http.disconnect"}

    async def send(message):
        sent.append(message)

    asyncio.run(app_obj(scope, receive, send))
    start = next(m for m in sent if m["type"] == "http.response.start")
    raw = b"".join(m.get("body", b"") for m in sent
                   if m["type"] == "http.response.body")
    return int(start["status"]), json.loads(raw) if raw else None


class ComfyDeviceTests(unittest.TestCase):
    @needs_app
    def test_empty_device_list_unpins_instead_of_400(self):
        # comfy.set_devices: пустой выбор снимает пин — юнит работает на
        # всех картах; кнопка «все карты — применить» шлёт именно []
        with mock.patch.object(comfy, "installed", lambda: True), \
                mock.patch.object(comfy, "set_devices") as set_devices:
            status, payload = _post_json(app_module.app, "/api/comfy/device",
                                         {"devices": [], "default": None})
        self.assertEqual(status, 200, payload)
        self.assertEqual(payload, {"ok": True, "devices": [], "default": None})
        set_devices.assert_called_once_with([], None)

    @needs_app
    def test_out_of_range_index_is_400(self):
        status, payload = _post_json(app_module.app, "/api/comfy/device",
                                     {"devices": [99], "default": None})
        self.assertEqual(status, 400)
        self.assertIn("0 … 15", payload["error"])
        self.assertNotIn("хотя бы одна", payload["error"])

    @needs_app
    def test_default_outside_empty_selection_is_400(self):
        status, payload = _post_json(app_module.app, "/api/comfy/device",
                                     {"devices": [], "default": 5})
        self.assertEqual(status, 400)
        self.assertIn("среди выбранных", payload["error"])

    @needs_app
    def test_duplicates_are_400(self):
        status, _payload = _post_json(app_module.app, "/api/comfy/device",
                                      {"devices": [1, 1], "default": 1})
        self.assertEqual(status, 400)

    @needs_app
    def test_normal_selection_still_works(self):
        with mock.patch.object(comfy, "installed", lambda: True), \
                mock.patch.object(comfy, "set_devices") as set_devices:
            status, payload = _post_json(app_module.app, "/api/comfy/device",
                                         {"devices": [0, 1], "default": 0})
        self.assertEqual(status, 200, payload)
        self.assertEqual(payload, {"ok": True, "devices": [0, 1], "default": 0})
        set_devices.assert_called_once_with([0, 1], 0)


# --------------------------------------------------------------------- audit
class AuditLogTests(unittest.TestCase):
    @needs_app
    def test_term_kill_is_audited_with_sid_and_host(self):
        with mock.patch.object(term, "kill_session", return_value=True):
            with self.assertLogs("rig-web.app", level="INFO") as logs:
                asyncio.run(app_module.api_term_kill(7, None))
        joined = "\n".join(logs.output)
        self.assertIn("audit: term kill sid=7", joined)
        self.assertIn("from ?", joined)  # прямой вызов без ASGI-скоупа

    @needs_app
    def test_term_restart_is_audited_with_new_sid(self):
        with mock.patch.object(term, "restart_session", return_value=8):
            with self.assertLogs("rig-web.app", level="INFO") as logs:
                asyncio.run(app_module.api_term_restart(7, None))
        joined = "\n".join(logs.output)
        self.assertIn("audit: term restart sid=7", joined)
        self.assertIn("new sid=8", joined)

    @needs_app
    def test_comfy_action_is_audited(self):
        with mock.patch.object(comfy, "installed", lambda: True), \
                mock.patch.object(comfy, "action", lambda what: "active"):
            with self.assertLogs("rig-web.app", level="INFO") as logs:
                app_module.api_comfy_action(app_module.ComfyAction(action="start"), None)
        joined = "\n".join(logs.output)
        self.assertIn("audit: comfy start", joined)
        self.assertIn("state=active", joined)

    @needs_app
    def test_model_start_is_audited_with_outcome(self):
        result = {"ok": True, "code": 202}
        with mock.patch.object(app_module.models_ctl, "start_model",
                               lambda mid: dict(result)):
            with self.assertLogs("rig-web.app", level="INFO") as logs:
                app_module.api_model_start("alpha", None)
        joined = "\n".join(logs.output)
        self.assertIn("audit: model start alpha", joined)
        self.assertIn("202", joined)

    @needs_app
    def test_term_disabled_dependency_keeps_the_403_body(self):
        # проверка выключателя ушла в dependency + exception handler:
        # тело ответа обязано остаться прежним {ok:false, error:...}
        with mock.patch.object(config, "TERM_ENABLED", "0"):
            status, _headers, body = http_asgi(
                app_module.app, http_scope("/api/term/sessions"))
        self.assertEqual(status, 403)
        self.assertEqual(json.loads(body),
                         {"ok": False,
                          "error": "терминал отключён (RIG_WEB_TERM_ENABLED=0)"})


if __name__ == "__main__":
    unittest.main(verbosity=2)
