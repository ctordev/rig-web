#!/usr/bin/env bash
# gen-ca.sh — the hub CA + leaf certificate generator (plan 2026-12-27 §5.5).
#
# Runs on the WORKSTATION during the first deploy (vps-hub/deploy.sh calls it);
# the certificate material travels to the VPS together with the binary —
# nothing is installed on the VPS itself. Mirror of the rig's TLS runbook
# (deploy/deploy.sh, _setup_tls): own CA (10 years) + a leaf on the VPS
# address, TLS 1.2+.
#
# Storage: vps-hub/certs/ (mode 0700; the CA key goes there too — the CA file
# itself is the public part). IDEMPOTENT: existing files are NEVER
# regenerated — only an explicit --force-ca does that. The CA fingerprint
# (sha256) is printed on EVERY run (first creation — from the new file,
# later runs — from the stored one): the manual first-contact check of the
# kiosk, like with the rig CA.
#
# Usage:
#   gen-ca.sh [--certs-dir DIR] [--host HOST] [--san-host HOST] [--force-ca]
#
#   --certs-dir DIR   where the material lives (default: <repo>/vps-hub/certs)
#   --host HOST       the VPS address for the leaf SAN (default: the
#                     RIGWEB_HUB_HOST environment variable)
#   --san-host HOST   an optional extra SAN hostname (DNS or IP)
#   --force-ca        regenerate the CA AND the leaf (default: never touch
#                     existing files)
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
CERTS_DIR="$HERE/../certs"
HOST=${RIGWEB_HUB_HOST:-}
SAN_HOST=${RIGWEB_HUB_SAN_HOST:-}
FORCE=0

usage() {
  # The help text is explicit (a heredoc, the pattern of deploy/deploy.sh and
  # vps-hub/deploy.sh): extracting it from the header by line numbers broke on
  # every header shift; keep this text in sync with the header by hand.
  cat <<'EOF'
gen-ca.sh — the hub CA + leaf certificate generator (plan 2026-12-27 §5.5).

Runs on the WORKSTATION during the first deploy (vps-hub/deploy.sh calls it);
the certificate material travels to the VPS together with the binary —
nothing is installed on the VPS itself. Mirror of the rig's TLS runbook
(deploy/deploy.sh, _setup_tls): own CA (10 years) + a leaf on the VPS
address, TLS 1.2+.

Storage: vps-hub/certs/ (mode 0700; the CA key goes there too — the CA file
itself is the public part). IDEMPOTENT: existing files are NEVER
regenerated — only an explicit --force-ca does that. The CA fingerprint
(sha256) is printed on EVERY run (first creation — from the new file,
later runs — from the stored one): the manual first-contact check of the
kiosk, like with the rig CA.

Usage:
  gen-ca.sh [--certs-dir DIR] [--host HOST] [--san-host HOST] [--force-ca]

  --certs-dir DIR   where the material lives (default: <repo>/vps-hub/certs)
  --host HOST       the VPS address for the leaf SAN (default: the
                    RIGWEB_HUB_HOST environment variable)
  --san-host HOST   an optional extra SAN hostname (DNS or IP)
  --force-ca        regenerate the CA AND the leaf (default: never touch
                    existing files)
EOF
}

is_ipv4() {
  [[ $1 =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --certs-dir)
      CERTS_DIR=${2:?--certs-dir needs a value}
      shift 2
      ;;
    --host)
      HOST=${2:?--host needs a value}
      shift 2
      ;;
    --san-host)
      SAN_HOST=${2:?--san-host needs a value}
      shift 2
      ;;
    --force-ca)
      FORCE=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "FAIL: unknown argument '$1' (see gen-ca.sh --help)" >&2
      exit 2
      ;;
  esac
done

if ! command -v openssl >/dev/null 2>&1; then
  echo "FAIL: openssl is required (Debian/Ubuntu: apt install openssl; Fedora: dnf install openssl)" >&2
  exit 1
fi
if [ -z "$HOST" ]; then
  echo "FAIL: no host for the leaf certificate — pass --host HOST or set RIGWEB_HUB_HOST" >&2
  exit 1
fi

mkdir -p "$CERTS_DIR"
chmod 700 "$CERTS_DIR"
umask 077

ca_pem="$CERTS_DIR/ca.pem"
ca_key="$CERTS_DIR/ca.key"
cert_pem="$CERTS_DIR/cert.pem"
key_pem="$CERTS_DIR/key.pem"

if [ "$FORCE" = 1 ]; then
  rm -f "$ca_pem" "$ca_key" "$cert_pem" "$key_pem" "$CERTS_DIR/ca.srl" "$CERTS_DIR/san.cnf"
  echo "OK: --force-ca — regenerating the CA and the leaf"
fi

# --- the CA: once, never regenerated (a stable trust anchor) -------------
if [ -e "$ca_pem" ] || [ -e "$ca_key" ]; then
  if [ ! -f "$ca_pem" ] || [ ! -f "$ca_key" ]; then
    echo "FAIL: $CERTS_DIR carries a half CA (ca.pem/ca.key) — refusing to regenerate the trust anchor; fix it by hand" >&2
    exit 1
  fi
  echo "OK: CA already present — keeping it (never regenerated)"
else
  openssl req -x509 -newkey rsa:2048 -nodes \
    -keyout "$ca_key" -out "$ca_pem" -days 3650 \
    -subj "/CN=rig-web hub CA" \
    -addext "basicConstraints=critical,CA:TRUE" \
    -addext "keyUsage=critical,keyCertSign,cRLSign" 2>/dev/null
  echo "OK: CA generated (10 years)"
fi

# --- the leaf: on the VPS address (+ the optional SAN host) ---------------
if [ -f "$cert_pem" ] && [ -f "$key_pem" ]; then
  echo "OK: leaf certificate already present — keeping it (use --force-ca to reissue)"
else
  # SAN: the host (IP: or DNS: by shape), the optional SAN host, plus the
  # loopback names the on-VPS health-check needs (mirror of the rig leaf)
  if is_ipv4 "$HOST"; then
    host_san="IP:$HOST"
  else
    host_san="DNS:$HOST"
  fi
  sans="$host_san,DNS:localhost,IP:127.0.0.1"
  if [ -n "$SAN_HOST" ]; then
    if is_ipv4 "$SAN_HOST"; then
      sans="$sans,IP:$SAN_HOST"
    else
      sans="$sans,DNS:$SAN_HOST"
    fi
  fi
  printf "subjectAltName=%s\n" "$sans" > "$CERTS_DIR/san.cnf"
  openssl req -new -newkey rsa:2048 -nodes \
    -keyout "$key_pem" -out "$CERTS_DIR/csr.pem" -subj "/CN=$HOST" 2>/dev/null
  openssl x509 -req -in "$CERTS_DIR/csr.pem" -CA "$ca_pem" -CAkey "$ca_key" \
    -CAcreateserial -days 3650 -extfile "$CERTS_DIR/san.cnf" -out "$cert_pem" 2>/dev/null
  rm -f "$CERTS_DIR/csr.pem"
  echo "OK: leaf certificate generated (SAN: $sans)"
fi

chmod 600 "$ca_key" "$key_pem"
chmod 644 "$ca_pem" "$cert_pem"

# the fingerprint on EVERY run (plan §5.5): the manual first-contact check
fingerprint=$(openssl x509 -in "$ca_pem" -noout -fingerprint -sha256 | cut -d= -f2-)
echo "OK: CA fingerprint (sha256): $fingerprint"
echo "OK: certificate material in $CERTS_DIR (ca.pem/cert.pem are public, keys are 0600)"
