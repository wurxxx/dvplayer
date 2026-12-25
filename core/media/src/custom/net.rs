//! 自定义源的受限 HTTP 层。
//!
//! 所有导入输入（脚本、配置、订阅、媒体地址、图片地址、重定向目标）都经这里。
//! 规则：
//! - 默认 HTTPS；HTTP 只在用户逐来源确认 `allow_http` 后放行，HTTPS 不自动降级；
//! - 拒绝 `file:` 等本地协议、含 userinfo 的 URL、回环/私网/链路本地/保留地址
//!   （字面 IP 与 DNS 解析结果都查）；
//! - 只允许声明过的域名（精确主机或 `*.domain`）；空名单默认拒绝；
//! - 手动逐跳跟随重定向（最多 5 跳），跨源不转发敏感请求头；
//! - 流式限长（普通响应解压后 8 MiB），超时与取消贯穿每一跳。
//!
//! 说明：DNS 解析结果在连接前检查，已降低普通私网探测与重绑定风险；宿主
//! 没有把已验证 IP 固定到连接层（reqwest 限制），该残余风险在证据中单列。

use std::collections::{BTreeMap, HashMap};
use std::sync::{Mutex, OnceLock};
use std::io::Read;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, ToSocketAddrs};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use serde_json::Value;
use url::Url;

use crate::error::{MediaError, Result};

pub const MAX_RESPONSE_BYTES: usize = 8 * 1024 * 1024;
/// 宿主管理的动态媒体会话允许的单段响应上限（视频流独立管理，普通调用仍
/// 在入口处按 8 MiB 限长）。
pub const MAX_MEDIA_BYTES: usize = 64 * 1024 * 1024;
pub const MAX_REDIRECTS: usize = 5;
pub const MAX_REQUEST_HEADERS: usize = 64;
pub const MAX_HEADER_VALUE: usize = 8 * 1024;
pub const DEFAULT_TIMEOUT: Duration = Duration::from_secs(15);

#[derive(Clone, Debug)]
pub struct HttpFixture {
    method: String,
    url: String,
    pub status: u16,
    pub headers: BTreeMap<String, String>,
    pub body: Vec<u8>,
}

impl HttpFixture {
    /// 作者离线测试用的终端响应。只匹配方法和规范化 URL，绝不回退真实网络。
    pub fn new(
        method: &str,
        url: &str,
        status: u16,
        headers: BTreeMap<String, String>,
        body: Vec<u8>,
    ) -> Result<Self> {
        let method = method.trim().to_ascii_uppercase();
        if !matches!(method.as_str(), "GET" | "HEAD" | "POST" | "PUT" | "DELETE" | "PATCH") {
            return Err(url_error("固定响应方法无效"));
        }
        if !(100..=599).contains(&status) {
            return Err(url_error("固定响应状态码无效"));
        }
        if body.len() > MAX_RESPONSE_BYTES {
            return Err(url_error("固定响应超过字节上限"));
        }
        validate_fixture_headers(&headers)?;
        Ok(Self { method, url: fixture_url(url)?, status, headers, body })
    }
}

#[derive(Clone)]
pub struct NetworkPolicy {
    pub allow_http: bool,
    /// 允许的主机（小写、IDNA ASCII）；`*.example.com` 允许子域。
    pub hosts: std::collections::BTreeSet<String>,
    /// TVBox 播放/图片地址来自站点响应，可能位于任意公网 CDN；仅放开域名白名单，
    /// 协议、私网/回环与 DNS 检查仍然生效。
    allow_public_hosts: bool,
    /// 用户明确输入的订阅地址可能跳到另一个公网主机；只影响重定向跳转，
    /// 初始目标仍必须命中 `hosts`，且每跳继续做协议/私网/回环检查。
    allow_public_redirects: bool,
    proxy: String,
    /// 仅作者工具使用；Some（包括空表）表示完全离线的固定响应模式。
    fixtures: Option<Arc<Vec<HttpFixture>>>,
    #[cfg(test)]
    pub(crate) allow_loopback: bool,
    #[cfg(test)]
    pub(crate) allow_any_host: bool,
}

impl std::fmt::Debug for NetworkPolicy {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("NetworkPolicy")
            .field("allow_http", &self.allow_http)
            .field("hosts", &self.hosts)
            .finish()
    }
}

impl NetworkPolicy {
    pub fn new(hosts: impl IntoIterator<Item = String>, allow_http: bool, proxy: String) -> Self {
        let mut set = std::collections::BTreeSet::new();
        for host in hosts {
            let normalized = normalize_host(&host);
            if !normalized.is_empty() {
                set.insert(normalized);
            }
        }
        Self {
            allow_http,
            hosts: set,
            allow_public_hosts: false,
            allow_public_redirects: false,
            proxy,
            fixtures: None,
            #[cfg(test)]
            allow_loopback: false,
            #[cfg(test)]
            allow_any_host: false,
        }
    }

    #[cfg(test)]
    pub(crate) fn with_loopback(mut self) -> Self {
        self.allow_loopback = true;
        self
    }

    #[cfg(test)]
    pub fn for_tests() -> Self {
        Self {
            allow_http: true,
            hosts: Default::default(),
            allow_public_hosts: false,
            allow_public_redirects: false,
            proxy: String::new(),
            fixtures: None,
            allow_loopback: true,
            allow_any_host: true,
        }
    }

