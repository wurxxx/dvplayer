//! DVPlayer 自定义源协议的共享边界校验。
//!
//! 只描述线上契约，不执行脚本、不发起请求，也不复制响应。v1 适配器继续
//! 使用既有模型映射；v2 的通用调用入口在返回前复用这些检查。

use serde_json::{Map, Value};
use std::collections::HashSet;

use crate::error::{MediaError, Result};

pub const SCHEMA_V2: i64 = 2;
pub const REVISION_V2: i64 = 1;
pub const MAX_PAGE_SIZE: usize = 500;
pub const MAX_SECTIONS: usize = 64;
pub const MAX_LIBRARIES: usize = 64;
pub const MAX_FILTERS: usize = 64;
pub const MAX_FILTER_OPTIONS: usize = 500;
pub const MAX_SOURCES: usize = 16;
pub const MAX_PROGRAMMES: usize = 1000;
pub const MAX_CURSOR_BYTES: usize = 2048;
pub const MAX_ID_BYTES: usize = 1024;
pub const MAX_URL_BYTES: usize = 8192;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Method {
    Libraries,
    Home,
    Filters,
    List,
    Search,
    Detail,
    Children,
    Play,
    Programmes,
    ResolveMeta,
    Image,
    MediaPlaylist,
    MediaRequest,
}

impl Method {
    pub fn parse(raw: &str) -> Option<Self> {
        match raw {
            "libraries" => Some(Self::Libraries),
            "home" => Some(Self::Home),
            "filters" => Some(Self::Filters),
            "list" => Some(Self::List),
            "search" => Some(Self::Search),
            "detail" => Some(Self::Detail),
            "children" => Some(Self::Children),
            "play" => Some(Self::Play),
            "programmes" => Some(Self::Programmes),
            "resolveMeta" => Some(Self::ResolveMeta),
            "image" => Some(Self::Image),
            "media.playlist" => Some(Self::MediaPlaylist),
            "media.request" => Some(Self::MediaRequest),
            _ => None,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Libraries => "libraries",
            Self::Home => "home",
            Self::Filters => "filters",
            Self::List => "list",
            Self::Search => "search",
            Self::Detail => "detail",
            Self::Children => "children",
            Self::Play => "play",
            Self::Programmes => "programmes",
            Self::ResolveMeta => "resolveMeta",
            Self::Image => "image",
            Self::MediaPlaylist => "media.playlist",
            Self::MediaRequest => "media.request",
        }
    }

}

fn error(code: &str, message: impl Into<String>) -> MediaError {
    MediaError::Custom {
        code: code.into(),
        message: message.into(),
        retryable: false,
    }
}

fn invalid(message: impl Into<String>) -> MediaError {
    error("INVALID_RESPONSE", message)
}

fn invalid_request(message: impl Into<String>) -> MediaError {
    error("INVALID_REQUEST", message)
}

fn object<'a>(value: &'a Value, message: &str) -> Result<&'a Map<String, Value>> {
    value.as_object().ok_or_else(|| invalid(message))
}

fn text<'a>(obj: &'a Map<String, Value>, key: &str, max: usize) -> Result<Option<&'a str>> {
    match obj.get(key) {
        None | Some(Value::Null) => Ok(None),
        Some(Value::String(value)) if value.len() <= max => Ok(Some(value)),
        Some(Value::String(_)) => Err(invalid(format!("{key} 过长"))),
        Some(_) => Err(invalid(format!("{key} 必须是字符串"))),
    }
}

fn request_text<'a>(obj: &'a Map<String, Value>, key: &str, max: usize) -> Result<Option<&'a str>> {
    match obj.get(key) {
        None | Some(Value::Null) => Ok(None),
        Some(Value::String(value)) if value.len() <= max => Ok(Some(value)),
        Some(Value::String(_)) => Err(invalid_request(format!("{key} 过长"))),
        Some(_) => Err(invalid_request(format!("{key} 必须是字符串"))),
    }
}

fn required_text<'a>(obj: &'a Map<String, Value>, key: &str, max: usize) -> Result<&'a str> {
    text(obj, key, max)?
        .filter(|value| !value.is_empty())
        .ok_or_else(|| invalid(format!("缺少 {key}")))
}

