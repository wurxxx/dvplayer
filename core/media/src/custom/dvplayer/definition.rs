use super::*;
use crate::custom::store::{FieldOption, Permissions, SettingsField};

#[derive(Clone)]
pub struct DvPlayerDefinition {
    pub schema: i64,
    pub revision: i64,
    pub id: String,
    pub name: String,
    pub version: String,
    pub publisher: String,
    pub description: String,
    pub features: Vec<String>,
    pub permissions: Permissions,
    pub capabilities: Vec<String>,
    pub unsupported: Vec<String>,
    pub settings_fields: Vec<SettingsField>,
    pub has_home: bool,
    pub has_filters: bool,
    pub has_image: bool,
    pub has_libraries: bool,
    pub has_list: bool,
    pub has_search: bool,
    pub has_detail: bool,
    pub has_children: bool,
    pub has_play: bool,
    pub has_media_playlist: bool,
    pub has_media_request: bool,
    pub has_programmes: bool,
    pub has_resolve_meta: bool,
}

impl std::fmt::Debug for DvPlayerDefinition {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("DvPlayerDefinition")
            .field("id", &self.id)
            .field("name", &self.name)
            .field("capabilities", &self.capabilities)
            .field("unsupported", &self.unsupported)
            .finish()
    }
}

impl DvPlayerDefinition {
    /// Unknown versions and missing required capabilities may be previewed, never executed.
    pub fn ensure_supported(&self) -> Result<()> {
        let blocked = (self.schema != 1 && self.schema != protocol::SCHEMA_V2)
            || (self.schema == protocol::SCHEMA_V2
                && (self.revision < 1
                    || self.revision > protocol::REVISION_V2
                    || !self.permissions.required_unsupported.is_empty()));
        if blocked {
            return Err(MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: "自定义源协议版本或必需能力不受支持".into(),
                retryable: false,
            });
        }
        Ok(())
    }
}

fn string_array(value: Option<&Value>, field: &str, max: usize) -> Result<Vec<String>> {
    let array = value
        .and_then(Value::as_array)
        .ok_or_else(|| def_error(&format!("DVPlayer 定义 {field} 必须是数组")))?;
    if array.len() > max {
        return Err(def_error(&format!("DVPlayer 定义 {field} 过多")));
    }
    let mut out = Vec::new();
    for item in array {
        let text = item
            .as_str()
            .filter(|text| !text.is_empty() && text.len() <= 256)
            .ok_or_else(|| def_error(&format!("DVPlayer 定义 {field} 包含无效字符串")))?;
        if !out.iter().any(|existing| existing == text) {
            out.push(text.to_string());
        }
    }
    Ok(out)
}

fn parse_host_list(value: Option<&Value>, field: &str) -> Result<Vec<String>> {
    let mut out = Vec::new();
    for raw in string_array(value, field, 512)? {
        if raw.contains("://") || raw.contains('/') || raw.contains('@') || raw.contains(':') {
            return Err(def_error(&format!("DVPlayer 定义 {field} 必须是域名")));
        }
        let (wildcard, bare) = raw
            .strip_prefix("*.")
            .map(|suffix| (true, suffix))
            .unwrap_or((false, raw.as_str()));
        if bare.is_empty() || bare.contains('*') {
            return Err(def_error(&format!("DVPlayer 定义 {field} 包含无效通配符")));
        }
        let normalized = net::normalize_host(bare);
        if normalized.is_empty() || normalized.len() > 255 {
            return Err(def_error(&format!("DVPlayer 定义 {field} 包含无效域名")));
        }
        let host = if wildcard { format!("*.{normalized}") } else { normalized };
        if !out.contains(&host) {
            out.push(host);
        }
    }
    Ok(out)
}

fn parse_capability_list(
    value: Option<&Value>,
    field: &str,
    optional: bool,
    capabilities: &mut Vec<String>,
    optional_capabilities: &mut Vec<String>,
    unsupported: &mut Vec<String>,
    required_unsupported: &mut Vec<String>,
) -> Result<()> {
    for capability in string_array(value, field, 32)? {
        if !matches!(capability.as_str(), "http" | "crypto" | "storage" | "media" | "html" | "live" | "cenc-mp4" | "cenc-dash") {
            let message = format!("未识别的能力：{}", capability.chars().take(64).collect::<String>());
            unsupported.push(message.clone());
            if !optional {
                required_unsupported.push(message);
            }
            continue;
        }
        let target = if optional { &mut *optional_capabilities } else { &mut *capabilities };
        if !target.contains(&capability) {
            target.push(capability);
        }
    }
    Ok(())
}

