import { useCallback, useEffect, useRef, useState } from 'react';
import {
  Alert, Box, Button, Chip, CircularProgress, IconButton, Snackbar, Stack,
  TextField, ThemeProvider, Tooltip, Typography, CssBaseline,
} from '@mui/material';
import MicIcon from '@mui/icons-material/Mic';
import MicOffIcon from '@mui/icons-material/MicOff';
import VideocamIcon from '@mui/icons-material/Videocam';
import VideocamOffIcon from '@mui/icons-material/VideocamOff';
import ScreenShareIcon from '@mui/icons-material/ScreenShare';
import StopScreenShareIcon from '@mui/icons-material/StopScreenShare';
import CallEndIcon from '@mui/icons-material/CallEnd';
import ContentCopyIcon from '@mui/icons-material/ContentCopy';
import DarkModeIcon from '@mui/icons-material/DarkMode';
import LightModeIcon from '@mui/icons-material/LightMode';
import RefreshIcon from '@mui/icons-material/Refresh';
import PersonIcon from '@mui/icons-material/Person';
import { makeTheme } from './theme';
import {
  validateRoomId, generateRoomNumber, requestRoom, requestTurn, buildWsUrl,
} from './join';
import {
  ORDER, EMPTY_STATS, placeholderVideoTrack, silentAudioTrack, preferH264,
  minimisePlayout, applySenderProfile, adaptProfiles, readStats,
  filterRelayCandidates, bindOfferTracks,
  CAMERA_START, SCREEN_START, type Stats, type PrevCounters, type TrackKind,
} from './rtc';

interface Peer { id: string; name?: string; mic?: boolean; cam?: boolean; screen?: boolean }
interface RoomInfo { roomId: string; token: string; created: boolean }
type ConnState = 'idle' | 'connecting' | 'connected' | 'reconnecting' | 'failed';

const ls = {
  get: (k: string, d = '') => { try { return localStorage.getItem(`pc.${k}`) ?? d; } catch { return d; } },
  set: (k: string, v: string) => { try { localStorage.setItem(`pc.${k}`, v); } catch { /* private mode */ } },
};

/** Terminal server errors (P2-7): retrying cannot fix these. */
const FATAL_ERROR = /room full|bad token|unauthorized|room not found|invalid token/i;

/** A failed WS handshake exposes no HTTP status (close 1006), so a 401/404
 *  looks like a transient drop. Probe the turn-credentials endpoint
 *  (same token+room checks) to tell terminal auth/room errors from a network
 *  blip. Network/CORS failure of the probe itself is inconclusive -> null. */
async function probeTerminal(wsUrl: string, room: RoomInfo): Promise<string | null> {
  try {
    const u = new URL(wsUrl);
    u.protocol = u.protocol === 'wss:' ? 'https:' : 'http:';
    u.pathname = `/api/rooms/${encodeURIComponent(room.roomId)}/turn-credentials`;
    u.search = '';
    u.searchParams.set('token', room.token);
    const res = await fetch(u.toString());
    if (res.status === 401) return '令牌无效（401），请重新加入';
    if (res.status === 404) return '房间不存在（404），请重新加入';
    if (res.status === 409) return '房间已满（409）';
    return null;
  } catch { return null; }
}

function inviteText(room: RoomInfo, serverRaw: string): string {
  const u = new URL(window.location.href);
  u.search = '';
  // Token in the fragment: never sent to the server, stays out of logs/Referer.
  const frag = new URLSearchParams({ room: room.roomId, token: room.token });
  if (serverRaw.trim()) frag.set('server', serverRaw.trim());
  u.hash = frag.toString();
  return `Private Call\n服务器：${serverRaw.trim()}\n房间号：${room.roomId}\n${u.toString()}`;
}

async function copyText(text: string): Promise<boolean> {
  try { await navigator.clipboard.writeText(text); return true; } catch {
    const ta = document.createElement('textarea');
    ta.value = text; document.body.appendChild(ta); ta.select();
    let ok = false;
    try { ok = document.execCommand('copy'); } catch { ok = false; }
    ta.remove(); return ok;
  }
}