fn require_request_ref(
    method: Method,
    obj: &Map<String, Value>,
    keys: &[&str],
) -> Result<()> {
    let present = keys.iter().any(|key| {
        obj.get(*key).is_some_and(|value| {
            !value.is_null()
                && value.as_str() != Some("")
        })
    });
    if present {
        Ok(())
    } else {
        Err(invalid_request(format!(
            "{} 请求缺少 {}",
            method.as_str(),
            keys.join(" / ")
        )))
    }
}

fn item_identity(value: &Value) -> Option<String> {
    let obj = value.as_object()?;
    let raw = obj.get("id").or_else(|| obj.get("ref"))?;
    let (id, ref_kind) = match raw {
        Value::String(id) => (id.clone(), None),
        Value::Object(reference) => (
            reference.get("id").and_then(Value::as_str)?.to_string(),
            reference.get("kind").and_then(Value::as_str).map(str::to_string),
        ),
        _ => return None,
    };
    let kind = obj
        .get("kind")
        .and_then(Value::as_str)
        .map(str::to_string)
        .or(ref_kind)
        .unwrap_or_default();
    Some(format!("{kind}\u{1f}{id}"))
}

fn walk_bounded(value: &Value, depth: usize, nodes: &mut usize) -> Result<()> {
    if depth > 12 {
        return Err(invalid_request("请求嵌套过深"));
    }
    *nodes += 1;
    if *nodes > 4096 {
        return Err(invalid_request("请求结构过大"));
    }
    match value {
        Value::String(text) if text.len() > MAX_URL_BYTES => {
            return Err(invalid_request("请求字符串过长"));
        }
        Value::Array(items) => {
            if items.len() > MAX_FILTER_OPTIONS {
                return Err(invalid_request("请求数组过大"));
            }
            for item in items {
                walk_bounded(item, depth + 1, nodes)?;
            }
        }
        Value::Object(map) => {
            if map.len() > 128 {
                return Err(invalid_request("请求字段过多"));
            }
            for (key, item) in map {
                if key.len() > 64 {
                    return Err(invalid_request("请求字段名过长"));
                }
                walk_bounded(item, depth + 1, nodes)?;
            }
        }
        _ => {}
    }
    Ok(())
}

fn request_item_ref(obj: &Map<String, Value>, key: &str) -> Result<()> {
    let Some(value) = obj.get(key) else { return Ok(()); };
    match value {
        Value::Null => Ok(()),
        Value::String(text) if text.len() <= MAX_ID_BYTES => Ok(()),
        Value::String(_) => Err(invalid_request(format!("{key} 过长"))),
        Value::Object(reference) => {
            request_text(reference, "id", MAX_ID_BYTES)?
                .filter(|id| !id.is_empty())
                .ok_or_else(|| invalid_request(format!("{key} 缺少 id")))?;
            request_text(reference, "kind", 32)?;
            Ok(())
        }
        _ => Err(invalid_request(format!("{key} 必须是字符串或引用"))),
    }
}

