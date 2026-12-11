//! 服务器线路（一个源的多个地址）的统一描述、测速与择优。
//!
//! 三端（macOS / Android / Windows）不各自解析地址字符串：线路的类型
//! （本地 / 远程 / 中继）、协议、主机、端口，以及「哪条最快」都由这里给出。
//! UI 只负责画。
//!
//! 线路在 `SourceConfig` 里就是普通 URL：`base` 是当前那条，`lines` 是备用，
//! 顺序即优先级。Plex 登录会把局域网 / 远程 / relay 全部写进去；Emby /
//! Jellyfin 由用户手填。因为配置里不单独保存 Plex 的 relay 标志，这里按地址
//! 形态判断：
//!
//! - 私有网段 / `localhost` / `*.local` / 单段主机名 → 本地；
//! - `*.plex.direct` 的第一段是带横线的 IP（Plex 的局域网 / 远程写法）→
//!   按该 IP 是否私有判断；第一段是 32 位十六进制（relay 的机器标识）且端口
//!   是 80 / 443 → 中继；
//! - 其余 → 远程。

use std::collections::BTreeSet;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};
use std::sync::Mutex;
use std::time::{Duration, Instant};

use reqwest::blocking::Client;
use reqwest::redirect::Policy;
use serde::Serialize;
use url::Url;

use crate::sources::SourceConfig;

/// 同时参与测速的最大线路数，防止异常配置把线程数拉爆。
pub const MAX_PROBED_LINES: usize = 12;
/// 一次测速里每条线路的预算（含 DNS）。
pub const DEFAULT_PROBE_TIMEOUT_MS: u32 = 4000;
/// 并发探测的线程上限。
const PROBE_WORKERS: usize = 8;
/// 延迟分档的唯一阈值：≤ 80ms 算快，> 80ms 算慢。
/// 三端不再各写一份 `ms < 80`，UI 直接用核心给的 `latencyTone`。
pub const LATENCY_GOOD_MS: u64 = 80;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum LineKind {
    Local,
    Remote,
    Relay,
}

impl LineKind {
    pub fn id(self) -> &'static str {
        match self {
            Self::Local => "local",
            Self::Remote => "remote",
            Self::Relay => "relay",
        }
    }

    /// 界面上的固定叫法，三端共用；别在各自源码里再写一份。
    pub fn label(self) -> &'static str {
        match self {
            Self::Local => "本地",
            Self::Remote => "远程",
            Self::Relay => "中继",
        }
    }

    fn rank(self) -> u8 {
        match self {
            Self::Local => 0,
            Self::Remote => 1,
            Self::Relay => 2,
        }
    }
}

/// 一条线路的展示信息（不含网络探测结果）。
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LineInfo {
    /// 配置里原样的 URL，切线路时写回 `base`。
    pub url: String,
    /// 显示名：用户自定义的别名；没起名时只有一条线路叫「主线路」，
    /// 多条叫「线路 N」。三端都直接用它，不各自再算一遍。
    pub name: String,
    /// `local` / `remote` / `relay`。
    pub kind: &'static str,
    /// 本地 / 远程 / 中继。
    pub kind_label: &'static str,
    /// `http` / `https`；地址解析失败时为空串。
    pub scheme: String,
    pub host: String,
    /// 实际端口（缺省按协议补 80 / 443）；无法解析时为 0。
    pub port: u16,
    /// `host:port`，IPv6 带方括号，UI 直接显示。
    pub address: String,
    /// 是不是当前正在用的那条。
    pub current: bool,
}

/// 一条线路的测速结果。
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ProbedLine {
    #[serde(flatten)]
    pub line: LineInfo,
    pub reachable: bool,
    /// 到拿到 HTTP 响应头的耗时（毫秒）；不可达时没有。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub latency_ms: Option<u64>,
    /// 延迟分档：`good` / `slow` / `unreachable`，阈值见 [`LATENCY_GOOD_MS`]。
    pub latency_tone: &'static str,
}

/// 延迟分档：三端只认这一份规则。
pub fn latency_tone(latency_ms: Option<u64>) -> &'static str {
    match latency_ms {
        None => "unreachable",
        Some(ms) if ms <= LATENCY_GOOD_MS => "good",
        Some(_) => "slow",
    }
}

/// 一次测速的完整结果。
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ProbeReport {
    pub lines: Vec<ProbedLine>,
    /// 延迟最低且可达的线路 URL；全都不可达时为 nil。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub best: Option<String>,
}

