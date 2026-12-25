//! 导入输入识别、分型、预览与暂存。
//!
//! 识别顺序（按字节）：已知加密头 → 严格 UTF-8/BOM → JSON 对象分型 →
//! M3U/TXT → 受限 JS 注册 → HTML / 未知封装错误。JSON 永不交给 JS 执行；
//! 未知字节不试跑；脚本注册在无网络、无存储、无浏览器的沙箱里完成，限一个定义。

use std::collections::BTreeSet;

use base64::Engine as _;
use base64::engine::general_purpose::STANDARD as B64_STD;
use serde_json::{json, Value};
use zeroize::Zeroizing;

use crate::custom::crypto::{
    self, FormatCode, HEADER_LEN, MAX_PLAIN_BYTES, MAX_SOURCE_BYTES, TAG_LEN,
};
use crate::custom::js::{self, REGISTER_TIMEOUT};
use crate::custom::net;
use crate::custom::store::{
    self, AssetManifest, PlaylistSummary, SettingsField, TvBoxSummary,
};
use crate::custom::tvbox;
use crate::custom::dvplayer;
use crate::custom::protocol;
use crate::error::{MediaError, Result};

/// 外层密文还包含认证标签、容器头、签名和图标；解密后的源另行限制。
pub const MAX_INPUT_BYTES: usize = MAX_PLAIN_BYTES + HEADER_LEN + TAG_LEN;

#[derive(Clone, Debug)]
pub struct Analysis {
    pub manifest: AssetManifest,
    /// 要写入磁盘的原始包字节：明文源写原文，加密包只保留密文。
    pub package: Vec<u8>,
    /// 识别/注册用的原文（加密包解密后的明文；只在内存中，调用方不落盘）。
    pub source_bytes: Vec<u8>,
    /// 响应的实际类型：json/html/script/playlist/hex-wrapper/binary/unknown。
    pub response_type: String,
    /// 加密包是否有发布者签名段。
    pub signature_present: bool,
    /// 加密包内嵌的可选图标；仅支持 PNG，最多 128 KiB。
    pub icon: Vec<u8>,
}

#[derive(Debug)]
pub enum Outcome {
    /// 加密包尚未提供密钥：只报告文件本身，不尝试解密。
    Locked { fingerprint: String, size: usize },
    Ready(Analysis),
}

