//! `.strm` 文件解析。
//!
//! `.strm` 是纯文本，第一行有效内容指向真正的媒体：HTTP(S)/RTSP 直链、本地或
//! UNC 路径，或者一个 115 pickcode。生态里还夹着 Kodi / VLC 的属性行和管道头，
//! 这里统一解析成 [`StrmTarget`]，播放层不需要再认识这些写法。
//!
//! 安全边界：strm 是不可信输入。调用方先限制文件大小（[`MAX_STRM_BYTES`]），
//! 这里再限制行数、拒绝未知协议，并对相对路径做逃逸检查。

use std::fmt;
use std::path::{Component, Path, PathBuf};

use crate::models::HttpHeader;

/// 调用方读文件时允许的最大字节数。
pub const MAX_STRM_BYTES: usize = 64 * 1024;
/// 最多看多少行；正常 strm 只有几行。
pub const MAX_STRM_LINES: usize = 600;

/// 目标类型。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TargetKind {
    /// 可以直接交给播放器的 URL（http/https/rtsp/rtmp）。
    Url,
    /// 本地文件、挂载路径或 UNC 路径。
    LocalPath,
    /// 115 pickcode（`115://`），需要网盘登录或 302 服务才能取链。
    Pickcode,
}

/// 解析结果。
#[derive(Debug, Clone)]
pub struct StrmTarget {
    pub kind: TargetKind,
    /// URL 原文（已去掉管道头）、路径原文，或 pickcode。
    pub target: String,
    /// 需要随播放请求带上的头（KODIPROP / EXTVLCOPT / 管道头）。
    pub headers: Vec<HttpHeader>,
    /// URL 里带的 115 pickcode（`?pickcode=` / `/d/<code>`），只作提示。
    pub pickcode: Option<String>,
    /// 不影响播放、但值得提示用户的问题。
    pub warnings: Vec<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StrmError {
    Empty,
    TooLarge,
    TooManyLines,
    UnsupportedScheme,
    BadHeader,
}

impl fmt::Display for StrmError {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        let text = match self {
            Self::Empty => "strm 文件里没有有效地址",
            Self::TooLarge => "strm 文件过大",
            Self::TooManyLines => "strm 文件行数过多",
            Self::UnsupportedScheme => "strm 指向了不支持的协议",
            Self::BadHeader => "strm 请求头格式不正确",
        };
        formatter.write_str(text)
    }
}

impl std::error::Error for StrmError {}

/// 是否是 `.strm` 文件（大小写不敏感）。
pub fn is_strm(path: &Path) -> bool {
    path.extension()
        .and_then(|ext| ext.to_str())
        .is_some_and(|ext| ext.eq_ignore_ascii_case("strm"))
}

/// 从字节解析。处理 BOM、UTF-16、CRLF。
pub fn parse(bytes: &[u8]) -> Result<StrmTarget, StrmError> {
    if bytes.len() > MAX_STRM_BYTES {
        return Err(StrmError::TooLarge);
    }
    let text = decode(bytes);
    parse_text(&text)
}

/// 从已解码的文本解析。
pub fn parse_text(text: &str) -> Result<StrmTarget, StrmError> {
    let mut headers: Vec<HttpHeader> = Vec::new();
    let mut target_line: Option<&str> = None;
    let mut lines = 0;

    for raw in text.lines() {
        lines += 1;
        if lines > MAX_STRM_LINES {
            return Err(StrmError::TooManyLines);
        }
        let line = raw.trim().trim_start_matches('\u{feff}').trim();
        if line.is_empty() {
            continue;
        }
        if let Some(rest) = line.strip_prefix("#EXTVLCOPT:") {
            apply_vlc_option(rest.trim(), &mut headers);
            continue;
        }
        if let Some(rest) = line.strip_prefix("#KODIPROP:") {
            apply_kodi_property(rest.trim(), &mut headers);
            continue;
        }
        if line.starts_with('#') {
            continue;
        }
        target_line = Some(line);
        break;
    }

    let line = target_line.ok_or(StrmError::Empty)?;
    let (raw_target, pipe_headers) = split_pipe_headers(line)?;
    headers.extend(pipe_headers);

    let target = raw_target.trim();
    if target.is_empty() {
        return Err(StrmError::Empty);
    }

    if let Some(code) = pickcode_scheme(target) {
        return Ok(StrmTarget {
            kind: TargetKind::Pickcode,
            target: code.to_owned(),
            headers,
            pickcode: Some(code.to_owned()),
            warnings: Vec::new(),
        });
    }

    let lower = target.to_ascii_lowercase();
    if lower.starts_with("http://")
        || lower.starts_with("https://")
        || lower.starts_with("rtsp://")
        || lower.starts_with("rtspt://")
        || lower.starts_with("rtmp://")
        || lower.starts_with("rtmps://")
    {
        let pickcode = pickcode_from_url(target);
        let mut warnings = Vec::new();
        if let Some(code) = &pickcode {
            warnings.push(format!("链接带 115 pickcode：{code}"));
        }
        return Ok(StrmTarget {
            kind: TargetKind::Url,
            target: target.to_owned(),
            headers,
            pickcode,
            warnings,
        });
    }

    if lower.starts_with("file://") {
        // `file:///path` 去掉 host 空段；`file://server/share` 保留 UNC。
        let raw = &target["file://".len()..];
        let path = if raw.starts_with('/') {
            percent_decode(raw)
        } else {
            percent_decode(raw)
        };
        return Ok(StrmTarget {
            kind: TargetKind::LocalPath,
            target: path,
            headers,
            pickcode: None,
            warnings: Vec::new(),
        });
    }

    // 未知协议：有 `:` 且不是盘符 / UNC / 相对路径。
    if has_unsupported_scheme(target) {
        return Err(StrmError::UnsupportedScheme);
    }

    Ok(StrmTarget {
        kind: TargetKind::LocalPath,
        target: target.to_owned(),
        headers,
        pickcode: None,
        warnings: Vec::new(),
    })
}

