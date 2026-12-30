//! 已有 DVPlayer 单文件 JS 源的宿主适配。
//!
//! 契约（参考 `docs/architecture.md`）：
//! `dvplayer.registerSource({schema:1,id,name,version,publisher,capabilities,libraries,list,search,detail,children,play,media})`；
//! 方法收到 `env.settings` 与请求对象；`http.request` 为 Promise，二进制走 Base64；
//! 存储按实例隔离；`media.playlist/media.request` 仅在有动态清单/分片时使用。

use std::collections::{BTreeMap, HashSet};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use serde_json::{json, Map, Value};

use crate::custom::codec;
use crate::custom::js::{JsInstance, NORMAL_TIMEOUT, PLAY_TIMEOUT, PROBE_TIMEOUT};
use crate::custom::net::{self, CancelToken, NetworkPolicy};
use crate::custom::protocol::{self, Method};
use crate::custom::store::{AssetManifest, InstanceState, ItemMeta};
use crate::error::{MediaError, Result};
use crate::models::{
    FilterDefinition, FilterOption, HomeFeed, HomeSection, HttpHeader, ImageSource, ListQuery,
    LiveProgramme, MediaDetail, MediaItem, MediaKind, MediaLibrary, Paged, PlaySource,
};

pub const MAX_LIBRARIES: usize = 64;
pub const MAX_ITEMS_PER_PAGE: usize = 500;
pub const MAX_STREAMS: usize = 16;
pub(crate) const MAX_OPTIONS: usize = 200;
pub(crate) const MAX_GROUPS: usize = 64;
pub(crate) const MAX_EPISODES: usize = 5000;
const MAX_PROGRAMMES: usize = 1000;

mod catalog;
mod definition;
mod images;
mod pagination;
mod playback;
#[cfg(test)]
mod tests;

pub use definition::{parse_definition, DvPlayerDefinition};

#[derive(Clone, Debug)]
pub struct MediaProcessor {
    pub playlist: bool,
    pub request: bool,
    pub context: Value,
}

pub struct PlayPlan {
    pub source: PlaySource,
    pub processor: Option<MediaProcessor>,
    pub manifest: Option<String>,
    pub mime: String,
    pub stream_headers: Vec<HttpHeader>,
}

pub struct DvPlayerAdapter {
    pub definition: DvPlayerDefinition,
    pub script: JsInstance,
    pub manifest: AssetManifest,
    pub state: Arc<Mutex<InstanceState>>,
    pub source_id: String,
    pages: Mutex<pagination::Index>,
    pub proxy: String,
    data_dir: String,
    // 仅缓存选择器所需的短标签和标识，不保留 URL、请求头或媒体会话。
    lines: Mutex<BTreeMap<String, Vec<crate::models::ItemSource>>>,
    #[cfg(test)]
    test_loopback: bool,
}

impl DvPlayerAdapter {
    pub fn new(
        definition: DvPlayerDefinition,
        script: JsInstance,
        manifest: AssetManifest,
        state: Arc<Mutex<InstanceState>>,
        source_id: String,
        proxy: String,
        data_dir: String,
    ) -> Self {
        Self {
            definition,
            script,
            manifest,
            state,
            source_id,
            pages: Mutex::default(),
            proxy,
            data_dir,
            lines: Mutex::new(BTreeMap::new()),
            #[cfg(test)]
            test_loopback: false,
        }
    }

    pub(crate) fn flush_state(&self) {
        if self.data_dir.trim().is_empty() {
            return;
        }
        let _ = crate::custom::store::flush_state(&self.data_dir, &self.source_id, &self.state);
    }

    pub(crate) fn policy_for_proxy(&self) -> NetworkPolicy {
        self.media_policy()
    }