/// 按字节识别并建立 manifest。`key` 只用于 DVENC 解密，不解密明文源时不触碰。
pub fn analyze_input(
    input_name: &str,
    bytes: &[u8],
    key: Option<&Zeroizing<String>>,
    allow_http: bool,
    user_agent: String,
    source_url: Option<String>,
    etag: Option<String>,
    last_modified: Option<String>,
    base_url: Option<&str>,
) -> Result<Outcome> {
    if bytes.is_empty() {
        return Err(config_error("导入内容为空"));
    }
    if bytes.len() > MAX_INPUT_BYTES {
        return Err(MediaError::Custom {
            code: "INPUT_TOO_LARGE".into(),
            message: "导入包超过大小上限".into(),
            retryable: false,
        });
    }
    let encrypted = crypto::looks_encrypted(bytes);
    let builtin = if encrypted && key.is_none() { crypto::builtin_key_text() } else { None };
    let effective_key = key.or(builtin.as_ref());
    let (package, source_bytes, signature_present, icon) = if encrypted {
        let Some(key_text) = effective_key else {
            return Ok(Outcome::Locked {
                fingerprint: store::sha256_hex(bytes),
                size: bytes.len(),
            });
        };
        let parsed_key = crypto::parse_key(key_text)?;
        let opened = crypto::open_container(bytes, &parsed_key)?;
        (bytes.to_vec(), opened.bytes.to_vec(), !opened.signature.is_empty(), opened.icon)
    } else {
        (bytes.to_vec(), bytes.to_vec(), false, Vec::new())
    };
    if !icon.is_empty() {
        validate_icon(&icon)?;
    }
    let icon_png = if icon.is_empty() { None } else { Some(B64_STD.encode(&icon)) };
    if source_bytes.len() > MAX_SOURCE_BYTES {
        return Err(MediaError::Custom {
            code: "INPUT_TOO_LARGE".into(),
            message: "源内容超过 5 MiB 上限".into(),
            retryable: false,
        });
    }
    let fingerprint = store::sha256_hex(&source_bytes);

    let stripped = source_bytes.strip_prefix(&[0xEF, 0xBB, 0xBF][..]).unwrap_or(&source_bytes);
    let text = std::str::from_utf8(stripped).map_err(|_| unknown_wrapper())?;
    if text.trim().is_empty() {
        return Err(config_error("导入文本为空"));
    }
    let trimmed = text.trim_start();

    let mut manifest = AssetManifest {
        asset_id: String::new(),
        fingerprint,
        encrypted,
        container_version: if encrypted { bytes.get(5).copied().unwrap_or(0) } else { 0 },
        schema: 0,
        revision: 0,
        signature_present,
        icon_png,
        trust: if signature_present {
            "signed-unverified".into()
        } else if encrypted {
            "encrypted-local".into()
        } else {
            "unsigned".into()
        },
        source_url: source_url.unwrap_or_default(),
        user_agent,
        etag,
        last_modified,
        fetched_at_ms: store::now_ms(),
        ..AssetManifest::default()
    };

    // 1) JSON 对象分型
    if trimmed.starts_with('{') || trimmed.starts_with('[') {
        let value: Value = serde_json::from_str(trimmed).map_err(|_| MediaError::Custom {
            code: "INVALID_CONFIG".into(),
            message: "JSON 配置解析失败".into(),
            retryable: false,
        })?;
        let value = match base_url {
            Some(base) => resolve_relative_urls(value, base)?,
            None => value,
        };
        let obj = value.as_object().ok_or_else(|| MediaError::Custom {
            code: "INVALID_CONFIG".into(),
            message: "JSON 配置顶层不是对象".into(),
            retryable: false,
        })?;
        if !obj.contains_key("sites") && !obj.contains_key("urls") && !obj.contains_key("lives") {
            return Err(MediaError::Custom {
                code: "UNSUPPORTED_CONFIG".into(),
                message: "JSON 不是可识别的 TVBox 配置".into(),
                retryable: false,
            });
        }
        let summary = tvbox::analyze_config(&value)?;
        let display = display_name_for(input_name, source_url_host(manifest.source_url.as_str()).as_deref(), "TVBox 配置");
        let mut hosts = BTreeSet::new();
        collect_tvbox_hosts(&summary, &mut hosts);
        let http = summary.sites.iter().any(|s| s.http)
            || summary.lives.iter().any(|l| l.http)
            || summary.warehouses.iter().any(|w| w.url.to_ascii_lowercase().starts_with("http://"));
        manifest.format = "tvbox".into();
        manifest.source_format_code = FormatCode::TvBoxJson as u8;
        manifest.display_name = display;
        manifest.version = "tvbox".into();
        manifest.api = "tvbox".into();
        manifest.allow_http_declared = http;
        manifest.permissions.domains = hosts.iter().cloned().collect();
        manifest.permissions.capabilities = vec!["html".into(), "http".into()];
        manifest.permissions.http = http;
        manifest.allowed_hosts = hosts.into_iter().collect();
        manifest.tvbox = Some(summary);
        manifest.settings_fields = Vec::new();
        return Ok(Outcome::Ready(Analysis {
            manifest,
            package,
            source_bytes,
            response_type: "json".into(),
            signature_present,
            icon,
        }));
    }

    // 2) M3U / TXT 直播清单
    if trimmed.starts_with("#EXTM3U") || text.lines().any(|line| line.contains(",#genre#")) {
        let base = base_url.and_then(|base| url::Url::parse(base).ok());
        let parsed = crate::iptv::parse::parse(&source_bytes, base.as_ref()).map_err(|message| {
            MediaError::Custom {
                code: "INVALID_PLAYLIST".into(),
                message,
                retryable: false,
            }
        })?;
        let mut groups = Vec::new();
        let mut hosts = BTreeSet::new();
        let mut http = false;
        for channel in &parsed.channels {
            let label = channel.group_label();
            if !groups.iter().any(|g: &String| g == label) && groups.len() < 64 {
                groups.push(label.to_string());
            }
            if let Some(host) = net::host_of(&channel.url) {
                if hosts.len() < 512 {
                    hosts.insert(host);
                }
            }
            if channel.url.to_ascii_lowercase().starts_with("http://") {
                http = true;
            }
        }
        manifest.format = "playlist".into();
        manifest.source_format_code = FormatCode::PlaylistText as u8;
        manifest.display_name = display_name_for(input_name, source_url_host(manifest.source_url.as_str()).as_deref(), "直播清单");
        manifest.permissions.domains = hosts.iter().cloned().collect();
        manifest.permissions.capabilities = vec!["http".into(), "media".into()];
        manifest.permissions.http = http;
        manifest.allowed_hosts = hosts.into_iter().collect();
        manifest.playlist = Some(PlaylistSummary {
            channel_count: parsed.channels.len(),
            groups,
            tvg_urls: parsed.tvg_urls,
        });
        return Ok(Outcome::Ready(Analysis {
            manifest,
            package,
            source_bytes,
            response_type: "playlist".into(),
            signature_present,
            icon,
        }));
    }

    // 3) HTML 与未知封装
    let lower = trimmed.chars().take(2048).collect::<String>().to_ascii_lowercase();
    if lower.starts_with("<!doctype") || lower.starts_with("<html") || lower.starts_with("<head") || lower.starts_with("<?xml") {
        return Err(MediaError::Custom {
            code: "HTML_NOT_CONFIG".into(),
            message: "收到网页或 XML 文档，未找到可读的站点配置".into(),
            retryable: false,
        });
    }
    if looks_like_hex_wrapper(trimmed) {
        return Err(MediaError::Custom {
            code: "UNSUPPORTED_WRAPPER".into(),
            message: "收到未支持的封装，未找到可读的站点配置".into(),
            retryable: false,
        });
    }

    // 4) 受限 JS 注册：只接受统一 DVPlayer 定义
    let looks_js = trimmed.contains("registerSource(")
        || (trimmed.contains("function ") && (trimmed.contains("=>") || trimmed.contains("const ") || trimmed.contains("var ")))
        || trimmed.contains("=> {");
    if looks_js {
        let registered = js::inspect_registration(&source_bytes, REGISTER_TIMEOUT)?;
        let definition = dvplayer::parse_definition(&registered.definition)?;
        let mut hosts: BTreeSet<String> = if definition.schema == protocol::SCHEMA_V2 {
            definition.permissions.domains.iter().cloned().collect()
        } else {
            net::extract_hosts(trimmed).into_iter().collect()
        };
        if definition.schema != protocol::SCHEMA_V2 {
            add_settings_default_hosts(&definition.settings_fields, &mut hosts);
        }
        let http = if definition.schema == protocol::SCHEMA_V2 {
            definition.permissions.http
        } else {
            trimmed.contains("http://")
        };
        manifest.format = "dvplayer".into();
        manifest.source_format_code = FormatCode::DvPlayerJs as u8;
        manifest.display_name = definition.name.clone();
        manifest.version = definition.version.clone();
        manifest.author = definition.publisher.clone();
        manifest.definition_id = definition.id.clone();
        manifest.api = "dvplayer".into();
        manifest.schema = definition.schema;
        manifest.revision = definition.revision;
        manifest.features = definition.features.clone();
        manifest.requires = definition.capabilities.clone();
        manifest.allow_http_declared = definition.schema == protocol::SCHEMA_V2 && definition.permissions.http;
        if definition.schema == protocol::SCHEMA_V2 {
            manifest.permissions = definition.permissions.clone();
            manifest.allowed_hosts = definition.permissions.domains.clone();
        } else {
            manifest.permissions.domains = hosts.iter().cloned().collect();
            manifest.permissions.capabilities = definition.capabilities.clone();
            manifest.permissions.unsupported = definition.unsupported.clone();
            manifest.permissions.http = http;
            manifest.allowed_hosts = hosts.into_iter().collect();
        }
        manifest.settings_fields = definition.settings_fields.clone();
        let _ = allow_http;
        return Ok(Outcome::Ready(Analysis {
            manifest,
            package,
            source_bytes,
            response_type: "script".into(),
            signature_present,
            icon,
        }));
    }

    // 5) 未知封装
    Err(unknown_wrapper())
}