/// 校验通用调用请求。未知字段保留给协议的向后兼容扩展，但同样受边界约束。
pub fn validate_request(method: Method, request: &Value) -> Result<()> {
    let obj = request
        .as_object()
        .ok_or_else(|| invalid_request("协议请求必须是对象"))?;
    let mut nodes = 0;
    walk_bounded(request, 0, &mut nodes)?;
    for key in ["id", "itemId", "parentId", "channelId", "ref", "playItemId"] {
        request_item_ref(obj, key)?;
    }
    for key in ["lineId", "quality", "relation", "libraryId"] {
        request_text(obj, key, MAX_ID_BYTES)?;
    }
    request_text(obj, "query", 200)?;
    request_text(obj, "scope", MAX_ID_BYTES)?;
    request_text(obj, "sort", 64)?;
    request_text(obj, "cursor", MAX_CURSOR_BYTES)?;
    request_text(obj, "nextCursor", MAX_CURSOR_BYTES)?;
    request_text(obj, "purpose", 32)?;
    request_text(obj, "url", MAX_URL_BYTES)?;
    for key in ["refresh", "descending"] {
        if let Some(value) = obj.get(key) {
            if !value.is_boolean() {
                return Err(invalid_request(format!("{key} 必须是布尔值")));
            }
        }
    }
    match method {
        Method::Detail | Method::ResolveMeta => {
            require_request_ref(method, obj, &["id", "itemId", "ref"])?;
        }
        Method::Children => {
            require_request_ref(method, obj, &["parentId", "id", "ref"])?;
        }
        Method::Play => {
            require_request_ref(method, obj, &["itemId", "id", "playItemId", "ref"])?;
        }
        Method::Programmes => {
            require_request_ref(method, obj, &["channelId", "id", "ref"])?;
        }
        Method::Image => {
            require_request_ref(method, obj, &["url", "ref", "id"])?;
        }
        Method::MediaRequest => {
            if obj.get("url").and_then(Value::as_str).is_none_or(str::is_empty) {
                return Err(invalid_request("媒体请求缺少 url"));
            }
        }
        _ => {}
    }
    if matches!(method, Method::List | Method::Search | Method::Children | Method::Home | Method::Programmes) {
        if let Some(page) = obj.get("page") {
            let page = page.as_i64().ok_or_else(|| invalid_request("page 必须是整数"))?;
            if !(1..=1_000_000).contains(&page) {
                return Err(invalid_request("page 超出范围"));
            }
        }
        if let Some(size) = obj.get("pageSize") {
            let size = size.as_u64().ok_or_else(|| invalid_request("pageSize 必须是整数"))?;
            if size == 0 || size > MAX_PAGE_SIZE as u64 {
                return Err(invalid_request("pageSize 超出范围"));
            }
        }
    }
    if let Some(filters) = obj.get("filters") {
        let filters = filters
            .as_object()
            .ok_or_else(|| invalid_request("filters 必须是对象"))?;
        if filters.len() > MAX_FILTERS {
            return Err(invalid_request("筛选条件过多"));
        }
    }
    Ok(())
}

fn item_ref<'a>(obj: &'a Map<String, Value>, key: &str) -> Result<Option<&'a str>> {
    if let Some(value) = obj.get(key) {
        if let Some(text) = value.as_str() {
            if text.is_empty() || text.len() > MAX_ID_BYTES {
                return Err(invalid(format!("{key} 无效")));
            }
            return Ok(Some(text));
        }
        let reference = object(value, &format!("{key} 必须是引用"))?;
        let id = required_text(reference, "id", MAX_ID_BYTES)?;
        text(reference, "kind", 32)?;
        return Ok(Some(id));
    }
    Ok(None)
}

fn validate_count(obj: &Map<String, Value>, key: &str) -> Result<()> {
    if let Some(n) = obj.get(key) {
        if n.as_u64().is_none_or(|n| n > i32::MAX as u64) {
            return Err(invalid(format!("{key} 必须是非负的 32 位整数")));
        }
    }
    Ok(())
}

fn validate_item(value: &Value) -> Result<()> {
    let obj = object(value, "条目必须是对象")?;
    if obj.get("id").is_none() && obj.get("ref").is_none() {
        return Err(invalid("条目缺少 id 或 ref"));
    }
    item_ref(obj, "id")?;
    item_ref(obj, "ref")?;
    required_text(obj, "title", 512)?;
    text(obj, "kind", 32)?;
    text(obj, "groupKey", MAX_ID_BYTES)?;
    for key in ["parentId", "seriesId", "playItemId", "singleChildId", "nextItemId"] {
        item_ref(obj, key)?;
    }
    for key in ["posterPath", "backdropPath", "logoPath"] {
        text(obj, key, MAX_URL_BYTES)?;
    }
    text(obj, "overview", 65536)?;
    if let Some(rating) = obj.get("rating") {
        let rating = rating.as_f64().ok_or_else(|| invalid("rating 必须是数字"))?;
        if !rating.is_finite() || !(0.0..=10.0).contains(&rating) {
            return Err(invalid("rating 超出范围"));
        }
    }
    Ok(())
}

