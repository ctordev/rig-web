#!/usr/bin/env bash
# deploy.sh — deploy rig-web to the rig ($RIG_HOST; port 8090, Strata prod 8080 untouched).
# Machine-specific settings live in deploy/deploy.conf (template: deploy.conf.example).
#
# SC2016: single quotes are intentional — only the remote bash expands $1/$2.
# SC2029: cmd is assembled with %q-quoting; its expansion on the client side
# is the ssh argument passing.
# SC2317: _cleanup/_on_exit are called via trap, shellcheck cannot see it.
# shellcheck disable=SC2016,SC2029,SC2317
set -euo pipefail

HERE=$(cd "$(dirname "$0")/.." && pwd)

MODE=deploy
while [ "$#" -gt 0 ]; do
  case "$1" in
    --check|--dry-run)
      # Config check only: no build, no rsync, no mutations on the rig.
      MODE=check
      ;;
    -h|--help)
      cat <<'EOF'
Usage: deploy.sh [--check|--dry-run]

  --check, --dry-run  validate RIG_DIR, RIG_STRATA_DIR and COMFY_DIR and
                      print the canonical RIG_DIR. If ssh to the rig is
                      unavailable, canonicalization falls back to the local
                      side (for guard tests); force it with
                      RIG_CHECK_LOCAL=1.
  -h, --help          this help.

Without --check/--dry-run the real deploy runs (make deploy calls it).
EOF
      exit 0
      ;;
    *)
      echo "FAIL: unknown argument '$1' (see deploy.sh --help)" >&2
      exit 2
      ;;
  esac
  shift
done

# machine-specific overrides, not in git (cp deploy.conf.example deploy.conf).
# The loader is shared: scripts/deploy-conf.sh (_load_deploy_conf) — the one
# implementation vps-hub/deploy.sh and scripts/deps-check.sh source too; the
# parsing rules (DATA, never executed) live in that file. ENVIRONMENT wins
# over the file; RIG_DEPLOY_CONF=/dev/null (or empty) disables the file.
# shellcheck source=scripts/deploy-conf.sh
source "$HERE/scripts/deploy-conf.sh"
# --check never reads the machine file: guard tests run against the pristine
# environment by construction, and no line of deploy.conf can execute there.
if [ "$MODE" != check ]; then
  _load_deploy_conf "${RIG_DEPLOY_CONF-$HERE/deploy/deploy.conf}"
fi

# defaults; the exported environment and deploy.conf (loaded above in deploy
# mode only) take precedence. No personal defaults for RIG_HOST/RIG_DIR — they
# must come from deploy/deploy.conf or the environment (fail-fast validation
# below).
RIG_HOST=${RIG_HOST:-}
RIG_USER=${RIG_USER:-}
RIG_DIR=${RIG_DIR:-}
RIG_HOME=${RIG_HOME:-}
RIG_GROUP=${RIG_GROUP:-}
RIG_WEB_PORT=${RIG_WEB_PORT:-8090}
RIG_PYTHON=${RIG_PYTHON:-python3}
# The real Strata checkout on the rig: RIG_DIR must not be it, sit inside it,
# or contain it. Empty means $RIG_HOME/Strata (the default layout).
RIG_STRATA_DIR=${RIG_STRATA_DIR:-}
# ComfyUI checkout (optional): the progress-node target. Canonicalized and
# checked against RIG_DIR in both directions.
COMFY_DIR=${COMFY_DIR:-}
# TLS switch (plan 2026-12-25): 1 — generate the local CA and the rig leaf
# in <rig-dir>/data/tls/ on the rig (the CA once, never regenerated), write
# the RIG_WEB_TLS_CERT/RIG_WEB_TLS_KEY lines into /etc/rig-web.env and the
# health-check switches to https with --cacert. Empty/0 — HTTP as before.
RIG_WEB_TLS=${RIG_WEB_TLS:-}
# BatchMode: without it ssh hangs on an interactive password prompt
# (ConnectTimeout covers the connection only) and the deploy stalls silently.
SSH_OPTS=${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=10 -o ServerAliveInterval=15 -o ServerAliveCountMax=4}
# a user-supplied SSH_OPTS replaces the default wholesale; re-add BatchMode and
# ConnectTimeout so the deploy fails fast instead of hanging on a password prompt.
case "$SSH_OPTS" in *BatchMode*) ;; *) SSH_OPTS="$SSH_OPTS -o BatchMode=yes" ;; esac
case "$SSH_OPTS" in *ConnectTimeout*) ;; *) SSH_OPTS="$SSH_OPTS -o ConnectTimeout=10" ;; esac

# SSH_OPTS is parsed as shell words: a quoted ProxyCommand and paths with
# spaces must stay single arguments. shlex follows shell rules but never
# expands substitutions — a value from the CI environment cannot become code.
SSH_ARGV=()
if ! _ssh_opts_parsed=$(python3 -c '
import shlex, sys
try:
    print("\n".join(shlex.split(sys.argv[1])))
except ValueError as exc:
    sys.stderr.write("SSH_OPTS: %s\n" % exc)
    raise SystemExit(2)
' "$SSH_OPTS"); then
  echo "FAIL: SSH_OPTS does not parse as shell words" >&2
  exit 1
fi
if [ -n "$_ssh_opts_parsed" ]; then
  mapfile -t SSH_ARGV <<< "$_ssh_opts_parsed"
fi

# rsync -e takes ONE string (not an array), so the SSH_ARGV words are %q-
# escaped: a quoted ProxyCommand with spaces would otherwise parse differently
# in the rsync branch than in the ssh branch.
_rsync_ssh_cmd=ssh
if [ "${#SSH_ARGV[@]}" -gt 0 ]; then
  _rsync_ssh_cmd+=" $(printf '%q ' "${SSH_ARGV[@]}")"
fi

# DELIBERATE MIRROR: _sh_quote/_ssh_bash_stdin/_ssh_bash below, _sed_escape,
# _need and the SSH_OPTS guards duplicate the same blocks in vps-hub/deploy.sh on
# purpose — the two deploy scripts stay standalone (consolidation is deferred
# work). Change both sides together. "Both sides" means the same behaviour,
# NOT identical bodies: _sed_escape exists in two different sed forms whose
# results are identical for every escapable character (backslash, |, &) —
# keep that equivalence when editing either side.
#
# bash-specific quoting: printf %q is a bash builtin and the shebang above
# guarantees bash; the remote side receives the already-quoted string via
# `bash -c` (see _ssh_bash_stdin), never parses it itself.
_sh_quote() { printf '%q' "$1"; }

# Run a bash script on the rig, passing the values as positional parameters:
# the local shell never interpolates RIG_DIR/COMFY_DIR into the script text.
_ssh_bash_stdin() {
  local script=$1
  shift
  local cmd arg
  cmd="bash -c $(_sh_quote "$script") _"
  for arg in "$@"; do
    cmd+=" $(_sh_quote "$arg")"
  done
  ssh "${SSH_ARGV[@]}" "$RIG_HOST" "$cmd"
}
_ssh_bash() {
  _ssh_bash_stdin "$@" </dev/null
}

_fail() {
  echo "FAIL: $*" >&2
  exit 1
}

_is_local_host() {
  local h=${RIG_HOST##*@}
  case "$h" in
    localhost|127.0.0.1|::1|\[::1\]) return 0 ;;
  esac
  [ "$h" = "$(hostname 2>/dev/null || true)" ] && return 0
  [ "$h" = "$(hostname -f 2>/dev/null || true)" ] && return 0
  return 1
}

# Relative paths, "..", empty strings and whitespace are rejected before any
# ssh/rsync action. Quoting cannot save a space: the path ends up in the
# systemd unit, rsync and the health-check.
_validate_raw_rig_dir() {
  local d=$1
  [ -n "$d" ] || _fail "RIG_DIR is empty — set the deploy directory"
  if [[ "$d" =~ [[:space:]] ]]; then
    _fail "RIG_DIR='$d' contains whitespace — use a path without spaces/tabs"
  fi
  case "$d" in
    /*) ;;
    *) _fail "RIG_DIR='$d' must be an absolute path" ;;
  esac
  case "/$d/" in
    */../*) _fail "RIG_DIR='$d' contains a '..' segment — use a canonical path without it" ;;
  esac
  # Even if /home/<user> is a symlink elsewhere, the path itself is the user
  # home root and must not be an rsync --delete target.
  case "$d" in
    /home/*)
      local rest=${d#/home/}
      rest=${rest%/}
      if [ -n "$rest" ] && [[ "$rest" != */* ]]; then
        _fail "RIG_DIR='$d' is the /home/<user> home directory: rsync --delete would wipe it"
      fi
      ;;
  esac
}