fn validate_icon(bytes: &[u8]) -> Result<()> {
    const PNG: &[u8] = b"\x89PNG\r\n\x1a\n";
    if bytes.len() < PNG.len() + 12 || !bytes.starts_with(PNG) || !bytes.ends_with(b"IEND\xaeB`\x82") {
        return Err(MediaError::Custom {
            code: "INVALID_ICON".into(),
            message: "内嵌图标不是有效 PNG 或已损坏".into(),
            retryable: false,
        });
    }
    Ok(())
}

fn config_error(message: &str) -> MediaError {
    MediaError::Custom {
        code: "INVALID_CONFIG".into(),
        message: message.to_string(),
        retryable: false,
    }
}

fn unknown_wrapper() -> MediaError {
    MediaError::Custom {
        code: "UNKNOWN_WRAPPER".into(),
        message: "收到未支持的封装，未找到可读的站点配置".into(),
        retryable: false,
    }
}

fn looks_like_hex_wrapper(text: &str) -> bool {
    let compact: Vec<u8> = text.bytes().filter(|b| !b.is_ascii_whitespace()).collect();
    compact.len() >= 64
        && compact.len() % 2 == 0
        && compact.iter().all(|b| b.is_ascii_hexdigit())
}

fn display_name_for(input_name: &str, host: Option<&str>, fallback: &str) -> String {
    let name = input_name.trim();
    if !name.is_empty() {
        let base = name.rsplit('/').next().unwrap_or(name);
        let stem = base
            .trim_end_matches(".enc")
            .trim_end_matches(".json")
            .trim_end_matches(".js")
            .trim_end_matches(".txt")
            .trim_end_matches(".m3u")
            .trim_end_matches(".m3u8");
        if !stem.is_empty() && stem.len() <= 80 {
            return stem.to_string();
        }
    }
    if let Some(host) = host {
        if !host.is_empty() {
            return host.to_string();
        }
    }
    fallback.to_string()
}

