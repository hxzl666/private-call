// Low-latency WebRTC helpers. Relay-only: the only ICE servers are the
// short-lived coturn credentials from the signaling server. No STUN, ever.
// NACK/PLI etc. are the browser's job — we never touch/strip SDP rtcp-fb lines.

export type TrackKind = 'audio' | 'camera' | 'screen';
// Fixed transceiver order (spec): 0=audio, 1=camera, 2=screen. Remote tracks
// are distinguished by transceiver index (mid order), stream id as fallback.
export const ORDER: TrackKind[] = ['audio', 'camera', 'screen'];

/** Keep relay candidates in SDP as well as trickled signaling candidates. */
export function filterRelayCandidates(sdp: string): string {
  return sdp.split(/\r?\n/)
    .filter((line) => !line.startsWith('a=candidate:') || / typ relay(?:\s|$)/i.test(line))
    .join('\r\n');
}

/** Bind an answerer's already-negotiated remote m-lines to its local tracks. */
export async function bindOfferTracks(
  pc: RTCPeerConnection, sdp: string, tracks: Record<TrackKind, MediaStreamTrack>,
): Promise<Partial<Record<TrackKind, RTCRtpSender>>> {
  const sections: Array<{ mid: string | null; kind: string }> = [];
  let current: { mid: string | null; kind: string } | null = null;
  for (const line of sdp.split(/\r?\n/)) {
    if (line.startsWith('m=')) {
      current = { mid: null, kind: line.slice(2).split(/\s+/, 1)[0] };
      sections.push(current);
    } else if (current && line.startsWith('a=mid:')) current.mid = line.slice(6).trim();
  }
  const senders: Partial<Record<TrackKind, RTCRtpSender>> = {};
  let videoIndex = 0;
  for (const section of sections) {
    const kind: TrackKind | null = section.kind === 'audio' ? 'audio'
      : section.kind === 'video' ? (videoIndex++ === 0 ? 'camera' : 'screen') : null;
    if (!kind || section.mid === null) continue;
    const transceiver = pc.getTransceivers().find((t) => t.mid === section.mid);
    if (transceiver) { await transceiver.sender.replaceTrack(tracks[kind]); senders[kind] = transceiver.sender; }
  }
  return senders;
}

export interface Stats {
  rttMs: number | null;
  jitterMs: number | null;
  lossPct: number | null;
  downKbps: number | null;
  upKbps: number | null;
  availUpKbps: number | null;
  fps: number | null;
  width: number | null;
  height: number | null;
  relayLocal: string | null;
  relayRemote: string | null;
}
export const EMPTY_STATS: Stats = {
  rttMs: null, jitterMs: null, lossPct: null, downKbps: null, upKbps: null,
  availUpKbps: null, fps: null, width: null, height: null, relayLocal: null, relayRemote: null,
};

/** Black placeholder video track so the screen transceiver exists from the
 *  first offer; later sender.replaceTrack(realScreen) needs no renegotiation. */
export function placeholderVideoTrack(): MediaStreamTrack {
  const canvas = document.createElement('canvas');
  canvas.width = 320; canvas.height = 180;
  const ctx = canvas.getContext('2d');
  if (ctx) { ctx.fillStyle = '#000'; ctx.fillRect(0, 0, 320, 180); }
  const stream = canvas.captureStream(1);
  const track = stream.getVideoTracks()[0];
  track.enabled = false;
  return track;
}

/** Silent audio track fallback when mic is denied, same renegotiation-free trick. */
export function silentAudioTrack(): MediaStreamTrack {
  const ac = new AudioContext();
  const dest = ac.createMediaStreamDestination();
  const osc = ac.createOscillator();
  const gain = ac.createGain();
  gain.gain.value = 0;
  osc.connect(gain).connect(dest);
  osc.start();
  return dest.stream.getAudioTracks()[0];
}

