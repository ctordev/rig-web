"""Strata control plane: start/stop, load guards, the start watcher.

Start/stop serialization (_ctl_lock plus the _starting/_stopping/_start_procs
registries), the load watcher, the bounded stop-script runner and the
load-guard state the UI reads as `strata.engine.loading`. strata.py is the
facade re-exporting all three planes (scan/ctl/resume).

Cross-plane names resolve through the strata facade at call time
(function-level `import strata`) so tests patching strata.<name> work, and
the collector must not import the control plane at module level: the only
control-plane -> collector edge is the lazy `_poll_engine*` import.
"""
import logging
import os
import signal
import subprocess
import tempfile
import threading
import time
from pathlib import Path

import config
import lastmodel
import rigstop
from _audit import _audit_safe
from strata_scan import _known_flag

_log = logging.getLogger("rig-web.strata")

# ---------------------------------------------------- start/stop serialization
# The engine is visible only through /v1/models, which does not know about
# a model for its whole load (40-120 s) and sits behind caches (1 s engine,
# 3 s list). This lock guards the registries below plus an uncached engine
# check, making the decide-and-launch step atomic against every other
# start/stop call: without it a second start in the load window would run
# another starter whose rig-stop.sh kills the first load, and a stop in the
# window would be refused although rig-stop.sh is the ONLY way to abort a
# load.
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
# with the lock released for the run, this keeps a parallel start from
# launching a starter into a half-killed engine.
_stopping: dict[str, float] = {}
# the stop script kills the engine and waits for it to go; 90 s is its
# budget on the reference rig (RIG_WEB_STOP_TIMEOUT_SEC adapts), the TTL
# only bounds an entry whose process died without its finally (service
# killed mid-stop), it is not a timer.
_STOP_TIMEOUT_SEC = config.STOP_TIMEOUT_SEC
_STOPPING_TTL_SEC = _STOP_TIMEOUT_SEC + 30.0
# model_id -> the starter's Popen. Kept so the watcher (_watch_start) can
# reap it with poll() (WNOHANG): an abandoned Popen would linger as a zombie
# (CPython 3.11's Popen.__del__ polls only once, at object destruction, and
# the starter is still alive by then). This Popen is rig-web's direct child
# and the session/process-group leader of the starter chain (see start_model):
# its poll() mirrors the starter's life, and its pid is the pgid stop_model
# kills when aborting a load.
_start_procs: dict[str, subprocess.Popen] = {}


def _engine_state_fresh() -> dict:
    """Uncached /v1/models poll, bypassing both caches: the start/stop
    decision must not act on a cache entry from before the model became
    ready.

    Returns a normalized dict: ``known``/``reason`` are always present, and a
    collector failure itself is an unknown state, not a licence to launch a
    starter.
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
    return {"ok": False, "code": 503, "error": "engine state unknown"}


def _expire_guarded(reg: dict[str, float], ttl: float) -> None:
    """Drop guard-registry entries older than ttl. Called with _ctl_lock held."""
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
    there is at most one entry. Expired guards are dropped first, so the UI
    never shows a load the backend no longer guards. Published on every
    snapshot as `strata.engine.loading`; the Models tab draws its pending
    row (and its Stop button) from it."""
    with _ctl_lock:
        _expire_starting()
        if not _starting:
            return None
        model_id, guard_ts = next(iter(_starting.items()))
        return {"model_id": model_id,
                "since": time.time() - (time.monotonic() - guard_ts),
                # the guard's own TTL: the UI must not invent a different
                # timeout and declare a load failed while the backend still
                # protects it
                "ttl_sec": _STARTING_TTL_SEC}


def _reap_start_proc(proc: subprocess.Popen | None) -> None:
    """Reap a finished starter without blocking the caller.

    proc.poll() is a waitpid(WNOHANG): a dead child is reaped at once, a live
    one never delays the watcher. Without the poll the zombie would linger
    until the daemon dies: CPython 3.11's Popen.__del__ polls only once, at
    object destruction."""
    if proc is None:
        return
    try:
        proc.poll()
    except Exception:  # noqa: BLE001 - reaping must not crash the watcher
        pass