/// 把相对路径按 strm 所在目录解析，并拒绝逃出库根。
pub fn resolve_local(base_dir: &Path, target: &str) -> Result<PathBuf, StrmError> {
    let path = Path::new(target);
    let joined = if path.is_absolute() || is_unc(target) || has_drive(target) {
        path.to_path_buf()
    } else {
        base_dir.join(path)
    };
    if joined.components().any(|part| part == Component::ParentDir) {
        return Err(StrmError::UnsupportedScheme);
    }
    Ok(joined)
}

/// URL / 路径里的 115 pickcode。
pub fn pickcode_from_url(url: &str) -> Option<String> {
    let lower = url.to_ascii_lowercase();
    for key in ["pickcode=", "pick_code="] {
        if let Some(index) = lower.find(key) {
            let rest = &url[index + key.len()..];
            let code = rest
                .split(['&', '#', '?', '/'])
                .next()
                .unwrap_or("")
                .trim();
            if valid_pickcode(code) {
                return Some(code.to_owned());
            }
        }
    }
    // `/d/<code>` 形态：code 通常是 20 位左右字母数字。
    for marker in ["/d/", "/115/"] {
        if let Some(index) = lower.find(marker) {
            let rest = &url[index + marker.len()..];
            let code = rest
                .split(['/', '?', '&', '#'])
                .next()
                .unwrap_or("")
                .trim();
            if valid_pickcode(code) {
                return Some(code.to_owned());
            }
        }
    }
    None
}

fn pickcode_scheme(target: &str) -> Option<&str> {
    let rest = target.strip_prefix("115://")?;
    let code = rest.trim().trim_end_matches('/');
    valid_pickcode(code).then_some(code)
}

fn valid_pickcode(code: &str) -> bool {
    (8..=64).contains(&code.len())
        && code
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
}

fn decode(bytes: &[u8]) -> String {
    if bytes.starts_with(&[0xFF, 0xFE]) {
        let units: Vec<u16> = bytes[2..]
            .chunks_exact(2)
            .map(|pair| u16::from_le_bytes([pair[0], pair[1]]))
            .collect();
        String::from_utf16_lossy(&units)
    } else if bytes.starts_with(&[0xFE, 0xFF]) {
        let units: Vec<u16> = bytes[2..]
            .chunks_exact(2)
            .map(|pair| u16::from_be_bytes([pair[0], pair[1]]))
            .collect();
        String::from_utf16_lossy(&units)
    } else {
        String::from_utf8_lossy(bytes).into_owned()
    }
}

fn apply_vlc_option(option: &str, headers: &mut Vec<HttpHeader>) {
    let Some((key, value)) = option.split_once('=') else {
        return;
    };
    let key = key.trim().to_ascii_lowercase();
    let value = value.trim().to_string();
    match key.as_str() {
        "http-user-agent" | "user-agent" => push_header(headers, "User-Agent", value),
        "http-referrer" | "http-referer" | "referer" => {
            push_header(headers, "Referer", value)
        }
        "http-origin" | "origin" => push_header(headers, "Origin", value),
        "http-cookie" | "cookie" => push_header(headers, "Cookie", value),
        _ => {}
    }
}

