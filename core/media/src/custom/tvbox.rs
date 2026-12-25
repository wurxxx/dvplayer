//! TVBox 配置解析与普通 HTTP JSON / XML 接口适配。
//!
//! - `urls[]` 多仓只是待选入口，不自动下载；
//! - `sites[]` 按真实类型分：`type:3 + csp_*` 是外部爬虫实现标识，绝不当作
//!   直连地址，也不下载 JAR/DEX；`type:1` JSON 与 `type:0` XML 采集接口按
//!   实际响应结构适配；
//! - `spider` / `jar` / `ext` / `parses` / `doh` / `ads` / `rules` / `headers`
//!   不自动请求、不接管、不执行远程代码；`;md5;` 后缀不是可信签名；
//! - `lives[]` 只校验 URL 与清单格式，交给现有 IPTV 存储。

use std::collections::BTreeMap;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde_json::{json, Map, Value};

use crate::custom::codec;
use crate::custom::net::{
    self, authorize_url, CancelToken, HttpRequestSpec, NetworkPolicy, RequestContext,
};
use crate::custom::store::{
    AssetManifest, InstanceState, ItemMeta, TvBoxLiveSummary, TvBoxSiteSummary, TvBoxSummary,
    Warehouse,
};
use crate::custom::dvplayer::{MAX_EPISODES, MAX_GROUPS};
use crate::error::{MediaError, Result};
use crate::models::{
    Genre, HttpHeader, ImageSource, ListQuery, MediaDetail, MediaItem, MediaKind, MediaLibrary,
    Paged, PlaySource,
};

pub const MAX_SITES: usize = 500;
pub const MAX_LIVES: usize = 200;
pub const MAX_WAREHOUSES: usize = 32;
pub const MAX_SUBSCRIPTION_DEPTH: usize = 3;
pub const FETCH_TIMEOUT: Duration = Duration::from_secs(15);
pub const PROBE_TIMEOUT: Duration = Duration::from_secs(12);
const MAX_CONFIG_BYTES: usize = 5 * 1024 * 1024;
const MAX_API_BYTES: usize = 8 * 1024 * 1024;
const MEDIA_EXTENSIONS: &[&str] = &[
    "m3u8", "mp4", "m4v", "mkv", "webm", "flv", "mov", "avi", "ts", "m2ts", "mpd", "mp3", "aac",
    "m4a",
];

pub fn parse_boolish(value: Option<&Value>) -> bool {
    match value {
        Some(Value::Bool(flag)) => *flag,
        Some(Value::Number(number)) => number.as_i64().unwrap_or(0) != 0,
        Some(Value::String(text)) => matches!(text.trim().to_ascii_lowercase().as_str(), "1" | "true" | "yes"),
        _ => false,
    }
}

/// 解析 TVBox 配置对象；不访问网络、不执行脚本、不读取远程代码。
pub fn analyze_config(value: &Value) -> Result<TvBoxSummary> {
    let obj = value.as_object().ok_or_else(|| config_error("TVBox 配置不是 JSON 对象"))?;
    if !obj.contains_key("sites") && !obj.contains_key("urls") && !obj.contains_key("lives") {
        return Err(config_error("JSON 不是可识别的 TVBox 配置"));
    }
    let spider_present = obj.get("spider").and_then(Value::as_str).map(|s| !s.trim().is_empty()).unwrap_or(false);
    let spider_declared_md5 = obj
        .get("spider")
        .and_then(Value::as_str)
        .map(|s| s.contains(";md5;") || s.contains(";MD5;"))
        .unwrap_or(false);
    let mut warehouses = Vec::new();
    if let Some(urls) = obj.get("urls") {
        if let Some(list) = urls.as_array() {
            if list.len() > MAX_WAREHOUSES {
                return Err(config_error("多仓入口超过 32 个"));
            }
            for (index, item) in list.iter().enumerate() {
                match item {
                    Value::String(text) => {
                        let url = text.trim();
                        if let Some(host) = net::host_of(url) {
                            warehouses.push(Warehouse {
                                name: format!("仓库 {}", index + 1),
                                url: url.to_string(),
                                host,
                            });
                        }
                    }
                    Value::Object(map) => {
                        let url = map.get("url").and_then(Value::as_str).unwrap_or("").trim();
                        if let Some(host) = net::host_of(url) {
                            let name = map
                                .get("name")
                                .and_then(Value::as_str)
                                .map(|s| s.chars().take(80).collect::<String>())
                                .unwrap_or_else(|| format!("仓库 {}", index + 1));
                            warehouses.push(Warehouse { name, url: url.to_string(), host });
                        }
                    }
                    _ => {}
                }
            }
        }
    }

    let mut sites = Vec::new();
    if let Some(list) = obj.get("sites").and_then(Value::as_array) {
        if list.len() > MAX_SITES {
            return Err(config_error("站点数量超过 500 个上限"));
        }
        let mut seen_keys = std::collections::BTreeSet::new();
        for (index, item) in list.iter().enumerate() {
            let Some(map) = item.as_object() else { continue };
            let key = map
                .get("key")
                .and_then(codec::scalar_to_string)
                .unwrap_or_else(|| format!("s{index}"));
            if key.len() > 128 || !seen_keys.insert(key.clone()) {
                continue;
            }
            let name = map
                .get("name")
                .and_then(codec::scalar_to_string)
                .unwrap_or_else(|| key.clone());
            let site_type = map.get("type").and_then(Value::as_i64).unwrap_or(-1);
            let api = map.get("api").and_then(codec::scalar_to_string).unwrap_or_default();
            let ext_kind = match map.get("ext") {
                None | Some(Value::Null) => "none".to_string(),
                Some(Value::String(text)) if text.trim().is_empty() => "none".to_string(),
                Some(Value::String(_)) => "string".to_string(),
                Some(Value::Object(_)) => "object".to_string(),
                Some(Value::Array(_)) => "array".to_string(),
                Some(_) => "other".to_string(),
            };
            let searchable = parse_boolish(map.get("searchable"));
            let quick_search = parse_boolish(map.get("quickSearch"));
            let filterable = parse_boolish(map.get("filterable"));
            let http = api.trim().to_ascii_lowercase().starts_with("http://");
            let (status, reason) = classify_site_string(site_type, &api);
            sites.push(TvBoxSiteSummary {
                key,
                name: name.chars().take(160).collect(),
                site_type,
                api: api.chars().take(2048).collect(),
                ext_kind,
                status,
                reason,
                searchable,
                quick_search,
                filterable,
                http,
            });
        }
    }

    let mut lives = Vec::new();
    if let Some(list) = obj.get("lives").and_then(Value::as_array) {
        if list.len() > MAX_LIVES {
            return Err(config_error("直播源数量超过 200 个上限"));
        }
        for item in list {
            let Some(map) = item.as_object() else { continue };
            let url = map.get("url").and_then(Value::as_str).unwrap_or("").trim().to_string();
            let name = map
                .get("name")
                .and_then(codec::scalar_to_string)
                .unwrap_or_else(|| "直播源".into());
            let live_type = map.get("type").and_then(Value::as_i64).unwrap_or(0);
            let ua = map
                .get("ua")
                .or_else(|| map.get("userAgent"))
                .and_then(Value::as_str)
                .unwrap_or("")
                .chars()
                .take(512)
                .collect::<String>();
            let referer = map.get("referer").and_then(Value::as_str).unwrap_or("").chars().take(1024).collect::<String>();
            let parsed = url::Url::parse(&url).ok();
            let (status, reason, http) = match parsed {
                Some(parsed) if matches!(parsed.scheme(), "http" | "https") => {
                    ("validate", "", parsed.scheme() == "http")
                }
                _ => ("unsupported", "直播地址不是有效的 http(s) 订阅地址", false),
            };
            lives.push(TvBoxLiveSummary {
                name: name.chars().take(160).collect(),
                live_type,
                url: url.chars().take(2048).collect(),
                ua,
                referer,
                status: status.to_string(),
                reason: reason.to_string(),
                http,
            });
        }
    }
    let parse_count = obj.get("parses").and_then(Value::as_array).map(|a| a.len()).unwrap_or(0);
    Ok(TvBoxSummary { warehouses, sites, lives, parse_count, spider_present, spider_declared_md5 })
}

fn classify_site_string(site_type: i64, api: &str) -> (String, String) {
    let trimmed = api.trim();
    if trimmed.is_empty() {
        return ("unsupported".into(), "缺少 api 实现或接口地址".into());
    }
    if trimmed.to_ascii_lowercase().starts_with("csp_") || site_type == 3 {
        return ("unsupported".into(), "需要外部爬虫运行环境（csp_* 不是直连地址）".into());
    }
    match site_type {
        0 | 1 => {
            if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
                ("supported".into(), String::new())
            } else {
                ("unsupported".into(), "接口地址不是有效的 http(s) URL".into())
            }
        }
        2 => ("unsupported".into(), "需要远程脚本或外部运行环境".into()),
        4 => ("unsupported".into(), "需要私有协议或外部实现".into()),
        other => ("unsupported".into(), format!("未知站点类型 {other}")),
    }
}