def _starter_exit_code(proc: subprocess.Popen | None) -> int | None:
    """Exit code of the starter process; None while it lives (or is unknown).

    The launch chain (see _STARTER_WRAPPER and start_new_session=True in
    start_model) makes the direct child of rig-web live exactly as long as
    the starter, so its exit code is the starter's: a non-zero code means
    the load died before the engine could come up.

    rc == 0 is reported as 0, NOT as a resolved load: the starter may have
    handed the engine off in the background, and then the engine watch (and
    the TTL) decides the outcome, not the starter's exit."""
    if proc is None:
        return None
    return proc.poll()  # WNOHANG waitpid: never blocks the caller


def _signal_load_procs(procs, sig) -> None:
    """Signal the starter process groups of the guarded loads (best effort).

    rigstop matches the ENGINE's cmdline and the port holders, so a starter
    whose engine has not bound the port yet is invisible to it — a stop that
    only cleared the guards would let the starter go on raising an engine
    nobody guards any more. Each proc is the session leader of its starter
    (see _starter_exit_code), so its pid IS the starter's process group id:
    killpg takes out the starter script and everything it spawned in that
    group (an engine started in a separate session survives — that is
    rigstop's job). A pid that is no longer a group leader (pid reuse) is
    skipped; this process is never signalled."""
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
    """SIGKILL starter groups still alive once the stop resolved.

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


# per-stream cap for the external stop script's output: a failing stop in a
# runaway loop must not grow the capture buffers without bound; the cap
# keeps the first bytes — the diagnostic head — and drops the rest.
_OUTPUT_CAP_BYTES = 64 * 1024


def _run_capped(cmd, cwd, timeout):
    """Run cmd with its output drained but bounded.

    subprocess.run(capture_output=True) cannot cap its buffers, so the
    script's stdout/stderr go to our own pipes, drained by threads that
    keep at most _OUTPUT_CAP_BYTES per stream and then keep draining to
    EOF: a chatty script never blocks on a full pipe and memory stays
    bounded. Returns (returncode, stderr bytes); on timeout the child is
    killed and subprocess.TimeoutExpired is raised, like subprocess.run.
    Our write ends are closed even when the child never wrote (or never ran
    at all), so the drains always see EOF."""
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

    `preexisting` is the model the engine served when the start was accepted:
    on an A->B switch the old engine keeps answering /v1/models for A for the
    first seconds of B's load, so "up with a named model" says nothing — the
    load counts as resolved only when the engine was seen DOWN and then came
    up with exactly this id (a `preexisting` equal to this id needs no down —
    it already served before the start). Everything else — up with another
    id, or with no id yet while the engine boots — is ambiguous and keeps
    waiting; stop_model and the TTL stay the escapes.

    `proc` is the starter's Popen: the watcher also reaps it with poll()
    (WNOHANG) along its ticks, so a dead starter never lingers as a zombie
    (see _start_procs).

    A starter that exits with a non-zero code can never bring the engine up,
    so its guard is dropped immediately instead of holding a bogus
    "loading" state for the whole TTL. rc == 0 is NOT treated as death: the
    starter may have handed the engine off in the background, and then the
    engine watch (and the TTL) decides the outcome."""
    # the strata facade: resolve through it at call time so patches on
    # strata._engine_state_fresh apply (see the module docstring)
    import strata

    def _guard_alive_locked() -> bool:
        if guard_ts is None:
            return model_id in _starting
        return _starting.get(model_id) == guard_ts

    def _drop_guard_locked() -> None:
        if _guard_alive_locked():
            _starting.pop(model_id, None)

    starter_rc: int | None = None  # the starter's exit code when it died
    try:
        deadline = time.monotonic() + _STARTING_TTL_SEC
        seen_down = False
        while time.monotonic() < deadline:
            time.sleep(2.0)
            _reap_start_proc(proc)  # non-blocking: waitpid WNOHANG
            # uncached: the 1 s engine cache may still hold the pre-start answer
            eng = strata._engine_state_fresh()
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
                # the starter exited with an error — this load can never
                # resolve on the port. Checked on every tick, whatever the
                # engine says.
                rc = _starter_exit_code(proc)
                if rc is not None and rc != 0:
                    _drop_guard_locked()
                    starter_rc = rc
                elif not eng.get("known"):
                    # A timeout/garbled answer says nothing about the load:
                    # it is not down. Keep waiting, seen_down unchanged.
                    continue
                elif not eng.get("up"):
                    # An authentic ECONNREFUSED: a load looks exactly like "down";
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