_resolve_paths_local() {
  local d h s c
  d=$(realpath -m -- "$RIG_DIR") || return 1
  h=$(realpath -m -- "$RIG_HOME") || return 1
  s=$(realpath -m -- "$RIG_STRATA_DIR") || return 1
  [ -n "$d" ] && [ -n "$h" ] && [ -n "$s" ] || return 1
  RIG_DIR=$d
  RIG_HOME=$h
  RIG_STRATA_DIR=$s
  # STRATA_DIR is the historical name used by the guard below.
  STRATA_DIR=$s
  if [ -n "$COMFY_DIR" ]; then
    c=$(realpath -m -- "$COMFY_DIR") || return 1
    [ -n "$c" ] || return 1
    COMFY_DIR=$c
  fi
}

_resolve_paths_remote() {
  local d h s c
  d=$(_ssh_bash 'realpath -m -- "$1"' "$RIG_DIR") || return 1
  h=$(_ssh_bash 'realpath -m -- "$1"' "$RIG_HOME") || return 1
  s=$(_ssh_bash 'realpath -m -- "$1"' "$RIG_STRATA_DIR") || return 1
  [ -n "$d" ] && [ -n "$h" ] && [ -n "$s" ] || return 1
  RIG_DIR=$d
  RIG_HOME=$h
  RIG_STRATA_DIR=$s
  STRATA_DIR=$s
  if [ -n "$COMFY_DIR" ]; then
    c=$(_ssh_bash 'realpath -m -- "$1"' "$COMFY_DIR") || return 1
    [ -n "$c" ] || return 1
    COMFY_DIR=$c
  fi
}

_path_within() {
  [ "$1" = "$2" ] && return 0
  case "$1" in
    "$2"/*) return 0 ;;
    *) return 1 ;;
  esac
}

# Prints the rejection reason and returns 0 when the path is dangerous.
_forbidden_reason() {
  local p=$1 rest root
  if [ "$p" = "/" ]; then
    echo "root /"; return 0
  fi
  if [ "$p" = "/home" ]; then
    echo "/home"; return 0
  fi
  case "$p" in
    /home/*)
      rest=${p#/home/}
      if [ -n "$rest" ] && [[ "$rest" != */* ]]; then
        echo "home directory /home/<user>"
        return 0
      fi
      ;;
  esac
  if [ "$p" = "$RIG_HOME" ]; then
    echo "home directory \$RIG_HOME"
    return 0
  fi
  if [ -n "${STRATA_DIR:-}" ] && _path_within "$p" "$STRATA_DIR"; then
    echo "the Strata directory (RIG_STRATA_DIR) or one of its children"
    return 0
  fi
  for root in /bin /boot /dev /etc /lib /lib64 /media /mnt /opt /proc /root /run /sbin /snap /srv /sys /tmp /usr /var; do
    if _path_within "$p" "$root"; then
      echo "system prefix $root"
      return 0
    fi
  done
  return 1
}

# sed replacement: escape the backslash first, then the | delimiter and the &
# special. Otherwise a path with "&" would turn into a matched placeholder in
# the unit file.
_sed_escape() {
  printf '%s' "$1" | sed -e 's/\\/\\\\/g' -e 's/|/\\|/g' -e 's/&/\\&/g'
}

# ERE escaping for pkill -f. The pattern travels to the rig as a positional
# parameter, so it never passes through eval or extra shell parsing.
_ere_escape() {
  local s="$1" out="" c i
  for ((i = 0; i < ${#s}; i++)); do
    c=${s:i:1}
    case "$c" in
      \\) out+="\\\\" ;;
      '.'|'['|']'|'^'|'$'|'|'|'*'|'+'|'?'|'('|')'|'{'|'}') out+="\\$c" ;;
      *) out+="$c" ;;
    esac
  done
  printf '%s' "$out"
}

# pkill -f pattern for cleaning non-systemd instances: the command starts
# with the deploy directory and .venv/bin/python. [_dir_re] escapes the ERE
# metacharacters of the path, [.]venv keeps the pattern from matching this
# script itself. It lives in a function so the test checks this contract
# rather than deploy.sh strings.
_pkill_pattern_for() {
  local dir_re
  dir_re=$(_ere_escape "$1")
  printf '%s\n' "^${dir_re}/[.]venv/bin/python([[:space:]]|$)"
}

_render_unit() {
  local u d h g b
  u=$(_sed_escape "$RIG_USER")
  d=$(_sed_escape "$RIG_DIR")
  h=$(_sed_escape "$RIG_HOME")
  g=$(_sed_escape "$RIG_GROUP")
  b=$(_sed_escape "$RIG_WEB_BUILD")
  sed -e "s|@RIG_USER@|$u|g" \
      -e "s|@RIG_DIR@|$d|g" \
      -e "s|@RIG_HOME@|$h|g" \
      -e "s|@RIG_GROUP@|$g|g" \
      -e "s|@RIG_WEB_BUILD@|$b|g" \
      "$HERE/deploy/rig-web.service"
}

_remote_process_ok() {
  _ssh_bash '
target=$1
for p in /proc/[0-9]*; do
  [ -r "$p/cmdline" ] || continue
  cmd=$(tr "\\000" " " < "$p/cmdline" 2>/dev/null) || continue
  case "$cmd" in
    "$target/.venv/bin/python "*|".venv/bin/python "*)
      case "$cmd" in
        *"server/app.py"*)
          cwd=$(readlink -f "$p/cwd" 2>/dev/null || true)
          [ "$cwd" = "$target" ] && exit 0
          ;;
      esac
      ;;
  esac
done
exit 1
' "$RIG_DIR"
}

_start_nohup() {
  _ssh_bash '
set -euo pipefail
# The nohup log carries audit lines and lives at a predictable path in
# world-writable /tmp: create it owner-only, before the redirect.
umask 077
dir=$1
build=$2
cd "$dir"
if [ -f /etc/rig-web.env ]; then
  if [ -r /etc/rig-web.env ]; then
    set -a
    . /etc/rig-web.env
    set +a
  else
    echo "WARN: /etc/rig-web.env exists but is not readable by user $USER" >&2
  fi
else
  echo "WARN: /etc/rig-web.env is missing — nohup uses only the deploy environment" >&2
fi
# The deploy identity must not be overridden by a stale value from the env file.
RIG_WEB_BUILD=$build
export RIG_WEB_BUILD
setsid nohup "$dir/.venv/bin/python" "$dir/server/app.py" > /tmp/rig-web.log 2>&1 < /dev/null &
echo started
' "$RIG_DIR" "$RIG_WEB_BUILD"
}

