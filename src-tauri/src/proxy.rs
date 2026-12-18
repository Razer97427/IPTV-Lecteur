//! Proxy HTTP local (127.0.0.1) : contourne CORS, impose le User-Agent, réécrit les playlists HLS,
//! mémorise les redirections de session HLS Edge, met en cache RAM les segments HLS (avec déduplication
//! des téléchargements en cours pour préserver les abonnements à 1 connexion), pré-charge le segment
//! suivant en arrière-plan et absorbe les rafales réseau des flux continus MPEG-TS via un tampon circulaire.
use crate::downloads::Manager;
use axum::{
    body::{Body, Bytes},
    extract::{Path, Query, Request, State},
    http::{header, HeaderMap, HeaderValue, StatusCode},
    response::{IntoResponse, Response},
    routing::get,
    Router,
};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use futures_util::StreamExt;
use std::{
    collections::{HashMap, VecDeque},
    io,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex, RwLock,
    },
    time::{Duration, Instant},
};
use tokio::sync::{mpsc, Notify};
use tokio_stream_wrap::ReceiverBody;
use tower::ServiceExt;
use tower_http::{cors::CorsLayer, services::ServeFile};

mod tokio_stream_wrap {
    use axum::body::Bytes;
    use std::{
        io,
        pin::Pin,
        task::{Context, Poll},
    };
    use tokio::sync::mpsc::Receiver;

    /// Convertit un `mpsc::Receiver` borné (tampon de lecture anticipée) en `futures_core::Stream`.
    /// Dès que le lecteur ferme la réponse HTTP, le `Receiver` est lâché et la tâche amont s'arrête.
    pub struct ReceiverBody(pub Receiver<Result<Bytes, io::Error>>);

    impl futures_util::Stream for ReceiverBody {
        type Item = Result<Bytes, io::Error>;
        fn poll_next(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
            self.0.poll_recv(cx)
        }
    }
}

const REDIRECT_TTL: Duration = Duration::from_secs(45);

#[derive(Clone, Copy, Debug)]
pub struct ProxyConfig {
    /// Taille maximale du cache RAM des segments HLS (0 = désactivé).
    pub cache_bytes: usize,
    /// Pré-charger le dernier segment annoncé dans une playlist HLS live.
    pub hls_prefetch: bool,
}

impl ProxyConfig {
    pub fn from_settings(mb: u32, hls_prefetch: bool) -> Self {
        ProxyConfig {
            cache_bytes: (mb.min(512) as usize) * 1024 * 1024,
            hls_prefetch,
        }
    }
}

impl Default for ProxyConfig {
    fn default() -> Self {
        Self::from_settings(64, true)
    }
}

#[derive(Clone)]
struct CachedSeg {
    url: String,
    bytes: Bytes,
    content_type: String,
}

#[derive(Default)]
struct SegCache {
    entries: VecDeque<CachedSeg>,
    total_bytes: usize,
}

impl SegCache {
    fn get(&mut self, url: &str) -> Option<CachedSeg> {
        let pos = self.entries.iter().position(|e| e.url == url)?;
        let item = self.entries.remove(pos)?;
        self.entries.push_back(item.clone());
        Some(item)
    }

    fn contains(&self, url: &str) -> bool {
        self.entries.iter().any(|e| e.url == url)
    }

    fn insert(&mut self, item: CachedSeg, max_bytes: usize) {
        if max_bytes == 0 || item.bytes.is_empty() {
            return;
        }
        // Un seul segment ne doit pas vider tout le cache (plafond 16 Mio ou 50 % du cache)
        let single_cap = (max_bytes / 2).max(4 * 1024 * 1024).min(16 * 1024 * 1024);
        if item.bytes.len() > single_cap || item.bytes.len() > max_bytes {
            return;
        }
        if let Some(pos) = self.entries.iter().position(|e| e.url == item.url) {
            if let Some(old) = self.entries.remove(pos) {
                self.total_bytes = self.total_bytes.saturating_sub(old.bytes.len());
            }
        }
        while self.total_bytes + item.bytes.len() > max_bytes {
            let Some(evicted) = self.entries.pop_front() else { break };
            self.total_bytes = self.total_bytes.saturating_sub(evicted.bytes.len());
        }
        self.total_bytes += item.bytes.len();
        self.entries.push_back(item);
    }

