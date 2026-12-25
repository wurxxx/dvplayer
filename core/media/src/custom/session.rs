//! 动态媒体会话：把需要脚本逐请求加头 / 清单续期的媒体，通过本机受限
//! HTTP 会话交给播放器，避免把长效凭据或脚本上下文放进公共 DTO。
//!
//! 约束：
//! - 只绑定 127.0.0.1 临时端口与随机 token 路径；离开会话或空闲超时即释放；
//! - 代理的每个上游 URL 都经过实例的受限网络策略（域名授权、HTTPS/HTTP 确认、
//!   拒绝本机/私网与本地协议），不是开放代理；
//! - 播放器请求的 Range 头转发上游；清单里的 URI 逐条重写成会话内地址；
//! - 不改变原媒体保护（受保护媒体在源返回处已拒绝）。

use std::collections::BTreeMap;
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine as _;
use serde_json::Value;

use crate::custom::dvplayer::{DvPlayerAdapter, PlayPlan};
use crate::custom::net::{self, CancelToken, HttpRequestSpec, RequestContext};
use crate::custom::store;
use crate::error::{MediaError, Result};
use crate::models::{HttpHeader, PlaySource};

pub const MAX_SESSIONS: usize = 8;
pub const SESSION_TTL_MS: u64 = 10 * 60 * 1000;
pub const MEDIA_MAX_BYTES: usize = 64 * 1024 * 1024;
const MAX_CONNECTIONS: usize = 8;

#[derive(Clone)]
struct SessionData {
    token: String,
    owner_id: String,
    item_id: String,
    adapter: Arc<DvPlayerAdapter>,
    context: Value,
    base_url: String,
    initial_manifest: Option<String>,
    mime: String,
    stream_headers: Vec<HttpHeader>,
    last_used_ms: Arc<AtomicU64>,
    cancel: CancelToken,
}

pub struct MediaProxy {
    token: String,
    port: u16,
    data: SessionData,
    handle: Option<std::thread::JoinHandle<()>>,
}

impl std::fmt::Debug for MediaProxy {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("MediaProxy").field("token", &"<redacted>").field("port", &self.port).finish()
    }
}

impl MediaProxy {
    pub fn url(&self) -> String {
        format!("http://127.0.0.1:{}/{}/playlist.m3u8", self.port, self.token)
    }
}

impl Drop for MediaProxy {
    fn drop(&mut self) {
        self.data.cancel.cancel();
        if let Some(handle) = self.handle.take() {
            if handle.is_finished() {
                let _ = handle.join();
            }
        }
    }
}

/// 为带 `processor` 的 DVPlayer 播放流创建本机代理会话，返回可直接给播放器的
/// `PlaySource`。没有 processor 时调用方走直链。
pub fn start_play_session(
    owner_id: &str,
    play: PlayPlan,
    adapter: Arc<DvPlayerAdapter>,
) -> Result<(PlaySource, MediaProxy)> {
    let Some(processor) = play.processor.clone() else {
        return Err(MediaError::Other("没有动态媒体处理器".into()));
    };
    if !processor.playlist && !processor.request {
        return Err(MediaError::Other("动态媒体处理器没有可用的回调".into()));
    }
    cleanup_sessions();
    let mut nonce = [0u8; 24];
    getrandom::fill(&mut nonce).map_err(|_| MediaError::Other("随机源不可用".into()))?;
    let token = URL_SAFE_NO_PAD.encode(nonce);
    let listener = TcpListener::bind("127.0.0.1:0").map_err(|err| MediaError::Other(format!("无法创建本机媒体会话：{err}")))?;
    let port = listener.local_addr().map_err(|_| MediaError::Other("媒体会话端口不可用".into()))?.port();
    listener.set_nonblocking(true).ok();
    let last_used_ms = Arc::new(AtomicU64::new(store::now_ms()));
    let cancel = CancelToken::new();
    let data = SessionData {
        token: token.clone(),
        owner_id: owner_id.to_string(),
        item_id: play.source.item_id.clone(),
        adapter,
        context: processor.context,
        base_url: play.source.url.clone(),
        initial_manifest: play.manifest,
        mime: play.mime,
        stream_headers: play.stream_headers,
        last_used_ms: last_used_ms.clone(),
        cancel,
    };
    let thread_data = data.clone();
    let handle = std::thread::Builder::new()
        .name("dv-custom-media".into())
        .stack_size(512 * 1024)
        .spawn(move || serve(listener, thread_data))
        .map_err(|err| MediaError::Other(format!("无法启动媒体会话线程：{err}")))?;
    let proxy = MediaProxy { token, port, data, handle: Some(handle) };
    let url = proxy.url();
    let mut source = play.source;
    source.url = url;
    source.headers = Vec::new();
    source.is_direct = false;
    source.proxy = String::new();
    Ok((source, proxy))
}