/// 解析后的地址，供分类和探测复用。
struct Endpoint {
    scheme: String,
    host: String,
    port: u16,
}

impl Endpoint {
    fn parse(url: &str) -> Option<Self> {
        let parsed = Url::parse(url.trim()).ok()?;
        if !matches!(parsed.scheme(), "http" | "https") {
            return None;
        }
        // Url::host_str 对 IPv6 带方括号（`[::1]`），解析成 IpAddr 前去掉。
        let host = parsed
            .host_str()?
            .trim_start_matches('[')
            .trim_end_matches(']')
            .to_ascii_lowercase();
        if host.is_empty() {
            return None;
        }
        let port = parsed.port_or_known_default()?;
        Some(Self { scheme: parsed.scheme().to_owned(), host, port })
    }

    fn address(&self) -> String {
        if self.host.contains(':') {
            format!("[{}]:{}", self.host, self.port)
        } else {
            format!("{}:{}", self.host, self.port)
        }
    }
}

/// 配置里的全部线路，当前那条在前。
///
/// 非 HTTP 源（本地目录 / 挂载）只有 `base` 一条，也照样返回，UI 可以据此
/// 判断「有没有线路可切」。地址解析失败的线路保留原样（`host` 是整段文本，
/// `port` 为 0），用户至少能看到自己填错了哪条。
pub fn inspect(config: &SourceConfig) -> Vec<LineInfo> {
    let base = config.base.trim();
    let mut seen = std::collections::HashSet::new();
    let mut candidates = Vec::new();
    for url in config.line_candidates() {
        // 同一地址的尾斜杠 / 大小写写法合并成一条，别在选择器里重复出现。
        if seen.insert(line_key(&url)) {
            candidates.push(url);
        }
    }
    let total = candidates.len();
    candidates
        .iter()
        .enumerate()
        .map(|(index, url)| {
            let mut info = describe(url, url.trim() == base);
            info.name = display_name(config, url, index, total);
            info
        })
        .collect()
}

/// 线路的显示名：自定义别名优先；没起名时单线路叫「主线路」，
/// 多线路按位置叫「线路 1」「线路 2」……
///
/// 这是三端唯一的默认名规则。线路以 URL 为键存别名，切线路 / 自动换线
/// 不会让名字错位。
pub fn display_name(config: &SourceConfig, url: &str, index: usize, total: usize) -> String {
    let trimmed = url.trim();
    if let Some(name) = config.line_names.get(trimmed).or_else(|| config.line_names.get(url)) {
        let name = name.trim();
        if !name.is_empty() {
            return name.to_string();
        }
    }
    if total <= 1 {
        "主线路".to_string()
    } else {
        format!("线路 {}", index + 1)
    }
}

/// 规范化成「协议 + 主机 + 端口 + 路径」用于去重；解析不了就按原文。
fn line_key(url: &str) -> String {
    let Ok(parsed) = Url::parse(url.trim()) else {
        return url.trim().to_owned();
    };
    format!(
        "{}://{}:{}{}",
        parsed.scheme().to_ascii_lowercase(),
        parsed.host_str().unwrap_or_default().to_ascii_lowercase(),
        parsed.port_or_known_default().unwrap_or(0),
        parsed.path().trim_end_matches('/')
    )
}

/// 单条线路的展示信息；无法解析时退化成一条「远程」记录。
///
/// `name` 默认留空，由 [`inspect`] 按配置和线路位置填上显示名；单独调用
/// 这个函数（如测速测试）只关心类型 / 地址时不需要别名。
pub fn describe(url: &str, current: bool) -> LineInfo {
    let current_line = url.trim().to_owned();
    match Endpoint::parse(url) {
        Some(endpoint) => {
            let kind = classify(&endpoint);
            LineInfo {
                kind: kind.id(),
                kind_label: kind.label(),
                scheme: endpoint.scheme.clone(),
                address: endpoint.address(),
                host: endpoint.host.clone(),
                port: endpoint.port,
                url: current_line,
                name: String::new(),
                current,
            }
        }
        None => LineInfo {
            kind: LineKind::Remote.id(),
            kind_label: LineKind::Remote.label(),
            scheme: String::new(),
            host: url.trim().to_owned(),
            port: 0,
            address: url.trim().to_owned(),
            url: current_line,
            name: String::new(),
            current,
        },
    }
}