fn parse_integer_field(obj: &Map<String, Value>, key: &str, default: i64) -> Result<i64> {
    match obj.get(key) {
        None => Ok(default),
        Some(Value::Number(number)) => number
            .as_i64()
            .ok_or_else(|| def_error(&format!("DVPlayer 定义 {key} 必须是整数"))),
        Some(_) => Err(def_error(&format!("DVPlayer 定义 {key} 必须是整数"))),
    }
}

pub fn parse_definition(def: &Value) -> Result<DvPlayerDefinition> {
    let obj = def.as_object().ok_or_else(|| def_error("DVPlayer 源定义不是对象"))?;
    // 缺失字段按旧协议默认值处理；显式类型错误不能静默降级。
    let schema = parse_integer_field(obj, "schema", 1)?;
    let revision = parse_integer_field(obj, "revision", 1)?;
    let id = required_text(obj.get("id"), "id")?;
    let name = required_text(obj.get("name"), "name")?;
    let version = obj.get("version").and_then(codec::scalar_to_string).unwrap_or_else(|| "0".into());
    let publisher = obj.get("publisher").and_then(Value::as_str).unwrap_or("").chars().take(128).collect::<String>();
    let description = obj.get("description").and_then(Value::as_str).unwrap_or("").chars().take(512).collect::<String>();
    if id.len() > 128 || name.len() > 128 || version.len() > 64 {
        return Err(def_error("DVPlayer 定义字段过长"));
    }

    let mut capabilities = Vec::new();
    let mut optional_capabilities = Vec::new();
    let mut unsupported = Vec::new();
    let mut required_unsupported = Vec::new();
    if let Some(list) = obj.get("capabilities") {
        parse_capability_list(
            Some(list),
            "capabilities",
            false,
            &mut capabilities,
            &mut optional_capabilities,
            &mut unsupported,
            &mut required_unsupported,
        )?;
    }
    let mut permissions = Permissions::default();
    let declared_features = if schema == protocol::SCHEMA_V2 {
        let permission_obj = obj
            .get("permissions")
            .and_then(Value::as_object)
            .ok_or_else(|| def_error("DVPlayer v2 定义必须提供 permissions 对象"))?;
        permissions.domains = parse_host_list(permission_obj.get("domains"), "permissions.domains")?;
        permissions.media_domains = parse_host_list(permission_obj.get("mediaDomains"), "permissions.mediaDomains")?;
        permissions.image_domains = parse_host_list(permission_obj.get("imageDomains"), "permissions.imageDomains")?;
        parse_capability_list(
            permission_obj.get("capabilities"),
            "permissions.capabilities",
            false,
            &mut capabilities,
            &mut optional_capabilities,
            &mut unsupported,
            &mut required_unsupported,
        )?;
        if let Some(optional) = permission_obj.get("optionalCapabilities") {
            parse_capability_list(
                Some(optional),
                "permissions.optionalCapabilities",
                true,
                &mut capabilities,
                &mut optional_capabilities,
                &mut unsupported,
                &mut required_unsupported,
            )?;
        }
        permissions.http = match permission_obj.get("http") {
            None => false,
            Some(Value::Bool(value)) => *value,
            Some(_) => return Err(def_error("permissions.http 必须是布尔值")),
        };
        let features = string_array(obj.get("features"), "features", 32)?;
        if features.is_empty() {
            return Err(def_error("DVPlayer v2 定义的 features 不能为空"));
        }
        features
    } else {
        Vec::new()
    };
    if capabilities.iter().any(|c| c == "cenc-mp4" || c == "cenc-dash") {
        unsupported.push("CENC（cenc-mp4 / cenc-dash）：仅支持源提供 ClearKey 的单密钥媒体".into());
    }
    let has_home = is_fn(obj.get("home"));
    let has_filters = is_fn(obj.get("filters"));
    let has_image = is_fn(obj.get("image"));
    let has_libraries = is_fn(obj.get("libraries"));
    let has_list = is_fn(obj.get("list"));
    let has_detail = is_fn(obj.get("detail"));
    let has_play = is_fn(obj.get("play"));
    let has_search = is_fn(obj.get("search"));
    let has_children = is_fn(obj.get("children"));
    if schema == protocol::SCHEMA_V2 {
        if !has_play || !(has_libraries || has_home || has_list) {
            return Err(def_error("DVPlayer v2 定义必须提供 play，以及 libraries / home / list 之一"));
        }
    } else if schema == 1 && (!has_libraries || !has_list || !has_detail || !has_play) {
        return Err(def_error("DVPlayer 定义必须提供 libraries / list / detail / play"));
    } else if schema != 1 && schema != protocol::SCHEMA_V2 {
        let message = format!("不支持的协议主版本：{schema}");
        unsupported.push(message.clone());
        required_unsupported.push(message);
    }
    if schema == protocol::SCHEMA_V2 && revision > protocol::REVISION_V2 {
        let message = format!("不支持的协议修订版本：{revision}");
        unsupported.push(message.clone());
        required_unsupported.push(message);
    }
    if !has_search {
        unsupported.push("脚本未实现 search，搜索不可用".into());
    }
    if !has_children {
        unsupported.push("脚本未实现 children，分集不可用".into());
    }
    let has_programmes = is_fn(obj.get("programmes"));
    let has_resolve_meta = is_fn(obj.get("resolveMeta"));
    let (has_media_playlist, has_media_request) = match obj.get("media") {
        Some(media) => {
            let playlist = is_fn(media.get("playlist"));
            let request = is_fn(media.get("request"));
            (playlist, request)
        }
        None => (false, false),
    };
    if has_media_playlist != has_media_request && (has_media_playlist || has_media_request) {
        unsupported.push("media.playlist 与 media.request 需要成对提供".into());
    }
    let mut features = Vec::new();
    if schema == protocol::SCHEMA_V2 {
        for feature in declared_features {
            let implemented = match feature.as_str() {
                "home" => Some(has_home),
                "libraries" => Some(has_libraries),
                "filters" => Some(has_filters),
                "list" => Some(has_list),
                "search" => Some(has_search),
                "detail" => Some(has_detail),
                "children" => Some(has_children),
                "play" => Some(has_play),
                "programmes" => Some(has_programmes),
                "resolveMeta" => Some(has_resolve_meta),
                "image" => Some(has_image),
                "media" => Some(has_media_playlist && has_media_request),
                _ => None,
            };
            match implemented {
                Some(true) => features.push(feature),
                Some(false) => {
                    let message = format!("声明的功能未实现：{feature}");
                    unsupported.push(message.clone());
                    required_unsupported.push(message);
                }
                None => {
                    let message = format!("未识别的功能：{feature}");
                    unsupported.push(message.clone());
                    required_unsupported.push(message);
                }
            }
        }
    }
    let settings_fields = if let Some(settings) = obj.get("settings") {
        let fields = settings.get("fields").cloned().unwrap_or(Value::Null);
        parse_settings_fields(&fields)?
    } else {
        Vec::new()
    };
    permissions.capabilities = capabilities.clone();
    permissions.optional_capabilities = optional_capabilities.clone();
    permissions.unsupported = unsupported.clone();
    permissions.required_unsupported = required_unsupported.clone();
    Ok(DvPlayerDefinition {
        schema,
        revision,
        id,
        name,
        version,
        publisher,
        description,
        features,
        permissions,
        capabilities,
        unsupported,
        settings_fields,
        has_home,
        has_filters,
        has_image,
        has_libraries,
        has_list,
        has_search,
        has_detail,
        has_children,
        has_play,
        has_media_playlist,
        has_media_request,
        has_programmes,
        has_resolve_meta,
    })
}

