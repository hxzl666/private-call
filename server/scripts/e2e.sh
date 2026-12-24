#!/bin/sh
# Local signaling e2e: build, run on loopback with a throwaway TURN secret,
# run e2e.mjs. Media relay itself needs coturn (see scripts/turn_e2e.py).
set -eu
cd "$(dirname "$0")/.."
export PATH="$HOME/.cargo/bin:$PATH"
cargo build --release --locked
SECRET=$(head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n')
LISTEN=127.0.0.1:18080 ALLOW_INSECURE_DEV=true TURN_HOST=127.0.0.1 \
  TURN_REALM=127.0.0.1 TURN_SHARED_SECRET="$SECRET" \
  ./target/release/private-call-server &
SRV=$!
trap 'kill $SRV' EXIT INT TERM
sleep 1
curl -sf http://127.0.0.1:18080/healthz; echo " <- /healthz"
node scripts/e2e.mjs http://127.0.0.1:18080 "$SECRET"