/** Order codecs H.264-first WITHOUT separating RTX from its primary codec
 *  (P3-13). getCapabilities() lists each primary immediately followed by its
 *  RTX; capabilities carry no payloadType, so the only reliable association
 *  is that original adjacency. Group [primary, rtx...] blocks, stable-sort
 *  blocks with H.264 first, keep RED/ULPFEC trailing in original order. */
export function orderCodecPreferences<T extends { mimeType: string }>(codecs: T[]): T[] {
  const blocks: T[][] = [];
  const trailing: T[] = [];
  for (const c of codecs) {
    const mime = c.mimeType.toLowerCase();
    if (mime === 'video/red' || mime === 'video/ulpfec') { trailing.push(c); continue; }
    if (mime === 'video/rtx' && blocks.length) { blocks[blocks.length - 1].push(c); continue; }
    blocks.push([c]);
  }
  const rank = (b: T[]) => (b[0].mimeType.toLowerCase() === 'video/h264' ? 0 : 1);
  // Array.prototype.sort is stable: original order kept within each rank.
  blocks.sort((a, b) => rank(a) - rank(b));
  return [...blocks.flat(), ...trailing];
}

/** Prefer H.264 (hardware encode/decode on most endpoints = lower latency).
 *  Must run pre-offer. */
export function preferH264(t: RTCRtpTransceiver): void {
  try {
    const caps = RTCRtpReceiver.getCapabilities?.('video');
    if (!caps || typeof t.setCodecPreferences !== 'function') return;
    if (!caps.codecs.some((c) => c.mimeType.toLowerCase() === 'video/h264')) return;
    t.setCodecPreferences(orderCodecPreferences(caps.codecs));
  } catch { /* unsupported browser: default codec order */ }
}

/** Minimise receiver playout buffering where supported (Chrome/Edge). */
export function minimisePlayout(receiver: RTCRtpReceiver): void {
  const r = receiver as RTCRtpReceiver & {
    jitterBufferTarget?: number | null;
    playoutDelayHint?: number | null;
  };
  try { if ('jitterBufferTarget' in r) r.jitterBufferTarget = 0; } catch { /* clamped/unsupported */ }
  try { if ('playoutDelayHint' in r) r.playoutDelayHint = 0; } catch { /* unsupported */ }
}

export interface SenderProfile { maxBitrate: number; maxFramerate: number; scaleDown: number }

export const CAMERA_START: SenderProfile = { maxBitrate: 1_200_000, maxFramerate: 30, scaleDown: 1 };
export const SCREEN_START: SenderProfile = { maxBitrate: 2_000_000, maxFramerate: 30, scaleDown: 1.5 }; // 1080p capture -> 720p start

export async function applySenderProfile(
  sender: RTCRtpSender, kind: 'camera' | 'screen', p: SenderProfile,
): Promise<void> {
  try {
    const params = sender.getParameters();
    if (!params.encodings?.length) params.encodings = [{}];
    const enc = params.encodings[0];
    enc.maxBitrate = p.maxBitrate;
    enc.maxFramerate = p.maxFramerate;
    enc.scaleResolutionDownBy = p.scaleDown;
    enc.networkPriority = 'high';
    enc.priority = 'high';
    (params as RTCRtpSendParameters & { degradationPreference?: string }).degradationPreference =
      kind === 'camera' ? 'maintain-framerate' : 'balanced';
    await sender.setParameters(params);
  } catch { /* sender not yet negotiated / browser quirk: retry next tick */ }
}

/** Adaptive ladder driven by candidate-pair availableOutgoingBitrate + RTT.
 *  Screen: 720p/2Mbps start, up to 1080p/~4Mbps when the path is good. */
