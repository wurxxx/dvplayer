//! 同步核心测试：加密/合并/状态 + 自带 mock WebDAV 的端到端用例。
//!
//! mock 服务器只用 `std::net`，不依赖 rclone 或真实 WebDAV。它支持强/弱/无
//! ETag、If-Match、忽略条件写、412、429 + Retry-After、507、401、超时、
//! 超大响应、跨 host 重定向、PROPFIND 207。所有测试都在本机回环上跑。

use std::collections::{BTreeMap, BTreeSet};
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine as _;
use serde_json::{json, Value};

use super::http::HttpClient;
use super::*;

const PASS: &str = "correct horse battery";
const USER: &str = "u";
const PASSWORD: &str = "p";

// —— mock WebDAV ——

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum EtagKind {
    Strong,
    Weak,
    None,
}

#[derive(Clone, Debug)]
struct MockConfig {
    base: String,
    auth: Option<(String, String)>,
    etag: EtagKind,
    ignore_if_match: bool,
    reject_conditional: Option<u16>,
    rate_limit_once: bool,
    quota: bool,
    timeout_once: bool,
    huge_manifest: bool,
    cross_host_redirect: bool,
    stale_readback: bool,
    concurrent_writers: bool,
}

impl Default for MockConfig {
    fn default() -> Self {
        Self {
            base: "/dav".to_owned(),
            auth: Some((USER.to_owned(), PASSWORD.to_owned())),
            etag: EtagKind::Strong,
            ignore_if_match: false,
            reject_conditional: None,
            rate_limit_once: false,
            quota: false,
            timeout_once: false,
            huge_manifest: false,
            cross_host_redirect: false,
            stale_readback: false,
            concurrent_writers: false,
        }
    }
}

struct MockState {
    config: MockConfig,
    files: BTreeMap<String, Vec<u8>>,
    etags: BTreeMap<String, u64>,
    modified: BTreeMap<String, u64>,
    dirs: BTreeSet<String>,
    requests: Vec<String>,
    auth_headers: Vec<String>,
    rate_limit_used: bool,
    timeout_used: bool,
    stale_readback: Option<Vec<u8>>,
    stale_armed: bool,
    concurrent_waited: bool,
    version: u64,
}

struct MockDav {
    addr: SocketAddr,
    state: Arc<Mutex<MockState>>,
    stop: Arc<AtomicBool>,
    thread: Option<thread::JoinHandle<()>>,
}

impl MockDav {
    fn start(mut config: MockConfig) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(true).unwrap();
        let addr = listener.local_addr().unwrap();
        if !config.base.starts_with('/') {
            config.base.insert(0, '/');
        }
        let config_base = config.base.trim_end_matches('/').to_owned();
        let mut dirs = BTreeSet::new();
        dirs.insert("/".to_owned());
        let mut current = String::new();
        for segment in config_base.split('/').filter(|segment| !segment.is_empty()) {
            current.push('/');
            current.push_str(segment);
            dirs.insert(current.clone());
        }
        let state = Arc::new(Mutex::new(MockState {
            config,
            files: BTreeMap::new(),
            etags: BTreeMap::new(),
            modified: BTreeMap::new(),
            dirs,
            requests: Vec::new(),
            auth_headers: Vec::new(),
            rate_limit_used: false,
            timeout_used: false,
            stale_readback: None,
            stale_armed: false,
            concurrent_waited: false,
            version: 0,
        }));
        let stop = Arc::new(AtomicBool::new(false));
        let thread_state = state.clone();
        let thread_stop = stop.clone();
        let thread = thread::spawn(move || {
            while !thread_stop.load(Ordering::Relaxed) {
                match listener.accept() {
                    Ok((stream, _)) => {
                        let _ = stream.set_nonblocking(false);
                        handle_connection(stream, &thread_state);
                    }
                    Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(5));
                    }
                    Err(_) => break,
                }
            }
        });
        Self { addr, state, stop, thread: Some(thread) }
    }

    fn url(&self) -> String {
        let base = self.state.lock().unwrap().config.base.clone();
        format!("http://{}{}", self.addr, base)
    }

    fn request_count(&self) -> usize {
        self.state.lock().unwrap().requests.len()
    }

    fn requests(&self) -> Vec<String> {
        self.state.lock().unwrap().requests.clone()
    }

    fn file(&self, path: &str) -> Option<Vec<u8>> {
        self.state.lock().unwrap().files.get(path).cloned()
    }

    fn blob_count(&self) -> usize {
        self.state
            .lock()
            .unwrap()
            .files
            .keys()
            .filter(|path| path.ends_with(".dvpkg"))
            .count()
    }

    fn auth_headers(&self) -> Vec<String> {
        self.state.lock().unwrap().auth_headers.clone()
    }

    fn remove_file(&self, path: &str) {
        let mut guard = self.state.lock().unwrap();
        guard.files.remove(path);
        guard.etags.remove(path);
        guard.modified.remove(path);
    }

    fn set_file(&self, path: &str, bytes: Vec<u8>) {
        self.state.lock().unwrap().files.insert(path.to_owned(), bytes);
    }
}

impl Drop for MockDav {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        let _ = TcpStream::connect(self.addr);
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
    }
}

fn handle_connection(mut stream: TcpStream, state: &Arc<Mutex<MockState>>) {
    let Some(request) = read_request(&mut stream) else { return };
    let method = request.method.clone();
    let path = normalize_path(&request.path);
    let auth_header = request.headers.get("authorization").cloned();
    let is_manifest = path.ends_with("/manifest.json");

    // 并发写测试：先到的 manifest PUT 稍等，让另一台设备也读到旧 manifest。
    let wait = {
        let mut guard = state.lock().unwrap();
        if method == "PUT"
            && is_manifest
            && guard.config.concurrent_writers
            && !guard.concurrent_waited
        {
            guard.concurrent_waited = true;
            true
        } else {
            false
        }
    };
    if wait {
        thread::sleep(Duration::from_millis(150));
    }

    let mut guard = state.lock().unwrap();
    guard.requests.push(format!("{method} {path}"));
    if let Some(auth) = &auth_header {
        guard.auth_headers.push(auth.clone());
    }

    // 超时：不先做鉴权，直接拖到客户端超时。
    if guard.config.timeout_once && !guard.timeout_used {
        guard.timeout_used = true;
        drop(guard);
        thread::sleep(Duration::from_millis(800));
        let _ = respond(&mut stream, 200, "OK", &[], b"late");
        return;
    }

    if !authorized(&guard.config, auth_header.as_deref()) {
        respond(
            &mut stream,
            401,
            "Unauthorized",
            &[("WWW-Authenticate", "Basic realm=\"mock\"".to_owned())],
            b"",
        );
        return;
    }

    if guard.config.rate_limit_once && !guard.rate_limit_used {
        guard.rate_limit_used = true;
        respond(
            &mut stream,
            429,
            "Too Many Requests",
            &[("Retry-After", "0".to_owned())],
            b"",
        );
        return;
    }

    if guard.config.cross_host_redirect && method == "GET" {
        respond(
            &mut stream,
            301,
            "Moved Permanently",
            &[("Location", "http://other.invalid/dav/sync/v1/manifest.json".to_owned())],
            b"",
        );
        return;
    }

    if guard.config.huge_manifest && method == "GET" && is_manifest {
        let head = "HTTP/1.1 200 OK\r\nContent-Length: 100000000\r\nConnection: close\r\n\r\n";
        let _ = stream.write_all(head.as_bytes());
        return;
    }

    match method.as_str() {
        "OPTIONS" => respond(
            &mut stream,
            200,
            "OK",
            &[("Allow", "OPTIONS, PROPFIND, GET, PUT, MKCOL, DELETE".to_owned())],
            b"",
        ),
        "PROPFIND" => {
            if !guard.dirs.contains(&path) && !guard.files.contains_key(&path) {
                respond(&mut stream, 404, "Not Found", &[], b"");
                return;
            }
            let depth = request
                .headers
                .get("depth")
                .and_then(|value| value.parse::<u8>().ok())
                .unwrap_or(1);
            let xml = multistatus(&guard, &path, depth);
            respond(
                &mut stream,
                207,
                "Multi-Status",
                &[("Content-Type", "application/xml; charset=utf-8".to_owned())],
                xml.as_bytes(),
            );
        }
        "GET" => {
            if is_manifest && guard.stale_readback.is_some() {
                let stale = guard.stale_readback.take().unwrap();
                respond(&mut stream, 200, "OK", &[], &stale);
                return;
            }
            let Some(body) = guard.files.get(&path).cloned() else {
                respond(&mut stream, 404, "Not Found", &[], b"");
                return;
            };
            let etag = etag_for(&guard, &path);
            let mut headers = Vec::new();
            if !etag.is_empty() {
                headers.push(("ETag", etag));
            }
            respond(&mut stream, 200, "OK", &headers, &body);
        }
        "PUT" => {
            if let Some(status) = guard.config.reject_conditional {
                let conditional = request.headers.contains_key("if-match")
                    || request.headers.contains_key("if-none-match");
                if conditional {
                    respond(&mut stream, status, "Rejected", &[], b"");
                    return;
                }
            }
            if guard.config.quota && is_manifest {
                respond(&mut stream, 507, "Insufficient Storage", &[], b"");
                return;
            }
            let parent = parent_path(&path);
            if !guard.dirs.contains(&parent) {
                respond(&mut stream, 409, "Conflict", &[], b"");
                return;
            }
            if !guard.config.ignore_if_match {
                if let Some(expected) = request.headers.get("if-match") {
                    if !guard.files.contains_key(&path) || expected != &etag_for(&guard, &path) {
                        respond(&mut stream, 412, "Precondition Failed", &[], b"");
                        return;
                    }
                }
                if request.headers.get("if-none-match").is_some()
                    && guard.files.contains_key(&path)
                {
                    respond(&mut stream, 412, "Precondition Failed", &[], b"");
                    return;
                }
            }
            let previous = guard.files.get(&path).cloned();
            guard.version += 1;
            let version = guard.version;
            guard.files.insert(path.clone(), request.body.clone());
            guard.etags.insert(path.clone(), version);
            guard.modified.insert(path.clone(), version);
            if guard.config.stale_readback && is_manifest && previous.is_some() && !guard.stale_armed {
                guard.stale_armed = true;
                guard.stale_readback = previous;
            }
            let etag = etag_for(&guard, &path);
            let mut headers = Vec::new();
            if !etag.is_empty() {
                headers.push(("ETag", etag));
            }
            respond(&mut stream, 201, "Created", &headers, b"");
        }
        "MKCOL" => {
            if guard.dirs.contains(&path) {
                respond(&mut stream, 405, "Method Not Allowed", &[], b"");
                return;
            }
            if !guard.dirs.contains(&parent_path(&path)) {
                respond(&mut stream, 409, "Conflict", &[], b"");
                return;
            }
            guard.dirs.insert(path);
            respond(&mut stream, 201, "Created", &[], b"");
        }
        "DELETE" => {
            guard.files.remove(&path);
            guard.etags.remove(&path);
            guard.modified.remove(&path);
            respond(&mut stream, 204, "No Content", &[], b"");
        }
        _ => respond(&mut stream, 405, "Method Not Allowed", &[], b""),
    }
}