fn config_error(message: &str) -> MediaError {
    MediaError::Custom {
        code: "INVALID_CONFIG".into(),
        message: message.to_string(),
        retryable: false,
    }
}


// —— 通用的站点 / 列表模型 ——

#[derive(Clone, Debug)]
pub struct TvBoxSiteConfig {
    pub key: String,
    pub name: String,
    pub api: String,
    pub site_type: i64,
    pub http: bool,
    pub searchable: bool,
    pub quick_search: bool,
    pub ext_kind: String,
}

impl TvBoxSiteConfig {
    fn from_summary(summary: &TvBoxSiteSummary) -> Option<Self> {
        if summary.status != "supported" {
            return None;
        }
        Some(Self {
            key: summary.key.clone(),
            name: summary.name.clone(),
            api: summary.api.clone(),
            site_type: summary.site_type,
            http: summary.http,
            searchable: summary.searchable,
            quick_search: summary.quick_search,
            ext_kind: summary.ext_kind.clone(),
        })
    }
}

#[derive(Clone, Debug, Default)]
struct RawEpisode {
    name: String,
    url: String,
}

#[derive(Clone, Debug)]
struct RawGroup {
    name: String,
    episodes: Vec<RawEpisode>,
}

#[derive(Clone, Debug, Default)]
struct RawItem {
    id: String,
    name: String,
    pic: Option<String>,
    remarks: Option<String>,
    type_name: Option<String>,
    year: Option<i32>,
    overview: Option<String>,
    groups: Vec<RawGroup>,
    searchable: bool,
}

impl RawItem {
    fn episode_count(&self) -> usize {
        self.groups.iter().map(|g| g.episodes.len()).sum()
    }
}

/// 解析后的详情缓存条目。
struct CachedDetail {
    at: Instant,
    title: String,
    poster: Option<String>,
    overview: Option<String>,
    groups: Vec<RawGroup>,
}

pub struct TvBoxAdapter {
    pub manifest: AssetManifest,
    pub state: Arc<Mutex<InstanceState>>,
    pub source_id: String,
    pub proxy: String,
    sites: Vec<TvBoxSiteConfig>,
    #[cfg(test)]
    test_loopback: bool,
    classes: Mutex<BTreeMap<String, Vec<(String, String)>>>,
    details: Mutex<BTreeMap<String, CachedDetail>>,
}

impl TvBoxAdapter {
    pub fn new(manifest: AssetManifest, state: Arc<Mutex<InstanceState>>, source_id: String, proxy: String) -> Result<Self> {
        let summary = manifest
            .tvbox
            .as_ref()
            .ok_or_else(|| config_error("资产不是 TVBox 配置"))?;
        let enabled = {
            let state = state.lock().unwrap_or_else(|p| p.into_inner());
            state.enabled_sites.clone()
        };
        let sites: Vec<TvBoxSiteConfig> = summary
            .sites
            .iter()
            .filter(|site| site.status == "supported" && enabled.iter().any(|key| key == &site.key))
            .filter_map(TvBoxSiteConfig::from_summary)
            .collect();
        if sites.is_empty() {
            return Err(MediaError::Custom {
                code: "NO_SUPPORTED_SITE".into(),
                message: "没有已启用的受支持站点".into(),
                retryable: false,
            });
        }
        Ok(Self {
            manifest,
            state,
            source_id,
            proxy,
            sites,
            #[cfg(test)]
            test_loopback: false,
            classes: Mutex::new(BTreeMap::new()),
            details: Mutex::new(BTreeMap::new()),
        })
    }

    fn policy(&self, extra_hosts: &[String]) -> NetworkPolicy {
        let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        let mut hosts = crate::custom::store::manifest_hosts(&self.manifest);
        for host in extra_hosts {
            if !hosts.iter().any(|item| item.eq_ignore_ascii_case(host)) {
                hosts.push(host.clone());
            }
        }
        let allow_http = state.allow_http_confirmed && self.manifest.permissions.http;
        let policy = NetworkPolicy::new(hosts, allow_http, self.proxy.clone());
        #[cfg(test)]
        let policy = if self.test_loopback { policy.with_loopback() } else { policy };
        policy
    }

    #[cfg(test)]
    pub(crate) fn allow_loopback_for_tests(mut self) -> Self {
        self.test_loopback = true;
        self
    }

    fn site(&self, key: &str) -> Result<TvBoxSiteConfig> {
        self.sites
            .iter()
            .find(|site| site.key == key)
            .cloned()
            .ok_or_else(|| MediaError::Custom {
                code: "NOT_FOUND".into(),
                message: "站点未启用或已从订阅移除".into(),
                retryable: false,
            })
    }

    fn media_policy(&self, extra_hosts: &[String]) -> NetworkPolicy {
        self.policy(extra_hosts).with_public_hosts()
    }

    fn site_host(site: &TvBoxSiteConfig) -> Vec<String> {
        net::host_of(&site.api).into_iter().collect()
    }

    fn api_url(site: &TvBoxSiteConfig, params: &[(&str, &str)]) -> Result<String> {
        let mut url = url::Url::parse(site.api.trim()).map_err(|_| config_error("站点接口地址无效"))?;
        {
            let mut pairs = url.query_pairs_mut();
            for (key, value) in params {
                if value.is_empty() {
                    continue;
                }
                pairs.append_pair(key, value);
            }
        }
        Ok(url.to_string())
    }

    fn fetch(
        &self,
        site: &TvBoxSiteConfig,
        params: &[(&str, &str)],
        max_bytes: usize,
        timeout: Duration,
    ) -> Result<Vec<u8>> {
        let url = Self::api_url(site, params)?;
        let policy = self.policy(&Self::site_host(site));
        let cancel = CancelToken::new();
        let deadline = Instant::now() + timeout;
        let ctx = RequestContext { policy: &policy, cancel: &cancel, deadline };
        let spec = HttpRequestSpec {
            method: "GET".into(),
            url,
            headers: vec![("Accept".into(), "application/json, text/plain, */*".into())],
            body: None,
            timeout,
            max_bytes,
        };
        let response = net::send(&ctx, &spec)?;
        if !(200..300).contains(&response.status) {
            return Err(MediaError::Custom {
                code: "NETWORK".into(),
                message: format!("站点接口返回 HTTP {}", response.status),
                retryable: response.status == 429 || response.status >= 500,
            });
        }
        let ct = response.headers.get("content-type").cloned().unwrap_or_default().to_ascii_lowercase();
        if ct.starts_with("text/html") {
            return Err(MediaError::Custom {
                code: "HTML_NOT_CONFIG".into(),
                message: "收到网页而不是接口数据（地址可能指向站点首页或防护页）".into(),
                retryable: false,
            });
        }
        Ok(response.body)
    }

    fn fetch_json(&self, site: &TvBoxSiteConfig, params: &[(&str, &str)]) -> Result<Value> {
        let body = self.fetch(site, params, MAX_API_BYTES, FETCH_TIMEOUT)?;
        let text = std::str::from_utf8(body.strip_prefix(&[0xEF, 0xBB, 0xBF][..]).unwrap_or(&body))
            .map_err(|_| MediaError::Custom {
                code: "INVALID_RESPONSE".into(),
                message: "接口响应不是 UTF-8 JSON".into(),
                retryable: false,
            })?;
        let trimmed = text.trim();
        if trimmed.starts_with('<') {
            return Err(MediaError::Custom {
                code: "HTML_NOT_CONFIG".into(),
                message: "接口返回 HTML 而不是 JSON（请确认地址或提供正确的 UA）".into(),
                retryable: false,
            });
        }
        serde_json::from_str(trimmed).map_err(|_| MediaError::Custom {
            code: "INVALID_RESPONSE".into(),
            message: "接口响应不是有效的 JSON".into(),
            retryable: false,
        })
    }