    fn trim_to(&mut self, max_bytes: usize) {
        while self.total_bytes > max_bytes {
            let Some(evicted) = self.entries.pop_front() else { break };
            self.total_bytes = self.total_bytes.saturating_sub(evicted.bytes.len());
        }
    }
}

#[derive(Clone)]
pub struct Ctx {
    pub client: Arc<RwLock<reqwest::Client>>,
    pub cfg: Arc<RwLock<ProxyConfig>>,
    pub token: String,
    pub port: u16,
    pub dl: Arc<Manager>,
    cache: Arc<Mutex<SegCache>>,
    in_flight: Arc<Mutex<HashMap<String, Arc<Notify>>>>,
    redirects: Arc<Mutex<HashMap<String, (String, Instant)>>>,
    prefetch_busy: Arc<AtomicBool>,
}

fn path_ext_hint(target: &str) -> &'static str {
    let path = target.split('?').next().unwrap_or(target).to_ascii_lowercase();
    if path.ends_with(".m3u8") {
        "/playlist.m3u8"
    } else if path.ends_with(".ts") {
        "/seg.ts"
    } else if path.ends_with(".m4s") {
        "/seg.m4s"
    } else if path.ends_with(".aac") {
        "/seg.aac"
    } else {
        ""
    }
}

pub fn proxy_url(port: u16, token: &str, target: &str) -> String {
    let hint = path_ext_hint(target);
    format!("http://127.0.0.1:{port}/{token}/p{hint}?u={}", URL_SAFE_NO_PAD.encode(target))
}

fn proxy_seg_url(port: u16, token: &str, target: &str) -> String {
    let hint = path_ext_hint(target);
    format!("http://127.0.0.1:{port}/{token}/p{hint}?u={}&s=1", URL_SAFE_NO_PAD.encode(target))
}

pub fn file_url(port: u16, token: &str, id: &str) -> String {
    format!("http://127.0.0.1:{port}/{token}/f/{id}")
}

pub async fn start(
    client: Arc<RwLock<reqwest::Client>>,
    cfg: Arc<RwLock<ProxyConfig>>,
    dl: Arc<Manager>,
    token: String,
) -> Result<u16, String> {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .map_err(|e| e.to_string())?;
    let port = listener.local_addr().map_err(|e| e.to_string())?.port();
    let ctx = Ctx {
        client,
        cfg,
        token,
        port,
        dl,
        cache: Arc::new(Mutex::new(SegCache::default())),
        in_flight: Arc::new(Mutex::new(HashMap::new())),
        redirects: Arc::new(Mutex::new(HashMap::new())),
        prefetch_busy: Arc::new(AtomicBool::new(false)),
    };
    let app = Router::new()
        .route("/{token}/p", get(proxy))
        .route("/{token}/p/{_hint}", get(proxy_hinted))
        .route("/{token}/f/{id}", get(file))
        .layer(CorsLayer::permissive())
        .with_state(ctx);
    tauri::async_runtime::spawn(async move {
        let _ = axum::serve(listener, app).await;
    });
    Ok(port)
}

fn err(status: StatusCode, msg: impl Into<String>) -> Response {
    (status, msg.into()).into_response()
}

async fn proxy_hinted(
    State(ctx): State<Ctx>,
    Path((token, _hint)): Path<(String, String)>,
    Query(q): Query<HashMap<String, String>>,
    headers: HeaderMap,
) -> Response {
    handle_proxy(ctx, token, q, headers).await
}

