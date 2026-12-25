//! 可逆、无歧义的内部 ID 编码。
//!
//! 聚合层用 `<sourceId>:<rawId>` 定位条目，源内部 ID 不依赖标题或播放地址。
//! 这里统一为 `~<tag>.<base64url(JSON 字符串数组)>`：不含冒号，原样保留
//! 来源侧的原始标识（数字也按字符串编码，原值保存在片段里）。

use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine as _;
use serde_json::Value;

use crate::error::{MediaError, Result};

pub fn encode(tag: &str, parts: &[String]) -> String {
    let json = serde_json::to_vec(parts).unwrap_or_else(|_| b"[]".to_vec());
    format!("~{}.{}", tag, URL_SAFE_NO_PAD.encode(json))
}

pub fn decode(raw: &str) -> Result<(String, Vec<String>)> {
    let invalid = || MediaError::Custom {
        code: "NOT_FOUND".into(),
        message: "选集标识无效，请重新打开详情".into(),
        retryable: false,
    };
    let rest = raw.strip_prefix('~').ok_or_else(invalid)?;
    let (tag, body) = rest.split_once('.').ok_or_else(invalid)?;
    if tag.len() != 1 {
        return Err(invalid());
    }
    let bytes = URL_SAFE_NO_PAD.decode(body).map_err(|_| invalid())?;
    if bytes.len() > 8192 {
        return Err(invalid());
    }
    let values: Vec<Value> = serde_json::from_slice(&bytes).map_err(|_| invalid())?;
    let mut parts = Vec::with_capacity(values.len());
    for value in values {
        match value {
            Value::String(text) => parts.push(text),
            Value::Number(number) => parts.push(number.to_string()),
            Value::Bool(flag) => parts.push(flag.to_string()),
            _ => return Err(invalid()),
        }
    }
    Ok((tag.to_string(), parts))
}

pub fn scalar_to_string(value: &Value) -> Option<String> {
    match value {
        Value::String(text) => {
            let trimmed = text.trim();
            (!trimmed.is_empty()).then(|| trimmed.to_string())
        }
        Value::Number(number) => Some(number.to_string()),
        Value::Bool(flag) => Some(flag.to_string()),
        _ => None,
    }
}

/// 协议引用可以是标量 id，也可以是 `{ "kind": "...", "id": "..." }` 对象；这里只取 id。
fn ref_scalar_to_string(value: &Value) -> Option<String> {
    match value {
        Value::String(text) if !text.is_empty() => Some(text.clone()),
        Value::Number(number) => Some(number.to_string()),
        Value::Bool(flag) => Some(flag.to_string()),
        _ => None,
    }
}

/// 引用 ID 是不透明字符串，原样保留，不能 trim 或改写。
pub fn ref_to_string(value: &Value) -> Option<String> {
    match value {
        Value::Object(obj) => obj.get("id").and_then(ref_scalar_to_string),
        _ => ref_scalar_to_string(value),
    }
}

/// 引用对象附带的类型名；条目未显式给出 `kind` 时用于推断。
pub fn ref_kind(value: &Value) -> Option<String> {
    let kind = value.as_object()?.get("kind")?.as_str()?.trim();
    (!kind.is_empty()).then(|| kind.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_and_rejects_malformed() {
        let id = encode("e", &["内容:1".into(), "2".into(), "3".into()]);
        assert!(!id.contains(':'));
        assert!(id.starts_with("~e."));
        let (tag, parts) = decode(&id).unwrap();
        assert_eq!(tag, "e");
        assert_eq!(parts, vec!["内容:1", "2", "3"]);
        assert!(decode("bad").is_err());
        assert!(decode("~e.").is_err());
        assert!(decode("~ee.abc").is_err());
        assert_eq!(
            ref_to_string(&Value::String(" 42 ".into())),
            Some(" 42 ".into())
        );
    }
}
