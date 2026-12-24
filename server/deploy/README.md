# Deployment: Axum signaling + coturn

Install packages and user, then build `server/` with Cargo. `deploy/install.sh` installs distro coturn and unit templates. It intentionally does not generate production secrets or claim a working deployment: set `/etc/private-call/private-call.env` with TURN_HOST, TURN_REALM and a random TURN_SHARED_SECRET (32+ bytes), and provide TLS cert/key via TLS_CERT/TLS_KEY or Caddy.

For coturn, render `coturn.conf` after replacing the `${TURN_*}` variables and certificate paths. Use `use-auth-secret`, do not enable `lt-cred-mech`, and protect the final config (`0600`). REST username is expiry timestamp plus opaque user tag; credential is Base64 HMAC-SHA1. Never embed the shared secret in web/android.

TLS / hostnames

Use separate hostnames for signaling and TURN, e.g. `call.example.invalid` and `turn.example.invalid`. Point DNS directly to the host; do not proxy TURN through an HTTP CDN. `turns:` uses TCP/TLS 5349. The compose Caddy profile obtains HTTPS certificates for the configured domain; set its `PUBLIC_DOMAIN`, `ACME_EMAIL`, TURN_HOST/REALM/SHARED_SECRET and TURN_CERT_DIR. Compose network_mode host for coturn is intentional for UDP allocation. For a production environment, explicitly publish or route traffic as documented and verify the external address/NAT mappings.

Ports to permit in BOTH cloud firewall and host firewall:

| Port(s) | Protocol | Purpose |
|---|---|---|
| 443 | TCP | Caddy HTTPS/WSS |
| 3478 | UDP | TURN/UDP |
| 3478 | TCP | optional TURN/TCP |
| 5349 | TCP | TURN/TLS fallback |
| 49152-65535 | UDP | TURN relay allocations, configurable min/max |
| 80 | TCP | optional ACME HTTP challenge |

Do not expose Axum's internal port. TLS certificates must include the TURN hostname; reload/restart coturn after renewal. The sample config denies loopback/private/link-local/multicast peer ranges as a defense-in-depth measure. Review IPv6 policy and VPS NAT/external-ip settings before deployment.

systemd

Copy private-call.service, set its environment file and executable path, then `systemctl daemon-reload && systemctl enable --now private-call`. Coturn should run as a separate dedicated service/user. Restrict access to environment/config files.

Docker Compose

From the repo root, set the documented environment variables and run:
`docker compose -f server/deploy/docker-compose.yml --profile https up -d`
Caddy profile is optional; without it, configure an external TLS reverse proxy. Inspect generated config and port exposure before public deployment.

Tests and operational checks

`curl https://<signaling-host>/healthz` returns `ok`. `coturn` must be externally reachable on listener and allocation port range. Test with two actual clients and confirm each selected ICE candidate pair uses relay on both ends; a successful signaling handshake is not evidence that media relayed. No real VPS, firewall, certificate lifecycle, or hardware client is verified by this repository build.