    fn fetch_raw_item(&self, site: &TvBoxSiteConfig, id: &str) -> Result<RawItem> {
        if site.site_type == 0 {
            let body = self.fetch(site, &[("ac", "detail"), ("ids", id)], MAX_API_BYTES, FETCH_TIMEOUT)?;
            let xml = std::str::from_utf8(&body).map_err(|_| MediaError::Custom {
                code: "INVALID_RESPONSE".into(),
                message: "XML 响应不是 UTF-8".into(),
                retryable: false,
            })?;
            let mut videos = parse_xml_videos(xml)?;
            if videos.is_empty() {
                return Err(MediaError::Custom {
                    code: "NOT_FOUND".into(),
                    message: "站点没有返回该条目的详情".into(),
                    retryable: false,
                });
            }
            let first = videos.first().cloned();
            Ok(videos.into_iter().find(|video| video.id == id).or(first).expect("non-empty"))
        } else {
            let value = self.fetch_json(site, &[("ac", "detail"), ("ids", id)])?;
            let list = json_list_items(&value)?;
            let first = list.into_iter().next().ok_or_else(|| MediaError::Custom {
                code: "NOT_FOUND".into(),
                message: "站点没有返回该条目的详情".into(),
                retryable: false,
            })?;
            raw_item_from_json(&first, site)
        }
    }

    fn detail_cached(&self, site_key: &str, content_id: &str) -> Result<(String, String, Option<String>, Option<String>, Vec<RawGroup>)> {
        let cache_key = format!("{site_key}\u{1f}{content_id}");
        if let Some(hit) = self.details.lock().unwrap_or_else(|p| p.into_inner()).get(&cache_key) {
            if hit.at.elapsed() < Duration::from_secs(60) {
                return Ok((
                    content_id.to_string(),
                    hit.title.clone(),
                    hit.poster.clone(),
                    hit.overview.clone(),
                    hit.groups.clone(),
                ));
            }
        }
        let site = self.site(site_key)?;
        let raw = self.fetch_raw_item(&site, content_id)?;
        let poster = raw
            .pic
            .as_deref()
            .and_then(|raw| net::clean_web_url(raw, None))
            .filter(|url| authorize_url(&self.media_policy(&Self::site_host(&site)), url).is_ok());
        let title = if raw.name.is_empty() { format!("条目 {content_id}") } else { raw.name.clone() };
        let mut cache = self.details.lock().unwrap_or_else(|p| p.into_inner());
        if cache.len() >= 16 {
            if let Some(oldest) = cache.iter().min_by_key(|(_, value)| value.at).map(|(k, _)| k.clone()) {
                cache.remove(&oldest);
            }
        }
        cache.insert(
            cache_key,
            CachedDetail {
                at: Instant::now(),
                title: title.clone(),
                poster: poster.clone(),
                overview: raw.overview.clone(),
                groups: raw.groups.clone(),
            },
        );
        Ok((content_id.to_string(), title, poster, raw.overview, raw.groups))
    }

    pub fn probe_site(&self, site_key: &str) -> Result<()> {
        let site = self.site(site_key)?;
        if site.site_type == 0 {
            let body = self.fetch(&site, &[("ac", "videolist"), ("pg", "1")], MAX_API_BYTES, PROBE_TIMEOUT)?;
            let xml = std::str::from_utf8(&body).map_err(|_| MediaError::Custom {
                code: "INVALID_RESPONSE".into(),
                message: "XML 响应不是 UTF-8".into(),
                retryable: false,
            })?;
            if parse_xml_videos(xml).map(|v| !v.is_empty()).unwrap_or(false) {
                return Ok(());
            }
            return Err(MediaError::Custom {
                code: "INVALID_RESPONSE".into(),
                message: "XML 接口没有返回可识别的列表".into(),
                retryable: false,
            });
        }
        match self.fetch_json(&site, &[("ac", "class")]) {
            Ok(value) => {
                if json_classes(&value).map(|c| !c.is_empty()).unwrap_or(false)
                    || value.get("class").is_some()
                {
                    return Ok(());
                }
            }
            Err(_) => {}
        }
        let value = self.fetch_json(&site, &[("ac", "videolist"), ("pg", "1")])?;
        if json_list_items(&value).map(|l| !l.is_empty()).unwrap_or(false)
            || value.get("list").is_some()
        {
            Ok(())
        } else {
            Err(MediaError::Custom {
                code: "INVALID_RESPONSE".into(),
                message: "接口没有返回可识别的分类或列表".into(),
                retryable: false,
            })
        }
    }

    pub fn libraries(&self) -> Result<Vec<MediaLibrary>> {
        let mut out = Vec::new();
        for site in &self.sites {
            if site.site_type == 1 || site.site_type == 0 {
                let classes = self.load_classes(site);
                if !classes.is_empty() {
                    for (id, name) in classes {
                        out.push(MediaLibrary {
                            item_count: None,
                            id: codec::encode("l", &[site.key.clone(), id.clone()]),
                            title: if self.sites.len() > 1 {
                                format!("{} · {}", site.name, name)
                            } else {
                                name.clone()
                            },
                            source_id: self.source_id.clone(),
                            poster_path: None,
                            category: format!("tvbox:{}", site.key),
                        });
                    }
                    continue;
                }
            }
            out.push(MediaLibrary {
                item_count: None,
                id: codec::encode("l", &[site.key.clone(), String::new()]),
                title: site.name.clone(),
                source_id: self.source_id.clone(),
                poster_path: None,
                category: format!("tvbox:{}", site.key),
            });
        }
        if out.is_empty() {
            return Err(MediaError::Custom {
                code: "NO_SUPPORTED_SITE".into(),
                message: "没有已启用的受支持站点".into(),
                retryable: false,
            });
        }
        Ok(out)
    }

    fn load_classes(&self, site: &TvBoxSiteConfig) -> Vec<(String, String)> {
        if let Some(cached) = self.classes.lock().unwrap_or_else(|p| p.into_inner()).get(&site.key).cloned() {
            return cached;
        }
        let mut result = Vec::new();
        if site.site_type == 0 {
            if let Ok(body) = self.fetch(site, &[("ac", "class")], MAX_API_BYTES, PROBE_TIMEOUT) {
                if let Ok(text) = std::str::from_utf8(&body) {
                    result = parse_xml_classes(text);
                }
            }
        } else if let Ok(value) = self.fetch_json(site, &[("ac", "class")]) {
            if let Ok(classes) = json_classes(&value) {
                result = classes;
            }
        }
        result.truncate(64);
        self.classes
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .insert(site.key.clone(), result.clone());
        result
    }

    pub fn items(&self, library_id: &str, page: i32, page_size: i32, _query: &ListQuery) -> Result<Paged<MediaItem>> {
        let (tag, parts) = codec::decode(library_id)?;
        if tag != "l" || parts.len() != 2 {
            return Err(MediaError::Custom {
                code: "NOT_FOUND".into(),
                message: "媒体库标识无效".into(),
                retryable: false,
            });
        }
        let site = self.site(&parts[0])?;
        let page = page.max(1);
        let page_size = page_size.clamp(1, 200);
        let page_text = page.to_string();
        let mut params: Vec<(&str, &str)> = vec![("ac", "videolist"), ("pg", &page_text)];
        if !parts[1].is_empty() {
            params.push(("t", &parts[1]));
        }
        let (mut items, has_more, total) = if site.site_type == 0 {
            let body = self.fetch(&site, &params, MAX_API_BYTES, FETCH_TIMEOUT)?;
            let text = std::str::from_utf8(&body).map_err(|_| MediaError::Custom {
                code: "INVALID_RESPONSE".into(),
                message: "XML 响应不是 UTF-8".into(),
                retryable: false,
            })?;
            let videos = parse_xml_videos(text)?;
            let total = videos.len() as i64;
            (
                videos.into_iter().map(|raw| self.map_raw_item(&site, raw)).collect::<Vec<_>>(),
                videos_len_more(&total, page, page_size),
                Some(total),
            )
        } else {
            let value = self.fetch_json(&site, &params)?;
            let list = json_list_items(&value)?;
            let reported_page = value.get("page").and_then(Value::as_i64);
            let page_count = value.get("pagecount").and_then(Value::as_i64);
            let total = value.get("total").and_then(Value::as_i64).filter(|n| *n >= 0);
            let has_more = match (page_count, total) {
                (Some(count), _) => (page as i64) < count,
                (None, Some(total)) => (page as i64) * (page_size as i64) < total,
                _ => reported_page.map(|p| p < page as i64).unwrap_or(false),
            };
            let items: Vec<MediaItem> = list.iter().filter_map(|raw| raw_item_from_json(raw, &site).ok()).map(|raw| self.map_raw_item(&site, raw)).collect();
            (items, has_more, total)
        };
        let total = total.unwrap_or_else(|| {
            if has_more { -1 } else { (page as i64 - 1) * page_size as i64 + items.len() as i64 }
        });
        items.truncate(page_size as usize);
        Ok(Paged { items, total, page, page_size, has_more: Some(has_more), next_cursor: None, meta: None })
    }

