//! private-call 0.3.0: Axum signaling only. Media remains DTLS-SRTP between
//! clients via coturn TURN relay; the server never sees media.
use axum::{
    extract::{ws::{Message, WebSocket, WebSocketUpgrade}, ConnectInfo, Path, Query, State},
    http::{header, HeaderMap, HeaderValue, Method, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use base64::{engine::general_purpose::STANDARD, Engine};
use hmac::{Hmac, Mac};
use serde::{Deserialize, Serialize};
use sha1::Sha1;
use std::{
    collections::HashMap,
    env,
    net::{IpAddr, SocketAddr},
    path::PathBuf,
    sync::{Arc, Mutex},
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use subtle::ConstantTimeEq;
use tokio::sync::mpsc;
use tower_http::cors::{AllowOrigin, CorsLayer};

type HmacSha1 = Hmac<Sha1>;
const ROOM_TTL_SECS: u64 = 30 * 60;
const MAX_ROOMS: usize = 4096;
const MAX_MESSAGE: usize = 256 * 1024;
const PEER_QUEUE: usize = 64;

#[derive(Clone, Deserialize, Default)]
struct Config {
    listen: Option<String>,
    public_origins: Option<Vec<String>>,
    allow_insecure_dev: Option<bool>,
    turn_ttl_seconds: Option<u64>,
    tls_cert: Option<String>,
    tls_key: Option<String>,
    static_dir: Option<String>,
}

#[derive(Clone)]
struct Settings {
    listen: String,
    origins: Vec<String>,
    insecure_dev: bool,
    turn_ttl: u64,
    turn_host: String,
    turn_udp: u16,
    turn_tcp: u16,
    turn_tls: u16,
    turn_realm: String,
    turn_secret: String,
    static_dir: Option<PathBuf>,
}

#[derive(Clone)]
struct AppState {
    settings: Settings,
    rooms: Arc<Mutex<HashMap<String, Room>>>,
    rates: Arc<Mutex<HashMap<String, Vec<u64>>>>,
}

struct Peer {
    tx: mpsc::Sender<String>,
    name: String,
    mic: bool,
    cam: bool,
    screen: bool,
}

struct Room {
    token: String,
    last_used: u64,
    peers: HashMap<String, Peer>,
}

impl Room {
    fn expired(&self, t: u64) -> bool {
        self.peers.is_empty() && t.saturating_sub(self.last_used) >= ROOM_TTL_SECS
    }
    fn peer_list(&self, exclude: &str) -> Vec<serde_json::Value> {
        self.peers
            .iter()
            .filter(|(id, _)| id.as_str() != exclude)
            .map(|(id, p)| {
                serde_json::json!({"id": id, "name": p.name, "mic": p.mic,
                                   "cam": p.cam, "screen": p.screen})
            })
            .collect()
    }
}

#[derive(Deserialize)]
struct CreateReq {
    room_id: Option<String>,
    token: Option<String>,
}
#[derive(Serialize)]
struct RoomResp {
    room_id: String,
    token: String,
    created: bool,
}
#[derive(Serialize)]
struct TurnResp {
    urls: Vec<String>,
    username: String,
    credential: String,
    expires_at: u64,
}
#[derive(Deserialize)]
struct WsQuery {
    room: String,
    token: String,
    name: Option<String>,
}
#[derive(Deserialize)]
struct TurnQuery {
    token: String,
}
#[derive(Deserialize)]
struct Signal {
    #[serde(rename = "type")]
    kind: String,
    #[serde(default)]
    mic: Option<bool>,
    #[serde(default)]
    cam: Option<bool>,
    #[serde(default)]
    screen: Option<bool>,
}

fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}
fn random_hex(n: usize) -> String {
    let mut b = vec![0u8; n];
    getrandom::fill(&mut b).expect("OS RNG unavailable");
    b.iter().map(|x| format!("{x:02x}")).collect()
}
fn eq(a: &str, b: &str) -> bool {
    a.as_bytes().ct_eq(b.as_bytes()).into()
}
fn hmac_secret(secret: &str, username: &str) -> String {
    let mut mac = HmacSha1::new_from_slice(secret.as_bytes()).expect("HMAC accepts any key length");
    mac.update(username.as_bytes());
    STANDARD.encode(mac.finalize().into_bytes())
}
fn env_u16(name: &str, default: u16) -> u16 {
    env::var(name).ok().and_then(|v| v.parse().ok()).unwrap_or(default)
}

fn cfg() -> Result<(Settings, Option<(String, String)>), String> {
    let path = env::var("PRIVATE_CALL_CONFIG").unwrap_or_else(|_| "config.toml".into());
    let c: Config = if std::path::Path::new(&path).exists() {
        toml::from_str(&std::fs::read_to_string(&path).map_err(|e| e.to_string())?)
            .map_err(|e| e.to_string())?
    } else {
        Config::default()
    };
    let secret = env::var("TURN_SHARED_SECRET")
        .map_err(|_| "TURN_SHARED_SECRET is required".to_string())?;
    if secret.len() < 32 {
        return Err("TURN_SHARED_SECRET must be at least 32 bytes".into());
    }
    let cert = env::var("TLS_CERT").ok().or(c.tls_cert);
    let key = env::var("TLS_KEY").ok().or(c.tls_key);
    if cert.is_some() != key.is_some() {
        return Err("TLS_CERT and TLS_KEY must be configured together".into());
    }
    let s = Settings {
        listen: env::var("LISTEN").ok().or(c.listen).unwrap_or_else(|| "127.0.0.1:8080".into()),
        origins: env::var("PUBLIC_ORIGINS")
            .ok()
            .map(|v| v.split(',').map(|x| x.trim().to_owned()).filter(|x| !x.is_empty()).collect())
            .or(c.public_origins)
            .unwrap_or_default(),
        insecure_dev: env::var("ALLOW_INSECURE_DEV")
            .ok()
            .map(|v| v == "true")
            .or(c.allow_insecure_dev)
            .unwrap_or(false),
        turn_ttl: env::var("TURN_TTL_SECONDS")
            .ok()
            .and_then(|v| v.parse().ok())
            .or(c.turn_ttl_seconds)
            .unwrap_or(3600),
        turn_host: env::var("TURN_HOST").map_err(|_| "TURN_HOST is required".to_string())?,
        turn_udp: env_u16("TURN_UDP_PORT", 3478),
        turn_tcp: env_u16("TURN_TCP_PORT", 0),
        turn_tls: env_u16("TURN_TLS_PORT", 5349),
        turn_realm: env::var("TURN_REALM").map_err(|_| "TURN_REALM is required".to_string())?,
        turn_secret: secret,
        static_dir: env::var("STATIC_DIR").ok().or(c.static_dir).map(PathBuf::from),
    };
    Ok((s, cert.zip(key)))
}

/// Rate-limit key: real peer IP; X-Forwarded-For only trusted from loopback
/// (local reverse proxy such as Caddy on the same host / compose network is
/// NOT loopback, so compose sets LISTEN on the internal network only and
/// Caddy is the sole ingress — see deploy README).
fn client_key(peer: SocketAddr, headers: &HeaderMap) -> String {
    if peer.ip().is_loopback() {
        if let Some(xff) = headers.get("x-forwarded-for").and_then(|v| v.to_str().ok()) {
            if let Some(first) = xff.split(',').next() {
                let first = first.trim();
                if first.parse::<IpAddr>().is_ok() {
                    return first.to_owned();
                }
            }
        }
    }
    peer.ip().to_string()
}

fn rate(state: &AppState, bucket: &str, key: &str, limit: usize) -> bool {
    let t = now();
    let mut r = state.rates.lock().unwrap();
    if r.len() > 65536 {
        r.retain(|_, v| v.iter().any(|x| t.saturating_sub(*x) < 60));
    }
    let v = r.entry(format!("{bucket}:{key}")).or_default();
    v.retain(|x| t.saturating_sub(*x) < 60);
    if v.len() >= limit {
        return false;
    }
    v.push(t);
    true
}

fn authorized(room: &Room, token: &str) -> bool {
    eq(&room.token, token)
}
fn origin_matches_host(origin: &str, host: &str) -> bool {
    let Some((scheme, authority)) = origin.split_once("://") else { return false };
    if !matches!(scheme, "http" | "https") || authority.is_empty() || authority.contains('/') {
        return false;
    }
    let Ok(origin_authority) = authority.parse::<axum::http::uri::Authority>() else { return false };
    let Ok(host_authority) = host.parse::<axum::http::uri::Authority>() else { return false };
    let default_port = if scheme == "https" { 443 } else { 80 };
    origin_authority.host().eq_ignore_ascii_case(host_authority.host())
        && origin_authority.port_u16().unwrap_or(default_port)
            == host_authority.port_u16().unwrap_or(default_port)
}
fn origin_ok(state: &AppState, headers: &HeaderMap) -> bool {
    let Some(origin) = headers.get(header::ORIGIN).and_then(|x| x.to_str().ok()) else {
        return true;
    };
    state.settings.origins.iter().any(|allowed| allowed == origin)
        || headers.get(header::HOST).and_then(|x| x.to_str().ok())
            .is_some_and(|host| origin_matches_host(origin, host))
}
fn error(status: StatusCode, text: &str) -> Response {
    (status, Json(serde_json::json!({"error": text}))).into_response()
}
async fn health() -> impl IntoResponse {
    (StatusCode::OK, "ok")
}

async fn create_room(
    State(s): State<AppState>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    Json(req): Json<CreateReq>,
) -> Response {
    if !origin_ok(&s, &headers) {
        return error(StatusCode::FORBIDDEN, "origin denied");
    }
    if !rate(&s, "rooms", &client_key(peer, &headers), 12) {
        return error(StatusCode::TOO_MANY_REQUESTS, "rate limited");
    }
    let room_id = req.room_id.unwrap_or_else(|| random_hex(16));
    if room_id.len() != 32 || !room_id.bytes().all(|b| b.is_ascii_hexdigit()) {
        return error(StatusCode::BAD_REQUEST, "room_id must be 128-bit hex");
    }
    let t = now();
    let mut rooms = s.rooms.lock().unwrap();
    rooms.retain(|_, r| !r.expired(t));
    match req.token {
        None => {
            if rooms.contains_key(&room_id) {
                return error(StatusCode::CONFLICT, "room exists; join with the invite token");
            }
            if rooms.len() >= MAX_ROOMS {
                return error(StatusCode::SERVICE_UNAVAILABLE, "room capacity reached");
            }
            let token = random_hex(32);
            rooms.insert(
                room_id.clone(),
                Room { token: token.clone(), last_used: t, peers: HashMap::new() },
            );
            Json(RoomResp { room_id, token, created: true }).into_response()
        }
        Some(token) => {
            let Some(room) = rooms.get_mut(&room_id) else {
                return error(StatusCode::NOT_FOUND, "room not found");
            };
            if !authorized(room, &token) {
                return error(StatusCode::UNAUTHORIZED, "invalid token");
            }
            room.last_used = t;
            Json(RoomResp { room_id, token, created: false }).into_response()
        }
    }
}

async fn turn_creds(
    State(s): State<AppState>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    Path(room_id): Path<String>,
    Query(q): Query<TurnQuery>,
    headers: HeaderMap,
) -> Response {
    if !origin_ok(&s, &headers) {
        return error(StatusCode::FORBIDDEN, "origin denied");
    }
    if !rate(&s, "turn", &client_key(peer, &headers), 30) {
        return error(StatusCode::TOO_MANY_REQUESTS, "rate limited");
    }
    let t = now();
    {
        let mut rooms = s.rooms.lock().unwrap();
        rooms.retain(|_, r| !r.expired(t));
        let Some(r) = rooms.get(&room_id) else {
            return error(StatusCode::NOT_FOUND, "room not found");
        };
        if !authorized(r, &q.token) {
            return error(StatusCode::UNAUTHORIZED, "invalid token");
        }
    }
    let expiry = t + s.settings.turn_ttl;
    let username = format!("{expiry}:{}", random_hex(12));
    let credential = hmac_secret(&s.settings.turn_secret, &username);
    let host = &s.settings.turn_host;
    let mut urls = Vec::new();
    if s.settings.turn_udp != 0 {
        urls.push(format!("turn:{host}:{}?transport=udp", s.settings.turn_udp));
    }
    if s.settings.turn_tcp != 0 {
        urls.push(format!("turn:{host}:{}?transport=tcp", s.settings.turn_tcp));
    }
    if s.settings.turn_tls != 0 {
        urls.push(format!("turns:{host}:{}?transport=tcp", s.settings.turn_tls));
    }
    Json(TurnResp { urls, username, credential, expires_at: expiry }).into_response()
}

async fn ws_handler(
    State(s): State<AppState>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    Query(q): Query<WsQuery>,
    ws: WebSocketUpgrade,
) -> Response {
    if !origin_ok(&s, &headers) {
        return error(StatusCode::FORBIDDEN, "origin denied");
    }
    if !rate(&s, "ws", &client_key(peer, &headers), 12) {
        return error(StatusCode::TOO_MANY_REQUESTS, "rate limited");
    }
    {
        let t = now();
        let mut rooms = s.rooms.lock().unwrap();
        rooms.retain(|_, r| !r.expired(t));
        let Some(r) = rooms.get(&q.room) else {
            return error(StatusCode::NOT_FOUND, "room not found");
        };
        if !authorized(r, &q.token) {
            return error(StatusCode::UNAUTHORIZED, "invalid token");
        }
        if r.peers.len() >= 2 {
            return error(StatusCode::CONFLICT, "room full");
        }
    }
    ws.max_message_size(MAX_MESSAGE).on_upgrade(move |sock| peer_conn(sock, s, q))
}

fn sanitize_name(name: Option<String>) -> String {
    let n: String = name
        .unwrap_or_default()
        .chars()
        .filter(|c| !c.is_control())
        .take(32)
        .collect();
    let n = n.trim().to_owned();
    if n.is_empty() { "对方".into() } else { n }
}

async fn peer_conn(mut socket: WebSocket, s: AppState, q: WsQuery) {
    let id = random_hex(12);
    let name = sanitize_name(q.name.clone());
    let (tx, mut rx) = mpsc::channel::<String>(PEER_QUEUE);
    let existing = {
        let mut rooms = s.rooms.lock().unwrap();
        let Some(r) = rooms.get_mut(&q.room) else { return };
        if !authorized(r, &q.token) || r.peers.len() >= 2 {
            None
        } else {
            let existing = r.peer_list(&id);
            for p in r.peers.values() {
                let _ = p.tx.try_send(
                    serde_json::json!({"type":"peer-joined",
                        "peer":{"id":id,"name":name,"mic":true,"cam":true,"screen":false}})
                    .to_string(),
                );
            }
            r.peers.insert(
                id.clone(),
                Peer { tx, name: name.clone(), mic: true, cam: true, screen: false },
            );
            r.last_used = now();
            Some(existing)
        }
    };
    let Some(existing) = existing else {
        let _ = socket
            .send(Message::Text(
                serde_json::json!({"type":"error","message":"room full","fatal":true})
                    .to_string()
                    .into(),
            ))
            .await;
        return;
    };
    let hello = serde_json::json!({"type":"peers","self_id":id,"peers":existing}).to_string();
    if socket.send(Message::Text(hello.into())).await.is_err() {
        cleanup_peer(&s, &q.room, &id);
        return;
    }
    let mut ping = tokio::time::interval(Duration::from_secs(25));
    ping.tick().await;
    let mut last_recv = tokio::time::Instant::now();
    let mut msg_times: Vec<u64> = Vec::new();
    loop {
        tokio::select! {
            _ = ping.tick() => {
                if last_recv.elapsed() > Duration::from_secs(90) { break; }
                if socket.send(Message::Ping(Vec::new().into())).await.is_err() { break; }
            }
            Some(out) = rx.recv() => {
                if socket.send(Message::Text(out.into())).await.is_err() { break; }
            }
            incoming = socket.recv() => {
                match incoming {
                    Some(Ok(Message::Text(text))) => {
                        last_recv = tokio::time::Instant::now();
                        let body = text.as_str();
                        if body.len() > MAX_MESSAGE { break; }
                        let t = now();
                        msg_times.retain(|x| t.saturating_sub(*x) < 60);
                        if msg_times.len() >= 600 { break; }
                        msg_times.push(t);
                        let Ok(v) = serde_json::from_str::<Signal>(body) else { continue };
                        match v.kind.as_str() {
                            "leave" => break,
                            "state" => {
                                let mut rooms = s.rooms.lock().unwrap();
                                if let Some(r) = rooms.get_mut(&q.room) {
                                    if let Some(p) = r.peers.get_mut(&id) {
                                        if let Some(m) = v.mic { p.mic = m; }
                                        if let Some(c) = v.cam { p.cam = c; }
                                        if let Some(sc) = v.screen { p.screen = sc; }
                                    }
                                    r.last_used = t;
                                    let others: Vec<(String, mpsc::Sender<String>)> = r.peers
                                        .iter()
                                        .filter(|(pid, _)| pid.as_str() != id)
                                        .map(|(pid, p)| (pid.clone(), p.tx.clone()))
                                        .collect();
                                    for (pid, ptx) in others {
                                        let list = r.peer_list(&pid);
                                        let _ = ptx.try_send(
                                            serde_json::json!({"type":"peers","peers":list})
                                                .to_string(),
                                        );
                                    }
                                }
                            }
                            "offer" | "answer" | "ice" => {
                                let mut rooms = s.rooms.lock().unwrap();
                                if let Some(r) = rooms.get_mut(&q.room) {
                                    r.last_used = t;
                                    for (pid, p) in &r.peers {
                                        if pid != &id {
                                            // Bounded queue: a slow/dead peer drops
                                            // signaling instead of growing memory.
                                            let _ = p.tx.try_send(body.to_owned());
                                        }
                                    }
                                }
                            }
                            _ => {}
                        }
                    }
                    Some(Ok(Message::Pong(_))) => { last_recv = tokio::time::Instant::now(); }
                    Some(Ok(Message::Close(_))) | None | Some(Err(_)) => break,
                    _ => {}
                }
            }
        }
    }
    cleanup_peer(&s, &q.room, &id);
}

fn cleanup_peer(s: &AppState, room_id: &str, id: &str) {
    let mut rooms = s.rooms.lock().unwrap();
    if let Some(r) = rooms.get_mut(room_id) {
        r.peers.remove(id);
        r.last_used = now();
        for p in r.peers.values() {
            let _ = p.tx.try_send(
                serde_json::json!({"type":"peer-left","peer_id":id}).to_string(),
            );
        }
    }
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let (settings, tls) = cfg().map_err(std::io::Error::other)?;
    let addr: SocketAddr = settings.listen.parse()?;
    if tls.is_none() && !settings.insecure_dev {
        return Err(
            "TLS_CERT/TLS_KEY required; set ALLOW_INSECURE_DEV=true only behind a local TLS proxy or for local development"
                .into(),
        );
    }
    if settings.insecure_dev {
        eprintln!("WARNING: plaintext HTTP/WS listener; expose only via TLS reverse proxy");
    }
    if settings.origins.is_empty() {
        eprintln!("CORS disabled (same-origin requests only)");
    }
    let state = AppState {
        settings: settings.clone(),
        rooms: Arc::new(Mutex::new(HashMap::new())),
        rates: Arc::new(Mutex::new(HashMap::new())),
    };
    // Janitor: expire empty rooms and stale rate buckets even with no traffic.
    {
        let st = state.clone();
        tokio::spawn(async move {
            let mut tick = tokio::time::interval(Duration::from_secs(60));
            loop {
                tick.tick().await;
                let t = now();
                st.rooms.lock().unwrap().retain(|_, r| !r.expired(t));
                st.rates
                    .lock()
                    .unwrap()
                    .retain(|_, v| v.iter().any(|x| t.saturating_sub(*x) < 60));
            }
        });
    }
    let cors = if settings.origins.is_empty() {
        CorsLayer::new().allow_origin(AllowOrigin::predicate(|_, _| false))
    } else {
        let origins = settings
            .origins
            .iter()
            .filter_map(|s| HeaderValue::from_str(s).ok())
            .collect::<Vec<_>>();
        CorsLayer::new()
            .allow_origin(origins)
            .allow_methods([Method::GET, Method::POST])
            .allow_headers([header::CONTENT_TYPE, header::AUTHORIZATION])
            .allow_credentials(false)
    };
    let mut app = Router::new()
        .route("/healthz", get(health))
        .route("/api/rooms", post(create_room))
        .route("/api/rooms/{room_id}/turn-credentials", get(turn_creds))
        .route("/ws", get(ws_handler))
        .layer(cors)
        .with_state(state);
    if let Some(dir) = &settings.static_dir {
        if dir.is_dir() {
            eprintln!("serving web UI from {}", dir.display());
            app = app.fallback_service(tower_http::services::ServeDir::new(dir));
        } else {
            eprintln!("STATIC_DIR {} not found; API only", dir.display());
        }
    }
    if let Some((cert, key)) = tls {
        let config = axum_server::tls_rustls::RustlsConfig::from_pem_file(cert, key).await?;
        axum_server::bind_rustls(addr, config)
            .serve(app.into_make_service_with_connect_info::<SocketAddr>())
            .await?;
    } else {
        let listener = tokio::net::TcpListener::bind(addr).await?;
        axum::serve(listener, app.into_make_service_with_connect_info::<SocketAddr>()).await?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_state() -> AppState {
        AppState {
            settings: Settings {
                listen: String::new(),
                origins: vec![],
                insecure_dev: true,
                turn_ttl: 1,
                turn_host: String::new(),
                turn_udp: 1,
                turn_tcp: 0,
                turn_tls: 1,
                turn_realm: String::new(),
                turn_secret: "x".into(),
                static_dir: None,
            },
            rooms: Arc::new(Mutex::new(HashMap::new())),
            rates: Arc::new(Mutex::new(HashMap::new())),
        }
    }

    #[test]
    fn same_origin_and_no_origin_allowed_but_cross_origin_needs_allowlist() {
        let state = test_state();
        let mut headers = HeaderMap::new();
        assert!(origin_ok(&state, &headers));
        headers.insert(header::HOST, HeaderValue::from_static("call.example:443"));
        headers.insert(header::ORIGIN, HeaderValue::from_static("https://call.example"));
        assert!(origin_ok(&state, &headers));
        headers.insert(header::ORIGIN, HeaderValue::from_static("https://evil.example"));
        assert!(!origin_ok(&state, &headers));
        headers.insert(header::ORIGIN, HeaderValue::from_static("https://allowed.example"));
        let mut allowed_state = state;
        allowed_state.settings.origins.push("https://allowed.example".into());
        assert!(origin_ok(&allowed_state, &headers));
    }

    #[test]
    fn coturn_rest_hmac_vector() {
        assert_eq!(
            hmac_secret("key", "The quick brown fox jumps over the lazy dog"),
            "3nybhbi3iqa8ino29wqQcBydtNk="
        );
    }
    #[test]
    fn room_id_is_128_bit_hex() {
        let id = random_hex(16);
        assert_eq!(id.len(), 32);
        assert!(id.bytes().all(|b| b.is_ascii_hexdigit()));
    }
    #[test]
    fn token_compare() {
        assert!(eq("same-token", "same-token"));
        assert!(!eq("same-token", "other-token"));
        assert!(!eq("short", "shorter-token"));
    }
    #[test]
    fn rate_limit_enforced() {
        let s = test_state();
        for _ in 0..12 {
            assert!(rate(&s, "rooms", "ip", 12));
        }
        assert!(!rate(&s, "rooms", "ip", 12));
        assert!(rate(&s, "turn", "ip", 30));
    }
    #[test]
    fn xff_only_trusted_from_loopback() {
        let mut h = HeaderMap::new();
        h.insert("x-forwarded-for", HeaderValue::from_static("203.0.113.9, 10.0.0.1"));
        let direct: SocketAddr = "198.51.100.7:1234".parse().unwrap();
        assert_eq!(client_key(direct, &h), "198.51.100.7");
        let local: SocketAddr = "127.0.0.1:1234".parse().unwrap();
        assert_eq!(client_key(local, &h), "203.0.113.9");
    }
    #[test]
    fn room_expiry() {
        let mut r = Room { token: "t".into(), last_used: 1000, peers: HashMap::new() };
        assert!(!r.expired(1000 + ROOM_TTL_SECS - 1));
        assert!(r.expired(1000 + ROOM_TTL_SECS));
        let (tx, _rx) = mpsc::channel(1);
        r.peers.insert(
            "a".into(),
            Peer { tx, name: "n".into(), mic: true, cam: true, screen: false },
        );
        assert!(!r.expired(1000 + ROOM_TTL_SECS * 10));
        assert_eq!(r.peer_list("a").len(), 0);
        assert_eq!(r.peer_list("b").len(), 1);
    }
}