# The health probe for /api/state, TLS-aware: when the rig env file carries
# RIG_WEB_TLS_CERT the app serves https on the port — probe it with
# --cacert <dir of the cert>/ca.pem (loopback is in the leaf SAN, so the
# certificate validates); otherwise plain http (dev, fake, old deploys). The
# env file is read on the RIG side (the deploy never fetches it); the port
# travels as a positional parameter like every other remote value. The read
# goes through sudo -n when the direct read fails: the documented permissions
# are 0600 root, so the deploy user cannot read the file directly — a refused
# grep must neither spam stderr nor flip the probe to http (that false
# negative aborted a deploy of a perfectly healthy service once already).
_remote_state_curl() {
  _ssh_bash '
set -euo pipefail
port=$1
url="http://127.0.0.1:$port/api/state"
args=(-sf -m 5)
envfile=${RIG_WEB_ENV_FILE:-/etc/rig-web.env}
# one value out of the env file: direct read first (dev rigs where the file
# is world-readable), then sudo -n (0600 root). Empty stdout means "absent".
read_env() {
  grep "^$1=" "$envfile" 2>/dev/null | tail -n1 | cut -d= -f2- && return 0
  sudo -n grep "^$1=" "$envfile" 2>/dev/null | tail -n1 | cut -d= -f2-
}
cert=$(read_env RIG_WEB_TLS_CERT || true)
if [ -n "$cert" ]; then
  url="https://127.0.0.1:$port/api/state"
  args+=(--cacert "$(dirname "$cert")/ca.pem")
fi
curl "${args[@]}" "$url"
' "$RIG_WEB_PORT"
}

# The build-identity probe: reads the /api/state JSON on stdin and prints
# match / missing / mismatch:<repr> / invalid. ONE copy of the logic for
# both call sites (_remote_build_probe below and the health-check loop);
# the interpreter choice and the invalid fallback live here too, so a fix
# to the logic can never leave one of the two sites behind.
# LOCAL_PY is assigned here (the project venv interpreter) and preferred
# when it runs; the system python3 is the fallback when the venv is not
# there (fresh checkout, guard tests) — the probe body is stdlib-only, so
# either interpreter produces the same answer.
LOCAL_PY=$HERE/server/.venv/bin/python
_build_probe() {
  local py=python3
  [ -x "${LOCAL_PY:-}" ] && py=$LOCAL_PY
  "$py" -c '
import json
import sys

expected = sys.argv[1]
try:
    data = json.load(sys.stdin)
except Exception:
    print("invalid")
    raise SystemExit(0)
if not isinstance(data, dict):
    print("invalid")
elif "build" not in data:
    print("missing")
elif data.get("build") == expected:
    print("match")
else:
    print("mismatch:" + repr(data.get("build")))
' "$RIG_WEB_BUILD" || printf "invalid\n"
}

# Print the build identity of the app answering on the rig port:
# match / missing / mismatch:<repr> / invalid / unreachable. A live process
# from the right directory is not enough: it may still run the old code.
# Thin wrapper: fetch the state, report unreachable when the rig does not
# answer, otherwise pipe the state through _build_probe.
_remote_build_probe() {
  local state
  if ! state=$(_remote_state_curl); then
    printf 'unreachable\n'
    return 0
  fi
  printf '%s' "$state" | _build_probe
}

_restart_service() {
  if _ssh_bash 'sudo -n systemctl restart rig-web.service'; then
    return 0
  fi
  echo "WARN: systemctl restart did not work" >&2
  # The unit may have come back on its own after the pkill (Restart=on-failure).
  # Check the process of this very directory AND its build: an old process
  # answering HTTP 200 is not a successful restart.
  local _ probe=""
  for _ in 1 2 3 4 5; do
    if _remote_process_ok; then
      probe=$(_remote_build_probe)
      if [ "$probe" = match ]; then
        echo "OK: the rig-web process from $RIG_DIR is already running (build $RIG_WEB_BUILD)"
        return 0
      fi
    fi
    sleep 1
  done
  if _remote_process_ok; then
    probe=$(_remote_build_probe)
    echo "FAIL: systemctl restart failed and the process from $RIG_DIR is still running (build probe: ${probe:-unknown})" >&2
    echo "FAIL: the unit is not manageable (sudo -n?) and a nohup fallback would collide with the live process on port $RIG_WEB_PORT — fix rig-web.service/sudo or stop the old process manually" >&2
    return 1
  fi
  echo "WARN: falling back to nohup" >&2
  _start_nohup
}

_install_comfy_node() {
  if [ -z "${COMFY_DIR:-}" ]; then
    echo "note: COMFY_DIR is not set — the progress node is not installed (the tab shows no step progress)"
    return 0
  fi
  if ! _ssh_bash 'test -d "$1/custom_nodes"' "$COMFY_DIR"; then
    echo "WARN: COMFY_DIR='$COMFY_DIR' — no custom_nodes directory or ssh unavailable, node not installed"
    return 0
  fi
  if ! _ssh_bash 'set -euo pipefail
d=$1/custom_nodes/rigweb_progress
mkdir -p "$d"
# Stale __pycache__ is never synced (exclusions below) and rsync does not
# delete it (no --delete): clear it so outdated .pyc do not linger on the rig.
find "$d" -name __pycache__ -type d -exec rm -rf {} + 2>/dev/null || true' "$COMFY_DIR"; then
    return 1
  fi
  # The exclusions are the canonical project list (deploy/rsync-excludes.txt):
  # a local __pycache__ with .pyc never reaches the rig.
  if ! rsync -a -e "$_rsync_ssh_cmd" \
      --exclude-from="$HERE/deploy/rsync-excludes.txt" \
      "$HERE/deploy/comfyui-progress-node/" \
      "$RIG_HOST:$COMFY_DIR/custom_nodes/rigweb_progress/"; then
    return 1
  fi
  echo "OK: node -> $COMFY_DIR/custom_nodes/rigweb_progress (a comfyui restart is needed)"
}