    fn map_raw_item(&self, site: &TvBoxSiteConfig, raw: RawItem) -> MediaItem {
        let id = codec::encode("i", &["tv".into(), site.key.clone(), raw.id.clone()]);
        let kind = if raw.episode_count() > 1 || raw.type_name.as_deref().map(type_looks_series).unwrap_or(false) {
            MediaKind::Series
        } else if raw.type_name.as_deref().map(|t| t.contains("电影")).unwrap_or(false) {
            MediaKind::Movie
        } else {
            MediaKind::Unknown
        };
        let poster = raw
            .pic
            .as_deref()
            .and_then(|raw| net::clean_web_url(raw.trim(), None))
            .filter(|url| authorize_url(&self.media_policy(&Vec::new()), url).is_ok());
        let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        let progress = state
            .progress
            .get(&id)
            .map(|entry| {
                if entry.duration_seconds > 0 {
                    (entry.position_seconds as f64 / entry.duration_seconds as f64).clamp(0.0, 1.0)
                } else {
                    0.0
                }
            })
            .unwrap_or(0.0);
        let last_played = state.progress.get(&id).map(|e| (e.updated_at_ms / 1000) as i64);
        let episodes = raw.episode_count();
        let item = MediaItem {
            id: id.clone(),
            title: raw.name.chars().take(240).collect(),
            kind,
            source_id: self.source_id.clone(),
            poster_path: poster,
            status: raw.remarks.map(|s| s.chars().take(1024).collect()),
            overview: raw.overview.map(|s| s.chars().take(2048).collect()),
            year: raw.year,
            episode_count: if episodes > 1 { i32::try_from(episodes).ok() } else { None },
            local_episode_count: if episodes > 1 { i32::try_from(episodes).ok() } else { None },
            progress,
            last_played,
            is_favorite: state.favorites.iter().any(|fav| fav == &id),
            is_watched: state.watched.get(&id).copied(),
            ..MediaItem::default()
        };
        drop(state);
        item
    }

    pub fn search(&self, query: &str) -> Result<Vec<MediaItem>> {
        let query = query.trim();
        if query.is_empty() {
            return Ok(Vec::new());
        }
        let mut last_error = None;
        for site in &self.sites {
            if !site.searchable && !site.quick_search {
                continue;
            }
            match self.search_site(site, "", query, 1, 60) {
                Ok(paged) if !paged.items.is_empty() => return Ok(paged.items),
                Ok(_) => {}
                Err(err) => last_error = Some(err),
            }
        }
        if let Some(err) = last_error {
            return Err(err);
        }
        Ok(Vec::new())
    }

    pub fn search_library(&self, library_id: &str, query: &str, page: i32, page_size: i32) -> Result<Paged<MediaItem>> {
        let (tag, parts) = codec::decode(library_id)?;
        if tag != "l" || parts.len() != 2 {
            return Err(MediaError::Custom {
                code: "NOT_FOUND".into(),
                message: "媒体库标识无效".into(),
                retryable: false,
            });
        }
        let site = self.site(&parts[0])?;
        self.search_site(&site, &parts[1], query.trim(), page.max(1), page_size.clamp(1, 200))
    }

    fn search_site(&self, site: &TvBoxSiteConfig, category: &str, query: &str, page: i32, page_size: i32) -> Result<Paged<MediaItem>> {
        if query.is_empty() {
            return Ok(Paged::empty(page, page_size));
        }
        let page_text = page.to_string();
        let mut params: Vec<(&str, &str)> = vec![("ac", "videolist"), ("wd", query), ("pg", &page_text)];
        if !category.is_empty() {
            params.push(("t", category));
        }
        let (mut items, has_more, total) = if site.site_type == 0 {
            let body = self.fetch(site, &params, MAX_API_BYTES, FETCH_TIMEOUT)?;
            let text = std::str::from_utf8(&body).map_err(|_| MediaError::Custom {
                code: "INVALID_RESPONSE".into(),
                message: "XML 响应不是 UTF-8".into(),
                retryable: false,
            })?;
            let videos = parse_xml_videos(text)?;
            let total = videos.len() as i64;
            let more = videos_len_more(&total, page, page_size);
            let items = videos.into_iter().map(|raw| self.map_raw_item(site, raw)).collect::<Vec<_>>();
            (items, more, Some(total))
        } else {
            let value = self.fetch_json(site, &params)?;
            let list = json_list_items(&value)?;
            let page_count = value.get("pagecount").and_then(Value::as_i64);
            let total = value.get("total").and_then(Value::as_i64).filter(|n| *n >= 0);
            let has_more = match (page_count, total) {
                (Some(count), _) => (page as i64) < count,
                (None, Some(total)) => (page as i64) * (page_size as i64) < total,
                _ => false,
            };
            let items = list
                .iter()
                .filter_map(|raw| raw_item_from_json(raw, site).ok())
                .map(|raw| self.map_raw_item(site, raw))
                .collect::<Vec<_>>();
            (items, has_more, total)
        };
        let total = total.unwrap_or_else(|| {
            if has_more { -1 } else { (page as i64 - 1) * page_size as i64 + items.len() as i64 }
        });
        items.truncate(page_size as usize);
        Ok(Paged { items, total, page, page_size, has_more: Some(has_more), next_cursor: None, meta: None })
    }

    pub fn genres(&self, _scope_id: &str) -> Result<Vec<Genre>> {
        Ok(Vec::new())
    }

    pub fn detail(&self, item_id: &str) -> Result<MediaDetail> {
        let (tag, parts) = codec::decode(item_id)?;
        match tag.as_str() {
            "i" if parts.len() == 3 && parts[0] == "tv" => {
                let site = self.site(&parts[1])?;
                let (content_id, title, poster, overview, groups) = self.detail_cached(&parts[1], &parts[2])?;
                let total_episodes: usize = groups.iter().map(|g| g.episodes.len()).sum();
                let kind = if total_episodes > 1 || groups.len() > 1 || groups.first().map(|g| g.name.contains("线路")).unwrap_or(false) {
                    MediaKind::Series
                } else {
                    MediaKind::Movie
                };
                let series_id = item_id.to_string();
                let play_item = groups
                    .iter()
                    .enumerate()
                    .find_map(|(gi, g)| g.episodes.first().map(|_| codec::encode("e", &["tv".into(), parts[1].clone(), content_id.clone(), gi.to_string(), "0".into()])));
                let single_child = if groups.len() == 1 {
                    Some(codec::encode("g", &["tv".into(), parts[1].clone(), content_id.clone(), "0".into()]))
                } else {
                    None
                };
                let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
                let is_favorite = Some(state.favorites.iter().any(|fav| fav == &series_id));
                let is_watched = state.watched.get(&series_id).copied();
                drop(state);
                self.store_meta(ItemMeta {
                    item_id: series_id.clone(),
                    title: title.clone(),
                    kind,
                    poster_path: poster.clone(),
                    overview: overview.clone(),
                    ..ItemMeta::default()
                });
                Ok(MediaDetail {
                    id: series_id,
                    title,
                    kind,
                    overview,
                    poster_path: poster.clone(),
                    backdrop_path: poster,
                    episode_count: if total_episodes > 1 { i32::try_from(total_episodes).ok() } else { None },
                    local_episode_count: if total_episodes > 1 { i32::try_from(total_episodes).ok() } else { None },
                    season_count: if groups.len() > 1 { i32::try_from(groups.len()).ok() } else { None },
                    play_item_id: play_item,
                    single_child_id: single_child,
                    is_favorite,
                    is_watched,
                    ..MediaDetail::default()
                })
            }
            "g" if parts.len() == 4 && parts[0] == "tv" => {
                let content_id = &parts[2];
                let group_index: usize = parts[3].parse().map_err(|_| not_found("线路标识无效"))?;
                let _site = self.site(&parts[1])?;
                let (_, title, poster, overview, groups) = self.detail_cached(&parts[1], content_id)?;
                let group = groups.get(group_index).ok_or_else(|| not_found("线路已变化，请重新打开详情"))?;
                let series_id = codec::encode("i", &["tv".into(), parts[1].clone(), content_id.clone()]);
                let season_id = item_id.to_string();
                let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
                let is_favorite = Some(state.favorites.iter().any(|fav| fav == &season_id));
                let is_watched = state.watched.get(&season_id).copied();
                drop(state);
                self.store_meta(ItemMeta {
                    item_id: season_id.clone(),
                    title: if group.name.is_empty() { title.clone() } else { group.name.clone() },
                    kind: MediaKind::Season,
                    poster_path: poster.clone(),
                    parent_id: Some(series_id.clone()),
                    parent_title: Some(title.clone()),
                    series_id: Some(series_id),
                    series_title: Some(title.clone()),
                    season_number: Some((group_index + 1) as i32),
                    ..ItemMeta::default()
                });
                Ok(MediaDetail {
                    id: season_id,
                    title: if group.name.is_empty() { title.clone() } else { group.name.clone() },
                    kind: MediaKind::Season,
                    overview,
                    poster_path: poster.clone(),
                    backdrop_path: poster,
                    season_number: Some((group_index + 1) as i32),
                    season_count: Some(groups.len() as i32),
                    episode_count: i32::try_from(group.episodes.len()).ok(),
                    local_episode_count: i32::try_from(group.episodes.len()).ok(),
                    play_item_id: group
                        .episodes
                        .first()
                        .map(|_| codec::encode("e", &["tv".into(), parts[1].clone(), content_id.clone(), parts[3].clone(), "0".into()])),
                    parent_id: Some(codec::encode("i", &["tv".into(), parts[1].clone(), content_id.clone()])),
                    is_favorite,
                    is_watched,
                    ..MediaDetail::default()
                })
            }
            "e" if parts.len() == 5 && parts[0] == "tv" => {
                let content_id = &parts[2];
                let group_index: usize = parts[3].parse().map_err(|_| not_found("线路标识无效"))?;
                let episode_index: usize = parts[4].parse().map_err(|_| not_found("选集标识无效"))?;
                let _site = self.site(&parts[1])?;
                let (_, title, poster, overview, groups) = self.detail_cached(&parts[1], content_id)?;
                let group = groups.get(group_index).ok_or_else(|| not_found("线路已变化，请重新打开详情"))?;
                let episode = group.episodes.get(episode_index).ok_or_else(|| not_found("选集已过期，请重新打开详情"))?;
                let season_id = codec::encode("g", &["tv".into(), parts[1].clone(), content_id.clone(), parts[3].clone()]);
                let series_id = codec::encode("i", &["tv".into(), parts[1].clone(), content_id.clone()]);
                let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
                let is_favorite = Some(state.favorites.iter().any(|fav| fav == item_id));
                let is_watched = state.watched.get(item_id).copied();
                drop(state);
                self.store_meta(ItemMeta {
                    item_id: item_id.to_string(),
                    title: episode.name.clone(),
                    kind: MediaKind::Episode,
                    poster_path: poster.clone(),
                    parent_id: Some(season_id.clone()),
                    parent_title: Some(title.clone()),
                    series_id: Some(series_id),
                    series_title: Some(title.clone()),
                    season_number: Some((group_index + 1) as i32),
                    episode_number: Some((episode_index + 1) as i32),
                    ..ItemMeta::default()
                });
                Ok(MediaDetail {
                    id: item_id.to_string(),
                    title: episode.name.clone(),
                    kind: MediaKind::Episode,
                    overview,
                    poster_path: poster.clone(),
                    backdrop_path: poster,
                    season_number: Some((group_index + 1) as i32),
                    episode_number: Some((episode_index + 1) as i32),
                    episode_count: i32::try_from(group.episodes.len()).ok(),
                    parent_id: Some(season_id),
                    is_favorite,
                    is_watched,
                    ..MediaDetail::default()
                })
            }
            _ => Err(not_found("条目标识无效，请重新打开")),
        }
    }