fn source_url_host(url: &str) -> Option<String> {
    if url.is_empty() {
        return None;
    }
    net::host_of(url)
}

fn settings_hosts(fields: &[SettingsField], _value: &Value) -> Vec<String> {
    let mut out = Vec::new();
    for field in fields {
        if field.kind == "url" {
            if let Some(text) = field.default.as_str() {
                if let Some(host) = net::host_of(text.trim()) {
                    out.push(host);
                }
            }
        }
    }
    out
}

fn add_settings_default_hosts(fields: &[SettingsField], hosts: &mut BTreeSet<String>) {
    for host in settings_hosts(fields, &Value::Null) {
        hosts.insert(host);
    }
}

fn collect_tvbox_hosts(summary: &TvBoxSummary, hosts: &mut BTreeSet<String>) {
    for warehouse in &summary.warehouses {
        if !warehouse.host.is_empty() {
            hosts.insert(warehouse.host.clone());
        }
    }
    for site in &summary.sites {
        if site.status == "supported" {
            if let Some(host) = net::host_of(&site.api) {
                hosts.insert(host);
            }
        }
    }
    for live in &summary.lives {
        if live.status == "validate" {
            if let Some(host) = net::host_of(&live.url) {
                hosts.insert(host);
            }
        }
    }
}

/// 把在线配置里的相对链接按最终响应 URL 解析。只处理明确的数据字段，不碰
/// `spider/jar/ext/parses` 等不加载的内容。
pub fn resolve_relative_urls(value: Value, base: &str) -> Result<Value> {
    let mut value = value;
    let Some(obj) = value.as_object_mut() else { return Ok(value) };
    if let Some(urls) = obj.get_mut("urls").and_then(Value::as_array_mut) {
        for item in urls {
            resolve_field_url(item, None, base, true);
        }
    }
    if let Some(sites) = obj.get_mut("sites").and_then(Value::as_array_mut) {
        for site in sites {
            let api = site
                .as_object()
                .and_then(|map| map.get("api"))
                .and_then(Value::as_str)
                .map(|s| s.to_string());
            if let Some(api) = api {
                if !api.to_ascii_lowercase().starts_with("csp_") {
                    resolve_field_url(site, Some("api"), base, false);
                }
            }
        }
    }
    if let Some(lives) = obj.get_mut("lives").and_then(Value::as_array_mut) {
        for live in lives {
            resolve_field_url(live, Some("url"), base, false);
        }
    }
    Ok(value)
}

