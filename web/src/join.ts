// Secure helpers for room creation, TURN credentials and WSS signaling.
export const ROOM_ID_RE = /^[a-f0-9]{32}$/i;
export function generateRoomNumber(): string {
  const b = new Uint8Array(16); crypto.getRandomValues(b);
  return [...b].map(x => x.toString(16).padStart(2, '0')).join('');
}
export function validateRoomId(v: string): string | null {
  return ROOM_ID_RE.test(v.trim()) ? null : '房间号必须是32位随机十六进制值';
}
export function normaliseServerBase(raw: string, pageOrigin = ''): string {
  const value = raw.trim().replace(/\/+$/, '');
  const base = value ? (/^https?:\/\//i.test(value) ? new URL(value) : new URL(`${pageOrigin.startsWith('https:') ? 'https' : 'http'}://${value}`)) : new URL(pageOrigin);
  if (base.username || base.password || base.pathname !== '/' || base.search || base.hash) throw new Error('服务器地址无效');
  if (pageOrigin.startsWith('https:') && base.protocol !== 'https:') throw new Error('HTTPS 页面必须使用 HTTPS/WSS 信令服务器');
  if (base.protocol === 'http:' && base.hostname !== 'localhost' && base.hostname !== '127.0.0.1' && base.hostname !== '[::1]') throw new Error('生产环境必须使用 HTTPS/WSS');
  return base.origin;
}
export interface JoinedRoom { roomId: string; token: string; created: boolean }
export async function requestRoom(serverRaw: string, roomId: string, pageOrigin = '', token = ''): Promise<JoinedRoom> {
  const base = normaliseServerBase(serverRaw, pageOrigin);
  const res = await fetch(`${base}/api/rooms`, { method: 'POST', headers: {'Content-Type':'application/json'}, body: JSON.stringify({room_id:roomId.trim(), ...(token ? {token} : {})}), signal:AbortSignal.timeout(10000) });
  const data = await res.json().catch(() => ({})) as Record<string,unknown>;
  if (!res.ok) throw new Error(`服务器拒绝加入（HTTP ${res.status}）：${String(data.error ?? res.statusText ?? '未知错误')}`);
  const id=String(data.room_id ?? ''), t=String(data.token ?? '');
  if (!id || !t) throw new Error('服务端缺少 room_id/token');
  return {roomId:id, token:t, created:data.created===true};
}
export interface TurnCredentials { urls:string[]; username:string; credential:string; expires_at:number }
export async function requestTurn(serverRaw:string, room:JoinedRoom, pageOrigin=''):Promise<TurnCredentials> {
  const base=normaliseServerBase(serverRaw,pageOrigin);
  const r=await fetch(`${base}/api/rooms/${encodeURIComponent(room.roomId)}/turn-credentials?token=${encodeURIComponent(room.token)}`);
  if(!r.ok) throw new Error(`TURN凭证申请失败 HTTP ${r.status}`);
  const d=await r.json() as TurnCredentials;
  if(!d.urls?.length || !d.username || !d.credential) throw new Error('TURN凭证响应无效');
  return d;
}
export function buildWsUrl(serverRaw:string,room:string,token:string,name:string,pageOrigin=''):string {
 const u=new URL(normaliseServerBase(serverRaw,pageOrigin));u.protocol=u.protocol==='https:'?'wss:':'ws:';u.pathname='/ws';u.search='';u.searchParams.set('room',room);u.searchParams.set('token',token);u.searchParams.set('name',name);return u.toString();
}
