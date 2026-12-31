#!/usr/bin/env bash
# deploy.sh — build and deploy the rig-web hub to the VPS (plan §5.6).
# Machine-specific settings live in vps-hub/deploy.conf (template:
# deploy.conf.example). Mirror of deploy/deploy.sh: DATA-parsed conf,
# --check without reading the conf file, tools checked before the heavy
# steps, the unit installed with sudo -n, the health-check at the end.
#
# The hub is a SEPARATE subproject: it is never deployed to the rig. The
# vps-hub/ sources never travel to the VPS either — only the staged binary,
# the certificates, the rendered unit and the rendered env file.
#
# SC2016: single quotes are intentional — only the remote bash expands $1/$2.
# SC2029: cmd is assembled with %q-quoting; its expansion on the client side
# is the ssh argument passing.
# shellcheck disable=SC2016,SC2029
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)

MODE=deploy
FORCE_CA=0
while [ "$#" -gt 0 ]; do
  case "$1" in
    --check|--dry-run)
      # Config check only: no build, no rsync, no mutations on the VPS.
      MODE=check
      ;;
    --force-ca)
      # Regenerate the CA and the leaf (default: never touch existing files)
      FORCE_CA=1
      ;;
    -h|--help)
      cat <<'EOF'
Usage: deploy.sh [--check|--dry-run] [--force-ca]

  --check, --dry-run  validate the configuration and print the plan; no
                      build, no rsync, no mutations on the VPS. The machine
                      file vps-hub/deploy.conf is NOT read in this mode.
  --force-ca          regenerate the CA and the leaf certificate (default:
                      existing files are never regenerated).
  -h, --help          this help.

Without --check/--dry-run the real deploy runs: cargo test + build in the
Docker rust:1 image (or a local cargo new enough for the MSRV), the CA on
the first run, rsync of the binary + certificates + unit + env file, the
systemd install and the GET /healthz check.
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

_step() {
  echo "== $*"
}

# machine-specific overrides, not in git (cp deploy.conf.example
# deploy.conf). The loader is shared: scripts/deploy-conf.sh
# (_load_deploy_conf) — the one implementation deploy/deploy.sh and
# scripts/deps-check.sh source too; the parsing rules (DATA, never executed)
# live in that file. ENVIRONMENT wins over the file; HUB_DEPLOY_CONF=/dev/null
# (or empty) disables the file.
# shellcheck source=scripts/deploy-conf.sh
source "$HERE/../scripts/deploy-conf.sh"
# --check never reads the machine file: guard runs use the pristine
# environment by construction, and no line of deploy.conf can execute there.
if [ "$MODE" != check ]; then
  _load_deploy_conf "${HUB_DEPLOY_CONF-$HERE/deploy.conf}"
fi

# defaults; the exported environment and deploy.conf (loaded above in deploy
# mode only) take precedence.
RIGWEB_HUB_HOST=${RIGWEB_HUB_HOST:-}
RIGWEB_HUB_PORT=${RIGWEB_HUB_PORT:-8443}
RIGWEB_HUB_DEPLOY_USER=${RIGWEB_HUB_DEPLOY_USER:-}
RIGWEB_HUB_DEPLOY_DIR=${RIGWEB_HUB_DEPLOY_DIR:-/opt/rig-web-hub}
RIGWEB_HUB_USER=${RIGWEB_HUB_USER:-rigweb-hub}
RIGWEB_HUB_TUNNEL_TOKEN=${RIGWEB_HUB_TUNNEL_TOKEN:-}
RIGWEB_HUB_KIOSK_TOKEN=${RIGWEB_HUB_KIOSK_TOKEN:-}
RIGWEB_HUB_SAN_HOST=${RIGWEB_HUB_SAN_HOST:-}
RIGWEB_HUB_ENV_FILE=${RIGWEB_HUB_ENV_FILE:-/etc/rig-web-hub.env}
CERTS_DIR=${RIGWEB_HUB_CERTS_DIR:-$HERE/certs}
RIGWEB_HUB_TLS_CERT=${RIGWEB_HUB_TLS_CERT:-$CERTS_DIR/cert.pem}
RIGWEB_HUB_TLS_KEY=${RIGWEB_HUB_TLS_KEY:-$CERTS_DIR/key.pem}
RIGWEB_HUB_CA_FILE=${RIGWEB_HUB_CA_FILE:-$CERTS_DIR/ca.pem}