export default function App() {
  const params = new URLSearchParams(window.location.search);
  new URLSearchParams(window.location.hash.replace(/^#/, '')).forEach((v, k) => params.set(k, v));
  const [mode, setMode] = useState<'light' | 'dark'>(
    () => (ls.get('theme') === 'light' ? 'light' : 'dark'),
  );
  const [screen, setScreen] = useState<'home' | 'call'>('home');
  // v0.2.0: home is only server IP:port (remembered) + room number.
  // Name is auto-generated; the token is internal (derived from room number).
  const [autoName] = useState(() => {
    const saved = ls.get('autoName');
    if (saved) return saved;
    const fresh = `访客-${generateRoomNumber().slice(0, 4)}`;
    ls.set('autoName', fresh);
    return fresh;
  });
  const [server, setServer] = useState(
    () => params.get('server') ?? (ls.get('server') || window.location.host),
  );
  const [roomNumber, setRoomNumber] = useState(() => params.get('room') ?? '');
  const [inviteToken, setInviteToken] = useState(() => params.get('token') ?? '');
  const [busy, setBusy] = useState(false);
  const [toast, setToast] = useState('');
  const [error, setError] = useState('');

  const [conn, setConn] = useState<ConnState>('idle');
  const [room, setRoom] = useState<RoomInfo | null>(null);
  const [peers, setPeers] = useState<Peer[]>([]);
  const [micOn, setMicOn] = useState(true);
  const [camOn, setCamOn] = useState(true);
  const [sharing, setSharing] = useState(false);
  const [stats, setStats] = useState<Stats>(EMPTY_STATS);
  const [remoteTick, setRemoteTick] = useState(0);

  const pcRef = useRef<RTCPeerConnection | null>(null);
  const wsRef = useRef<WebSocket | null>(null);
  const localRef = useRef<{
    audio: MediaStreamTrack; camera: MediaStreamTrack;
    placeholder: MediaStreamTrack; screen: MediaStreamTrack | null;
  } | null>(null);
  const sendersRef = useRef<Partial<Record<TrackKind, RTCRtpSender>>>({});
  const remoteRef = useRef<Partial<Record<TrackKind, MediaStream>>>({});
  const remoteCamSeenRef = useRef(false); // latched on first real camera RTP
  const iceQueueRef = useRef<RTCIceCandidateInit[]>([]);
  const intentionalRef = useRef(false);
  const fatalRef = useRef(false); // terminal error: never auto-reconnect (P2-7)
  const offererRef = useRef(false);
  const attemptsRef = useRef(0);
  const reconnectTimerRef = useRef<number | undefined>(undefined);
  const stateRef = useRef({ mic: true, cam: true, screen: false });
  const roomRef = useRef<RoomInfo | null>(null);
  const countersRef = useRef<PrevCounters | null>(null);
  const connectGenRef = useRef(0);
  const reconnectPendingRef = useRef(false);
  const profileKeyRef = useRef('');

  const localVideoRef = useRef<HTMLVideoElement | null>(null);
  const remoteCamRef = useRef<HTMLVideoElement | null>(null);
  const remoteScreenRef = useRef<HTMLVideoElement | null>(null);
  const remoteAudioRef = useRef<HTMLAudioElement | null>(null);

  const showError = useCallback((m: string) => setError(m), []);

  useEffect(() => { ls.set('theme', mode); }, [mode]);

  const send = useCallback((msg: Record<string, unknown>) => {
    const ws = wsRef.current;
    if (ws && ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify(msg));
  }, []);
  const sendState = useCallback(() => {
    send({ type: 'state', ...stateRef.current });
  }, [send]);

  // ---- local media -------------------------------------------------------
  const acquireLocal = useCallback(async () => {
    if (localRef.current) return localRef.current;
    let audio: MediaStreamTrack | null = null;
    let camera: MediaStreamTrack | null = null;
    const videoConstraints: MediaTrackConstraints = {
      width: { ideal: 1280 }, height: { ideal: 720 },
      frameRate: { ideal: 30, max: 30 },
    };
    const audioConstraints: MediaTrackConstraints = {
      echoCancellation: true, noiseSuppression: true, autoGainControl: true,
    };
    try {
      const s = await navigator.mediaDevices.getUserMedia(
        { audio: audioConstraints, video: videoConstraints });
      audio = s.getAudioTracks()[0] ?? null;
      camera = s.getVideoTracks()[0] ?? null;
    } catch {
      try {
        const s = await navigator.mediaDevices.getUserMedia({ audio: audioConstraints });
        audio = s.getAudioTracks()[0] ?? null;
        showError('摄像头不可用，已仅用麦克风加入');
      } catch {
        try {
          const s = await navigator.mediaDevices.getUserMedia({ video: videoConstraints });
          camera = s.getVideoTracks()[0] ?? null;
          showError('麦克风不可用，已静音加入');
        } catch { showError('摄像头和麦克风都不可用，已以占位轨加入'); }
      }
    }
    if (!audio) { audio = silentAudioTrack(); stateRef.current.mic = false; setMicOn(false); }
    if (!camera) { camera = placeholderVideoTrack(); stateRef.current.cam = false; setCamOn(false); }
    camera.contentHint = 'motion';
    audio.enabled = stateRef.current.mic;
    camera.enabled = stateRef.current.cam;
    localRef.current = { audio, camera, placeholder: placeholderVideoTrack(), screen: null };
    return localRef.current;
  }, [showError]);

  // ---- connection --------------------------------------------------------
  const teardownPeer = useCallback(() => {
    window.clearTimeout(reconnectTimerRef.current);
    try { wsRef.current?.close(); } catch { /* already closed */ }
    try { pcRef.current?.close(); } catch { /* already closed */ }
    wsRef.current = null; pcRef.current = null;
    sendersRef.current = {}; remoteRef.current = {}; remoteCamSeenRef.current = false;
    iceQueueRef.current = []; countersRef.current = null; profileKeyRef.current = '';
    setRemoteTick((t) => t + 1);
  }, []);

  const connect = useCallback(async (info: RoomInfo) => {
    const gen = ++connectGenRef.current;
    let turn;
    try { turn = await requestTurn(server, info, window.location.origin); }
    catch (err) { setConn('failed'); showError(`无法获取 TURN 凭证：${String(err)}`); return; }
    // Validate the WS URL first (P3-10): a malformed server address/ws_url is
    // terminal, not an unhandled rejection leaving the UI on 连接中.
    let wsUrl: string;
    try {
      wsUrl = buildWsUrl(server, info.roomId, info.token, autoName, window.location.origin);
    } catch (err) {
      fatalRef.current = true;
      setConn('failed');
      showError(err instanceof Error ? err.message : `服务器地址无效：${String(err)}`);
      return;
    }
    let local: Awaited<ReturnType<typeof acquireLocal>>;
    try {
      local = await acquireLocal();
    } catch (err) {
      fatalRef.current = true;
      setConn('failed');
      showError(`无法获取本地媒体（需 HTTPS 或 localhost）：${String(err)}`);
      return;
    }
    if (gen !== connectGenRef.current) return; // hung up / superseded meanwhile
    teardownPeer();
    intentionalRef.current = false;
    if (roomRef.current === null) offererRef.current = info.created;
    roomRef.current = info; setRoom(info);
    setConn(attemptsRef.current > 0 ? 'reconnecting' : 'connecting');
    setPeers([]); setStats(EMPTY_STATS);

    const pc = new RTCPeerConnection({
      iceServers: [{ urls: turn.urls, username: turn.username, credential: turn.credential }],
      iceTransportPolicy: 'relay', bundlePolicy: 'max-bundle',
    });
    pcRef.current = pc;

    const tracks: Record<TrackKind, MediaStreamTrack> = {
      audio: local.audio,
      camera: local.camera,
      screen: local.screen ?? local.placeholder,
    };
    if (info.created) {
      for (const kind of ORDER) {
        const t = pc.addTransceiver(tracks[kind], {
          direction: 'sendrecv',
          streams: [new MediaStream([tracks[kind]])],
        });
        sendersRef.current[kind] = t.sender;
        if (kind !== 'audio') preferH264(t);
      }
      void applySenderProfile(sendersRef.current.camera!, 'camera', CAMERA_START);
      void applySenderProfile(sendersRef.current.screen!, 'screen', SCREEN_START);
    }

    pc.ontrack = (e) => {
      const idx = pc.getTransceivers().indexOf(e.transceiver);
      const midKind = e.transceiver.mid === null ? undefined : ORDER[idx];
      const kind: TrackKind = midKind ?? (e.track.kind === 'audio' ? 'audio' : 'camera');
      remoteRef.current[kind] = new MediaStream([e.track]);
      minimisePlayout(e.receiver);
      if (kind === 'camera' && !e.track.muted) remoteCamSeenRef.current = true;
      e.track.onunmute = () => {
        if (kind === 'camera') remoteCamSeenRef.current = true;
        setRemoteTick((t) => t + 1);
      };
      e.track.onmute = () => setRemoteTick((t) => t + 1);
      e.track.onended = () => setRemoteTick((t) => t + 1);
      setRemoteTick((t) => t + 1);
    };
    pc.onicecandidate = (e) => {
      if (e.candidate && / typ relay( |$)/.test(e.candidate.candidate)) {
        send({ type: 'ice', candidate: e.candidate.toJSON() });
      }
    };
    pc.onconnectionstatechange = () => {
      if (pcRef.current !== pc || fatalRef.current) return;
      if (pc.connectionState === 'connected') {
        attemptsRef.current = 0; setConn('connected');
      } else if (pc.connectionState === 'disconnected') {
        setConn('reconnecting');
        window.clearTimeout(reconnectTimerRef.current);
        reconnectTimerRef.current = window.setTimeout(() => scheduleReconnect(), 5000);
      } else if (pc.connectionState === 'failed') {
        scheduleReconnect();
      }
    };

    const ws = new WebSocket(wsUrl);
    wsRef.current = ws;
    let wsOpened = false;
    let pendingReoffer = false;
    let shouldOffer = offererRef.current; // fixed offerer role survives reconnects

    // One offer path for join + peer-joined renegotiation (P2-2). Wire SDP is
    // slot-labelled (P2-3); rtcp-fb nack/pli lines are otherwise untouched.
    const sendOffer = async (): Promise<void> => {
      const offer = await pc.createOffer();
      await pc.setLocalDescription({ type: 'offer', sdp: filterRelayCandidates(offer.sdp ?? '') });
      const sdp = filterRelayCandidates(pc.localDescription?.sdp ?? offer.sdp ?? '');
      send({ type: 'offer', sdp });
    };
    const reoffer = async (): Promise<void> => {
      if (pcRef.current !== pc || intentionalRef.current || fatalRef.current) return;
      if (pc.signalingState === 'have-local-offer') {
        // Previous peer left mid-negotiation: roll back, then offer fresh.
        try { await pc.setLocalDescription({ type: 'rollback' }); } catch { /* fall through */ }
      }
      if (pc.signalingState !== 'stable') { pendingReoffer = true; return; }
      try { await sendOffer(); } catch (err) { showError(`重新协商失败：${String(err)}`); }
    };

    ws.onopen = async () => {
      wsOpened = true;
      if (shouldOffer) {
        try { await sendOffer(); sendState(); }
        catch (err) { showError(`创建 offer 失败：${String(err)}`); }
      }
    };
    ws.onmessage = async (ev) => {
      let msg: Record<string, unknown>;
      try { msg = JSON.parse(String(ev.data)) as Record<string, unknown>; } catch { return; }
      try {
        switch (msg.type) {
          case 'offer': {
            const sdp = filterRelayCandidates(String(msg.sdp ?? ''));
            await pc.setRemoteDescription({ type: 'offer', sdp });
            sendersRef.current = await bindOfferTracks(pc, sdp, tracks);
            for (const c of iceQueueRef.current.splice(0)) await pc.addIceCandidate(c).catch(() => undefined);
            const answer = await pc.createAnswer();
            await pc.setLocalDescription({ type: 'answer', sdp: filterRelayCandidates(answer.sdp ?? '') });
            send({ type: 'answer', sdp: filterRelayCandidates(pc.localDescription?.sdp ?? answer.sdp ?? '') });
            break;
          }
          case 'answer': {
            const raw = msg.sdp as string | { sdp?: string } | undefined;
            const sdp = filterRelayCandidates(typeof raw === 'string' ? raw : (raw?.sdp ?? ''));
            await pc.setRemoteDescription({ type: 'answer', sdp });
            for (const c of iceQueueRef.current.splice(0)) {
              await pc.addIceCandidate(c).catch(() => undefined);
            }
            if (pendingReoffer) { pendingReoffer = false; await reoffer(); }
            break;
          }
          case 'ice': {
            const cand = msg.candidate as RTCIceCandidateInit | string | null;
            if (!cand) break;
            const init: RTCIceCandidateInit =
              typeof cand === 'string' ? { candidate: cand } : cand;
            // Relay-only both ways: a tampered peer must not make us dial
            // host/srflx candidates (IP leak / direct path).
            if (!/ typ relay( |$)/.test(init.candidate ?? '')) break;
            if (pc.remoteDescription) await pc.addIceCandidate(init).catch(() => undefined);
            else if (iceQueueRef.current.length < 64) iceQueueRef.current.push(init);
            break;
          }
          case 'peers': {
            // P1-1: never echo state in reply to peers — the server answers
            // every state with a fresh peers to the other side, so echoing
            // loops forever between two web clients. State is sent on join
            // and on local toggles only. Dedupe identical lists too.
            const next = Array.isArray(msg.peers) ? (msg.peers as Peer[]) : [];
            setPeers((p) => (JSON.stringify(p) === JSON.stringify(next) ? p : next));
            break;
          }
          case 'peer-joined': {
            const peer = (msg.peer ?? { id: msg.peer_id }) as Peer;
            if (peer?.id) setPeers((p) => [...p.filter((x) => x.id !== peer.id), peer]);
            // Server contract (P2-2): existing peer re-offers so the SFU
            // attaches the new peer's tracks to our senders; without it
            // media is one-way. One state push so the joiner sees our
            // mic/cam/screen (one-shot, peers handler does not echo).
            sendState();
            if (offererRef.current) { shouldOffer = true; await reoffer(); }
            break;
          }
          case 'state': {
            setPeers((p) => p.map((x) => ({
              ...x,
              mic: typeof msg.mic === 'boolean' ? msg.mic : x.mic,
              cam: typeof msg.cam === 'boolean' ? msg.cam : x.cam,
              screen: typeof msg.screen === 'boolean' ? msg.screen : x.screen,
            })));
            break;
          }
          case 'peer-left': {
            const id = (msg.peer_id ?? (msg.peer as Peer | undefined)?.id) as string | undefined;
            remoteCamSeenRef.current = false;
            if (id) setPeers((p) => p.filter((x) => x.id !== id));
            break;
          }
          case 'error': {
            const message = String(msg.message ?? '服务器错误');
            showError(message);
            // P2-7: room-full etc. are terminal — server closes right after;
            // flag fatal so ws.onclose does not burn 5 reconnect attempts.
            if (msg.fatal === true || FATAL_ERROR.test(message)) {
              fatalRef.current = true;
              setConn('failed');
            }
            break;
          }
          default: break;
        }
      } catch (err) { showError(`信令处理失败：${String(err)}`); }
    };
    ws.onclose = () => {
      if (intentionalRef.current || fatalRef.current || wsRef.current !== ws) return;
      if (!wsOpened) {
        // Handshake never completed: could be 401/404 (terminal, P2-7) or a
        // transient network failure. Probe before burning reconnect attempts.
        void probeTerminal(wsUrl, info).then((terminal) => {
          if (intentionalRef.current || wsRef.current !== ws) return;
          if (terminal) {
            fatalRef.current = true;
            setConn('failed');
            showError(terminal);
          } else {
            scheduleReconnect();
          }
        });
        return;
      }
      scheduleReconnect();
    };
    ws.onerror = () => { /* onclose follows and drives reconnect */ };

    function scheduleReconnect() {
      if (intentionalRef.current || fatalRef.current || !roomRef.current) return;
      if (reconnectPendingRef.current) return; // disconnected+failed+close fire together
      reconnectPendingRef.current = true;
      if (attemptsRef.current >= 5) { reconnectPendingRef.current = false; setConn('failed'); return; }
      attemptsRef.current += 1;
      setConn('reconnecting');
      const delay = Math.min(15000, 1000 * 2 ** (attemptsRef.current - 1));
      window.clearTimeout(reconnectTimerRef.current);
      reconnectTimerRef.current = window.setTimeout(() => {
        reconnectPendingRef.current = false;
        const cur = roomRef.current;
        if (!cur || intentionalRef.current) return;
        void (async () => {
          const fresh = await requestRoom(server, cur.roomId, window.location.origin, cur.token)
            .then((r) => ({ roomId: r.roomId, token: r.token, created: false }))
            .catch(() => cur);
          if (roomRef.current && !intentionalRef.current) void connect(fresh);
        })();
      }, delay);
    }
  }, [acquireLocal, autoName, send, sendState, server, showError, teardownPeer]);

  const enterCall = useCallback(async (info: RoomInfo) => {
    attemptsRef.current = 0;
    fatalRef.current = false;
    setScreen('call');
    await connect(info);
  }, [connect]);

  const hangup = useCallback(() => {
    connectGenRef.current += 1; // invalidate any in-flight connect()
    reconnectPendingRef.current = false;
    intentionalRef.current = true;
    fatalRef.current = false;
    send({ type: 'leave' });
    teardownPeer();
    const local = localRef.current;
    if (local) {
      [local.audio, local.camera, local.placeholder, local.screen]
        .forEach((t) => t?.stop());
      localRef.current = null;
    }
    stateRef.current = { mic: true, cam: true, screen: false };
    setMicOn(true); setCamOn(true); setSharing(false);
    setPeers([]); setRoom(null); roomRef.current = null;
    setConn('idle'); setScreen('home');
  }, [send, teardownPeer]);

  // ---- stats + adaptive bitrate ------------------------------------------
  useEffect(() => {
    if (screen !== 'call') return undefined;
    let tick = 0;
    const id = window.setInterval(async () => {
      const pc = pcRef.current;
      if (!pc) return;
      try {
        const { stats: s, counters } = await readStats(pc, countersRef.current);
        countersRef.current = counters;
        setStats(s);
        tick += 1;
        if (tick % 2 === 0) {
          const avail = s.availUpKbps !== null ? s.availUpKbps * 1000 : null;
          const profiles = adaptProfiles(avail, s.rttMs);
          const key = JSON.stringify(profiles);
          if (key !== profileKeyRef.current) {
            profileKeyRef.current = key;
            if (sendersRef.current.camera) {
              void applySenderProfile(sendersRef.current.camera, 'camera', profiles.camera);
            }
            if (sendersRef.current.screen) {
              void applySenderProfile(sendersRef.current.screen, 'screen', profiles.screen);
            }
          }
          pc.getReceivers().forEach(minimisePlayout);
        }
      } catch { /* pc closing */ }
    }, 1000);
    return () => window.clearInterval(id);
  }, [screen]);

  // ---- attach streams ------------------------------------------------------
  useEffect(() => {
    if (localVideoRef.current && localRef.current) {
      localVideoRef.current.srcObject = new MediaStream([localRef.current.camera]);
    }
  }, [screen, camOn, remoteTick]);
  useEffect(() => {
    if (remoteCamRef.current) remoteCamRef.current.srcObject = remoteRef.current.camera ?? null;
    if (remoteScreenRef.current) remoteScreenRef.current.srcObject = remoteRef.current.screen ?? null;
    if (remoteAudioRef.current) {
      remoteAudioRef.current.srcObject = remoteRef.current.audio ?? null;
      void remoteAudioRef.current.play().catch(() => undefined);
    }
  }, [remoteTick, screen]);

  // ---- controls ------------------------------------------------------------
  const toggleMic = () => {
    const next = !micOn;
    setMicOn(next); stateRef.current.mic = next;
    if (localRef.current) localRef.current.audio.enabled = next;
    sendState();
  };
  const toggleCam = () => {
    const next = !camOn;
    setCamOn(next); stateRef.current.cam = next;
    if (localRef.current) localRef.current.camera.enabled = next;
    sendState();
  };
  const stopShare = useCallback(async () => {
    const local = localRef.current;
    if (!local) return;
    local.screen?.stop();
    local.screen = null;
    setSharing(false); stateRef.current.screen = false;
    try { await sendersRef.current.screen?.replaceTrack(local.placeholder); } catch { /* renegotiation-free by design */ }
    sendState();
  }, [sendState]);
  const toggleShare = async () => {
    if (sharing) { await stopShare(); return; }
    try {
      const s = await navigator.mediaDevices.getDisplayMedia({
        video: {
          width: { ideal: 1920 }, height: { ideal: 1080 },
          frameRate: { ideal: 30, max: 30 },
        },
        audio: false,
      });
      const track = s.getVideoTracks()[0];
      if (!track || !localRef.current) { s.getTracks().forEach((t) => t.stop()); return; }
      track.contentHint = 'detail';
      localRef.current.screen = track;
      track.onended = () => { void stopShare(); };
      // replaceTrack on the pre-negotiated screen transceiver: no renegotiation.
      await sendersRef.current.screen?.replaceTrack(track);
      if (sendersRef.current.screen) {
        await applySenderProfile(sendersRef.current.screen, 'screen', SCREEN_START);
      }
      profileKeyRef.current = '';
      setSharing(true); stateRef.current.screen = true;
      sendState();
    } catch { showError('屏幕共享被取消或不可用'); }
  };

  // ---- home actions: Create makes a room + invite; Join uses invite token --
  const joinWith = async (roomId: string, token: string) => {
    setBusy(true);
    try {
      const joined = await requestRoom(server, roomId, window.location.origin, token);
      ls.set('server', server.trim());
      await enterCall({ roomId: joined.roomId, token: joined.token, created: joined.created });
    } catch (err) {
      showError(err instanceof Error ? err.message : `加入失败：${String(err)}`);
    } finally { setBusy(false); }
  };

  const createRoomNumber = async () => {
    if (!server.trim()) { showError('请输入服务器地址'); return; }
    const n = generateRoomNumber();
    setRoomNumber(n);
    setInviteToken('');
    await joinWith(n, '');
  };

  const join = async () => {
    const roomErr = validateRoomId(roomNumber);
    if (!server.trim()) { showError('请输入服务器地址'); return; }
    if (roomErr) { showError(roomErr); return; }
    await joinWith(roomNumber.trim(), inviteToken.trim());
  };

  const remoteSharing = peers.some((p) => p.screen);
  const remoteCamOff = peers.length > 0 && peers.every((p) => p.cam === false);
  // P3-17: the SFU pre-creates dummy slot tracks, so ontrack fires (muted,
  // black) before any peer joins. A remote camera only counts as present
  // when a peer is actually in the room and its track has unmuted (real RTP).
  const remoteCamTrack = remoteRef.current.camera?.getVideoTracks()[0];
  const remoteCamLive = peers.length > 0 && !!remoteCamTrack && !remoteCamOff
    && (remoteCamSeenRef.current || !remoteCamTrack.muted);
  const fmt = (v: number | null, unit: string, digits = 0) =>
    v === null ? `--${unit}` : `${v.toFixed(digits)}${unit}`;

  const controlBtn = (
    label: string, icon: React.ReactNode, onClick: () => void,
    opts: { active?: boolean; danger?: boolean } = {},
  ) => (
    <Tooltip title={label}>
      <IconButton
        aria-label={label} onClick={onClick}
        sx={{
          width: 60, height: 60,
          color: opts.danger ? '#fff' : undefined,
          bgcolor: opts.danger ? 'error.main' : opts.active ? 'primary.main' : 'action.selected',
          ...(opts.active && !opts.danger ? { color: 'primary.contrastText' } : {}),
          '&:hover': {
            bgcolor: opts.danger ? 'error.dark' : opts.active ? 'primary.dark' : 'action.hover',
          },
        }}
      >{icon}</IconButton>
    </Tooltip>
  );

  return (
    <ThemeProvider theme={makeTheme(mode)}>
      <CssBaseline />
      <Box sx={{ minHeight: '100dvh', bgcolor: 'background.default', color: 'text.primary' }}>
        {screen === 'home' ? (
          <Box sx={{ maxWidth: 480, mx: 'auto', px: 2.5, py: 6 }}>
            <Typography variant="h4" sx={{ mb: 1 }}>Private Call</Typography>
            <Typography color="text.secondary" sx={{ mb: 4 }}>
              创建房间后复制邀请给对方；或粘贴邀请链接加入。媒体只经 TURN 中转，不直连对方。
            </Typography>
            <Stack spacing={2.5}>
              <TextField
                label="服务器地址" fullWidth value={server}
                placeholder="call.example.com（HTTPS）"
                onChange={(e) => setServer(e.target.value)}
                onKeyDown={(e) => { if (e.key === 'Enter') void join(); }}
                slotProps={{ htmlInput: { autoCapitalize: 'none', autoCorrect: 'off' } }}
              />
              <TextField
                label="房间号" fullWidth value={roomNumber}
                placeholder="输入房间号，或点创建生成"
                onChange={(e) => setRoomNumber(e.target.value.trim())}
                onKeyDown={(e) => { if (e.key === 'Enter') void join(); }}
                slotProps={{ htmlInput: { maxLength: 32, autoCapitalize: 'none', autoCorrect: 'off' } }}
              />
              <TextField
                label="邀请令牌（加入对方房间时填，创建不用）" fullWidth value={inviteToken}
                onChange={(e) => setInviteToken(e.target.value.trim())}
                onKeyDown={(e) => { if (e.key === 'Enter') void join(); }}
                slotProps={{ htmlInput: { autoCapitalize: 'none', autoCorrect: 'off' } }}
              />
              <Stack direction="row" spacing={2}>
                <Button
                  variant="outlined" size="large" sx={{ flex: 1 }}
                  onClick={() => void createRoomNumber()}
                >创建</Button>
                <Button
                  variant="contained" size="large" sx={{ flex: 1 }}
                  disabled={busy || !server.trim() || !roomNumber.trim()}
                  onClick={() => void join()}
                >
                  {busy ? <CircularProgress size={24} color="inherit" /> : '加入'}
                </Button>
              </Stack>
            </Stack>
          </Box>
        ) : (
          <Box sx={{
            height: '100dvh', display: 'flex', flexDirection: 'column',
            p: { xs: 1.5, sm: 2.5 }, gap: 1.5, boxSizing: 'border-box',
          }}>
            <Stack direction="row" spacing={1} useFlexGap sx={{ flexWrap: "wrap", alignItems: "center" }}>
              <Chip
                label={conn === 'connected' ? '已连接'
                  : conn === 'failed' ? '连接失败'
                  : conn === 'reconnecting' ? '重连中…' : '连接中…'}
                color={conn === 'connected' ? 'primary' : conn === 'failed' ? 'error' : 'default'}
              />
              <Chip label={`房间 ${room?.roomId ?? '--'}`} />
              {peers.map((p) => (
                <Chip
                  key={p.id} icon={<PersonIcon />}
                  label={`${p.name || p.id}${p.mic === false ? ' · 静音' : ''}${p.screen ? ' · 共享中' : ''}`}
                />
              ))}
              {peers.length === 0 && <Chip label="等待对方加入…" />}
              <Box sx={{ flex: 1 }} />
              {room && (
                <Button
                  size="small" startIcon={<ContentCopyIcon />}
                  onClick={async () => setToast(
                    await copyText(inviteText(room, server)) ? '邀请已复制' : '复制失败')}
                >复制邀请</Button>
              )}
              <IconButton
                aria-label="切换深色/浅色" size="small"
                onClick={() => setMode(mode === 'dark' ? 'light' : 'dark')}
              >
                {mode === 'dark' ? <LightModeIcon /> : <DarkModeIcon />}
              </IconButton>
            </Stack>

            <Stack direction="row" spacing={1} useFlexGap sx={{ flexWrap: "wrap" }}>
              <Chip size="small" label={`RTT ${fmt(stats.rttMs, ' ms')}`} />
              <Chip size="small" label={`抖动 ${fmt(stats.jitterMs, ' ms')}`} />
              <Chip size="small" label={`ICE ${stats.relayLocal ?? '--'} ↔ ${stats.relayRemote ?? '--'}`} color={stats.relayLocal === 'relay' && stats.relayRemote === 'relay' ? 'success' : 'warning'} />
              <Chip size="small" label={`下行 ${fmt(stats.downKbps, ' kbps')}`} />
              <Chip size="small" label={`上行 ${fmt(stats.upKbps, ' kbps')}`} />
              <Chip
                size="small"
                label={stats.width ? `${stats.width}×${stats.height ?? '--'} · ${fmt(stats.fps, ' fps')}` : '-- fps'}
              />
            </Stack>

            {(conn === 'reconnecting' || conn === 'failed') && (
              <Alert
                severity={conn === 'failed' ? 'error' : 'warning'}
                sx={{ borderRadius: 5 }}
                action={(
                  <Button
                    color="inherit" size="small" startIcon={<RefreshIcon />}
                    onClick={() => {
                      attemptsRef.current = 0;
                      fatalRef.current = false;
                      const cur = roomRef.current;
                      if (!cur) return;
                      void requestRoom(server, cur.roomId, window.location.origin, cur.token)
                        .then((r) => connect({ roomId: r.roomId, token: r.token, created: false }))
                        .catch(() => connect(cur));
                    }}
                  >立即重连</Button>
                )}
              >
                {conn === 'failed' ? '连接已断开，自动重连失败。' : '连接中断，正在自动重连…'}
              </Alert>
            )}

            <Box sx={{
              position: 'relative', flex: 1, minHeight: 0,
              borderRadius: '36px', overflow: 'hidden', bgcolor: '#000',
            }}>
              {/* Main stage: remote screen when sharing, else remote camera. */}
              <video
                ref={remoteScreenRef} autoPlay playsInline muted
                style={{
                  position: 'absolute', inset: 0, width: '100%', height: '100%',
                  objectFit: 'contain', display: remoteSharing ? 'block' : 'none',
                }}
              />
              <video
                ref={remoteCamRef} autoPlay playsInline muted
                style={remoteSharing ? {
                  position: 'absolute', right: 16, top: 16, width: '22%', maxWidth: 260,
                  aspectRatio: '16/9', objectFit: 'cover', borderRadius: 24, zIndex: 2,
                } : {
                  position: 'absolute', inset: 0, width: '100%', height: '100%',
                  objectFit: 'contain',
                }}
              />
              <audio ref={remoteAudioRef} autoPlay />
              {!remoteCamLive && !remoteSharing && (
                <Box sx={{
                  position: 'absolute', inset: 0, display: 'grid', placeItems: 'center',
                  color: '#cfd8da', zIndex: 1, pointerEvents: 'none', bgcolor: '#000',
                }}>
                  <Stack spacing={1} sx={{ alignItems: "center" }}>
                    <PersonIcon sx={{ fontSize: 72 }} />
                    <Typography>
                      {peers.length === 0 ? '等待对方加入' : remoteCamOff ? '对方已关闭摄像头' : '等待对方画面…'}
                    </Typography>
                  </Stack>
                </Box>
              )}
              {/* Local preview, PiP-style. */}
              <Box sx={{
                position: 'absolute', right: 16, bottom: 16, width: '24%', maxWidth: 280,
                minWidth: 120, aspectRatio: '16/9', borderRadius: '24px',
                overflow: 'hidden', zIndex: 3, bgcolor: '#111',
              }}>
                <video
                  ref={localVideoRef} autoPlay playsInline muted
                  style={{
                    width: '100%', height: '100%', objectFit: 'cover',
                    transform: 'scaleX(-1)', display: camOn ? 'block' : 'none',
                  }}
                />
                {!camOn && (
                  <Box sx={{ height: '100%', display: 'grid', placeItems: 'center', color: '#cfd8da' }}>
                    <VideocamOffIcon />
                  </Box>
                )}
              </Box>
              {sharing && (
                <Chip
                  label="正在共享屏幕" color="primary"
                  sx={{ position: 'absolute', left: 16, top: 16, zIndex: 3 }}
                />
              )}
            </Box>

            <Stack direction="row" spacing={2} sx={{ py: 0.5, justifyContent: "center" }}>
              {controlBtn(micOn ? '静音' : '取消静音',
                micOn ? <MicIcon /> : <MicOffIcon />, toggleMic, { active: !micOn })}
              {controlBtn(camOn ? '关闭摄像头' : '打开摄像头',
                camOn ? <VideocamIcon /> : <VideocamOffIcon />, toggleCam, { active: !camOn })}
              {controlBtn(sharing ? '停止共享' : '共享屏幕',
                sharing ? <StopScreenShareIcon /> : <ScreenShareIcon />,
                () => void toggleShare(), { active: sharing })}
              {controlBtn('挂断', <CallEndIcon />, hangup, { danger: true })}
            </Stack>
          </Box>
        )}

        <Snackbar
          open={!!toast} autoHideDuration={2500} message={toast}
          onClose={() => setToast('')}
        />
        <Snackbar
          open={!!error} autoHideDuration={6000} onClose={() => setError('')}
          anchorOrigin={{ vertical: 'bottom', horizontal: 'center' }}
        >
          <Alert severity="error" variant="filled" onClose={() => setError('')} sx={{ borderRadius: 5 }}>
            {error}
          </Alert>
        </Snackbar>
      </Box>
    </ThemeProvider>
  );
}