struct MockRequest {
    method: String,
    path: String,
    headers: BTreeMap<String, String>,
    body: Vec<u8>,
}

fn read_request(stream: &mut TcpStream) -> Option<MockRequest> {
    stream.set_read_timeout(Some(Duration::from_secs(5))).ok()?;
    let mut buffer = Vec::new();
    let mut chunk = [0u8; 4096];
    let header_end = loop {
        let read = stream.read(&mut chunk).ok()?;
        if read == 0 {
            return None;
        }
        buffer.extend_from_slice(&chunk[..read]);
        if let Some(position) = find(&buffer, b"\r\n\r\n") {
            break position;
        }
        if buffer.len() > 64 * 1024 {
            return None;
        }
    };
    let head = String::from_utf8_lossy(&buffer[..header_end]).into_owned();
    let mut lines = head.split("\r\n");
    let request_line = lines.next()?;
    let mut parts = request_line.split_whitespace();
    let method = parts.next()?.to_owned();
    let path = parts.next()?.to_owned();
    let mut headers = BTreeMap::new();
    for line in lines {
        if let Some((name, value)) = line.split_once(':') {
            headers.insert(name.trim().to_ascii_lowercase(), value.trim().to_owned());
        }
    }
    let length = headers
        .get("content-length")
        .and_then(|value| value.parse::<usize>().ok())
        .unwrap_or(0);
    let mut body = buffer[header_end + 4..].to_vec();
    while body.len() < length {
        let read = stream.read(&mut chunk).ok()?;
        if read == 0 {
            break;
        }
        body.extend_from_slice(&chunk[..read]);
    }
    body.truncate(length);
    Some(MockRequest { method, path, headers, body })
}

fn find(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    haystack
        .windows(needle.len())
        .position(|window| window == needle)
}

fn normalize_path(raw: &str) -> String {
    let path = raw.split('?').next().unwrap_or("/");
    let path = path.trim_end_matches('/');
    if path.is_empty() {
        "/".to_owned()
    } else {
        path.to_owned()
    }
}

fn parent_path(path: &str) -> String {
    match path.rsplit_once('/') {
        Some((parent, _)) if !parent.is_empty() => parent.to_owned(),
        _ => "/".to_owned(),
    }
}

fn authorized(config: &MockConfig, header: Option<&str>) -> bool {
    let Some((user, password)) = &config.auth else {
        return true;
    };
    let expected = format!("Basic {}", B64.encode(format!("{user}:{password}")));
    header == Some(expected.as_str())
}

fn etag_for(state: &MockState, path: &str) -> String {
    let version = state.etags.get(path).copied().unwrap_or(0);
    match state.config.etag {
        EtagKind::Strong => format!("\"v{version}\""),
        EtagKind::Weak => format!("W/\"v{version}\""),
        EtagKind::None => String::new(),
    }
}

fn modified_for(state: &MockState, path: &str) -> String {
    let version = state.modified.get(path).copied().unwrap_or(0);
    format!("Tue, 09 Dec 2026 10:{:02}:{:02} GMT", (version / 60) % 60, version % 60)
}

