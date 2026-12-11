//! 读取视频旁边的 Kodi / Emby / Jellyfin NFO。
//!
//! 只解析本地文件，不下载远程图片；`<thumb>https://…</thumb>` 会被忽略。
//! 解析失败不报错，返回空元数据，让调用方回退到文件名。

use std::fs;
use std::path::{Path, PathBuf};

use crate::models::Person;

/// 单个 NFO 的大小上限。
pub const MAX_NFO_BYTES: u64 = 256 * 1024;

#[derive(Debug, Clone, Default)]
pub struct NfoMeta {
    pub title: Option<String>,
    pub original_title: Option<String>,
    pub overview: Option<String>,
    pub year: Option<i32>,
    pub rating: Option<f64>,
    pub runtime_seconds: Option<u64>,
    pub genres: Vec<String>,
    pub people: Vec<Person>,
    pub tmdb_id: Option<String>,
    pub imdb_id: Option<String>,
    pub poster: Option<PathBuf>,
    pub fanart: Option<PathBuf>,
    pub logo: Option<PathBuf>,
}

impl NfoMeta {
    pub fn is_empty(&self) -> bool {
        self.title.is_none()
            && self.original_title.is_none()
            && self.overview.is_none()
            && self.year.is_none()
            && self.rating.is_none()
            && self.runtime_seconds.is_none()
            && self.genres.is_empty()
            && self.people.is_empty()
            && self.tmdb_id.is_none()
            && self.imdb_id.is_none()
            && self.poster.is_none()
            && self.fanart.is_none()
            && self.logo.is_none()
    }
}

/// 读一个 NFO。文件不存在、太大或读失败都返回空元数据。
pub fn read(path: &Path, base: &Path) -> NfoMeta {
    let Ok(meta) = fs::metadata(path) else {
        return NfoMeta::default();
    };
    if !meta.is_file() || meta.len() > MAX_NFO_BYTES {
        return NfoMeta::default();
    }
    let Ok(bytes) = fs::read(path) else {
        return NfoMeta::default();
    };
    let text = decode(&bytes);
    let dir = path.parent().unwrap_or(base);
    parse(&text, dir, base)
}

/// 解析 NFO 文本。`dir` 是 NFO 所在目录，`base` 是库根（图片不能逃出它）。
pub fn parse(xml: &str, dir: &Path, base: &Path) -> NfoMeta {
    let mut meta = NfoMeta::default();
    let tags = leaves(xml);
    let mut last_actor: Option<usize> = None;

    for tag in &tags {
        let path = tag.path.as_str();
        if path.ends_with("/title") || path == "title" {
            if meta.title.is_none() && !tag.text.trim().is_empty() {
                meta.title = Some(tag.text.trim().to_string());
            }
        } else if path.ends_with("/originaltitle") || path == "originaltitle" {
            if !tag.text.trim().is_empty() {
                meta.original_title = Some(tag.text.trim().to_string());
            }
        } else if path.ends_with("/plot")
            || path.ends_with("/outline")
            || path.ends_with("/overview")
        {
            if meta.overview.is_none() && !tag.text.trim().is_empty() {
                meta.overview = Some(tag.text.trim().to_string());
            }
        } else if path.ends_with("/year") || path.ends_with("/premiered") {
            let value = tag.text.trim();
            let year = value.get(..4).and_then(|head| head.parse::<i32>().ok());
            if year.is_some() {
                meta.year = year;
            }
        } else if path.ends_with("/rating") {
            let value = tag.text.split('/').next().unwrap_or("").trim();
            if let Ok(rating) = value.parse::<f64>() {
                if rating > 0.0 && rating <= 10.0 {
                    meta.rating = Some(rating);
                }
            }
        } else if path.ends_with("/runtime") {
            if let Ok(minutes) = tag.text.trim().parse::<u64>() {
                if minutes > 0 {
                    meta.runtime_seconds = Some(minutes.saturating_mul(60));
                }
            }
        } else if path.ends_with("/genre") {
            let name = tag.text.trim();
            if !name.is_empty() && !meta.genres.iter().any(|genre| genre == name) {
                meta.genres.push(name.to_string());
            }
        } else if path.ends_with("/director") {
            let name = tag.text.trim();
            if !name.is_empty()
                && !meta
                    .people
                    .iter()
                    .any(|person| person.name == name && person.job.as_deref() == Some("导演"))
            {
                meta.people.push(Person {
                    id: String::new(),
                    name: name.to_string(),
                    role: None,
                    job: Some("导演".into()),
                    image_path: None,
                });
            }
        } else if path.ends_with("/actor/name") || path == "actor/name" {
            let name = tag.text.trim();
            if !name.is_empty() {
                meta.people.push(Person {
                    id: String::new(),
                    name: name.to_string(),
                    role: None,
                    job: Some("演员".into()),
                    image_path: None,
                });
                last_actor = Some(meta.people.len() - 1);
            }
        } else if path.ends_with("/actor/role") || path == "actor/role" {
            if let Some(index) = last_actor {
                if let Some(person) = meta.people.get_mut(index) {
                    let role = tag.text.trim();
                    if !role.is_empty() {
                        person.role = Some(role.to_string());
                    }
                }
            }
        } else if path.ends_with("/uniqueid") {
            let kind = tag
                .attrs
                .iter()
                .find(|(key, _)| key == "type")
                .map(|(_, value)| value.to_ascii_lowercase())
                .unwrap_or_default();
            let value = tag.text.trim().to_string();
            if !value.is_empty() {
                match kind.as_str() {
                    "tmdb" => meta.tmdb_id = Some(value),
                    "imdb" => meta.imdb_id = Some(value),
                    _ => {}
                }
            }
        } else if path.ends_with("/tmdbid") || path == "tmdbid" {
            let value: String = tag.text.chars().filter(|c| c.is_ascii_digit()).collect();
            if !value.is_empty() {
                meta.tmdb_id = Some(value);
            }
        } else if path.ends_with("/fanart/thumb") || path.ends_with("/art/fanart") {
            if meta.fanart.is_none() {
                meta.fanart = resolve_image(dir, base, &tag.text);
            }
        } else if path.ends_with("/art/poster") || path.ends_with("/art/thumb") {
            if meta.poster.is_none() {
                meta.poster = resolve_image(dir, base, &tag.text);
            }
        } else if path.ends_with("/logo") || path.ends_with("/art/logo") {
            if meta.logo.is_none() {
                meta.logo = resolve_image(dir, base, &tag.text);
            }
        } else if path.ends_with("/thumb") || path == "thumb" {
            if path.starts_with("set/") {
                continue;
            }
            let is_poster = tag
                .attrs
                .iter()
                .any(|(key, value)| key == "aspect" && value == "poster");
            if meta.poster.is_none() || is_poster {
                if let Some(found) = resolve_image(dir, base, &tag.text) {
                    meta.poster = Some(found);
                }
            }
        }
    }

    for (index, person) in meta.people.iter_mut().enumerate() {
        if person.id.is_empty() {
            person.id = format!("p{index}-{}", person.name);
        }
    }
    meta
}