    pub fn children(&self, parent_id: &str, page: i32, page_size: i32, _query: &ListQuery) -> Result<Paged<MediaItem>> {
        let page = page.max(1);
        let page_size = page_size.clamp(1, 200);
        let (tag, parts) = codec::decode(parent_id)?;
        match tag.as_str() {
            "i" if parts.len() == 3 && parts[0] == "tv" => {
                let (content_id, title, poster, _, groups) = self.detail_cached(&parts[1], &parts[2])?;
                let series_id = parent_id.to_string();
                let mut items = Vec::new();
                for (gi, group) in groups.iter().enumerate() {
                    let season_id = codec::encode("g", &["tv".into(), parts[1].clone(), content_id.clone(), gi.to_string()]);
                    let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
                    let is_favorite = state.favorites.iter().any(|fav| fav == &season_id);
                    let is_watched = state.watched.get(&season_id).copied();
                    drop(state);
                    items.push(MediaItem {
                        id: season_id.clone(),
                        title: if group.name.is_empty() { format!("线路 {}", gi + 1) } else { group.name.clone() },
                        kind: MediaKind::Season,
                        source_id: self.source_id.clone(),
                        poster_path: poster.clone(),
                        parent_id: Some(series_id.clone()),
                        parent_title: Some(title.clone()),
                        season_number: Some((gi + 1) as i32),
                        episode_count: i32::try_from(group.episodes.len()).ok(),
                        local_episode_count: i32::try_from(group.episodes.len()).ok(),
                        is_favorite,
                        is_watched,
                        ..MediaItem::default()
                    });
                    self.store_meta(ItemMeta {
                        item_id: season_id,
                        title: if group.name.is_empty() { format!("线路 {}", gi + 1) } else { group.name.clone() },
                        kind: MediaKind::Season,
                        poster_path: poster.clone(),
                        parent_id: Some(series_id.clone()),
                        parent_title: Some(title.clone()),
                        series_id: Some(series_id.clone()),
                        series_title: Some(title.clone()),
                        season_number: Some((gi + 1) as i32),
                        ..ItemMeta::default()
                    });
                }
                Ok(paginate(items, page, page_size))
            }
            "g" if parts.len() == 4 && parts[0] == "tv" => {
                let content_id = &parts[2];
                let group_index: usize = parts[3].parse().map_err(|_| not_found("线路标识无效"))?;
                let site = self.site(&parts[1])?;
                let (_, title, poster, _, groups) = self.detail_cached(&parts[1], content_id)?;
                let group = groups.get(group_index).ok_or_else(|| not_found("线路已变化，请重新打开详情"))?;
                let season_id = parent_id.to_string();
                let series_id = codec::encode("i", &["tv".into(), parts[1].clone(), content_id.clone()]);
                let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
                let mut items = Vec::new();
                for (ei, ep) in group.episodes.iter().enumerate() {
                    let id = codec::encode("e", &["tv".into(), parts[1].clone(), content_id.clone(), parts[3].clone(), ei.to_string()]);
                    let progress = state
                        .progress
                        .get(&id)
                        .map(|entry| {
                            if entry.duration_seconds > 0 {
                                (entry.position_seconds as f64 / entry.duration_seconds as f64).clamp(0.0, 1.0)
                            } else {
                                0.0
                            }
                        })
                        .unwrap_or(0.0);
                    let last_played = state.progress.get(&id).map(|e| (e.updated_at_ms / 1000) as i64);
                    items.push(MediaItem {
                        id: id.clone(),
                        title: ep.name.clone(),
                        kind: MediaKind::Episode,
                        source_id: self.source_id.clone(),
                        poster_path: poster.clone(),
                        parent_id: Some(season_id.clone()),
                        parent_title: Some(title.clone()),
                        season_number: Some((group_index + 1) as i32),
                        episode_number: Some((ei + 1) as i32),
                        progress,
                        last_played,
                        is_favorite: state.favorites.iter().any(|fav| fav == &id),
                        is_watched: state.watched.get(&id).copied(),
                        ..MediaItem::default()
                    });
                    let _ = (series_id.as_str(), site.key.as_str());
                }
                drop(state);
                for (ei, _) in group.episodes.iter().enumerate() {
                    let id = codec::encode("e", &["tv".into(), parts[1].clone(), content_id.clone(), parts[3].clone(), ei.to_string()]);
                    self.store_meta(ItemMeta {
                        item_id: id,
                        title: group.episodes[ei].name.clone(),
                        kind: MediaKind::Episode,
                        poster_path: poster.clone(),
                        parent_id: Some(season_id.clone()),
                        parent_title: Some(title.clone()),
                        series_id: Some(series_id.clone()),
                        series_title: Some(title.clone()),
                        season_number: Some((group_index + 1) as i32),
                        episode_number: Some((ei + 1) as i32),
                        ..ItemMeta::default()
                    });
                }
                Ok(paginate(items, page, page_size))
            }
            _ => Err(not_found("条目标识无效，请重新打开")),
        }
    }

    fn store_meta(&self, meta: ItemMeta) {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        state.meta.insert(meta.item_id.clone(), meta);
    }

