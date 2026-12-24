# private-call server 0.3.0

Axum is signaling/control plane only; media is client-to-client WebRTC through coturn. It never accepts a media PeerConnection. See repository README for architecture and deployment.

HTTP endpoints:

- `GET /healthz` returns `ok`.
- `POST /api/rooms` body `{"room_id":"<32 hex chars>"}` creates an unpredictable 128-bit room. Response includes a separate random 256-bit `token` and `created:true`. Share both room_id and token securely. Join using the same body plus token; the response reports `created:false`.
- `GET /api/rooms/<room_id>/turn-credentials?token=<token>` returns TURN REST credentials and configured UDP/TLS urls.
- `GET /ws?room=<room_id>&token=<token>&name=<display>` upgrades to signaling. Offer, answer, ICE and state messages are relayed to the other peer. At most two peers are accepted.

Configuration: copy `config.example.toml`; provide TURN_HOST, TURN_REALM and TURN_SHARED_SECRET via environment (secret minimum 32 bytes). Optional TLS_CERT + TLS_KEY enable native TLS. Without those, startup fails unless ALLOW_INSECURE_DEV=true, which is for local-only development and prints a warning. CORS is disabled unless exact PUBLIC_ORIGINS are configured. Room state is in-memory and expires after 30 minutes once empty.

Test with `cargo test` from this directory. The old SFU media server, stats endpoint, and SFU client contract have been removed.