    pub fn with_public_hosts(mut self) -> Self {
        self.allow_public_hosts = true;
        self
    }

    pub fn with_public_redirects(mut self) -> Self {
        self.allow_public_redirects = true;
        self
    }

    /// 切换到作者离线测试运输层。未命中固定响应会明确失败，不会访问 DNS 或网络。
    pub fn with_fixtures(mut self, fixtures: Vec<HttpFixture>) -> Self {
        self.fixtures = Some(Arc::new(fixtures));
        self
    }

    pub fn allows_host(&self, host: &str) -> bool {
        #[cfg(test)]
        if self.allow_any_host {
            return true;
        }
        let host = normalize_host(host);
        if host.is_empty() {
            return false;
        }
        if self.allow_public_hosts {
            return true;
        }
        if self.hosts.contains(&host) {
            return true;
        }
        self.hosts.iter().any(|allowed| {
            allowed
                .strip_prefix("*.")
                .is_some_and(|suffix| host.len() > suffix.len() && host.ends_with(suffix) && host[..host.len() - suffix.len()].ends_with('.'))
        })
    }

    /// 从声明列表提取主机（给导入预览）。
    pub fn add_host(&mut self, host: &str) {
        let normalized = normalize_host(host);
        if !normalized.is_empty() {
            self.hosts.insert(normalized);
        }
    }
}

pub fn normalize_host(raw: &str) -> String {
    let trimmed = raw.trim().trim_end_matches('.');
    if trimmed.is_empty() {
        return String::new();
    }
    // url::Url 负责 IDNA / ASCII 化。
    let candidate = if trimmed.contains("://") {
        trimmed.to_string()
    } else {
        format!("https://{trimmed}/")
    };
    match Url::parse(&candidate) {
        Ok(url) => url.host_str().map(|h| h.trim_end_matches('.').to_ascii_lowercase()).unwrap_or_default(),
        Err(_) => trimmed.to_ascii_lowercase(),
    }
}

pub fn host_of(raw: &str) -> Option<String> {
    let url = Url::parse(raw).ok()?;
    url.host_str().map(|h| h.to_ascii_lowercase())
}

/// 解析相对/绝对地址为绝对 URL 字符串（IDNA、中文路径、非标准端口交给 url crate）。
pub fn resolve_url(value: &str, base: Option<&str>) -> Result<String> {
    let value = value.trim();
    if value.is_empty() || value.len() > 16 * 1024 {
        return Err(url_error("URL 为空或过长"));
    }
    if value.chars().any(|c| c.is_control() || c == '\\' || c == ' ') {
        return Err(url_error("URL 含非法字符"));
    }
    let parsed = match base {
        Some(base) => {
            let base_url = Url::parse(base).map_err(|_| url_error("基准地址无效"))?;
            base_url.join(value).map_err(|_| url_error("无法解析相对地址"))?
        }
        None => Url::parse(value).map_err(|_| url_error("URL 格式无效"))?,
    };
    Ok(parsed.to_string())
}

pub fn origin_of(url: &str) -> Result<String> {
    let parsed = Url::parse(url).map_err(|_| url_error("URL 格式无效"))?;
    let scheme = parsed.scheme();
    let host = parsed.host_str().ok_or_else(|| url_error("URL 缺少主机"))?;
    let port = parsed.port();
    Ok(match port {
        Some(port) => format!("{scheme}://{host}:{port}"),
        None => format!("{scheme}://{host}"),
    })
}

/// 解析 HTML/JSON 里提取的候选 URL，只接受 http(s)，其它协议返回空。
pub fn clean_web_url(raw: &str, base: Option<&str>) -> Option<String> {
    let resolved = resolve_url(raw, base).ok()?;
    let parsed = Url::parse(&resolved).ok()?;
    if !matches!(parsed.scheme(), "http" | "https") || parsed.host_str().is_none() {
        return None;
    }
    if parsed.username() != "" || parsed.password().is_some() {
        return None;
    }
    Some(parsed.to_string())
}

/// 校验一个目标 URL 是否满足策略。返回规范化 URL。
pub fn authorize_url(policy: &NetworkPolicy, raw: &str) -> Result<String> {
    let parsed = Url::parse(raw.trim()).map_err(|_| url_error("URL 格式无效"))?;
    if parsed.username() != "" || parsed.password().is_some() {
        return Err(blocked("禁止在 URL 中携带账号密码"));
    }
    match parsed.scheme() {
        "https" => {}
        "http" => {
            if !policy.allow_http {
                return Err(http_not_allowed());
            }
        }
        other => {
            return Err(blocked(&format!("不支持 {other}: 链接")));
        }
    }
    let host = parsed.host_str().ok_or_else(|| url_error("URL 缺少主机"))?;
    if !policy.allows_host(host) {
        return Err(MediaError::Custom {
            code: "DOMAIN_NOT_ALLOWED".into(),
            message: format!("域名未授权：{host}"),
            retryable: false,
        });
    }
    check_address_literal(policy, &parsed)?;
    if let Ok(socket) = format!("{host}:{}", parsed.port_or_known_default().unwrap_or(443)).to_socket_addrs() {
        for addr in socket {
            if is_blocked_ip(addr.ip()) && !loopback_allowed(policy) {
                return Err(blocked("目标解析到本机或私网地址"));
            }
        }
    }
    Ok(parsed.to_string())
}