    pub fn play_source(&self, item_id: &str) -> Result<PlaySource> {
        let (tag, parts) = codec::decode(item_id)?;
        if tag != "e" || parts.len() != 5 || parts[0] != "tv" {
            return Err(not_found("选集标识无效，请重新打开详情"));
        }
        let content_id = &parts[2];
        let group_index: usize = parts[3].parse().map_err(|_| not_found("线路标识无效"))?;
        let episode_index: usize = parts[4].parse().map_err(|_| not_found("选集标识无效"))?;
        let site = self.site(&parts[1])?;
        let (_, title, poster, overview, groups) = self.detail_cached(&parts[1], content_id)?;
        let group = groups.get(group_index).ok_or_else(|| not_found("线路已变化，请重新打开详情"))?;
        let episode = group.episodes.get(episode_index).ok_or_else(|| not_found("选集已过期，请重新打开详情"))?;
        let policy = self.media_policy(&Self::site_host(&site));
        let url = authorize_url(&policy, episode.url.trim())?;
        if !is_direct_media_url(&url) {
            ensure_media_probe(&policy, &url)?;
        }
        let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        let progress = state.progress.get(item_id).cloned();
        let meta = state.meta.get(item_id).cloned();
        drop(state);
        Ok(PlaySource {
            item_id: item_id.to_string(),
            title: episode.name.clone(),
            url,
            headers: Vec::new(),
            is_direct: true,
            disc: false,
            media_guid: codec::encode("e", &parts),
            video_guid: None,
            audio_guid: None,
            subtitle_guid: None,
            position_seconds: progress.as_ref().map(|p| p.position_seconds).unwrap_or(0),
            duration_seconds: progress.as_ref().map(|p| p.duration_seconds).unwrap_or(0),
            overview: meta.as_ref().and_then(|m| m.overview.clone()).or(overview),
            poster_path: meta.as_ref().and_then(|m| m.poster_path.clone()).or(poster),
            resolution: None,
            color_range: None,
            dolby_vision: false,
            dv_profile: None,
            video_codec: None,
            audio_codec: None,
            audio_streams: Vec::new(),
            subtitle_streams: Vec::new(),
            proxy: self.proxy.clone(),
            audio_url: String::new(),
            decryption_key: String::new(),
        })
    }

    pub fn image_source(&self, path: &str) -> Result<ImageSource> {
        let url = authorize_url(&self.media_policy(&Vec::new()), path.trim())?;
        Ok(ImageSource {
            url,
            headers: net::image_headers(&self.manifest.user_agent),
            proxy: self.proxy.clone(),
            object_id: None,
        })
    }
}

fn type_looks_series(name: &str) -> bool {
    ["剧", "动漫", "動漫", "综艺", "綜藝", "连续", "連續", "series", "tv", "番"].iter().any(|k| name.to_ascii_lowercase().contains(k))
}

fn paginate(items: Vec<MediaItem>, page: i32, page_size: i32) -> Paged<MediaItem> {
    let total = items.len() as i64;
    let offset = ((page - 1).max(0) as usize).saturating_mul(page_size as usize);
    let slice: Vec<MediaItem> = items.into_iter().skip(offset).take(page_size as usize).collect();
    let has_more = offset + slice.len() < total as usize;
    Paged { items: slice, total, page, page_size, has_more: Some(has_more), next_cursor: None, meta: None }
}

fn videos_len_more(total: &i64, page: i32, page_size: i32) -> bool {
    (*total > 0) && (page as i64) * (page_size as i64) < *total
}

fn not_found(message: &str) -> MediaError {
    MediaError::Custom {
        code: "NOT_FOUND".into(),
        message: message.to_string(),
        retryable: false,
    }
}

fn invalid_response(message: &str) -> MediaError {
    MediaError::Custom {
        code: "INVALID_RESPONSE".into(),
        message: message.to_string(),
        retryable: false,
    }
}

fn json_list_items(value: &Value) -> Result<Vec<Value>> {
    if let Some(list) = value.get("list").and_then(Value::as_array) {
        return Ok(list.clone());
    }
    if let Some(list) = value.get("data").and_then(|data| data.get("list")).and_then(Value::as_array) {
        return Ok(list.clone());
    }
    if value.is_array() {
        return Ok(value.as_array().cloned().unwrap_or_default());
    }
    Err(invalid_response("接口响应缺少 list"))
}

fn json_classes(value: &Value) -> Result<Vec<(String, String)>> {
    let list = value
        .get("class")
        .and_then(Value::as_array)
        .or_else(|| value.get("classes").and_then(Value::as_array))
        .or_else(|| value.get("data").and_then(|d| d.get("class")).and_then(Value::as_array));
    let Some(list) = list else { return Ok(Vec::new()) };
    let mut out = Vec::new();
    for item in list {
        let Some(obj) = item.as_object() else { continue };
        let id = obj
            .get("type_id")
            .or_else(|| obj.get("id"))
            .and_then(codec::scalar_to_string)
            .unwrap_or_default();
        let name = obj
            .get("type_name")
            .or_else(|| obj.get("name"))
            .and_then(codec::scalar_to_string)
            .unwrap_or_default();
        if !id.is_empty() && !name.is_empty() {
            out.push((id, name.chars().take(80).collect()));
        }
    }
    Ok(out)
}

fn raw_item_from_json(value: &Value, site: &TvBoxSiteConfig) -> Result<RawItem> {
    let obj = value.as_object().ok_or_else(|| invalid_response("列表条目不是对象"))?;
    let id = obj
        .get("vod_id")
        .or_else(|| obj.get("id"))
        .and_then(codec::scalar_to_string)
        .filter(|s| !s.is_empty() && s.len() <= 256)
        .ok_or_else(|| invalid_response("列表条目缺少 id"))?;
    let name = obj
        .get("vod_name")
        .or_else(|| obj.get("name"))
        .and_then(codec::scalar_to_string)
        .unwrap_or_default();
    if name.is_empty() {
        return Err(invalid_response("列表条目缺少名称"));
    }
    let pic = obj.get("vod_pic").or_else(|| obj.get("pic")).and_then(Value::as_str).map(|s| s.to_string());
    let remarks = obj
        .get("vod_remarks")
        .or_else(|| obj.get("remarks"))
        .and_then(codec::scalar_to_string);
    let type_name = obj
        .get("type_name")
        .or_else(|| obj.get("type"))
        .and_then(codec::scalar_to_string);
    let year = obj.get("vod_year").and_then(Value::as_i64).and_then(|n| i32::try_from(n).ok());
    let overview_raw = obj
        .get("vod_content")
        .or_else(|| obj.get("vod_blurb"))
        .or_else(|| obj.get("des"))
        .and_then(Value::as_str)
        .unwrap_or("");
    let overview = strip_html(overview_raw, 65536);
    let play_from = obj.get("vod_play_from").and_then(Value::as_str).unwrap_or("");
    let play_url = obj.get("vod_play_url").and_then(Value::as_str).unwrap_or("");
    let groups = parse_play_groups(play_from, play_url, &[]);
    let _ = site;
    Ok(RawItem {
        id,
        name: name.chars().take(240).collect(),
        pic,
        remarks,
        type_name,
        year,
        overview: overview.filter(|s| !s.is_empty()),
        groups,
        searchable: true,
    })
}

fn parse_play_groups(play_from: &str, play_url: &str, xml_groups: &[(String, String)]) -> Vec<RawGroup> {
    let mut groups = Vec::new();
    if !xml_groups.is_empty() {
        for (flag, text) in xml_groups {
            let episodes = parse_episode_text(text);
            if !episodes.is_empty() {
                groups.push(RawGroup { name: flag.clone(), episodes });
            }
        }
        return groups;
    }
    let froms: Vec<String> = play_from.split("$$$").map(|s| s.trim().to_string()).collect();
    let urls: Vec<&str> = play_url.split("$$$").collect();
    for (index, url_part) in urls.iter().enumerate() {
        let name = froms.get(index).cloned().filter(|s| !s.is_empty()).unwrap_or_else(|| format!("线路 {}", index + 1));
        let episodes = parse_episode_text(url_part);
        if !episodes.is_empty() {
            groups.push(RawGroup { name, episodes });
        }
        if groups.len() >= MAX_GROUPS {
            break;
        }
    }
    groups
}

fn parse_episode_text(text: &str) -> Vec<RawEpisode> {
    let mut out = Vec::new();
    for raw in text.split('#') {
        let raw = raw.trim();
        if raw.is_empty() {
            continue;
        }
        let (name, url) = match raw.split_once('$') {
            Some((name, url)) => (name.trim().to_string(), url.trim().to_string()),
            None => (String::new(), raw.to_string()),
        };
        if url.is_empty() || url.len() > 16 * 1024 {
            continue;
        }
        if out.len() >= MAX_EPISODES {
            break;
        }
        let name = if name.is_empty() {
            format!("第 {} 集", out.len() + 1)
        } else {
            name.chars().take(240).collect()
        };
        out.push(RawEpisode { name, url });
    }
    out
}

fn strip_html(input: &str, limit: usize) -> Option<String> {
    let mut out = String::with_capacity(input.len().min(limit));
    let mut in_tag = false;
    for ch in input.chars() {
        match ch {
            '<' => in_tag = true,
            '>' => in_tag = false,
            _ if !in_tag => {
                out.push(ch);
                if out.len() >= limit {
                    break;
                }
            }
            _ => {}
        }
    }
    let trimmed = out.trim().to_string();
    (!trimmed.is_empty()).then_some(trimmed)
}