fn resolve_field_url(item: &mut Value, field: Option<&str>, base: &str, warehouse_string: bool) {
    let resolve = |raw: &str| -> Option<String> {
        let trimmed = raw.trim();
        if trimmed.is_empty() || trimmed.to_ascii_lowercase().starts_with("csp_") {
            return None;
        }
        if url::Url::parse(trimmed).is_ok() {
            return None;
        }
        net::resolve_url(trimmed, Some(base)).ok()
    };
    match field {
        None => {
            if let Value::Object(map) = item {
                if let Some(url) = map.get("url").and_then(Value::as_str).and_then(resolve) {
                    map.insert("url".into(), Value::String(url));
                }
            } else if warehouse_string {
                if let Value::String(text) = &*item {
                    if let Some(url) = resolve(text) {
                        *item = Value::String(url);
                    }
                }
            }
        }
        Some(name) => {
            if let Value::Object(map) = item {
                if let Some(url) = map.get(name).and_then(Value::as_str).and_then(resolve) {
                    map.insert(name.into(), Value::String(url));
                }
            }
        }
    }
}

/// 预览响应（不含密钥/明文脚本）。
pub fn preview_json(meta: &store::StagingMeta, stage_id: &str, response_type: &str) -> Value {
    let manifest = &meta.manifest;
    let mut out = store::public_manifest(manifest);
    out["stagingId"] = json!(stage_id);
    out["inputName"] = json!(meta.input_name);
    // 能进入暂存说明密钥已接受；缺密钥的锁定响应在 api::preview 里单独给出
    // `needsKey: true`。这里固定 false，避免界面把「已解锁的加密来源」当成锁定。
    out["needsKey"] = json!(false);
    out["responseType"] = json!(response_type);
    out["canConfirm"] = json!(can_confirm(manifest));
    out["permissions"] = json!({
        "domains": manifest.permissions.domains,
        "mediaDomains": manifest.permissions.media_domains,
        "imageDomains": manifest.permissions.image_domains,
        "capabilities": manifest.permissions.capabilities,
        "optionalCapabilities": manifest.permissions.optional_capabilities,
        "unsupported": manifest.permissions.unsupported,
        "requiredUnsupported": manifest.permissions.required_unsupported,
        "http": manifest.permissions.http,
    });
    if let Some(tvbox) = &manifest.tvbox {
        let sites: Vec<Value> = tvbox
            .sites
            .iter()
            .enumerate()
            .map(|(index, site)| {
                json!({
                    "index": index,
                    "key": site.key,
                    "name": site.name,
                    "type": site.site_type,
                    "api": if site.status == "supported" { site.api.clone() } else { site.api.chars().take(120).collect() },
                    "extKind": site.ext_kind,
                    "status": site.status,
                    "reason": site.reason,
                    "searchable": site.searchable,
                    "quickSearch": site.quick_search,
                    "filterable": site.filterable,
                    "http": site.http,
                })
            })
            .collect();
        let lives: Vec<Value> = tvbox
            .lives
            .iter()
            .enumerate()
            .map(|(index, live)| {
                let host = net::host_of(&live.url).unwrap_or_default();
                json!({
                    "index": index,
                    "name": live.name,
                    "type": live.live_type,
                    "status": live.status,
                    "reason": live.reason,
                    "http": live.http,
                    "urlHost": host,
                    "hasUa": !live.ua.is_empty(),
                })
            })
            .collect();
        let warehouses: Vec<Value> = tvbox
            .warehouses
            .iter()
            .enumerate()
            .map(|(index, warehouse)| {
                json!({ "index": index, "name": warehouse.name, "host": warehouse.host })
            })
            .collect();
        out["tvbox"] = json!({
            "warehouses": warehouses,
            "sites": sites,
            "lives": lives,
            "counts": {
                "sites": tvbox.sites.len(),
                "supportedSites": tvbox.sites.iter().filter(|s| s.status == "supported").count(),
                "unsupportedSites": tvbox.sites.iter().filter(|s| s.status != "supported").count(),
                "lives": tvbox.lives.len(),
                "parses": tvbox.parse_count,
            },
            "spiderPresent": tvbox.spider_present,
            "spiderDeclaredMd5": tvbox.spider_declared_md5,
        });
        // 多仓配置没有站点时，UI 先让用户选择仓库，再调用 selectWarehouse。
        if !tvbox.warehouses.is_empty() && tvbox.sites.is_empty() {
            out["canConfirm"] = json!(false);
            out["requiresWarehouseSelection"] = json!(true);
        }
    }
    if let Some(playlist) = &manifest.playlist {
        out["playlist"] = json!({
            "channelCount": playlist.channel_count,
            "groups": playlist.groups,
            "tvgUrls": playlist.tvg_urls.len(),
            "localFileOnly": manifest.source_url.is_empty(),
        });
    }
    out
}