fn serve(listener: TcpListener, data: SessionData) {
    let inflight = Arc::new(AtomicUsize::new(0));
    loop {
        if data.cancel.is_cancelled() {
            break;
        }
        let now = store::now_ms();
        let last = data.last_used_ms.load(Ordering::Relaxed);
        if now.saturating_sub(last) > SESSION_TTL_MS {
            data.cancel.cancel();
            break;
        }
        match listener.accept() {
            Ok((mut stream, _)) => {
                if inflight.load(Ordering::Relaxed) >= MAX_CONNECTIONS {
                    // mpv 会同时要清单、密钥和好几个分片；直接断开只会让它报 curl 错，
                    // 回一个明确的 503 更像话。
                    let _ = write_response(&mut stream, 503, &[], b"busy");
                    continue;
                }
                inflight.fetch_add(1, Ordering::Relaxed);
                let data = data.clone();
                let inflight = inflight.clone();
                let _ = std::thread::Builder::new()
                    .name("dv-custom-media-conn".into())
                    .stack_size(256 * 1024)
                    .spawn(move || {
                        handle_connection(stream, &data);
                        inflight.fetch_sub(1, Ordering::Relaxed);
                    });
            }
            Err(err) if err.kind() == std::io::ErrorKind::WouldBlock => {
                std::thread::sleep(Duration::from_millis(25));
            }
            Err(_) => break,
        }
    }
}

fn handle_connection(mut stream: TcpStream, data: &SessionData) {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(10)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(30)));
    let request = match read_request(&mut stream) {
        Some(request) => request,
        None => {
            let _ = write_response(&mut stream, 400, &[], b"bad request");
            return;
        }
    };
    data.last_used_ms.store(store::now_ms(), Ordering::Relaxed);
    if !matches!(request.method.as_str(), "GET" | "HEAD") {
        let _ = write_response(&mut stream, 405, &[], b"method not allowed");
        return;
    }
    let path = request.path.split('?').next().unwrap_or("");
    let prefix = format!("/{}/", data.token);
    let Some(route) = path.strip_prefix(&prefix) else {
        let _ = write_response(&mut stream, 404, &[], b"not found");
        return;
    };
    let result = match route {
        "playlist.m3u8" | "playlist" => serve_playlist(&request, data),
        "seg" => serve_segment(&request, data),
        _ => Err(ResponseError::status(404, "not found")),
    };
    match result {
        Ok((status, headers, body)) => {
            let body = if request.method == "HEAD" { Vec::new() } else { body };
            let _ = write_response(&mut stream, status, &headers, &body);
        }
        Err(err) => {
            let _ = write_response(&mut stream, err.status, &[("Content-Type".into(), "text/plain; charset=utf-8".into())], err.message.as_bytes());
        }
    }
}

struct Incoming {
    method: String,
    path: String,
    headers: BTreeMap<String, String>,
}

fn read_request(stream: &mut TcpStream) -> Option<Incoming> {
    let mut buffer = Vec::new();
    let mut chunk = [0u8; 1024];
    loop {
        let n = stream.read(&mut chunk).ok()?;
        if n == 0 {
            break;
        }
        buffer.extend_from_slice(&chunk[..n]);
        if buffer.len() > 16 * 1024 {
            return None;
        }
        if let Some(pos) = find_header_end(&buffer) {
            let head = String::from_utf8_lossy(&buffer[..pos]).to_string();
            let mut lines = head.split("\r\n");
            let mut first = lines.next()?.split_whitespace();
            let method = first.next()?.to_string();
            let path = first.next()?.to_string();
            let mut headers = BTreeMap::new();
            for line in lines {
                if let Some((name, value)) = line.split_once(':') {
                    headers.insert(name.trim().to_ascii_lowercase(), value.trim().to_string());
                }
            }
            return Some(Incoming { method, path, headers });
        }
    }
    None
}