fn validate_page(value: &Value, max_items: usize) -> Result<()> {
    let obj = object(value, "分页响应必须是对象")?;
    let items = obj
        .get("items")
        .and_then(Value::as_array)
        .ok_or_else(|| invalid("分页响应缺少 items"))?;
    if items.len() > max_items {
        return Err(invalid("分页条目过多"));
    }
    let mut seen = HashSet::with_capacity(items.len());
    for item in items {
        validate_item(item)?;
        if let Some(identity) = item_identity(item) {
            if !seen.insert(identity) {
                return Err(invalid("分页包含重复条目 ID"));
            }
        }
    }
    text(obj, "nextCursor", MAX_CURSOR_BYTES)?;
    if let Some(meta) = obj.get("meta") {
        let meta = object(meta, "meta 必须是对象")?;
        for key in ["indexedCount", "totalCount"] {
            validate_count(meta, key)?;
        }
        for key in ["indexing", "degraded"] {
            if meta.get(key).is_some_and(|v| !v.is_boolean()) {
                return Err(invalid(format!("{key} 必须是布尔值")));
            }
        }
    }
    if let Some(total) = obj.get("total") {
        if total.as_i64().is_none_or(|total| total < 0) {
            return Err(invalid("total 无效"));
        }
    }
    if let Some(has_more) = obj.get("hasMore") {
        if !has_more.is_boolean() {
            return Err(invalid("hasMore 必须是布尔值"));
        }
    }
    Ok(())
}

fn validate_libraries(value: &Value) -> Result<()> {
    let libraries = value.as_array().ok_or_else(|| invalid("媒体库响应必须是数组"))?;
    if libraries.len() > MAX_LIBRARIES {
        return Err(invalid("媒体库过多"));
    }
    let mut seen = HashSet::with_capacity(libraries.len());
    for library in libraries {
        let obj = object(library, "媒体库必须是对象")?;
        validate_count(obj, "itemCount")?;
        let id = required_text(obj, "id", MAX_ID_BYTES)?;
        if !seen.insert(id.to_string()) {
            return Err(invalid("媒体库 ID 重复"));
        }
        required_text(obj, "title", 240)?;
    }
    Ok(())
}

fn validate_home(value: &Value) -> Result<()> {
    let sections = match value {
        Value::Array(sections) => sections,
        Value::Object(obj) => obj
            .get("sections")
            .and_then(Value::as_array)
            .ok_or_else(|| invalid("首页响应缺少 sections"))?,
        _ => return Err(invalid("首页响应必须是对象或数组")),
    };
    if sections.len() > MAX_SECTIONS {
        return Err(invalid("首页栏目过多"));
    }
    let mut seen_sections = HashSet::with_capacity(sections.len());
    for section in sections {
        let obj = object(section, "栏目必须是对象")?;
        validate_count(obj, "itemCount")?;
        let id = required_text(obj, "id", MAX_ID_BYTES)?;
        if !seen_sections.insert(id.to_string()) {
            return Err(invalid("首页栏目 ID 重复"));
        }
        required_text(obj, "title", 240)?;
        text(obj, "kind", 32)?;
        item_ref(obj, "moreId")?;
        if let Some(items) = obj.get("items") {
            let items = items.as_array().ok_or_else(|| invalid("栏目 items 必须是数组"))?;
            if items.len() > MAX_PAGE_SIZE {
                return Err(invalid("栏目条目过多"));
            }
            let mut seen_items = HashSet::with_capacity(items.len());
            for item in items {
                validate_item(item)?;
                if let Some(identity) = item_identity(item) {
                    if !seen_items.insert(identity) {
                        return Err(invalid("栏目包含重复条目 ID"));
                    }
                }
            }
        }
    }
    Ok(())
}