fn is_direct_media_url(url: &str) -> bool {
    let path = url.split(['?', '#']).next().unwrap_or(url);
    let lower = path.to_ascii_lowercase();
    MEDIA_EXTENSIONS.iter().any(|ext| lower.ends_with(&format!(".{ext}")))
}

fn ensure_media_probe(policy: &NetworkPolicy, url: &str) -> Result<()> {
    // 非媒体后缀先取 1 KiB 首段，确认不是网页或其它文本。
    let cancel = CancelToken::new();
    let deadline = Instant::now() + Duration::from_secs(10);
    let ctx = RequestContext { policy, cancel: &cancel, deadline };
    let spec = HttpRequestSpec {
        method: "GET".into(),
        url: url.to_string(),
        headers: vec![("Range".into(), "bytes=0-1023".into())],
        body: None,
        timeout: Duration::from_secs(10),
        max_bytes: 4096,
    };
    let response = net::send(&ctx, &spec)?;
    if !matches!(response.status, 200 | 206) {
        return Err(MediaError::Custom {
            code: "UNSUPPORTED".into(),
            message: "该地址没有返回可用的媒体内容".into(),
            retryable: false,
        });
    }
    let ct = response.headers.get("content-type").cloned().unwrap_or_default().to_ascii_lowercase();
    if ct.starts_with("text/html") || ct.starts_with("application/json") {
        return Err(MediaError::Custom {
            code: "UNSUPPORTED".into(),
            message: "该地址是网页而不是直连媒体".into(),
            retryable: false,
        });
    }
    if ct.starts_with("video/") || ct.starts_with("audio/") || ct.contains("mpegurl") || ct.contains("dash+xml") {
        return Ok(());
    }
    let body = &response.body;
    if body.starts_with(b"#EXTM3U") || (body.len() > 12 && &body[4..8] == b"ftyp") {
        return Ok(());
    }
    Err(MediaError::Custom {
        code: "UNSUPPORTED".into(),
        message: "该地址未识别为直连媒体".into(),
        retryable: false,
    })
}

/// 独立 M3U / TXT 直播清单预览。
pub fn analyze_playlist(body: &[u8], base: Option<&url::Url>) -> Result<(Vec<String>, usize)> {
    let parsed = crate::iptv::parse::parse(body, base).map_err(|message| MediaError::Custom {
        code: "INVALID_PLAYLIST".into(),
        message,
        retryable: false,
    })?;
    let mut groups = Vec::new();
    for channel in &parsed.channels {
        let label = channel.group_label();
        if !groups.iter().any(|g: &String| g == label) {
            groups.push(label.to_string());
        }
        if groups.len() >= 64 {
            break;
        }
    }
    Ok((groups, parsed.channels.len()))
}

/// 验证一条直播地址：区分频道清单、单条 HLS 媒体清单与未知格式。
pub fn validate_live(
    policy: &NetworkPolicy,
    live: &TvBoxLiveSummary,
    cancel: &CancelToken,
    deadline: Instant,
) -> std::result::Result<(usize, Vec<String>), String> {
    if live.url.trim().is_empty() {
        return Err("直播地址为空".into());
    }
    let url = authorize_url(policy, live.url.trim()).map_err(|err| err.to_string())?;
    let mut headers = vec![("Accept".into(), "*/*".into())];
    if !live.ua.is_empty() {
        headers.push(("User-Agent".into(), live.ua.clone()));
    }
    if !live.referer.is_empty() {
        headers.push(("Referer".into(), live.referer.clone()));
    }
    let redirect_policy = policy.clone().with_public_redirects();
    let ctx = RequestContext { policy: &redirect_policy, cancel, deadline };
    let spec = HttpRequestSpec {
        method: "GET".into(),
        url: url.clone(),
        headers,
        body: None,
        timeout: Duration::from_secs(10),
        max_bytes: 4 * 1024 * 1024,
    };
    let response = net::send(&ctx, &spec).map_err(|err| err.to_string())?;
    if !(200..300).contains(&response.status) {
        return Err(format!("直播清单返回 HTTP {}", response.status));
    }
    let body = response.body.strip_prefix(&[0xEF, 0xBB, 0xBF][..]).unwrap_or(&response.body);
    let text = std::str::from_utf8(body).map_err(|_| "直播清单不是 UTF-8 文本".to_string())?;
    let trimmed = text.trim_start();
    if trimmed.starts_with('<') {
        return Err("收到网页而不是直播清单".into());
    }
    let base = url::Url::parse(&response.url).or_else(|_| url::Url::parse(&url)).ok();
    if trimmed.starts_with("#EXTM3U") {
        let has_live_channels = text.lines().any(|line| {
            let line = line.trim_start();
            line.starts_with("#EXTINF") && !line.starts_with("#EXTINF:0") && !line.starts_with("#EXTINF:1")
        });
        let has_media = text.lines().any(|line| {
            let line = line.trim_start();
            line.starts_with("#EXT-X-TARGETDURATION")
                || line.starts_with("#EXT-X-MEDIA-SEQUENCE")
                || line.starts_with("#EXT-X-STREAM-INF")
                || line.starts_with("#EXT-X-ENDLIST")
        });
        if has_live_channels {
            let (groups, count) = analyze_playlist(body, base.as_ref()).map_err(|err| err.to_string())?;
            return Ok((count, groups));
        }
        if has_media {
            return Err("这是单条 HLS 媒体清单，不是频道清单".into());
        }
        return Err("未知的 M3U 格式".into());
    }
    if text.lines().any(|line| line.contains(",#genre#")) {
        let (groups, count) = analyze_playlist(body, base.as_ref()).map_err(|err| err.to_string())?;
        return Ok((count, groups));
    }
    Err("未知的直播清单格式".into())
}

// —— XML（TVBox type 0） ——

#[derive(Debug, Default)]
struct XmlNode {
    tag: String,
    attrs: BTreeMap<String, String>,
    text: String,
    children: Vec<XmlNode>,
}

impl XmlNode {
    fn child(&self, name: &str) -> Option<&XmlNode> {
        self.children.iter().find(|c| c.tag == name)
    }
    fn child_text(&self, name: &str) -> Option<String> {
        let text = self.child(name)?.text.trim();
        (!text.is_empty()).then(|| text.to_string())
    }
}

fn parse_xml_tree(xml: &str) -> Result<XmlNode> {
    use quick_xml::events::Event;
    let lowered = xml.to_ascii_lowercase();
    if lowered.contains("<!doctype") || lowered.contains("<!entity") {
        return Err(MediaError::Custom {
            code: "UNSUPPORTED_XML".into(),
            message: "XML 包含外部声明，已拒绝解析".into(),
            retryable: false,
        });
    }
    let mut reader = quick_xml::Reader::from_str(xml);
    let mut stack: Vec<XmlNode> = vec![XmlNode { tag: "#root".into(), ..XmlNode::default() }];
    let mut events = 0usize;
    loop {
        events += 1;
        if events > 20_000 {
            return Err(invalid_response("XML 节点过多"));
        }
        match reader.read_event() {
            Ok(Event::Start(event)) => {
                let tag = event.local_name().as_ref().to_ascii_lowercase();
                let mut attrs = BTreeMap::new();
                for attr in event.attributes().flatten() {
                    let key = attr.key.local_name().as_ref().to_ascii_lowercase();
                    let value = attr
                        .normalized_value(quick_xml::XmlVersion::Implicit1_0)
                        .map(|v| v.into_owned())
                        .unwrap_or_default();
                    attrs.insert(key, value.chars().take(512).collect());
                }
                if stack.len() > 64 {
                    return Err(invalid_response("XML 嵌套过深"));
                }
                stack.push(XmlNode { tag, attrs, text: String::new(), children: Vec::new() });
            }
            Ok(Event::Empty(event)) => {
                let tag = event.local_name().as_ref().to_ascii_lowercase();
                let node = XmlNode { tag, ..XmlNode::default() };
                if let Some(parent) = stack.last_mut() {
                    if parent.children.len() < 5000 {
                        parent.children.push(node);
                    }
                }
            }
            Ok(Event::Text(event)) => {
                let text = event
                    .xml_content(quick_xml::XmlVersion::Explicit1_0)
                    .into_owned();
                if let Some(current) = stack.last_mut() {
                    if current.text.len() + text.len() < 1024 * 1024 {
                        current.text.push_str(&text);
                    }
                }
            }
            Ok(Event::CData(event)) => {
                if let Some(current) = stack.last_mut() {
                    let text = event.as_ref().to_string();
                    if current.text.len() + text.len() < 1024 * 1024 {
                        current.text.push_str(&text);
                    }
                }
            }
            Ok(Event::GeneralRef(event)) => {
                let raw = event.as_ref().to_string();
                let decoded = match event.resolve_char_ref() {
                    Ok(Some(ch)) => Some(ch.to_string()),
                    _ => match raw.as_str() {
                        "amp" => Some("&".into()),
                        "lt" => Some("<".into()),
                        "gt" => Some(">".into()),
                        "quot" => Some("\"".into()),
                        "apos" => Some("'".into()),
                        "nbsp" => Some(" ".into()),
                        _ => None,
                    },
                };
                if let (Some(text), Some(current)) = (decoded, stack.last_mut()) {
                    current.text.push_str(&text);
                }
            }
            Ok(Event::End(_)) => {
                if stack.len() > 1 {
                    let node = stack.pop().unwrap();
                    if let Some(parent) = stack.last_mut() {
                        if parent.children.len() < 5000 {
                            parent.children.push(node);
                        }
                    }
                }
            }
            Ok(Event::Decl(_)) | Ok(Event::PI(_)) | Ok(Event::Comment(_)) => {}
            Ok(Event::DocType(_)) => {
                return Err(MediaError::Custom {
                    code: "UNSUPPORTED_XML".into(),
                    message: "XML 包含 DTD，已拒绝解析".into(),
                    retryable: false,
                });
            }
            Ok(Event::Eof) => break,
            Err(_) => return Err(invalid_response("XML 结构无效")),
        }
    }
    Ok(stack.remove(0))
}