async fn proxy(
    State(ctx): State<Ctx>,
    Path(token): Path<String>,
    Query(q): Query<HashMap<String, String>>,
    headers: HeaderMap,
) -> Response {
    handle_proxy(ctx, token, q, headers).await
}

fn seg_response(seg: &CachedSeg, cache_hit: &'static str) -> Response {
    let ct = if seg.content_type.is_empty() {
        if seg.url.split('?').next().unwrap_or("").to_ascii_lowercase().ends_with(".ts") {
            "video/mp2t"
        } else {
            "application/octet-stream"
        }
    } else {
        seg.content_type.as_str()
    };
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, ct)
        .header(header::CONTENT_LENGTH, seg.bytes.len())
        .header(header::CACHE_CONTROL, "no-store")
        .header("x-proxy-cache", cache_hit)
        .body(Body::from(seg.bytes.clone()))
        .unwrap()
}

/// Télécharge un segment HLS avec 1 nouvel essai automatique en cas de coupure réseau transitoire,
/// le place en cache RAM et réveille les éventuelles requêtes simultanées sur le même segment.
async fn fetch_segment_cached(ctx: &Ctx, target: &str, max_cache: usize) -> Result<CachedSeg, (StatusCode, String)> {
    if let Some(hit) = ctx.cache.lock().unwrap().get(target) {
        return Ok(hit);
    }

    // Déduplication en vol : évite 2 connexions simultanées vers le serveur IPTV (important si max_connections = 1)
    let waiter = {
        let mut inf = ctx.in_flight.lock().unwrap();
        if let Some(n) = inf.get(target) {
            Err(n.clone())
        } else {
            let n = Arc::new(Notify::new());
            inf.insert(target.to_string(), n.clone());
            Ok(n)
        }
    };

    let notify = match waiter {
        Err(existing) => {
            let _ = tokio::time::timeout(Duration::from_secs(20), existing.notified()).await;
            if let Some(hit) = ctx.cache.lock().unwrap().get(target) {
                return Ok(hit);
            }
            // Si le premier essai a échoué, on reprend la main normalement
            let n = Arc::new(Notify::new());
            ctx.in_flight.lock().unwrap().insert(target.to_string(), n.clone());
            n
        }
        Ok(n) => n,
    };

    let client = ctx.client.read().unwrap().clone();
    let mut last_err = String::new();
    let mut result = None;

    for attempt in 0..2 {
        match client.get(target).timeout(Duration::from_secs(25)).send().await {
            Ok(resp) => {
                let status = StatusCode::from_u16(resp.status().as_u16()).unwrap_or(StatusCode::BAD_GATEWAY);
                if !status.is_success() {
                    // Erreur HTTP franche (403/404) : inutile d'insister sauf 5xx au 1er essai
                    if status.is_server_error() && attempt == 0 {
                        last_err = format!("HTTP {status}");
                        continue;
                    }
                    ctx.in_flight.lock().unwrap().remove(target);
                    notify.notify_waiters();
                    return Err((status, format!("upstream status {status}")));
                }
                let mut ct = resp
                    .headers()
                    .get(header::CONTENT_TYPE)
                    .and_then(|v| v.to_str().ok())
                    .unwrap_or("")
                    .to_string();
                if (ct.is_empty() || ct == "application/octet-stream")
                    && target.split('?').next().unwrap_or("").to_ascii_lowercase().ends_with(".ts")
                {
                    ct = "video/mp2t".into();
                }
                match resp.bytes().await {
                    Ok(bytes) => {
                        result = Some(CachedSeg {
                            url: target.to_string(),
                            bytes,
                            content_type: ct,
                        });
                        break;
                    }
                    Err(e) => {
                        last_err = e.to_string();
                    }
                }
            }
            Err(e) => {
                last_err = e.to_string();
            }
        }
    }

    let out = match result {
        Some(seg) => {
            if max_cache > 0 {
                let mut c = ctx.cache.lock().unwrap();
                c.trim_to(max_cache);
                c.insert(seg.clone(), max_cache);
            }
            Ok(seg)
        }
        None => Err((StatusCode::BAD_GATEWAY, format!("upstream: {last_err}"))),
    };

    ctx.in_flight.lock().unwrap().remove(target);
    notify.notify_waiters();
    out
}