fn validate_filters(value: &Value) -> Result<()> {
    let filters = match value {
        Value::Array(filters) => filters,
        Value::Object(obj) => obj
            .get("filters")
            .or_else(|| obj.get("items"))
            .and_then(Value::as_array)
            .ok_or_else(|| invalid("筛选响应缺少 filters"))?,
        _ => return Err(invalid("筛选响应必须是对象或数组")),
    };
    if filters.len() > MAX_FILTERS {
        return Err(invalid("筛选条件过多"));
    }
    let mut seen = HashSet::with_capacity(filters.len());
    for filter in filters {
        let obj = object(filter, "筛选条件必须是对象")?;
        if obj.get("key").is_none() && obj.get("id").is_none() {
            return Err(invalid("筛选条件缺少 key 或 id"));
        }
        if obj.get("label").is_none() && obj.get("title").is_none() {
            return Err(invalid("筛选条件缺少 label 或 title"));
        }
        let key = text(obj, "key", 64)?.or(text(obj, "id", 64)?).unwrap_or("");
        if !seen.insert(key.to_string()) {
            return Err(invalid("筛选条件 key 重复"));
        }
        text(obj, "key", 64)?;
        text(obj, "id", 64)?;
        text(obj, "label", 80)?;
        text(obj, "title", 80)?;
        text(obj, "type", 32)?;
        if let Some(options) = obj.get("options") {
            let options = options.as_array().ok_or_else(|| invalid("options 必须是数组"))?;
            if options.len() > MAX_FILTER_OPTIONS {
                return Err(invalid("筛选选项过多"));
            }
            for option in options {
                let option = object(option, "筛选选项必须是对象")?;
                if option.get("value").is_none() && option.get("id").is_none() {
                    return Err(invalid("筛选选项缺少 value 或 id"));
                }
                text(option, "label", 240)?;
                text(option, "value", MAX_ID_BYTES)?;
                text(option, "id", MAX_ID_BYTES)?;
            }
        }
        if let Some(depends) = obj.get("dependsOn") {
            let depends = object(depends, "dependsOn 必须是对象")?;
            required_text(depends, "key", 64)?;
        }
    }
    Ok(())
}

fn validate_headers(value: Option<&Value>) -> Result<()> {
    let Some(value) = value else { return Ok(()) };
    match value {
        Value::Object(headers) => {
            if headers.len() > 32 {
                return Err(invalid("请求头过多"));
            }
            for (name, value) in headers {
                if name.len() > 128 || value.as_str().is_none_or(|value| value.len() > 8192) {
                    return Err(invalid("请求头无效"));
                }
            }
        }
        Value::Array(headers) => {
            if headers.len() > 32 {
                return Err(invalid("请求头过多"));
            }
            for header in headers {
                let header = object(header, "请求头必须是对象")?;
                required_text(header, "name", 128)?;
                required_text(header, "value", 8192)?;
            }
        }
        _ => return Err(invalid("请求头格式无效")),
    }
    Ok(())
}

fn validate_lines(lines: &[Value]) -> Result<()> {
    if lines.len() > MAX_SOURCES {
        return Err(invalid("播放线路过多"));
    }
    let mut seen = HashSet::with_capacity(lines.len());
    for line in lines {
        let line = object(line, "播放线路必须是对象")?;
        let id = required_text(line, "id", MAX_ID_BYTES)?;
        if !seen.insert(id) {
            return Err(invalid("播放线路 ID 重复"));
        }
        text(line, "name", 240)?;
    }
    Ok(())
}

fn validate_play(value: &Value) -> Result<()> {
    let obj = object(value, "播放响应必须是对象")?;
    let sources = obj
        .get("sources")
        .and_then(Value::as_array)
        .ok_or_else(|| invalid("播放响应缺少 sources"))?;
    if sources.is_empty() {
        return Err(invalid("播放线路数量无效"));
    }
    validate_lines(sources)?;
    for source in sources {
        let source = object(source, "播放线路必须是对象")?;
        required_text(source, "url", MAX_URL_BYTES)?;
        validate_headers(source.get("headers"))?;
    }
    if let Some(options) = obj.get("options") {
        let options = options.as_array().ok_or_else(|| invalid("options 必须是数组"))?;
        if options.len() > MAX_SOURCES {
            return Err(invalid("播放选项过多"));
        }
    }
    Ok(())
}