_sync_venv() {
  # The rebuild criterion is shared with the local side (scripts/ensure-venv.sh;
  # this block runs on the rig over ssh and cannot call it): the stamp
  # .venv/.rigweb-python stores the interpreter command and its signature
  # (version|implementation), and .venv/.rigweb-requirements stores the
  # requirements.txt content hash. Rebuild when the actual .venv/bin/python
  # interpreter does not run, its signature differs from the $RIG_PYTHON one,
  # a stamp is stale, or requirements.txt changed. Sacred rule: never remove or
  # update the venv from under a running service — a rebuild is staged in
  # .venv.new and swapped, the old tree moves to .venv.old. A failed venv/pip
  # step leaves the live venv untouched.
  _ssh_bash '
set -euo pipefail
dir=$1
py=$2
cd "$dir"
sig=$("$py" -c "import sys; print(\"{}.{}.{}|{}\".format(sys.version_info[0], sys.version_info[1], sys.version_info[2], sys.implementation.name))")
want="command=$py
python=$sig"
stamp_rel=.venv/.rigweb-python
deps_rel=.venv/.rigweb-requirements
req=server/requirements.txt
[ -f "$req" ] || { echo "requirements.txt is missing in $dir" >&2; exit 1; }
if command -v sha256sum >/dev/null 2>&1; then
  set -- $(sha256sum "$req")
  req_want="sha256=$1"
else
  set -- $(cksum "$req")
  req_want="cksum=$1-${2:-}"
fi
# Never rm -rf .venv under a running service: a rebuild is staged next to it
# (.venv.new), so a failed venv/pip step leaves the old venv serving instead
# of a crash-loop.
venv_sig() {
  [ -x "$1/bin/python" ] || return 1
  "$1/bin/python" -c "import sys; print(\"{}.{}.{}|{}\".format(sys.version_info[0], sys.version_info[1], sys.version_info[2], sys.implementation.name))" 2>/dev/null
}
rebuild=0
if [ -e .venv ]; then
  # compare the signature of the ACTUAL venv interpreter, not just whether it
  # runs: otherwise the stamp would record the current RIG_PYTHON while the
  # venv holds a different Python
  have=$(venv_sig .venv || true)
  if [ -z "$have" ] || [ "$have" != "$sig" ]; then
    rebuild=1
  elif [ -f "$stamp_rel" ] && [ "$(cat "$stamp_rel" 2>/dev/null || true)" != "$want" ]; then
    rebuild=1
  elif [ ! -f "$deps_rel" ] || [ "$(cat "$deps_rel" 2>/dev/null || true)" != "$req_want" ]; then
    rebuild=1
  fi
fi
if [ "$rebuild" = 1 ] || [ ! -e .venv ]; then
  rm -rf .venv.new
  mkdir -p .venv.new
  "$py" -m venv .venv.new
  .venv.new/bin/pip install -q -r "$req"
  printf "%s\n" "$want" > .venv.new/.rigweb-python
  printf "%s\n" "$req_want" > .venv.new/.rigweb-requirements
  # Swap: the new tree takes the name; the old one moves aside so a failed
  # restart can be rolled back by hand (README, rollback section). .venv.old
  # is removed on the next rebuild.
  rm -rf .venv.old
  if [ -e .venv ]; then
    mv .venv .venv.old
    # The two renames are not one atomic operation: if the second one fails
    # the service would have no venv at all. Put the old tree back before
    # failing — the deploy must leave a runnable .venv behind.
    if ! mv .venv.new .venv; then
      echo "venv swap failed — restoring the previous .venv" >&2
      mv .venv.old .venv
      exit 1
    fi
  else
    mv .venv.new .venv
  fi
else
  # No in-place pip: a dependency change is a staged rebuild above. Only the
  # interpreter stamp may be repaired in place (same Python, missing file).
  if [ ! -f "$stamp_rel" ] || [ "$(cat "$stamp_rel" 2>/dev/null || true)" != "$want" ]; then
    printf "%s\n" "$want" > "$stamp_rel.tmp"
    mv -f "$stamp_rel.tmp" "$stamp_rel"
  fi
fi
' "$RIG_DIR" "$RIG_PYTHON"
}

_rig_smoke() {
  _ssh_bash '
set -euo pipefail
dir=$1
tmp=$(mktemp -d)
trap "rm -rf \"$tmp\"" EXIT
cd "$dir"
# The rig smoke is host-isolated: no web-terminal sessions, no ComfyUI
# status/action probes (a fake app on a ComfyUI host would still reach the
# real 127.0.0.1:8188) and no VPN probes. The mirror is isolated too: the
# live ComfyUI writes /tmp/rigweb-comfy-progress.json and could break the
# smoke idle checks.
env -u SMOKE_PORT -u RIG_WEB_SMOKE_PORT \
  RIG_WEB_SMOKE_ISOLATED=1 \
  RIG_WEB_FAKE=1 RIG_WEB_DATA_DIR="$tmp" \
  RIG_WEB_STRATA_DIR=/nonexistent-rig-web-deploy-smoke \
  RIG_WEB_TERM_ENABLED=0 \
  RIG_WEB_POWER_ENABLED=0 \
  RIG_WEB_GPU_BACKEND=off \
  RIGWEB_COMFY_PROGRESS="$tmp/comfy-progress.json" \
  "$dir/.venv/bin/python" "$dir/server/tests/smoke.py"
' "$RIG_DIR"
}

_install_unit() {
  _UNIT_TMP=$(mktemp) || return 1
  if ! _render_unit > "$_UNIT_TMP"; then
    return 1
  fi
  _ssh_bash_stdin '
set -euo pipefail
tmp=$(mktemp)
trap "rm -f \"$tmp\"" EXIT
cat > "$tmp"
sudo -n install -m 0644 -o root -g root "$tmp" /etc/systemd/system/rig-web.service
sudo -n systemctl daemon-reload
sudo -n systemctl enable rig-web.service
' < "$_UNIT_TMP"
}

# TLS material on the rig (plan 2026-12-25, section 5): <RIG_DIR>/data/tls/
# (rsync-excluded: it survives every deploy). The CA is generated ONCE and
# never regenerated — a stable trust anchor, only the leaf is reissued; the
# leaf carries SAN = the rig hostname, its IP, rig.local, 127.0.0.1,
# localhost, and lives 10 years, like the CA. The cert/key lines are written
# into /etc/rig-web.env through sudo -n (with a .bak, idempotent: existing
# TLS lines are replaced, never duplicated); without sudo -n the exact
# manual instruction is printed and the deploy continues (the unit-install
# warning pattern). RIG_WEB_ENV_FILE overrides the env file path — a test
# seam only, the ssh environment never carries it.
_setup_tls() {
  _ssh_bash '
set -euo pipefail
dir=$1
envfile=${RIG_WEB_ENV_FILE:-/etc/rig-web.env}
tls="$dir/data/tls"
mkdir -p "$tls"
chmod 700 "$tls"
umask 077
if ! command -v openssl >/dev/null 2>&1; then
  echo "FAIL: openssl is required for RIG_WEB_TLS=1" >&2
  exit 1
fi
if [ -e "$tls/ca.pem" ] || [ -e "$tls/ca.key" ]; then
  if [ ! -f "$tls/ca.pem" ] || [ ! -f "$tls/ca.key" ]; then
    echo "FAIL: $tls carries a half CA (ca.pem/ca.key) — refusing to regenerate the trust anchor; fix it by hand" >&2
    exit 1
  fi
  echo "OK: CA already present — keeping it (never regenerated)"
else
  openssl req -x509 -newkey rsa:2048 -nodes \
    -keyout "$tls/ca.key" -out "$tls/ca.pem" -days 3650 \
    -subj "/CN=rig-web local CA" \
    -addext "basicConstraints=critical,CA:TRUE" \
    -addext "keyUsage=critical,keyCertSign,cRLSign" 2>/dev/null
  chmod 600 "$tls/ca.key" "$tls/ca.pem"
  echo "OK: CA generated (10 years)"
fi
if [ ! -f "$tls/cert.pem" ] || [ ! -f "$tls/key.pem" ]; then
  host=$(hostname)
  ip=$(hostname -I 2>/dev/null | tr " " "\n" | grep -m1 -E "^[0-9]+(\.[0-9]+){3}$" || true)
  sans="DNS:$host,DNS:rig.local,DNS:localhost,IP:127.0.0.1"
  if [ -n "$ip" ]; then sans="$sans,IP:$ip"; fi
  printf "subjectAltName=%s\n" "$sans" > "$tls/san.cnf"
  openssl req -new -newkey rsa:2048 -nodes \
    -keyout "$tls/key.pem" -out "$tls/csr.pem" -subj "/CN=$host" 2>/dev/null
  openssl x509 -req -in "$tls/csr.pem" -CA "$tls/ca.pem" -CAkey "$tls/ca.key" \
    -CAcreateserial -days 3650 -extfile "$tls/san.cnf" -out "$tls/cert.pem" 2>/dev/null
  rm -f "$tls/csr.pem"
  chmod 600 "$tls/cert.pem" "$tls/key.pem"
  echo "OK: leaf certificate generated (SAN: $sans)"
else
  echo "OK: leaf certificate already present — keeping it"
fi
cert_line="RIG_WEB_TLS_CERT=$dir/data/tls/cert.pem"
key_line="RIG_WEB_TLS_KEY=$dir/data/tls/key.pem"
# One line check out of the env file: direct grep first (dev rigs where the
# file is world-readable), then sudo -n (0600 root) — the same fallback shape
# as read_env in the health probe, so the both-present branch stays reachable.
env_has_line() {
  grep -q "^$1=" "$envfile" 2>/dev/null || sudo -n grep -q "^$1=" "$envfile" 2>/dev/null
}
if [ -f "$envfile" ] \
   && env_has_line RIG_WEB_TLS_CERT \
   && env_has_line RIG_WEB_TLS_KEY; then
  echo "OK: $envfile already carries the TLS lines"
  exit 0
fi
tmp=$(mktemp)
tmp_clean=$(mktemp)
trap "rm -f \"$tmp\" \"$tmp_clean\"" EXIT
if [ -f "$envfile" ]; then
  if [ -r "$envfile" ]; then
    cat "$envfile" > "$tmp"
  elif sudo -n cat "$envfile" > "$tmp" 2>/dev/null; then
    :
  else
    echo "WARN: $envfile exists but is unreadable and sudo -n is unavailable — add the TLS lines manually:" >&2
    echo "WARN:   echo $cert_line | sudo tee -a $envfile" >&2
    echo "WARN:   echo $key_line | sudo tee -a $envfile" >&2
    echo "WARN:   (then: sudo systemctl restart rig-web) — continuing without them" >&2
    exit 0
  fi
fi
# replace existing TLS lines, then append the fresh ones: no duplicates.
# Reached only when fewer than both lines are present; the both-present case
# exited above and keeps its paths untouched on purpose
grep -v -E "^(RIG_WEB_TLS_CERT|RIG_WEB_TLS_KEY)=" "$tmp" > "$tmp_clean" || true
{ cat "$tmp_clean"; echo "$cert_line"; echo "$key_line"; } > "$tmp"
existed=0
[ -f "$envfile" ] && existed=1
if [ -w "$envfile" ]; then
  if [ "$existed" = 1 ]; then cp -p "$envfile" "$envfile.bak" 2>/dev/null || true; fi
  cat "$tmp" > "$envfile"
elif sudo -n true 2>/dev/null; then
  if [ "$existed" = 1 ]; then sudo -n cp -p "$envfile" "$envfile.bak" 2>/dev/null || true; fi
  sudo -n tee "$envfile" >/dev/null < "$tmp"
  [ "$existed" = 1 ] || sudo -n chmod 600 "$envfile" 2>/dev/null || true
else
  echo "WARN: cannot write $envfile (not writable, no sudo -n) — add the TLS lines manually:" >&2
  echo "WARN:   echo $cert_line | sudo tee -a $envfile" >&2
  echo "WARN:   echo $key_line | sudo tee -a $envfile" >&2
  echo "WARN:   (then: sudo systemctl restart rig-web) — continuing without them" >&2
  exit 0
fi
' "$RIG_DIR"
}