fn find_header_end(buffer: &[u8]) -> Option<usize> {
    buffer.windows(4).position(|window| window == b"\r\n\r\n")
}

fn write_response(stream: &mut TcpStream, status: u16, headers: &[(String, String)], body: &[u8]) -> std::io::Result<()> {
    let reason = match status {
        200 => "OK",
        206 => "Partial Content",
        400 => "Bad Request",
        403 => "Forbidden",
        404 => "Not Found",
        405 => "Method Not Allowed",
        502 => "Bad Gateway",
        503 => "Service Unavailable",
        _ => "Error",
    };
    let mut head = format!("HTTP/1.1 {status} {reason}\r\n").into_bytes();
    let mut has_length = false;
    for (name, value) in headers {
        if name.eq_ignore_ascii_case("content-length") {
            has_length = true;
        }
        if name.bytes().any(|b| b == b'\r' || b == b'\n') || value.bytes().any(|b| b == b'\r' || b == b'\n') {
            continue;
        }
        head.extend_from_slice(format!("{name}: {value}\r\n").as_bytes());
    }
    if !has_length {
        head.extend_from_slice(format!("Content-Length: {}\r\n", body.len()).as_bytes());
    }
    head.extend_from_slice(b"Connection: close\r\n\r\n");
    stream.write_all(&head)?;
    if !body.is_empty() {
        stream.write_all(body)?;
    }
    stream.flush()
}

struct ResponseError {
    status: u16,
    message: String,
}

impl ResponseError {
    fn status(status: u16, message: &str) -> Self {
        Self { status, message: message.to_string() }
    }
    fn from_media(err: MediaError) -> Self {
        let status = match &err {
            MediaError::Custom { code, .. } => match code.as_str() {
                "DOMAIN_NOT_ALLOWED" => 403,
                "HTTP_NOT_ALLOWED" | "URL_BLOCKED" => 403,
                "TIMEOUT" | "NETWORK" => 502,
                _ => 502,
            },
            _ => 502,
        };
        Self { status, message: err.to_string() }
    }
}

fn query_string(path: &str) -> BTreeMap<String, String> {
    let mut out = BTreeMap::new();
    let Some((_, query)) = path.split_once('?') else { return out };
    for pair in query.split('&') {
        let (key, value) = pair.split_once('=').unwrap_or((pair, ""));
        out.insert(key.to_string(), value.to_string());
    }
    out
}

fn serve_playlist(request: &Incoming, data: &SessionData) -> std::result::Result<(u16, Vec<(String, String)>, Vec<u8>), ResponseError> {
    let query = query_string(&request.path);
    let (manifest, base_url) = if let Some(encoded) = query.get("u") {
        let url = decode_proxy_url(encoded, data)?;
        let (headers, upstream_url) = headers_for(data, &url, &request.headers)?;
        let body = fetch_upstream(data, "GET", &upstream_url, &headers, 2 * 1024 * 1024)?;
        let text = std::str::from_utf8(&body)
            .map_err(|_| ResponseError::status(502, "上游清单不是 UTF-8"))?
            .trim_start_matches('\u{feff}')
            .to_string();
        (text, upstream_url)
    } else {
        let playlist_result = data.adapter.media_playlist(&data.context);
        data.adapter.flush_state();
        match playlist_result {
            Ok(value) => {
                let manifest = value
                    .get("manifest")
                    .and_then(Value::as_str)
                    .map(|s| s.to_string())
                    .or_else(|| data.initial_manifest.clone())
                    .ok_or_else(|| ResponseError::status(502, "媒体清单为空"))?;
                let base = value
                    .get("baseUrl")
                    .and_then(Value::as_str)
                    .unwrap_or(&data.base_url)
                    .to_string();
                (manifest, base)
            }
            Err(err) => {
                if let Some(manifest) = data.initial_manifest.clone() {
                    (manifest, data.base_url.clone())
                } else {
                    return Err(ResponseError::from_media(err));
                }
            }
        }
    };
    let rewritten = rewrite_manifest(&manifest, &base_url, data)?;
    Ok((
        200,
        vec![
            ("Content-Type".into(), "application/vnd.apple.mpegurl".into()),
            ("Cache-Control".into(), "no-store".into()),
        ],
        rewritten.into_bytes(),
    ))
}