fn validate_programmes(value: &Value) -> Result<()> {
    let programmes = match value {
        Value::Array(items) => items,
        Value::Object(obj) => obj
            .get("items")
            .and_then(Value::as_array)
            .ok_or_else(|| invalid("节目单响应缺少 items"))?,
        _ => return Err(invalid("节目单响应必须是对象或数组")),
    };
    if programmes.len() > MAX_PROGRAMMES {
        return Err(invalid("节目单条目过多"));
    }
    let mut seen = HashSet::with_capacity(programmes.len());
    for programme in programmes {
        let obj = object(programme, "节目必须是对象")?;
        let id = required_text(obj, "id", MAX_ID_BYTES)?;
        if !seen.insert(id.to_string()) {
            return Err(invalid("节目单 ID 重复"));
        }
        required_text(obj, "title", 512)?;
        let start_ms = obj
            .get("startMs")
            .and_then(Value::as_i64)
            .ok_or_else(|| invalid("节目缺少 startMs"))?;
        if let Some(end) = obj.get("endMs") {
            let end_ms = end.as_i64().ok_or_else(|| invalid("endMs 无效"))?;
            if end_ms <= start_ms {
                return Err(invalid("节目时间区间必须满足 endMs > startMs"));
            }
        }
        for key in ["canCatchup", "current"] {
            if let Some(value) = obj.get(key) {
                if !value.is_boolean() {
                    return Err(invalid(format!("{key} 必须是布尔值")));
                }
            }
        }
        item_ref(obj, "playItemId")?;
    }
    Ok(())
}

fn validate_media_playlist(value: &Value) -> Result<()> {
    let obj = object(value, "媒体清单响应必须是对象")?;
    if let Some(manifest) = obj.get("manifest") {
        if manifest.as_str().is_none_or(|manifest| manifest.len() > 2 * 1024 * 1024) {
            return Err(invalid("媒体清单内容无效"));
        }
    }
    text(obj, "baseUrl", MAX_URL_BYTES)?;
    validate_headers(obj.get("headers"))?;
    Ok(())
}

fn validate_media_request(value: &Value) -> Result<()> {
    let obj = object(value, "媒体请求响应必须是对象")?;
    text(obj, "url", MAX_URL_BYTES)?;
    validate_headers(obj.get("headers"))?;
    Ok(())
}

fn validate_image(value: &Value) -> Result<()> {
    let obj = object(value, "图片响应必须是对象")?;
    required_text(obj, "url", MAX_URL_BYTES)?;
    validate_headers(obj.get("headers"))?;
    if let Some(decode) = obj.get("decode").filter(|v| !v.is_null()) {
        let spec = object(decode, "图片处理描述必须是对象")?;
        if required_text(spec, "algorithm", 32)? != "aes-cbc"
            || !matches!(required_text(spec, "padding", 8)?, "none" | "pkcs7")
        {
            return Err(invalid("不支持的图片处理方式"));
        }
        for field in ["key", "iv"] {
            let hex = required_text(spec, field, 32)?;
            if hex.len() != 32 || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
                return Err(invalid("图片处理参数格式错误"));
            }
        }
    }
    Ok(())
}