fn apply_kodi_property(property: &str, headers: &mut Vec<HttpHeader>) {
    // `inputstream.adaptive` 等播放器属性与 HTTP 头无关，忽略。
    let Some((key, value)) = property.split_once('=') else {
        return;
    };
    let key = key.trim().to_ascii_lowercase();
    let value = value.trim().to_string();
    match key.as_str() {
        "http-user-agent" | "user-agent" => push_header(headers, "User-Agent", value),
        "http-referrer" | "http-referer" | "referer" => push_header(headers, "Referer", value),
        "http-origin" | "origin" => push_header(headers, "Origin", value),
        "http-cookie" | "cookie" => push_header(headers, "Cookie", value),
        _ => {}
    }
}

fn push_header(headers: &mut Vec<HttpHeader>, name: &str, value: String) {
    if value.is_empty() || value.contains(['\r', '\n']) {
        return;
    }
    if let Some(existing) = headers.iter_mut().find(|header| header.name.eq_ignore_ascii_case(name))
    {
        existing.value = value;
    } else {
        headers.push(HttpHeader {
            name: name.to_owned(),
            value,
        });
    }
}

/// `URL|User-Agent=…&Referer=…` → URL + 头。
fn split_pipe_headers(line: &str) -> Result<(&str, Vec<HttpHeader>), StrmError> {
    let Some(index) = line.find('|') else {
        return Ok((line, Vec::new()));
    };
    let (target, raw) = line.split_at(index);
    let raw = &raw[1..];
    let mut headers = Vec::new();
    for pair in raw.split('&') {
        if pair.trim().is_empty() {
            continue;
        }
        let Some((key, value)) = pair.split_once('=') else {
            return Err(StrmError::BadHeader);
        };
        let key = percent_decode(key.trim());
        let value = percent_decode(value.trim());
        if key.is_empty() || value.contains(['\r', '\n']) {
            return Err(StrmError::BadHeader);
        }
        let canonical = match key.to_ascii_lowercase().as_str() {
            "user-agent" => "User-Agent",
            "referer" | "referrer" => "Referer",
            "origin" => "Origin",
            "cookie" => "Cookie",
            _ => key.as_str(),
        };
        push_header(&mut headers, canonical, value);
    }
    Ok((target, headers))
}

