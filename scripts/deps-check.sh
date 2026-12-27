#!/usr/bin/env bash
# deps-check.sh — the dependency audit (plan 2026-12-27 §5.7, `make deps`).
#
# Checks the whole chain and prints what is missing together with the install
# command (apt/dnf). It installs NOTHING itself (the one exception is the
# venv, which has its own scripts/ensure-venv.sh). Output is in English.
#
#   - workstation: bash, git, rsync, curl, sha256sum, openssl, python3,
#     node, npm, docker (+ a reachable daemon); optional with WARN only:
#     shellcheck, cargo/rustc, adb;
#   - rig (over ssh, READ-ONLY — a version check is not a mutation):
#     python3 + the venv module, systemd, openssl, curl, rsync. RIG_HOST comes
#     from deploy/deploy.conf (DATA parsing, like deploy/deploy.sh); without
#     the file the rig checks are skipped, not failed. An unreachable ssh is a
#     WARNING; a missing dependency ON the rig is a FAILURE;
#   - VPS: nothing is needed at runtime (the hub binary is self-contained);
#     hub/deploy.sh checks the architecture at deploy time.
#
# Exit code: 0 — everything green (missing optional tools are notes);
#           1 — a required tool is missing (or a rig dependency is missing).
set -uo pipefail

HERE=$(cd "$(dirname "$0")/.." && pwd)
rc=0

_ok()   { echo "OK: $*"; }
_warn() { echo "WARN: $*" >&2; }
_fail() { echo "FAIL: $*" >&2; rc=1; }

# version_ge <got> <want>: compare dotted numbers (missing/empty = older)
version_ge() {
  [ -n "$1" ] || return 1
  local g w
  local -a gv wv
  IFS=. read -r -a gv <<< "$1"
  IFS=. read -r -a wv <<< "$2"
  for i in 0 1 2 3; do
    g=${gv[$i]:-0}
    w=${wv[$i]:-0}
    # strip any non-digit suffix (e.g. "13-1") for the comparison
    g=${g%%[!0-9]*}
    w=${w%%[!0-9]*}
    g=${g:-0}
    w=${w:-0}
    if [ "$g" -gt "$w" ]; then return 0; fi
    if [ "$g" -lt "$w" ]; then return 1; fi
  done
  return 0
}

# ---------------------------------------------------------------------------
echo "== workstation"
# ---------------------------------------------------------------------------

# bash >= 4 (the script itself runs under it; $BASH_VERSION is the truth)
if [ "${BASH_VERSINFO[0]:-0}" -ge 4 ]; then
  _ok "bash $BASH_VERSION (>= 4)"
else
  _fail "bash >= 4 is required (got ${BASH_VERSION:-unknown}) — install it: apt install bash / dnf install bash"
fi

# simple required tools (no version floor except where stated below)
for tool in git rsync curl sha256sum openssl; do
  if command -v "$tool" >/dev/null 2>&1; then
    _ok "$tool ($(command -v "$tool"))"
  else
    case "$tool" in
      git) pkg="git" ;;
      rsync) pkg="rsync" ;;
      curl) pkg="curl" ;;
      sha256sum) pkg="coreutils" ;;
      openssl) pkg="openssl" ;;
    esac
    _fail "$tool is missing — install it: apt install $pkg (Debian/Ubuntu) or dnf install $pkg (Fedora/RHEL)"
  fi
done

# python3 >= 3.10 (the server; verified on 3.11)
if command -v python3 >/dev/null 2>&1; then
  _pyver=$(python3 --version 2>/dev/null | awk '{print $2}')
  if version_ge "${_pyver:-0}" "3.10"; then
    _ok "python3 $_pyver (>= 3.10)"
  else
    _fail "python3 >= 3.10 is required (got ${_pyver:-unknown}) — install it: apt install python3 / dnf install python3"
  fi
else
  _fail "python3 is missing — install it: apt install python3 / dnf install python3"
fi

# node >= 18.13 (the frontend build; pinned by the project rule)
if command -v node >/dev/null 2>&1; then
  _nodever=$(node --version 2>/dev/null | sed 's/^v//')
  if version_ge "${_nodever:-0}" "18.13"; then
    _ok "node v$_nodever (>= 18.13)"
  else
    _fail "node >= 18.13 is required (got v${_nodever:-unknown}) — install a current Node.js (https://nodejs.org) or use the distro package"
  fi