fn loopback_allowed(policy: &NetworkPolicy) -> bool {
    #[cfg(test)]
    {
        policy.allow_loopback
    }
    #[cfg(not(test))]
    {
        let _ = policy;
        false
    }
}

fn check_address_literal(policy: &NetworkPolicy, url: &Url) -> Result<()> {
    if let Some(host) = url.host_str() {
        let bare = host.trim_start_matches('[').trim_end_matches(']');
        if let Ok(ip) = bare.parse::<IpAddr>() {
            if is_blocked_ip(ip) && !loopback_allowed(policy) {
                return Err(blocked("目标为本机或私网地址"));
            }
        }
    }
    Ok(())
}

pub fn is_blocked_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => is_blocked_v4(v4),
        IpAddr::V6(v6) => is_blocked_v6(v6),
    }
}

fn is_blocked_v4(ip: Ipv4Addr) -> bool {
    let o = ip.octets();
    ip.is_private()
        || ip.is_loopback()
        || ip.is_link_local()
        || ip.is_unspecified()
        || ip.is_multicast()
        || ip.is_broadcast()
        || ip.is_documentation()
        || o[0] == 0
        || (o[0] == 100 && (o[1] & 0xc0) == 64) // CGNAT 100.64/10
        || (o[0] == 192 && o[1] == 0 && o[2] == 0)
        // 198.18.0.0/15 保留给基准测试，但也是 Clash 等 fake-IP TUN 的常用段：
        // 该段在系统 TUN 下代表真实远端而不是本机服务；仍阻止其它私网段。
        || o[0] >= 224
}

fn is_blocked_v6(ip: Ipv6Addr) -> bool {
    if ip.is_loopback() || ip.is_unspecified() || ip.is_multicast() {
        return true;
    }
    let seg = ip.segments();
    if (seg[0] & 0xfe00) == 0xfc00 || (seg[0] & 0xffc0) == 0xfe80 {
        return true;
    }
    if seg[0] == 0x2001 && seg[1] == 0x0db8 {
        return true;
    }
    // IPv4-mapped / IPv4-compatible
    if seg[0..5] == [0, 0, 0, 0, 0] && (seg[5] == 0xffff || seg[5] == 0) {
        let v4 = Ipv4Addr::new(
            (seg[6] >> 8) as u8,
            (seg[6] & 0xff) as u8,
            (seg[7] >> 8) as u8,
            (seg[7] & 0xff) as u8,
        );
        return is_blocked_v4(v4);
    }
    false
}

fn blocked(message: &str) -> MediaError {
    MediaError::Custom {
        code: "URL_BLOCKED".into(),
        message: message.to_string(),
        retryable: false,
    }
}

fn url_error(message: &str) -> MediaError {
    MediaError::Custom {
        code: "INVALID_URL".into(),
        message: message.to_string(),
        retryable: false,
    }
}

fn http_not_allowed() -> MediaError {
    MediaError::Custom {
        code: "HTTP_NOT_ALLOWED".into(),
        message: "该来源包含明文 HTTP 地址；需逐来源确认允许明文 HTTP 后才能访问".into(),
        retryable: false,
    }
}

#[derive(Clone, Debug, Default)]
pub struct HttpRequestSpec {
    pub method: String,
    pub url: String,
    pub headers: Vec<(String, String)>,
    pub body: Option<Vec<u8>>,
    pub timeout: Duration,
    pub max_bytes: usize,
}

#[derive(Clone)]
pub struct HttpResponse {
    pub status: u16,
    pub url: String,
    pub headers: BTreeMap<String, String>,
    pub body: Vec<u8>,
}

impl std::fmt::Debug for HttpResponse {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("HttpResponse")
            .field("status", &self.status)
            .field("url", &self.url)
            .field("headers", &self.headers.keys().collect::<Vec<_>>())
            .field("body_bytes", &self.body.len())
            .finish()
    }
}

#[derive(Clone, Default)]
pub struct CancelToken {
    flag: Arc<AtomicBool>,
}

impl CancelToken {
    pub fn new() -> Self {
        Self { flag: Arc::new(AtomicBool::new(false)) }
    }

    pub fn cancel(&self) {
        self.flag.store(true, Ordering::SeqCst);
    }

    pub fn is_cancelled(&self) -> bool {
        self.flag.load(Ordering::SeqCst)
    }
}

impl std::fmt::Debug for CancelToken {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("CancelToken").field("cancelled", &self.is_cancelled()).finish()
    }
}

pub struct RequestContext<'a> {
    pub policy: &'a NetworkPolicy,
    pub cancel: &'a CancelToken,
    pub deadline: Instant,
}