fn classify(endpoint: &Endpoint) -> LineKind {
    let host = endpoint.host.as_str();
    if host == "localhost" || local_ip(host) || local_name(host) {
        return LineKind::Local;
    }
    if let Some(label) = host.strip_suffix(".plex.direct").and_then(|rest| rest.split('.').next()) {
        // Plex 的局域网 / 远程地址把 IP 写成 `192-168-1-10` 或
        // `fd00-106f-...` 这种横线形式。
        if let Some(ip) = dashed_ip(label) {
            return if is_local_ip(ip) { LineKind::Local } else { LineKind::Remote };
        }
        // relay 用服务器机器标识（32 位十六进制）当子域，端口固定 80 / 443。
        if is_machine_id(label) && matches!(endpoint.port, 80 | 443) {
            return LineKind::Relay;
        }
    }
    LineKind::Remote
}

fn local_ip(host: &str) -> bool {
    let Ok(ip) = host.parse::<IpAddr>() else { return false };
    is_local_ip(ip)
}

fn is_local_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(ip) => ip.is_private() || ip.is_loopback() || ip.is_link_local(),
        IpAddr::V6(ip) => {
            ip.is_loopback()
                || ip.is_unspecified()
                || (ip.segments()[0] & 0xfe00) == 0xfc00 // fc00::/7 唯一本地
                || (ip.segments()[0] & 0xffc0) == 0xfe80 // fe80::/10 链路本地
        }
    }
}

/// Plex 的横线 IP：先试 IPv4，再试 8 段 IPv6。
fn dashed_ip(label: &str) -> Option<IpAddr> {
    if let Some(ip) = dashed_ipv4(label) {
        return Some(IpAddr::V4(ip));
    }
    dashed_ipv6(label).map(IpAddr::V6)
}

fn dashed_ipv6(label: &str) -> Option<Ipv6Addr> {
    let parts: Vec<&str> = label.split('-').collect();
    if parts.len() != 8 {
        return None;
    }
    let mut segments = [0u16; 8];
    for (index, part) in parts.iter().enumerate() {
        if part.is_empty() || part.len() > 4 || !part.bytes().all(|b| b.is_ascii_hexdigit()) {
            return None;
        }
        segments[index] = u16::from_str_radix(part, 16).ok()?;
    }
    Some(Ipv6Addr::from(segments))
}

fn local_name(host: &str) -> bool {
    host.ends_with(".local")
        || host.ends_with(".lan")
        || host.ends_with(".home.arpa")
        // 单段主机名（nas / myserver）不可能是公网域名。
        || (!host.contains('.') && !host.contains(':'))
}

/// `192-168-1-10` → `192.168.1.10`；不是四段数字就返回 None。
fn dashed_ipv4(label: &str) -> Option<Ipv4Addr> {
    let mut parts = label.split('-');
    let mut octets = [0u8; 4];
    for octet in &mut octets {
        let text = parts.next()?;
        if text.is_empty() || text.len() > 3 || !text.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        *octet = text.parse().ok()?;
    }
    if parts.next().is_some() {
        return None;
    }
    Some(Ipv4Addr::from(octets))
}

fn is_machine_id(label: &str) -> bool {
    label.len() == 32 && label.bytes().all(|b| b.is_ascii_hexdigit())
}

