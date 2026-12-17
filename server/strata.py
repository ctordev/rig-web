"""Strata model management: list starters, start/stop, engine state.

Read-only towards the Strata directory (starters, configs; the stop script
only when RIG_WEB_STOP_SCRIPT names one — the default stop is native,
server/rigstop.py). In fake mode start/stop do nothing and answer
{"ok": true, "fake": true}.
"""
import json
import logging
import os
import re
import signal
import subprocess
import tempfile
import threading
import time
from pathlib import Path

import config
import lastmodel
import rigstop
import starter_args
# fake-mode fixtures, shared with collectors/strata.py and the smoke tests
from fakes import _FAKE_CURRENT, _FAKE_MODELS

# Журнал автозапуска (rig-web namespace): итог одного прохода при старте
# демона — строка в journalctl, по которой видно, что произошло на риге.
_log = logging.getLogger("rig-web.strata")

# Every spelling that occurs in the starters: `--config path` and `--config=path`
# (the = form used to be missed, silently yielding context/parallel = 0), plus
# the setup-generated form that quotes every exec argument on its own —
# `--config "path"` and `"--config" "path"` (the fully quoted flag kept the
# config from being found at all, so inkling/ultra showed context/parallel 0).
# K1: the flag must end at its boundary — `--configuration=<path>` used to
# match and yield a garbage path — and a quoted path may contain spaces, which
# the bare regex cannot express; the quoted form is tried first. Both keep
# group(1) = the path (the smoke parser check reads group(1) directly).
_CONFIG_RE_QUOTED = re.compile(
    r"""(?<![\w-])--config(?![\w-])["']?\s*=?\s*"""
    r"""["']([^"']*strata-[^"']*\.json)["']""")
_CONFIG_RE = re.compile(
    r"""(?<![\w-])--config(?![\w-])["']?\s*=?["']?\s*"""
    r"""([^\s"']*strata-[^\s"']*\.json)""")

# The events hub ticks at 2 Hz and _conf_for_model() resolves the running
# model through find_model() -> list_models(); a 3 s cache keeps the starter
# directory scan off the hot path (the `models` SSE poll is 5 s anyway).
_LIST_CACHE_SEC = 3.0
_LIST_CACHE = {"ts": 0.0, "data": None}

# ---------------------------------------------------- start/stop serialization
# The engine is visible only through /v1/models, which does not know about
# a model for its whole load (40-120 s) and sits behind caches (1 s engine,
# 3 s list). Without mutual exclusion: a second start in that window ran a
# second starter whose rig-stop.sh killed the first load right after the
# API had answered 202; a stop in the window was refused with 409 although
# rig-stop.sh is the ONLY way to abort a load; and a start a few seconds
# after readiness killed the freshly loaded model on a stale "down". One
# lock guards the registry below plus an uncached engine check, making the
# decide-and-launch step atomic against every other start/stop call.
_ctl_lock = threading.Lock()
# model_id -> monotonic ts of the accepted start request; cleared by the
# watcher when the load resolves, by stop_model, or by the TTL below
_starting: dict[str, float] = {}
# A load takes 40-120 s on the reference rig; the TTL only bounds an entry
# whose starter died silently — stop_model clears the entry explicitly, it
# is not a timer. RIG_WEB_STARTING_TTL_SEC raises it for slower hardware.
_STARTING_TTL_SEC = config.STARTING_TTL_SEC
# model_id -> monotonic ts of the rig-stop.sh run in flight. The guard is
# installed under the lock BEFORE the script starts and dropped in finally:
# with the lock released for the run, a failing rig-stop.sh used to leave
# neither a load guard nor a running script guard, so a parallel start could
# launch a starter into a half-killed engine.
_stopping: dict[str, float] = {}
# the stop script kills the engine and waits for it to go; 90 s is its
# budget on the reference rig (RIG_WEB_STOP_TIMEOUT_SEC adapts), the TTL
# only bounds an entry whose process died without its finally (service
# killed mid-stop), it is not a timer.
_STOP_TIMEOUT_SEC = config.STOP_TIMEOUT_SEC
_STOPPING_TTL_SEC = _STOP_TIMEOUT_SEC + 30.0
# model_id -> Popen запущенного стартера.  Объект держим, чтобы
# наблюдатель (_watch_start) пожинать его poll'ом (WNOHANG) по ходу
# наблюдения за загрузкой.  Выброшенный без wait Popen висел зомби до
# переиспользования: в CPython 3.11 Popen.__del__ поллит лишь один раз при
# уничтожении объекта — а стартер в тот момент ещё жив (запущен секунду
# назад), и после этого его никто не пожинать.
# C1/C2: этот Popen — прямой потомок rig-web и лидер сессии/процесс-группы
# всей цепочки стартера (см. start_model), поэтому его poll() достоверно
# отражает жизнь стартера, а его pid — pgid, который stop_model убивает при
# остановке загрузки.
_start_procs: dict[str, subprocess.Popen] = {}

# The fake-mode fixtures (_FAKE_MODELS, _FAKE_CURRENT) live in fakes.py —
# the single source shared with collectors/strata.py::_fake and the smoke
# tests; they are imported above.


def _model_id_from_starter(starter_name: str) -> str:
    """run-qwen4-256k-p16.sh -> qwen4-256k-p16 (used as model id fallback)."""
    return starter_name[len("run-"):-len(".sh")] if starter_name.startswith("run-") \
        else Path(starter_name).stem