# RIGWEB_HUB_HOST may carry the ssh user (user@host — the shape
# deploy.conf.example documents): split it off here so the certificate SAN
# (gen-ca.sh does NOT strip the prefix), the rendered VPS env file and the
# operator hints all see the bare address, while the ssh/rsync targets keep
# the user through RIGWEB_HUB_DEPLOY_USER. An explicit DEPLOY_USER wins over
# an embedded one; when neither is set the VPS-contact section resolves the
# user once via ssh whoami (the previous behaviour).
case "$RIGWEB_HUB_HOST" in
  *@*)
    _hub_embedded_user=${RIGWEB_HUB_HOST%%@*}
    RIGWEB_HUB_HOST=${RIGWEB_HUB_HOST#*@}
    [ -n "$RIGWEB_HUB_DEPLOY_USER" ] || RIGWEB_HUB_DEPLOY_USER=$_hub_embedded_user
    ;;
esac

# BatchMode: without it ssh hangs on an interactive password prompt
# (ConnectTimeout covers the connection only) and the deploy stalls silently.
SSH_OPTS=${SSH_OPTS:--o BatchMode=yes -o ConnectTimeout=10 -o ServerAliveInterval=15 -o ServerAliveCountMax=4}
case "$SSH_OPTS" in *BatchMode*) ;; *) SSH_OPTS="$SSH_OPTS -o BatchMode=yes" ;; esac
case "$SSH_OPTS" in *ConnectTimeout*) ;; *) SSH_OPTS="$SSH_OPTS -o ConnectTimeout=10" ;; esac

# SSH_OPTS is parsed as shell words (the same python shlex approach as
# deploy/deploy.sh): a quoted ProxyCommand stays one argument, and no
# substitution in the value can become code.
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

# rsync -e takes ONE string (not an array), so the SSH_ARGV words are
# %q-escaped: a quoted ProxyCommand with spaces parses the same in both
# branches.
_rsync_ssh_cmd=ssh
if [ "${#SSH_ARGV[@]}" -gt 0 ]; then
  _rsync_ssh_cmd+=" $(printf '%q ' "${SSH_ARGV[@]}")"
fi

# DELIBERATE MIRROR: _sh_quote/_ssh_bash_stdin/_ssh_bash below, _sed_escape,
# _need and the SSH_OPTS guards duplicate the same blocks in deploy/deploy.sh
# on purpose — the two deploy scripts stay standalone (consolidation is
# deferred work). Change both sides together. "Both sides" means the same
# behaviour, NOT identical bodies: _sed_escape exists in two different sed
# forms whose results are identical for every escapable character (backslash,
# |, &) — keep that equivalence when editing either side.
_sh_quote() { printf '%q' "$1"; }

# the ssh/rsync destination: the user only once it is resolved (the whoami
# fallback runs with RIGWEB_HUB_DEPLOY_USER empty — bare host, the previous
# behaviour); _ssh_bash_stdin and the rsync below share it
_ssh_target() {
  if [ -n "$RIGWEB_HUB_DEPLOY_USER" ]; then
    printf '%s@%s' "$RIGWEB_HUB_DEPLOY_USER" "$RIGWEB_HUB_HOST"
  else
    printf '%s' "$RIGWEB_HUB_HOST"
  fi
}

# Run a bash script on the VPS, passing the values as positional parameters:
# the local shell never interpolates them into the script text. The script's
# stdin comes from the caller (the unit and the env file travel over stdin —
# never through argv, never into the logs).
_ssh_bash_stdin() {
  local script=$1
  shift
  local cmd arg
  cmd="bash -c $(_sh_quote "$script") _"
  for arg in "$@"; do
    cmd+=" $(_sh_quote "$arg")"
  done
  ssh "${SSH_ARGV[@]}" "$(_ssh_target)" "$cmd"
}
_ssh_bash() {
  _ssh_bash_stdin "$@" </dev/null
}

_fail() {
  echo "FAIL: $*" >&2
  exit 1
}

_sed_escape() { printf '%s' "$1" | sed -e 's/[&|\\]/\\&/g'; }

# ---------------------------------------------------------------------------
# configuration validation
# ---------------------------------------------------------------------------