async fn handle_proxy(
    ctx: Ctx,
    token: String,
    q: HashMap<String, String>,
    headers: HeaderMap,
) -> Response {
    if token != ctx.token {
        return err(StatusCode::FORBIDDEN, "forbidden");
    }
    let Some(target) = q
        .get("u")
        .and_then(|u| URL_SAFE_NO_PAD.decode(u).ok())
        .and_then(|b| String::from_utf8(b).ok())
    else {
        return err(StatusCode::BAD_REQUEST, "bad url");
    };
    if !(target.starts_with("http://") || target.starts_with("https://")) {
        return err(StatusCode::BAD_REQUEST, "unsupported scheme");
    }

    let cfg = *ctx.cfg.read().unwrap();
    // Ajuste le cache si l'utilisateur vient de baisser la limite dans les réglages
    if cfg.cache_bytes == 0 {
        let mut c = ctx.cache.lock().unwrap();
        if c.total_bytes > 0 {
            c.trim_to(0);
        }
    }

    let is_seg = q.get("s").map(|v| v == "1").unwrap_or(false);
    let has_range = headers.contains_key(header::RANGE);

    // 1) Segment HLS fini (&s=1) sans Range partiel : cache RAM + déduplication en vol + retry
    if is_seg && !has_range && cfg.cache_bytes > 0 {
        if let Some(hit) = ctx.cache.lock().unwrap().get(&target) {
            return seg_response(&hit, "HIT");
        }
        return match fetch_segment_cached(&ctx, &target, cfg.cache_bytes).await {
            Ok(seg) => seg_response(&seg, "MISS"),
            Err((st, msg)) => err(st, msg),
        };
    }

    let client = ctx.client.read().unwrap().clone();
    let looks_m3u8 = target.split('?').next().unwrap_or(&target).to_ascii_lowercase().ends_with(".m3u8");

    // 2) Redirection HLS Edge mémorisée : évite de repasser par le panel principal à chaque rafraîchissement
    let cached_edge = if !is_seg {
        let mut redirs = ctx.redirects.lock().unwrap();
        match redirs.get(&target) {
            Some((edge, at)) if at.elapsed() < REDIRECT_TTL => Some(edge.clone()),
            Some(_) => {
                redirs.remove(&target);
                None
            }
            None => None,
        }
    } else {
        None
    };

    let send_upstream = |url: String| {
        let c = client.clone();
        let range = if looks_m3u8 { None } else { headers.get(header::RANGE).cloned() };
        async move {
            let mut req = c.get(&url);
            if let Some(r) = range {
                req = req.header(header::RANGE, r);
            }
            req.send().await
        }
    };

    let resp = if let Some(edge_url) = cached_edge {
        match send_upstream(edge_url).await {
            Ok(r) if r.status().is_success() => r,
            _ => {
                ctx.redirects.lock().unwrap().remove(&target);
                match send_upstream(target.clone()).await {
                    Ok(r) => r,
                    Err(e) => return err(StatusCode::BAD_GATEWAY, format!("upstream: {e}")),
                }
            }
        }
    } else {
        // 1 nouvel essai rapide si la connexion échoue sur une playlist .m3u8
        match send_upstream(target.clone()).await {
            Ok(r) => r,
            Err(_) if looks_m3u8 => match send_upstream(target.clone()).await {
                Ok(r) => r,
                Err(e) => return err(StatusCode::BAD_GATEWAY, format!("upstream: {e}")),
            },
            Err(e) => return err(StatusCode::BAD_GATEWAY, format!("upstream: {e}")),
        }
    };

    let status = StatusCode::from_u16(resp.status().as_u16()).unwrap_or(StatusCode::BAD_GATEWAY);
    let final_url = resp.url().clone();
    let ct = resp
        .headers()
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_lowercase();
    let is_m3u8 = ct.contains("mpegurl") || final_url.path().to_lowercase().ends_with(".m3u8");

    if is_m3u8 && status.is_success() {
        if final_url.as_str() != target {
            let mut redirs = ctx.redirects.lock().unwrap();
            if redirs.len() > 64 {
                redirs.retain(|_, (_, at)| at.elapsed() < REDIRECT_TTL);
            }
            redirs.insert(target.clone(), (final_url.to_string(), Instant::now()));
        }
        let body = match resp.text().await {
            Ok(t) => t,
            Err(e) => return err(StatusCode::BAD_GATEWAY, format!("upstream: {e}")),
        };
        if body.trim_start().starts_with("#EXTM3U") {
            let (rewritten, latest_seg) = rewrite_m3u8_with_last(&body, &final_url, ctx.port, &ctx.token);

            // Pré-chargement anticipé du segment de tête (1 seul en arrière-plan, sans connexion parallèle superflue)
            if cfg.hls_prefetch && cfg.cache_bytes > 0 {
                if let Some(seg_url) = latest_seg {
                    let already = ctx.cache.lock().unwrap().contains(&seg_url)
                        || ctx.in_flight.lock().unwrap().contains_key(&seg_url);
                    if !already
                        && ctx
                            .prefetch_busy
                            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
                            .is_ok()
                    {
                        let pctx = ctx.clone();
                        let max_c = cfg.cache_bytes;
                        tauri::async_runtime::spawn(async move {
                            let _ = fetch_segment_cached(&pctx, &seg_url, max_c).await;
                            pctx.prefetch_busy.store(false, Ordering::SeqCst);
                        });
                    }
                }
            }

            return Response::builder()
                .status(StatusCode::OK)
                .header(header::CONTENT_TYPE, "application/vnd.apple.mpegurl")
                .header(header::CACHE_CONTROL, "no-store")
                .body(Body::from(rewritten))
                .unwrap();
        }
        return Response::builder()
            .status(status)
            .body(Body::from(body))
            .unwrap();
    }

    // 3) Flux continu (MPEG-TS live ou VOD) : tampon de lecture anticipée en mémoire
    let mut out = Response::builder().status(status);
    for h in [
        header::CONTENT_TYPE,
        header::CONTENT_LENGTH,
        header::CONTENT_RANGE,
        header::ACCEPT_RANGES,
    ] {
        if let Some(v) = resp.headers().get(&h) {
            if let Ok(hv) = HeaderValue::from_bytes(v.as_bytes()) {
                out = out.header(h, hv);
            }
        }
    }

    // Absorbe immédiatement les rafales du serveur (ex. 3 Mo envoyés toutes les 10 s sur certains flux TS)
    let chan_cap = if cfg.cache_bytes == 0 {
        32
    } else {
        (cfg.cache_bytes / (16 * 1024)).clamp(64, 512)
    };
    let (tx, rx) = mpsc::channel::<Result<Bytes, io::Error>>(chan_cap);
    tauri::async_runtime::spawn(async move {
        let mut stream = resp.bytes_stream();
        while let Some(chunk) = stream.next().await {
            let item = chunk.map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()));
            if tx.send(item).await.is_err() {
                break; // lecteur fermé : coupe immédiatement la connexion amont
            }
        }
    });

    out.header(header::CACHE_CONTROL, "no-store")
        .body(Body::from_stream(ReceiverBody(rx)))
        .unwrap()
}