def _family_of(model_id: str) -> str:
    """Model family = first token of the id: qwen4-… -> qwen4."""
    return (model_id or "").split("-", 1)[0] or "?"


def _parse_config(path: Path) -> dict:
    """Extract model_name, parallel and the context flag from a strata config JSON.

    The context flag is spelled --max-context on the GGUF builds (qwen4exp),
    --max-ctx on the .strata builds (strata-q4-lite: Compact/Balanced/
    Ultra) and --ctx on the Ling-3.2-Air builds (strata-ling32), so all
    three spellings are accepted."""
    out = {"model_name": "", "parallel": 0, "context": 0}
    try:
        data = json.loads(path.read_text())
    except (OSError, json.JSONDecodeError):
        return out
    if isinstance(data, dict):
        name = data.get("model_name") or data.get("name")
        if not name and isinstance(data.get("model"), dict):
            name = data["model"].get("name")
        out["model_name"] = str(name or "")
        args = starter_args.normalize_args(data.get("args") or [])
        # args — то, что реально уйдёт в командную строку; settings API тоже
        # правит его.  Поэтому явный флаг args важнее legacy-поля верхнего
        # уровня, иначе после PUT список моделей продолжал бы показывать
        # старое значение.
        par_arg = starter_args.arg_get(args, ("--parallel",))
        par = par_arg if par_arg is not None else (
            data.get("parallel") or data.get("n_parallel") or 0)
        # _to_int, never int(): "parallel": "auto" raised ValueError here, and
        # an exception in _scan_starters emptied /api/models and turned every
        # start/stop into a 500
        out["parallel"] = _to_int(par)
        ctx_arg = starter_args.arg_get(args, ("--max-context", "--max-ctx", "--ctx"))
        ctx = ctx_arg if ctx_arg is not None else 0
        if not ctx:
            ctx = _to_int(data.get("max_context_length") or data.get("context_length") or 0)
        out["context"] = ctx
    return out


def _to_int(x):
    """Never raises: configs carry "auto"/null/Infinity and one bad value
    inside _scan_starters used to empty the whole model list."""
    try:
        return int(float(x))
    except (TypeError, ValueError, OverflowError):
        return 0


# K10: two starters may carry the same model_name; find_model() returns the
# first item for an id, so a duplicate would stay invisible and unmanageable
# in the UI. Keep the first (sorted order) and warn once per id — the scan
# runs on every cache miss, an unthrottled warning would spam the journal.
_dup_warned: set[str] = set()


def _scan_starters() -> list[dict]:
    """Walk the starters (config.STARTER_GLOB) in STRATA_DIR, parse --config
    and the config itself."""
    items = []
    seen_ids: dict[str, str] = {}
    directory = Path(config.STRATA_DIR)
    if not directory.is_dir():
        return items
    for starter in sorted(directory.glob(config.STARTER_GLOB)):
        try:
            text = starter.read_text(errors="replace")
        except OSError:
            continue
        # K1: the quoted form first — it also covers quoted paths with spaces
        m = _CONFIG_RE_QUOTED.search(text) or _CONFIG_RE.search(text)
        cfg_path = None
        if m:
            raw = m.group(1)
            candidate = Path(raw)
            if not (candidate.is_absolute() and candidate.is_file()):
                # The starter paths usually go through a shell variable ("$D/strata-x.json"):
                # the config sits next to the starter, so resolve by basename.
                candidate = directory / candidate.name
            cfg_path = candidate
        cfg_name = cfg_path.name if cfg_path else ""
        cfg = _parse_config(cfg_path) if cfg_path and cfg_path.is_file() else {}
        model_id = cfg.get("model_name") or _model_id_from_starter(starter.name)
        if model_id in seen_ids:
            if model_id not in _dup_warned:
                _dup_warned.add(model_id)
                _log.warning("duplicate model id %s: starters %s and %s "
                             "resolve to it — keeping %s",
                             model_id, seen_ids[model_id], starter.name,
                             seen_ids[model_id])
            continue
        seen_ids[model_id] = starter.name
        items.append({
            "id": model_id,
            "name": cfg.get("model_name") or model_id,
            "family": _family_of(model_id),
            "starter": starter.name,
            "config": cfg_name,
            "context": cfg.get("context", 0),
            "parallel": cfg.get("parallel", 0),
        })
    return items


def _known_flag(eng: dict) -> bool:
    """K1: ``up`` без ``known`` — старый формат коллектора.

    Успешный ответ старого коллектора достоверно означает ``up`` (иначе он
    не смог бы разобрать модель), а вот его ``up=False`` может быть как
    ECONNREFUSED, так и таймаутом.  Для разрушительных решений такой ответ
    считаем неизвестным.
    """
    known = eng.get("known")
    if known is None:
        return bool(eng.get("up"))
    return known is True


def _engine_current() -> str:
    """Model id currently served by the engine, '' if down/unknown."""
    if config.FAKE:
        return _FAKE_CURRENT
    try:
        from collectors.strata import _poll_engine
        eng = _poll_engine()
        return (eng.get("model_id") or "") if eng.get("up") and _known_flag(eng) else ""
    except Exception:
        return ""


