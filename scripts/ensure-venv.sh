#!/usr/bin/env bash
# ensure-venv.sh — the single local bootstrap of server/.venv; called from the
# Makefile and scripts/check.sh, so the "when to rebuild" logic lives here once.
# rig-web keeps its OWN venv, never Strata's — the Strata checkout is read-only.
#
# The rebuild criterion is shared with the rig side (deploy.sh, _sync_venv;
# the rig block runs over ssh and cannot call this script):
#   - .venv/.rigweb-python stores two lines — "command=<interpreter command>"
#     and "python=<version|implementation>"; rebuild when the actual
#     .venv/bin/python interpreter does not run or its signature differs from
#     the $PYTHON one, or when a stamp is stale;
#   - .venv/.rigweb-requirements stores the CONTENT hash of requirements.txt
#     ("sha256=<sum>", cksum fallback when sha256sum is missing — the same
#     logic as the rig side); rebuild when the hash differs or the stamp is
#     missing. A content hash instead of an mtime: a requirements.txt restored
#     with an old mtime (rsync -a / tar -x / cp -p) must still rebuild.
# A missing stamp is never "healthy": it is the only record of the install, so
# it is rebuilt rather than trusted. Dependencies are not installed into the
# live venv: a requirements.txt change is a staged rebuild too, exactly like
# the rig side — .venv.new is built, then swapped into place and the old tree
# is removed only after the new one is complete.
set -euo pipefail
HERE=$(cd "$(dirname "$0")/.." && pwd)
VENV_DIR=${VENV_DIR:-$HERE/server/.venv}
REQ=${REQ:-$HERE/server/requirements.txt}
PYTHON=${PYTHON:-python3}

PY_BIN="$VENV_DIR/bin/python"
PY_STAMP="$VENV_DIR/.rigweb-python"
STAMP="$VENV_DIR/.rigweb-stamp"
REQ_STAMP="$VENV_DIR/.rigweb-requirements"
NEW_DIR="$VENV_DIR.new"
OLD_DIR="$VENV_DIR.old"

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

# Dependency criterion: the CONTENT hash of requirements.txt, the same logic
# as the rig side (_sync_venv): sha256sum when available, cksum fallback.
# The parameter expansions pick the hash/length fields without word splitting.
[ -f "$REQ" ] || { echo "FAIL: $REQ is missing — the venv cannot be built without it" >&2; exit 1; }
if command -v sha256sum >/dev/null 2>&1; then
  _req_hash=$(sha256sum "$REQ")
  req_want="sha256=${_req_hash%% *}"
else
  # cksum prints "<checksum> <length> <file>"; keep the first two fields
  _req_hash=$(cksum "$REQ")
  _req_rest=${_req_hash#* }
  req_want="cksum=${_req_hash%% *}-${_req_rest%% *}"
fi

# A broken venv (no binary), a changed interpreter or stale stamps mean a
# rebuild. A missing stamp is not "healthy": it is the only record of the
# dependency install, so it is rebuilt rather than trusted.
rebuild=0
if [ -e "$VENV_DIR" ]; then
  if [ ! -x "$PY_BIN" ]; then
    rebuild=1
  else
    have=$(_sig_cmd "$PY_BIN" 2>/dev/null || true)
    if [ -z "$have" ] || [ "$have" != "$want" ]; then
      echo "== Python changed — recreating $VENV_DIR"
      rebuild=1
    fi
  fi
fi
if [ "$rebuild" = 0 ]; then
  if [ ! -x "$PY_BIN" ] || [ ! -f "$STAMP" ] || [ ! -f "$PY_STAMP" ] \
     || [ ! -f "$REQ_STAMP" ]; then
    rebuild=1
  elif [ "$(cat "$REQ_STAMP" 2>/dev/null || true)" != "$req_want" ] \
     || [ "$PY_STAMP" -nt "$STAMP" ]; then
    rebuild=1
  fi
fi
if [ "$rebuild" = 0 ]; then
  exit 0
fi

# One rebuild at a time per VENV_DIR (the deploy.sh parallel-deploy lock,
# same shape): two runs inside the same rebuild window share the
# .venv.new/.venv.old staging paths — their rm/mkdir/mv can interleave
# into a corrupted .venv. The lock is a flock on a workstation-local file
# keyed by the ABSOLUTE VENV_DIR path (different checkouts never block
# each other), held until exit and released on a crash too. It lives under
# TMPDIR, NOT inside the project tree: rsync-excludes.txt excludes .venv
# but not a lock file placed next to it — a lock inside the tree would
# travel with every deploy. Covers this workstation only — two
# workstations are not serialized. The decision phase above stays outside
# the lock: reading the criteria never mutates anything.
if command -v flock >/dev/null 2>&1; then
  _venv_abs=$(realpath -m -- "$VENV_DIR" 2>/dev/null || printf '%s' "$VENV_DIR")
  _lock_key=$(printf '%s' "$_venv_abs" | sha256sum | cut -c1-16)
  _lock_file="${TMPDIR:-/tmp}/rig-web-venv-${_lock_key}.lock"
  exec 9>"$_lock_file"
  if ! flock -n 9; then
    echo "FAIL: a rig-web venv rebuild is already running for $VENV_DIR (lock: $_lock_file)" >&2
    echo "FAIL: wait for the other run to finish; if none is actually running — remove the lock file" >&2
    exit 1
  fi
else
  echo "WARN: flock not found — rebuilding without parallel-run protection" >&2
fi

# Build the replacement next to the live venv. A failure here leaves the old
# one untouched — no in-place pip, no rm -rf of a working environment.
rm -rf "$NEW_DIR"
mkdir -p "$NEW_DIR"
"$PYTHON" -m venv "$NEW_DIR"
# The stamp uses the same two-line format as the rig side (_sync_venv): the
# interpreter command plus its signature.
stamp_want="command=$PYTHON
python=$want"
printf '%s\n' "$stamp_want" > "$NEW_DIR/.rigweb-python"
# The dependency stamp mirrors the rig side (_sync_venv writes the same
# .rigweb-requirements content hash): a requirements.txt CONTENT change
# triggers the rebuild, not its mtime.
printf '%s\n' "$req_want" > "$NEW_DIR/.rigweb-requirements"
# requirements are pinned with ==: no --upgrade, versions change only by
# a deliberate edit of the file. pip itself is untouched — same principle.
"$NEW_DIR/bin/python" -m pip install -q -r "$REQ"
touch "$NEW_DIR/.rigweb-stamp"

rm -rf "$OLD_DIR"
if [ -e "$VENV_DIR" ]; then
  mv "$VENV_DIR" "$OLD_DIR"
  # The two renames are not one atomic operation: if the second one fails the
  # checkout would have no venv at all. Put the old tree back before failing.
  if ! mv "$NEW_DIR" "$VENV_DIR"; then
    echo "venv swap failed — restoring the previous $VENV_DIR" >&2
    mv "$OLD_DIR" "$VENV_DIR"
    exit 1
  fi
else
  mv "$NEW_DIR" "$VENV_DIR"
fi
rm -rf "$OLD_DIR"