    fn policy_with(&self, hosts: Vec<String>, public_media_hosts: bool) -> NetworkPolicy {
        let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        // 明文 HTTP 仍需用户在实例级别确认；v2 的域名按用途分别授权。
        let allow_http = state.allow_http_confirmed && self.manifest.permissions.http;
        let policy = NetworkPolicy::new(hosts, allow_http, self.proxy.clone());
        let policy = if public_media_hosts { policy.with_public_hosts() } else { policy };
        #[cfg(test)]
        let policy = if self.test_loopback { policy.with_loopback() } else { policy };
        policy
    }

    fn policy(&self) -> NetworkPolicy {
        self.policy_with(crate::custom::store::manifest_hosts(&self.manifest), false)
    }

    /// v1 保留动态 CDN 兼容；v2 只允许显式声明的媒体域名。
    fn media_policy(&self) -> NetworkPolicy {
        if self.definition.schema == protocol::SCHEMA_V2 {
            self.policy_with(self.manifest.permissions.media_domains.clone(), false)
        } else {
            self.policy_with(crate::custom::store::manifest_hosts(&self.manifest), true)
        }
    }

    fn image_policy(&self) -> NetworkPolicy {
        if self.definition.schema == protocol::SCHEMA_V2 {
            self.policy_with(self.manifest.permissions.image_domains.clone(), false)
        } else {
            self.media_policy()
        }
    }

    #[cfg(test)]
    pub(crate) fn allow_loopback_for_tests(mut self) -> Self {
        self.test_loopback = true;
        self
    }

    fn settings_json(&self) -> Value {
        let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        crate::custom::store::settings_json(&state, &self.definition.settings_fields)
    }

    fn capabilities_json(&self) -> Value {
        let mut map = Map::new();
        for capability in self
            .definition
            .capabilities
            .iter()
            .chain(self.definition.permissions.optional_capabilities.iter())
        {
            map.insert(capability.clone(), Value::Bool(true));
        }
        Value::Object(map)
    }

    fn has_capability(&self, name: &str) -> bool {
        self.definition
            .capabilities
            .iter()
            .chain(self.definition.permissions.optional_capabilities.iter())
            .any(|capability| capability == name)
    }

    fn call_with_policy(&self, method: &str, req: Value, timeout: Duration, policy: NetworkPolicy) -> Result<Value> {
        self.script.call(
            method,
            req,
            self.settings_json(),
            self.capabilities_json(),
            self.definition.schema == protocol::SCHEMA_V2,
            policy,
            CancelToken::new(),
            timeout,
        )
    }

    fn protocol_policy(&self, method: Method) -> NetworkPolicy {
        match method {
            Method::Image => self.image_policy(),
            // 媒体清单回调与播放解析都可能预读媒体初始化数据，按用途授权媒体域。
            Method::Play | Method::MediaPlaylist | Method::MediaRequest => {
                let mut hosts = crate::custom::store::manifest_hosts(&self.manifest);
                if self.definition.schema == protocol::SCHEMA_V2 {
                    hosts.extend(self.manifest.permissions.media_domains.iter().cloned());
                }
                self.policy_with(hosts, self.definition.schema != protocol::SCHEMA_V2)
            }
            _ => self.policy(),
        }
    }

