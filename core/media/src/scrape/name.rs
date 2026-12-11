//! 文件名 / 目录名 → 标题、年份、季集、TMDB id。
//!
//! 只做纯文本解析，不碰磁盘。刮削和 strm 库共用同一套规则，避免两边对
//! 「第几集」的判断不一致。

use crate::sources::fnos::parse_episode_number;
use crate::text::{clean_title, year_of};

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ParsedName {
    pub title: String,
    pub year: Option<i32>,
    pub season: Option<i32>,
    pub episode: Option<i32>,
    pub tmdb_id: Option<String>,
}

/// 解析一个文件名或目录名（带不带扩展名都行）。
pub fn parse(raw: &str) -> ParsedName {
    let (without_ids, tmdb_id) = take_external_ids(raw);
    let stem = strip_extension(without_ids.trim());
    let (season, episode) = season_episode(stem);
    let cleaned = strip_year_token(&strip_episode_tokens(&clean_title(stem)));
    let year = year_of(stem).or_else(|| year_of(raw));
    let title = if cleaned.trim().is_empty() {
        let fallback = clean_title(stem);
        if fallback.trim().is_empty() {
            stem.trim().to_string()
        } else {
            fallback
        }
    } else {
        cleaned.trim().to_string()
    };
    ParsedName {
        title,
        year,
        season,
        episode,
        tmdb_id,
    }
}

/// `{tmdbid=123}` / `[tmdb=123]` / `{tmdb-123}` / `[imdb-tt123]`。
fn take_external_ids(raw: &str) -> (String, Option<String>) {
    let lower = raw.to_ascii_lowercase();
    let mut tmdb = None;
    let mut out = String::with_capacity(raw.len());
    let mut index = 0;
    while index < raw.len() {
        let rest = &lower[index..];
        let open = rest.find(['{', '[']);
        let Some(open) = open else {
            out.push_str(&raw[index..]);
            break;
        };
        let open_at = index + open;
        let open_char = raw.as_bytes()[open_at] as char;
        let close_char = if open_char == '{' { '}' } else { ']' };
        out.push_str(&raw[index..open_at]);
        let Some(close) = raw[open_at + 1..].find(close_char) else {
            out.push_str(&raw[open_at..]);
            break;
        };
        let close_at = open_at + 1 + close;
        let body = &raw[open_at + 1..close_at];
        let body_lower = body.to_ascii_lowercase();
        let is_tmdb = ["tmdbid=", "tmdb=", "tmdb-", "tmdbid-"]
            .iter()
            .find_map(|prefix| body_lower.strip_prefix(prefix));
        if let Some(value) = is_tmdb {
            let digits: String = value.chars().filter(|c| c.is_ascii_digit()).collect();
            if !digits.is_empty() && tmdb.is_none() {
                tmdb = Some(digits);
                index = close_at + 1;
                continue;
            }
        }
        // 不是外部 id 的方括号原样保留，交给 clean_title 处理。
        out.push_str(&raw[open_at..=close_at]);
        index = close_at + 1;
    }
    (out, tmdb)
}

fn strip_extension(name: &str) -> &str {
    let Some(dot) = name.rfind('.') else {
        return name;
    };
    let ext = &name[dot + 1..];
    if (2..=5).contains(&ext.len()) && ext.chars().all(|c| c.is_ascii_alphanumeric()) {
        &name[..dot]
    } else {
        name
    }
}

/// `S01E02` / `s1e2` / `第 1 季第 2 集`。
fn season_episode(text: &str) -> (Option<i32>, Option<i32>) {
    let episode = parse_episode_number(text);
    let lower = text.to_lowercase();
    let bytes = lower.as_bytes();
    let mut index = 0;
    let mut season = None;
    while index < bytes.len() {
        if bytes[index] == b's' && (index == 0 || !bytes[index - 1].is_ascii_alphanumeric()) {
            let digits: String = lower[index + 1..]
                .chars()
                .take_while(|c| c.is_ascii_digit())
                .collect();
            if (1..=2).contains(&digits.len()) {
                let after = index + 1 + digits.len();
                if lower[after..].starts_with('e') {
                    season = digits.parse::<i32>().ok();
                    break;
                }
            }
        }
        index += 1;
    }
    if season.is_none() {
        if let Some(index) = text.find('第') {
            let rest = &text[index + '第'.len_utf8()..];
            if let Some(body) = rest.split(['季', '期']).next() {
                season = body.trim().parse::<i32>().ok();
            }
        }
    }
    (season, episode)
}