fn parse_settings_fields(value: &Value) -> Result<Vec<SettingsField>> {
    let array = match value {
        Value::Null => return Ok(Vec::new()),
        Value::Array(items) => items,
        _ => return Err(def_error("settings.fields 必须是数组")),
    };
    if array.len() > 32 {
        return Err(def_error("settings.fields 过多"));
    }
    let mut fields = Vec::new();
    let mut seen = std::collections::BTreeSet::new();
    for item in array {
        let obj = item.as_object().ok_or_else(|| def_error("settings.fields 条目必须是对象"))?;
        let key = obj.get("key").and_then(Value::as_str).unwrap_or("").trim().to_string();
        if key.is_empty()
            || key.len() > 64
            || !key.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-' | b'.'))
            || !seen.insert(key.clone())
        {
            return Err(def_error("settings.fields key 无效或重复"));
        }
        let label = obj.get("label").and_then(Value::as_str).unwrap_or(&key).trim().chars().take(80).collect::<String>();
        let kind = obj.get("type").and_then(Value::as_str).unwrap_or("text").to_string();
        if !matches!(kind.as_str(), "url" | "text" | "number" | "select" | "bool") {
            return Err(def_error("不支持的设置字段类型"));
        }
        let required = obj.get("required").and_then(Value::as_bool).unwrap_or(false);
        let help = obj.get("help").and_then(Value::as_str).unwrap_or("").chars().take(240).collect::<String>();
        let mut options = Vec::new();
        if kind == "select" {
            let list = obj.get("options").and_then(Value::as_array).cloned().unwrap_or_default();
            if list.len() > MAX_OPTIONS {
                return Err(def_error("设置选项过多"));
            }
            for option in list {
                let Some(opt) = option.as_object() else { continue };
                let value = opt.get("value").cloned().unwrap_or(Value::Null);
                if value.is_null() || codec::scalar_to_string(&value).is_none() {
                    return Err(def_error("设置选项 value 无效"));
                }
                let label = opt.get("label").and_then(Value::as_str).unwrap_or("").to_string();
                options.push(FieldOption { label, value, home: true });
            }
        }
        let default_raw = obj.get("default").cloned().unwrap_or(Value::Null);
        let default = normalize_default(&kind, default_raw, &options)?;
        let min = obj.get("min").and_then(Value::as_f64);
        let max = obj.get("max").and_then(Value::as_f64);
        let step = obj.get("step").and_then(Value::as_f64).filter(|v| *v > 0.0 && *v <= 1000.0);
        fields.push(SettingsField { key, label, kind, required, default, help, min, max, step, options });
    }
    Ok(fields)
}