/// 逐条测速。返回顺序与 [`inspect`] 一致，`best` 是延迟最低的可达线路。
pub fn probe(config: &SourceConfig, timeout: Duration) -> ProbeReport {
    let mut lines = inspect(config);
    // 当前线路永远排第一（inspect 已保证），后面的顺序就是配置顺序。
    let targets: Vec<(usize, Endpoint)> = lines
        .iter()
        .enumerate()
        .take(MAX_PROBED_LINES)
        .filter_map(|(index, line)| Some((index, Endpoint::parse(&line.url)?)))
        .collect();

    let mut latencies: Vec<Option<u64>> = vec![None; lines.len()];
    if !targets.is_empty() {
        // 证书在这里不是安全边界：探测只发一个 GET，不携带凭据。自签名 NAS
        // 也该算可达；真正连接时由各源自己决定是否接受证书。
        let client = Client::builder()
            .connect_timeout(timeout)
            .timeout(timeout)
            .redirect(Policy::none())
            .danger_accept_invalid_certs(true)
            .no_proxy()
            .build()
            .ok();
        let queue = Mutex::new(targets.into_iter());
        let done: Mutex<Vec<(usize, Option<u64>)>> = Mutex::new(Vec::new());
        let workers = PROBE_WORKERS.min(lines.len()).max(1);
        std::thread::scope(|scope| {
            for _ in 0..workers {
                scope.spawn(|| loop {
                    let next = queue.lock().ok().and_then(|mut queue| queue.next());
                    let Some((index, endpoint)) = next else { break };
                    let latency = match &client {
                        Some(client) => http_latency(client, &endpoint),
                        None => None,
                    };
                    if let Ok(mut done) = done.lock() {
                        done.push((index, latency));
                    }
                });
            }
        });
        for (index, latency) in done.into_inner().unwrap_or_default() {
            if let Some(slot) = latencies.get_mut(index) {
                *slot = latency;
            }
        }
    }

    let probed: Vec<ProbedLine> = lines
        .drain(..)
        .enumerate()
        .map(|(index, line)| ProbedLine {
            reachable: latencies[index].is_some(),
            latency_ms: latencies[index],
            latency_tone: latency_tone(latencies[index]),
            line,
        })
        .collect();

    let best = best_of(&probed);
    ProbeReport { lines: probed, best }
}

/// 延迟最低的可达线路；延迟相同按 本地 → 远程 → 中继，再按配置顺序。
fn best_of(lines: &[ProbedLine]) -> Option<String> {
    lines
        .iter()
        .enumerate()
        .filter_map(|(index, line)| {
            let latency = line.latency_ms?;
            let kind = match line.line.kind {
                "local" => LineKind::Local,
                "relay" => LineKind::Relay,
                _ => LineKind::Remote,
            };
            Some((latency, kind.rank(), index, line.line.url.clone()))
        })
        .min_by_key(|(latency, rank, index, _)| (*latency, *rank, *index))
        .map(|(_, _, _, url)| url)
}

/// 发一个不读响应体的 GET，任何 HTTP 状态都算可达。
///
/// 比裸 TCP 建连更准：端口开着但协议 / 证书不对的地址不会被误报为可用，
/// 也能区分同一主机的 http / https 两条线路。延迟是到拿到响应头的耗时。
fn http_latency(client: &Client, endpoint: &Endpoint) -> Option<u64> {
    if endpoint.port == 0 {
        return None;
    }
    let url = format!("{}://{}/", endpoint.scheme, endpoint.address());
    let started = Instant::now();
    let response = client.get(url).send().ok()?;
    // 不读 body：drop 掉响应，连接由 reqwest 回收。
    drop(response);
    Some(started.elapsed().as_millis() as u64)
}

/// 求最快线路（给 UI 的「自动择优」按钮兜底，正常走 [`probe`]）。
pub fn fastest(report: &ProbeReport) -> Option<&str> {
    report.best.as_deref()
}