fn resolve(base: &url::Url, reference: &str) -> Option<String> {
    base.join(reference).ok().map(|u| u.to_string())
}

fn is_playlist_uri(u: &str) -> bool {
    u.split('?').next().unwrap_or(u).to_ascii_lowercase().ends_with(".m3u8")
}

fn rewrite_m3u8_with_last(body: &str, base: &url::Url, port: u16, token: &str) -> (String, Option<String>) {
    let mut out = String::with_capacity(body.len() + 256);
    let has_extinf = body.contains("#EXTINF");
    let mut last_seg: Option<String> = None;

    for line in body.lines() {
        let t = line.trim();
        if t.is_empty() {
            out.push('\n');
        } else if t.starts_with('#') {
            // Réécrit les URI="..." (EXT-X-KEY, EXT-X-MAP, EXT-X-MEDIA…)
            if let Some(i) = t.find("URI=\"") {
                let start = i + 5;
                if let Some(len) = t[start..].find('"') {
                    let uri = &t[start..start + len];
                    if let Some(abs) = resolve(base, uri) {
                        out.push_str(&t[..start]);
                        let proxied = if is_playlist_uri(&abs) {
                            proxy_url(port, token, &abs)
                        } else {
                            proxy_seg_url(port, token, &abs)
                        };
                        out.push_str(&proxied);
                        out.push_str(&t[start + len..]);
                        out.push('\n');
                        continue;
                    }
                }
            }
            out.push_str(t);
            out.push('\n');
        } else {
            match resolve(base, t) {
                Some(abs) => {
                    let proxied = if !has_extinf || is_playlist_uri(&abs) {
                        proxy_url(port, token, &abs)
                    } else {
                        last_seg = Some(abs.clone());
                        proxy_seg_url(port, token, &abs)
                    };
                    out.push_str(&proxied);
                }
                None => out.push_str(t),
            }
            out.push('\n');
        }
    }
    (out, last_seg)
}

