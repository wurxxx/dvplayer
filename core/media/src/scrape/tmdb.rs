//! 可选的 TMDB 联网刮削。
//!
//! 只手动刮削显式开启时才用；不开不产生任何请求。请求串行、带超时和大小
//! 上限，失败只影响当前条目。API Key 来自三端已有的 TMDB 设置，不进日志。

use std::io::Read;
use std::time::Duration;

use serde::Deserialize;

use super::cache::{CachedScrape, FileKind, ScrapeCache};
use crate::text::normalize_key;

const API_ROOT: &str = "https://api.themoviedb.org/3";
const IMAGE_ROOT: &str = "https://image.tmdb.org/t/p/w500";
const MAX_API_BYTES: usize = 2 * 1024 * 1024;
const MAX_POSTER_BYTES: u64 = 8 * 1024 * 1024;
const TIMEOUT: Duration = Duration::from_secs(8);

pub struct TmdbClient {
    api_key: String,
    language: String,
    http: reqwest::blocking::Client,
}

#[derive(Debug, Clone, PartialEq)]
struct Match {
    id: i64,
    title: String,
    original_title: Option<String>,
    overview: Option<String>,
    year: Option<i32>,
    rating: Option<f64>,
    poster_path: Option<String>,
}

impl TmdbClient {
    pub fn new(api_key: &str, language: &str, proxy: &str) -> Self {
        let mut builder = reqwest::blocking::Client::builder()
            .timeout(TIMEOUT)
            .connect_timeout(Duration::from_secs(5))
            .redirect(reqwest::redirect::Policy::limited(3));
        if let Some(proxy) = crate::sources::normalize_proxy(proxy) {
            if let Ok(proxy) = reqwest::Proxy::all(&proxy) {
                builder = builder.proxy(proxy);
            }
        }
        let http = builder.build().unwrap_or_else(|_| {
            reqwest::blocking::Client::new()
        });
        Self {
            api_key: api_key.to_owned(),
            language: language.to_owned(),
            http,
        }
    }

    /// `enrich` 的海报写盘版本；手动刮削走这个入口。
    pub fn enrich_with_cache(
        &self,
        cache: &ScrapeCache,
        entry: &mut CachedScrape,
        kind: Option<&str>,
    ) -> Result<bool, String> {
        let Some(title) = entry
            .title
            .clone()
            .or_else(|| entry.original_title.clone())
            .filter(|title| !title.trim().is_empty())
        else {
            return Ok(false);
        };
        let is_tv = kind.is_some_and(|kind| kind.eq_ignore_ascii_case("tv"))
            || entry.season.is_some()
            || entry.episode.is_some();
        let Some(found) = self.search(&title, entry.year, is_tv)? else {
            return Ok(false);
        };

        entry.tmdb_id = Some(found.id.to_string());
        if entry.title.as_deref().unwrap_or("").trim().is_empty() {
            entry.title = Some(found.title.clone());
        }
        if entry.original_title.is_none() {
            entry.original_title = found.original_title;
        }
        if entry.overview.is_none() {
            entry.overview = found.overview;
        }
        if entry.year.is_none() {
            entry.year = found.year;
        }
        if entry.rating.is_none() {
            entry.rating = found.rating;
        }
        if entry.poster.is_none() {
            if let Some(path) = found.poster_path.as_deref() {
                if let Some((bytes, ext)) = self.download_poster(path)? {
                    entry.poster = cache.store_bytes(FileKind::Poster, &bytes, ext);
                }
            }
        }
        Ok(true)
    }

    fn search(&self, title: &str, year: Option<i32>, is_tv: bool) -> Result<Option<Match>, String> {
        let path = if is_tv { "search/tv" } else { "search/movie" };
        let mut url = reqwest::Url::parse(&format!("{API_ROOT}/{path}")).map_err(|_| "TMDB 地址".to_owned())?;
        {
            let mut query = url.query_pairs_mut();
            query.append_pair("api_key", &self.api_key);
            query.append_pair("language", &self.language);
            query.append_pair("query", title);
            query.append_pair("include_adult", "false");
            if let Some(year) = year {
                query.append_pair(
                    if is_tv { "first_air_date_year" } else { "year" },
                    &year.to_string(),
                );
            }
        }
        let body = self.get(&url)?;
        let parsed: SearchResponse =
            serde_json::from_slice(&body).map_err(|_| "TMDB 返回格式不正确".to_owned())?;
        Ok(pick(parsed.results, title, year, is_tv))
    }

    fn get(&self, url: &reqwest::Url) -> Result<Vec<u8>, String> {
        let response = self.http.get(url.clone()).send().map_err(|error| {
            // 不把 URL 带进错误：查询串里有 api_key。
            if error.is_timeout() {
                "TMDB 请求超时".to_owned()
            } else {
                "TMDB 请求失败".to_owned()
            }
        })?;
        if !response.status().is_success() {
            return Err(format!("TMDB 返回 HTTP {}", response.status().as_u16()));
        }
        read_limited(response, MAX_API_BYTES)
    }