/// 去掉独立年份，但「1917」这种片名本身是年份的保留。
fn strip_year_token(text: &str) -> String {
    let parts: Vec<&str> = text.split_whitespace().collect();
    if parts.len() <= 1 {
        return text.trim().to_string();
    }
    let kept: Vec<&str> = parts
        .iter()
        .copied()
        .filter(|part| {
            !(part.len() == 4
                && part.chars().all(|c| c.is_ascii_digit())
                && part
                    .parse::<i32>()
                    .is_ok_and(|year| (1900..=2100).contains(&year)))
        })
        .collect();
    if kept.is_empty() {
        text.trim().to_string()
    } else {
        kept.join(" ")
    }
}

/// 从标题里去掉 `S01E02` / `E02` / `第 2 集` 这些集号片段。
fn strip_episode_tokens(text: &str) -> String {
    let mut out = text.to_string();
    for _ in 0..8 {
        // 集号标记匹配只看 ASCII：用 to_ascii_lowercase 保持字节长度不变，
        // 全 Unicode lowercase 可能改变长度，让 replace_range 的偏移错位 panic。
        let lower = out.to_ascii_lowercase();
        let Some((start, end)) = find_episode_token(&lower) else {
            break;
        };
        out.replace_range(start..end, " ");
    }
    out.split_whitespace().collect::<Vec<_>>().join(" ")
}

fn find_episode_token(lower: &str) -> Option<(usize, usize)> {
    let bytes = lower.as_bytes();
    for index in 0..bytes.len() {
        if bytes[index] == b's' && (index == 0 || !bytes[index - 1].is_ascii_alphanumeric()) {
            let mut cursor = index + 1;
            while cursor < bytes.len() && bytes[cursor].is_ascii_digit() {
                cursor += 1;
            }
            if cursor > index + 1 && cursor < bytes.len() && bytes[cursor] == b'e' {
                let start = index;
                cursor += 1;
                let digits_start = cursor;
                while cursor < bytes.len() && bytes[cursor].is_ascii_digit() {
                    cursor += 1;
                }
                if cursor > digits_start {
                    return Some((start, cursor));
                }
            }
        }
        if (bytes[index] == b'e' || bytes[index] == b'e')
            && (index == 0 || !bytes[index - 1].is_ascii_alphanumeric())
        {
            let mut cursor = index + 1;
            while cursor < bytes.len() && bytes[cursor].is_ascii_digit() {
                cursor += 1;
            }
            if cursor > index + 1 && cursor - (index + 1) <= 4 {
                return Some((index, cursor));
            }
        }
    }
    if let Some(start) = lower.find('第') {
        for (marker, extra) in [('集', 1), ('话', 1), ('話', 1)] {
            if let Some(offset) = lower[start + '第'.len_utf8()..].find(marker) {
                return Some((
                    start,
                    start + '第'.len_utf8() + offset + marker.len_utf8() + extra - 1,
                ));
            }
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_movie_with_year() {
        let parsed = parse("流浪地球2.2023.2160p.WEB-DL.mkv");
        assert_eq!(parsed.title, "流浪地球2");
        assert_eq!(parsed.year, Some(2023));
        assert_eq!(parsed.episode, None);
    }

    #[test]
    fn parses_tmdb_id() {
        let parsed = parse("沙丘 (2021) {tmdbid=438631}/Dune.mkv");
        assert_eq!(parsed.tmdb_id.as_deref(), Some("438631"));
        assert!(parsed.title.contains("沙丘"));
        assert_eq!(parsed.year, Some(2021));
    }

    #[test]
    fn parses_season_episode() {
        let parsed = parse("Show.Name.S02E07.1080p.mkv");
        assert_eq!(parsed.season, Some(2));
        assert_eq!(parsed.episode, Some(7));
        assert_eq!(parsed.title, "Show Name");
    }

    #[test]
    fn parses_chinese_episode() {
        let parsed = parse("某剧 第 3 集.mp4");
        assert_eq!(parsed.episode, Some(3));
    }

    #[test]
    fn keeps_brackets_not_used_as_ids() {
        let parsed = parse("[Group] Movie (2020).mkv");
        assert_eq!(parsed.year, Some(2020));
        assert!(parsed.title.contains("Movie"));
    }
}
