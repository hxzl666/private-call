#!/bin/sh
# Render coturn.conf template: render-coturn.sh <template> <output>
# Env: TURN_REALM, TURN_SHARED_SECRET (hex), TURN_EXTERNAL_IP (optional;
# empty deletes the external-ip line, matching docker-compose rendering).
set -eu
: "${TURN_REALM:?set TURN_REALM}"
: "${TURN_SHARED_SECRET:?set TURN_SHARED_SECRET}"
TEMPLATE=$1
OUTPUT=$2
sed -e "s|\${TURN_REALM}|$TURN_REALM|g" \
    -e "s|\${TURN_SHARED_SECRET}|$TURN_SHARED_SECRET|g" \
    -e "s|\${TURN_EXTERNAL_IP}|${TURN_EXTERNAL_IP:-}|g" \
    -e '/^external-ip=$/d' "$TEMPLATE" > "$OUTPUT"
if grep -qE '\$\{(TURN_REALM|TURN_SHARED_SECRET|TURN_EXTERNAL_IP)\}' "$OUTPUT"; then
  echo 'unrendered placeholder left in coturn config' >&2
  exit 1
fi