fn normalize_default(kind: &str, raw: Value, options: &[FieldOption]) -> Result<Value> {
    match kind {
        "number" => match raw {
            Value::Number(n) => Ok(Value::Number(n)),
            Value::String(s) => {
                let parsed: f64 = s.trim().parse().map_err(|_| def_error("数字默认值无效"))?;
                Ok(json!(parsed))
            }
            Value::Null => Ok(Value::Null),
            _ => Err(def_error("数字默认值无效")),
        },
        "bool" => match raw {
            Value::Bool(b) => Ok(Value::Bool(b)),
            Value::Null => Ok(Value::Bool(false)),
            _ => Err(def_error("布尔默认值无效")),
        },
        "select" => {
            if raw.is_null() {
                Ok(options.first().map(|o| o.value.clone()).unwrap_or(Value::Null))
            } else if options.iter().any(|o| o.value == raw) {
                Ok(raw)
            } else if let Some(opt) = options.iter().find(|o| codec::scalar_to_string(&o.value) == codec::scalar_to_string(&raw)) {
                Ok(opt.value.clone())
            } else {
                Err(def_error("选择默认值不在选项中"))
            }
        }
        "url" | "text" => match raw {
            Value::String(s) => Ok(Value::String(s)),
            Value::Null => Ok(Value::String(String::new())),
            _ => Err(def_error("文本默认值必须是字符串")),
        },
        _ => Ok(raw),
    }
}

fn def_error(message: &str) -> MediaError {
    MediaError::Custom {
        code: "INVALID_DEFINITION".into(),
        message: message.to_string(),
        retryable: false,
    }
}

fn is_fn(value: Option<&Value>) -> bool {
    value
        .and_then(|v| v.get("__fn"))
        .and_then(Value::as_bool)
        .unwrap_or(false)
}

fn required_text(value: Option<&Value>, name: &str) -> Result<String> {
    let text = value
        .and_then(codec::scalar_to_string)
        .ok_or_else(|| def_error(&format!("DVPlayer 定义缺少 {name}")))?;
    if text.len() > 256 {
        return Err(def_error(&format!("DVPlayer 定义 {name} 过长")));
    }
    Ok(text)
}
