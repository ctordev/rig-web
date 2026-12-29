#!/bin/sh
# sync-to-llm-hub.sh — copy the web-common runtime files into the llm-hub
# web tree's checked-in vendor copy.
#
# WHY A COPY: the llm-hub hub embeds its web assets with //go:embed, which
# cannot reach outside llm-hub/hub/web/, and the llm-hub devcontainer has no
# Node (no bundler step). So the shared files live here as the source of
# truth and are copied, byte-equal, into llm-hub/hub/web/assets/vendor/.
#
# USAGE (POSIX sh, from anywhere):
#   sync-to-llm-hub.sh            sync (prints the diff of every changed file)
#   sync-to-llm-hub.sh --check    verify vendor == web-common (exit 1 on drift)
#   sync-to-llm-hub.sh --dest D   use D as the vendor root (testing)
#
# STATUS (owner decision Q38, 2026-12-29): the llm-hub web dashboard is
# scheduled for a React rewrite (batch W3) on the rig-web stack; this sync
# path is TRANSITIONAL — it keeps the current vanilla llm-hub pages on the
# shared tokens until W3 lands, after which the vendor copy goes away.

set -eu

SRC=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
DEST="$SRC/../llm-hub/hub/web/assets/vendor"
CHECK=0

while [ "$#" -gt 0 ]; do
  case "$1" in
    --check) CHECK=1; shift ;;
    --dest)
      [ "$#" -ge 2 ] || { echo "sync-to-llm-hub.sh: --dest needs a directory" >&2; exit 2; }
      DEST=$2; shift 2 ;;
    *) echo "sync-to-llm-hub.sh: unknown argument: $1" >&2; exit 2 ;;
  esac
done

# The five synced files: source name : vendor-relative path.
FILES="tokens.css:css/tokens.css
base.css:css/base.css
theme.js:js/theme.js
heat.js:js/heat.js
vars.js:js/vars.js"

if [ "$CHECK" -eq 1 ]; then
  drift=0
  for pair in $FILES; do
    src=${pair%%:*}
    rel=${pair#*:}
    [ -f "$SRC/$src" ] || { echo "ERROR: source missing: $src" >&2; exit 2; }
    if [ ! -f "$DEST/$rel" ]; then
      echo "MISSING: $rel"
      drift=1
    elif ! diff -q "$DEST/$rel" "$SRC/$src" >/dev/null 2>&1; then
      echo "DIFFERS: $rel"
      diff -u "$DEST/$rel" "$SRC/$src" || true
      drift=1
    else
      echo "in sync: $rel"
    fi
  done
  if [ "$drift" -eq 0 ]; then
    echo "check OK: vendor tree is byte-equal to web-common"
    exit 0
  fi
  echo "check FAILED: vendor tree drifted (or is absent) — run the sync" >&2
  exit 1
fi

# Sync mode: copy, printing the diff of every file that changed.
mkdir -p "$DEST/css" "$DEST/js"
for pair in $FILES; do
  src=${pair%%:*}
  rel=${pair#*:}
  [ -f "$SRC/$src" ] || { echo "ERROR: source missing: $src" >&2; exit 2; }
  if [ -f "$DEST/$rel" ]; then
    diff -u "$DEST/$rel" "$SRC/$src" || true
  else
    echo "new: $rel"
  fi
  cp "$SRC/$src" "$DEST/$rel"
done
echo "synced 5 files into $DEST"