_failed_line=
_rsync_started=0
_deploy_complete=0
# Has the old process on the rig been deliberately removed (systemctl stop /
# pkill)? Until that moment the trap MUST NOT restart: it would kill the
# working old instance and bring up the new code with the OLD venv (in case
# _sync_venv/unit/rig-smoke failed).
_killed_old=0
_UNIT_TMP=
# Current deploy step: the trap prints it in the FAIL message — the line
# number alone (_failed_line) does not say where it broke.
_deploy_step=preparation
_step() {
  _deploy_step=$1
  echo "== $1"
}

_cleanup() {
  if [ -n "${_UNIT_TMP:-}" ]; then
    rm -f "$_UNIT_TMP"
  fi
}

_on_exit() {
  local rc=$?
  trap - EXIT ERR
  if [ "$MODE" = deploy ] && [ "$_deploy_complete" != 1 ] && [ "$rc" -ne 0 ]; then
    echo "FAIL: deploy aborted at step '$_deploy_step' (rc $rc${_failed_line:+, line $_failed_line})" >&2
    if [ "$_killed_old" = 1 ]; then
      # The old process is already gone — there is nothing to roll back to,
      # the only way forward is a restart attempt (normal behavior).
      echo "FAIL: trying to bring the service back to a consistent state (restart)" >&2
      if ! _restart_service; then
        echo "FAIL: automatic recovery failed — check systemctl status rig-web and /tmp/rig-web.log" >&2
      fi
    elif [ "$_rsync_started" = 1 ]; then
      # Failure after rsync started but BEFORE the old process was removed —
      # leave the running instance alone.
      echo "FAIL: the old instance keeps running (old code in memory, new files on disk)" >&2
      echo "FAIL: rollback: deploy/README.md, the rollback section" >&2
    else
      # Failure BEFORE rsync (backup, mkdir): the rig working directory was
      # not updated.
      echo "FAIL: rsync did not run — the rig working directory is untouched" >&2
    fi
  fi
  _cleanup
  exit "$rc"
}

# Back up the previous tree into $RIG_DIR.prev without touching the existing
# backup until the new copy is complete: stage in $RIG_DIR.prev.new, then
# rename the old .prev aside and the new one into place. A failed rsync leaves
# the previous .prev intact for rollback. The exclusions are the canonical
# list (deploy/rsync-excludes.txt): the rig .venv is recreated by _sync_venv,
# and data/ is not copied from a live SQLite in WAL mode.
_backup_previous() {
  local -a excludes=()
  local line
  while IFS= read -r line || [ -n "$line" ]; do
    case "$line" in ''|'#'*) continue ;; esac
    excludes+=(--exclude "$line")
  done < "$HERE/deploy/rsync-excludes.txt"
  _ssh_bash '
set -euo pipefail
dir=$1
shift
if [ -d "$dir" ] && [ -n "$(ls -A "$dir" 2>/dev/null)" ]; then
  rm -rf -- "$dir.prev.new"
  mkdir -p -- "$dir.prev.new"
  rsync -a "$@" "$dir/" "$dir.prev.new/"
  rm -rf -- "$dir.prev.old"
  if [ -e "$dir.prev" ]; then
    mv -- "$dir.prev" "$dir.prev.old"
  fi
  mv -- "$dir.prev.new" "$dir.prev"
  rm -rf -- "$dir.prev.old"
fi
' "$RIG_DIR" ${excludes[@]+"${excludes[@]}"}
}

# ---------------------------------------------------------------- arguments
# RIG_HOST/RIG_DIR have no built-in defaults — they must come from
# deploy/deploy.conf or the environment; fail fast with a pointer instead of
# deploying to a guessed host.
if [ -z "$RIG_HOST" ]; then
  _fail "RIG_HOST is not set — create deploy/deploy.conf from deploy.conf.example or export the variable"
fi
if [ -z "$RIG_DIR" ]; then
  _fail "RIG_DIR is not set — create deploy/deploy.conf from deploy.conf.example or export the variable (the deploy directory on the rig)"
fi
_validate_raw_rig_dir "$RIG_DIR"

# RIG_HOST is an ssh argument: whitespace would split it, and a leading dash
# would be parsed as an ssh option (e.g. -oProxyCommand=...). Reject both
# before any ssh call (the RIG_DIR validation above stays first so a bad
# deploy directory is still reported as such).
if [[ "$RIG_HOST" =~ [[:space:]] ]]; then
  _fail "RIG_HOST='$RIG_HOST' contains whitespace — use a host or user@host without spaces/tabs"
