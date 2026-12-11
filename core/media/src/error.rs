use serde::{Deserialize, Serialize};

/// 统一错误。
#[derive(Debug, thiserror::Error)]
pub enum MediaError {
    #[error("http error: {0}")]
    Http(#[from] reqwest::Error),

    #[error("json error: {0}")]
    Json(#[from] serde_json::Error),

    #[error("api error {code}: {msg}")]
    Api { code: i64, msg: String },

    /// 适配器回报的结构化失败：带机器可读的 code 与是否可重试。
    /// 界面按 code 决定提示，不靠解析 message 文本。
    #[error("{message}")]
    Provider {
        code: &'static str,
        message: &'static str,
        retryable: bool,
    },

    #[error("{0}")]
    Other(String),
}

pub type Result<T> = std::result::Result<T, MediaError>;

/// 清洗跨 FFI 边界的错误文本（item 243）：在 [`crate::ffi::reply`] 出口统一应用。
///
/// 服务器响应外壳的 msg、网络错误链等都是不受信文本，会原样进三端界面与日志。
/// 口径与三端外壳的 sanitizeErrorDetail 一致（item 126 / item 234 已评审）：
/// 去 ISO 控制字符（U+0000–U+001F、U+007F–U+009F，防终端 / 日志 / toast 注入）、
/// 收首尾空白、限长 200 字符加省略号。
///
/// 只清边界输出：核心内部逻辑仍拿原文，匹配 / 重试判断都靠 code 不靠文本，
/// 不受影响。超长诊断文本（解析错误的原文摘录、http 错误链）截到 200 字符，
/// 头部足以定位问题，与三端各自限长的口径对齐。
pub(crate) fn sanitize_error_text(value: &str) -> String {
    const MAX_CHARS: usize = 200;

    let cleaned: String = value
        .chars()
        .filter(|c| !matches!(c, '\u{0}'..='\u{1F}' | '\u{7F}'..='\u{9F}'))
        .collect();
    let trimmed = cleaned.trim();
    if trimmed.chars().count() > MAX_CHARS {
        let mut truncated: String = trimmed.chars().take(MAX_CHARS).collect();
        truncated.push('…');
        truncated
    } else {
        trimmed.to_owned()
    }
}

/// 飞牛 / Emby 的通用响应外壳。
#[derive(Debug, Deserialize)]
pub struct ApiEnvelope<T> {
    #[serde(default)]
    pub code: i64,
    pub msg: Option<String>,
    pub data: Option<T>,
}

/// RFC 3986 百分号编码：只保留 unreserved，空格编成 %20。
pub fn percent_encode(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for b in value.as_bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(*b as char)
            }
            _ => out.push_str(&format!("%{:02X}", b)),
        }
    }
    out
}

/// 只解 %XX，不把 `+` 当空格（等价于 JS 的 decodeURIComponent）。
pub fn percent_decode(value: &str) -> String {
    let bytes = value.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            let hi = (bytes[i + 1] as char).to_digit(16);
            let lo = (bytes[i + 2] as char).to_digit(16);
            if let (Some(hi), Some(lo)) = (hi, lo) {
                out.push((hi * 16 + lo) as u8);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// 序列化辅助：紧凑 JSON，签名与发送共用同一份字符串。
pub fn compact_json<T: Serialize>(value: &T) -> Result<String> {
    Ok(serde_json::to_string(value)?)
}

#[cfg(test)]
mod tests {
    use super::sanitize_error_text;

    /// 控制字符整体移除（不是替换成空格），与三端 filterNot / Where(!IsControl) 一致。
    #[test]
    fn strips_iso_control_characters() {
        assert_eq!(sanitize_error_text("a\nb\tc\0d\u{7F}e"), "abcde");
        // C1 控制字符同样移除。
        assert_eq!(sanitize_error_text("x\u{80}y\u{9F}z"), "xyz");
    }

    /// 先去控制字符再 trim：控制字符清掉后露出的首尾空白也要收掉。
    /// 输入 "\u{7}  err\n" 钉住顺序：若先 trim 再去控制字符，首部的 \u{7}
    /// 挡住 trim，会剩 "  err" 而红。
    #[test]
    fn trims_after_stripping() {
        assert_eq!(sanitize_error_text("  err  "), "err");
        assert_eq!(sanitize_error_text("\u{7}  err\n"), "err");
        assert_eq!(sanitize_error_text(""), "");
        assert_eq!(sanitize_error_text("\u{7}\u{1F}"), "");
    }

    /// 限长按字符数（中文一个算一个），超出截断加省略号；恰好 200 不动。
    #[test]
    fn caps_at_200_chars_with_ellipsis() {
        let exactly = "字".repeat(200);
        assert_eq!(sanitize_error_text(&exactly), exactly);

        let over = "字".repeat(201);
        let capped = sanitize_error_text(&over);
        assert_eq!(capped.chars().count(), 201); // 200 字符 + 省略号
        assert!(capped.ends_with('…'));
        assert_eq!(capped.chars().take(200).collect::<String>(), exactly);

        let ascii = "a".repeat(500);
        let capped = sanitize_error_text(&ascii);
        assert_eq!(capped.chars().count(), 201);
        assert!(capped.ends_with('…'));
    }

    /// 外壳按文本匹配的错误码 / 提示（云登录面板匹配 AUTH_EXPIRED、不存在）
    /// 必须原样穿过清洗，不能被截掉或改动。
    #[test]
    fn machine_readable_prefixes_survive() {
        assert_eq!(
            sanitize_error_text("AUTH_EXPIRED: 登录会话不存在或已过期，请重新获取二维码"),
            "AUTH_EXPIRED: 登录会话不存在或已过期，请重新获取二维码"
        );
    }

    /// 正常的服务器错误文本（飞牛 / Emby 回的一句话）原样保留。
    #[test]
    fn normal_server_message_unchanged() {
        assert_eq!(
            sanitize_error_text("token 已过期，请重新登录"),
            "token 已过期，请重新登录"
        );
    }
}
