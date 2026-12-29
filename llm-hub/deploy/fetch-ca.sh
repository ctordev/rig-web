#!/usr/bin/env bash
# fetch-ca.sh — prepare the CA certificate for handing to devices
# (plan §14.3, §13.5).
#
# The CA certificate is the trust anchor of the whole setup, so it is
# handled deliberately: this script verifies ca.pem in the CA directory,
# copies it to a transfer file outside the repository, and prints the
# steps for getting it onto each device. The transfer itself is a manual
# side-channel performed by the owner (scp, USB stick, ...): no CA bytes
# ever travel inside the provisioning QR. On Android the monitor app's
# "Import CA" settings action parses and stores the file (plan §13.3,
# §13.5); desktop clients can install it into the system trust store.
#
# Usage: fetch-ca.sh [-o <out-file>] <ca-dir>
#   <ca-dir>  directory holding ca.pem (make-ca.sh output)
#   -o        destination file (default: ./llm-hub-ca.pem; must be
#             OUTSIDE the repository tree)
#
# The copy is written with mode 0600. Requires openssl >= 1.1.1.
set -euo pipefail
umask 077

usage() {
  echo "usage: $0 [-o <out-file>] <ca-dir>" >&2
  exit 2
}

out_file=""
if [[ "${1:-}" == "-o" ]]; then
  [[ $# -ge 2 && -n "${2:-}" ]] || usage
  out_file="$2"
  shift 2
fi
[[ $# -eq 1 ]] || usage
ca_dir="$1"
ca_pem="$ca_dir/ca.pem"

command -v openssl >/dev/null 2>&1 || { echo "error: openssl not found" >&2; exit 1; }

[[ -f "$ca_pem" ]] || {
  echo "error: $ca_pem not found (run make-ca.sh first)" >&2
  exit 1
}
openssl x509 -in "$ca_pem" -noout >/dev/null 2>&1 || {
  echo "error: $ca_pem is not a valid X.509 certificate" >&2
  exit 1
}
if ! openssl x509 -in "$ca_pem" -noout -text | grep -q "CA:TRUE"; then
  echo "error: $ca_pem is not a CA certificate - refusing to hand it out" >&2
  exit 1
fi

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
      echo "Pass -o a path outside the repository (e.g. \$HOME/llm-hub-ca.pem)." >&2
      exit 1
      ;;
  esac
}

if [[ -z "$out_file" ]]; then
  out_file="$PWD/llm-hub-ca.pem"
fi
assert_outside_repo "$out_file"

# Create the destination directory if needed (umask 077 -> mode 0700).
mkdir -p "$(dirname "$out_file")"

cat "$ca_pem" > "$out_file"
chmod 600 "$out_file"

echo "CA certificate ready for transfer: $out_file (0600)"
openssl x509 -in "$out_file" -noout -subject -issuer -enddate -fingerprint -sha256
echo
echo "Hand the file to each device over a manual side-channel (scp, USB,"
echo "...); the transfer is the owner's step, not the app's:"
echo "  - Android monitor: Settings > \"Import CA\" parses and stores the"
echo "    file; the direct profile then trusts exactly this CA (plan"
echo "    §13.3, §13.5). A lost token is re-provisioned by scanning a"
echo "    fresh QR - the QR never carries the CA."
echo "  - Desktop/other clients: install into the trust store, e.g. copy"
echo "    to /usr/local/share/ca-certificates/llm-hub-ca.crt and run"
echo "    update-ca-certificates (Debian/Ubuntu)."
echo
echo "Compare the sha256 fingerprint above with the one make-ca.sh printed"
echo "when the CA was created, to confirm the copy is intact."