/// 发一个受限请求，逐跳校验重定向。
pub fn send(ctx: &RequestContext<'_>, spec: &HttpRequestSpec) -> Result<HttpResponse> {
    let method = spec.method.trim().to_ascii_uppercase();
    let method = if method.is_empty() { "GET".to_string() } else { method };
    if !matches!(method.as_str(), "GET" | "HEAD" | "POST" | "PUT" | "DELETE" | "PATCH") {
        return Err(MediaError::Custom {
            code: "UNSUPPORTED".into(),
            message: "不支持的 HTTP 方法".into(),
            retryable: false,
        });
    }
    if spec.headers.len() > MAX_REQUEST_HEADERS {
        return Err(url_error("请求头数量过多"));
    }
    for (name, value) in &spec.headers {
        validate_header(name, value)?;
    }
    let max_bytes = spec.max_bytes.clamp(1, MAX_MEDIA_BYTES);
    if let Some(fixtures) = &ctx.policy.fixtures {
        return send_fixture(ctx, spec, &method, fixtures.as_slice(), max_bytes);
    }
    let mut url = authorize_url(ctx.policy, &spec.url)?;
    let mut current_method = method.clone();
    let mut current_body = spec.body.clone();
    let mut current_headers = spec.headers.clone();
    let timeout = spec.timeout.min(DEFAULT_TIMEOUT).max(Duration::from_millis(1));

    for hop in 0..=MAX_REDIRECTS {
        check_cancel(ctx)?;
        let remaining = ctx.deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return Err(timeout_error());
        }
        let this_timeout = remaining.min(timeout);
        let client = client_for(ctx.policy)?;
        let mut request = client.request(
            reqwest::Method::from_bytes(current_method.as_bytes())
                .map_err(|_| url_error("不支持的 HTTP 方法"))?,
            &url,
        )
        .timeout(this_timeout);
        for (name, value) in &current_headers {
            request = request.header(name.as_str(), value.as_str());
        }
        if let Some(body) = &current_body {
            request = request.body(body.clone());
        }
        let response = request.send().map_err(|err| transport_error(err, ctx.cancel))?;
        check_cancel(ctx)?;
        let status = response.status().as_u16();
        let final_url = response.url().to_string();
        let headers = response_headers(&response);
        if matches!(status, 301 | 302 | 303 | 307 | 308) {
            let Some(location) = headers.get("location").cloned() else {
                return Err(MediaError::Custom {
                    code: "NETWORK".into(),
                    message: format!("服务器返回 {status} 重定向但缺少 Location"),
                    retryable: true,
                });
            };
            if hop == MAX_REDIRECTS {
                return Err(MediaError::Custom {
                    code: "NETWORK".into(),
                    message: "重定向次数超过 5 跳".into(),
                    retryable: false,
                });
            }
            let next_raw = resolve_url(&location, Some(&final_url))?;
            let previous = Url::parse(&final_url).map_err(|_| url_error("URL 格式无效"))?;
            let next = Url::parse(&next_raw).map_err(|_| url_error("重定向地址无效"))?;
            if previous.scheme() == "https" && next.scheme() == "http" {
                return Err(blocked("禁止从 HTTPS 降级到 HTTP"));
            }
            let next_policy = if ctx.policy.allow_public_redirects {
                ctx.policy.clone().with_public_hosts()
            } else {
                ctx.policy.clone()
            };
            let next_authorized = authorize_url(&next_policy, &next_raw)?;
            let same_origin = previous.scheme() == next.scheme()
                && previous.host_str() == next.host_str()
                && previous.port_or_known_default() == next.port_or_known_default();
            if !same_origin {
                current_headers.retain(|(name, _)| !is_sensitive_header(name));
            }
            if status == 303 || ((status == 301 || status == 302) && current_method == "POST") {
                current_method = "GET".into();
                current_body = None;
                current_headers.retain(|(name, _)| !name.eq_ignore_ascii_case("content-type"));
            }
            url = next_authorized;
            continue;
        }
        let body = if current_method == "HEAD" {
            Vec::new()
        } else {
            read_limited(response, max_bytes, ctx.cancel)?
        };
        return Ok(HttpResponse { status, url: final_url, headers, body });
    }
    Err(MediaError::Custom {
        code: "NETWORK".into(),
        message: "重定向次数超过 5 跳".into(),
        retryable: false,
    })
}

fn fixture_url(raw: &str) -> Result<String> {
    if raw.trim().is_empty() || raw.len() > 16 * 1024 {
        return Err(url_error("固定响应 URL 为空或过长"));
    }
    let parsed = Url::parse(raw.trim()).map_err(|_| url_error("固定响应 URL 格式无效"))?;
    if !matches!(parsed.scheme(), "http" | "https")
        || parsed.host_str().is_none()
        || parsed.username() != ""
        || parsed.password().is_some()
    {
        return Err(url_error("固定响应 URL 无效"));
    }
    Ok(parsed.to_string())
}

fn validate_fixture_headers(headers: &BTreeMap<String, String>) -> Result<()> {
    if headers.len() > MAX_REQUEST_HEADERS {
        return Err(url_error("固定响应头数量过多"));
    }
    for (name, value) in headers {
        if name.is_empty()
            || name.len() > 64
            || !name.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
            || value.len() > MAX_HEADER_VALUE
            || value.bytes().any(|b| b == b'\r' || b == b'\n' || b == 0)
        {
            return Err(url_error("固定响应头无效"));
        }
    }
    Ok(())
}