    fn download_poster(&self, path: &str) -> Result<Option<(Vec<u8>, &'static str)>, String> {
        let url = reqwest::Url::parse(&format!("{IMAGE_ROOT}{path}"))
            .map_err(|_| "TMDB 图片地址".to_owned())?;
        let response = self
            .http
            .get(url)
            .send()
            .map_err(|_| "TMDB 海报下载失败".to_owned())?;
        if !response.status().is_success() {
            return Ok(None);
        }
        let ext = match response
            .headers()
            .get(reqwest::header::CONTENT_TYPE)
            .and_then(|value| value.to_str().ok())
            .unwrap_or("")
        {
            "image/png" => "png",
            "image/webp" => "webp",
            _ => "jpg",
        };
        let bytes = read_limited(response, MAX_POSTER_BYTES as usize)?;
        Ok((!bytes.is_empty()).then_some((bytes, ext)))
    }
}

fn read_limited<R: Read>(reader: R, limit: usize) -> Result<Vec<u8>, String> {
    let mut buf = Vec::new();
    reader
        .take(limit as u64 + 1)
        .read_to_end(&mut buf)
        .map_err(|_| "TMDB 响应读取失败".to_owned())?;
    if buf.len() > limit {
        return Err("TMDB 响应过大".to_owned());
    }
    Ok(buf)
}

#[derive(Deserialize)]
struct SearchResponse {
    #[serde(default)]
    results: Vec<SearchItem>,
}

#[derive(Deserialize)]
struct SearchItem {
    id: i64,
    #[serde(default)]
    title: Option<String>,
    #[serde(default)]
    name: Option<String>,
    #[serde(default)]
    original_title: Option<String>,
    #[serde(default)]
    original_name: Option<String>,
    #[serde(default)]
    overview: Option<String>,
    #[serde(default)]
    release_date: Option<String>,
    #[serde(default)]
    first_air_date: Option<String>,
    #[serde(default)]
    vote_average: Option<f64>,
    #[serde(default)]
    poster_path: Option<String>,
}

fn pick(items: Vec<SearchItem>, title: &str, year: Option<i32>, is_tv: bool) -> Option<Match> {
    let wanted = normalize_key(title);
    let mut best: Option<(i32, Match)> = None;
    for item in items {
        let name = if is_tv {
            item.name.or(item.title)
        } else {
            item.title.or(item.name)
        }
        .unwrap_or_default();
        if name.trim().is_empty() {
            continue;
        }
        let original = if is_tv {
            item.original_name.or(item.original_title)
        } else {
            item.original_title.or(item.original_name)
        };
        let date = if is_tv {
            item.first_air_date.or(item.release_date)
        } else {
            item.release_date.or(item.first_air_date)
        };
        let found_year = date
            .as_deref()
            .and_then(|date| date.get(..4))
            .and_then(|year| year.parse::<i32>().ok());
        let mut score = 0;
        if normalize_key(&name) == wanted {
            score += 10;
        } else if normalize_key(&name).contains(&wanted) || wanted.contains(&normalize_key(&name)) {
            score += 5;
        }
        if let (Some(wanted_year), Some(found_year)) = (year, found_year) {
            if wanted_year == found_year {
                score += 6;
            } else if (wanted_year - found_year).abs() <= 1 {
                score += 2;
            } else {
                score -= 4;
            }
        }
        let matched = Match {
            id: item.id,
            title: name,
            original_title: original,
            overview: item.overview.filter(|text| !text.trim().is_empty()),
            year: found_year,
            rating: item.vote_average.filter(|rating| *rating > 0.0),
            poster_path: item.poster_path,
        };
        if best.as_ref().is_none_or(|(best_score, _)| score > *best_score) {
            best = Some((score, matched));
        }
    }
    // 完全不像的结果不要硬贴（避免把「未知文件」配到热门片上）。
    best.filter(|(score, _)| *score >= 5).map(|(_, found)| found)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn picks_exact_title_and_year() {
        let items: Vec<SearchItem> = serde_json::from_value(serde_json::json!([
            {"id": 1, "title": "Dune", "release_date": "1984-12-14", "vote_average": 6.5},
            {"id": 2, "title": "Dune", "release_date": "2021-10-22", "vote_average": 8.1, "poster_path": "/x.jpg"},
            {"id": 3, "title": "Dune: Part Two", "release_date": "2024-02-27", "vote_average": 8.2}
        ]))
        .unwrap();
        let found = pick(items, "Dune", Some(2021), false).unwrap();
        assert_eq!(found.id, 2);
        assert_eq!(found.year, Some(2021));
        assert_eq!(found.poster_path.as_deref(), Some("/x.jpg"));
    }

    #[test]
    fn rejects_unrelated_results() {
        let items: Vec<SearchItem> = serde_json::from_value(serde_json::json!([
            {"id": 9, "title": "Something Else", "release_date": "2020-01-01"}
        ]))
        .unwrap();
        assert!(pick(items, "Dune", Some(2021), false).is_none());
    }

    #[test]
    fn maps_tv_fields() {
        let items: Vec<SearchItem> = serde_json::from_value(serde_json::json!([
            {"id": 7, "name": "三体", "original_name": "Three-Body", "first_air_date": "2023-01-15", "vote_average": 8.0}
        ]))
        .unwrap();
        let found = pick(items, "三体", Some(2023), true).unwrap();
        assert_eq!(found.id, 7);
        assert_eq!(found.original_title.as_deref(), Some("Three-Body"));
        assert_eq!(found.year, Some(2023));
    }
}