fn find_nodes<'a>(node: &'a XmlNode, tag: &str, out: &mut Vec<&'a XmlNode>) {
    if node.tag == tag {
        out.push(node);
    }
    for child in &node.children {
        find_nodes(child, tag, out);
    }
}

fn parse_xml_videos(xml: &str) -> Result<Vec<RawItem>> {
    let root = parse_xml_tree(xml)?;
    let mut videos = Vec::new();
    find_nodes(&root, "video", &mut videos);
    let mut out = Vec::new();
    for video in videos {
        let id = video
            .child_text("id")
            .or_else(|| video.child_text("vod_id"))
            .ok_or_else(|| invalid_response("XML 条目缺少 id"))?;
        let name = video
            .child_text("name")
            .or_else(|| video.child_text("title"))
            .or_else(|| video.child_text("vod_name"))
            .unwrap_or_default();
        if name.is_empty() {
            continue;
        }
        let pic = video.child_text("pic").or_else(|| video.child_text("vod_pic"));
        let remarks = video.child_text("dt").or_else(|| video.child_text("remarks"));
        let type_name = video.child_text("type");
        let year = video.child_text("year").and_then(|s| s.parse::<i32>().ok());
        let overview = strip_html(&video.child_text("des").or_else(|| video.child_text("content")).unwrap_or_default(), 65536);
        let mut xml_groups = Vec::new();
        if let Some(dl) = video.child("dl") {
            for dd in dl.children.iter().filter(|c| c.tag == "dd") {
                let flag = dd
                    .attrs
                    .get("flag")
                    .cloned()
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| format!("线路 {}", xml_groups.len() + 1));
                let text = dd.text.trim().to_string();
                if !text.is_empty() {
                    xml_groups.push((flag, text));
                }
            }
        }
        if xml_groups.is_empty() {
            if let Some(play) = video.child_text("play_url").or_else(|| video.child_text("url")) {
                xml_groups.push(("线路 1".into(), play));
            }
        }
        let groups = parse_play_groups("", "", &xml_groups);
        out.push(RawItem {
            id,
            name: name.chars().take(240).collect(),
            pic,
            remarks,
            type_name,
            year,
            overview: overview.filter(|s| !s.is_empty()),
            groups,
            searchable: true,
        });
        if out.len() > 1000 {
            break;
        }
    }
    Ok(out)
}

fn parse_xml_classes(xml: &str) -> Vec<(String, String)> {
    let Ok(root) = parse_xml_tree(xml) else { return Vec::new() };
    let mut nodes = Vec::new();
    find_nodes(&root, "ty", &mut nodes);
    if nodes.is_empty() {
        find_nodes(&root, "class", &mut nodes);
    }
    let mut out = Vec::new();
    for node in nodes {
        let id = node.attrs.get("id").cloned().or_else(|| node.child_text("id")).unwrap_or_default();
        let name = if node.text.trim().is_empty() {
            node.child_text("name").unwrap_or_default()
        } else {
            node.text.trim().to_string()
        };
        if !id.is_empty() && !name.is_empty() {
            out.push((id, name.chars().take(80).collect()));
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn classifies_tvbox_config_without_network() {
        let cfg = json!({
            "spider": "http://example.com/a.jpg;md5;abcd",
            "sites": [
                {"key": "csp1", "name": "爬虫", "type": 3, "api": "csp_Foo", "searchable": 1},
                {"key": "json1", "name": "接口", "type": 1, "api": "https://api.example.com/", "ext": {"a": 1}},
                {"key": "xml1", "name": "XML", "type": 0, "api": "http://xml.example.com/"}
            ],
            "lives": [
                {"name": "直播A", "type": 0, "url": "https://live.example.com/a.m3u"},
                {"name": "直播B", "type": 0, "url": "http://live.example.com/b.txt", "ua": "UA/1"}
            ],
            "parses": [{"name": "p1", "type": 0, "url": "https://parse.example.com"}]
        });
        let summary = analyze_config(&cfg).unwrap();
        assert!(summary.spider_present);
        assert!(summary.spider_declared_md5);
        assert_eq!(summary.sites.len(), 3);
        assert_eq!(summary.sites[0].status, "unsupported");
        assert!(summary.sites[0].reason.contains("外部爬虫"));
        assert_eq!(summary.sites[1].status, "supported");
        assert_eq!(summary.sites[1].ext_kind, "object");
        assert_eq!(summary.sites[2].status, "supported");
        assert!(summary.sites[2].http);
        assert_eq!(summary.lives.len(), 2);
        assert!(summary.lives[1].http);
        assert_eq!(summary.lives[1].ua, "UA/1");
        assert_eq!(summary.parse_count, 1);
    }

    #[test]
    fn rejects_oversized_site_list_and_unknown_json() {
        let sites: Vec<Value> = (0..501).map(|i| json!({"key": format!("k{i}"), "type": 1, "api": "https://x.test/"})).collect();
        let cfg = json!({"sites": sites});
        assert!(analyze_config(&cfg).unwrap_err().to_string().contains("500"));
        assert!(analyze_config(&json!({"hello": 1})).unwrap_err().to_string().contains("TVBox"));
    }

    #[test]
    fn parses_json_and_xml_items_into_groups() {
        let value = json!({"list": [{
            "vod_id": 42, "vod_name": "示例剧", "vod_pic": "https://img.example.com/a.jpg",
            "vod_remarks": "更新至2集", "type_name": "连续剧",
            "vod_play_from": "线路A$$$线路B",
            "vod_play_url": "第1集$https://a.example.com/1.m3u8#第2集$https://a.example.com/2.m3u8$$$第1集$https://b.example.com/1.mp4"
        }]});
        let site = TvBoxSiteConfig { key: "s".into(), name: "s".into(), api: "https://api.example.com/".into(), site_type: 1, http: false, searchable: true, quick_search: false, ext_kind: "none".into() };
        let raw = raw_item_from_json(&value["list"][0], &site).unwrap();
        assert_eq!(raw.id, "42");
        assert_eq!(raw.groups.len(), 2);
        assert_eq!(raw.groups[0].episodes.len(), 2);
        assert_eq!(raw.groups[1].episodes[0].url, "https://b.example.com/1.mp4");

        let xml = r#"<rss><list><video><id>7</id><name>XML剧</name><pic>https://img.example.com/x.jpg</pic><type>连续剧</type><des>简介 &amp; 更多</des><dl><dd flag="线路X">第1集$https://cdn.example.com/1.m3u8#第2集$https://cdn.example.com/2.m3u8</dd></dl></video></list></rss>"#;
        let videos = parse_xml_videos(xml).unwrap();
        assert_eq!(videos.len(), 1);
        assert_eq!(videos[0].id, "7");
        assert!(videos[0].overview.as_deref().unwrap().contains("简介 & 更多"));
        assert_eq!(videos[0].groups[0].episodes.len(), 2);
        assert!(parse_xml_videos("<!DOCTYPE x SYSTEM \"http://evil/\"><rss/>").is_err());
    }

    #[test]
    fn media_url_must_not_be_webpage() {
        assert!(is_direct_media_url("https://cdn.example.com/a.m3u8?x=1"));
        assert!(!is_direct_media_url("https://www.example.com/play/123.html"));
    }
}