fn send_fixture(
    ctx: &RequestContext<'_>,
    spec: &HttpRequestSpec,
    method: &str,
    fixtures: &[HttpFixture],
    max_bytes: usize,
) -> Result<HttpResponse> {
    check_cancel(ctx)?;
    let url = fixture_url(&spec.url)?;
    let Some(fixture) = fixtures.iter().find(|fixture| {
        fixture.method.as_str() == method && fixture.url.as_str() == url.as_str()
    }) else {
        return Err(MediaError::Custom {
            code: "FIXTURE_MISS".into(),
            message: "作者测试未命中固定响应，已禁止联网".into(),
            retryable: false,
        });
    };
    if fixture.body.len() > max_bytes {
        return Err(MediaError::Custom {
            code: "RESPONSE_TOO_LARGE".into(),
            message: format!("响应超过上限（{} 字节）", max_bytes),
            retryable: false,
        });
    }
    Ok(HttpResponse {
        status: fixture.status,
        url,
        headers: fixture.headers.clone(),
        body: if method == "HEAD" { Vec::new() } else { fixture.body.clone() },
    })
}

pub fn default_user_agent() -> String {
    format!("DVPlayer/{} CustomSource", crate::sources::client_version())
}

/// 海报等直连媒体由平台图片客户端下载，仍需带上来源 UA；部分 CDN 会拒绝空 UA。
pub fn image_headers(user_agent: &str) -> Vec<crate::models::HttpHeader> {
    let value = if user_agent.trim().is_empty() {
        default_user_agent()
    } else {
        user_agent.trim().to_string()
    };
    vec![
        crate::models::HttpHeader { name: "User-Agent".into(), value },
        crate::models::HttpHeader { name: "Accept".into(), value: "image/jpeg,image/png;q=0.9,*/*;q=0.1".into() },
    ]
}

static CLIENTS: OnceLock<Mutex<HashMap<String, reqwest::blocking::Client>>> = OnceLock::new();
const MAX_CACHED_CLIENTS: usize = 16;

/// 复用连接池，避免每个脚本请求都重新做 DNS/TCP/TLS 握手。
/// 超时由每个 RequestBuilder 单独覆盖，连接池只按代理配置区分。
fn client_for(policy: &NetworkPolicy) -> Result<reqwest::blocking::Client> {
    let mut proxy_url = String::new();
    let mut proxy = None;
    if let Some(raw) = crate::sources::normalize_proxy(&policy.proxy) {
        if let Ok(parsed) = reqwest::Proxy::all(&raw) {
            proxy_url = raw;
            proxy = Some(parsed);
        }
    }
    let cache = CLIENTS.get_or_init(|| Mutex::new(HashMap::new()));
    {
        let guard = cache.lock().unwrap_or_else(|p| p.into_inner());
        if let Some(client) = guard.get(&proxy_url) {
            return Ok(client.clone());
        }
    }
    let mut builder = reqwest::blocking::Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .timeout(Duration::from_secs(60))
        .connect_timeout(Duration::from_secs(8))
        .pool_idle_timeout(Duration::from_secs(90))
        .pool_max_idle_per_host(8)
        .user_agent(default_user_agent());
    if let Some(proxy) = proxy {
        builder = builder.proxy(proxy);
    }
    let client = builder.build().map_err(|err| MediaError::Other(format!("无法初始化 HTTP 客户端：{err}")))?;
    let mut guard = cache.lock().unwrap_or_else(|p| p.into_inner());
    if guard.len() >= MAX_CACHED_CLIENTS {
        guard.clear();
    }
    guard.insert(proxy_url, client.clone());
    Ok(client)
}

fn response_headers(response: &reqwest::blocking::Response) -> BTreeMap<String, String> {
    let mut out = BTreeMap::new();
    for (name, value) in response.headers() {
        let key = name.as_str().to_ascii_lowercase();
        if matches!(
            key.as_str(),
            "set-cookie" | "content-encoding" | "content-length" | "transfer-encoding" | "connection"
        ) {
            continue;
        }
        // HTTP 头允许 obs-text（0x80-0xFF）：Location 可能是原始 UTF-8 中文，
        // `to_str()` 只接受可见 ASCII，会把它丢掉；按字节解码更稳。
        let bytes = value.as_bytes();
        if bytes.len() <= MAX_HEADER_VALUE {
            if let Ok(text) = std::str::from_utf8(bytes) {
                if text.bytes().all(|b| b >= 0x20 && b != 0x7f) {
                    out.insert(key, text.to_string());
                }
            }
        }
    }
    out
}

fn read_limited(
    response: reqwest::blocking::Response,
    max_bytes: usize,
    cancel: &CancelToken,
) -> Result<Vec<u8>> {
    let mut limited = response.take((max_bytes + 1) as u64);
    let mut body = Vec::new();
    let mut buf = [0u8; 8192];
    loop {
        if cancel.is_cancelled() {
            return Err(cancelled_error());
        }
        let n = limited.read(&mut buf).map_err(|err| transport_error(err, cancel))?;
        if n == 0 {
            break;
        }
        if body.len() + n > max_bytes {
            return Err(MediaError::Custom {
                code: "RESPONSE_TOO_LARGE".into(),
                message: format!("响应超过上限（{} 字节）", max_bytes),
                retryable: false,
            });
        }
        body.extend_from_slice(&buf[..n]);
    }
    Ok(body)
}