pub fn can_confirm(manifest: &AssetManifest) -> bool {
    match manifest.format.as_str() {
        "dvplayer" => {
            match manifest.schema {
                1 => true,
                protocol::SCHEMA_V2 => {
                    manifest.revision >= 1
                        && manifest.revision <= protocol::REVISION_V2
                        && manifest.permissions.required_unsupported.is_empty()
                }
                _ => false,
            }
        }
        "tvbox" => manifest
            .tvbox
            .as_ref()
            .map(|tvbox| {
                tvbox.sites.iter().any(|s| s.status == "supported")
                    || tvbox.lives.iter().any(|l| l.status == "validate")
            })
            .unwrap_or(false),
        "playlist" => !manifest.source_url.is_empty(),
        _ => false,
    }
}

/// 校验设置字段值的类型与边界，返回只含声明键的表。
pub fn validate_settings(fields: &[SettingsField], provided: &serde_json::Map<String, Value>) -> Result<std::collections::BTreeMap<String, Value>> {
    let mut out = std::collections::BTreeMap::new();
    for field in fields {
        let value = match provided.get(&field.key) {
            Some(value) => value.clone(),
            None => field.default.clone(),
        };
        let checked = match field.kind.as_str() {
            "url" => {
                let value = value.as_str().map(str::trim).unwrap_or("");
                if value.is_empty() {
                    if field.required {
                        return Err(MediaError::Custom {
                            code: "INVALID_SETTINGS".into(),
                            message: format!("设置项「{}」不能为空", field.label),
                            retryable: false,
                        });
                    }
                    Value::String(String::new())
                } else {
                    let parsed = url::Url::parse(value).map_err(|_| MediaError::Custom {
                        code: "INVALID_SETTINGS".into(),
                        message: format!("设置项「{}」不是有效 URL", field.label),
                        retryable: false,
                    })?;
                    if !matches!(parsed.scheme(), "http" | "https") || parsed.username() != "" {
                        return Err(MediaError::Custom {
                            code: "INVALID_SETTINGS".into(),
                            message: format!("设置项「{}」需要 http(s) 地址", field.label),
                            retryable: false,
                        });
                    }
                    Value::String(parsed.to_string())
                }
            }
            "number" => {
                let number = match &value {
                    Value::Number(n) => n.as_f64(),
                    Value::String(s) => s.trim().parse::<f64>().ok(),
                    _ => None,
                }
                .ok_or_else(|| MediaError::Custom {
                    code: "INVALID_SETTINGS".into(),
                    message: format!("设置项「{}」需要数字", field.label),
                    retryable: false,
                })?;
                if !number.is_finite() {
                    return Err(MediaError::Custom {
                        code: "INVALID_SETTINGS".into(),
                        message: format!("设置项「{}」数字无效", field.label),
                        retryable: false,
                    });
                }
                if let Some(min) = field.min {
                    if number < min {
                        return Err(MediaError::Custom {
                            code: "INVALID_SETTINGS".into(),
                            message: format!("设置项「{}」低于最小值 {}", field.label, min),
                            retryable: false,
                        });
                    }
                }
                if let Some(max) = field.max {
                    if number > max {
                        return Err(MediaError::Custom {
                            code: "INVALID_SETTINGS".into(),
                            message: format!("设置项「{}」超过最大值 {}", field.label, max),
                            retryable: false,
                        });
                    }
                }
                json!(number)
            }
            "bool" => match &value {
                Value::Bool(flag) => Value::Bool(*flag),
                Value::String(s) if matches!(s.trim().to_ascii_lowercase().as_str(), "1" | "true" | "yes") => Value::Bool(true),
                Value::String(s) if matches!(s.trim().to_ascii_lowercase().as_str(), "0" | "false" | "no") => Value::Bool(false),
                _ => {
                    return Err(MediaError::Custom {
                        code: "INVALID_SETTINGS".into(),
                        message: format!("设置项「{}」需要布尔值", field.label),
                        retryable: false,
                    });
                }
            },
            "select" => {
                let allowed = field.options.iter().any(|opt| opt.value == value || opt.value.as_str() == value.as_str());
                if value.is_null() || !allowed {
                    return Err(MediaError::Custom {
                        code: "INVALID_SETTINGS".into(),
                        message: format!("设置项「{}」不在可选值中", field.label),
                        retryable: false,
                    });
                }
                value
            }
            _ => {
                let text = value.as_str().map(|s| s.to_string()).unwrap_or_default();
                if text.len() > 2048 {
                    return Err(MediaError::Custom {
                        code: "INVALID_SETTINGS".into(),
                        message: format!("设置项「{}」过长", field.label),
                        retryable: false,
                    });
                }
                Value::String(text)
            }
        };
        out.insert(field.key.clone(), checked);
    }
    Ok(out)
}

