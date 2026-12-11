//! Proxy HTTP local (127.0.0.1) : contourne CORS, impose le User-Agent, réécrit les playlists HLS
//! et sert les fichiers téléchargés avec support des Range (lecture + seek).
use crate::downloads::Manager;
use axum::{
    body::Body,
    extract::{Path, Query, Request, State},
    http::{header, HeaderMap, HeaderValue, StatusCode},
    response::{IntoResponse, Response},
    routing::get,
    Router,
};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use std::{
    collections::HashMap,
    sync::{Arc, RwLock},
};
use tower::ServiceExt;
use tower_http::{cors::CorsLayer, services::ServeFile};

#[derive(Clone)]
pub struct Ctx {
    pub client: Arc<RwLock<reqwest::Client>>,
    pub token: String,
    pub port: u16,
    pub dl: Arc<Manager>,
}

pub fn proxy_url(port: u16, token: &str, target: &str) -> String {
    format!("http://127.0.0.1:{port}/{token}/p?u={}", URL_SAFE_NO_PAD.encode(target))
}

pub fn file_url(port: u16, token: &str, id: &str) -> String {
    format!("http://127.0.0.1:{port}/{token}/f/{id}")
}

pub async fn start(
    client: Arc<RwLock<reqwest::Client>>,
    dl: Arc<Manager>,
    token: String,
) -> Result<u16, String> {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .map_err(|e| e.to_string())?;
    let port = listener.local_addr().map_err(|e| e.to_string())?.port();
    let ctx = Ctx { client, token, port, dl };
    let app = Router::new()
        .route("/{token}/p", get(proxy))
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

async fn proxy(
    State(ctx): State<Ctx>,
    Path(token): Path<String>,
    Query(q): Query<HashMap<String, String>>,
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

    let client = ctx.client.read().unwrap().clone();
    let mut req = client.get(&target);
    if let Some(r) = headers.get(header::RANGE) {
        req = req.header(header::RANGE, r.clone());
    }
    let resp = match req.send().await {
        Ok(r) => r,
        Err(e) => return err(StatusCode::BAD_GATEWAY, format!("upstream: {e}")),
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
        let body = match resp.text().await {
            Ok(t) => t,
            Err(e) => return err(StatusCode::BAD_GATEWAY, format!("upstream: {e}")),
        };
        if body.trim_start().starts_with("#EXTM3U") {
            let rewritten = rewrite_m3u8(&body, &final_url, ctx.port, &ctx.token);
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
    out.header(header::CACHE_CONTROL, "no-store")
        .body(Body::from_stream(resp.bytes_stream()))
        .unwrap()
}

fn resolve(base: &url::Url, reference: &str) -> Option<String> {
    base.join(reference).ok().map(|u| u.to_string())
}

fn rewrite_m3u8(body: &str, base: &url::Url, port: u16, token: &str) -> String {
    let mut out = String::with_capacity(body.len() + 256);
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
                        out.push_str(&proxy_url(port, token, &abs));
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
                Some(abs) => out.push_str(&proxy_url(port, token, &abs)),
                None => out.push_str(t),
            }
            out.push('\n');
        }
    }
    out
}

async fn file(
    State(ctx): State<Ctx>,
    Path((token, id)): Path<(String, String)>,
    req: Request,
) -> Response {
    if token != ctx.token {
        return err(StatusCode::FORBIDDEN, "forbidden");
    }
    let Some(path) = ctx.dl.completed_path(&id) else {
        return err(StatusCode::NOT_FOUND, "not found");
    };
    match ServeFile::new(path).oneshot(req).await {
        Ok(r) => r.into_response(),
        Err(_) => err(StatusCode::INTERNAL_SERVER_ERROR, "io"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rewrites_relative_and_absolute() {
        let base = url::Url::parse("http://h/live/x/index.m3u8").unwrap();
        let src = "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n#EXTINF:4,\nseg1.ts\nhttp://o/seg2.ts\n";
        let out = rewrite_m3u8(src, &base, 1234, "tok");
        assert!(out.contains("http://127.0.0.1:1234/tok/p?u="));
        assert!(!out.contains("\nseg1.ts"));
        assert_eq!(out.matches("/tok/p?u=").count(), 3);
    }
}