else
  _fail "node is missing — install it: https://nodejs.org (the project pins Node 18.13 for the Vite 5 build)"
fi

# npm >= 9
if command -v npm >/dev/null 2>&1; then
  _npmver=$(npm --version 2>/dev/null)
  if version_ge "${_npmver:-0}" "9"; then
    _ok "npm $_npmver (>= 9)"
  else
    _fail "npm >= 9 is required (got ${_npmver:-unknown}) — it ships with a current Node.js; reinstall Node"
  fi
else
  _fail "npm is missing — it ships with Node.js; reinstall Node (https://nodejs.org)"
fi

# docker + a reachable daemon (the kiosk AND the hub builds)
if command -v docker >/dev/null 2>&1; then
  if docker info >/dev/null 2>&1; then
    _ok "docker ($(docker --version 2>/dev/null | head -n1), daemon reachable)"
  else
    _fail "docker is installed but the daemon is not reachable — start it: systemctl enable --now docker (or add your user to the docker group and re-login)"
  fi
else
  _fail "docker is missing — the kiosk and the hub builds run in it: apt install docker.io (Debian/Ubuntu) or dnf install docker (Fedora/RHEL), then systemctl enable --now docker"
fi

# optional tools: WARN only, never a failure
if command -v shellcheck >/dev/null 2>&1; then
  _ok "shellcheck ($(command -v shellcheck)) [optional]"
else
  _warn "shellcheck is missing [optional] — install it for shell linting: apt install shellcheck / dnf install ShellCheck"
fi

if command -v cargo >/dev/null 2>&1 && command -v rustc >/dev/null 2>&1; then
  _rustcver=$(rustc --version 2>/dev/null | awk '{print $2}')
  _rustc_minor=$(printf '%s' "${_rustcver:-0}" | cut -d. -f2)
  _rustc_major=$(printf '%s' "${_rustcver:-0}" | cut -d. -f1)
  if [ "${_rustc_major:-0}" -gt 1 ] || { [ "${_rustc_major:-0}" -eq 1 ] && [ "${_rustc_minor:-0}" -ge 77 ]; }; then
    _ok "cargo/rustc $_rustcver (>= 1.77, the hub crates' MSRV) [optional]"
  else
    _warn "rustc $_rustcver is older than the hub crates' MSRV (1.77) [optional] — no problem: the hub builds in the Docker rust:1 image (hub/deploy.sh)"
  fi
else
  _warn "cargo/rustc are missing [optional] — no problem: the hub builds in the Docker rust:1 image (hub/deploy.sh)"
fi

# adb (the kiosk fleet installs): PATH first, then $KIOSK_ADB, then a hint
if command -v adb >/dev/null 2>&1; then
  _ok "adb ($(command -v adb)) [optional]"
elif [ -n "${KIOSK_ADB:-}" ] && [ -x "${KIOSK_ADB:-}" ]; then
  _ok "adb ($KIOSK_ADB via \$KIOSK_ADB) [optional]"
else
  _warn "adb is missing [optional] — needed only for installing the kiosk on a device fleet; set KIOSK_ADB to the platform-tools adb (e.g. /home/ashirin/work/sm-t210/platform-tools/adb) or install android-tools-adb"
fi

# ---------------------------------------------------------------------------
echo "== rig (ssh, read-only)"
# ---------------------------------------------------------------------------