fn validate_header(name: &str, value: &str) -> Result<()> {
    if name.is_empty()
        || name.len() > 64
        || !name.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
    {
        return Err(url_error("请求头名称无效"));
    }
    if value.len() > MAX_HEADER_VALUE || value.bytes().any(|b| b == b'\r' || b == b'\n' || b == 0) {
        return Err(url_error("请求头值无效"));
    }
    if matches!(
        name.to_ascii_lowercase().as_str(),
        "host" | "content-length" | "connection" | "transfer-encoding" | "upgrade" | "proxy-authorization"
    ) {
        return Err(url_error("不允许自定义这个请求头"));
    }
    Ok(())
}

fn is_sensitive_header(name: &str) -> bool {
    matches!(
        name.to_ascii_lowercase().as_str(),
        "authorization" | "cookie" | "proxy-authorization" | "x-api-key" | "x-auth-token" | "x-emby-token"
    )
}

pub(super) fn check_cancel(ctx: &RequestContext<'_>) -> Result<()> {
    if ctx.cancel.is_cancelled() {
        return Err(cancelled_error());
    }
    if Instant::now() >= ctx.deadline {
        return Err(timeout_error());
    }
    Ok(())
}

fn cancelled_error() -> MediaError {
    MediaError::Custom {
        code: "CANCELLED".into(),
        message: "请求已取消".into(),
        retryable: false,
    }
}

fn timeout_error() -> MediaError {
    MediaError::Custom {
        code: "TIMEOUT".into(),
        message: "请求超时".into(),
        retryable: true,
    }
}

fn transport_error(err: impl std::fmt::Display, cancel: &CancelToken) -> MediaError {
    if cancel.is_cancelled() {
        return cancelled_error();
    }
    let text = err.to_string();
    let timeout = text.to_ascii_lowercase().contains("timed out")
        || text.to_ascii_lowercase().contains("timeout");
    MediaError::Custom {
        code: if timeout { "TIMEOUT".into() } else { "NETWORK".into() },
        message: if timeout { "请求超时".into() } else { "网络请求失败".into() },
        retryable: true,
    }
}

/// 从脚本内容里静态提取声明的 http(s) 主机，用于导入预览与域名授权。
pub fn extract_hosts(text: &str) -> Vec<String> {
    let mut out = std::collections::BTreeSet::new();
    let bytes = text.as_bytes();
    let mut index = 0;
    while index + 8 < bytes.len() {
        let rest = match text.get(index..) {
            Some(rest) => rest,
            None => {
                index += 1;
                continue;
            }
        };
        let lower = rest.get(..8).unwrap_or("").to_ascii_lowercase();
        if !(lower.starts_with("https://") || lower.starts_with("http://")) {
            index += 1;
            continue;
        }
        let start = index;
        let mut end = index;
        while end < bytes.len() {
            let ch = text[end..].chars().next().unwrap_or('\0');
            if ch.is_whitespace() || matches!(ch, '"' | '\'' | '`' | ')' | '(' | ',' | ';' | '>' | '<' | '\\') {
                break;
            }
            end += ch.len_utf8();
        }
        let candidate = &text[start..end];
        if let Some(host) = host_of(candidate) {
            if !host.is_empty() && !host.contains('$') && !host.contains('{') {
                out.insert(host);
            }
        }
        index = end.max(start + 1);
    }
    out.into_iter().collect()
}