fn percent_decode(text: &str) -> String {
    let bytes = text.as_bytes();
    let mut out: Vec<u8> = Vec::with_capacity(bytes.len());
    let mut index = 0;
    while index < bytes.len() {
        if bytes[index] == b'%' && index + 2 < bytes.len() {
            // % 后可能紧跟多字节 UTF-8 字符（如 /media/电影100%中.mkv 的字面 %），
            // 按字节切片再转 str，避免 str 切片落在字符内部 panic。
            let hex = &bytes[index + 1..index + 3];
            if let Ok(hex) = std::str::from_utf8(hex) {
                if let Ok(value) = u8::from_str_radix(hex, 16) {
                    out.push(value);
                    index += 3;
                    continue;
                }
            }
        }
        out.push(bytes[index]);
        index += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn has_drive(text: &str) -> bool {
    let bytes = text.as_bytes();
    bytes.len() >= 3
        && bytes[0].is_ascii_alphabetic()
        && bytes[1] == b':'
        && (bytes[2] == b'\\' || bytes[2] == b'/')
}

fn is_unc(text: &str) -> bool {
    text.starts_with("\\\\") || text.starts_with("//")
}

fn has_unsupported_scheme(text: &str) -> bool {
    if has_drive(text) || is_unc(text) {
        return false;
    }
    if text.starts_with('/') || text.starts_with("./") || text.starts_with("../") {
        return false;
    }
    let Some(colon) = text.find(':') else {
        return false;
    };
    let head = &text[..colon];
    !head.is_empty()
        && head
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '+' || c == '-' || c == '.')
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_plain_url() {
        let target = parse_text("https://example.com/movie.mkv\n").unwrap();
        assert_eq!(target.kind, TargetKind::Url);
        assert_eq!(target.target, "https://example.com/movie.mkv");
        assert!(target.headers.is_empty());
    }

    #[test]
    fn parses_bom_crlf_and_comments() {
        let text = "\u{feff}# comment\r\n\r\n#KODIPROP:inputstream=inputstream.adaptive\r\nhttp://cdn/x.mkv\r\n";
        let target = parse_text(text).unwrap();
        assert_eq!(target.target, "http://cdn/x.mkv");
    }

    #[test]
    fn parses_vlc_options() {
        let text = "#EXTVLCOPT:http-user-agent=VLC/3.0\n#EXTVLCOPT:http-referrer=https://a.test/\nhttp://cdn/x.mkv\n";
        let target = parse_text(text).unwrap();
        assert_eq!(target.headers.len(), 2);
        assert_eq!(target.headers[0].name, "User-Agent");
        assert_eq!(target.headers[0].value, "VLC/3.0");
        assert_eq!(target.headers[1].name, "Referer");
    }

    #[test]
    fn parses_pipe_headers() {
        let target = parse_text(
            "https://a.test/x.mkv|User-Agent=My%20Player&Referer=https%3A%2F%2Fb.test%2F\n",
        )
        .unwrap();
        assert_eq!(target.target, "https://a.test/x.mkv");
        assert_eq!(target.headers[0].value, "My Player");
        assert_eq!(target.headers[1].value, "https://b.test/");
    }

    #[test]
    fn parses_pickcode_scheme() {
        let target = parse_text("115://abcdefgh12345678\n").unwrap();
        assert_eq!(target.kind, TargetKind::Pickcode);
        assert_eq!(target.target, "abcdefgh12345678");
    }

    #[test]
    fn extracts_pickcode_from_url() {
        assert_eq!(
            pickcode_from_url("http://nas:5244/d/115/movie.mkv?pickcode=abcdefgh12345678")
                .as_deref(),
            Some("abcdefgh12345678")
        );
        assert_eq!(
            pickcode_from_url("https://x/d/abcdefgh12345678/movie.mkv").as_deref(),
            Some("abcdefgh12345678")
        );
    }

    #[test]
    fn treats_windows_and_unc_paths_as_local() {
        assert_eq!(
            parse_text("F:\\Movies\\a.mkv").unwrap().kind,
            TargetKind::LocalPath
        );
        assert_eq!(
            parse_text("\\\\NAS\\share\\a.mkv").unwrap().kind,
            TargetKind::LocalPath
        );
        assert_eq!(
            parse_text("/mnt/media/a.mkv").unwrap().kind,
            TargetKind::LocalPath
        );
    }

    #[test]
    fn rejects_dangerous_scheme() {
        assert_eq!(
            parse_text("javascript:alert(1)").unwrap_err(),
            StrmError::UnsupportedScheme
        );
        assert_eq!(
            parse_text("data:text/plain,hi").unwrap_err(),
            StrmError::UnsupportedScheme
        );
    }

    #[test]
    fn rejects_relative_escape() {
        assert!(resolve_local(Path::new("/library"), "../outside.mkv").is_err());
        assert_eq!(
            resolve_local(Path::new("/library"), "sub/a.mkv").unwrap(),
            PathBuf::from("/library/sub/a.mkv")
        );
    }

    #[test]
    fn decodes_utf16() {
        let mut bytes = vec![0xFF, 0xFE];
        for unit in "https://a.test/x.mkv".encode_utf16() {
            bytes.extend_from_slice(&unit.to_le_bytes());
        }
        assert_eq!(parse(&bytes).unwrap().target, "https://a.test/x.mkv");
    }

    #[test]
    fn rejects_empty_and_oversized() {
        assert_eq!(parse_text("\n# c\n").unwrap_err(), StrmError::Empty);
        let big = vec![b'a'; MAX_STRM_BYTES + 1];
        assert_eq!(parse(&big).unwrap_err(), StrmError::TooLarge);
    }

    #[test]
    fn ignores_unknown_kodi_properties() {
        let target =
            parse_text("#KODIPROP:inputstream=inputstream.adaptive\nhttp://a/x.mpd\n").unwrap();
        assert!(target.headers.is_empty());
        assert_eq!(target.kind, TargetKind::Url);
    }

    #[test]
    fn percent_decode_keeps_literal_percent_before_multibyte() {
        // 字面 % 后紧跟多字节字符（如 /media/电影100%中.mkv）：
        // % 不是合法转义，按字面保留，不能 panic。
        assert_eq!(percent_decode("/media/电影100%中.mkv"), "/media/电影100%中.mkv");
        assert_eq!(percent_decode("%E4%B8%AD"), "中");
    }

    #[test]
    fn percent_decodes_multibyte_after_percent_in_file_path() {
        // file:// 热路径：中文文件名里混着字面 %，解码不能越字符边界。
        let target = parse_text("file:///media/%E7%94%B5%E5%BD%B1100%中.mkv").unwrap();
        assert_eq!(target.kind, TargetKind::LocalPath);
        assert_eq!(target.target, "/media/电影100%中.mkv");
    }

    #[test]
    fn percent_decodes_multibyte_after_percent_in_pipe_headers() {
        // split_pipe_headers 热路径：header 值里同样可能出现字面 % + 多字节字符。
        let target = parse_text("https://a.test/x.mkv|Referer=%E4%B8%AD%中\n").unwrap();
        assert_eq!(target.target, "https://a.test/x.mkv");
        assert_eq!(target.headers[0].name, "Referer");
        assert_eq!(target.headers[0].value, "中%中");
    }
}
