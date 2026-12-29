#!/usr/bin/env bash
# issue-server-cert.sh — issue (or reissue) the llm-hub TLS server
# certificate, signed by the private CA (plan §14.1, §14.3).
#
# Usage: issue-server-cert.sh [--force] <ca-dir> <output-dir> <san> [san ...]
#
#   <ca-dir>     directory holding ca.key and ca.pem (make-ca.sh output)
#   <output-dir> where server.key and server.crt are written (both 0600,
#                directory mode 0700); must be OUTSIDE the repository
#   <san>        a DNS name or IP address that clients actually use to
#                reach the hub; repeat the argument for each one
#   --force      overwrite an existing server.key / server.crt (renewal)
#
# SAN guidance (plan §14):
#   - Include every connect address: the LAN interface address or hostname
#     clients dial (the address configured as `listen` in practice), any
#     hostname mapped to it, and the addresses used by every client class
#     (agent CLIs, the web UI, the monitor app over the LAN). `localhost`
#     and `127.0.0.1` are always included for local debugging.
#   - `listen` itself may be a bind address such as 0.0.0.0:8095 - a bind
#     address is not a connect address; never put 0.0.0.0 in the SAN.
#   - Renewal/reissue: re-run with --force (same CA, same or extended SAN
#     list), install the new files and restart the hub; devices keep
#     trusting the same CA and need no change.
#
# Writes (0600): server.key, server.crt. Requires openssl >= 1.1.1.
set -euo pipefail
umask 077

usage() {
  echo "usage: $0 [--force] <ca-dir> <output-dir> <san> [san ...]" >&2
  exit 2
}

force=0
args=()
for a in "$@"; do
  if [[ "$a" == "--force" ]]; then
    force=1
  else
    args+=("$a")
  fi
done
[[ ${#args[@]} -ge 3 ]] || usage
set -- "${args[@]}"

ca_dir="$1"
out_dir="$2"
shift 2
sans=("$@")

[[ -f "$ca_dir/ca.key" && -f "$ca_dir/ca.pem" ]] || {
  echo "error: $ca_dir does not contain ca.key and ca.pem (run make-ca.sh first)" >&2
  exit 1
}
command -v openssl >/dev/null 2>&1 || { echo "error: openssl not found" >&2; exit 1; }

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo_root="$(cd "$script_dir" && git rev-parse --show-toplevel 2>/dev/null || true)"
if [[ -z "$repo_root" ]]; then
  repo_root="$(cd "$script_dir/.." && pwd)"
fi

# Refuse to place key material inside the repository tree (plan §14.1).
assert_outside_repo() {
  local real
  real="$(realpath -m -- "$1")"
  case "$real" in
    "$repo_root"|"$repo_root"/*)
      echo "error: refusing to write inside the repository tree:" >&2
      echo "  $real" >&2
      echo "Pick a location outside the repository (e.g. /etc/llm-hub/tls" >&2
      echo "or a private directory under \$HOME) and re-run." >&2
      exit 1
      ;;
  esac
}
assert_outside_repo "$out_dir"

if [[ $force -eq 0 ]] && { [[ -e "$out_dir/server.key" || -e "$out_dir/server.crt" ]]; }; then
  echo "error: $out_dir already contains server.key or server.crt." >&2
  echo "To renew, re-run with --force." >&2
  exit 1
fi

is_ip() {
  local v="$1"
  if [[ "$v" == *:* ]]; then
    return 0
  fi
  if [[ "$v" =~ ^[0-9]{1,3}(\.[0-9]{1,3}){3}$ ]]; then
    return 0
  fi
  return 1
}

san_list=()
add_san() {
  local entry existing
  if is_ip "$1"; then
    entry="IP:$1"
  else
    entry="DNS:$1"
  fi
  for existing in ${san_list[@]+"${san_list[@]}"}; do
    if [[ "$existing" == "$entry" ]]; then
      return 0
    fi
  done
  san_list+=("$entry")
}

add_san localhost
add_san 127.0.0.1
for s in "${sans[@]}"; do
  add_san "$s"
done

mkdir -p "$out_dir"
chmod 700 "$out_dir"

csr="$out_dir/.server.csr.tmp"
ext_file="$out_dir/.server.ext.tmp"
trap 'rm -f "$csr" "$ext_file"' EXIT

openssl genrsa -out "$out_dir/server.key" 4096
chmod 600 "$out_dir/server.key"

openssl req -new -sha256 \
  -key "$out_dir/server.key" \
  -subj "/CN=${sans[0]}" \
  -out "$csr"

san_joined="$(IFS=,; echo "${san_list[*]}")"
{
  echo "basicConstraints=critical,CA:FALSE"
  echo "keyUsage=critical,digitalSignature,keyEncipherment"
  echo "extendedKeyUsage=serverAuth"
  echo "subjectAltName=$san_joined"
} > "$ext_file"

serial="0x$(openssl rand -hex 8)"
openssl x509 -req \
  -in "$csr" \
  -CA "$ca_dir/ca.pem" \
  -CAkey "$ca_dir/ca.key" \
  -set_serial "$serial" \
  -days 730 -sha256 \
  -extfile "$ext_file" \
  -out "$out_dir/server.crt"
chmod 600 "$out_dir/server.crt"

echo "Server certificate issued in $out_dir (valid 730 days):"
echo "  server.key  (0600) private key"
echo "  server.crt  (0600) certificate, signed by $ca_dir/ca.pem"
openssl x509 -in "$out_dir/server.crt" -noout -subject -enddate
echo "  SAN: $san_joined"
echo
echo "Next: install both files as tls.cert_file / tls.key_file (0600,"
echo "readable by the llm-hub service user), then restart the hub."
echo "Renewal: re-run with --force and restart the hub; devices keep"
echo "trusting the same CA."