fi
case "$RIG_HOST" in
  -*) _fail "RIG_HOST='$RIG_HOST' must not start with '-' — ssh would parse it as an option" ;;
esac

# RIG_USER: the user part of user@host, or determined once via ssh whoami.
_want_local=0
# RIG_CHECK_LOCAL is for --check only: in a real deploy the local realpath
# cannot see the rig symlinks and would bypass the Strata/home protection.
if [ "$MODE" = check ] && [ "${RIG_CHECK_LOCAL:-0}" = 1 ]; then
  _want_local=1
fi
if _is_local_host; then _want_local=1; fi
if [ -z "$RIG_USER" ]; then
  case "$RIG_HOST" in
    *@*) RIG_USER=${RIG_HOST%%@*} ;;
    *)
      if [ "$_want_local" = 1 ]; then
        RIG_USER=$(id -un)
      elif _user=$(_ssh_bash 'whoami' 2>/dev/null); then
        RIG_USER=$_user
      elif [ "$MODE" = check ]; then
        echo "WARN: ssh whoami is unavailable — using the local user $(id -un) for the check" >&2
        RIG_USER=$(id -un)
        _want_local=1
      else
        _fail "RIG_USER is not set and ssh $RIG_HOST whoami failed — set RIG_USER in deploy/deploy.conf"
      fi
      ;;
  esac
fi
[ -n "$RIG_USER" ] || _fail "RIG_USER is empty"
RIG_GROUP=${RIG_GROUP:-$RIG_USER}
RIG_HOME=${RIG_HOME:-/home/$RIG_USER}
# The Strata checkout root: the default is the whole $RIG_HOME/Strata tree,
# which also covers the app's default $RIG_WEB_STRATA_DIR
# ($RIG_HOME/Strata/terminal). Mirror a non-standard RIG_WEB_STRATA_DIR here,
# or the guard would protect a directory the app does not use.
RIG_STRATA_DIR=${RIG_STRATA_DIR:-$RIG_HOME/Strata}

[ -n "$RIG_GROUP" ] || _fail "RIG_GROUP is empty"
if [[ "$RIG_USER" =~ [[:space:]] ]] || [[ "$RIG_GROUP" =~ [[:space:]] ]]; then
  _fail "RIG_USER/RIG_GROUP must not contain whitespace"
fi
case "$RIG_HOME" in
  /*) ;;
  *) _fail "RIG_HOME='$RIG_HOME' must be an absolute path" ;;
esac
if [[ "$RIG_HOME" =~ [[:space:]] ]]; then
  _fail "RIG_HOME='$RIG_HOME' contains whitespace"
fi
case "$RIG_STRATA_DIR" in
  /*) ;;
  *) _fail "RIG_STRATA_DIR='$RIG_STRATA_DIR' must be an absolute path" ;;
esac
if [[ "$RIG_STRATA_DIR" =~ [[:space:]] ]]; then
  _fail "RIG_STRATA_DIR='$RIG_STRATA_DIR' contains whitespace"
fi
case "/$RIG_STRATA_DIR/" in
  */../*) _fail "RIG_STRATA_DIR='$RIG_STRATA_DIR' contains a '..' segment — use a canonical path without it" ;;
esac
# COMFY_DIR ends up in remote rsync targets and test paths — reject whitespace
# and relative paths like RIG_DIR (empty is valid: the step is skipped).
if [ -n "$COMFY_DIR" ]; then
  if [[ "$COMFY_DIR" =~ [[:space:]] ]]; then
    _fail "COMFY_DIR='$COMFY_DIR' contains whitespace — use a path without spaces/tabs"
  fi
  case "$COMFY_DIR" in
    /*) ;;
    *) _fail "COMFY_DIR='$COMFY_DIR' must be an absolute path" ;;
  esac
  case "/$COMFY_DIR/" in
    */../*) _fail "COMFY_DIR='$COMFY_DIR' contains a '..' segment — use a canonical path without it" ;;
  esac
fi
case "$RIG_WEB_PORT" in
  ''|*[!0-9]*) _fail "RIG_WEB_PORT='$RIG_WEB_PORT' must be a number" ;;
esac
if [ "$RIG_WEB_PORT" -lt 1 ] || [ "$RIG_WEB_PORT" -gt 65535 ]; then
  _fail "RIG_WEB_PORT is out of range 1..65535"
fi
case "$RIG_WEB_TLS" in
  ''|0|1) ;;
  *) _fail "RIG_WEB_TLS='$RIG_WEB_TLS' must be 1 (TLS on), 0 or empty (HTTP)" ;;
esac

# realpath -m runs on the rig; in --check mode an unreachable ssh allows the
# local realpath (guard tests without a rig). The fallback is forbidden for a
# real deploy: a symlink on the rig could steer rsync into Strata/home.
if [ "$_want_local" = 1 ]; then
  _resolve_paths_local || _fail "could not compute the local realpath -m"
else
  if ! _resolve_paths_remote; then
    if [ "$MODE" = check ]; then
      echo "WARN: ssh/realpath on the rig is unavailable — falling back to the local realpath -m" >&2
      _resolve_paths_local || _fail "could not compute the local realpath -m"
    else
      _fail "could not compute the canonical RIG_DIR on the rig via realpath -m"
    fi
  fi
fi

case "$RIG_DIR" in
  /*) ;;
  *) _fail "canonical RIG_DIR='$RIG_DIR' is not absolute" ;;
esac
if [[ "$RIG_DIR" =~ [[:space:]] ]]; then
  _fail "canonical RIG_DIR='$RIG_DIR' contains whitespace"
fi
case "$RIG_HOME" in
  /*) ;;
  *) _fail "canonical RIG_HOME='$RIG_HOME' is not absolute" ;;
esac
if [[ "$RIG_HOME" =~ [[:space:]] ]]; then
  _fail "canonical RIG_HOME='$RIG_HOME' contains whitespace"
fi
case "$RIG_STRATA_DIR" in
  /*) ;;
  *) _fail "canonical RIG_STRATA_DIR='$RIG_STRATA_DIR' is not absolute" ;;
esac
if [[ "$RIG_STRATA_DIR" =~ [[:space:]] ]]; then
  _fail "canonical RIG_STRATA_DIR='$RIG_STRATA_DIR' contains whitespace"
fi
if reason=$(_forbidden_reason "$RIG_DIR"); then
  _fail "RIG_DIR='$RIG_DIR' is forbidden: $reason. Use a dedicated deploy directory, not a Strata/home/system path"
fi
# The reverse containment matters too: rsync --delete deploys INTO RIG_DIR,
# so a Strata checkout that lives under it would be deleted even though
# RIG_DIR itself is outside the checkout.
if [ "$RIG_STRATA_DIR" != "$RIG_DIR" ] \
   && _path_within "$RIG_STRATA_DIR" "$RIG_DIR"; then
  _fail "RIG_DIR='$RIG_DIR' contains the Strata directory '$RIG_STRATA_DIR' — rsync --delete would destroy it"
fi
if [ -n "$COMFY_DIR" ]; then
  case "$COMFY_DIR" in
    /*) ;;
    *) _fail "canonical COMFY_DIR='$COMFY_DIR' is not absolute" ;;
  esac
  if [[ "$COMFY_DIR" =~ [[:space:]] ]]; then
    _fail "canonical COMFY_DIR='$COMFY_DIR' contains whitespace"
  fi
  # The two rsync targets must stay disjoint: a deploy rsync --delete would
  # wipe a ComfyUI tree inside RIG_DIR, and the ComfyUI node copy would write
  # into a deploy tree inside COMFY_DIR.
  if _path_within "$COMFY_DIR" "$RIG_DIR"; then
    _fail "COMFY_DIR='$COMFY_DIR' is inside RIG_DIR='$RIG_DIR' — the deploy rsync --delete would destroy it"
  fi
  if _path_within "$RIG_DIR" "$COMFY_DIR"; then
    _fail "RIG_DIR='$RIG_DIR' is inside COMFY_DIR='$COMFY_DIR' — the two trees must be disjoint"
  fi
fi

if [ "$MODE" = check ]; then
  # stdout carries only the canonical path (script-friendly); the human-
  # readable line goes to stderr, like the local-fallback warnings.
  echo "OK: canonical RIG_DIR=$RIG_DIR" >&2
  printf '%s\n' "$RIG_DIR"
  exit 0
fi

# ---------------------------------------------------------------------------
# Workstation tools BEFORE the heavy steps (plan 2026-12-27 §5.7): every tool
# this deploy drives on the station must exist here, or the deploy stops now
# with the tool name and the install command — never halfway through a build
# or a transfer. The rig-side counterparts are checked where they run (the
# rig TLS step names a missing openssl itself, the venv bootstrap its own
# pieces); the full chain audit — scripts/deps-check.sh (`make deps`).
# ---------------------------------------------------------------------------

_step "tool checks (workstation)"

_need() {
  # _need <command> <failure text with the install commands>: the philosophy
  # of this script — FAIL with the tool name and how to install it
  if command -v "$1" >/dev/null 2>&1; then
    echo "OK: $1"
  else
    _fail "$2"
  fi
}

_need rsync "rsync is required but not found — the deploy transfers with it: apt install rsync (Debian/Ubuntu) or dnf install rsync (Fedora/RHEL)"
_need node "node >= 18.13 is required but not found — the frontend build runs on it: install a current Node.js (https://nodejs.org; the project pins Node 18.13 for the Vite 5 build)"
_need npm "npm is required but not found — the frontend build runs on it: npm ships with Node.js, reinstall Node (https://nodejs.org)"
# openssl on the station: the gates run before rsync and the relay e2e gate
# generates its throwaway test CA with it (vps-hub/tools/gen-ca.sh)
_need openssl "openssl is required but not found — the relay e2e gate generates its test CA with it: apt install openssl (Debian/Ubuntu) or dnf install openssl (Fedora/RHEL)"

# One deploy at a time per rig+dir: parallel runs race the .prev backup against
# rsync --delete and fight over the unit restart. The lock is a flock on a
# workstation-local file keyed by RIG_HOST:RIG_DIR (different rigs never block
# each other), held for the whole deploy and released on exit, including a
# crash. Covers this workstation only — two workstations are not serialized.
if command -v flock >/dev/null 2>&1; then
  # The lock lives in a per-user 0700 directory: the old predictable path in
  # world-writable TMPDIR could be pre-created as a symlink and followed by
  # the redirect (truncating the target).
  _lock_dir="${TMPDIR:-/tmp}/rig-web-$(id -u)"
  if [ -L "$_lock_dir" ] || { [ -e "$_lock_dir" ] && [ ! -d "$_lock_dir" ]; }; then
    echo "FAIL: lock path $_lock_dir must be a directory — remove it and retry" >&2
    exit 1
  fi
  mkdir -p "$_lock_dir"
  if [ ! -O "$_lock_dir" ]; then
    echo "FAIL: lock directory $_lock_dir is not owned by user $(id -u) — remove it and retry" >&2
    exit 1
  fi
  chmod 0700 "$_lock_dir"
  _lock_key=$(printf '%s' "$RIG_HOST:$RIG_DIR" | sha256sum | cut -c1-16)
  _lock_file="$_lock_dir/rig-web-deploy-${_lock_key}.lock"
  exec 9>"$_lock_file"
  if ! flock -n 9; then
    echo "FAIL: a rig-web deploy is already running for $RIG_HOST:$RIG_DIR (lock: $_lock_file)" >&2
    echo "FAIL: wait for the other deploy to finish; if none is actually running — remove the lock file" >&2
    exit 1
  fi
else
  echo "WARN: flock not found — deploying without parallel-run protection" >&2
fi

# Deploy identity: short git SHA plus the fingerprint of the uncommitted tree.
# A lone SHA on a dirty checkout cannot tell the new code from the already
# running process — the health-check would accept the old one.
#
# Converting deploy/rsync-excludes.txt (the canonical list) into tar
# --exclude shapes: a leading / anchors the pattern at the transfer root
# (tar: ./name, the trailing / is cut — for tar directories and files share
# the same name), while an rsync pattern without a leading / matches the END
# of any path — for tar that needs the */name shape (the tar * also matches
# "/").
_tar_exclude_patterns() {
  local file=$1 line
  while IFS= read -r line || [ -n "$line" ]; do
    case "$line" in ''|'#'*) continue ;; esac
    case "$line" in
      /*) line=${line#/}; printf './%s\n' "${line%/}" ;;
      *)  printf '*/%s\n' "${line%/}" ;;
    esac
  done < "$file"
}

