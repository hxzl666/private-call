// Signaling e2e against a running server (ALLOW_INSECURE_DEV local instance).
// Usage: node server/scripts/e2e.mjs [base] [turnSecret]
// Covers: create, join-with-token, no-token 409, wrong-token 401,
// turn-credentials shape + coturn REST HMAC, two WS peers (peers list,
// peer-joined, offer/answer/ice relay, state->peers), third peer 409.
import assert from 'node:assert';
import { createHmac, randomBytes } from 'node:crypto';

const base = process.argv[2] ?? 'http://127.0.0.1:18080';
const secret = process.argv[3] ?? '';
const room = randomBytes(16).toString('hex');

async function post(body) {
  const r = await fetch(`${base}/api/rooms`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
  return { status: r.status, data: await r.json().catch(() => ({})) };
}

const a = await post({ room_id: room });
assert.equal(a.status, 200); assert.equal(a.data.created, true);
assert.match(a.data.token, /^[a-f0-9]{64}$/);
const noTok = await post({ room_id: room });
assert.equal(noTok.status, 409, 'join without token must be refused');
const wrong = await post({ room_id: room, token: 'f'.repeat(64) });
assert.equal(wrong.status, 401);
const b = await post({ room_id: room, token: a.data.token });
assert.equal(b.status, 200); assert.equal(b.data.created, false);
const bad = await post({ room_id: '123456' });
assert.equal(bad.status, 400);
console.log('rooms: create/join/409/401/400 ok');

const tr = await fetch(`${base}/api/rooms/${room}/turn-credentials?token=${a.data.token}`);
assert.equal(tr.status, 200);
const turn = await tr.json();
assert.ok(turn.urls.some((u) => u.startsWith('turn:') && u.includes('transport=udp')));
assert.match(turn.username, /^\d+:[a-f0-9]+$/);
if (secret) {
  const expect = createHmac('sha1', secret).update(turn.username).digest('base64');
  assert.equal(turn.credential, expect, 'coturn REST credential HMAC');
}
console.log('turn-credentials ok', turn.urls.join(' '));

function wsPeer(name) {
  const u = new URL(base);
  u.protocol = u.protocol === 'https:' ? 'wss:' : 'ws:';
  u.pathname = '/ws';
  u.searchParams.set('room', room);
  u.searchParams.set('token', a.data.token);
  u.searchParams.set('name', name);
  const ws = new WebSocket(u);
  const queue = []; const waiters = [];
  ws.onmessage = (ev) => {
    const m = JSON.parse(String(ev.data));
    const w = waiters.findIndex((x) => x.type === m.type);
    if (w >= 0) waiters.splice(w, 1)[0].resolve(m); else queue.push(m);
  };
  return {
    ws,
    opened: new Promise((res) => { ws.onopen = res; ws.onerror = () => {}; }),
    wait(type, ms = 5000) {
      const i = queue.findIndex((m) => m.type === type);
      if (i >= 0) return Promise.resolve(queue.splice(i, 1)[0]);
      return Promise.race([
        new Promise((resolve) => waiters.push({ type, resolve })),
        new Promise((_, rej) => setTimeout(() => rej(new Error(`timeout waiting ${type}`)), ms)),
      ]);
    },
    send(m) { ws.send(JSON.stringify(m)); },
  };
}

const pa = wsPeer('alice'); await pa.opened;
const helloA = await pa.wait('peers');
assert.deepEqual(helloA.peers, []);
const pb = wsPeer('bob'); await pb.opened;
const helloB = await pb.wait('peers');
assert.equal(helloB.peers.length, 1);
assert.equal(helloB.peers[0].name, 'alice');
const joined = await pa.wait('peer-joined');
assert.equal(joined.peer.name, 'bob');
console.log('ws peers/peer-joined ok');

// Existing peer offers; joiner answers; ICE both ways.
pa.send({ type: 'offer', sdp: 'v=0 offer' });
assert.equal((await pb.wait('offer')).sdp, 'v=0 offer');
pb.send({ type: 'answer', sdp: 'v=0 answer' });
assert.equal((await pa.wait('answer')).sdp, 'v=0 answer');
pa.send({ type: 'ice', candidate: { candidate: 'candidate:1 1 udp 1 1.2.3.4 5000 typ relay', sdpMid: '0', sdpMLineIndex: 0 } });
assert.match((await pb.wait('ice')).candidate.candidate, /typ relay/);
pb.send({ type: 'state', mic: false, cam: true, screen: false });
const peersAfterState = await pa.wait('peers');
assert.equal(peersAfterState.peers[0].mic, false);
console.log('ws offer/answer/ice/state relay ok');

// Third peer refused at handshake (409 -> ws error/close).
const pc = wsPeer('carol');
const third = await Promise.race([
  pc.opened.then(() => 'opened'),
  new Promise((res) => setTimeout(() => res('refused'), 1500)),
]);
assert.equal(third, 'refused', 'third peer must be refused');
pa.ws.close(); pb.ws.close();
console.log('E2E PASS');
