#!/bin/sh
# Install coturn + private-call signaling unit (Debian/Ubuntu).
# Usage: TURN_HOST=turn.example.com TURN_REALM=turn.example.com \
#        TURN_SHARED_SECRET=<hex >=32 chars> [TURN_EXTERNAL_IP=<public ip>] \
#        sh install.sh [path-to-private-call-server]
set -eu
[ "$(id -u)" = 0 ] || { echo 'run as root' >&2; exit 2; }
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
BIN=${1:-}
: "${TURN_HOST:?set TURN_HOST}"
: "${TURN_REALM:?set TURN_REALM}"
: "${TURN_SHARED_SECRET:?set TURN_SHARED_SECRET (hex, at least 32 chars)}"
[ "${#TURN_SHARED_SECRET}" -ge 32 ] || { echo 'TURN_SHARED_SECRET too short' >&2; exit 2; }
command -v apt-get >/dev/null 2>&1 || { echo 'Debian/Ubuntu apt required' >&2; exit 2; }
apt-get update -qq
DEBIAN_FRONTEND=noninteractive apt-get install -y coturn
id private-call >/dev/null 2>&1 || useradd --system --no-create-home private-call
install -d -m 0750 -o root -g private-call /etc/private-call /opt/private-call
if [ -n "$BIN" ]; then
  install -m 0755 "$BIN" /opt/private-call/private-call-server
else
  echo 'No binary argument: copy private-call-server to /opt/private-call/ yourself.'
fi
umask 077
printf '%s\n' 'LISTEN=127.0.0.1:8080' "TURN_HOST=$TURN_HOST" "TURN_REALM=$TURN_REALM" \
  "TURN_SHARED_SECRET=$TURN_SHARED_SECRET" 'ALLOW_INSECURE_DEV=true' \
  > /etc/private-call/private-call.env
# Render coturn config (secret is hex, sed-safe). Cert paths in the template
# point at /certs; adjust to your TURN_HOST certificate before enabling.
TURN_EXTERNAL_IP=${TURN_EXTERNAL_IP:-} sh "$ROOT/deploy/render-coturn.sh" \
  "$ROOT/deploy/coturn.conf" /etc/private-call/turnserver.conf
chmod 600 /etc/private-call/turnserver.conf /etc/private-call/private-call.env
install -m 0644 "$ROOT/deploy/private-call.service" /etc/systemd/system/private-call.service
systemctl daemon-reload
echo 'Installed. Next:'
echo ' 1. Put TLS in front of 127.0.0.1:8080 (Caddyfile sample) or set TLS_CERT/TLS_KEY.'
echo ' 2. Point coturn cert/pkey in /etc/private-call/turnserver.conf at TURN_HOST certs;'
echo '    under your own unit/supervisor (distro coturn unit uses /etc/turnserver.conf).'
echo '    Behind NAT, re-run with TURN_EXTERNAL_IP=<public ip> (or edit external-ip).'
echo ' 3. Open firewall: 443/tcp, 3478/udp(+tcp), 5349/tcp, 49152-65535/udp.'
echo ' 4. systemctl enable --now private-call'