def _confirmed_down(eng: dict) -> bool:
    """Only an authentic ECONNREFUSED allows calling the engine down."""
    return (eng.get("known") is True and eng.get("up") is False
            and eng.get("reason") == "down")


def _stage_log(path: Path):
    """Temporary file for the starter's stdout in the destination directory.

    The starter writes into the already-open fd; after a successful Popen the
    temp file atomically becomes the main log. A failed launch therefore does
    not erase the previous run's log, and a live process keeps writing into
    the same inode.
    """
    fd, name = tempfile.mkstemp(prefix=f".{path.name}.", suffix=".tmp",
                                dir=str(path.parent))
    return os.fdopen(fd, "wb"), Path(name)


# The starter runs as a child of this wrapper, which waits for it and
# passes its exit code through. Together with start_new_session=True (the
# child gets its own session via setsid(2) before exec — there is no
# setsid(1) fork in between) the direct child of rig-web lives exactly as
# long as the starter and leads its process group: proc.poll() is a
# trustworthy death signal for the watcher, and proc.pid is the pgid a stop
# must kill. The engine still survives every rig-web restart: the whole
# chain sits outside rig-web's session and the unit runs KillMode=process.
# The wrapper ignores SIGTERM on purpose: a starter that traps SIGTERM
# would otherwise outlive its wrapper, and a dead wrapper pid is no longer a
# safe anchor for killpg (pid reuse). With the trap, the wrapper dies only
# when the starter does — so a group still standing at escalation time is
# still anchored by its live leader, and SIGKILL takes the whole group out.
_STARTER_WRAPPER = 'trap "" TERM\nbash "$1"\nrc=$?\nexit "$rc"\n'


def start_model(model_id: str) -> dict:
    """Start a model starter in the background. Returns {"ok": ...} or raises."""
    # the strata facade: find_model/_engine_state_fresh/threading resolve
    # through it at call time so tests can patch strata.<name> (see the
    # module docstring)
    import strata

    item = strata.find_model(model_id)
    if item is None:
        return {"ok": False, "code": 404, "error": "unknown model"}
    if config.FAKE:
        return {"ok": True, "fake": True}
    starter = Path(config.STRATA_DIR) / item["starter"]
    if not starter.is_file():
        return {"ok": False, "code": 404, "error": f"starter not found: {starter}"}
    # the fresh engine poll runs OUTSIDE _ctl_lock: a hung engine keeps the
    # poll waiting for its full timeout (~1 s), and _ctl_lock is exactly what
    # the 2 Hz SSE tick needs (loading_state) — holding it across the poll
    # froze every chart. What serialises concurrent start/stop calls is the
    # registry below (checked and updated under the lock); the poll only
    # informs the decision, and can rest on an answer up to one poll-cycle
    # old.
    eng = strata._engine_state_fresh()
    with _ctl_lock:
        # A stop in flight leaves the engine in an unknown half-killed state:
        # a starter launched now would race its own rig-stop.sh against the
        # running one. Refuse until the stop resolves (finally or TTL).
        _expire_stopping()
        _expire_starting()
        if _stopping:
            busy = ", ".join(sorted(_stopping))
            return {"ok": False, "code": 409,
                    "error": f"engine stop in progress: {busy}"}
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
            # Timeout/reset/garbled JSON: the starter begins with its own
            # rig-stop.sh and could kill a live model whose state we could
            # not read.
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
        # restart — the UI must NEVER stop the running model (no pty here:
        # closing its master at restart SIGHUPs the engine).
        log_path = config.log_path_for(model_id)
        try:
            log, staged = _stage_log(log_path)
        except OSError as exc:
            return {"ok": False, "code": 500, "error": f"cannot open log: {exc}"}
        env = dict(os.environ, FORCE_COLOR="1", COLORTERM="truecolor")
        try:
            # the wrapper chain (see _STARTER_WRAPPER) keeps the direct
            # child alive for the whole load and the leader of its process
            # group.
            proc = subprocess.Popen(
                ["nohup", "bash", "-c", _STARTER_WRAPPER,
                 "rig-web-starter", str(starter)],
                stdout=log, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                start_new_session=True, cwd=str(starter.parent), env=env,
            )
        except Exception as exc:
            # a missing nohup or a permission problem must not escape as a
            # bare 500 without a JSON body. The old log stays intact.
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
            # the staged .tmp must not leak into LOG_DIR. The starter keeps
            # writing through its fd (now to an unlinked inode); the
            # previous run's log stays intact.
            try:
                staged.unlink(missing_ok=True)
            except OSError:
                pass
        # registered only after a successful launch
        guard_ts = time.monotonic()
        _starting[model_id] = guard_ts
        # keep the Popen so the watcher can reap it with poll() (see
        # _start_procs); the write happens under the _ctl_lock held here
        stale = _start_procs.get(model_id)
        _start_procs[model_id] = proc
        if stale is not None and stale is not proc:
            _reap_start_proc(stale)
    # off the lock: the journal write fsyncs, and the watcher outlives
    # this request and only touches the registry under the lock
    # last-model journal: if the server goes down while the model is
    # loading or already runs, the next daemon start resumes exactly it
    # (even if the load never finished — a repeat does not hurt)
    lastmodel.mark_started(model_id)
    try:
        # strata.threading, not the local module: tests replace
        # strata.threading with a no-op module so the watcher does not
        # start — the facade lookup keeps that contract
        strata.threading.Thread(target=_watch_start,
                                args=(model_id, preexisting, guard_ts, proc),
                                daemon=True,
                                name=f"rig-web-start-{model_id[:24]}").start()
    except Exception as exc:
        # Popen already happened, but an eternal _starting without a watcher
        # would mean an eternal 409. Drop the guard and report the failure.
        with _ctl_lock:
            if _starting.get(model_id) == guard_ts:
                _starting.pop(model_id, None)
            if _start_procs.get(model_id) is proc:
                del _start_procs[model_id]
        _reap_start_proc(proc)  # best effort: never reap a live starter
        return {"ok": False, "code": 500,
                "error": f"starter launched but watcher failed: {exc}"}
    if publish_error is not None:
        # the starter IS running and the load is guarded — the start
        # succeeded; only the log hand-over failed (the log stream keeps
        # showing the previous run until the next start).
        return {"ok": True,
                "warning": f"log not published: {publish_error}"}
    return {"ok": True}