_build_sha=$(git -C "$HERE" rev-parse --short HEAD 2>/dev/null || true)
if [ -z "$_build_sha" ]; then
  # No git metadata: two deploys with different content must still get
  # different identities, so hash the payload with the same exclusions as the
  # rsync below (canonical list: deploy/rsync-excludes.txt).
  _tar_excludes=()
  while IFS= read -r _pat; do
    _tar_excludes+=(--exclude "$_pat")
  done < <(_tar_exclude_patterns "$HERE/deploy/rsync-excludes.txt")
  _payload_sha=$(
    { tar -C "$HERE" ${_tar_excludes[@]+"${_tar_excludes[@]}"} -cf - . 2>/dev/null || true; } \
      | sha256sum | cut -c1-12
  )
  [ -n "$_payload_sha" ] || _payload_sha=$(date +%s)
  RIG_WEB_BUILD="dev-$_payload_sha"
elif [ -n "$(git -C "$HERE" status --porcelain 2>/dev/null)" ]; then
  _build_dirty=$(
    {
      git -C "$HERE" diff --no-ext-diff HEAD 2>/dev/null
      git -C "$HERE" ls-files --others --exclude-standard 2>/dev/null
      git -C "$HERE" ls-files --others --exclude-standard -z 2>/dev/null \
        | xargs -0 -r cat 2>/dev/null
    } | sha256sum | cut -c1-8
  )
  RIG_WEB_BUILD="${_build_sha}-d${_build_dirty}"
else
  RIG_WEB_BUILD=$_build_sha
fi
if [[ ! "$RIG_WEB_BUILD" =~ ^[A-Za-z0-9_.-]+$ ]]; then
  _fail "RIG_WEB_BUILD='$RIG_WEB_BUILD' contains invalid characters"
fi

echo "== deploying rig-web"
echo "   rig: $RIG_HOST (user: $RIG_USER, group: $RIG_GROUP, home: $RIG_HOME)"
echo "   directory: $RIG_DIR, health-check port: $RIG_WEB_PORT, python: $RIG_PYTHON, build: $RIG_WEB_BUILD"

# npm ci only when node_modules is missing or older than package-lock.json —
# the criterion gates.sh and check.sh use; npm run build (tsc -b) stays
# unconditional: an existing web/dist may be stale, and the build is a
# mandatory gate before deploying.
_step "frontend: npm ci (when node_modules is stale) && npm run build"
(cd "$HERE/web" && { [ -d node_modules ] && [ ! package-lock.json -nt node_modules ] || npm ci; } && npm run build)