# RIG_HOST: environment first, then deploy/deploy.conf (DATA parsing — the
# same loader semantics as deploy/deploy.sh, never executed as shell code).
_rig_host=${RIG_HOST:-}
_rig_conf="$HERE/deploy/deploy.conf"
if [ -z "$_rig_host" ]; then
  if [ -f "$_rig_conf" ]; then
    while IFS= read -r _line || [ -n "$_line" ]; do
      _line=${_line#"${_line%%[![:space:]]*}"}
      case "$_line" in ''|'#'*) continue ;; esac
      case "$_line" in
        export\ *)
          _line=${_line#export}
          _line=${_line#"${_line%%[![:space:]]*}"}
          ;;
      esac
      case "$_line" in RIG_HOST=*) ;; *) continue ;; esac
      _rig_host=${_line#RIG_HOST=}
      case "$_rig_host" in
        \"*) _rig_host=${_rig_host#\"}; _rig_host=${_rig_host%%\"*} ;;
        \'*) _rig_host=${_rig_host#\'}; _rig_host=${_rig_host%%\'*} ;;
        *)
          _rig_host=${_rig_host%%[[:space:]]#*}
          _rig_host=${_rig_host%"${_rig_host##*[![:space:]]}"}
          ;;
      esac
      break
    done < "$_rig_conf"
  fi
fi

if [ -z "$_rig_host" ]; then
  if [ ! -f "$_rig_conf" ]; then
    echo "rig checks skipped (no deploy/deploy.conf)"
  else
    _warn "RIG_HOST is not set in deploy/deploy.conf — rig checks skipped"
  fi
else
  # BatchMode: never hang on a password prompt. One ssh round trip runs all
  # the checks; each prints "name|ok" or "name|missing|detail".
  _rig_report=$(ssh -o BatchMode=yes -o ConnectTimeout=10 "$_rig_host" 'bash -s' <<'RIG_EOF' 2>/dev/null
set -u
check() {
  # check <name> <command...>: existence only
  local name=$1
  shift
  if command -v "$1" >/dev/null 2>&1; then
    echo "$name|ok|$($1 --version 2>/dev/null | head -n1 || true)"
  else
    echo "$name|missing|"
  fi
}
check python3 python3
check systemctl systemctl
check openssl openssl
check curl curl
check rsync rsync
if command -v python3 >/dev/null 2>&1 && python3 -c "import venv" >/dev/null 2>&1; then
  echo "python3-venv|ok|"
else
  echo "python3-venv|missing|"
fi
RIG_EOF
)
  _rig_ssh_rc=$?
  if [ "$_rig_ssh_rc" -ne 0 ] || [ -z "$_rig_report" ]; then
    # an unreachable rig is a WARNING, never a failure (the audit runs on
    # workstations that may be offline from the rig)
    _warn "ssh to $_rig_host failed (rc=$_rig_ssh_rc) — rig checks skipped (WARNING, not a failure)"
  else
    while IFS='|' read -r _name _status _detail; do
      [ -n "$_name" ] || continue
      case "$_status" in
        ok)
          case "$_name" in
            python3)
              _pyver=$(printf '%s' "$_detail" | awk '{print $2}')
              if version_ge "${_pyver:-0}" "3.10"; then
                _ok "rig: python3 $_pyver (>= 3.10)"
              else
                _fail "rig: python3 >= 3.10 is required (got ${_pyver:-unknown}) — the server runs there; install python3 (apt install python3 / dnf install python3)"
              fi
              ;;
            python3-venv) _ok "rig: python3 venv module" ;;
            *) _ok "rig: $_name (${_detail:-present})" ;;
          esac
          ;;
        missing)
          case "$_name" in
            python3) _fail "rig: python3 is missing — the server runs there: apt install python3 / dnf install python3" ;;
            python3-venv) _fail "rig: the python3 venv module is missing — apt install python3-venv / dnf install python3-libs (the rig venv bootstrap needs it)" ;;
            systemctl) _fail "rig: systemctl is missing — systemd is required: apt install systemd / dnf install systemd" ;;
            openssl) _fail "rig: openssl is missing — the rig TLS runs on it: apt install openssl / dnf install openssl" ;;
            curl) _fail "rig: curl is missing — the post-deploy health probe needs it: apt install curl / dnf install curl" ;;
            rsync) _fail "rig: rsync is missing — the deploy transfer needs the remote side: apt install rsync / dnf install rsync" ;;
            *) _fail "rig: $_name is missing" ;;
          esac
          ;;
      esac
    done <<< "$_rig_report"
  fi
fi

# ---------------------------------------------------------------------------
echo "== vps"
# ---------------------------------------------------------------------------

echo "VPS: nothing needed at runtime (self-contained binary); hub/deploy.sh checks the architecture"

# ---------------------------------------------------------------------------
if [ "$rc" -eq 0 ]; then
  echo "OK: all required dependencies are present"
else
  echo "FAIL: missing required dependencies (see above)" >&2
fi
exit "$rc"