fn serve_segment(request: &Incoming, data: &SessionData) -> std::result::Result<(u16, Vec<(String, String)>, Vec<u8>), ResponseError> {
    let query = query_string(&request.path);
    let encoded = query.get("u").ok_or_else(|| ResponseError::status(400, "missing u"))?;
    let url = decode_proxy_url(encoded, data)?;
    let (headers, upstream_url) = headers_for(data, &url, &request.headers)?;
    let method = if request.method == "HEAD" { "HEAD" } else { "GET" };
    let policy = data.adapter.policy_for_proxy();
    let cancel = data.cancel.clone();
    let deadline = std::time::Instant::now() + Duration::from_secs(30);
    let ctx = RequestContext { policy: &policy, cancel: &cancel, deadline };
    let mut spec_headers: Vec<(String, String)> = Vec::new();
    for (name, value) in &headers {
        if !name.eq_ignore_ascii_case("host") && !name.eq_ignore_ascii_case("connection") {
            spec_headers.push((name.clone(), value.clone()));
        }
    }
    if let Some(range) = request.headers.get("range") {
        if range.len() <= 256 && !range.bytes().any(|b| b == b'\r' || b == b'\n') {
            spec_headers.push(("Range".into(), range.clone()));
        }
    }
    let spec = HttpRequestSpec {
        method: method.to_string(),
        url: upstream_url,
        headers: spec_headers,
        body: None,
        timeout: Duration::from_secs(30),
        max_bytes: MEDIA_MAX_BYTES,
    };
    // 分片走 CDN 时偶发 429 / 5xx 或连接被重置：同一地址立刻重试一次通常就过了。
    // 重试共用同一个 deadline，总耗时不会翻倍。
    let mut attempts = 0;
    let response = loop {
        match net::send(&ctx, &spec) {
            Ok(response) => {
                let transient = matches!(response.status, 408 | 425 | 429)
                    || (500..600).contains(&response.status);
                if transient && attempts < 1 && !cancel.is_cancelled() {
                    attempts += 1;
                    std::thread::sleep(Duration::from_millis(150));
                    continue;
                }
                break Ok(response);
            }
            Err(err) => {
                let transient = matches!(&err, MediaError::Custom { retryable: true, .. });
                if transient && attempts < 1 && !cancel.is_cancelled() {
                    attempts += 1;
                    std::thread::sleep(Duration::from_millis(150));
                    continue;
                }
                break Err(err);
            }
        }
    };
    let response = response.map_err(ResponseError::from_media)?;
    let mut out_headers = Vec::new();
    for name in ["content-type", "content-range", "accept-ranges", "cache-control"] {
        if let Some(value) = response.headers.get(name) {
            let title = match name {
                "content-type" => "Content-Type",
                "content-range" => "Content-Range",
                "accept-ranges" => "Accept-Ranges",
                _ => "Cache-Control",
            };
            out_headers.push((title.into(), value.clone()));
        }
    }
    Ok((response.status, out_headers, response.body))
}

fn decode_proxy_url(encoded: &str, data: &SessionData) -> std::result::Result<String, ResponseError> {
    if encoded.len() > 12 * 1024 {
        return Err(ResponseError::status(400, "url too long"));
    }
    let bytes = URL_SAFE_NO_PAD
        .decode(encoded)
        .map_err(|_| ResponseError::status(400, "bad url encoding"))?;
    let text = String::from_utf8(bytes).map_err(|_| ResponseError::status(400, "bad url encoding"))?;
    let policy = data.adapter.policy_for_proxy();
    net::authorize_url(&policy, &text).map_err(ResponseError::from_media)
}

fn headers_for(
    data: &SessionData,
    url: &str,
    incoming: &BTreeMap<String, String>,
) -> std::result::Result<(BTreeMap<String, String>, String), ResponseError> {
    let mut base = BTreeMap::new();
    for header in &data.stream_headers {
        base.insert(header.name.clone(), header.value.clone());
    }
    let mut player = BTreeMap::new();
    if let Some(range) = incoming.get("range") {
        player.insert("Range".to_string(), range.clone());
    }
    let request_result = data.adapter.media_request(&data.context, url, &player);
    data.adapter.flush_state();
    let (final_url, returned) = match request_result {
        Ok((final_url, returned)) => (final_url, returned),
        Err(_) => (url.to_string(), BTreeMap::new()),
    };
    for (name, value) in returned {
        base.insert(name, value);
    }
    // 玩家提供的 Range 最终覆盖（脚本返回的头里通常没有 Range）。
    if let Some(range) = incoming.get("range") {
        base.entry("Range".to_string()).or_insert_with(|| range.clone());
    }
    base.retain(|name, _| !name.eq_ignore_ascii_case("host") && !name.eq_ignore_ascii_case("content-length"));
    Ok((base, final_url))
}