def _engine_state_fresh() -> dict:
    """Uncached /v1/models poll, bypassing both caches. The start/stop
    decision must not act on a cache entry from before the model became
    ready: a stale 'down' let a second start kill the loaded model.

    Возвращает нормализованный K1-словарь: ``known``/``reason`` всегда
    присутствуют, а сбой самого коллектора — это неизвестное состояние, не
    разрешение запускать стартер.
    """
    try:
        from collectors.strata import _poll_engine_fresh
        raw = _poll_engine_fresh()
        if not isinstance(raw, dict):
            raise TypeError("engine poll returned non-dict")
        eng = dict(raw)
    except Exception:
        eng = {}
    up = eng.get("up") is True
    known = _known_flag(eng) if eng else False
    reason = eng.get("reason")
    if not isinstance(reason, str) or not reason:
        reason = "ok" if up and known else ("down" if known else "error")
    eng.update({
        "up": up,
        "known": known,
        "reason": reason,
        "model_id": eng.get("model_id") or "",
        "state": eng.get("state") or ("down" if not up else "unknown"),
    })
    eng.setdefault("context", 0)
    eng.setdefault("parallel", 0)
    eng.setdefault("port", config.ENGINE_PORT)
    return eng


def _unknown_engine() -> dict:
    return {"ok": False, "code": 503, "error": "состояние движка неизвестно"}


def _expire_guarded(reg: dict[str, float], ttl: float) -> None:
    """Убрать из словаря guard'ов записи старше ttl.  Вызывается с _ctl_lock.

    _expire_stopping и _expire_starting были почти дословным copy-paste и
    отличались только словарём и TTL — одна параметризованная реализация;
    семантика (TTL, локи, вызывающая сторона) не менялась."""
    if not reg:
        return
    now = time.monotonic()
    for mid, ts in list(reg.items()):
        if now - ts > ttl:
            reg.pop(mid, None)


def _expire_stopping() -> None:
    """Drop stop entries whose run died without its finally (the service was
    killed mid-stop). Called with _ctl_lock held."""
    _expire_guarded(_stopping, _STOPPING_TTL_SEC)


def _expire_starting() -> None:
    """Drop load guards whose watcher/starter died; call with _ctl_lock held."""
    _expire_guarded(_starting, _STARTING_TTL_SEC)


def _clear_starting_locked(model_id: str | None = None) -> None:
    """Drop one load guard (or all); call with _ctl_lock held."""
    if model_id is None:
        _starting.clear()
    else:
        _starting.pop(model_id, None)


def _clear_starting(model_id: str | None = None) -> None:
    """Drop one load guard (or all of them); takes the lock itself."""
    with _ctl_lock:
        _clear_starting_locked(model_id)


def loading_state() -> dict | None:
    """The load in flight, for the UI: ``{"model_id", "since"}`` or None.

    start_model refuses a second start while `_starting` is non-empty, so
    there is at most one entry. The registry's monotonic stamp is converted
    to wall-clock epoch seconds here — any client can date the load from
    it. Expired guards are dropped first (the watcher or the starter died
    and the TTL is up), so the UI never shows a load the backend no longer
    guards. Published on every snapshot as `strata.engine.loading`; the
    Models tab draws its pending row from it, which is what keeps the
    loading row — and its «Стоп» — visible after «отменить» cleared the
    tab-local wait, and in a second tab that never saw the start."""
    with _ctl_lock:
        _expire_starting()
        if not _starting:
            return None
        model_id, guard_ts = next(iter(_starting.items()))
        return {"model_id": model_id,
                "since": time.time() - (time.monotonic() - guard_ts)}


def _reap_start_proc(proc: subprocess.Popen | None) -> None:
    """Пожать завершившийся стартер, не блокируя поток.

    proc.poll() — это waitpid(WNOHANG): мёртвый ребёнок пожинается сразу,
    живой не задерживает наблюдателя.  Без poll'а зомби висел бы до
    конца жизни демона: CPython 3.11 в Popen.__del__ поллит лишь один раз
    при уничтожении объекта, а start_model выбрасывал Popen сразу после
    запуска — когда стартер ещё жив, и больше его никто не пожинать."""
    if proc is None:
        return
    try:
        proc.poll()
    except Exception:  # noqa: BLE001 - пожинание не должно ронять наблюдателя
        pass


def _starter_exit_code(proc: subprocess.Popen | None) -> int | None:
    """Exit code of the starter process; None while it lives (or is unknown).

    C1: with the launch chain in start_model the direct child of rig-web IS
    the leader of the starter chain: start_new_session=True puts it in its
    own session via setsid(2) before exec — there is no setsid(1) fork in
    between (that used to fork and exit immediately, so poll() proved
    nothing about the starter) — and the bash -c wrapper waits for the
    starter, so the child lives exactly as long as the starter and its exit
    code is the starter's. A non-zero code therefore means the load died
    before the engine could come up.

    rc == 0 is reported as 0, NOT as a resolved load: the starter may have
    handed the engine off in the background, and then the engine watch (and
    the TTL) decides the outcome, not the starter's exit."""
    if proc is None:
        return None
    return proc.poll()  # WNOHANG waitpid: never blocks the caller


def _signal_load_procs(procs, sig) -> None:
    """Signal the starter process groups of the guarded loads (best effort).

    C2: rigstop matches the ENGINE's cmdline (ENGINE_PATTERNS) and the port
    holders — a starter whose engine has not bound the port yet is invisible
    to it, and a stop that only cleared the guards would let the starter go
    on raising an engine nobody guards any more. Each proc is the session
    leader of its starter (see _starter_exit_code), so its pid IS the
    starter's process group id: killpg takes out the starter script and
    everything it spawned in that group (an engine started in a separate
    session survives — that is rigstop's job). A pid that is no longer a
    group leader (pid reuse) is skipped; this process is never signalled."""
    for proc in procs:
        if proc is None:
            continue
        try:
            if proc.pid == os.getpid() or proc.poll() is not None:
                continue
            if os.getpgid(proc.pid) != proc.pid:
                continue
            os.killpg(proc.pid, sig)
        except (ProcessLookupError, PermissionError, OSError):
            continue