def stop_model(model_id: str) -> dict:
    """Stop the engine: natively (rigstop) or via an external stop script."""
    # the strata facade: find_model/_engine_state_fresh/_run_capped resolve
    # through it at call time so tests can patch strata.<name> (see the
    # module docstring); the nested outcome helpers below capture `strata`
    # from this scope
    import strata

    item = strata.find_model(model_id)
    if item is None and config.FAKE:
        return {"ok": False, "code": 404, "error": "unknown model"}
    if config.FAKE:
        return {"ok": True, "fake": True}
    # RIG_WEB_STOP_SCRIPT: empty (default) — the native in-service stop
    # (rigstop.py: the rig-stop.sh functionality moved into it); a set value
    # is an external script: a bare name resolves against STRATA_DIR, an
    # absolute path is used as is.
    stop_script = None
    if config.STOP_SCRIPT:
        stop_script = Path(config.STOP_SCRIPT)
        if not stop_script.is_absolute():
            stop_script = Path(config.STRATA_DIR) / stop_script
    # The engine poll runs OUTSIDE _ctl_lock, same rule as start_model: a
    # hung engine keeps the poll waiting for its own timeout (~1 s), and
    # _ctl_lock is exactly what the 2 Hz SSE tick needs (loading_state every
    # 500 ms). Under the lock go only the guards and registries; the decision
    # may rest on an answer up to one poll cycle old.
    eng = strata._engine_state_fresh()
    with _ctl_lock:
        _expire_stopping()
        _expire_starting()
        # One engine sits on the port, so the stop kills whatever serves
        # it: the decision must rest on a fresh id, never on the cached
        # `running` flag / `item["running"]` — they lag the engine by
        # seconds and can still name the previous model. The registries
        # (_starting below) are re-read under the lock: they are the
        # serialization.
        if not eng.get("known"):
            return _unknown_engine()
        current = (eng.get("model_id") or "") if eng.get("up") else ""
        # loading is checked BEFORE current != model_id: during B's load the
        # old engine A may still answer, but a stop (native or external
        # script) is the only way to abort B's load.
        loading = model_id in _starting
        if item is None:
            # The model was started outside our starters (e.g. by hand from
            # a terminal). If the engine names exactly it right now — the
            # stop is possible; otherwise a 404 with a clear explanation.
            if current != model_id:
                return {"ok": False, "code": 404,
                        "error": "model not found among the starters and not running"}
        elif not loading and current != model_id:
            if current:
                return {"ok": False, "code": 409,
                        "error": f"another model is running: {current} — stop refused"}
            return {"ok": False, "code": 409, "error": "not running"}
        if stop_script is not None and not stop_script.is_file():
            return {"ok": False, "code": 500,
                    "error": f"stop script missing: {stop_script}"}
        if _stopping:
            busy = ", ".join(sorted(_stopping))
            return {"ok": False, "code": 409,
                    "error": f"stop already in progress: {busy}"}
        # Installed before the script starts, dropped in finally: the lock is
        # released for the run, and this is what keeps a start out of the gap.
        _stopping[model_id] = time.monotonic()
        # snapshot the starter process groups of every load in flight —
        # the stop aborts them below. The engine is one, so a stop kills
        # whatever load is guarded, not only the one named.
        load_procs = [p for p in (_start_procs.get(mid) for mid in _starting)
                      if p is not None]
    # SIGTERM the starter groups before the stop proper: a starter whose
    # engine has not bound the port yet is invisible to rigstop (its patterns
    # match the engine cmdline and the port holders), and a stop that left
    # it alive would let it raise an engine nobody guards any more. Outside
    # the lock — signalling must not hold it; the _stopping guard above
    # already keeps a concurrent start out.
    _signal_load_procs(load_procs, signal.SIGTERM)
    # The stop runs outside the lock: it can take tens of seconds and must
    # not block the next start/stop decision. The three outcomes (success,
    # refusal, timeout) are handled the same on the script and the native
    # path — the answers and the contract codes are unchanged.

    def _stopped_ok() -> dict:
        # Successful stop = the aborted load is over (a stop that returned
        # ok without killing anything leaves the model up, and a stale guard
        # would only block its next start with a bogus 409).
        # One engine — clear ALL loads, including foreign ones.
        _clear_starting()
        # the snapshot, not the registry — _clear_starting() just emptied
        # it. Survivors of the SIGTERM above are orphans now: kill them.
        _escalate_load_procs(load_procs)
        # the stop went through us — start nothing on the next boot
        lastmodel.mark_stopped(model_id)
        return {"ok": True}

    def _timed_out(note: str) -> dict:
        # not a silent 500: the stop may have killed the engine and hung
        # afterwards, so the answer follows what the port says now
        eng = strata._engine_state_fresh()
        if _confirmed_down(eng):
            return _stopped_ok()
        if not eng.get("known"):
            return {"ok": False, "code": 503,
                    "error": f"{note}; engine state unknown"}
        return {"ok": False, "code": 500, "error": note}

    def _failed(detail: str) -> dict:
        # a failed stop keeps the load guard unless the engine is
        # provably gone: clearing it here let a start kill a live load
        if _confirmed_down(strata._engine_state_fresh()):
            _clear_starting()
            # the load is provably over — same as a success: no starter
            # group may survive it (the SIGTERM above may have been ignored).
            _escalate_load_procs(load_procs)
        return {"ok": False, "code": 500, "error": detail}

    try:
        if stop_script is not None:
            try:
                # bounded buffers — a chatty stop script cannot grow them
                # without bound, yet is never blocked on a full pipe.
                rc, stderr = strata._run_capped(["bash", str(stop_script)],
                                                cwd=str(stop_script.parent),
                                                timeout=_STOP_TIMEOUT_SEC)
            except subprocess.TimeoutExpired:
                return _timed_out(f"external stop script did not finish within "
                                  f"{_STOP_TIMEOUT_SEC:.0f} s")
            if rc != 0:
                return _failed(stderr.decode(errors="replace").strip()
                               or "stop script failed")
            return _stopped_ok()
        outcome = rigstop.stop_engine(
            ports=(config.ENGINE_PORT, rigstop.VISION_PORT),
            strata_dir=config.STRATA_DIR,
            deadline=time.monotonic() + _STOP_TIMEOUT_SEC)
        if outcome["timeout"]:
            return _timed_out("native stop did not fit its "
                              f"{_STOP_TIMEOUT_SEC:.0f} s budget")
        if not outcome["ok"]:
            return _failed(f"stop failed: {outcome['detail']}")
        _log.info("audit: native stop %s: killed=%s detail=%s",
                  _audit_safe(model_id), outcome["killed"] or "none",
                  outcome["detail"] or "ports free")
        return _stopped_ok()
    finally:
        with _ctl_lock:
            _stopping.pop(model_id, None)