# The release gates (hermetic: fake mode, temp dirs; the repo's own venv) run
# before rsync — any failure cancels the deploy. The gate list lives in
# scripts/gates.sh, the single entry point shared with check.sh and `make test`.
[ -x "$HERE/server/.venv/bin/python" ] || _fail "no server/.venv — run make venv (or make deploy)"

_step "gates (QA + smoke + frontend + hub tests + relay e2e, scripts/gates.sh)"
if ! bash "$HERE/scripts/gates.sh"; then
  echo "FAIL: backend gates failed — deploy cancelled" >&2
  exit 1
fi

# errtrace: without `set -E` the ERR trap is not inherited by functions, so
# failures inside _sync_venv/_rig_smoke/_restart_service would never update
# _failed_line.
set -E
trap '_failed_line=$LINENO' ERR
trap _on_exit EXIT

_step "backup of the previous version on the rig -> $RIG_DIR.prev (staged)"
# The old .prev survives until the new rsync copy is complete (see
# _backup_previous): a failed backup must not destroy the only rollback copy.
_backup_previous

_step "rsync -> $RIG_HOST:$RIG_DIR"
_ssh_bash 'mkdir -p "$1"' "$RIG_DIR"
_rsync_started=1
# The excludes live in deploy/rsync-excludes.txt — the single source
# scripts/check.sh validates against. A leading / anchors a pattern to the
# transfer root: top-level data/ and friends stay on the rig, same-named
# nested dirs (server/data) are still synced.
rsync -a --delete -e "$_rsync_ssh_cmd" \
  --exclude-from="$HERE/deploy/rsync-excludes.txt" \
  "$HERE/" "$RIG_HOST:$RIG_DIR/"

_step "ComfyUI: progress mirror node"
# ComfyUI addresses execution events to the client that submitted the task
# only — rig-web reads the step progress from the mirror file written by the
# deploy/comfyui-progress-node custom node (a copy in ComfyUI custom_nodes).
# The daemon picks the node up only after a restart, and the deploy does NOT
# restart it (it could interrupt a generation) — if the node changed:
# sudo systemctl restart comfyui. The step is optional: its failure does not
# abort the deploy — the node is simply not installed.
if ! _install_comfy_node; then
  echo "WARN: failed to install the ComfyUI node — continuing the deploy" >&2
fi

_step "venv and dependencies on the rig"
_sync_venv

_step "smoke on the rig (.venv, temporary RIG_WEB_DATA_DIR)"
_rig_smoke

# TLS material BEFORE the restart below: the unit reads /etc/rig-web.env, so
# the cert/key lines must be in place before the new process comes up.
if [ "$RIG_WEB_TLS" = 1 ]; then
  _step "TLS: CA + leaf in $RIG_DIR/data/tls, env lines in /etc/rig-web.env"
  _setup_tls
fi

_step "systemd unit: start at boot"
# deploy/rig-web.service is a TEMPLATE: render it locally with escaped sed
# replacements, then install on the rig. The step is OPTIONAL: if sudo -n
# fails, warn and continue to the restart — otherwise the new code on disk
# would stay with the old process in memory.
if ! _install_unit; then
  echo "WARN: failed to install/enable the rig-web unit (no sudo -n on the rig?) —" >&2
  echo "WARN: continuing the deploy; start-at-boot is NOT enabled, the restart comes below" >&2
fi

_step "stopping the unit (if running)"
# Graceful stop through systemd BEFORE pkill; the step is optional (the unit
# may not exist, sudo -n may not work) — then the pkill below removes the
# process; stop -> pkill -> restart run in a row. From this moment the old
# process is deliberately removed: the trap may attempt a restart if the
# deploy fails further down.
_killed_old=1
_ssh_bash 'sudo -n systemctl stop rig-web.service' >/dev/null 2>&1 || true

_step "cleaning non-systemd instances"
# pkill after stop is the insurance against a "ghost" instance of THIS deploy
# outside systemd (left by a previous deploy's nohup fallback): it would make
# `systemctl restart` succeed — the job forks, the new instance dies on
# EADDRINUSE, and the health-check gets OK from the orphan running old code.
# The pattern alone does NOT identify the deploy's own instances: the unit's
# ExecStart goes through /usr/bin/env, gone from cmdline after exec, so the
# remote step skips every PID whose cgroup belongs to rig-web.service.
# The pattern travels to the rig as a positional parameter; it is built by
# _pkill_pattern_for (the path escaping lives in _ere_escape).
_pkill_pattern=$(_pkill_pattern_for "$RIG_DIR")
_ssh_bash '
set -uo pipefail
pattern=$1
# Kill only instances OUTSIDE the rig-web.service cgroup (see above). The
# pattern is ^-anchored, so neither pgrep nor this bash -c wrapper can match it.
kill_non_systemd() {
  local sig=$1 pid cg pids
  pids=$(pgrep -f "$pattern" 2>/dev/null) || true
  for pid in $pids; do
    cg=$(cat "/proc/$pid/cgroup" 2>/dev/null) || continue
    case "$cg" in
      *rig-web.service*) continue ;;
    esac
    kill "$sig" "$pid" 2>/dev/null || true
  done
}
kill_non_systemd -TERM
sleep 1
kill_non_systemd -KILL
sleep 1
' "$_pkill_pattern"

_step "restart via systemd"
if ! _restart_service; then
  echo "FAIL: could not start rig-web via systemd or via nohup" >&2
  exit 1
fi

_step "health-check /api/state (up to 60 s)"
# Build check: the old process may have survived the rsync. Accept only a
# build match; an answer without build is the old process, not success.
# The probe logic lives in _build_probe (one copy for both call sites;
# LOCAL_PY is assigned there).
_hc_deadline=$((SECONDS + 60))
_last_health="no response"
_build_missing_warned=0
for ((_i = 1; _i <= 60; _i++)); do
  # TLS-aware probe (see _remote_state_curl): https with --cacert when the
  # rig env file carries RIG_WEB_TLS_CERT, plain http otherwise
  if state=$(_remote_state_curl); then
    probe=$(printf '%s' "$state" | _build_probe)
    case "$probe" in
      match)
        if _remote_process_ok; then
          echo "OK: rig-web answers at http://$RIG_HOST:$RIG_WEB_PORT (build $RIG_WEB_BUILD, process from $RIG_DIR)"
          _deploy_complete=1
          exit 0
        fi
        _last_health="build matches, but the process is not from $RIG_DIR"
        ;;
      missing)
        # An old process without build is not a successful deploy: the new
        # code has not come up yet. Wait for the match, do not take HTTP 200
        # as identity.
        if [ "$_build_missing_warned" = 0 ]; then
          echo "WARN: /api/state carries no build — an old process is probably answering" >&2
          _build_missing_warned=1
        fi
        _last_health="process without build (old code)"
        ;;
      mismatch:*)
        _last_health="$probe (expected $RIG_WEB_BUILD)"
        ;;
      *)
        _last_health="the /api/state answer is not the expected JSON"
        ;;
    esac
  else
    _last_health="HTTP /api/state unavailable"
  fi
  sleep 1
  [ "$SECONDS" -ge "$_hc_deadline" ] && break
done
echo "FAIL: rig-web did not pass the health-check within 60 s: $_last_health" >&2
echo "Log: ssh $RIG_HOST 'journalctl -u rig-web -n 50 --no-pager' (or /tmp/rig-web.log for the nohup fallback)" >&2
echo "Rollback: the previous version is at $RIG_DIR.prev on the rig — see deploy/README.md (rollback section): move data/ aside, restore .prev, start the unit" >&2
exit 1