# Grace between the SIGTERM above and the SIGKILL below: the stop proper
# (script or native) usually takes seconds, which is the real grace; this
# bound only covers the instant-success path (nothing was on the port), so
# a starter mid-cleanup still gets a moment to finish.
_LOAD_TERM_GRACE_SEC = 1.0


def _escalate_load_procs(procs) -> None:
    """SIGKILL starter groups still alive once the stop resolved (C2).

    Whatever is standing when the load is provably over is an orphan
    raising an engine nobody guards any more — the hard signal takes it
    out. Uses the caller's snapshot, not the registry: _clear_starting()
    may already have emptied it. Only live procs are signalled: the
    wrapper ignores SIGTERM (see _STARTER_WRAPPER), so a group that
    survived it is still anchored by its living leader — a dead pid is
    never signalled, pid reuse or not."""
    pending = [p for p in procs if p is not None and p.poll() is None]
    deadline = time.monotonic() + _LOAD_TERM_GRACE_SEC
    while pending and time.monotonic() < deadline:
        time.sleep(0.05)
        pending = [p for p in pending if p.poll() is None]
    for proc in pending:
        _signal_load_procs([proc], signal.SIGKILL)
        _reap_start_proc(proc)


# K3: per-stream cap for the external stop script's output. A failing stop
# that ends in a runaway loop (the classic: an error message printed on
# every retry) used to grow capture_output's buffers without bound; the
# cap keeps the first bytes — the diagnostic head — and drops the rest.
_OUTPUT_CAP_BYTES = 64 * 1024


def _run_capped(cmd, cwd, timeout):
    """Run cmd with its output drained but bounded (K3).

    subprocess.run(capture_output=True) cannot cap its buffers. Instead the
    script's stdout/stderr go to our own pipes, drained by threads that
    keep at most _OUTPUT_CAP_BYTES per stream and then keep draining to
    EOF: a chatty script never blocks on a full pipe and memory stays
    bounded. Returns (returncode, stderr bytes); on timeout the child is
    killed and subprocess.TimeoutExpired is raised, exactly like
    subprocess.run did. Our write ends are closed even when the child
    never wrote (or never ran at all), so the drains always see EOF."""
    r_out, w_out = os.pipe()
    r_err, w_err = os.pipe()
    results: dict[str, bytes] = {}

    def drain(r_fd: int, key: str) -> None:
        buf = bytearray()
        with os.fdopen(r_fd, "rb") as pipe:
            try:
                while len(buf) < _OUTPUT_CAP_BYTES:
                    data = pipe.read(_OUTPUT_CAP_BYTES - len(buf))
                    if not data:
                        break
                    buf += data
                while pipe.read(65536):  # drain to EOF: never block the script
                    pass
            except (OSError, ValueError):
                pass
        results[key] = bytes(buf)

    threads = []
    for r_fd, key in ((r_out, "stdout"), (r_err, "stderr")):
        t = threading.Thread(target=drain, args=(r_fd, key), daemon=True,
                             name=f"rig-web-stopcap-{key}")
        t.start()
        threads.append(t)
    try:
        proc = subprocess.run(cmd, stdout=w_out, stderr=w_err, cwd=cwd,
                              timeout=timeout)
        rc = proc.returncode
    finally:
        for w_fd in (w_out, w_err):
            try:
                os.close(w_fd)
            except OSError:
                pass
        # bounded join: a grandchild that inherited the write ends keeps the
        # drains waiting for EOF; the daemon threads then finish on their
        # own, and the (rare) missing output degrades to the fallback
        deadline = time.monotonic() + 0.5
        for t in threads:
            t.join(max(0.0, deadline - time.monotonic()))
    return rc, results.get("stderr", b"")