_validate_config() {
  if [ -z "$RIGWEB_HUB_HOST" ]; then
    _fail "RIGWEB_HUB_HOST is not set — put it in vps-hub/deploy.conf (cp deploy.conf.example deploy.conf) or export it"
  fi
  case "$RIGWEB_HUB_HOST" in
    *[!A-Za-z0-9._@:-]*)
      _fail "RIGWEB_HUB_HOST has unsupported characters: $RIGWEB_HUB_HOST (it is an ssh argument; no whitespace, no leading '-')"
      ;;
  esac
  case "$RIGWEB_HUB_HOST" in -*) _fail "RIGWEB_HUB_HOST must not start with '-' (it would parse as an ssh option)" ;; esac
  case "$RIGWEB_HUB_PORT" in
    ''|*[!0-9]*) _fail "RIGWEB_HUB_PORT must be a number, got: $RIGWEB_HUB_PORT" ;;
    *)
      [ "$RIGWEB_HUB_PORT" -ge 1 ] && [ "$RIGWEB_HUB_PORT" -le 65535 ] ||
        _fail "RIGWEB_HUB_PORT must be in 1..65535, got: $RIGWEB_HUB_PORT"
      ;;
  esac
  case "$RIGWEB_HUB_DEPLOY_DIR" in
    /?*|/*)
      case "$RIGWEB_HUB_DEPLOY_DIR" in
        *..*|/|/home|/home/*|/etc|/usr|/var|/opt|/root)
          _fail "RIGWEB_HUB_DEPLOY_DIR must be a dedicated absolute directory, got: $RIGWEB_HUB_DEPLOY_DIR"
          ;;
      esac
      ;;
    *) _fail "RIGWEB_HUB_DEPLOY_DIR must be an absolute path, got: $RIGWEB_HUB_DEPLOY_DIR" ;;
  esac
  case "$RIGWEB_HUB_USER" in
    ''|*[!A-Za-z0-9_-]*) _fail "RIGWEB_HUB_USER must be a plain account name, got: $RIGWEB_HUB_USER" ;;
  esac
  case "$RIGWEB_HUB_ENV_FILE" in
    /*) ;;
    *) _fail "RIGWEB_HUB_ENV_FILE must be an absolute path, got: $RIGWEB_HUB_ENV_FILE" ;;
  esac
}

_validate_config

if [ "$MODE" = check ]; then
  _step "configuration check (vps-hub/deploy.conf NOT read in this mode)"
  echo "   host: $RIGWEB_HUB_HOST, port: $RIGWEB_HUB_PORT, deploy dir: $RIGWEB_HUB_DEPLOY_DIR"
  echo "   service user: ${RIGWEB_HUB_USER:-<rigweb-hub>}, env file: $RIGWEB_HUB_ENV_FILE"
  echo "   certificate material: $CERTS_DIR"
  if [ -z "$RIGWEB_HUB_TUNNEL_TOKEN" ] || [ -z "$RIGWEB_HUB_KIOSK_TOKEN" ]; then
    echo "WARN: one or both tokens are empty — the deploy generates them (openssl rand -hex 32) and writes them back into vps-hub/deploy.conf" >&2
  fi
  if [ -z "$RIGWEB_HUB_DEPLOY_USER" ]; then
    echo "NOTE: RIGWEB_HUB_DEPLOY_USER is empty — taken from user@host or determined once via ssh whoami at deploy time"
  fi
  if [ ! -f "$RIGWEB_HUB_TLS_CERT" ] || [ ! -f "$RIGWEB_HUB_TLS_KEY" ] || [ ! -f "$RIGWEB_HUB_CA_FILE" ]; then
    echo "NOTE: the certificate material is not complete yet — gen-ca.sh creates it on the first deploy (idempotent)"
  fi
  echo "OK: configuration is valid"
  exit 0
fi

# ---------------------------------------------------------------------------
# tools BEFORE the heavy steps (plan §5.7): fail with the tool name and the
# install command, never halfway through a build
# ---------------------------------------------------------------------------

_step "tool checks"

_need() {
  # _need <command> <apt-package> <dnf-package> [hint]
  command -v "$1" >/dev/null 2>&1 && return 0
  _fail "$1 is required but not found — install it: apt install $2 (Debian/Ubuntu) or dnf install $3 (Fedora/RHEL)${4:+; $4}"
}

_need rsync rsync rsync
_need ssh openssh-client openssh-clients
_need openssl openssl openssl
_need python3 python3 python3

# the Rust toolchain: Docker is the primary path (the station's system rustc
# 1.70 without rustup is too old for the MSRV of the pinned crates); a local
# cargo is honoured only when it is new enough (plan §5.7)
RUST_MSRV_MINOR=77
TOOLCHAIN=
if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
  TOOLCHAIN=docker
  echo "OK: docker (daemon reachable) — the hub builds in the rust:1 image"
elif command -v cargo >/dev/null 2>&1 && command -v rustc >/dev/null 2>&1; then
  _rustc_version=$(rustc --version | awk '{print $2}')
  _rustc_major=${_rustc_version%%.*}
  _rustc_minor=$(printf '%s' "$_rustc_version" | cut -d. -f2)
  if [ "$_rustc_major" -gt 1 ] || { [ "$_rustc_major" -eq 1 ] && [ "${_rustc_minor:-0}" -ge "$RUST_MSRV_MINOR" ]; }; then
    TOOLCHAIN=local
    echo "OK: local cargo/rustc $_rustc_version (>= 1.$RUST_MSRV_MINOR)"
  else
    echo "WARN: local rustc $_rustc_version is older than the crates' MSRV (1.$RUST_MSRV_MINOR)" >&2
  fi
fi
if [ -z "$TOOLCHAIN" ]; then
  if command -v docker >/dev/null 2>&1; then
    _fail "docker is installed but the daemon is not reachable — start it (systemctl start docker) or add your user to the docker group"
  fi
  _fail "neither docker nor a cargo new enough for the MSRV (1.$RUST_MSRV_MINOR) is available — install docker (apt install docker.io / dnf install docker, then systemctl enable --now docker) or a current Rust toolchain; the hub does not build with the system rustc 1.70"
fi

# ---------------------------------------------------------------------------
# tokens: empty ones are generated and written back into vps-hub/deploy.conf
# (the file is local and git-ignored; nothing secret reaches the logs)
# ---------------------------------------------------------------------------

_set_conf_value() {
  # _set_conf_value <file> <key> <value> — replace the first "KEY=" line
  # (with or without the "export " prefix); append when the key is absent.
  # The value reaches awk on stdin, never through argv: a token must not
  # appear in /proc/<pid>/cmdline or ps. The replacement file is 0600 from
  # creation and atomically renamed over the config.
  local file=$1 key=$2 value=$3
  local tmp
  if [ ! -e "$file" ]; then
    (umask 077; printf '%s=%s\n' "$key" "$value" >> "$file")
    return 0
  fi
  tmp=$(mktemp "${file}.XXXXXX") || return 1
  if ! printf '%s\n' "$value" | awk -v key="$key" '
    NR == FNR { value = $0; next }
    !done && index($0, "export " key "=") == 1 {
      print "export " key "=" value
      done = 1
      next
    }
    !done && index($0, key "=") == 1 {
      print key "=" value
      done = 1
      next
    }
    { print }
    END { if (!done) print key "=" value }
  ' - "$file" > "$tmp"; then
    rm -f "$tmp"
    return 1
  fi
  chmod 600 "$tmp" || { rm -f "$tmp"; return 1; }
  mv -f "$tmp" "$file" || { rm -f "$tmp"; return 1; }
}

_ensure_tokens() {
  local conf=${HUB_DEPLOY_CONF-$HERE/deploy.conf}
  local generated=0
  # Fail BEFORE generating anything: a conf path that exists but is not a
  # regular file (e.g. /dev/null) would silently swallow the generated
  # tokens — every hub deploy would then hand the VPS new tokens while the
  # rig keeps calling with the old ones, breaking the tunnel after every
  # deploy. The check only applies when a token is actually missing: with
  # both tokens from the environment nothing is generated, and
  # HUB_DEPLOY_CONF=/dev/null stays the documented way to disable the
  # file. A MISSING conf is fine — it is created from deploy.conf.example
  # below. The early return also skips the chmod below on such a path.
  if [ -z "$RIGWEB_HUB_TUNNEL_TOKEN" ] || [ -z "$RIGWEB_HUB_KIOSK_TOKEN" ]; then
    if [ -e "$conf" ] && [ ! -f "$conf" ]; then
      echo "FAIL: $conf exists but is not a regular file — the tokens about to be generated would be lost" >&2
      echo "FAIL: point HUB_DEPLOY_CONF at a regular file (or remove the path to create it from deploy.conf.example), or export both tokens" >&2
      return 1
    fi
  fi
  if [ -z "$RIGWEB_HUB_TUNNEL_TOKEN" ]; then
    RIGWEB_HUB_TUNNEL_TOKEN=$(openssl rand -hex 32)
    generated=1
  fi
  if [ -z "$RIGWEB_HUB_KIOSK_TOKEN" ]; then
    RIGWEB_HUB_KIOSK_TOKEN=$(openssl rand -hex 32)
    generated=1
  fi
  [ "$generated" = 1 ] || return 0
  if [ ! -f "$conf" ]; then
    cp "$HERE/deploy.conf.example" "$conf"
    # the host line of the copy must not shadow the effective configuration
    echo "OK: created $conf from deploy.conf.example (it was missing)"
  fi
  _set_conf_value "$conf" RIGWEB_HUB_TUNNEL_TOKEN "$RIGWEB_HUB_TUNNEL_TOKEN"
  _set_conf_value "$conf" RIGWEB_HUB_KIOSK_TOKEN "$RIGWEB_HUB_KIOSK_TOKEN"
  chmod 600 "$conf"
  echo "OK: generated the missing token(s) into $conf (0600) — they never leave the workstation except through the VPS env file"
}

_ensure_tokens

# ---------------------------------------------------------------------------
# CA + leaf (plan §5.5): idempotent, on every run the fingerprint prints
# ---------------------------------------------------------------------------

_step "certificate material (gen-ca.sh)"
_gen_ca_args=(--certs-dir "$(dirname "$RIGWEB_HUB_TLS_CERT")" --host "$RIGWEB_HUB_HOST")
if [ -n "$RIGWEB_HUB_SAN_HOST" ]; then
  _gen_ca_args+=(--san-host "$RIGWEB_HUB_SAN_HOST")
fi
if [ "$FORCE_CA" = 1 ]; then
  _gen_ca_args+=(--force-ca)
fi
bash "$HERE/tools/gen-ca.sh" "${_gen_ca_args[@]}"
for _f in "$RIGWEB_HUB_TLS_CERT" "$RIGWEB_HUB_TLS_KEY" "$RIGWEB_HUB_CA_FILE"; do
  [ -f "$_f" ] || _fail "the certificate material is incomplete after gen-ca.sh: $_f is missing"
done

# ---------------------------------------------------------------------------
# deploy user + architecture (the VPS is contacted only in the real deploy)
# ---------------------------------------------------------------------------

_step "VPS contact"
# the user is already resolved above (embedded user@host split, conf or
# environment); only the whoami fallback is left — it sshes to the bare host
# with the default user, the previous behaviour
if [ -z "$RIGWEB_HUB_DEPLOY_USER" ]; then
  RIGWEB_HUB_DEPLOY_USER=$(_ssh_bash 'whoami') ||
    _fail "ssh to $RIGWEB_HUB_HOST failed and RIGWEB_HUB_DEPLOY_USER is empty — set it in vps-hub/deploy.conf"
fi
echo "OK: deploy user $RIGWEB_HUB_DEPLOY_USER, target $RIGWEB_HUB_DEPLOY_DIR"

STATION_ARCH=$(uname -m)
VPS_ARCH=$(_ssh_bash 'uname -m') ||
  _fail "ssh to $RIGWEB_HUB_HOST failed — the architecture check needs it"
echo "OK: architecture — station: $STATION_ARCH, VPS: $VPS_ARCH"

_docker_arch() {
  case "$1" in
    x86_64) echo amd64 ;;
    aarch64|arm64) echo arm64 ;;
    *) echo "" ;;
  esac
}

PLATFORM_ARG=()
_station_docker_arch=$(_docker_arch "$STATION_ARCH")
_vps_docker_arch=$(_docker_arch "$VPS_ARCH")
if [ -n "$_vps_docker_arch" ] && [ "$_vps_docker_arch" != "$_station_docker_arch" ]; then
  # cross build (plan §5.6): the rust:1 images are multi-arch; docker runs
  # them under qemu binfmt. Plan B when the cross linking misbehaves: build
  # on a machine of the VPS architecture (or on the VPS itself).
  PLATFORM_ARG=(--platform "linux/$_vps_docker_arch")
  echo "OK: cross build — docker --platform linux/$_vps_docker_arch"
elif [ -z "$_vps_docker_arch" ]; then
  echo "WARN: unknown VPS architecture '$VPS_ARCH' — building for the station architecture ($_station_docker_arch)" >&2
fi

# rsync must exist on the VPS too (the transfer needs the remote side)
_ssh_bash 'command -v rsync >/dev/null 2>&1' ||
  _fail "rsync is missing on the VPS — install it (apt install rsync / dnf install rsync); the transfer needs the remote side"

# ---------------------------------------------------------------------------
# cargo test + build (plan §5.6): Docker rust:1 with named-volume caches,
# or a local cargo new enough for the MSRV
# ---------------------------------------------------------------------------

CARGO_HOME_VOLUME=rigweb-hub-cargo
CARGO_TARGET_VOLUME=rigweb-hub-target

_ensure_volume_writable() {
  # named volumes start root-owned; the build runs as our uid — fix the
  # ownership once, then the test is a cheap no-op
  local volume=$1 mount=$2
  if ! docker run --rm --user "$(id -u):$(id -g)" -v "$volume:$mount" rust:1 \
      test -w "$mount" >/dev/null 2>&1; then
    echo "OK: fixing the ownership of the docker volume $volume"
    docker run --rm -v "$volume:$mount" rust:1 chown -R "$(id -u):$(id -g)" "$mount" >/dev/null
  fi
}

_docker_hub() {
  # the WHOLE CARGO_HOME is a named volume (not just registry/): cargo also
  # writes $CARGO_HOME/.package-cache, and an empty named volume is seeded
  # from the image on first use — the rustup shims in cargo/bin survive.
  # The target volume mounts at /target (NOT inside /src): a named volume
  # never syncs back to its host anchor directory, and staging extracts the
  # binary out of the volume itself (see "staging the transfer" below).
  docker run --rm "${PLATFORM_ARG[@]+"${PLATFORM_ARG[@]}"}" \
    -v "$HERE:/src" -w /src \
    -v "$CARGO_HOME_VOLUME:/usr/local/cargo" \
    -v "$CARGO_TARGET_VOLUME:/target" \
    -e CARGO_TARGET_DIR=/target \
    --user "$(id -u):$(id -g)" \
    -e CARGO_TERM_COLOR=never \
    rust:1 "$@"
}

_run_cargo() {
  if [ "$TOOLCHAIN" = docker ]; then
    _docker_hub cargo "$@"
  else
    (cd "$HERE" && cargo "$@")
  fi
}

_step "cargo test (rust:1 image: $( [ "$TOOLCHAIN" = docker ] && echo docker || echo "local cargo" ))"
if [ "$TOOLCHAIN" = docker ]; then
  docker image inspect rust:1 >/dev/null 2>&1 || docker pull rust:1
  _ensure_volume_writable "$CARGO_HOME_VOLUME" /usr/local/cargo
  _ensure_volume_writable "$CARGO_TARGET_VOLUME" /target
fi
_run_cargo test

_step "cargo build --release"
_run_cargo build --release

# ---------------------------------------------------------------------------
# staging + transfer: ONLY the binary, the certificates, the rendered unit
# and the rendered env file — the vps-hub/ sources never leave the workstation
# ---------------------------------------------------------------------------

_step "staging the transfer"
STAGING=$(mktemp -d)
_UNIT_TMP=$(mktemp)
trap 'rm -rf "$STAGING" "$_UNIT_TMP"' EXIT
mkdir -p "$STAGING/certs"
if [ "$TOOLCHAIN" = docker ]; then
  # the build output lives in the target NAMED VOLUME — extract the binary
  # into the staging directory (a named volume never syncs back to its host
  # anchor, so there is nothing to copy from vps-hub/target/)
  docker run --rm --user "$(id -u):$(id -g)" \
    -v "$CARGO_TARGET_VOLUME:/target" -v "$STAGING:/out" rust:1 \
    install -m 0755 /target/release/rig-web-hub /out/rig-web-hub ||
    _fail "the release binary is not in the $CARGO_TARGET_VOLUME volume — the build did not produce it"
  echo "OK: binary extracted from the target volume ($(du -h "$STAGING/rig-web-hub" | cut -f1))"
else
  BINARY="$HERE/target/release/rig-web-hub"
  [ -f "$BINARY" ] || _fail "the build did not produce $BINARY"
  install -m 0755 "$BINARY" "$STAGING/rig-web-hub"
  echo "OK: binary $BINARY ($(du -h "$BINARY" | cut -f1))"
fi
install -m 0644 "$RIGWEB_HUB_CA_FILE" "$STAGING/certs/ca.pem"
install -m 0644 "$RIGWEB_HUB_TLS_CERT" "$STAGING/certs/cert.pem"
install -m 0600 "$RIGWEB_HUB_TLS_KEY" "$STAGING/certs/key.pem"

# the unit template with the @PLACEHOLDER@ substitutions (deploy.sh is the
# only renderer; the repository template stays clean). The unit travels over
# stdin at install time — it is NOT part of the rsync transfer.
sed -e "s|@RIGWEB_HUB_USER@|$(_sed_escape "$RIGWEB_HUB_USER")|g" \
    -e "s|@RIGWEB_HUB_ENV_FILE@|$(_sed_escape "$RIGWEB_HUB_ENV_FILE")|g" \
    -e "s|@RIGWEB_HUB_BIN@|$(_sed_escape "$RIGWEB_HUB_DEPLOY_DIR/rig-web-hub")|g" \
    "$HERE/rig-web-hub.service" > "$_UNIT_TMP"

# the env file: every RIGWEB_HUB_* the runtime reads, with the VPS-side
# certificate paths. The tokens travel ONLY through this file (0600, owned
# by the service user) — never through the unit, never through argv.
REMOTE_CERT_DIR="$RIGWEB_HUB_DEPLOY_DIR/certs"
{
  echo "RIGWEB_HUB_HOST=$RIGWEB_HUB_HOST"
  echo "RIGWEB_HUB_PORT=$RIGWEB_HUB_PORT"
  echo "RIGWEB_HUB_TUNNEL_TOKEN=$RIGWEB_HUB_TUNNEL_TOKEN"
  echo "RIGWEB_HUB_KIOSK_TOKEN=$RIGWEB_HUB_KIOSK_TOKEN"
  echo "RIGWEB_HUB_TLS_CERT=$REMOTE_CERT_DIR/cert.pem"
  echo "RIGWEB_HUB_TLS_KEY=$REMOTE_CERT_DIR/key.pem"
  echo "RIGWEB_HUB_CA_FILE=$REMOTE_CERT_DIR/ca.pem"
  # optional caps: forwarded only when the operator set them
  if [ -n "${RIGWEB_HUB_MAX_BODY_KB:-}" ]; then echo "RIGWEB_HUB_MAX_BODY_KB=$RIGWEB_HUB_MAX_BODY_KB"; fi
  if [ -n "${RIGWEB_HUB_MAX_RESPONSE_MB:-}" ]; then echo "RIGWEB_HUB_MAX_RESPONSE_MB=$RIGWEB_HUB_MAX_RESPONSE_MB"; fi
  if [ -n "${RIGWEB_HUB_RATE_PER_MIN:-}" ]; then echo "RIGWEB_HUB_RATE_PER_MIN=$RIGWEB_HUB_RATE_PER_MIN"; fi
} > "$STAGING/rig-web-hub.env"
chmod 600 "$STAGING/rig-web-hub.env"

REMOTE_HOME=$(_ssh_bash 'printf %s "$HOME"') ||
  _fail "cannot determine the home directory of $RIGWEB_HUB_DEPLOY_USER@$RIGWEB_HUB_HOST"
REMOTE_STAGING="$REMOTE_HOME/.cache/rig-web-hub-deploy"
_step "rsync to $(_ssh_target):$REMOTE_STAGING"
_ssh_bash 'mkdir -p "$1"' "$REMOTE_STAGING"
rsync -az --delete -e "$_rsync_ssh_cmd" \
  "$STAGING/" "$(_ssh_target):$REMOTE_STAGING/"

# ---------------------------------------------------------------------------
# remote install (sudo -n, like deploy/deploy.sh): service user, directories,
# binary + certificates, env file, unit, enable + restart
# ---------------------------------------------------------------------------

_step "remote install"
_ssh_bash '
set -euo pipefail
svc=$1
dir=$2
staging=$3
if ! id -u "$svc" >/dev/null 2>&1; then
  sudo -n useradd --system --no-create-home --shell /usr/sbin/nologin "$svc"
  echo "OK: created the service user $svc"
fi
sudo -n install -d -o "$svc" -g "$svc" -m 0755 "$dir" "$dir/certs"
sudo -n install -o "$svc" -g "$svc" -m 0755 "$staging/rig-web-hub" "$dir/rig-web-hub"
sudo -n install -o "$svc" -g "$svc" -m 0644 "$staging/certs/ca.pem" "$dir/certs/ca.pem"
sudo -n install -o "$svc" -g "$svc" -m 0644 "$staging/certs/cert.pem" "$dir/certs/cert.pem"
sudo -n install -o "$svc" -g "$svc" -m 0600 "$staging/certs/key.pem" "$dir/certs/key.pem"
echo "OK: binary and certificates installed under $dir"
' "$RIGWEB_HUB_USER" "$RIGWEB_HUB_DEPLOY_DIR" "$REMOTE_STAGING"

# the env file over stdin (never argv — the tokens must not reach ps)
_ssh_bash_stdin '
set -euo pipefail
svc=$1
envfile=$2
tmp=$(mktemp)
trap "rm -f \"$tmp\"" EXIT
cat > "$tmp"
sudo -n install -m 0600 -o "$svc" -g "$svc" "$tmp" "$envfile"
echo "OK: env file $envfile installed (0600, owner $svc)"
' "$RIGWEB_HUB_USER" "$RIGWEB_HUB_ENV_FILE" \
  < "$STAGING/rig-web-hub.env"

# the unit over stdin (the same pattern as deploy/deploy.sh _install_unit)
_ssh_bash_stdin '
set -euo pipefail
tmp=$(mktemp)
trap "rm -f \"$tmp\"" EXIT
cat > "$tmp"
sudo -n install -m 0644 -o root -g root "$tmp" /etc/systemd/system/rig-web-hub.service
sudo -n systemctl daemon-reload
sudo -n systemctl enable rig-web-hub.service
echo "OK: rig-web-hub.service installed and enabled"
' < "$_UNIT_TMP"

_step "restart"
_ssh_bash 'sudo -n systemctl restart rig-web-hub.service' ||
  _fail "systemctl restart rig-web-hub.service failed (sudo -n?) — check journalctl -u rig-web-hub"

# ---------------------------------------------------------------------------
# health-check: GET /healthz over TLS with the hub CA (the leaf carries
# IP:127.0.0.1 in its SAN, so the loopback probe validates)
# ---------------------------------------------------------------------------

_step "health-check /healthz"
if _ssh_bash '
set -euo pipefail
dir=$1
port=$2
url="https://127.0.0.1:$port/healthz"
for _ in 1 2 3 4 5 6 7 8 9 10; do
  if curl -sf -m 5 --cacert "$dir/certs/ca.pem" "$url"; then
    echo
    exit 0
  fi
  sleep 1
done
exit 1
' "$RIGWEB_HUB_DEPLOY_DIR" "$RIGWEB_HUB_PORT"; then
  echo "OK: the hub answers /healthz on $RIGWEB_HUB_HOST:$RIGWEB_HUB_PORT"
else
  _fail "the hub did not pass the health-check — journalctl -u rig-web-hub on the VPS"
fi

# the CA fingerprint one last time (plan §5.5: on EVERY run)
echo
echo "============================================================"
echo "rig-web hub deployed:"
echo "   binary:  $RIGWEB_HUB_DEPLOY_DIR/rig-web-hub"
echo "   service: rig-web-hub.service (user $RIGWEB_HUB_USER, env $RIGWEB_HUB_ENV_FILE)"
echo "   url:     https://$RIGWEB_HUB_HOST:$RIGWEB_HUB_PORT"
echo "   CA fingerprint (sha256): $(openssl x509 -in "$RIGWEB_HUB_CA_FILE" -noout -fingerprint -sha256 | cut -d= -f2-)"
echo "   kiosk trust: fetch the CA with android/rig-web-kiosk/tools/fetch-hub-ca.sh (first contact — verify the fingerprint by hand)"
echo "============================================================"