fn decode(bytes: &[u8]) -> String {
    let bytes = bytes.strip_prefix(&[0xEF, 0xBB, 0xBF]).unwrap_or(bytes);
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

/// 只认本地存在、且在库根内的图片；远程 URL 不下载。
fn resolve_image(dir: &Path, base: &Path, text: &str) -> Option<PathBuf> {
    let text = text.trim();
    if text.is_empty() || text.starts_with("http://") || text.starts_with("https://") {
        return None;
    }
    let path = PathBuf::from(text);
    let full = if path.is_absolute() { path } else { dir.join(path) };
    // 先做词法检查：`dir/../outside` 的字符串前缀仍然是 dir，starts_with
    // 会误判为库内路径。
    if full
        .components()
        .any(|part| part == std::path::Component::ParentDir)
    {
        return None;
    }
    if !full.is_file() || !full.starts_with(base) {
        return None;
    }
    Some(full)
}

struct Leaf {
    path: String,
    text: String,
    attrs: Vec<(String, String)>,
}

fn leaves(xml: &str) -> Vec<Leaf> {
    struct Open {
        name: String,
        attrs: Vec<(String, String)>,
    }
    let mut out = Vec::new();
    let mut stack: Vec<Open> = Vec::new();
    let mut pos = 0;

    while pos < xml.len() {
        let Some(offset) = xml[pos..].find('<') else {
            break;
        };
        let lt = pos + offset;
        if lt > pos {
            let text = decode_entities(xml[pos..lt].trim());
            if !text.is_empty() {
                if let Some(top) = stack.last() {
                    out.push(Leaf {
                        path: stack
                            .iter()
                            .map(|open| open.name.as_str())
                            .collect::<Vec<_>>()
                            .join("/"),
                        text,
                        attrs: top.attrs.clone(),
                    });
                }
            }
        }
        if xml[lt..].starts_with("<!--") {
            match xml[lt..].find("-->") {
                Some(end) => {
                    pos = lt + end + 3;
                    continue;
                }
                None => break,
            }
        }
        if xml[lt..].starts_with("<![CDATA[") {
            match xml[lt..].find("]]>") {
                Some(end) => {
                    let text = xml[lt + 9..lt + end].trim().to_string();
                    if !text.is_empty() {
                        if let Some(top) = stack.last() {
                            out.push(Leaf {
                                path: stack
                                    .iter()
                                    .map(|open| open.name.as_str())
                                    .collect::<Vec<_>>()
                                    .join("/"),
                                text,
                                attrs: top.attrs.clone(),
                            });
                        }
                    }
                    pos = lt + end + 3;
                    continue;
                }
                None => break,
            }
        }
        let Some(close) = xml[lt..].find('>') else {
            break;
        };
        let inner = &xml[lt + 1..lt + close];
        pos = lt + close + 1;
        if inner.starts_with('?') || inner.starts_with('!') {
            continue;
        }
        if inner.starts_with('/') {
            stack.pop();
            continue;
        }
        let self_closing = inner.ends_with('/');
        let body = inner.trim_end_matches('/');
        let name_end = body.find(char::is_whitespace).unwrap_or(body.len());
        let name = &body[..name_end];
        if name.is_empty() {
            continue;
        }
        if !self_closing {
            stack.push(Open {
                name: name.to_string(),
                attrs: attrs(&body[name_end..]),
            });
        }
    }
    out
}

fn attrs(text: &str) -> Vec<(String, String)> {
    let mut out = Vec::new();
    let mut rest = text.trim();
    while let Some(eq) = rest.find('=') {
        let key = rest[..eq].trim();
        let after = rest[eq + 1..].trim_start();
        let Some(quote) = after.chars().next().filter(|c| *c == '"' || *c == '\'') else {
            break;
        };
        let Some(end) = after[1..].find(quote) else {
            break;
        };
        if !key.is_empty() {
            out.push((key.to_string(), decode_entities(&after[1..1 + end])));
        }
        rest = &after[1 + end + 1..];
    }
    out
}

fn decode_entities(text: &str) -> String {
    if !text.contains('&') {
        return text.to_string();
    }
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    while let Some(index) = rest.find('&') {
        out.push_str(&rest[..index]);
        let tail = &rest[index..];
        let Some(end) = tail.find(';') else {
            out.push_str(tail);
            return out;
        };
        let entity = &tail[1..end];
        let decoded = match entity {
            "amp" => Some('&'),
            "lt" => Some('<'),
            "gt" => Some('>'),
            "quot" => Some('"'),
            "apos" => Some('\''),
            _ if entity.starts_with("#x") || entity.starts_with("#X") => {
                u32::from_str_radix(&entity[2..], 16).ok().and_then(char::from_u32)
            }
            _ if entity.starts_with('#') => {
                entity[1..].parse::<u32>().ok().and_then(char::from_u32)
            }
            _ => None,
        };
        match decoded {
            Some(ch) => {
                out.push(ch);
                rest = &tail[end + 1..];
            }
            None => {
                out.push('&');
                rest = &tail[1..];
            }
        }
    }
    out.push_str(rest);
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    fn temp_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "dvplayer-nfo-{}-{}",
            name,
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn parses_movie_nfo() {
        let dir = temp_dir("movie");
        let poster = dir.join("poster.jpg");
        fs::write(&poster, b"img").unwrap();
        let xml = r#"<?xml version="1.0"?>
<movie>
  <title>沙丘</title>
  <originaltitle>Dune</originaltitle>
  <plot>保罗·厄崔迪</plot>
  <year>2021</year>
  <rating>8.1</rating>
  <runtime>155</runtime>
  <genre>科幻</genre>
  <uniqueid type="tmdb">438631</uniqueid>
  <uniqueid type="imdb">tt1160419</uniqueid>
  <director>丹尼斯·维伦纽瓦</director>
  <actor><name>提莫西·查拉梅</name><role>保罗</role></actor>
  <thumb aspect="poster">poster.jpg</thumb>
</movie>"#;
        let meta = parse(xml, &dir, &dir);
        assert_eq!(meta.title.as_deref(), Some("沙丘"));
        assert_eq!(meta.original_title.as_deref(), Some("Dune"));
        assert_eq!(meta.year, Some(2021));
        assert_eq!(meta.rating, Some(8.1));
        assert_eq!(meta.runtime_seconds, Some(155 * 60));
        assert_eq!(meta.tmdb_id.as_deref(), Some("438631"));
        assert_eq!(meta.imdb_id.as_deref(), Some("tt1160419"));
        assert_eq!(meta.poster.as_deref(), Some(poster.as_path()));
        assert_eq!(meta.people.len(), 2);
        assert_eq!(meta.people[1].role.as_deref(), Some("保罗"));
        fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn ignores_remote_and_escaping_images() {
        let dir = temp_dir("escape");
        let outside = dir.parent().unwrap().join("outside-poster.jpg");
        fs::write(&outside, b"x").unwrap();
        let xml = format!(
            "<movie><title>A</title><thumb>https://x/p.jpg</thumb><thumb>../outside-poster.jpg</thumb></movie>"
        );
        let meta = parse(&xml, &dir, &dir);
        assert!(meta.poster.is_none());
        fs::remove_dir_all(&dir).unwrap();
        let _ = fs::remove_file(&outside);
    }

    #[test]
    fn decodes_entities() {
        assert_eq!(decode_entities("A &amp; B &#x4E2D;"), "A & B 中");
    }

    #[test]
    fn reads_real_file() {
        let dir = temp_dir("read");
        let nfo = dir.join("movie.nfo");
        let mut file = fs::File::create(&nfo).unwrap();
        write!(file, "<movie><title>X</title></movie>").unwrap();
        let meta = read(&nfo, &dir);
        assert_eq!(meta.title.as_deref(), Some("X"));
        fs::remove_dir_all(&dir).unwrap();
    }
}