async fn file(
    State(ctx): State<Ctx>,
    Path((token, id)): Path<(String, String)>,
    req: Request,
) -> Response {
    if token != ctx.token {
        return err(StatusCode::FORBIDDEN, "forbidden");
    }
    if let Some((cfg, name)) = ctx.dl.completed_remote(&id) {
        return remote_file(cfg, name, req).await;
    }
    let Some(path) = ctx.dl.completed_path(&id) else {
        return err(StatusCode::NOT_FOUND, "not found");
    };
    match ServeFile::new(path).oneshot(req).await {
        Ok(r) => r.into_response(),
        Err(_) => err(StatusCode::INTERNAL_SERVER_ERROR, "io"),
    }
}

/// Lit un fichier du partage réseau (SMB / NFS) avec prise en charge des plages (Range) pour l'avance rapide.
async fn remote_file(cfg: crate::storage::RemoteCfg, name: String, req: Request) -> Response {
    let opened = async { crate::storage::Conn::open(&cfg).await?.reader(&name).await };
    let (reader, size) = match opened.await {
        Ok(v) => v,
        Err(e) => return err(StatusCode::BAD_GATEWAY, &e),
    };
    let range = req
        .headers()
        .get(header::RANGE)
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.strip_prefix("bytes="))
        .and_then(|v| {
            let (a, b) = v.split_once('-')?;
            let a: Option<u64> = a.trim().parse().ok();
            let b: Option<u64> = b.trim().parse().ok();
            match (a, b) {
                (Some(a), Some(b)) => Some((a, b.min(size.saturating_sub(1)))),
                (Some(a), None) => Some((a, size.saturating_sub(1))),
                (None, Some(n)) => Some((size.saturating_sub(n), size.saturating_sub(1))),
                _ => None,
            }
        });
    let (start, end, partial) = match range {
        Some((a, b)) if a <= b && a < size => (a, b, true),
        Some(_) => {
            return Response::builder()
                .status(StatusCode::RANGE_NOT_SATISFIABLE)
                .header(header::CONTENT_RANGE, format!("bytes */{size}"))
                .body(Body::empty())
                .unwrap();
        }
        None => (0, size.saturating_sub(1), false),
    };
    let len = if size == 0 { 0 } else { end - start + 1 };
    let ctype = match name.rsplit('.').next().map(|e| e.to_ascii_lowercase()).as_deref() {
        Some("mp4") | Some("m4v") => "video/mp4",
        Some("mkv") => "video/x-matroska",
        Some("ts") => "video/mp2t",
        Some("avi") => "video/x-msvideo",
        Some("webm") => "video/webm",
        _ => "application/octet-stream",
    };
    // lecture par blocs de 1 Mio, à la demande (le lecteur peut fermer la connexion à tout moment)
    let stream = futures_util::stream::unfold((reader, start, len), |(mut r, pos, left)| async move {
        if left == 0 {
            return None;
        }
        let want = left.min(1024 * 1024) as usize;
        match r.read(pos, want).await {
            Ok(b) if !b.is_empty() => {
                let n = b.len() as u64;
                Some((Ok::<_, std::io::Error>(Bytes::from(b)), (r, pos + n, left - n)))
            }
            Ok(_) => None,
            Err(e) => Some((Err(std::io::Error::other(e)), (r, pos, 0))),
        }
    });
    let mut b = Response::builder()
        .status(if partial { StatusCode::PARTIAL_CONTENT } else { StatusCode::OK })
        .header(header::ACCEPT_RANGES, "bytes")
        .header(header::CONTENT_TYPE, ctype)
        .header(header::CONTENT_LENGTH, len);
    if partial {
        b = b.header(header::CONTENT_RANGE, format!("bytes {start}-{end}/{size}"));
    }
    b.body(Body::from_stream(stream)).unwrap()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rewrites_relative_and_absolute_and_marks_segments() {
        let base = url::Url::parse("http://h/live/x/index.m3u8").unwrap();
        let src = "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n#EXTINF:4,\nseg1.ts\nhttp://o/seg2.ts\n";
        let (out, last) = rewrite_m3u8_with_last(src, &base, 1234, "tok");
        assert!(out.contains("http://127.0.0.1:1234/tok/p"));
        assert!(out.contains("/seg.ts?u="));
        assert!(out.contains("&s=1"));
        assert!(!out.contains("\nseg1.ts"));
        assert_eq!(out.matches("?u=").count(), 3);
        assert_eq!(last.as_deref(), Some("http://o/seg2.ts"));
    }

    #[test]
    fn master_playlist_variants_not_marked_as_segments() {
        let base = url::Url::parse("http://h/live/master.m3u8").unwrap();
        let src = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2000000\n720p.m3u8\n";
        let (out, last) = rewrite_m3u8_with_last(src, &base, 1234, "tok");
        assert!(out.contains("/playlist.m3u8?u="));
        assert!(!out.contains("&s=1"));
        assert!(last.is_none());
    }

    #[test]
    fn lru_segment_cache_eviction() {
        let mut c = SegCache::default();
        let max = 10 * 1024 * 1024; // 10 Mio
        let b3 = Bytes::from(vec![1u8; 3 * 1024 * 1024]);
        c.insert(CachedSeg { url: "a".into(), bytes: b3.clone(), content_type: "video/mp2t".into() }, max);
        c.insert(CachedSeg { url: "b".into(), bytes: b3.clone(), content_type: "video/mp2t".into() }, max);
        c.insert(CachedSeg { url: "c".into(), bytes: b3.clone(), content_type: "video/mp2t".into() }, max);
        assert!(c.get("a").is_some()); // "a" redevient le plus récent, "b" devient le plus ancien
        c.insert(CachedSeg { url: "d".into(), bytes: b3, content_type: "video/mp2t".into() }, max);
        assert!(c.get("b").is_none(), "le segment le plus ancien doit être évincé");
        assert!(c.get("a").is_some());
        assert!(c.get("d").is_some());
    }
}