export function adaptProfiles(availBps: number | null, rttMs: number | null): {
  camera: SenderProfile; screen: SenderProfile;
} {
  const good = availBps !== null && availBps > 3_500_000 && (rttMs === null || rttMs < 90);
  const ok = availBps === null || availBps > 1_800_000;
  const poor = availBps !== null && availBps < 800_000;
  if (good) return {
    camera: { maxBitrate: 1_500_000, maxFramerate: 30, scaleDown: 1 },
    screen: { maxBitrate: 4_000_000, maxFramerate: 30, scaleDown: 1 }, // full 1080p
  };
  if (poor) return {
    camera: { maxBitrate: 400_000, maxFramerate: 24, scaleDown: 2 }, // 360p
    screen: { maxBitrate: 800_000, maxFramerate: 20, scaleDown: 2.25 }, // ~480p
  };
  if (!ok) return {
    camera: { maxBitrate: 800_000, maxFramerate: 30, scaleDown: 1.5 },
    screen: { maxBitrate: 1_200_000, maxFramerate: 30, scaleDown: 2 },
  };
  return { camera: CAMERA_START, screen: SCREEN_START };
}

interface PrevCounters { at: number; inBytes: number; outBytes: number; lost: number; recv: number }

export async function readStats(
  pc: RTCPeerConnection, prev: PrevCounters | null,
): Promise<{ stats: Stats; counters: PrevCounters }> {
  const report = await pc.getStats();
  const s: Stats = { ...EMPTY_STATS };
  let inBytes = 0, outBytes = 0, lost = 0, recv = 0;
  let jitterWeighted = 0, jitterN = 0;
  let localCandidateId: string | undefined, remoteCandidateId: string | undefined;
  report.forEach((r) => {
    const v = r as unknown as Record<string, unknown>;
    if (r.type === 'candidate-pair' && (v.state === 'succeeded' || v.nominated || v.selected)) {
      if (typeof v.currentRoundTripTime === 'number') s.rttMs = v.currentRoundTripTime * 1000;
      if (typeof v.availableOutgoingBitrate === 'number') s.availUpKbps = v.availableOutgoingBitrate / 1000;
      localCandidateId = String(v.localCandidateId ?? '');
      remoteCandidateId = String(v.remoteCandidateId ?? '');
    } else if (r.type === 'local-candidate' && String(r.id) === localCandidateId) {
      s.relayLocal = String(v.candidateType ?? 'unknown');
    } else if (r.type === 'remote-candidate' && String(r.id) === remoteCandidateId) {
      s.relayRemote = String(v.candidateType ?? 'unknown');
    } else if (r.type === 'inbound-rtp') {
      if (typeof v.bytesReceived === 'number') inBytes += v.bytesReceived;
      if (typeof v.packetsLost === 'number') lost += Math.max(0, v.packetsLost);
      if (typeof v.packetsReceived === 'number') recv += v.packetsReceived;
      if (typeof v.jitter === 'number') { jitterWeighted += v.jitter * 1000; jitterN += 1; }
      if (v.kind === 'video' && typeof v.framesPerSecond === 'number' && v.framesPerSecond > 0) {
        // Prefer the largest (screen) stream's geometry/fps for display.
        const w = typeof v.frameWidth === 'number' ? v.frameWidth : 0;
        if (w >= (s.width ?? 0)) {
          s.fps = v.framesPerSecond;
          s.width = w || null;
          s.height = typeof v.frameHeight === 'number' ? v.frameHeight : null;
        }
      }
    } else if (r.type === 'outbound-rtp') {
      if (typeof v.bytesSent === 'number') outBytes += v.bytesSent;
    } else if (r.type === 'remote-inbound-rtp' && s.rttMs === null) {
      if (typeof v.roundTripTime === 'number') s.rttMs = v.roundTripTime * 1000;
    }
  });
  if (jitterN) s.jitterMs = jitterWeighted / jitterN;
  const now = performance.now();
  if (prev && now > prev.at) {
    const dt = (now - prev.at) / 1000;
    s.downKbps = Math.max(0, ((inBytes - prev.inBytes) * 8) / dt / 1000);
    s.upKbps = Math.max(0, ((outBytes - prev.outBytes) * 8) / dt / 1000);
    const dLost = lost - prev.lost, dRecv = recv - prev.recv;
    if (dLost + dRecv > 0) s.lossPct = (Math.max(0, dLost) / (dLost + dRecv)) * 100;
  }
  return { stats: s, counters: { at: now, inBytes, outBytes, lost, recv } };
}
export type { PrevCounters };