def _watch_start(model_id: str, preexisting: str = "",
                 guard_ts: float | None = None,
                 proc: subprocess.Popen | None = None) -> None:
    """Drop the _starting entry once THIS load's outcome is visible on the port.

    `preexisting` is the model the engine served when the start was accepted.
    On an A->B switch the old engine keeps answering /v1/models for A for the
    first seconds of B's load, and the entry used to be dropped on that very
    first poll (~2 s) — B finished loading unguarded, and the next start
    launched a second starter whose rig-stop.sh killed it. So "up with a named
    model" says nothing: the load counts as resolved only when the engine was
    seen DOWN and then came up with exactly this id (a `preexisting` equal to
    this id needs no down — it already served before the start). Everything
    else — up with another id, or with no id yet while the engine boots — is
    ambiguous and keeps waiting; stop_model and the TTL stay the escapes.

    `proc` — Popen запущенного стартера: наблюдение попутно пожинать его
    poll'ом (WNOHANG) по ходу тиков, чтобы мёртвый стартер не висел зомби
    (см. _start_procs).

    C1: a starter that exits with a non-zero code can never bring the engine
    up, so its guard is dropped immediately instead of holding a bogus
    «загружается» for the whole TTL (every start in that window used to get
    409). The old watcher ignored the process's fate — and with the setsid(1)
    wrapper the Popen died at once, so its poll proved nothing; the launch
    chain now keeps the direct child alive for the whole load, so its exit
    code is the starter's (_starter_exit_code). rc == 0 is NOT treated as
    death: the starter may have handed the engine off in the background, and
    then the engine watch (and the TTL) decides the outcome."""
    def _guard_alive_locked() -> bool:
        if guard_ts is None:
            return model_id in _starting
        return _starting.get(model_id) == guard_ts

    def _drop_guard_locked() -> None:
        if _guard_alive_locked():
            _starting.pop(model_id, None)

    starter_rc: int | None = None  # C1: the starter's exit code when it died
    try:
        deadline = time.monotonic() + _STARTING_TTL_SEC
        seen_down = False
        while time.monotonic() < deadline:
            time.sleep(2.0)
            _reap_start_proc(proc)  # не блокирует: waitpid WNOHANG
            # uncached: the 1 s engine cache may still hold the pre-start answer
            eng = _engine_state_fresh()
            with _ctl_lock:
                if not _guard_alive_locked():
                    return  # stop_model or the TTL already resolved it
                # Success keeps priority within a tick: if the port already
                # serves THIS model the load is resolved whatever the
                # starter's fate — an error exit during post-start cleanup
                # must not turn a working load into a failed one.
                if ((eng.get("model_id") or "") == model_id
                        and (seen_down or preexisting == model_id)):
                    _drop_guard_locked()
                    return
                # C1: the starter exited with an error — this load can never
                # resolve on the port. Checked on every tick, whatever the
                # engine says.
                rc = _starter_exit_code(proc)
                if rc is not None and rc != 0:
                    _drop_guard_locked()
                    starter_rc = rc
                elif not eng.get("known"):
                    # Таймаут/мусорный ответ ничего не говорит о загрузке: это
                    # не down.  Ждём дальше, не меняя seen_down.
                    continue
                elif not eng.get("up"):
                    # Достоверный ECONNREFUSED: a load looks exactly like "down";
                    # remembering it is what makes a later "up" provably the
                    # model that came up now.
                    if eng.get("reason") == "down":
                        seen_down = True
                    continue
                # up with a foreign id (the previous model still serving) or with
                # an empty one (engine booted, no model registered yet): neither
                # tells us how THIS load ended — keep the guard
            if starter_rc is not None:
                _log.error("start %s: starter exited with code %s before the "
                           "engine came up — load guard cleared",
                           model_id, starter_rc)
                return
        # the load never showed up on the port (starter died?): let start/stop
        # act on the engine again instead of a stale 409
        with _ctl_lock:
            _drop_guard_locked()
    finally:
        with _ctl_lock:
            if _start_procs.get(model_id) is proc:
                del _start_procs[model_id]
        _reap_start_proc(proc)


def _public_list(result: dict) -> dict:
    """A copy for the caller: the cache holds one object and handing it out
    would let any caller mutate the shared items in place — the loop below
    already does exactly that before publishing."""
    return {"current": result["current"],
            "items": [dict(it) for it in result["items"]]}


def list_models() -> dict:
    """GET /api/models payload (cached for a few seconds)."""
    now = time.monotonic()
    if _LIST_CACHE["data"] is not None and now - _LIST_CACHE["ts"] < _LIST_CACHE_SEC:
        return _public_list(_LIST_CACHE["data"])
    items = _scan_starters()
    if config.FAKE and not items:
        items = [dict(m) for m in _FAKE_MODELS]
    current = _engine_current()
    for it in items:
        it["running"] = bool(current) and it["id"] == current
        it.setdefault("family", _family_of(it["id"]))
    # streams first (ascending), ties broken by context (ascending):
    # fewer slots = a lighter interactive model, more slots = throughput
    items.sort(key=lambda it: (it.get("parallel", 0), it.get("context", 0), it["id"]))
    result = {"current": current, "items": items}
    _LIST_CACHE.update(ts=now, data=result)
    return _public_list(result)


def find_model(model_id: str) -> dict | None:
    for it in list_models()["items"]:
        if it["id"] == model_id:
            return it
    return None


def _confirmed_down(eng: dict) -> bool:
    """K1: только достоверный ECONNREFUSED разрешает считать движок down."""
    return (eng.get("known") is True and eng.get("up") is False
            and eng.get("reason") == "down")


def _stage_log(path: Path):
    """Временный файл для stdout стартера в каталоге назначения.

    Стартер пишет в уже открытый fd; после успешного Popen временный файл
    атомарно становится основным логом.  Поэтому неудачный запуск не стирает
    лог предыдущего прогона, а живой процесс продолжает писать в тот же inode.
    """
    fd, name = tempfile.mkstemp(prefix=f".{path.name}.", suffix=".tmp",
                                dir=str(path.parent))
    return os.fdopen(fd, "wb"), Path(name)


# C1/C2: the starter runs as a child of this wrapper, which waits for it and
# passes its exit code through. Together with start_new_session=True (the
# child gets its own session via setsid(2) before exec — there is no
# setsid(1) fork in between; setsid(1) used to fork and exit immediately,
# making the Popen's exit code meaningless) the direct child of rig-web
# lives exactly as long as the starter and leads its process group: proc.
# poll() is a trustworthy death signal for the watcher (C1) and proc.pid is
# the pgid a stop must kill (C2). The engine still survives every rig-web
# restart: the whole chain sits outside rig-web's session and the unit runs
# KillMode=process.
# The wrapper ignores SIGTERM on purpose (C2): a starter that traps SIGTERM
# would otherwise outlive its wrapper, and a dead wrapper pid is no longer a
# safe anchor for killpg (pid reuse). With the trap, the wrapper dies only
# when the starter does — so a group still standing at escalation time is
# still anchored by its live leader, and SIGKILL takes the whole group out.
_STARTER_WRAPPER = 'trap "" TERM\nbash "$1"\nrc=$?\nexit "$rc"\n'