    /// 以稳定的协议方法名调用源脚本，返回尚未映射为客户端 DTO 的 JSON。
    /// v2 在脚本调用前后执行共享校验；v1 只做方法分派，保留存量源行为。
    pub fn call_protocol(&self, method: &str, req: Value) -> Result<Value> {
        let method = Method::parse(method).ok_or_else(|| unsupported_protocol(method))?;
        let implemented = match method {
            Method::Libraries => self.definition.has_libraries,
            Method::Home => self.definition.has_home,
            Method::Filters => self.definition.has_filters,
            Method::List => self.definition.has_list,
            Method::Search => self.definition.has_search,
            Method::Detail => self.definition.has_detail,
            Method::Children => self.definition.has_children,
            Method::Play => self.definition.has_play,
            Method::Programmes => self.definition.has_programmes,
            Method::ResolveMeta => self.definition.has_resolve_meta,
            Method::Image => self.definition.has_image,
            Method::MediaPlaylist => self.definition.has_media_playlist,
            Method::MediaRequest => self.definition.has_media_request,
        };
        if !implemented {
            return Err(unsupported_protocol(method.as_str()));
        }
        self.definition.ensure_supported()?;
        if self.definition.schema == protocol::SCHEMA_V2 {
            if let Some(capability) = match method {
                Method::Programmes => Some("live"),
                Method::MediaPlaylist | Method::MediaRequest => Some("media"),
                _ => None,
            } {
                if !self.has_capability(capability) {
                    return Err(MediaError::Custom {
                        code: "NOT_ALLOWED".into(),
                        message: format!("源未声明 {capability} 能力"),
                        retryable: false,
                    });
                }
            }
            protocol::validate_request(method, &req)?;
        } else if !req.is_object() {
            return Err(MediaError::Custom {
                code: "INVALID_REQUEST".into(),
                message: "协议请求必须是对象".into(),
                retryable: false,
            });
        }
        let timeout = match method {
            Method::Play => PLAY_TIMEOUT,
            Method::MediaPlaylist => PROBE_TIMEOUT,
            _ => NORMAL_TIMEOUT,
        };
        let policy = self.protocol_policy(method);
        let value = self.call_with_policy(method.as_str(), req, timeout, policy)?;
        if self.definition.schema == protocol::SCHEMA_V2 {
            protocol::validate_response(method, &value)?;
        }
        Ok(value)
    }

    fn call_auto(&self, method: Method, req: Value, timeout: Duration, policy: NetworkPolicy) -> Result<Value> {
        if self.definition.schema == 1 {
            self.call_with_policy(method.as_str(), req, timeout, policy)
        } else {
            self.call_protocol(method.as_str(), req)
        }
    }
}

fn parse_headers(value: Option<&Value>) -> Result<Vec<HttpHeader>> {
    let mut out = Vec::new();
    let mut push = |name: &str, value: &str| -> Result<()> {
        let name = name.trim();
        let value = value.trim();
        if name.is_empty()
            || name.len() > 64
            || !name.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
            || value.len() > 4096
            || value.bytes().any(|b| b == b'\r' || b == b'\n' || b == 0)
        {
            return Err(invalid_response("请求头格式无效"));
        }
        if out.len() >= 32 {
            return Err(invalid_response("请求头过多"));
        }
        out.push(HttpHeader { name: name.to_string(), value: value.to_string() });
        Ok(())
    };
    match value {
        None | Some(Value::Null) => Ok(out),
        Some(Value::Array(list)) => {
            for item in list {
                let Some(obj) = item.as_object() else { continue };
                let name = obj.get("name").and_then(Value::as_str).unwrap_or("");
                let value = obj.get("value").and_then(Value::as_str).unwrap_or("");
                push(name, value)?;
            }
            Ok(out)
        }
        Some(Value::Object(map)) => {
            for (name, val) in map {
                if let Some(text) = val.as_str() {
                    push(name, text)?;
                } else if let Some(number) = val.as_number() {
                    push(name, &number.to_string())?;
                }
            }
            Ok(out)
        }
        Some(_) => Err(invalid_response("请求头格式无效")),
    }
}

fn kind_from_str(raw: &str, schema: i64) -> MediaKind {
    match raw.to_ascii_lowercase().as_str() {
        "movie" => MediaKind::Movie,
        "series" | "tv" => MediaKind::Series,
        "season" => MediaKind::Season,
        "episode" => MediaKind::Episode,
        "folder" | "directory" => MediaKind::Folder,
        "collection" if schema == protocol::SCHEMA_V2 => MediaKind::Collection,
        "channel" | "live" if schema == protocol::SCHEMA_V2 => MediaKind::Channel,
        "programme" | "program" if schema == protocol::SCHEMA_V2 => MediaKind::Programme,
        // v1 的存量源继续沿用旧视图，避免一次协议升级改写既有页面。
        "video" | "live" | "channel" => MediaKind::Video,
        _ => MediaKind::Unknown,
    }
}