/// 校验通用调用响应；不修改原 JSON，调用方仍负责业务映射和 URL 授权。
pub fn validate_response(method: Method, value: &Value) -> Result<()> {
    match method {
        Method::Libraries => validate_libraries(value),
        Method::Home => validate_home(value),
        Method::Filters => validate_filters(value),
        Method::List | Method::Search | Method::Children => validate_page(value, MAX_PAGE_SIZE),
        Method::Detail => {
            validate_item(value)?;
            if let Some(lines) = value.get("lines") {
                validate_lines(lines.as_array().ok_or_else(|| invalid("lines 必须是数组"))?)?;
            }
            Ok(())
        }
        Method::ResolveMeta if value.is_null() => Ok(()),
        Method::ResolveMeta => validate_item(value),
        Method::Play => validate_play(value),
        Method::Programmes => validate_programmes(value),
        Method::Image => validate_image(value),
        Method::MediaPlaylist => validate_media_playlist(value),
        Method::MediaRequest => validate_media_request(value),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn typescript_contract_matches_v2_responses() {
        let declarations = include_str!("../../../../samples/custom-source/v2/dvplayer.d.ts");
        let interface = |name: &str| {
            declarations.split_once(&format!("interface {name} {{")).unwrap().1.split_once("\n}").unwrap().0
        };
        for (name, fields) in [
            ("DvLibrary", &["id: string;", "title: string;", "itemCount?: number;"][..]),
            ("DvHomeSection", &["id: string;", "title: string;", "itemCount?: number;", "items?: DvItem[];"]),
            ("DvPage<T>", &["items: T[];", "meta?: DvSearchMeta;", "nextCursor?: string | null;"]),
            ("DvSearchMeta", &["indexedCount?: number;", "totalCount?: number;", "indexing?: boolean;", "degraded?: boolean;"]),
            ("DvItem", &["title: string;", "groupKey?: string;", "seasonNumber?: number;", "nextItemId?: DvRef;"]),
        ] {
            for field in fields {
                assert!(interface(name).lines().any(|s| s.trim() == *field), "{name}: {field}");
            }
        }
        for (key, limit) in [
            ("pageSize", MAX_PAGE_SIZE), ("sections", MAX_SECTIONS), ("libraries", MAX_LIBRARIES),
            ("filters", MAX_FILTERS), ("filterOptions", MAX_FILTER_OPTIONS), ("sources", MAX_SOURCES),
            ("programmes", MAX_PROGRAMMES), ("cursorBytes", MAX_CURSOR_BYTES), ("idBytes", MAX_ID_BYTES),
            ("urlBytes", MAX_URL_BYTES),
        ] {
            assert!(interface("DvLimits").lines().any(|s| s.trim() == format!("{key}: {limit};")));
        }
        let definition = interface("DvSourceDefinition");
        assert!(definition.contains(&format!("schema: {SCHEMA_V2};")));
        assert!(definition.contains(&format!("revision: {REVISION_V2};")));
        for method in [Method::Libraries, Method::Home, Method::List, Method::Filters, Method::Search,
            Method::Detail, Method::Children, Method::Play, Method::Image, Method::Programmes, Method::ResolveMeta] {
            assert!(definition.contains(&format!("{}?: (env: DvEnv,", method.as_str())));
        }
        let image = interface("DvImageResult");
        assert!(image.contains("algorithm: \"aes-cbc\"") && image.contains("padding: \"none\" | \"pkcs7\""));
        for padding in ["none", "pkcs7", "other"] {
            let value = json!({"url":"https://example.com/image","decode":{"algorithm":"aes-cbc",
                "padding":padding,"key":"0".repeat(32),"iv":"0".repeat(32)}});
            assert_eq!(validate_response(Method::Image, &value).is_ok(), padding != "other");
        }
        for meta in [json!({"indexedCount":-1}), json!({"totalCount":1.5}), json!({"indexing":1}), json!({"degraded":"no"})] {
            assert!(validate_response(Method::Search, &json!({"items":[], "meta":meta})).is_err());
        }
        assert!(validate_response(Method::Libraries, &json!([{"id":"a","title":"A","itemCount":-1}])).is_err());
        assert!(validate_response(Method::Home, &json!([{"id":"a","title":"A","itemCount":0}])).is_ok());
        assert!(validate_response(Method::Detail, &json!({"id":"a","title":"A","nextItemId":{}})).is_err());
    }

    #[test]
    fn method_names_are_explicit() {
        assert_eq!(Method::parse("resolveMeta"), Some(Method::ResolveMeta));
        assert_eq!(Method::parse("media.request"), Some(Method::MediaRequest));
        assert_eq!(Method::Play.as_str(), "play");
    }

    #[test]
    fn request_bounds_filters_and_cursor() {
        let request = json!({"page": 1, "pageSize": 100, "cursor": "abc", "scope": "featured", "filters": {"genre": "drama"}});
        assert!(validate_request(Method::List, &request).is_ok());
        assert!(validate_request(Method::List, &json!({"pageSize": 0})).is_err());
        assert!(validate_request(Method::List, &json!({"cursor": "x".repeat(MAX_CURSOR_BYTES + 1)})).is_err());
        assert!(validate_request(Method::Filters, &json!({"scope": "x".repeat(MAX_ID_BYTES + 1)})).is_err());
        let error = validate_request(Method::List, &Value::Null).unwrap_err();
        assert!(matches!(&error, MediaError::Custom { code, .. } if code == "INVALID_REQUEST"));
    }

    #[test]
    fn requests_accept_typed_item_references() {
        let request = json!({"id": {"kind": "movie", "id": "42"}});
        assert!(validate_request(Method::Detail, &request).is_ok());
        assert!(validate_request(Method::Detail, &json!({"id": {"kind": "movie"}})).is_err());
        assert!(validate_request(Method::Detail, &json!({"id": 42})).is_err());
    }

    #[test]
    fn home_and_filters_keep_structured_values() {
        let home = json!({"sections": [{"id": "row", "title": "推荐", "items": [{"ref": {"kind": "movie", "id": "m1"}, "title": "Movie"}]}]});
        assert!(validate_response(Method::Home, &home).is_ok());
        let filters = json!([{"key": "genre", "label": "题材", "type": "select", "options": [{"value": "drama", "label": "剧情"}]}]);
        assert!(validate_response(Method::Filters, &filters).is_ok());
        assert!(validate_response(Method::Filters, &json!([{"key": "genre", "label": "题材", "options": [{"label": "missing value"}]}])).is_err());
    }

    #[test]
    fn programme_intervals_are_ordered() {
        let valid = json!([{"id":"p","title":"节目","startMs":100,"endMs":200}]);
        assert!(validate_response(Method::Programmes, &valid).is_ok());
        assert!(validate_response(Method::Programmes, &json!([{"id":"p","title":"节目","startMs":100,"endMs":100}])).is_err());
        assert!(validate_response(Method::Programmes, &json!([{"id":"p","title":"节目","startMs":200,"endMs":100}])).is_err());
    }

    #[test]
    fn media_responses_are_bounded() {
        assert!(validate_response(Method::MediaPlaylist, &json!({"manifest": "#EXTM3U\n", "baseUrl": "https://cdn.example.com/"})).is_ok());
        assert!(validate_response(Method::MediaPlaylist, &json!(null)).is_err());
        assert!(validate_response(Method::MediaRequest, &json!({"url": "https://cdn.example.com/a.ts", "headers": {"X-Test": "yes"}})).is_ok());
        assert!(validate_response(Method::MediaRequest, &json!({"url": 42})).is_err());
    }

    #[test]
    fn requests_require_method_refs_and_responses_reject_duplicates() {
        assert!(validate_request(Method::Detail, &json!({})).is_err());
        assert!(validate_request(Method::Play, &json!({ "id": "x" })).is_ok());
        assert!(validate_request(Method::MediaRequest, &json!({ "url": "https://cdn.example.com/a.ts" })).is_ok());
        assert!(validate_request(Method::MediaRequest, &json!({})).is_err());
        assert!(validate_request(Method::List, &json!({ "refresh": "yes" })).is_err());

        let duplicate = json!({"items": [
            {"id": "x", "kind": "movie", "title": "a"},
            {"id": "x", "kind": "movie", "title": "b"}
        ]});
        assert!(validate_response(Method::List, &duplicate).is_err());
        let distinct = json!({"items": [
            {"id": "x", "kind": "movie", "title": "a"},
            {"id": "x", "kind": "channel", "title": "b"}
        ]});
        assert!(validate_response(Method::List, &distinct).is_ok());

        let duplicate_sections = json!({"sections": [
            {"id": "s", "title": "S", "items": []},
            {"id": "s", "title": "S2", "items": []}
        ]});
        assert!(validate_response(Method::Home, &duplicate_sections).is_err());
        let invalid_catchup = json!([{"id": "p", "title": "节目", "startMs": 1, "endMs": 2, "canCatchup": "yes"}]);
        assert!(validate_response(Method::Programmes, &invalid_catchup).is_err());
    }

    #[test]
    fn play_requires_bounded_sources() {
        let play = json!({"sources": [{"id": "main", "name": "线路", "url": "https://media.example.com/a.m3u8", "headers": {"Referer": "https://example.com/"}}]});
        assert!(validate_response(Method::Play, &play).is_ok());
        assert!(validate_response(Method::Play, &json!({"sources": []})).is_err());
        assert!(validate_response(Method::Play, &json!({"options": []})).is_err());
    }
}