/// 校验一个 Base64（或 URL-safe）字符串解码后的字节是否像文本源；
/// 供在线订阅预览描述响应类型（不泄露正文）。
pub fn response_type_hint(bytes: &[u8]) -> &'static str {
    if crypto::looks_encrypted(bytes) {
        return "encrypted";
    }
    let body = bytes.strip_prefix(&[0xEF, 0xBB, 0xBF][..]).unwrap_or(bytes);
    if body.contains(&0) {
        return "binary";
    }
    let Ok(text) = std::str::from_utf8(body) else { return "binary" };
    let trimmed = text.trim_start();
    if trimmed.starts_with('{') || trimmed.starts_with('[') {
        "json"
    } else if trimmed.to_ascii_lowercase().starts_with("<!doctype") || trimmed.to_ascii_lowercase().starts_with("<html") {
        "html"
    } else if trimmed.starts_with("#EXTM3U") || text.lines().any(|l| l.contains(",#genre#")) {
        "playlist"
    } else if looks_like_hex_wrapper(trimmed) {
        "hex-wrapper"
    } else if trimmed.contains("registerSource") || trimmed.contains("function ") {
        "script"
    } else if trimmed.starts_with('<') {
        "xml"
    } else {
        "text"
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn v2_confirmation_blocks_unsupported_revisions_and_required_capabilities() {
        let mut manifest = AssetManifest {
            format: "dvplayer".into(),
            schema: protocol::SCHEMA_V2,
            revision: protocol::REVISION_V2,
            ..AssetManifest::default()
        };
        assert!(can_confirm(&manifest));
        manifest.permissions.required_unsupported = vec!["missing".into()];
        assert!(!can_confirm(&manifest));
        manifest.permissions.required_unsupported.clear();
        manifest.revision = protocol::REVISION_V2 + 1;
        assert!(!can_confirm(&manifest));
        manifest.revision = 0;
        assert!(!can_confirm(&manifest));
        manifest.revision = -1;
        assert!(!can_confirm(&manifest));
        manifest.revision = protocol::REVISION_V2;
        manifest.schema = protocol::SCHEMA_V2 + 1;
        assert!(!can_confirm(&manifest));
        manifest.schema = 0;
        assert!(!can_confirm(&manifest));

        let legacy: AssetManifest = serde_json::from_str(r#"{"format":"dvplayer"}"#).unwrap();
        assert_eq!(legacy.schema, 1);
        assert!(can_confirm(&legacy));
    }

    #[test]
    fn detects_tvbox_json_m3u_and_html_unknown() {
        let tv = serde_json::to_vec(&json!({
            "sites": [{"key":"a","name":"A","type":3,"api":"csp_Foo"}],
            "lives": [{"name":"L","type":0,"url":"https://live.example.com/a.m3u"}]
        })).unwrap();
        let outcome = analyze_input("sample.json", &tv, None, false, String::new(), None, None, None, None).unwrap();
        let Outcome::Ready(analysis) = outcome else { panic!() };
        assert_eq!(analysis.manifest.format, "tvbox");
        assert_eq!(analysis.response_type, "json");
        assert_eq!(analysis.manifest.permissions.domains, vec!["live.example.com".to_string()]);
        assert!(analysis.manifest.tvbox.as_ref().unwrap().sites[0].reason.contains("外部爬虫"));

        let m3u = b"#EXTM3U\n#EXTINF:-1 group-title=\"A\",One\nhttps://live.example.com/1.m3u8\n";
        let outcome = analyze_input("live.m3u", m3u, None, false, String::new(), None, None, None, None).unwrap();
        let Outcome::Ready(analysis) = outcome else { panic!() };
        assert_eq!(analysis.manifest.format, "playlist");
        assert_eq!(analysis.manifest.playlist.as_ref().unwrap().channel_count, 1);

        let txt = "央视,#genre#\nCCTV1,https://live.example.com/cctv1.m3u8\n".as_bytes();
        let outcome = analyze_input("live.txt", txt, None, false, String::new(), None, None, None, None).unwrap();
        let Outcome::Ready(analysis) = outcome else { panic!() };
        assert_eq!(analysis.manifest.format, "playlist");
        assert_eq!(analysis.manifest.playlist.as_ref().unwrap().channel_count, 1);
        assert!(analysis.manifest.playlist.as_ref().unwrap().groups.contains(&"央视".to_string()));

        let html = b"<!doctype html><html><title>x</title></html>";
        let err = analyze_input("x", html, None, false, String::new(), None, None, None, None).unwrap_err();
        assert_eq!(err.to_string(), "收到网页或 XML 文档，未找到可读的站点配置");

        let err = analyze_input("x", &[b'0'; 128], None, false, String::new(), None, None, None, None).unwrap_err();
        assert!(err.to_string().contains("未支持的封装"));
    }

    #[test]
    fn relative_urls_resolve_only_data_fields() {
        let value = json!({
            "sites": [{"key":"s1","type":1,"api":"/api.php/provide/vod/","ext":"relative-ext"},{"key":"s2","type":3,"api":"csp_X"}],
            "lives": [{"name":"L","url":"live/list.m3u"}],
            "urls": [{"name":"仓库","url":"sub/config.json"}, "/sub2.json"],
            "spider": "relative-spider.jar"
        });
        let resolved = resolve_relative_urls(value, "https://cfg.example.com/dir/config.json").unwrap();
        assert_eq!(resolved["sites"][0]["api"], "https://cfg.example.com/api.php/provide/vod/");
        assert_eq!(resolved["sites"][0]["ext"], "relative-ext");
        assert_eq!(resolved["sites"][1]["api"], "csp_X");
        assert_eq!(resolved["lives"][0]["url"], "https://cfg.example.com/dir/live/list.m3u");
        assert_eq!(resolved["urls"][0]["url"], "https://cfg.example.com/dir/sub/config.json");
        assert_eq!(resolved["urls"][1], "https://cfg.example.com/sub2.json");
        assert_eq!(resolved["spider"], "relative-spider.jar");
    }

    #[test]
    fn settings_validation_checks_bounds_and_urls() {
        let fields = vec![
            SettingsField {
                key: "site".into(), label: "站点".into(), kind: "url".into(), required: true,
                default: json!("https://example.com/"), help: String::new(), min: None, max: None,
                step: None, options: vec![],
            },
            SettingsField {
                key: "timeout".into(), label: "超时".into(), kind: "number".into(), required: false,
                default: json!(20), help: String::new(), min: Some(5.0), max: Some(35.0),
                step: Some(1.0), options: vec![],
            },
        ];
        let mut provided = serde_json::Map::new();
        provided.insert("site".into(), json!("ftp://bad/"));
        assert!(validate_settings(&fields, &provided).is_err());
        provided.insert("site".into(), json!("https://ok.example.com/"));
        provided.insert("timeout".into(), json!(40));
        assert!(validate_settings(&fields, &provided).is_err());
        provided.insert("timeout".into(), json!(10));
        let checked = validate_settings(&fields, &provided).unwrap();
        assert_eq!(checked["timeout"], json!(10.0));
    }

    #[test]
    fn response_type_hints() {
        assert_eq!(response_type_hint(b"{\"a\":1}"), "json");
        assert_eq!(response_type_hint(b"<!doctype html>"), "html");
        assert_eq!(response_type_hint(b"#EXTM3U"), "playlist");
        assert_eq!(response_type_hint(&vec![b'0'; 128]), "hex-wrapper");
        assert_eq!(response_type_hint(b"plain text"), "text");
        assert_eq!(response_type_hint(&vec![0u8; 10]), "binary");
    }
}
