# Private Call — Web

React 19 + MUI v9 + Vite. Material 3 tokens, dark/light, no divider lines,
single restrained colour, bold pill/superellipse shapes.

## Build / run
```sh
npm install --maxsockets=2
npm run build      # -> dist/ (serve same-origin with the SFU)
npm run dev        # proxies /api and /ws to 127.0.0.1:8080
```

## Home screen (v0.2.0)
Only: server IP:port input (last one remembered in `localStorage` `pc.server`,
defaults to the page host), room-number input, **创建** (generates a 6-digit
room number, fills + copies it) and **加入**. No name/token/settings: the
display name is auto-generated (`pc.autoName`), the token is fetched
internally. Join = `POST {room_id}` to the typed server (create-or-return),
then WS to that same server. Pure form logic lives in `src/join.ts`.

## Protocol (exact shared spec)
- `POST /api/rooms {room_id}` -> `{room_id, token, created, peers, ws_url}`
- `WS /ws?room=<id>&token=<t>&name=<n>`
- Client -> server: `{type:"offer",sdp}` `{type:"ice",candidate}`
  `{type:"leave"}` `{type:"state",mic,cam,screen}`
- Server -> client: `{type:"answer",sdp}` `{type:"ice",candidate}`
  `{type:"peers",peers:[{id,name,mic,cam,screen}]}` `{type:"peer-joined",peer}`
  `{type:"peer-left",peer_id}` `{type:"error",message}`
- `peers` is treated as the remote-peer list; remote screen/camera state
  drives the main-stage layout. The WS URL is built from the typed server
  address (room/token/auto-name appended), not from `ws_url`.

## Media / low latency
- Relay-only: `iceServers=[]` always (no STUN/TURN, no settings screen).
  Persisted in `localStorage`: `pc.server` (last server), `pc.autoName`,
  `pc.theme`.
- 3 sendrecv transceivers in fixed order: audio, camera, screen. Remote tracks
  distinguished by transceiver index (mid order), distinct stream ids.
- Screen transceiver starts on a disabled black canvas placeholder track;
  `getDisplayMedia` track swaps in via `sender.replaceTrack` — no renegotiation.
  Same placeholder trick for denied camera (canvas) / mic (silent oscillator).
- H.264 preferred via `setCodecPreferences` (all other codecs kept after it).
  SDP passed through untouched, so `rtcp-fb` NACK/PLI stays browser-handled.
- Camera 720p30, ~1.2 Mbps, `maintain-framerate`. Screen captured up to
  1080p30, starts scaled to 720p at ~2 Mbps, `balanced`; adaptive ladder from
  `availableOutgoingBitrate` + RTT: good path -> 1080p/~4 Mbps, poor path ->
  ~480p/800 kbps (camera steps down too).
- Receiver `jitterBufferTarget=0` / `playoutDelayHint=0` where supported.
- Live stats chips (1 s `getStats`): RTT, jitter, loss %, down/up kbps,
  remote resolution/fps.
- Reconnect: WS close / ICE failed -> backoff 1/2/4/8/15 s (max 5 auto),
  banner + manual "立即重连"; each attempt re-POSTs the room number first
  (create-or-return, so an expired room / restarted server recovers); local
  tracks (incl. active screen share) reused.

## Unverified
No real-browser test yet (no Chromium in this VM): getUserMedia/getDisplayMedia
prompts, actual SFU interop, H.264 negotiation result, and stats values need a
real browser against the running server.
