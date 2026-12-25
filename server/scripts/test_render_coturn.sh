#!/bin/sh
# Regression: install.sh rendering must not leave ${TURN_EXTERNAL_IP}
# (or any placeholder) literal in turnserver.conf.
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/../.." && pwd)
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
export TURN_REALM=turn.example.com
export TURN_SHARED_SECRET=0123456789abcdef0123456789abcdef

# Behind NAT: external-ip rendered.
TURN_EXTERNAL_IP=203.0.113.10 sh "$ROOT/server/deploy/render-coturn.sh" \
  "$ROOT/server/deploy/coturn.conf" "$TMP/with.conf"
grep -qx 'external-ip=203.0.113.10' "$TMP/with.conf"
! grep -qE '\$\{(TURN_REALM|TURN_SHARED_SECRET|TURN_EXTERNAL_IP)\}' "$TMP/with.conf"

# Public host: line deleted, no placeholder.
TURN_EXTERNAL_IP= sh "$ROOT/server/deploy/render-coturn.sh" \
  "$ROOT/server/deploy/coturn.conf" "$TMP/without.conf"
! grep -q '^external-ip=' "$TMP/without.conf"
! grep -qE '\$\{(TURN_REALM|TURN_SHARED_SECRET|TURN_EXTERNAL_IP)\}' "$TMP/without.conf"

# install.sh must go through the renderer (guard against regressing to
# a hand-rolled sed that forgets a placeholder).
grep -q 'render-coturn.sh' "$ROOT/server/deploy/install.sh"
echo RENDER_COTURN_OK