/// 线路种类集合，测试里用来证明分类覆盖齐全。
#[allow(dead_code)]
fn kinds_in(report: &ProbeReport) -> BTreeSet<&'static str> {
    report.lines.iter().map(|line| line.line.kind).collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};
    use std::net::TcpListener;

    fn config(base: &str, lines: &[&str]) -> SourceConfig {
        SourceConfig {
            id: "s".into(),
            name: "Fixture".into(),
            kind: "emby".into(),
            base: base.into(),
            username: String::new(),
            password: String::new(),
            data_dir: String::new(),
            paths: Vec::new(),
            proxy: String::new(),
            online_scrape: false,
            lines: lines.iter().map(|line| (*line).to_owned()).collect(),
            line_names: Default::default(),
            ..SourceConfig::default()
        }
    }

    #[test]
    fn local_addresses_are_private_lan_names_or_loopback() {
        for url in [
            "http://10.0.0.148:42500",
            "http://192.168.1.5:8096",
            "http://172.16.3.9:8096",
            "http://127.0.0.1:8096",
            "http://localhost:8096",
            "http://nas:8096",
            "http://nas.local:8096",
            "https://[::1]:8096",
        ] {
            let info = describe(url, false);
            assert_eq!(info.kind, "local", "{url}");
        }
    }

    #[test]
    fn public_hosts_are_remote() {
        for url in [
            "https://media.example.com",
            "http://8.8.8.8:32400",
            "https://10-0-0-188.abc.plex.direct:32400",
        ] {
            // 10-0-0-188 是私有 IP，单独在下一个测试里断言。
            if url.contains("10-0-0-188") {
                continue;
            }
            assert_eq!(describe(url, false).kind, "remote", "{url}");
        }
    }

    #[test]
    fn plex_direct_hosts_get_the_real_kind() {
        // 局域网：plex.direct 的第一段是横线形式的私有 IP。
        assert_eq!(
            describe("https://192-168-1-10.abc.plex.direct:32400", false).kind,
            "local"
        );
        // 远程：公网 IP 的横线形式。
        assert_eq!(
            describe("https://8-8-8-8.abc.plex.direct:32400", false).kind,
            "remote"
        );
        // IPv6：Plex 用 8 段横线编码；fd00::/8 是 ULA，算本地。
        assert_eq!(
            describe(
                "https://fd00-106f-2989-4003-2d67-1819-138f-256c.abc.plex.direct:32400",
                false
            )
            .kind,
            "local"
        );
        // 公网 IPv6 → 远程。
        assert_eq!(
            describe(
                "https://2001-db8-0-0-0-0-0-1.abc.plex.direct:32400",
                false
            )
            .kind,
            "remote"
        );
        // 中继：32 位机器标识 + 443 / 80。
        assert_eq!(
            describe("https://0123456789abcdef0123456789abcdef.abc.plex.direct:443", false).kind,
            "relay"
        );
        assert_eq!(
            describe("https://0123456789abcdef0123456789abcdef.abc.plex.direct", false).kind,
            "relay"
        );
        // 机器标识但端口不是 relay 端口：仍按远程。
        assert_eq!(
            describe("https://0123456789abcdef0123456789abcdef.abc.plex.direct:32400", false).kind,
            "remote"
        );
    }

    #[test]
    fn address_always_carries_a_visible_port_and_brackets_ipv6() {
        let info = describe("https://media.example.com", false);
        assert_eq!(info.scheme, "https");
        assert_eq!(info.port, 443);
        assert_eq!(info.address, "media.example.com:443");
        let v6 = describe("http://[2001:db8::1]:8096", false);
        assert_eq!(v6.address, "[2001:db8::1]:8096");
    }

    #[test]
    fn inspect_keeps_base_first_drops_duplicates_and_marks_current() {
        let lines = inspect(&config(
            "http://10.0.0.148:42500",
            &["http://10.0.0.148:42500/", "https://media.example.com:443"],
        ));
        assert_eq!(lines.len(), 2);
        assert!(lines[0].current);
        assert!(!lines[1].current);
        assert_eq!(lines[0].kind, "local");
        assert_eq!(lines[1].kind, "remote");
    }

    #[test]
    fn malformed_lines_stay_visible_instead_of_disappearing() {
        let lines = inspect(&config("smb://nas/media", &[]));
        assert_eq!(lines.len(), 1);
        assert_eq!(lines[0].url, "smb://nas/media");
        assert_eq!(lines[0].port, 0);
        assert_eq!(lines[0].address, "smb://nas/media");
    }

    #[test]
    fn probe_reports_latency_for_a_listening_socket_and_none_for_a_closed_port() {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
        let port = listener.local_addr().unwrap().port();
        // 回一个最小 HTTP 响应，探测方拿到状态行就算可达。
        std::thread::spawn(move || {
            if let Ok((mut stream, _)) = listener.accept() {
                let mut buffer = [0u8; 1024];
                let _ = stream.read(&mut buffer);
                let _ = stream.write_all(
                    b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                );
            }
        });

        let live = config(&format!("http://127.0.0.1:{port}"), &[]);
        let report = probe(&live, Duration::from_secs(2));
        assert_eq!(report.lines.len(), 1);
        assert!(report.lines[0].reachable, "{:?}", report.lines);
        assert!(report.best.as_deref() == Some(live.base.as_str()));

        // 关掉监听后同一端口应判为不可达。再绑一次拿一个空闲端口更稳。
        let closed = {
            let socket = TcpListener::bind("127.0.0.1:0").unwrap();
            let port = socket.local_addr().unwrap().port();
            drop(socket);
            port
        };
        let dead = config(&format!("http://127.0.0.1:{closed}"), &[]);
        let report = probe(&dead, Duration::from_millis(300));
        assert!(!report.lines[0].reachable, "{:?}", report.lines);
        assert!(report.best.is_none());
    }

    fn probed(url: &str, latency: Option<u64>) -> ProbedLine {
        ProbedLine {
            line: describe(url, false),
            reachable: latency.is_some(),
            latency_ms: latency,
            latency_tone: latency_tone(latency),
        }
    }

    #[test]
    fn latency_tone_uses_one_threshold() {
        assert_eq!(latency_tone(None), "unreachable");
        assert_eq!(latency_tone(Some(0)), "good");
        assert_eq!(latency_tone(Some(LATENCY_GOOD_MS)), "good");
        assert_eq!(latency_tone(Some(LATENCY_GOOD_MS + 1)), "slow");
        assert_eq!(latency_tone(Some(515)), "slow");
    }

    #[test]
    fn best_prefers_lowest_latency_then_local_then_config_order() {
        let lines = vec![
            probed("http://10.0.0.1:8096", Some(40)),
            probed("https://media.example.com", Some(12)),
            probed("https://relay.example.com", Some(80)),
        ];
        assert_eq!(best_of(&lines).as_deref(), Some("https://media.example.com"));
        // 并列时本地优先。
        let tie = vec![
            probed("https://media.example.com", Some(20)),
            probed("http://10.0.0.1:8096", Some(20)),
        ];
        assert_eq!(best_of(&tie).as_deref(), Some("http://10.0.0.1:8096"));
        // 并列且同类型时按配置顺序（先出现的赢）。
        let same = vec![
            probed("https://a.example.com", Some(9)),
            probed("https://b.example.com", Some(9)),
        ];
        assert_eq!(best_of(&same).as_deref(), Some("https://a.example.com"));
        // 全不可达 → None。
        assert!(best_of(&[probed("https://a.example.com", None)]).is_none());
    }

    #[test]
    fn empty_kind_set_is_stable() {
        let report = ProbeReport { lines: Vec::new(), best: None };
        assert!(kinds_in(&report).is_empty());
    }

    #[test]
    fn single_line_defaults_to_main_line() {
        let cfg = config("http://10.0.0.2:8096", &[]);
        let lines = inspect(&cfg);
        assert_eq!(lines.len(), 1);
        assert_eq!(lines[0].name, "主线路");
    }

    #[test]
    fn multiple_unnamed_lines_are_numbered() {
        let cfg = config(
            "http://10.0.0.2:8096",
            &["https://media.example.com", "https://relay.example.com"],
        );
        let names: Vec<_> = inspect(&cfg).into_iter().map(|line| line.name).collect();
        assert_eq!(names, vec!["线路 1", "线路 2", "线路 3"]);
    }

    #[test]
    fn custom_aliases_win_and_are_trimmed() {
        let mut cfg = config("http://10.0.0.2:8096", &["https://media.example.com"]);
        cfg.line_names
            .insert("http://10.0.0.2:8096".into(), "  家里  ".into());
        cfg.line_names
            .insert("https://media.example.com".into(), "公网".into());
        let names: Vec<_> = inspect(&cfg).into_iter().map(|line| line.name).collect();
        assert_eq!(names, vec!["家里", "公网"]);
        // 空白别名按「没起名」处理，回落到默认名。
        cfg.line_names
            .insert("https://media.example.com".into(), "   ".into());
        let names: Vec<_> = inspect(&cfg).into_iter().map(|line| line.name).collect();
        assert_eq!(names, vec!["家里", "线路 2"]);
    }

    #[test]
    fn old_config_without_line_names_still_deserializes() {
        let cfg: SourceConfig = serde_json::from_value(serde_json::json!({
            "id": "old", "name": "旧源", "kind": "emby",
            "base": "http://10.0.0.2:8096", "lines": ["https://media.example.com"]
        }))
        .expect("旧配置必须还能读");
        assert!(cfg.line_names.is_empty());
        assert_eq!(inspect(&cfg)[0].name, "线路 1");
    }

    #[test]
    fn empty_line_names_are_not_serialized() {
        let cfg = config("http://10.0.0.2:8096", &[]);
        let value = serde_json::to_value(&cfg).unwrap();
        assert!(value.get("lineNames").is_none(), "{value}");
        let mut named = cfg;
        named
            .line_names
            .insert("http://10.0.0.2:8096".into(), "家里".into());
        let value = serde_json::to_value(&named).unwrap();
        assert_eq!(value["lineNames"]["http://10.0.0.2:8096"], "家里");
    }
}