def start_model(model_id: str) -> dict:
    """Start a model starter in the background. Returns {"ok": ...} or raises."""
    item = find_model(model_id)
    if item is None:
        return {"ok": False, "code": 404, "error": "unknown model"}
    if config.FAKE:
        return {"ok": True, "fake": True}
    starter = Path(config.STRATA_DIR) / item["starter"]
    if not starter.is_file():
        return {"ok": False, "code": 404, "error": f"starter not found: {starter}"}
    # K4: the fresh engine poll runs OUTSIDE _ctl_lock. A hung engine keeps
    # the poll waiting for its full timeout (~1 s), and _ctl_lock is exactly
    # what the 2 Hz SSE tick needs (loading_state) — holding it across the
    # poll froze every chart at the moment of start/stop. What serialises
    # concurrent start/stop calls is the registry below (checked and updated
    # under the lock); the poll only informs the decision. The price: the
    # decision can rest on an answer up to one poll-cycle old — a window any
    # check-then-act has anyway, since the engine's own state can change
    # between any two instants.
    eng = _engine_state_fresh()
    with _ctl_lock:
        # A stop in flight leaves the engine in an unknown half-killed state:
        # a starter launched now would race its own rig-stop.sh against the
        # running one. Refuse until the stop resolves (finally or TTL).
        _expire_stopping()
        _expire_starting()
        if _stopping:
            busy = ", ".join(sorted(_stopping))
            return {"ok": False, "code": 409,
                    "error": f"идёт остановка движка: {busy}"}
        # Any start while a load is in flight is destructive: every starter
        # begins with its own rig-stop.sh, so it would kill the loading
        # model. The cached `running` flag also lags the engine by seconds,
        # so the running check uses the fresh poll above; what keeps two
        # racing starts from both passing it is this registry — the guard
        # set below is visible to every other call before it can get here.
        if model_id in _starting:
            return {"ok": False, "code": 409, "error": "model is already loading"}
        if _starting:
            loading = ", ".join(sorted(_starting))
            return {"ok": False, "code": 409,
                    "error": f"another model is loading: {loading}"}
        if not eng.get("known"):
            # Таймаут/reset/мусорный JSON: стартер начинается с rig-stop.sh и
            # может убить живую модель, состояние которой мы не смогли прочесть.
            return _unknown_engine()
        if eng.get("up") and eng.get("model_id") == model_id:
            return {"ok": False, "code": 409, "error": "already running"}
        # The model the port serves right now: on an A->B switch the old
        # engine keeps answering for A while B bootstraps, and the watcher
        # must not read that answer as the end of B's load.
        preexisting = (eng.get("model_id") or "") if eng.get("up") else ""
        # stdout/stderr go to the log file; the UI streams that file to the
        # client as terminal output (engine_stream -> /ws/log -> xterm).
        # FORCE_COLOR keeps the terminal look (colours) even though stdout
        # is not a tty. The dedicated session (start_new_session) plus the
        # unit's KillMode=process make the engine survive every rig-web
        # restart — the UI must NEVER stop the running model (a pty here was
        # tried and rejected: closing its master at restart SIGHUPs the
        # engine).
        log_path = config.log_path_for(model_id)
        try:
            log, staged = _stage_log(log_path)
        except OSError as exc:
            return {"ok": False, "code": 500, "error": f"cannot open log: {exc}"}
        env = dict(os.environ, FORCE_COLOR="1", COLORTERM="truecolor")
        try:
            # C1/C2: the wrapper chain (see _STARTER_WRAPPER) keeps the
            # direct child alive for the whole load and the leader of its
            # process group.
            proc = subprocess.Popen(
                ["nohup", "bash", "-c", _STARTER_WRAPPER,
                 "rig-web-starter", str(starter)],
                stdout=log, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                start_new_session=True, cwd=str(starter.parent), env=env,
            )
        except Exception as exc:
            # a missing nohup or a permission problem used to escape
            # as a bare 500 without a JSON body.  Старый лог остаётся цел.
            try:
                staged.unlink()
            except OSError:
                pass
            return {"ok": False, "code": 500,
                    "error": f"starter launch failed: {exc}"}
        finally:
            log.close()
        # Popen succeeded: only now replace the old run's log.  The child
        # keeps writing through its fd, which now refers to log_path.
        publish_error = None
        try:
            os.replace(staged, log_path)
        except OSError as exc:
            publish_error = exc
            # K2: the staged .tmp must not leak into LOG_DIR — repeated
            # failures used to accumulate orphan files there. The starter
            # keeps writing through its fd (now to an unlinked inode); the
            # previous run's log stays intact.
            try:
                staged.unlink(missing_ok=True)
            except OSError:
                pass
        # registered only after a successful launch
        guard_ts = time.monotonic()
        _starting[model_id] = guard_ts
        # держим Popen, чтобы наблюдатель пожинать его poll'ом (см.
        # _start_procs); запись — под уже удерживаемым _ctl_lock
        stale = _start_procs.get(model_id)
        _start_procs[model_id] = proc
        if stale is not None and stale is not proc:
            _reap_start_proc(stale)
    # off the lock: the journal write fsyncs (K4), and the watcher outlives
    # this request and only touches the registry under the lock
    # журнал последней модели: если сервер выключится, пока модель
    # грузится или уже работает, при следующем старте демона запустим
    # именно её (даже если загрузка не закончилась — повтор это не мешает)
    lastmodel.mark_started(model_id)
    try:
        threading.Thread(target=_watch_start,
                         args=(model_id, preexisting, guard_ts, proc),
                         daemon=True,
                         name=f"rig-web-start-{model_id[:24]}").start()
    except Exception as exc:
        # Popen уже произошёл, но вечный _starting без наблюдателя дал бы
        # вечный 409.  Снимаем guard и честно сообщаем о сбое.
        with _ctl_lock:
            if _starting.get(model_id) == guard_ts:
                _starting.pop(model_id, None)
            if _start_procs.get(model_id) is proc:
                del _start_procs[model_id]
        _reap_start_proc(proc)  # best effort: живого стартера не пожинать
        return {"ok": False, "code": 500,
                "error": f"starter launched but watcher failed: {exc}"}
    if publish_error is not None:
        # K2: the starter IS running and the load is guarded — a bare 500
        # told the user the start failed while it was under way. The start
        # succeeded; only the log hand-over failed (the log stream keeps
        # showing the previous run until the next start).
        return {"ok": True,
                "warning": f"лог не опубликован: {publish_error}"}
    return {"ok": True}