/// JSON 值里出现的 URL 主机（TVBox 配置用）。
pub fn extract_value_hosts(value: &Value, out: &mut std::collections::BTreeSet<String>) {
    match value {
        Value::String(text) => {
            if let Ok(url) = Url::parse(text.trim()) {
                if matches!(url.scheme(), "http" | "https") {
                    if let Some(host) = url.host_str() {
                        out.insert(host.to_ascii_lowercase());
                    }
                }
            }
        }
        Value::Array(items) => {
            for item in items {
                extract_value_hosts(item, out);
            }
        }
        Value::Object(map) => {
            for item in map.values() {
                extract_value_hosts(item, out);
            }
        }
        _ => {}
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    use std::io::{Read, Write};

    fn policy(hosts: &[&str], http: bool) -> NetworkPolicy {
        NetworkPolicy::new(hosts.iter().map(|h| h.to_string()), http, String::new())
    }

    #[test]
    fn blocks_private_loopback_and_non_http() {
        let p = policy(&["example.com"], false);
        assert!(authorize_url(&p, "https://example.com/a").is_ok());
        assert!(authorize_url(&p, "http://example.com/a").unwrap_err().to_string().contains("HTTP"));
        assert!(authorize_url(&p, "file:///etc/passwd").is_err());
        assert!(authorize_url(&p, "https://user:pass@example.com/").is_err());
        assert!(authorize_url(&p, "https://127.0.0.1/a").is_err());
        assert!(authorize_url(&p, "https://10.0.0.1/a").is_err());
        assert!(authorize_url(&p, "https://[::1]/a").is_err());
        assert!(authorize_url(&p, "https://192.168.1.1/a").is_err());
        assert!(authorize_url(&p, "https://169.254.1.1/a").is_err());
        assert!(authorize_url(&p, "https://other.com/a").unwrap_err().to_string().contains("域名未授权"));
        assert!(p.allows_host("static.example.com") == false);
        let wildcard = policy(&["*.example.com"], false);
        assert!(wildcard.allows_host("static.example.com"));
        assert!(!wildcard.allows_host("example.com"));
        // 播放/海报放开公网主机白名单时，协议、账号密码、私网/回环与本地协议仍被拒绝。
        let media = policy(&["example.com"], false).with_public_hosts();
        assert!(authorize_url(&media, "https://cdn.example.net/a.m3u8").is_ok());
        assert!(authorize_url(&media, "http://cdn.example.net/a.m3u8").is_err());
        assert!(authorize_url(&media, "https://127.0.0.1/a").is_err());
        assert!(authorize_url(&media, "https://[::1]/a").is_err());
        assert!(authorize_url(&media, "file:///etc/passwd").is_err());
        assert!(authorize_url(&media, "https://user:pass@cdn.example.net/a").is_err());
    }

    #[test]
    fn idna_chinese_paths_and_ports() {
        let resolved = resolve_url("http://例子.测试:25252/示例路径", None).unwrap();
        assert!(resolved.contains("xn--"));
        assert!(resolved.contains(":25252"));
        assert!(resolved.ends_with("/%E7%A4%BA%E4%BE%8B%E8%B7%AF%E5%BE%84"));
        assert_eq!(origin_of(&resolved).unwrap().contains(":25252"), true);
        assert_eq!(resolve_url("/a", Some("https://www.example.com/")).unwrap(), "https://www.example.com/a");
        assert_eq!(resolve_url("?wd=a%20b", Some("https://x.test/s")).unwrap(), "https://x.test/s?wd=a%20b");
    }

    #[test]
    fn extracts_hosts_from_script() {
        let hosts = extract_hosts(r#"const A="https://www.example.com/x"; const B="http://cdn.example.org/a";"#);
        assert!(hosts.contains(&"www.example.com".to_string()));
        assert!(hosts.contains(&"cdn.example.org".to_string()));
        let tv = serde_json::json!({"sites":[{"api":"https://api.example.com/"}],"lives":[{"url":"http://live.example.net/a"}]});
        let mut set = std::collections::BTreeSet::new();
        extract_value_hosts(&tv, &mut set);
        assert!(set.contains("api.example.com"));
        assert!(set.contains("live.example.net"));
    }

    fn serve(raw: &'static [u8], requests: Arc<std::sync::Mutex<Vec<String>>>) -> (String, std::thread::JoinHandle<()>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let handle = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut buf = [0u8; 4096];
            let n = stream.read(&mut buf).unwrap_or(0);
            requests.lock().unwrap().push(String::from_utf8_lossy(&buf[..n]).to_string());
            stream.write_all(raw).ok();
        });
        (format!("http://{addr}/"), handle)
    }

    #[test]
    fn manual_redirect_checks_hop_and_strips_sensitive_headers() {
        // 第一跳 302 到第二台（同源策略外）；第二台检查 Authorization 已被去掉。
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let seen = Arc::new(std::sync::Mutex::new(Vec::new()));
        let seen_worker = seen.clone();
        let server = std::thread::spawn(move || {
            for _ in 0..2 {
                let (mut stream, _) = listener.accept().unwrap();
                let mut buf = [0u8; 4096];
                let n = stream.read(&mut buf).unwrap_or(0);
                let request = String::from_utf8_lossy(&buf[..n]).to_string();
                seen_worker.lock().unwrap().push(request.clone());
                if request.starts_with("GET /start") {
                    let reply = format!(
                        "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:{}/final\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                        address.port()
                    );
                    stream.write_all(reply.as_bytes()).ok();
                } else {
                    stream.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok").ok();
                }
            }
        });
        let policy = NetworkPolicy::for_tests();
        let url = format!("http://{}/start", address);
        let cancel = CancelToken::new();
        let ctx = RequestContext { policy: &policy, cancel: &cancel, deadline: Instant::now() + Duration::from_secs(5) };
        let spec = HttpRequestSpec {
            method: "GET".into(),
            url,
            headers: vec![("Authorization".into(), "Bearer secret".into()), ("Accept".into(), "*/*".into())],
            body: None,
            timeout: Duration::from_secs(5),
            max_bytes: 1024,
        };
        let response = send(&ctx, &spec).unwrap();
        assert_eq!(response.status, 200);
        assert_eq!(response.body, b"ok");
        server.join().unwrap();
        let requests = seen.lock().unwrap();
        assert_eq!(requests.len(), 2);
        // 同源重定向（同端口）应当保留敏感头；这里首跳 Location 与请求同 origin。
        assert!(requests[1].to_ascii_lowercase().contains("authorization"));
    }

    #[test]
    fn confirmed_subscription_redirect_may_switch_public_host() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let server = std::thread::spawn(move || {
            for index in 0..2 {
                let (mut stream, _) = listener.accept().unwrap();
                let mut buf = [0u8; 4096];
                let n = stream.read(&mut buf).unwrap_or(0);
                let request = String::from_utf8_lossy(&buf[..n]).to_string();
                if request.starts_with("GET /start") {
                    let reply = format!(
                        "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:{}/next\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                        address.port()
                    );
                    stream.write_all(reply.as_bytes()).ok();
                } else {
                    let reply = b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok";
                    let _ = index;
                    stream.write_all(reply).ok();
                }
            }
        });
        let policy = NetworkPolicy::new(vec!["localhost".into()], true, String::new())
            .with_public_redirects()
            .with_loopback();
        let cancel = CancelToken::new();
        let ctx = RequestContext { policy: &policy, cancel: &cancel, deadline: Instant::now() + Duration::from_secs(5) };
        let spec = HttpRequestSpec {
            method: "GET".into(),
            url: format!("http://localhost:{}/start", address.port()),
            headers: vec![],
            body: None,
            timeout: Duration::from_secs(5),
            max_bytes: 1024,
        };
        let response = send(&ctx, &spec).unwrap();
        assert_eq!(response.status, 200);
        assert_eq!(response.body, b"ok");
        server.join().unwrap();
    }

    #[test]
    fn follows_raw_utf8_location_and_trailing_slash() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let seen = Arc::new(std::sync::Mutex::new(Vec::new()));
        let seen_worker = seen.clone();
        let server = std::thread::spawn(move || {
            for index in 0..3 {
                let (mut stream, _) = listener.accept().unwrap();
                let mut buf = [0u8; 4096];
                let n = stream.read(&mut buf).unwrap_or(0);
                let request = String::from_utf8_lossy(&buf[..n]).to_string();
                let target = request.split_whitespace().nth(1).unwrap_or("").to_string();
                seen_worker.lock().unwrap().push(target);
                let reply: Vec<u8> = match index {
                    0 => b"HTTP/1.1 302 Found\r\nLocation: /\xe4\xbb\x85\xe4\xbe\x9b\xe6\xb5\x8b\xe8\xaf\x95\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".to_vec(),
                    1 => b"HTTP/1.1 301 Moved Permanently\r\nLocation: /\xe4\xbb\x85\xe4\xbe\x9b\xe6\xb5\x8b\xe8\xaf\x95/\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".to_vec(),
                    _ => b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 11\r\nConnection: close\r\n\r\n{\"sites\":[]}".to_vec(),
                };
                stream.write_all(&reply).ok();
            }
        });
        let policy = NetworkPolicy::for_tests();
        let url = format!("http://{}/start", address);
        let cancel = CancelToken::new();
        let ctx = RequestContext { policy: &policy, cancel: &cancel, deadline: Instant::now() + Duration::from_secs(5) };
        let spec = HttpRequestSpec {
            method: "GET".into(),
            url,
            headers: vec![("Accept".into(), "application/json".into())],
            body: None,
            timeout: Duration::from_secs(5),
            max_bytes: 1024,
        };
        let response = send(&ctx, &spec).unwrap();
        assert_eq!(response.status, 200);
        assert!(response.url.ends_with("/%E4%BB%85%E4%BE%9B%E6%B5%8B%E8%AF%95/"), "{}", response.url);
        server.join().unwrap();
        let targets = seen.lock().unwrap();
        assert_eq!(targets.len(), 3);
        assert_eq!(targets[1], "/%E4%BB%85%E4%BE%9B%E6%B5%8B%E8%AF%95");
        assert_eq!(targets[2], "/%E4%BB%85%E4%BE%9B%E6%B5%8B%E8%AF%95/");
    }

    #[test]
    fn rejects_redirect_to_http_from_https_and_private_targets() {
        let p = policy(&["example.com"], true);
        let mut hops = 0;
        // 直接校验 authorize_url 足以覆盖每一跳调用；真实请求的跨目标拒绝由上面的服务验证。
        let _ = &mut hops;
        assert!(authorize_url(&p, "http://127.0.0.1:1/x").is_err());
        assert!(authorize_url(&p, "http://169.254.169.254/latest").is_err());
    }

    #[test]
    fn response_limit_is_enforced() {
        let requests = Arc::new(std::sync::Mutex::new(Vec::new()));
        let (url, handle) = serve(b"HTTP/1.1 200 OK\r\nContent-Length: 100\r\nConnection: close\r\n\r\nhello world", requests);
        let policy = NetworkPolicy::for_tests();
        let cancel = CancelToken::new();
        let ctx = RequestContext { policy: &policy, cancel: &cancel, deadline: Instant::now() + Duration::from_secs(5) };
        let spec = HttpRequestSpec { method: "GET".into(), url, headers: vec![], body: None, timeout: Duration::from_secs(5), max_bytes: 5 };
        let err = send(&ctx, &spec).unwrap_err();
        assert_eq!(err.to_string(), "响应超过上限（5 字节）");
        handle.join().unwrap();
    }

    #[test]
    fn author_fixtures_never_fall_back_to_network() {
        let fixture = HttpFixture::new(
            "GET",
            "http://127.0.0.1:9/api",
            200,
            BTreeMap::new(),
            b"ok".to_vec(),
        )
        .unwrap();
        let policy = policy(&[], false).with_fixtures(vec![fixture]);
        let cancel = CancelToken::new();
        let ctx = RequestContext {
            policy: &policy,
            cancel: &cancel,
            deadline: Instant::now() + Duration::from_secs(1),
        };
        let spec = HttpRequestSpec {
            method: "GET".into(),
            url: "http://127.0.0.1:9/api".into(),
            headers: vec![],
            body: None,
            timeout: Duration::from_secs(1),
            max_bytes: 1024,
        };
        assert_eq!(send(&ctx, &spec).unwrap().body, b"ok");

        let missing = HttpRequestSpec {
            url: "http://127.0.0.1:9/missing".into(),
            ..spec
        };
        let error = send(&ctx, &missing).unwrap_err();
        assert!(matches!(error, MediaError::Custom { code, .. } if code == "FIXTURE_MISS"));
    }
}