fn multistatus(state: &MockState, path: &str, depth: u8) -> String {
    let mut entries = vec![path.to_owned()];
    if depth >= 1 {
        let prefix = if path == "/" {
            "/".to_owned()
        } else {
            format!("{path}/")
        };
        let mut children = BTreeSet::new();
        for file in state.files.keys() {
            if let Some(rest) = file.strip_prefix(&prefix) {
                if !rest.contains('/') {
                    children.insert(file.clone());
                }
            }
        }
        for dir in state.dirs.iter() {
            if dir != path {
                if let Some(rest) = dir.strip_prefix(&prefix) {
                    if !rest.is_empty() && !rest.contains('/') {
                        children.insert(dir.clone());
                    }
                }
            }
        }
        entries.extend(children);
    }
    let mut xml = String::from("<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">");
    for entry in entries {
        xml.push_str("<D:response><D:href>");
        xml.push_str(&entry.replace('&', "&amp;").replace('<', "&lt;"));
        xml.push_str("</D:href><D:propstat><D:prop>");
        if state.dirs.contains(&entry) {
            xml.push_str("<D:resourcetype><D:collection/></D:resourcetype>");
        } else {
            xml.push_str("<D:resourcetype/>");
            let etag = etag_for(state, &entry);
            if !etag.is_empty() {
                xml.push_str("<D:getetag>");
                xml.push_str(&etag.replace('&', "&amp;").replace('<', "&lt;"));
                xml.push_str("</D:getetag>");
            }
            if let Some(body) = state.files.get(&entry) {
                xml.push_str(&format!("<D:getcontentlength>{}</D:getcontentlength>", body.len()));
            }
            xml.push_str(&format!(
                "<D:getlastmodified>{}</D:getlastmodified>",
                modified_for(state, &entry)
            ));
        }
        xml.push_str("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>");
    }
    xml.push_str("</D:multistatus>");
    xml
}

fn respond(
    stream: &mut TcpStream,
    status: u16,
    reason: &str,
    headers: &[(&str, String)],
    body: &[u8],
) {
    let mut head = format!(
        "HTTP/1.1 {status} {reason}\r\nContent-Length: {}\r\nConnection: close\r\n",
        body.len()
    );
    for (name, value) in headers {
        head.push_str(name);
        head.push_str(": ");
        head.push_str(value);
        head.push_str("\r\n");
    }
    head.push_str("\r\n");
    let _ = stream.write_all(head.as_bytes());
    let _ = stream.write_all(body);
    let _ = stream.flush();
}

// —— 测试辅助 ——

fn section_sources(items: &[(&str, &str)]) -> Value {
    let items = items
        .iter()
        .map(|(id, name)| {
            json!({
                "id": id,
                "rev": {"t": 0, "c": 0, "d": ""},
                "data": {"name": name, "kind": "emby", "base": format!("https://{id}.example.com")}
            })
        })
        .collect::<Vec<_>>();
    json!({"kind": "list", "rev": {"t": 0, "c": 0, "d": ""}, "items": items})
}

fn source_names(package: &Value) -> Vec<String> {
    let mut names = package["sections"]["sources"]["items"]
        .as_array()
        .map(|items| {
            items
                .iter()
                .filter(|item| !item["deleted"].as_bool().unwrap_or(false))
                .filter_map(|item| item["data"]["name"].as_str().map(str::to_owned))
                .collect::<Vec<_>>()
        })
        .unwrap_or_default();
    names.sort();
    names
}

fn request(url: &str, device: &str, mode: &str, sections: BTreeMap<String, Value>) -> SyncRequest {
    SyncRequest {
        remote: RemoteInput {
            base_url: url.to_owned(),
            username: USER.to_owned(),
            password: Zeroizing::new(PASSWORD.to_owned()),
            allow_http: true,
            allow_self_signed: false,
        },
        passphrase: Zeroizing::new(PASS.to_owned()),
        device: DeviceInput {
            id: device.to_owned(),
            name: format!("设备 {device}"),
            platform: "test".to_owned(),
            app_version: "0.1.13".to_owned(),
        },
        mode: mode.to_owned(),
        first_sync: "merge".to_owned(),
        sections,
        supported_keys: BTreeMap::new(),
        clocks: BTreeMap::new(),
        degraded: Vec::new(),
        allow_rollback: false,
        enabled_sections: Vec::new(),
    }
}

fn sections_sources(items: &[(&str, &str)]) -> BTreeMap<String, Value> {
    BTreeMap::from([("sources".to_owned(), section_sources(items))])
}

fn section_value(data: Value) -> Value {
    json!({"kind": "value", "rev": {"t": 0, "c": 0, "d": ""}, "data": data})
}

fn sections_value(data: Value) -> BTreeMap<String, Value> {
    BTreeMap::from([("appearance".to_owned(), section_value(data))])
}

fn pull_package(url: &str, dir: &Path) -> Value {
    let mut engine = Engine::open(dir).unwrap();
    let outcome = engine
        .sync(request(url, "ffffffff", "pull", BTreeMap::new()))
        .unwrap();
    outcome.package.expect("pull 应返回包")
}

// —— 端到端 ——

#[test]
fn init_commit_pull_and_request_budget() {
    let mock = MockDav::start(MockConfig::default());
    let dir_a = tempfile::tempdir().unwrap();
    let dir_b = tempfile::tempdir().unwrap();

    let mut engine = Engine::open(dir_a.path()).unwrap();
    let outcome = engine
        .sync(request(&mock.url(), "aaaaaaaa", "init", sections_sources(&[("a", "A")])))
        .unwrap();
    assert_eq!(outcome.status, "initialized");
    assert!(outcome.pending);
    assert_eq!(source_names(outcome.package.as_ref().unwrap()), vec!["A"]);
    engine.commit(&outcome.package_id).unwrap();
    assert!(mock.auth_headers().iter().all(|header| header.starts_with("Basic ")));
    assert!(
        mock.request_count() <= MAX_SYNC_REQUESTS,
        "首次同步请求数 {} 超过预算: {:?}",
        mock.request_count(),
        mock.requests()
    );

    let package = pull_package(&mock.url(), dir_b.path());
    assert_eq!(source_names(&package), vec!["A"]);

    // 第二次同步没有变化。
    let mut engine = Engine::open(dir_a.path()).unwrap();
    let outcome = engine
        .sync(request(&mock.url(), "aaaaaaaa", "merge", sections_sources(&[("a", "A")])))
        .unwrap();
    assert_eq!(outcome.status, "noChanges");
    assert!(!outcome.pending);
}

/// 远端只改了值分区、本机没改：必须下发可应用包，不能回 noChanges 把变化吞掉。
#[test]
fn remote_only_value_change_is_applied() {
    let mock = MockDav::start(MockConfig::default());
    let dir_a = tempfile::tempdir().unwrap();
    let dir_b = tempfile::tempdir().unwrap();

    let mut a = Engine::open(dir_a.path()).unwrap();
    let init = a
        .sync(request(&mock.url(), "aaaaaaaa", "init", sections_value(json!({"theme": "a"}))))
        .unwrap();
    a.commit(&init.package_id).unwrap();

    let mut b = Engine::open(dir_b.path()).unwrap();
    let first = b
        .sync(request(&mock.url(), "bbbbbbbb", "merge", sections_value(json!({"theme": "a"}))))
        .unwrap();
    assert_eq!(first.status, "merged");
    b.commit(&first.package_id).unwrap();

    let mut a = Engine::open(dir_a.path()).unwrap();
    let push = a
        .sync(request(&mock.url(), "aaaaaaaa", "merge", sections_value(json!({"theme": "b"}))))
        .unwrap();
    a.commit(&push.package_id).unwrap();

    let mut b = Engine::open(dir_b.path()).unwrap();
    let pull = b
        .sync(request(&mock.url(), "bbbbbbbb", "merge", sections_value(json!({"theme": "a"}))))
        .unwrap();
    assert_eq!(pull.status, "merged", "远端值变化必须下发");
    let package = pull.package.expect("远端变化应返回可应用包");
    assert_eq!(package["sections"]["appearance"]["data"]["theme"], "b");
}

#[test]
fn concurrent_push_with_strong_etag_merges_both() {
    let mock = MockDav::start(MockConfig { concurrent_writers: true, ..Default::default() });
    let dir_a = tempfile::tempdir().unwrap();
    let dir_b = tempfile::tempdir().unwrap();
    let url = mock.url();

    thread::scope(|scope| {
        let url_a = url.clone();
        let dir_a_path = dir_a.path().to_path_buf();
        let first = scope.spawn(move || {
            let mut engine = Engine::open(&dir_a_path).unwrap();
            engine.sync(request(&url_a, "aaaaaaaa", "merge", sections_sources(&[("a", "A")])))
        });
        let url_b = url.clone();
        let dir_b_path = dir_b.path().to_path_buf();
        let second = scope.spawn(move || {
            let mut engine = Engine::open(&dir_b_path).unwrap();
            engine.sync(request(&url_b, "bbbbbbbb", "merge", sections_sources(&[("b", "B")])))
        });
        first.join().unwrap().unwrap();
        second.join().unwrap().unwrap();
    });

    let dir_c = tempfile::tempdir().unwrap();
    let package = pull_package(&url, dir_c.path());
    assert_eq!(source_names(&package), vec!["A", "B"]);
}

fn readback_merge_for(etag: EtagKind) {
    let mock = MockDav::start(MockConfig {
        etag,
        stale_readback: true,
        ..Default::default()
    });
    let dir_b = tempfile::tempdir().unwrap();
    let dir_a = tempfile::tempdir().unwrap();
    let url = mock.url();

    let mut engine_b = Engine::open(dir_b.path()).unwrap();
    let outcome_b = engine_b
        .sync(request(&url, "bbbbbbbb", "init", sections_sources(&[("b", "B")])))
        .unwrap();
    engine_b.commit(&outcome_b.package_id).unwrap();

    let mut engine_a = Engine::open(dir_a.path()).unwrap();
    let outcome_a = engine_a
        .sync(request(&url, "aaaaaaaa", "merge", sections_sources(&[("a", "A")])))
        .unwrap();
    assert_eq!(outcome_a.status, "merged");
    engine_a.commit(&outcome_a.package_id).unwrap();

    let dir_c = tempfile::tempdir().unwrap();
    let package = pull_package(&url, dir_c.path());
    assert_eq!(source_names(&package), vec!["A", "B"], "etag={etag:?}");
}

#[test]
fn weak_etag_readback_detects_overwrite() {
    readback_merge_for(EtagKind::Weak);
}

#[test]
fn no_etag_readback_detects_overwrite() {
    readback_merge_for(EtagKind::None);
}

#[test]
fn ignored_if_match_is_caught_by_readback() {
    let mock = MockDav::start(MockConfig {
        ignore_if_match: true,
        stale_readback: true,
        ..Default::default()
    });
    let dir_b = tempfile::tempdir().unwrap();
    let dir_a = tempfile::tempdir().unwrap();
    let url = mock.url();
    let mut engine_b = Engine::open(dir_b.path()).unwrap();
    let outcome_b = engine_b
        .sync(request(&url, "bbbbbbbb", "init", sections_sources(&[("b", "B")])))
        .unwrap();
    engine_b.commit(&outcome_b.package_id).unwrap();

    let mut engine_a = Engine::open(dir_a.path()).unwrap();
    let outcome_a = engine_a
        .sync(request(&url, "aaaaaaaa", "merge", sections_sources(&[("a", "A")])))
        .unwrap();
    engine_a.commit(&outcome_a.package_id).unwrap();
    let dir_c = tempfile::tempdir().unwrap();
    assert_eq!(source_names(&pull_package(&url, dir_c.path())), vec!["A", "B"]);
}

#[test]
fn conditional_rejection_falls_back_to_verify_mode() {
    let mock = MockDav::start(MockConfig {
        reject_conditional: Some(400),
        ..Default::default()
    });
    let dir_b = tempfile::tempdir().unwrap();
    let dir_a = tempfile::tempdir().unwrap();
    let url = mock.url();
    let mut engine_b = Engine::open(dir_b.path()).unwrap();
    let outcome_b = engine_b
        .sync(request(&url, "bbbbbbbb", "init", sections_sources(&[("b", "B")])))
        .unwrap();
    engine_b.commit(&outcome_b.package_id).unwrap();

    let mut engine_a = Engine::open(dir_a.path()).unwrap();
    let outcome_a = engine_a
        .sync(request(&url, "aaaaaaaa", "merge", sections_sources(&[("a", "A")])))
        .unwrap();
    assert_eq!(outcome_a.remote.etag_mode, "verify");
    engine_a.commit(&outcome_a.package_id).unwrap();
    let dir_c = tempfile::tempdir().unwrap();
    assert_eq!(source_names(&pull_package(&url, dir_c.path())), vec!["A", "B"]);
}

#[test]
fn rate_limit_retries_after_header() {
    let mock = MockDav::start(MockConfig { rate_limit_once: true, ..Default::default() });
    let dir = tempfile::tempdir().unwrap();
    let mut engine = Engine::open(dir.path()).unwrap();
    let outcome = engine
        .sync(request(&mock.url(), "aaaaaaaa", "init", sections_sources(&[("a", "A")])))
        .unwrap();
    assert_eq!(outcome.status, "initialized");
    assert!(mock.request_count() >= 4);
}

#[test]
fn quota_maps_to_no_space() {
    let mock = MockDav::start(MockConfig { quota: true, ..Default::default() });
    let dir = tempfile::tempdir().unwrap();
    let mut engine = Engine::open(dir.path()).unwrap();
    let error = engine
        .sync(request(&mock.url(), "aaaaaaaa", "init", sections_sources(&[("a", "A")])))
        .err().unwrap();
    assert_eq!(error.code, ErrorCode::NoSpace);
}

#[test]
fn wrong_password_maps_to_auth_failed() {
    let mock = MockDav::start(MockConfig::default());
    let dir = tempfile::tempdir().unwrap();
    let mut engine = Engine::open(dir.path()).unwrap();
    let mut request = request(&mock.url(), "aaaaaaaa", "init", sections_sources(&[("a", "A")]));
    request.remote.password = Zeroizing::new("wrong".to_owned());
    let error = engine.sync(request).err().unwrap();
    assert_eq!(error.code, ErrorCode::AuthFailed);
}

#[test]
fn cross_host_redirect_is_rejected() {
    let mock = MockDav::start(MockConfig { cross_host_redirect: true, ..Default::default() });
    let dir = tempfile::tempdir().unwrap();
    let mut engine = Engine::open(dir.path()).unwrap();
    let error = engine
        .sync(request(&mock.url(), "aaaaaaaa", "init", sections_sources(&[("a", "A")])))
        .err().unwrap();
    assert_eq!(error.code, ErrorCode::Unreachable);
    assert!(error.message.contains("跨主机"));
    // 跨主机请求根本没有发出去：服务器只见过本机请求。
    assert!(mock.requests().iter().all(|request| request.starts_with("GET ") && request.contains("/dav/")));
}

#[test]
fn oversized_manifest_is_rejected() {
    let mock = MockDav::start(MockConfig { huge_manifest: true, ..Default::default() });
    let dir = tempfile::tempdir().unwrap();
    let mut engine = Engine::open(dir.path()).unwrap();
    let error = engine
        .sync(request(&mock.url(), "aaaaaaaa", "init", sections_sources(&[("a", "A")])))
        .err().unwrap();
    assert_eq!(error.code, ErrorCode::TooLarge);
}

#[test]
fn timeout_maps_to_unreachable() {
    let mock = MockDav::start(MockConfig { timeout_once: true, ..Default::default() });
    let base = WebDavClient::normalize_base(&mock.url(), true).unwrap();
    let http = HttpClient::with_timeouts(
        false,
        Duration::from_millis(200),
        Duration::from_millis(200),
        http::RetryPolicy { attempts: 1, base_delay_ms: 1, max_delay_ms: 1 },
    )
    .unwrap();
    let mut client = WebDavClient::with_client(
        base,
        BasicAuth::new(USER, PASSWORD),
        EtagMode::Strong,
        http,
        http::RequestBudget::new(4),
    );
    let error = client
        .get_optional(MANIFEST_REL, MAX_MANIFEST_BYTES)
        .err().unwrap();
    assert_eq!(error.code, ErrorCode::Unreachable);
}

#[test]
fn minimum_interval_is_enforced() {
    let mock = MockDav::start(MockConfig::default());
    let dir = tempfile::tempdir().unwrap();
    let mut engine = Engine::open(dir.path()).unwrap();
    let outcome = engine
        .sync(request(&mock.url(), "aaaaaaaa", "init", sections_sources(&[("a", "A")])))
        .unwrap();
    engine.commit(&outcome.package_id).unwrap();
    let error = engine
        .sync(request(&mock.url(), "aaaaaaaa", "auto", sections_sources(&[("a", "A")])))
        .err().unwrap();
    assert_eq!(error.code, ErrorCode::RateLimited);
    assert!(error.retry_after_ms.unwrap_or(0) > 0);
}

#[test]
fn passphrase_change_switches_remote_and_cache() {
    let mock = MockDav::start(MockConfig::default());
    let dir = tempfile::tempdir().unwrap();
    let url = mock.url();
    let mut engine = Engine::open(dir.path()).unwrap();
    let outcome = engine
        .sync(request(&url, "aaaaaaaa", "init", sections_sources(&[("a", "A")])))
        .unwrap();
    engine.commit(&outcome.package_id).unwrap();

    let change = engine
        .change_passphrase(PassphraseChangePayload {
            old: Zeroizing::new(PASS.to_owned()),
            new: Zeroizing::new("another correct horse".to_owned()),
            remote: RemoteInput {
                base_url: url.clone(),
                username: USER.to_owned(),
                password: Zeroizing::new(PASSWORD.to_owned()),
                allow_http: true,
                allow_self_signed: false,
            },
        })
        .unwrap();
    assert!(change["ok"].as_bool().unwrap_or(false));

    let dir_old = tempfile::tempdir().unwrap();
    let mut old_engine = Engine::open(dir_old.path()).unwrap();
    let mut old_request = request(&url, "bbbbbbbb", "pull", BTreeMap::new());
    old_request.passphrase = Zeroizing::new(PASS.to_owned());
    assert_eq!(
        old_engine.sync(old_request).err().unwrap().code,
        ErrorCode::WrongPassphrase
    );

    let dir_new = tempfile::tempdir().unwrap();
    let mut new_engine = Engine::open(dir_new.path()).unwrap();
    let mut new_request = request(&url, "bbbbbbbb", "pull", BTreeMap::new());
    new_request.passphrase = Zeroizing::new("another correct horse".to_owned());
    let pulled = new_engine.sync(new_request).unwrap();
    assert_eq!(source_names(pulled.package.as_ref().unwrap()), vec!["A"]);
}

#[test]
fn local_backup_can_be_restored() {
    let mock = MockDav::start(MockConfig::default());
    let dir = tempfile::tempdir().unwrap();
    let url = mock.url();
    let mut engine = Engine::open(dir.path()).unwrap();
    let first = engine
        .sync(request(&url, "aaaaaaaa", "init", sections_sources(&[("a", "A")])))
        .unwrap();
    engine.commit(&first.package_id).unwrap();
    let second = engine
        .sync(request(
            &url,
            "aaaaaaaa",
            "merge",
            sections_sources(&[("a", "A"), ("b", "B")]),
        ))
        .unwrap();
    engine.commit(&second.package_id).unwrap();
    let backups = engine.list_backups();
    let items = backups["items"].as_array().unwrap();
    assert_eq!(items.len(), 1);
    let id = items[0]["id"].as_str().unwrap();
    let restored = engine.restore_backup(id, PASS).unwrap();
    let package = &restored["package"];
    assert_eq!(source_names(package), vec!["A"]);
}

#[test]
fn remote_gc_keeps_current_plus_four() {
    let mock = MockDav::start(MockConfig::default());
    let dir = tempfile::tempdir().unwrap();
    let url = mock.url();
    for count in 1..=7usize {
        let items = (0..count)
            .map(|index| (format!("id{index}"), format!("源 {index}")))
            .collect::<Vec<_>>();
        let borrow = items
            .iter()
            .map(|(id, name)| (id.as_str(), name.as_str()))
            .collect::<Vec<_>>();
        let mut engine = Engine::open(dir.path()).unwrap();
        let outcome = engine
            .sync(request(&url, "aaaaaaaa", "merge", sections_sources(&borrow)))
            .unwrap();
        engine.commit(&outcome.package_id).unwrap();
    }
    assert!(
        mock.blob_count() <= state::REMOTE_BLOB_KEEP,
        "远端 blob 数量 {} 超过保留上限",
        mock.blob_count()
    );
    // GC 不能删掉当前 manifest 指向的 blob。
    let manifest_bytes = mock.file("/dav/sync/v1/manifest.json").unwrap();
    let manifest = Manifest::from_json(&manifest_bytes).unwrap();
    assert!(mock
        .file(&format!("/dav/sync/v1/{}", manifest.blob))
        .is_some());
}

#[test]
fn blob_gc_plan_orders_by_http_date_not_string() {
    // 字符串序≠时间序："Wed, 31 Dec 2025 …" 字符串序反而排在
    // "Thu, 01 Jan 2026 …" 之后（'W' > 'T'）。旧实现直接按字符串排序，会把
    // 年末的 blob 误判为最新、删掉真正最新的包。
    let entries = BTreeMap::from([
        ("b1".to_owned(), Some("Thu, 01 Jan 2026 01:00:00 GMT".to_owned())),
        ("b2".to_owned(), Some("Wed, 31 Dec 2025 23:00:00 GMT".to_owned())),
        ("b3".to_owned(), Some("Tue, 30 Dec 2025 22:00:00 GMT".to_owned())),
        ("b4".to_owned(), Some("Mon, 29 Dec 2025 21:00:00 GMT".to_owned())),
        ("b5".to_owned(), Some("Sun, 28 Dec 2025 20:00:00 GMT".to_owned())),
        ("b6".to_owned(), Some("Sat, 27 Dec 2025 19:00:00 GMT".to_owned())),
    ]);
    // keep=5：保留 current + 最新 4 个（b1..b4），删 b5、b6。
    let deletions = blob_gc_plan(&entries, "current", 5).unwrap();
    assert_eq!(deletions, vec!["b5".to_owned(), "b6".to_owned()]);
}

#[test]
fn blob_gc_plan_unparseable_date_keeps_everything() {
    // 任何一条日期解析失败就一个都不删（宁可多留，不误判新旧）。
    let entries = BTreeMap::from([
        ("b1".to_owned(), Some("not an http date".to_owned())),
        ("b2".to_owned(), Some("Thu, 01 Jan 2026 01:00:00 GMT".to_owned())),
    ]);
    assert!(blob_gc_plan(&entries, "current", 5).is_none());
}

#[test]
fn degraded_state_never_touches_network() {
    let mock = MockDav::start(MockConfig::default());
    let dir = tempfile::tempdir().unwrap();
    let mut engine = Engine::open(dir.path()).unwrap();
    let mut request = request(&mock.url(), "aaaaaaaa", "init", BTreeMap::new());
    request.degraded = vec!["sources".to_owned()];
    let error = engine.sync(request).err().unwrap();
    assert_eq!(error.code, ErrorCode::LocalDegraded);
    assert_eq!(mock.request_count(), 0);
}

#[test]
fn degraded_fixture_short_circuits_before_remote_and_passphrase() {
    let dir = tempfile::tempdir().unwrap();
    let mut payload: Value =
        serde_json::from_str(include_str!("../../tests/fixtures/sync/degraded.json")).unwrap();
    payload["dataDir"] = json!(dir.path().to_string_lossy());
    // fixture 特意不带 remote/passphrase/device：degraded 检查若没有先短路，
    // sync 会先死在口令校验或远端解析（INVALID_PASSPHRASE / NOT_CONFIGURED
    // 等），而不是 LOCAL_DEGRADED。fixture 走 SyncRequest 反序列化，钉住
    // 「平台报降级 → 网络零触碰」这条契约的输入侧格式。
    // 不经 call("sync")：SyncGate 是进程级单飞闩，走 call 会与并行的
    // roundtrip 用例抢闩、随机得到 SYNC_BUSY；此处直接验证同一条
    // 反序列化 + 短路的内核路径。
    let input: SyncRequest = serde_json::from_value(payload).unwrap();
    let mut engine = Engine::open(dir.path()).unwrap();
    let error = engine.sync(input).err().unwrap();
    assert_eq!(error.code, ErrorCode::LocalDegraded);
}

#[test]
fn call_entrypoint_roundtrip() {
    let mock = MockDav::start(MockConfig::default());
    let dir = tempfile::tempdir().unwrap();
    let dir_text = dir.path().to_string_lossy().to_string();
    let configure = call(
        "configure",
        &json!({
            "dataDir": dir_text,
            "baseUrl": mock.url(),
            "username": USER,
            "allowHttp": true
        })
        .to_string(),
    );
    let configure: Value = serde_json::from_str(&configure).unwrap();
    assert_eq!(configure["ok"], true);

    let tested = call(
        "test",
        &json!({
            "dataDir": dir_text,
            "remote": {
                "baseUrl": mock.url(),
                "username": USER,
                "password": PASSWORD,
                "allowHttp": true
            }
        })
        .to_string(),
    );
    let tested: Value = serde_json::from_str(&tested).unwrap();
    assert_eq!(tested["ok"], true, "{tested}");
    assert_eq!(tested["data"]["status"], "ok");
    assert_eq!(tested["data"]["remoteExists"], false);

    let sync = call(
        "sync",
        &json!({
            "dataDir": dir_text,
            "remote": {"password": PASSWORD},
            "passphrase": PASS,
            "device": {"id": "aaaaaaaa", "name": "测试设备"},
            "mode": "init",
            "sections": {"sources": section_sources(&[("a", "A")])}
        })
        .to_string(),
    );
    let sync: Value = serde_json::from_str(&sync).unwrap();
    assert_eq!(sync["ok"], true, "{sync}");
    let package_id = sync["data"]["packageId"].as_str().unwrap();
    assert_eq!(sync["data"]["status"], "initialized");

    let commit = call(
        "commit",
        &json!({"dataDir": dir_text, "packageId": package_id}).to_string(),
    );
    let commit: Value = serde_json::from_str(&commit).unwrap();
    assert_eq!(commit["ok"], true);

    let status = call("status", &json!({"dataDir": dir_text}).to_string());
    let status: Value = serde_json::from_str(&status).unwrap();
    assert_eq!(status["ok"], true);
    assert_eq!(status["data"]["pendingApply"], false);

    let again = call(
        "sync",
        &json!({
            "dataDir": dir_text,
            "remote": {"password": PASSWORD},
            "passphrase": PASS,
            "device": {"id": "aaaaaaaa"},
            "mode": "merge",
            "sections": {"sources": section_sources(&[("a", "A")])}
        })
        .to_string(),
    );
    let again: Value = serde_json::from_str(&again).unwrap();
    assert_eq!(again["data"]["status"], "noChanges");
}


#[test]
fn wrong_sync_passphrase_never_writes() {
    let mock = MockDav::start(MockConfig::default());
    let dir = tempfile::tempdir().unwrap();
    let url = mock.url();
    let mut engine = Engine::open(dir.path()).unwrap();
    let outcome = engine
        .sync(request(&url, "aaaaaaaa", "init", sections_sources(&[("a", "A")])))
        .unwrap();
    engine.commit(&outcome.package_id).unwrap();
    let before = mock.request_count();

    let mut other = Engine::open(tempfile::tempdir().unwrap().path()).unwrap();
    let mut bad = request(&url, "bbbbbbbb", "pull", BTreeMap::new());
    bad.passphrase = Zeroizing::new("definitely wrong".to_owned());
    let error = other.sync(bad).err().unwrap();
    assert_eq!(error.code, ErrorCode::WrongPassphrase);
    assert!(!error.message.contains("definitely wrong"));
    // 只读取了 manifest，没有写请求。
    let writes = mock.requests()[before..]
        .iter()
        .filter(|request| request.starts_with("PUT ") || request.starts_with("DELETE "))
        .count();
    assert_eq!(writes, 0);
}

#[test]
fn error_messages_do_not_leak_credentials_or_query() {
    let error = SyncError::new(ErrorCode::Unreachable, "网络请求失败");
    let text = format!("{error}");
    assert!(!text.contains(PASSWORD));
    assert!(!text.contains("Authorization"));
    let redacted = http::redacted_target("https://用户:口令@dav.example.com:8443/dav?token=secret");
    assert!(!redacted.contains("用户"));
    assert!(!redacted.contains("口令"));
    assert!(!redacted.contains("token"));
    assert_eq!(redacted, "https://dav.example.com:8443");
}

#[test]
fn remote_input_debug_does_not_leak_password() {
    // 输入侧脱敏契约：RemoteInput 派生 Debug，但 password 字段是 zeroize
    // 包装类型，其 Debug 只输出 non-exhaustive 形式，明文永不进日志。
    // 注意 PASSWORD 常量是单字符 "p"，对任何输出都会误报，这里改用长而
    // 独特的明文做断言。
    let secret = "z9-trace-me-not-42";
    let input = RemoteInput {
        base_url: "https://dav.example.com/dav".to_owned(),
        username: USER.to_owned(),
        password: Zeroizing::new(secret.to_owned()),
        allow_http: true,
        allow_self_signed: false,
    };
    let text = format!("{input:?}");
    assert!(!text.contains(secret), "Debug 输出不得含明文 password：{text}");
    // 非敏感字段仍在，排障不受影响。
    assert!(text.contains("dav.example.com"), "Debug 应保留非敏感字段：{text}");
}

#[test]
fn error_json_exposes_retryable_flag() {
    // 限流：retryable=true 且带 retryAfterMs，调用方可按提示退避重试。
    let limited: Value =
        serde_json::from_str(&error_json(SyncError::rate_limited("太快了", 250))).unwrap();
    assert_eq!(limited["ok"], false);
    assert_eq!(limited["code"], "RATE_LIMITED");
    assert_eq!(limited["retryable"], true);
    assert_eq!(limited["retryAfterMs"], 250);
    // 鉴权失败：retryable=false（重试不会变好，需人工介入）。
    let denied: Value = serde_json::from_str(
        &error_json(SyncError::new(ErrorCode::AuthFailed, "denied").non_retryable()),
    )
    .unwrap();
    assert_eq!(denied["retryable"], false);
}

#[test]
fn single_flight_returns_busy() {
    let mock = MockDav::start(MockConfig { timeout_once: true, ..Default::default() });
    let dir = tempfile::tempdir().unwrap();
    let dir_text = dir.path().to_string_lossy().to_string();
    let _ = call(
        "configure",
        &json!({"dataDir": dir_text, "baseUrl": mock.url(), "username": USER, "allowHttp": true})
            .to_string(),
    );
    let payload = json!({
        "dataDir": dir_text,
        "remote": {"password": PASSWORD},
        "passphrase": PASS,
        "device": {"id": "aaaaaaaa"},
        "mode": "init",
        "sections": {"sources": section_sources(&[("a", "A")])}
    })
    .to_string();
    let first_payload = payload.clone();
    let second_payload = payload;
    let first = thread::spawn(move || call("sync", &first_payload));
    thread::sleep(Duration::from_millis(80));
    let second = thread::spawn(move || call("sync", &second_payload));
    let first: Value = serde_json::from_str(&first.join().unwrap()).unwrap();
    let second: Value = serde_json::from_str(&second.join().unwrap()).unwrap();
    let busy = first["code"] == "SYNC_BUSY" || second["code"] == "SYNC_BUSY";
    assert!(busy, "first={first} second={second}");
}

#[test]
fn defaults_fixture_is_canonical() {
    let defaults: Value =
        serde_json::from_str(include_str!("../../tests/fixtures/sync/defaults.json")).unwrap();
    let sections = defaults["sections"].as_object().unwrap();
    assert_eq!(sections["playback"]["data"]["pageSize"], 60);
    assert_eq!(sections["playback"]["data"]["resumePlayback"], true);
    assert_eq!(sections["playback"]["data"]["prefetchNextEpisode"], true);
    assert_eq!(sections["playback"]["data"]["libraryShuffle"], false);
    assert_eq!(sections["danmaku"]["data"]["areaPercent"], 50);
    assert_eq!(sections["danmaku"]["data"]["fontScalePercent"], 100);
    assert_eq!(sections["danmaku"]["data"]["speedPercent"], 100);
    assert_eq!(sections["subtitles"]["data"]["style"]["outlineSize"], 1.65);
    assert_eq!(sections["appearance"]["data"]["mode"], "system");
    // 序列化再解析必须逐字节稳定（键排序由 serde_json 的 BTreeMap 保证）。
    let first = serde_json::to_vec(&defaults).unwrap();
    let reopened: Value = serde_json::from_slice(&first).unwrap();
    assert_eq!(first, serde_json::to_vec(&reopened).unwrap());
}


#[test]
fn tombstone_does_not_bump_rev_on_every_sync() {
    let mock = MockDav::start(MockConfig::default());
    let dir = tempfile::tempdir().unwrap();
    let url = mock.url();
    let mut engine = Engine::open(dir.path()).unwrap();
    let first = engine
        .sync(request(
            &url,
            "aaaaaaaa",
            "init",
            sections_sources(&[("a", "A"), ("b", "B")]),
        ))
        .unwrap();
    engine.commit(&first.package_id).unwrap();
    let deleted = engine
        .sync(request(&url, "aaaaaaaa", "merge", sections_sources(&[("a", "A")])))
        .unwrap();
    engine.commit(&deleted.package_id).unwrap();

    // 同样的本机配置再同步一次：墓碑在包内、但不算「本机内容变化」。
    let again = engine
        .sync(request(&url, "aaaaaaaa", "merge", sections_sources(&[("a", "A")])))
        .unwrap();
    assert_eq!(again.status, "noChanges");

    let dir_c = tempfile::tempdir().unwrap();
    let package = pull_package(&url, dir_c.path());
    let items = package["sections"]["sources"]["items"].as_array().unwrap();
    assert!(items
        .iter()
        .any(|item| item["id"] == "b" && item["deleted"].as_bool().unwrap_or(false)));
    assert_eq!(source_names(&package), vec!["A"]);
}


#[test]
fn missing_blob_is_remote_corrupt() {
    let mock = MockDav::start(MockConfig::default());
    let dir = tempfile::tempdir().unwrap();
    let url = mock.url();
    let mut engine = Engine::open(dir.path()).unwrap();
    let outcome = engine
        .sync(request(&url, "aaaaaaaa", "init", sections_sources(&[("a", "A")])))
        .unwrap();
    engine.commit(&outcome.package_id).unwrap();
    let manifest = Manifest::from_json(&mock.file("/dav/sync/v1/manifest.json").unwrap()).unwrap();
    mock.remove_file(&format!("/dav/sync/v1/{}", manifest.blob));

    let mut other = Engine::open(tempfile::tempdir().unwrap().path()).unwrap();
    let error = other
        .sync(request(&url, "bbbbbbbb", "pull", BTreeMap::new()))
        .err()
        .unwrap();
    assert_eq!(error.code, ErrorCode::RemoteCorrupt);
}

#[test]
fn corrupt_manifest_is_remote_corrupt() {
    let mock = MockDav::start(MockConfig::default());
    let dir = tempfile::tempdir().unwrap();
    let url = mock.url();
    let mut engine = Engine::open(dir.path()).unwrap();
    let outcome = engine
        .sync(request(&url, "aaaaaaaa", "init", sections_sources(&[("a", "A")])))
        .unwrap();
    engine.commit(&outcome.package_id).unwrap();
    mock.set_file("/dav/sync/v1/manifest.json", b"{not json".to_vec());
    let mut other = Engine::open(tempfile::tempdir().unwrap().path()).unwrap();
    let error = other
        .sync(request(&url, "bbbbbbbb", "pull", BTreeMap::new()))
        .err()
        .unwrap();
    assert_eq!(error.code, ErrorCode::RemoteCorrupt);
}

#[test]
fn unreachable_server_is_unreachable() {
    let dir = tempfile::tempdir().unwrap();
    let mut engine = Engine::open(dir.path()).unwrap();
    // 绑一个端口再立刻释放，得到一个大概率无人监听的地址。
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    drop(listener);
    let url = format!("http://{addr}/dav");
    let error = engine
        .sync(request(&url, "aaaaaaaa", "init", BTreeMap::new()))
        .err()
        .unwrap();
    assert_eq!(error.code, ErrorCode::Unreachable);
}


#[test]
fn remote_clock_ahead_is_only_a_warning() {
    let mock = MockDav::start(MockConfig::default());
    let dir_a = tempfile::tempdir().unwrap();
    let dir_b = tempfile::tempdir().unwrap();
    let url = mock.url();
    let future = state::now_ms() + 25 * 60 * 60 * 1000;
    let mut init = request(&url, "aaaaaaaa", "init", sections_sources(&[("a", "A")]));
    init.clocks = BTreeMap::from([("sources".to_owned(), Rev::new(future, 0, "aaaaaaaa"))]);
    let mut engine_a = Engine::open(dir_a.path()).unwrap();
    let outcome = engine_a.sync(init).unwrap();
    engine_a.commit(&outcome.package_id).unwrap();

    let mut engine_b = Engine::open(dir_b.path()).unwrap();
    let outcome = engine_b
        .sync(request(&url, "bbbbbbbb", "merge", BTreeMap::new()))
        .unwrap();
    assert!(outcome
        .warnings
        .iter()
        .any(|warning| warning.starts_with("remoteClockAhead:sources")));
    assert_eq!(source_names(outcome.package.as_ref().unwrap()), vec!["A"]);
}

// —— push 覆盖与 value 分区（PR 评审修复回归） ——

#[test]
fn push_overwrite_does_not_resurrect_on_other_devices() {
    let mock = MockDav::start(MockConfig::default());
    let url = mock.url();
    let dir_d = tempfile::tempdir().unwrap();
    let dir_push = tempfile::tempdir().unwrap();

    // 设备 D 用源 A 初始化并提交。
    let mut engine_d = Engine::open(dir_d.path()).unwrap();
    let init = engine_d
        .sync(request(&url, "dddddddd", "init", sections_sources(&[("a", "A")])))
        .unwrap();
    engine_d.commit(&init.package_id).unwrap();

    // 另一台设备显式覆盖 push：本机只剩源 B。
    let mut engine_push = Engine::open(dir_push.path()).unwrap();
    let pushed = engine_push
        .sync(request(&url, "pppppppp", "push", sections_sources(&[("b", "B")])))
        .unwrap();
    assert_eq!(pushed.status, "pushed");
    engine_push.commit(&pushed.package_id).unwrap();

    // 仍持有 A 的设备 D 再同步：A 必须以墓碑形式压过旧副本，不能被复活。
    let outcome = engine_d
        .sync(request(&url, "dddddddd", "merge", sections_sources(&[("a", "A")])))
        .unwrap();
    // 远端已经带着覆盖产生的墓碑：D 必须收到「A 已删除」的可应用包
    //（远端变化不能因为本机没改就被 noChanges 跳过），合并后与远端一致。
    assert_eq!(outcome.status, "merged");
    assert!(outcome.pending);
    let applied = outcome.package.as_ref().unwrap();
    let items = applied["sections"]["sources"]["items"].as_array().unwrap();
    assert!(items
        .iter()
        .any(|item| item["id"] == "a" && item["deleted"].as_bool().unwrap_or(false)));
    engine_d.commit(&outcome.package_id).unwrap();

    let dir_c = tempfile::tempdir().unwrap();
    let package = pull_package(&url, dir_c.path());
    assert_eq!(source_names(&package), vec!["B"], "被覆盖的源 A 被设备 D 复活了");
    // A 仍以墓碑形式留在包里：删除还能继续向其它设备传播。
    let items = package["sections"]["sources"]["items"].as_array().unwrap();
    assert!(items
        .iter()
        .any(|item| item["id"] == "a" && item["deleted"].as_bool().unwrap_or(false)));
}

#[test]
fn value_section_steady_state_reports_no_conflict() {
    let mock = MockDav::start(MockConfig::default());
    let dir = tempfile::tempdir().unwrap();
    let url = mock.url();
    let mut engine = Engine::open(dir.path()).unwrap();
    let init = engine
        .sync(request(&url, "aaaaaaaa", "init", sections_value(json!({"mode": "system"}))))
        .unwrap();
    engine.commit(&init.package_id).unwrap();

    // 无变化再同步：本机与远端持同一份已提交包，rev 并列且载荷相同——
    // 这是稳态，不是冲突。
    let again = engine
        .sync(request(&url, "aaaaaaaa", "merge", sections_value(json!({"mode": "system"}))))
        .unwrap();
    assert_eq!(again.status, "noChanges");
    assert!(
        again.conflicts.is_empty(),
        "稳态误报冲突: {:?}",
        again.conflicts
    );
}

#[test]
fn value_both_changed_with_equal_rev_reports_one_conflict() {
    let mock = MockDav::start(MockConfig::default());
    let url = mock.url();
    let dir_a = tempfile::tempdir().unwrap();
    let dir_b = tempfile::tempdir().unwrap();
    // 固定未来时钟：next_rev 始终走计数器递增路径，rev 可精确构造。
    // 两台设备用同一个设备 id，模拟评审指出的 id 碰撞——这是 rev 并列的唯一途径。
    let clock = Rev::new(state::now_ms() + 3_600_000, 0, "aaaaaaaa");

    let mut engine_a = Engine::open(dir_a.path()).unwrap();
    let mut init = request(&url, "aaaaaaaa", "init", sections_value(json!({"mode": "system"})));
    init.clocks = BTreeMap::from([("appearance".to_owned(), clock.clone())]);
    let initialized = engine_a.sync(init).unwrap();
    engine_a.commit(&initialized.package_id).unwrap();

    // 设备 B（id 碰撞）先拉取同一份包并提交，形成共同基线。
    let mut engine_b = Engine::open(dir_b.path()).unwrap();
    let mut pulled = request(&url, "aaaaaaaa", "merge", sections_value(json!({"mode": "system"})));
    pulled.clocks = BTreeMap::from([("appearance".to_owned(), clock.clone())]);
    let pulled = engine_b.sync(pulled).unwrap();
    engine_b.commit(&pulled.package_id).unwrap();

    // A 先改并推上远端：rev 推到 (T, 2)。
    let mut changed_a = request(&url, "aaaaaaaa", "merge", sections_value(json!({"mode": "light"})));
    changed_a.clocks = BTreeMap::from([("appearance".to_owned(), clock.clone())]);
    let outcome_a = engine_a.sync(changed_a).unwrap();
    engine_a.commit(&outcome_a.package_id).unwrap();

    // B 在基线之后也改：双方 rev 都从基线推进且恰好并列、载荷不同。
    // 冲突必须恰好上报一条（both_changed 与并列分支不得重复）。
    let mut changed_b = request(&url, "aaaaaaaa", "merge", sections_value(json!({"mode": "dark"})));
    changed_b.clocks = BTreeMap::from([("appearance".to_owned(), clock.clone())]);
    let outcome = engine_b.sync(changed_b).unwrap();
    assert_eq!(
        outcome.conflicts,
        vec!["appearance".to_owned()],
        "双方同改且 rev 并列时冲突应恰好一条"
    );
}

#[test]
fn value_without_baseline_warns_instead_of_silent_lww() {
    let mock = MockDav::start(MockConfig::default());
    let url = mock.url();
    let dir_a = tempfile::tempdir().unwrap();
    let dir_b = tempfile::tempdir().unwrap();
    let clock = Rev::new(state::now_ms() + 3_600_000, 0, "aaaaaaaa");

    let mut engine_a = Engine::open(dir_a.path()).unwrap();
    let mut init = request(&url, "aaaaaaaa", "init", sections_value(json!({"mode": "system"})));
    init.clocks = BTreeMap::from([("appearance".to_owned(), clock.clone())]);
    let initialized = engine_a.sync(init).unwrap();
    engine_a.commit(&initialized.package_id).unwrap();

    let mut engine_b = Engine::open(dir_b.path()).unwrap();
    let mut pulled = request(&url, "bbbbbbbb", "merge", sections_value(json!({"mode": "system"})));
    pulled.clocks = BTreeMap::from([("appearance".to_owned(), clock.clone())]);
    let pulled = engine_b.sync(pulled).unwrap();
    engine_b.commit(&pulled.package_id).unwrap();

    // 基线包被清理（模拟 last.dvpkg 丢失/损坏/从未 commit）。
    // 状态文件布局是 `<data_dir>/sync/`。
    std::fs::remove_file(dir_b.path().join("sync").join(state::LAST_PACKAGE_FILE)).unwrap();

    // 双方载荷不同、又没有基线：败方修改会被静默丢弃，至少要有 warning。
    let mut changed = request(&url, "bbbbbbbb", "merge", sections_value(json!({"mode": "dark"})));
    changed.clocks = BTreeMap::from([("appearance".to_owned(), clock.clone())]);
    let outcome = engine_b.sync(changed).unwrap();
    assert!(
        outcome.warnings.iter().any(|warning| warning == "baselineMissing:appearance"),
        "基线缺失时双方同改必须给出信号: {:?}",
        outcome.warnings
    );
    // 设计取舍不变：没有服务端权威版本，仍然 LWW，不产生冲突。
    assert!(outcome.conflicts.is_empty());
}

// —— fixtures ——

#[test]
fn fixtures_merge_preserves_unknown_fields_and_sections() {
    let unknown: Value =
        serde_json::from_str(include_str!("../../tests/fixtures/sync/unknown-fields.json")).unwrap();
    let remote = unknown["sections"]
        .as_object()
        .unwrap()
        .iter()
        .map(|(name, value)| (name.clone(), Section::from_json(value)))
        .collect::<BTreeMap<_, _>>();
    let output = merge::merge(MergeInput {
        local: &BTreeMap::new(),
        remote: &remote,
        last: None,
        supported_keys: &BTreeMap::new(),
        prefer_remote_values: false,
        now_ms: 1765330002000,
    });
    let sources = &output.sections["sources"];
    let item = &sources.items["A1B2C3D4-0000-4000-8000-000000000001"];
    let data = item.data.as_ref().unwrap();
    assert_eq!(data["lineNames"]["https://emby.example.com:8920"], "主线路");
    assert_eq!(data["futureKey"]["nested"], json!([1, 2, 3]));
    let covers = &output.sections["libraryCovers"];
    let cover = &covers.items["A1B2C3D4-0000-4000-8000-000000000001"];
    assert_eq!(cover.data.as_ref().unwrap()["style"], "cinemaGallery");
    assert!(output.sections.contains_key("futureSection"));

    // 走一次真实加密/解密，未知字段仍然原样回来。
    let mut sections = BTreeMap::new();
    sections.insert("sources".to_owned(), sources.to_json());
    sections.insert("libraryCovers".to_owned(), covers.to_json());
    let mut package = PlainPackage::new(1, Writer::default(), 1, sections);
    package.seal().unwrap();
    let params = KdfParams::new([4u8; 16]);
    let keys = crypto::derive_keys(&params, PASS).unwrap();
    let plain = package.to_json().unwrap();
    let (nonce, ciphertext) = crypto::encrypt(&keys, &header_aad(1), &plain).unwrap();
    let envelope = encode_envelope(1, &nonce, &ciphertext);
    let decoded = decode_envelope(&envelope).unwrap();
    let decrypted = crypto::decrypt(
        &keys,
        &header_aad(decoded.epoch),
        &decoded.nonce,
        decoded.ciphertext,
    )
    .unwrap();
    let reopened = PlainPackage::from_json(&decrypted).unwrap();
    assert_eq!(reopened.sections["sources"]["items"][0]["data"]["lineNames"]
        ["https://emby.example.com:8920"], "主线路");
}

#[test]
fn fixtures_conflict_is_deterministic() {
    let a: Value =
        serde_json::from_str(include_str!("../../tests/fixtures/sync/conflict-a.json")).unwrap();
    let b: Value =
        serde_json::from_str(include_str!("../../tests/fixtures/sync/conflict-b.json")).unwrap();
    let local = BTreeMap::from([("sources".to_owned(), Section::from_json(&a["sections"]["sources"]))]);
    let remote = BTreeMap::from([("sources".to_owned(), Section::from_json(&b["sections"]["sources"]))]);
    let supported = BTreeMap::new();
    let first = merge::merge(MergeInput {
        local: &local,
        remote: &remote,
        last: None,
        supported_keys: &supported,
        prefer_remote_values: false,
        now_ms: 1765330003000,
    });
    let second = merge::merge(MergeInput {
        local: &remote,
        remote: &local,
        last: None,
        supported_keys: &supported,
        prefer_remote_values: false,
        now_ms: 1765330003000,
    });
    assert_eq!(
        first.sections["sources"].items.values().next().unwrap().data,
        second.sections["sources"].items.values().next().unwrap().data
    );
    assert_eq!(
        first.sections["sources"].items.values().next().unwrap().data.as_ref().unwrap()["name"],
        "客厅 Emby（B）"
    );
}

#[test]
fn selective_sections_preserve_unchecked_remote() {
    let mock = MockDav::start(MockConfig::default());
    let dir_a = tempfile::tempdir().unwrap();
    let dir_b = tempfile::tempdir().unwrap();
    let url = mock.url();

    let mut both = sections_sources(&[("a", "A")]);
    both.insert(
        "appearance".to_owned(),
        section_value(json!({"mode": "dark", "accent": "blue"})),
    );
    let mut engine = Engine::open(dir_a.path()).unwrap();
    let outcome = engine.sync(request(&url, "aaaaaaaa", "init", both)).unwrap();
    engine.commit(&outcome.package_id).unwrap();

    // 只勾来源：本机也改了 appearance，但不能上传/应用它。
    let mut partial = sections_sources(&[("a", "A2")]);
    partial.insert(
        "appearance".to_owned(),
        section_value(json!({"mode": "light", "accent": "red"})),
    );
    let mut merge_request = request(&url, "aaaaaaaa", "merge", partial);
    merge_request.enabled_sections = vec!["sources".to_owned()];
    let mut engine = Engine::open(dir_a.path()).unwrap();
    let outcome = engine.sync(merge_request).unwrap();
    assert_eq!(outcome.changed, vec!["sources".to_owned()]);
    assert!(!outcome.applied.contains(&"appearance".to_owned()));
    let package = outcome.package.as_ref().unwrap();
    assert_eq!(source_names(package), vec!["A2"]);
    // 未勾选的 appearance 保留远端值，本机的 light/red 没有上传。
    assert_eq!(package["sections"]["appearance"]["data"]["mode"], "dark");
    engine.commit(&outcome.package_id).unwrap();

    // 拉取端同样只应用勾选项。
    let mut pull = request(&url, "bbbbbbbb", "pull", BTreeMap::new());
    pull.enabled_sections = vec!["sources".to_owned()];
    let mut engine_b = Engine::open(dir_b.path()).unwrap();
    let pulled = engine_b.sync(pull).unwrap();
    assert_eq!(pulled.applied, vec!["sources".to_owned()]);
    assert_eq!(source_names(pulled.package.as_ref().unwrap()), vec!["A2"]);
}