def stop_model(model_id: str) -> dict:
    """Stop the engine: natively (rigstop) or via an external stop script."""
    item = find_model(model_id)
    if item is None and config.FAKE:
        return {"ok": False, "code": 404, "error": "unknown model"}
    if config.FAKE:
        return {"ok": True, "fake": True}
    # RIG_WEB_STOP_SCRIPT: пусто (дефолт) — встроенная остановка в сервисе
    # (rigstop.py: функционал rig-stop.sh перенесён в него); заданное
    # значение — внешний скрипт: голое имя резолвится против STRATA_DIR,
    # абсолютный путь используется как есть.
    stop_script = None
    if config.STOP_SCRIPT:
        stop_script = Path(config.STOP_SCRIPT)
        if not stop_script.is_absolute():
            stop_script = Path(config.STRATA_DIR) / stop_script
    with _ctl_lock:
        _expire_stopping()
        _expire_starting()
        # One engine sits on the port, so the stop kills whatever serves
        # it: the decision must rest on a fresh id, never on the cached
        # `running` flag / `item["running"]` — they still named A while B
        # already served the port, and «Стоп» on A's card killed B.
        eng = _engine_state_fresh()
        if not eng.get("known"):
            return _unknown_engine()
        current = (eng.get("model_id") or "") if eng.get("up") else ""
        # loading проверяется ДО current != model_id: во время загрузки B
        # старый движок A ещё может отвечать, но остановка (встроенная или
        # внешний скрипт) — единственный способ прервать загрузку B.
        loading = model_id in _starting
        if item is None:
            # Модель запущена не из наших стартеров (например, руками из
            # терминала).  Если движок сейчас называет именно её — stop
            # возможен; иначе 404 с понятным объяснением.
            if current != model_id:
                return {"ok": False, "code": 404,
                        "error": "модель не найдена среди стартеров и не запущена"}
        elif not loading and current != model_id:
            if current:
                return {"ok": False, "code": 409,
                        "error": f"работает другая модель: {current} — остановка отменена"}
            return {"ok": False, "code": 409, "error": "not running"}
        if stop_script is not None and not stop_script.is_file():
            return {"ok": False, "code": 500,
                    "error": f"stop script missing: {stop_script}"}
        if _stopping:
            busy = ", ".join(sorted(_stopping))
            return {"ok": False, "code": 409,
                    "error": f"остановка уже выполняется: {busy}"}
        # Installed before the script starts, dropped in finally: the lock is
        # released for the run, and this is what keeps a start out of the gap.
        _stopping[model_id] = time.monotonic()
        # C2: snapshot the starter process groups of every load in flight —
        # the stop aborts them below. The engine is one, so a stop kills
        # whatever load is guarded, not only the one named.
        load_procs = [p for p in (_start_procs.get(mid) for mid in _starting)
                      if p is not None]
    # C2: SIGTERM the starter groups before the stop proper: a starter whose
    # engine has not bound the port yet is invisible to rigstop (its patterns
    # match the engine cmdline and the port holders), and a stop that left
    # it alive would let it raise an engine nobody guards any more. Outside
    # the lock — signalling must not hold it; the _stopping guard above
    # already keeps a concurrent start out.
    _signal_load_procs(load_procs, signal.SIGTERM)
    # остановка идёт вне лока: она может занять десятки секунд и не должна
    # блокировать следующее решение start/stop. Три исхода (успех, отказ,
    # таймаут) обрабатываются одинаково для скриптового и встроенного пути —
    # ответы и коды контракта не менялись.

    def _stopped_ok() -> dict:
        # Successful stop = the aborted load is over (a stop that returned
        # ok without killing anything leaves the model up, and a stale guard
        # would only block its next start with a bogus 409).
        # Движок один — сбрасываем ВСЕ загрузки, включая чужие.
        _clear_starting()
        # C2: the snapshot, not the registry — _clear_starting() just emptied
        # it. Survivors of the SIGTERM above are orphans now: kill them.
        _escalate_load_procs(load_procs)
        # остановка прошла через нас — при перезагрузке ничего не запускаем
        lastmodel.mark_stopped(model_id)
        return {"ok": True}

    def _timed_out(note: str) -> dict:
        # not a silent 500: the stop may have killed the engine and hung
        # afterwards, so the answer follows what the port says now
        eng = _engine_state_fresh()
        if _confirmed_down(eng):
            return _stopped_ok()
        if not eng.get("known"):
            return {"ok": False, "code": 503,
                    "error": f"{note}; состояние движка неизвестно"}
        return {"ok": False, "code": 500, "error": note}

    def _failed(detail: str) -> dict:
        # a failed stop keeps the load guard unless the engine is
        # provably gone: clearing it here let a start kill a live load
        if _confirmed_down(_engine_state_fresh()):
            _clear_starting()
            # C2: the load is provably over — same as a success: no starter
            # group may survive it (the SIGTERM above may have been ignored).
            _escalate_load_procs(load_procs)
        return {"ok": False, "code": 500, "error": detail}

    try:
        if stop_script is not None:
            try:
                # K3: bounded buffers — a chatty stop script cannot grow them
                # without bound, yet is never blocked on a full pipe.
                rc, stderr = _run_capped(["bash", str(stop_script)],
                                         cwd=str(stop_script.parent),
                                         timeout=_STOP_TIMEOUT_SEC)
            except subprocess.TimeoutExpired:
                return _timed_out("внешний stop-скрипт не завершился за "
                                  f"{_STOP_TIMEOUT_SEC:.0f} с")
            if rc != 0:
                return _failed(stderr.decode(errors="replace").strip()
                               or "stop script failed")
            return _stopped_ok()
        outcome = rigstop.stop_engine(
            ports=(config.ENGINE_PORT, rigstop.VISION_PORT),
            strata_dir=config.STRATA_DIR,
            deadline=time.monotonic() + _STOP_TIMEOUT_SEC)
        if outcome["timeout"]:
            return _timed_out("встроенная остановка не уложилась в бюджет "
                              f"{_STOP_TIMEOUT_SEC:.0f} с")
        if not outcome["ok"]:
            return _failed(f"остановка не удалась: {outcome['detail']}")
        _log.info("audit: native stop %s: killed=%s detail=%s",
                  model_id, outcome["killed"] or "none",
                  outcome["detail"] or "ports free")
        return _stopped_ok()
    finally:
        with _ctl_lock:
            _stopping.pop(model_id, None)


