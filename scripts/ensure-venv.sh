#!/usr/bin/env bash
# ensure-venv.sh — the single local bootstrap of server/.venv; called from the
# Makefile and scripts/check.sh, so the "when to rebuild" logic lives here once.
# rig-web keeps its OWN venv, never Strata's — the Strata checkout is read-only.
#
# Rebuild criterion (shared with the rig side, deploy.sh's _sync_venv): the
# .venv/.rigweb-python stamp holds the interpreter signature (version +
# implementation); a mismatch or a venv binary that does not run means rebuild.
# Dependencies are topped up into the existing venv when requirements.txt is
# newer than .venv/.rigweb-stamp. One rig rule differs: never remove the venv
# from under a running service — it is staged in .venv.new and swapped
# atomically, the old tree moves to .venv.old.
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
  echo "FAIL: $PYTHON не запускается — нужен Python 3 с модулем venv" >&2
  exit 1
fi

# A broken venv (no binary) is dropped; a changed interpreter too — the
# binary packages and the paths are bound to the version.
if [ -e "$VENV_DIR" ] && [ ! -x "$PY_BIN" ]; then
  rm -rf "$VENV_DIR"
elif [ -x "$PY_BIN" ]; then
  have=$(_sig_cmd "$PY_BIN" 2>/dev/null || true)
  if [ -z "$have" ] || [ "$have" != "$want" ]; then
    echo "== Python изменился — пересоздаю $VENV_DIR"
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
if [ ! -f "$PY_STAMP" ] || [ "$(cat "$PY_STAMP" 2>/dev/null || true)" != "$want" ]; then
  printf '%s\n' "$want" > "$PY_STAMP"
fi
# requirements are pinned with ==: no --upgrade, versions change only by
# a deliberate edit of the file.
"$PY_BIN" -m pip install -q --upgrade pip
"$PY_BIN" -m pip install -q -r "$REQ"
touch "$STAMP"
