#!/usr/bin/env bash
# make-ca.sh — generate the private CA for the llm-hub TLS setup (plan §14.3).
#
# The CA is created once, at deployment time, and stored OUTSIDE the
# repository. It signs the hub server certificate (issue-server-cert.sh);
# its certificate (ca.pem) is the trust anchor that clients and Android
# devices come to trust (fetch-ca.sh prepares it for transfer, plan §13.5).
#
# Usage: make-ca.sh <output-dir>
#
# Creates in <output-dir> (directory mode 0700):
#   ca.key  the private CA key (0600). Back it up offline: it never leaves
#           the machine, and losing it forces a new CA plus a re-import on
#           every device.
#   ca.pem  the self-signed CA certificate (0600). Public by design, kept
#           0600 for uniformity with the rest of the key material.
#
# Refuses to write inside the repository tree and refuses to overwrite an
# existing CA. Requires openssl >= 1.1.1.
set -euo pipefail
umask 077

usage() {
  echo "usage: $0 <output-dir>" >&2
  exit 2
}

[[ $# -eq 1 ]] || usage
outdir="$1"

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
      echo "Pick a location outside the repository (e.g. /etc/llm-hub/ca" >&2
      echo "or a private directory under \$HOME) and re-run." >&2
      exit 1
      ;;
  esac
}
assert_outside_repo "$outdir"

command -v openssl >/dev/null 2>&1 || { echo "error: openssl not found" >&2; exit 1; }

mkdir -p "$outdir"
chmod 700 "$outdir"

if [[ -e "$outdir/ca.key" || -e "$outdir/ca.pem" ]]; then
  echo "error: $outdir already contains ca.key or ca.pem." >&2
  echo "The CA is created once - refusing to overwrite it. Use a different" >&2
  echo "output directory, or issue-server-cert.sh to renew the server cert." >&2
  exit 1
fi

openssl genrsa -out "$outdir/ca.key" 4096
chmod 600 "$outdir/ca.key"

openssl req -x509 -new -sha256 -days 3650 \
  -key "$outdir/ca.key" \
  -subj "/CN=llm-hub CA" \
  -addext "basicConstraints=critical,CA:TRUE" \
  -addext "keyUsage=critical,digitalSignature,keyCertSign,cRLSign" \
  -out "$outdir/ca.pem"
chmod 600 "$outdir/ca.pem"

echo "CA created in $outdir:"
echo "  ca.key  (0600) private key - back it up offline; losing it forces a"
echo "          new CA and a re-import on every device"
echo "  ca.pem  (0600) CA certificate - hand it to devices with fetch-ca.sh"
openssl x509 -in "$outdir/ca.pem" -noout -subject -enddate -fingerprint -sha256
echo
echo "Next: issue-server-cert.sh signs the hub server certificate with"
echo "this CA."