# ------------------------------------------------------------------ автозапуск
# Старт демона (загрузка рига, деплой, падение): движок либо уже отдаёт
# модель (стартеры запускают его через setsid/nohup, он переживает рестарты
# rig-web), либо порт пуст.  Журнал lastmodel говорит, что работало на
# момент выключения; решение никогда не запускает ничего в живую модель:
#
# - на порту уже есть модель (своя или чужая) — не запускаем, а принимаем
#   её в журнал: именно она будет запущена при следующей перезагрузке;
# - журнала нет или модель остановлена — ничего не запускаем;
# - журнал говорит «running» — запускаем эту модель стартером.
#
# Известная граница: деплой во время загрузки модели может запустить
# стартер дважды — защитные флаги загрузки живут в памяти демона и умирают
# вместе с ним.  Деплой во время загрузки так же запрещён, как и любой
# параллельный start: не делать.

# Бюджет на то, пока движок станет читаемым (достоверный up/down).  На риге
# движок стартует только по стартеру, поэтому обычный холодный старт — это
# мгновенный «известный down», и бюджет не тратится; он нужен для редких
# таймаутов/перезапуска движка в момент старта демона.
_RESUME_WAIT_SEC = 60.0
_RESUME_POLL_SEC = 2.0


def _resume_engine():
    """Опрос движка до первого читаемого ответа или до дедлайна."""
    deadline = time.monotonic() + _RESUME_WAIT_SEC
    while True:
        eng = _engine_state_fresh()
        if eng.get("known") or time.monotonic() >= deadline:
            return eng
        time.sleep(_RESUME_POLL_SEC)


def resume_once():
    """Один проход автозапуска при старте демона.  Возвращает строку-итог
    для журнала (journalctl); ничего не бросает."""
    eng = _resume_engine()
    if not eng.get("known"):
        return "движок не читается, автозапуск пропущен"
    current = (eng.get("model_id") or "") if eng.get("up") else ""
    if current:
        # Модель уже на порту: не запускаем в неё ничего, но принимаем в
        # журнал — при следующей перезагрузке запускаться будет именно она.
        lastmodel.mark_started(current)
        return (f"на порту уже {current}: автозапуск пропущен, "
                f"модель сохранена для перезагрузки")
    state = lastmodel.read()
    if not state or not state["running"]:
        return "автозапускать нечего"
    result = start_model(state["model"])
    if result.get("ok"):
        return f"автозапуск модели {state['model']}"
    return (f"автозапуск {state['model']} не удался: "
            f"{result.get('error') or result}")


def _resume_worker():
    try:
        outcome = resume_once()
    except Exception:
        _log.exception("автозапуск модели упал")
        return
    _log.info("автозапуск: %s", outcome)


def start_resume_thread():
    """Фоновый автозапуск при старте демона (вызывается из lifespan).

    В fake-режиме нет ни настоящего движка, ни настоящих стартеров: поток не
    создаётся, журнал не пишется.
    """
    if config.FAKE:
        return
    threading.Thread(target=_resume_worker, daemon=True,
                     name="rig-web-resume").start()
