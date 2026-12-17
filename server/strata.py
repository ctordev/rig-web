"""Strata model management: list starters, start/stop, engine state.

Read-only towards the Strata directory (starters, configs; the stop script
only when RIG_WEB_STOP_SCRIPT names one — the default stop is native,
server/rigstop.py). In fake mode start/stop do nothing and answer
{"ok": true, "fake": true}.

G3: the three planes that used to live in this one file are separate
modules — strata_scan (starter-directory scan + the cached model list),
strata_ctl (start/stop, load guards, the watcher) and strata_resume
(auto-start of the last model at daemon boot). This module is the facade
they hang off: every name app.py, the collectors and the QA suite used
keeps working unchanged, the private names included — the tests patch and
inspect `strata.<name>`, so the planes resolve those names through this
module at call time (the function-level `import strata` notes in
strata_ctl/strata_resume) and share one set of registries.
"""
import logging
import os
import subprocess
import threading

import config
import lastmodel
import rigstop

# one journal name across the three planes; the facade re-exports the
# binding too, so strata._log stays the logger the QA suite patches
_log = logging.getLogger("rig-web.strata")

# ---- scan plane: the starter directory and the cached model list ----------
from strata_scan import (  # noqa: E402,F401 - the facade re-export contract
    _CONFIG_RE,
    _CONFIG_RE_QUOTED,
    _LIST_CACHE,
    _LIST_CACHE_SEC,
    _dup_warned,
    _engine_current,
    _family_of,
    _known_flag,
    _model_id_from_starter,
    _parse_config,
    _public_list,
    _scan_starters,
    _to_int,
    find_model,
    list_models,
)
# fake-mode fixtures, shared with collectors/strata.py and the smoke tests
from fakes import _FAKE_CURRENT, _FAKE_MODELS  # noqa: E402,F401 - re-export

# ---- control plane: start/stop, load guards, the watcher ------------------
from strata_ctl import (  # noqa: E402,F401 - the facade re-export contract
    _LOAD_TERM_GRACE_SEC,
    _OUTPUT_CAP_BYTES,
    _STARTER_WRAPPER,
    _STARTING_TTL_SEC,
    _STOP_TIMEOUT_SEC,
    _STOPPING_TTL_SEC,
    _clear_starting,
    _clear_starting_locked,
    _confirmed_down,
    _ctl_lock,
    _engine_state_fresh,
    _escalate_load_procs,
    _expire_guarded,
    _expire_starting,
    _expire_stopping,
    _reap_start_proc,
    _run_capped,
    _signal_load_procs,
    _stage_log,
    _start_procs,
    _starter_exit_code,
    _starting,
    _stopping,
    _unknown_engine,
    _watch_start,
    loading_state,
    start_model,
    stop_model,
)

# ---- resume plane: auto-start of the last model ---------------------------
from strata_resume import (  # noqa: E402,F401 - the facade re-export contract
    _RESUME_POLL_SEC,
    _RESUME_WAIT_SEC,
    _resume_engine,
    _resume_worker,
    resume_once,
    start_resume_thread,
)
