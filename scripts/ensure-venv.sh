#!/usr/bin/env bash
# ensure-venv.sh — the single local bootstrap of server/.venv; called from the
# Makefile and scripts/check.sh, so the "when to rebuild" logic lives here once.
# rig-web keeps its OWN venv, never Strata's — the Strata checkout is read-only.
#
# The rebuild criterion is shared with the rig side (deploy.sh, _sync_venv;
# the rig block runs over ssh and cannot call this script): the stamp
# .venv/.rigweb-python stores two lines — "command=<interpreter command>" and
# "python=<version|implementation>"; rebuild when the actual
# .venv/bin/python interpreter does not run or its signature differs from the
# $PYTHON one, or when the stamp is stale. Dependencies are topped up into
# the existing venv when requirements.txt is newer than .venv/.rigweb-stamp.
# On the rig one rule differs: the venv under a running service is never
# removed — the rebuild is staged in .venv.new and swapped atomically, the
# old tree moves to .venv.old.
set -euo pipefail
HERE=$(cd "$(dirname "$0")/.." && pwd)
VENV_DIR=${VENV_DIR:-$HERE/server/.venv}
REQ=${REQ:-$HERE/server/requirements.txt}
PYTHON=${PYTHON:-python3}

PY_BIN="$VENV_DIR/bin/python"
PY_STAMP="$VENV_DIR/.rigweb-python"
STAMP="$VENV_DIR/.rigweb-stamp"

# Interpreter signature: version + implementation. The executable path is
# deliberately NOT part of it: comparing paths would loop the rebuild (a venv
# created from an activated venv has a different sys.executable, same version).
_sig_cmd() {
  "$1" -c 'import sys; print("{}.{}.{}|{}".format(sys.version_info[0], sys.version_info[1], sys.version_info[2], sys.implementation.name))'
}

want=$(_sig_cmd "$PYTHON" 2>/dev/null || true)
if [ -z "$want" ]; then
  echo "FAIL: $PYTHON does not run — Python 3 with the venv module is required" >&2
  exit 1
fi

# A broken venv (no binary) is dropped; a changed interpreter too — the
# binary packages and the paths are bound to the version.
if [ -e "$VENV_DIR" ] && [ ! -x "$PY_BIN" ]; then
  rm -rf "$VENV_DIR"
elif [ -x "$PY_BIN" ]; then
  have=$(_sig_cmd "$PY_BIN" 2>/dev/null || true)
  if [ -z "$have" ] || [ "$have" != "$want" ]; then
    echo "== Python changed — recreating $VENV_DIR"
    rm -rf "$VENV_DIR"
  fi
fi

# Nothing to do: the venv lives and the stamp is newer than both
# requirements.txt and the python stamp.
if [ -x "$PY_BIN" ] && [ -f "$STAMP" ] && [ -f "$PY_STAMP" ] \
   && [ "$STAMP" -nt "$REQ" ] && [ "$STAMP" -nt "$PY_STAMP" ]; then
  exit 0
fi

mkdir -p "$VENV_DIR"
if [ ! -x "$PY_BIN" ]; then
  "$PYTHON" -m venv "$VENV_DIR"
fi
# The stamp uses the same two-line format as the rig side (_sync_venv): the
# interpreter command plus its signature.
stamp_want="command=$PYTHON
python=$want"
if [ ! -f "$PY_STAMP" ] || [ "$(cat "$PY_STAMP" 2>/dev/null || true)" != "$stamp_want" ]; then
  printf '%s\n' "$stamp_want" > "$PY_STAMP"
fi
# requirements are pinned with ==: no --upgrade, versions change only by
# a deliberate edit of the file. pip itself is untouched — same principle.
"$PY_BIN" -m pip install -q -r "$REQ"
touch "$STAMP"