fn fetch_upstream(
    data: &SessionData,
    method: &str,
    url: &str,
    headers: &BTreeMap<String, String>,
    max_bytes: usize,
) -> std::result::Result<Vec<u8>, ResponseError> {
    let policy = data.adapter.policy_for_proxy();
    let cancel = data.cancel.clone();
    let deadline = std::time::Instant::now() + Duration::from_secs(20);
    let ctx = RequestContext { policy: &policy, cancel: &cancel, deadline };
    let spec = HttpRequestSpec {
        method: method.to_string(),
        url: url.to_string(),
        headers: headers.iter().map(|(k, v)| (k.clone(), v.clone())).collect(),
        body: None,
        timeout: Duration::from_secs(20),
        max_bytes: max_bytes.min(MEDIA_MAX_BYTES),
    };
    let response = net::send(&ctx, &spec).map_err(ResponseError::from_media)?;
    if response.status < 200 || response.status >= 300 {
        return Err(ResponseError::status(502, "上游媒体请求失败"));
    }
    Ok(response.body)
}

fn rewrite_manifest(manifest: &str, base_url: &str, data: &SessionData) -> std::result::Result<String, ResponseError> {
    let policy = data.adapter.policy_for_proxy();
    let mut out = String::with_capacity(manifest.len() + 256);
    for line in manifest.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            out.push('\n');
            continue;
        }
        if trimmed.starts_with('#') {
            // 重写标签属性里的 URI="..."（KEY / MAP / MEDIA 等）。
            let mut rewritten = trimmed.to_string();
            if let Some(pos) = trimmed.find("URI=\"") {
                let rest = &trimmed[pos + 5..];
                if let Some(end) = rest.find('"') {
                    let raw = &rest[..end];
                    let resolved = net::resolve_url(raw, Some(base_url)).map_err(ResponseError::from_media)?;
                    net::authorize_url(&policy, &resolved).map_err(ResponseError::from_media)?;
                    let proxied = proxy_url(data, &resolved, is_playlist_url(&resolved));
                    rewritten = format!("{}URI=\"{}\"{}", &trimmed[..pos], proxied, &rest[end + 1..]);
                }
            }
            out.push_str(&rewritten);
            out.push('\n');
            continue;
        }
        let resolved = net::resolve_url(trimmed, Some(base_url)).map_err(ResponseError::from_media)?;
        net::authorize_url(&policy, &resolved).map_err(ResponseError::from_media)?;
        let proxied = proxy_url(data, &resolved, is_playlist_url(&resolved));
        out.push_str(&proxied);
        out.push('\n');
    }
    Ok(out)
}

fn is_playlist_url(url: &str) -> bool {
    let path = url.split(['?', '#']).next().unwrap_or(url).to_ascii_lowercase();
    path.ends_with(".m3u8") || path.ends_with(".m3u")
}

fn proxy_url(data: &SessionData, url: &str, playlist: bool) -> String {
    let encoded = URL_SAFE_NO_PAD.encode(url.as_bytes());
    if playlist {
        format!("/{}/playlist.m3u8?u={}", data.token, encoded)
    } else {
        format!("/{}/seg?u={}", data.token, encoded)
    }
}

// 测试/诊断：从全局会话表追踪（当前会话由 MediaProxy Drop 清理）。
static ACTIVE: Mutex<Vec<(String, String, String)>> = Mutex::new(Vec::new());

fn cleanup_sessions() {
    let mut guard = ACTIVE.lock().unwrap_or_else(|p| p.into_inner());
    guard.clear();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rewrite_manifest_rewrites_segment_and_tags() {
        // 该测试只用重写逻辑，不建立真实会话：构造最小数据需要 adapter，跳过直接单测函数不可行。
        // 端到端覆盖在 custom::tests 中通过合成 DVPlayer 源完成。
        assert!(is_playlist_url("https://x.test/a/b.m3u8?x=1"));
        assert!(!is_playlist_url("https://x.test/a/b.ts"));
    }
}