/// 已知类型的线上名；Unknown 不入 ID，保持旧编码兼容。
fn kind_wire(kind: MediaKind) -> Option<&'static str> {
    match kind {
        MediaKind::Movie => Some("movie"),
        MediaKind::Series => Some("series"),
        MediaKind::Season => Some("season"),
        MediaKind::Episode => Some("episode"),
        MediaKind::Collection => Some("collection"),
        MediaKind::Channel => Some("channel"),
        MediaKind::Programme => Some("programme"),
        MediaKind::Video => Some("video"),
        MediaKind::Folder => Some("folder"),
        MediaKind::Unknown => None,
    }
}

/// v2 把对象类型编进条目 ID：~i.[raw, kind]；旧 ID 仍是 ~i.[raw]。
/// 同一 raw ID 的频道、节目、影片因此不会在收藏、历史和进度里互相覆盖。
fn encode_item_id(raw: &str, kind: MediaKind, schema: i64) -> String {
    match kind_wire(kind).filter(|_| schema == protocol::SCHEMA_V2) {
        Some(wire) => codec::encode("i", &[raw.to_string(), wire.to_string()]),
        None => codec::encode("i", &[raw.to_string()]),
    }
}

/// v2 请求里的条目引用：知道类型时用 `{kind, id}`，旧 ID 或未知类型保持纯字符串。
fn request_ref(raw: &str, kind: MediaKind, schema: i64) -> Value {
    match kind_wire(kind).filter(|_| schema == protocol::SCHEMA_V2) {
        Some(wire) => json!({ "kind": wire, "id": raw }),
        None => json!(raw),
    }
}

// `!` 不属于 base64url。线路选择只影响解析，不产生新的收藏或进度键。
// 播放单元是自定义源进度、收藏、删除与统一观看记录的统一口径（见 ffi::record_watch）。
pub(crate) fn play_unit(id: &str) -> &str {
    id.split_once('!').map_or(id, |(unit, _)| unit)
}

/// 解码条目 ID，返回原始 ID 与（v2 新 ID 才有的）对象类型。
fn decode_item_id(encoded: &str, schema: i64, message: &str) -> Result<(String, MediaKind)> {
    let (tag, parts) = codec::decode(encoded).map_err(|_| not_found(message))?;
    if tag != "i" || parts.is_empty() || parts.len() > 2 {
        return Err(not_found(message));
    }
    let mut parts = parts;
    let raw = parts.remove(0);
    let kind = parts
        .pop()
        .map(|wire| kind_from_str(&wire, schema))
        .unwrap_or(MediaKind::Unknown);
    Ok((raw, kind))
}

/// 按引用对象自带的 kind 字段编码关联 ID；没有类型时沿用旧编码。
fn encode_ref_id(value: &Value, schema: i64) -> Option<String> {
    let raw = codec::ref_to_string(value)?;
    let kind = codec::ref_kind(value)
        .map(|wire| kind_from_str(&wire, schema))
        .unwrap_or(MediaKind::Unknown);
    Some(encode_item_id(&raw, kind, schema))
}

fn invalid_response(message: &str) -> MediaError {
    MediaError::Custom {
        code: "INVALID_RESPONSE".into(),
        message: message.to_string(),
        retryable: false,
    }
}

fn not_found(message: &str) -> MediaError {
    MediaError::Custom {
        code: "NOT_FOUND".into(),
        message: message.to_string(),
        retryable: false,
    }
}

fn unsupported_protocol(method: &str) -> MediaError {
    MediaError::Custom {
        code: "UNSUPPORTED".into(),
        message: format!("这个自定义源不支持协议方法 {}", method.chars().take(64).collect::<String>()),
        retryable: false,
    }
}
