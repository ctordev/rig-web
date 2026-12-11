"""rig-web progress mirror: a ComfyUI custom node.

ComfyUI addresses execution events (progress, executing, executed,
execution_start/success/error/interrupted) to the socket of the client that
submitted the prompt — a passive observer on /ws sees nothing but the
broadcast `status`. rig-web cannot watch the GUI's socket, so this node wraps
PromptServer.send_sync and mirrors those events to a small JSON file that
rig-web polls (server/comfy.py: poll_progress_file).

The file carries a RING of the recent events, not just the latest one: a
single-slot file loses events to the next burst — an `executing` frame
followed milliseconds later by the node's first `progress`/`progress_state`
frames is overwritten before the 2 Hz poll reads it, and the run's stages
(and even its terminal `execution_success`) never reach the tab. The ring
lets the poll drain everything that arrived since the last tick; the last
`seq` sits at the top level for readers that only care about the newest
event. Events are appended best-effort and the whole file is replaced
atomically (tmp + os.replace), so a reader never sees a half-written file.

The mirror is write-only and best-effort: a failure here never breaks the
daemon (the wrapper swallows everything and calls the original untouched).
File location: the RIGWEB_COMFY_PROGRESS environment variable, default
/tmp/rigweb-comfy-progress.json — both sides must agree (rig-web reads the
same variable).

Installed by deploy/deploy.sh into <ComfyUI>/custom_nodes/rigweb_progress/.
Restart comfyui.service after (re)installing.
"""
import json
import os
import time
from collections import deque

from server import PromptServer

# The loader skips a custom-node module without NODE_CLASS_MAPPINGS or
# comfy_entrypoint ("Skip … due to the lack of …"), and a skipped module is
# never imported — the patch below would never run. An empty V1 mapping is
# accepted (hasattr + not None) and registers no node: this module is a
# pure side-effect patcher, not a node pack.
NODE_CLASS_MAPPINGS: dict = {}
NODE_DISPLAY_NAME_MAPPINGS: dict = {}

MIRROR = os.environ.get("RIGWEB_COMFY_PROGRESS", "/tmp/rigweb-comfy-progress.json")

# the events a run's progress is made of; everything else (binary previews,
# status frames, …) is left alone — rig-web gets `status` from the /ws
# broadcast already
_TYPES = frozenset({
    "execution_start", "executing", "progress", "progress_state", "executed",
    "execution_success", "execution_error", "execution_interrupted",
})

# the ring the file mirrors: at the poll's 2 Hz a burst between two ticks
# holds a handful of events, and a run's whole life is tens of them — 200
# cover minutes of the densest sampling with room to spare
_RING = deque(maxlen=200)

_original_send_sync = PromptServer.send_sync
_seq = 0


def _send_sync(self, event, data, sid=None):
    global _seq
    try:
        if isinstance(event, str) and event in _TYPES and isinstance(data, dict):
            _seq += 1
            _RING.append({"seq": _seq, "type": event, "data": data,
                          "ts": time.time()})
            # atomic replace: a reader never sees a half-written file; the
            # pid in the temp name keeps concurrent writers apart (there is
            # only one executor thread, but cheap insurance)
            tmp = "{}.{}.tmp".format(MIRROR, os.getpid())
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump({"seq": _seq, "events": list(_RING)}, f,
                          ensure_ascii=False)
            os.replace(tmp, MIRROR)
    except Exception:
        pass  # the mirror must never break the daemon
    return _original_send_sync(self, event, data, sid)


PromptServer.send_sync = _send_sync
