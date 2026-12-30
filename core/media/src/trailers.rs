//! 预告片：豆瓣渠道（应用内播放）+ TMDB videos 回退（外链）。
//!
//! 发现页详情的「预告片」区用这里：
//! - 豆瓣链路：m.douban.com 移动搜索 → subject 页预告片列表 → trailer 页
//!   mp4 直链（签名临时链接，播放时实时解析、不缓存）。豆瓣是国内站，
//!   直连访问，不走 TMDB 代理；必须带移动端 UA（PC 端有 JS challenge）。
//! - 回退链路：豆瓣无匹配 / 无预告片时，用 TMDB `/videos` 的 YouTube key
//!   出「在 YouTube 观看」外链。TMDB videos 请求不能带 language 参数
//!   （带 `zh-CN` 会被按语言过滤成 0 条，预告片基本都是英语原声）。

use std::collections::HashMap;
use std::io::Read;
use std::sync::{Mutex, LazyLock};
use std::time::{Duration, Instant};

use regex_lite::Regex;
use serde::Serialize;
use serde_json::{json, Value};

const TMDB_API_ROOT: &str = "https://api.themoviedb.org/3";
/// 移动端 UA：m.douban.com 直接可访问；PC 端 movie.douban.com 有 JS challenge。
const DOUBAN_UA: &str = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1";
/// 豆瓣抓取的最小请求间隔（频控，降低触发反爬的概率）。
const DOUBAN_MIN_INTERVAL: Duration = Duration::from_millis(700);
/// 搜索结果 / 预告片列表的短缓存时长。mp4 直链是签名临时链接，绝不缓存。
const CACHE_TTL: Duration = Duration::from_secs(3600);
const CACHE_MAX_ENTRIES: usize = 256;
/// 预告片列表上限。
const MAX_VIDEOS: usize = 8;
/// 标题匹配相似度阈值：低于它视为无匹配（走回退）。
const MATCH_THRESHOLD: f64 = 0.55;
/// 年份容差：上映年相差超过它视为不是同一部作品。
const YEAR_TOLERANCE: i32 = 2;
const MAX_PAGE_BYTES: usize = 4 * 1024 * 1024;
const TMDB_TIMEOUT: Duration = Duration::from_secs(10);
const DOUBAN_TIMEOUT: Duration = Duration::from_secs(12);

type Res<T> = Result<T, String>;

// ---------------------------------------------------------------------------
// 数据类型
// ---------------------------------------------------------------------------

/// 一条可播放的预告片（TMDB videos 条目筛选后的结果，用于 YouTube 外链回退）。
#[derive(Debug, Clone, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub(crate) struct TrailerVideo {
    /// YouTube 视频 ID（11 位），外链与缩略图都用它。
    pub key: String,
    pub name: String,
    /// TMDB 类型原文：Trailer / Teaser / Clip 等（首字母大写）。
    #[serde(rename = "type")]
    pub kind: String,
    pub official: bool,
}

/// 豆瓣搜索结果里的一条影片。
#[derive(Debug, Clone, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub(crate) struct SubjectHit {
    pub id: String,
    pub title: String,
}

/// 豆瓣 subject 页上的一条预告片。
#[derive(Debug, Clone, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub(crate) struct DoubanTrailer {
    pub trailer_id: String,
    /// 封面直链（img*.doubanio.com/img/trailer/medium/{vid}.jpg）。
    pub cover: String,
    /// 时长文本（如 `0:01:50`），可能为空。
    pub duration: String,
}

// ---------------------------------------------------------------------------
// 纯函数：标题匹配（可离线单测）
// ---------------------------------------------------------------------------

fn is_ignorable(c: char) -> bool {
    c.is_whitespace() || c.is_ascii_punctuation()
        || matches!(c,
            '，' | '。' | '：' | '、' | '；' | '！' | '？' | '（' | '）' | '《' | '》'
            | '「' | '」' | '『' | '』' | '·' | '—' | '…' | '【' | '】')
}

/// 标题归一化：去空白与标点、英文小写化；字母数字与 CJK 保留。
pub(crate) fn normalize_title(s: &str) -> String {
    s.chars()
        .filter(|c| !is_ignorable(*c))
        .flat_map(|c| c.to_lowercase())
        .collect()
}

fn bigrams(s: &str) -> Vec<String> {
    s.chars()
        .collect::<Vec<char>>()
        .windows(2)
        .map(|w| format!("{}{}", w[0], w[1]))
        .collect()
}

/// 字符二元组 Dice 相似度（多重集交集）。
fn dice_bigram(a: &str, b: &str) -> f64 {
    let mut ga = bigrams(a);
    let mut gb = bigrams(b);
    if ga.is_empty() || gb.is_empty() {
        return if a == b && !a.is_empty() { 1.0 } else { 0.0 };
    }
    ga.sort();
    gb.sort();
    let (mut i, mut j, mut inter) = (0usize, 0usize, 0usize);
    while i < ga.len() && j < gb.len() {
        if ga[i] == gb[j] {
            inter += 1;
            i += 1;
            j += 1;
        } else if ga[i] < gb[j] {
            i += 1;
        } else {
            j += 1;
        }
    }
    2.0 * inter as f64 / (ga.len() + gb.len()) as f64
}

/// 标题相似度：精确匹配 1.0；包含关系（查询串是命中标题的子串，
/// 如「沙丘2」⊂「沙丘2：毁灭日」）给 0.85 起步；否则 Dice 相似度。
pub(crate) fn title_similarity(query: &str, hit: &str) -> f64 {
    let (nq, nh) = (normalize_title(query), normalize_title(hit));
    if nq.is_empty() || nh.is_empty() {
        return 0.0;
    }
    if nq == nh {
        return 1.0;
    }
    let mut score = dice_bigram(&nq, &nh);
    if nh.contains(&nq) {
        score = score.max(0.85);
    }
    score
}

/// 按标题相似度给搜索命中的排名（分数降序），低于阈值的不入选。
pub(crate) fn rank_hits(query: &str, hits: &[SubjectHit]) -> Vec<(usize, f64)> {
    let mut scored: Vec<(usize, f64)> = hits
        .iter()
        .enumerate()
        .map(|(i, h)| (i, title_similarity(query, &h.title)))
        .filter(|(_, score)| *score >= MATCH_THRESHOLD)
        .collect();
    scored.sort_by(|a, b| {
        b.1.partial_cmp(&a.1)
            .unwrap_or(std::cmp::Ordering::Equal)
    });
    scored
}

/// 年份是否相容：任一年份缺失视为相容；否则相差不超过 [`YEAR_TOLERANCE`]。
pub(crate) fn year_ok(a: Option<i32>, b: Option<i32>) -> bool {
    match (a, b) {
        (Some(x), Some(y)) => (x - y).abs() <= YEAR_TOLERANCE,
        _ => true,
    }
}

// ---------------------------------------------------------------------------
// 纯函数：TMDB videos 筛选（YouTube 外链回退用）
// ---------------------------------------------------------------------------

/// TMDB 类型 → 展示优先级。数字越小越靠前。
fn trailer_priority(kind: &str, official: bool) -> u8 {
    if kind.eq_ignore_ascii_case("trailer") {
        return if official { 0 } else { 1 };
    }
    if kind.eq_ignore_ascii_case("teaser") {
        2
    } else if kind.eq_ignore_ascii_case("clip") {
        3
    } else {
        4
    }
}

/// 从 TMDB `/videos` 原始返回里筛出预告片列表。
///
/// 只留 YouTube 站点；按 Trailer(official) > Trailer > Teaser > Clip > 其它
/// 稳定排序；按 key 去重；最多 [`MAX_VIDEOS`] 条。
pub(crate) fn select_trailers(videos: &Value) -> Vec<TrailerVideo> {
    let mut out: Vec<TrailerVideo> = Vec::new();
    let Some(results) = videos.get("results").and_then(Value::as_array) else {
        return out;
    };
    for item in results {
        let Some(key) = item.get("key").and_then(Value::as_str).map(str::trim) else {
            continue;
        };
        if key.is_empty()
            || !item.get("site").and_then(Value::as_str).is_some_and(|s| s == "YouTube")
        {
            continue;
        }
        if out.iter().any(|v: &TrailerVideo| v.key == key) {
            continue;
        }
        out.push(TrailerVideo {
            key: key.to_string(),
            name: item.get("name").and_then(Value::as_str).unwrap_or("").to_string(),
            official: item.get("official").and_then(Value::as_bool).unwrap_or(false),
            kind: item.get("type").and_then(Value::as_str).unwrap_or("").to_string(),
        });
    }
    out.sort_by_key(|v| trailer_priority(&v.kind, v.official));
    out.truncate(MAX_VIDEOS);
    out
}

// ---------------------------------------------------------------------------
// 纯函数：豆瓣 HTML 解析（多路回退，页面结构变化时尽量还能解析）
// ---------------------------------------------------------------------------

/// 解析移动搜索页：subject 链接与 `subject-title` 按位置配对。
///
/// 主形态：`<a href="/movie/subject/{id}/">…<span class="subject-title">{标题}</span>`。
/// 标题缺失时保留空标题（后续相似度自然为 0，走回退），不丢 id。
pub(crate) fn parse_search_hits(html: &str) -> Vec<SubjectHit> {
    let link_re = Regex::new(r#"href="/movie/subject/(\d+)/?""#).expect("link_re");
    let title_re = Regex::new(r#"subject-title">([^<]{1,80})</span>"#).expect("title_re");
    let links: Vec<(usize, String)> = link_re
        .captures_iter(html)
        .filter_map(|c| {
            let m = c.get(1)?;
            Some((m.start(), c[1].to_string()))
        })
        .collect();
    let titles: Vec<(usize, String)> = title_re
        .captures_iter(html)
        .filter_map(|c| {
            let m = c.get(1)?;
            Some((m.start(), c[1].trim().to_string()))
        })
        .collect();

    let mut out: Vec<SubjectHit> = Vec::new();
    for (idx, (pos, id)) in links.iter().enumerate() {
        if out.iter().any(|h: &SubjectHit| h.id == *id) {
            continue;
        }
        // 该链接的标题窗口：到下一个 subject 链接为止。
        let end = links.get(idx + 1).map(|(next, _)| *next).unwrap_or(html.len());
        let title = titles
            .iter()
            .find(|(tpos, _)| *tpos > *pos && *tpos < end)
            .map(|(_, t)| t.clone())
            .unwrap_or_default();
        out.push(SubjectHit { id: id.clone(), title });
    }
    out
}

/// 解析 subject 页的年份：`sub-original-title` 括号里的年份优先，
/// 退而求其次 `sub-meta` 里的第一个年份。
pub(crate) fn parse_subject_year(html: &str) -> Option<i32> {
    let re = Regex::new(r#"sub-original-title">[^<]*?((?:19|20)\d{2})"#).expect("year_re");
    if let Some(year) = re
        .captures(html)
        .and_then(|c| c.get(1)?.as_str().parse::<i32>().ok())
    {
        return Some(year);
    }
    let re = Regex::new(r#"sub-meta">[^<]*?((?:19|20)\d{2})"#).expect("meta_year_re");
    re.captures(html)
        .and_then(|c| c.get(1)?.as_str().parse::<i32>().ok())
}

/// 解析 subject 页标题（`sub-title`），用于校验与展示。
pub(crate) fn parse_subject_title(html: &str) -> Option<String> {
    let re = Regex::new(r#"sub-title">([^<]{1,80})</div>"#).expect("title_re");
    re.captures(html)
        .map(|c| c[1].trim().to_string())
        .filter(|t| !t.is_empty())
}

/// 解析 subject 页预告片列表。
///
/// 主形态：`<li class="video video-trailer" data-src="{封面}" …>` 内含
/// `href="/movie/trailer/{id}"` 与 `<div class="time">{时长}</div>`。
/// 按 `video-trailer` 分段逐块提取，属性顺序变化也能解析；
/// 一段都没有时退到「id 列表 + 封面路径列表」按序配对。
pub(crate) fn parse_subject_trailers(html: &str) -> Vec<DoubanTrailer> {
    let id_re = Regex::new(r#"/movie/trailer/(\d+)"#).expect("tid_re");
    let cover_re = Regex::new(r#"data-src="(https?://[^"]+?/img/trailer/[^"]+?\.jpg)""#)
        .expect("cover_re");
    let time_re = Regex::new(r#"class="time">([^<]{1,20})<"#).expect("time_re");

    let mut out: Vec<DoubanTrailer> = Vec::new();
    for chunk in html.split("video-trailer").skip(1) {
        // 截断点必须落在 UTF-8 字符边界上：豆瓣 subject 页中文密集，
        // 按字节硬切 2000 会落在多字节字符中间导致切片 panic。
        let end = chunk.floor_char_boundary(chunk.len().min(2000));
        let chunk = &chunk[..end];
        let Some(id) = id_re.captures(chunk).map(|c| c[1].to_string()) else {
            continue;
        };
        if out.iter().any(|t: &DoubanTrailer| t.trailer_id == id) {
            continue;
        }
        let cover = cover_re
            .captures(chunk)
            .map(|c| c[1].to_string())
            .unwrap_or_default();
        let duration = time_re
            .captures(chunk)
            .map(|c| c[1].trim().to_string())
            .unwrap_or_default();
        out.push(DoubanTrailer { trailer_id: id, cover, duration });
    }
    if !out.is_empty() {
        return out;
    }
    // 回退：id 与封面路径按出现顺序配对；封面缺 host 时补默认 host。
    let ids: Vec<String> = id_re
        .captures_iter(html)
        .map(|c| c[1].to_string())
        .collect();
    let mut seen = std::collections::HashSet::new();
    let ids: Vec<String> = ids
        .into_iter()
        .filter(|id| seen.insert(id.clone()))
        .collect();
    let covers: Vec<String> = Regex::new(r#"(https?://img\d?\.doubanio\.com/img/trailer/[^"'\s\\)]+?\.jpg)"#)
        .expect("cover_fallback_re")
        .captures_iter(html)
        .map(|c| c[1].to_string())
        .collect();
    ids.into_iter()
        .enumerate()
        .map(|(i, id)| DoubanTrailer {
            trailer_id: id,
            cover: covers.get(i).cloned().unwrap_or_default(),
            duration: String::new(),
        })
        .collect()
}

/// 解析 trailer 页的 mp4 直链与封面。
///
/// 主形态：`<video … poster="{封面}"> <source src="{mp4}" …>`；
/// 依次回退到 doubanio CDN 上的任意 mp4、页面里第一个 mp4。
pub(crate) fn parse_trailer_mp4(html: &str) -> Option<(String, String)> {
    let attempts = [
        Regex::new(r#"<source[^>]+src="(https?://[^"]+?\.mp4[^"]*)""#).expect("source_re"),
        Regex::new(r#"https?://vt\d+\.doubanio\.com/[^"'\s\\]+?\.mp4"#).expect("cdn_re"),
        Regex::new(r#"https?://[^"'\s\\]+?\.mp4"#).expect("any_re"),
    ];
    let url = attempts.iter().find_map(|re| {
        re.captures(html).map(|c| match c.get(1) {
            Some(m) => m.as_str().to_string(),
            None => c[0].to_string(),
        })
    })?;
    let poster = Regex::new(r#"<video[^>]+poster="([^"]+)""#)
        .expect("poster_re")
        .captures(html)
        .map(|c| c[1].to_string())
        .unwrap_or_default();
    Some((url, poster))
}

// ---------------------------------------------------------------------------
// 缓存与频控
// ---------------------------------------------------------------------------

fn cache_get<K, V>(map: &HashMap<K, (Instant, V)>, key: &K, now: Instant) -> Option<V>
where
    K: std::hash::Hash + Eq,
    V: Clone,
{
    let (at, value) = map.get(key)?;
    if now.duration_since(*at) > CACHE_TTL {
        return None;
    }
    Some(value.clone())
}

fn cache_put<K, V>(map: &mut HashMap<K, (Instant, V)>, key: K, value: V)
where
    K: std::hash::Hash + Eq + Clone,
{
    if map.len() >= CACHE_MAX_ENTRIES {
        map.clear();
    }
    map.insert(key, (Instant::now(), value));
}

/// 搜索结果 / 预告片列表短缓存。mp4 直链是签名临时链接，绝不缓存。
static SEARCH_CACHE: LazyLock<Mutex<HashMap<String, (Instant, Vec<SubjectHit>)>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));
static TRAILER_CACHE: LazyLock<Mutex<HashMap<String, (Instant, SubjectTrailers)>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));
/// 豆瓣请求节流：持锁等待到最小间隔，天然把并发请求串行化。
static DOUBAN_LOCK: LazyLock<Mutex<Option<Instant>>> = LazyLock::new(|| Mutex::new(None));

fn douban_throttle() {
    let mut last = DOUBAN_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    loop {
        let now = Instant::now();
        let wait = last
            .map(|t| t + DOUBAN_MIN_INTERVAL)
            .filter(|until| *until > now)
            .map(|until| until - now);
        let Some(wait) = wait else {
            *last = Some(now);
            return;
        };
        std::thread::sleep(wait);
    }
}

fn http_client(proxy: &str, timeout: Duration, user_agent: &str) -> Res<reqwest::blocking::Client> {
    let mut builder = reqwest::blocking::Client::builder()
        .timeout(timeout)
        .connect_timeout(Duration::from_secs(6))
        .redirect(reqwest::redirect::Policy::limited(3))
        .user_agent(user_agent);
    if let Some(proxy) = crate::sources::normalize_proxy(proxy) {
        if let Ok(proxy) = reqwest::Proxy::all(&proxy) {
            builder = builder.proxy(proxy);
        }
    }
    builder.build().map_err(|_| "网络客户端初始化失败".to_string())
}

fn read_limited(response: reqwest::blocking::Response, limit: usize, label: &str) -> Res<Vec<u8>> {
    let mut buf = Vec::new();
    response
        .take(limit as u64 + 1)
        .read_to_end(&mut buf)
        .map_err(|_| format!("{label}响应读取失败"))?;
    if buf.len() > limit {
        return Err(format!("{label}响应过大"));
    }
    Ok(buf)
}

// ---------------------------------------------------------------------------
// 网络层
// ---------------------------------------------------------------------------

/// 取 TMDB 某作品的 videos 原始返回（走 TMDB 代理）。
///
/// **不能带 language 参数**：TMDB 会按语言过滤 videos，预告片基本都是
/// 英语原声，带 `zh-CN` 会被过滤成 0 条（实测）。
pub(crate) fn fetch_videos(api_key: &str, proxy: &str, kind: &str, tmdb_id: &str) -> Res<Value> {
    let kind = if kind.eq_ignore_ascii_case("tv") { "tv" } else { "movie" };
    let mut url = reqwest::Url::parse(&format!("{TMDB_API_ROOT}/{kind}/{tmdb_id}/videos"))
        .map_err(|_| "TMDB 地址无效".to_string())?;
    url.query_pairs_mut().append_pair("api_key", api_key);
    let http = http_client(proxy, TMDB_TIMEOUT, "Mozilla/5.0 (DvPlayer)")?;
    let response = http
        .get(url)
        .send()
        .map_err(|_| "TMDB 请求失败，请检查 TMDB 代理设置".to_string())?;
    let status = response.status();
    if !status.is_success() {
        return Err(format!("TMDB 返回 HTTP {}", status.as_u16()));
    }
    let body = read_limited(response, MAX_PAGE_BYTES, "TMDB")?;
    serde_json::from_slice(&body).map_err(|_| "TMDB 返回格式不正确".to_string())
}

/// 豆瓣 GET：移动端 UA、直连（不经过 TMDB 代理）、节流。
fn douban_get(url: &str) -> Res<String> {
    douban_throttle();
    let http = http_client("", DOUBAN_TIMEOUT, DOUBAN_UA)?;
    let response = http
        .get(url)
        .header("Accept-Language", "zh-CN,zh;q=0.9")
        .send()
        .map_err(|_| "豆瓣请求失败".to_string())?;
    let status = response.status();
    if !status.is_success() {
        return Err(format!("豆瓣返回 HTTP {}", status.as_u16()));
    }
    let body = read_limited(response, MAX_PAGE_BYTES, "豆瓣")?;
    String::from_utf8(body).map_err(|_| "豆瓣页面编码异常".to_string())
}

// ---------------------------------------------------------------------------
// 豆瓣链路组合逻辑
// ---------------------------------------------------------------------------

/// 匹配命中的 subject 信息（缓存条目：预告片列表 + 页上标题）。
#[derive(Debug, Clone)]
struct SubjectTrailers {
    trailers: Vec<DoubanTrailer>,
    title: String,
}

/// 搜索 + 逐候选取 subject 页，挑出「标题相似 + 年份相容 + 有预告片」的最佳匹配。
///
/// 最多抓 2 个候选的 subject 页（控制请求量）；全部候选都不满足时
/// 返回 `matched=false`（调用方走 TMDB 外链回退）。
pub(crate) fn douban_trailers(title: &str, year: Option<i32>) -> Res<Value> {
    let title = title.trim();
    if title.is_empty() || title.chars().count() > 100 {
        return Err("影片标题无效".to_string());
    }

    // 1) 搜索（带缓存）
    let hits: Vec<SubjectHit> = {
        let cache = SEARCH_CACHE.lock().unwrap_or_else(|e| e.into_inner());
        match cache_get(&cache, &title.to_string(), Instant::now()) {
            Some(hits) => hits,
            None => {
                let url = format!(
                    "https://m.douban.com/search/?query={}",
                    percent_encode(title)
                );
                let html = douban_get(&url)?;
                let hits = parse_search_hits(&html);
                drop(cache);
                let mut cache = SEARCH_CACHE.lock().unwrap_or_else(|e| e.into_inner());
                cache_put(&mut cache, title.to_string(), hits.clone());
                hits
            }
        }
    };
    if hits.is_empty() {
        return Ok(json!({ "matched": false, "trailers": [] }));
    }

    // 2) 按标题相似度排序，逐个候选验证年份与预告片
    let ranked = rank_hits(title, &hits);
    for (idx, score) in ranked.iter().take(2) {
        let hit = &hits[*idx];
        let cache_key = hit.id.clone();
        let subject: SubjectTrailers = {
            let cache = TRAILER_CACHE.lock().unwrap_or_else(|e| e.into_inner());
            match cache_get(&cache, &cache_key, Instant::now()) {
                Some(subject) => subject,
                None => {
                    let html = douban_get(&format!(
                        "https://m.douban.com/movie/subject/{}/",
                        hit.id
                    ))?;
                    // 年份相容才接受；不相容的候选跳过（继续下一个）。
                    if !year_ok(parse_subject_year(&html), year) {
                        continue;
                    }
                    let parsed = SubjectTrailers {
                        trailers: parse_subject_trailers(&html),
                        title: parse_subject_title(&html)
                            .unwrap_or_else(|| hit.title.clone()),
                    };
                    drop(cache);
                    let mut cache = TRAILER_CACHE.lock().unwrap_or_else(|e| e.into_inner());
                    cache_put(&mut cache, cache_key.clone(), parsed.clone());
                    parsed
                }
            }
        };
        if subject.trailers.is_empty() {
            // 这个候选没有预告片；继续看下一个候选。
            continue;
        }
        return Ok(json!({
            "matched": true,
            "subjectId": hit.id,
            "subjectTitle": subject.title,
            "score": (score * 100.0).round() / 100.0,
            "trailers": subject.trailers,
        }));
    }
    Ok(json!({ "matched": false, "trailers": [] }))
}

/// 实时解析 trailer 页拿 mp4 直链（签名临时链接，不缓存）。
pub(crate) fn douban_trailer_url(trailer_id: &str) -> Res<Value> {
    let trailer_id = trailer_id.trim();
    if trailer_id.is_empty()
        || trailer_id.len() > 19
        || !trailer_id.chars().all(|c| c.is_ascii_digit())
    {
        return Err("预告片编号无效".to_string());
    }
    let html = douban_get(&format!(
        "https://m.douban.com/movie/trailer/{trailer_id}"
    ))?;
    let (url, poster) = parse_trailer_mp4(&html)
        .ok_or_else(|| "豆瓣预告片页没有解析出播放地址".to_string())?;
    Ok(json!({ "url": url, "poster": poster }))
}

/// 极简百分号编码（搜索词只含中文/字母/数字/少量符号，够用）。
fn percent_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char)
            }
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

// ---------------------------------------------------------------------------
// catalog op 入口（dv_catalog_call 分发，见 catalog::call）
// ---------------------------------------------------------------------------

/// op=tmdbVideos：{ tmdbId, kind? } → { videos: [{key,name,type,official}] }
pub(crate) fn videos_op(tmdb_key: &str, proxy: &str, q: &Value) -> Res<Value> {
    let key = tmdb_key.trim();
    if key.is_empty() {
        return Err("请先在刮削设置中填写 TMDB API Key".to_string());
    }
    let tmdb_id = q
        .get("tmdbId")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|id| !id.is_empty())
        .ok_or("缺少 TMDB 编号")?;
    if tmdb_id.is_empty() || tmdb_id.len() > 19 || !tmdb_id.chars().all(|c| c.is_ascii_digit()) {
        return Err("TMDB 编号无效".to_string());
    }
    let kind = q.get("kind").and_then(Value::as_str).unwrap_or("movie");
    let body = fetch_videos(key, proxy, kind, tmdb_id)?;
    let videos = select_trailers(&body);
    Ok(json!({ "videos": videos }))
}

/// op=doubanTrailers：{ title, year? } →
/// { matched, subjectId?, subjectTitle?, score?, trailers: [{trailerId,cover,duration}] }
pub(crate) fn douban_trailers_op(q: &Value) -> Res<Value> {
    let title = q
        .get("title")
        .and_then(Value::as_str)
        .ok_or("缺少影片标题")?;
    let year = q.get("year").and_then(Value::as_i64).map(|v| v as i32);
    douban_trailers(title, year)
}

/// op=doubanTrailerUrl：{ trailerId } → { url, poster }
pub(crate) fn douban_trailer_url_op(q: &Value) -> Res<Value> {
    let trailer_id = q
        .get("trailerId")
        .and_then(Value::as_str)
        .ok_or("缺少预告片编号")?;
    douban_trailer_url(trailer_id)
}

// ---------------------------------------------------------------------------
// 单测（纯函数，离线可跑）
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use super::*;

    // ----- 标题匹配 -----

    #[test]
    fn normalize_strips_punct_and_whitespace() {
        assert_eq!(normalize_title(" 沙丘2：毁灭日 "), "沙丘2毁灭日");
        assert_eq!(normalize_title("Dune: Part Two!"), "duneparttwo");
        assert_eq!(normalize_title("《流浪地球》"), "流浪地球");
    }

    #[test]
    fn similarity_exact_and_ranking() {
        assert_eq!(title_similarity("沙丘2", "沙丘2"), 1.0);
        let q = "复仇者联盟5";
        let long = "复仇者联盟5：毁灭日";
        assert!(title_similarity(q, long) >= 0.85, "包含关系应有高分");
        // 同前缀不同结尾的片名，相似度应明显低于精确匹配
        assert!(title_similarity("沙丘2", "沙丘3") < 1.0);
        assert!(title_similarity("蜘蛛侠：崭新之日", "蜘蛛侠：重生日") < MATCH_THRESHOLD,
            "不同影片的相似度应低于阈值");
    }

    #[test]
    fn rank_hits_orders_by_score_and_filters_low() {
        let hits = vec![
            SubjectHit { id: "1".into(), title: "沙丘3".into() },
            SubjectHit { id: "2".into(), title: "沙丘2".into() },
            SubjectHit { id: "3".into(), title: "沙丘".into() },
            SubjectHit { id: "4".into(), title: "完全不同的电影".into() },
        ];
        let ranked = rank_hits("沙丘2", &hits);
        assert_eq!(ranked.first().unwrap().0, 1, "精确匹配排第一");
        assert!(ranked.iter().all(|(_, s)| *s >= MATCH_THRESHOLD));
        assert!(!ranked.iter().any(|(i, _)| *i == 3), "低分候选被过滤");
    }

    #[test]
    fn year_tolerance() {
        assert!(year_ok(Some(2024), Some(2024)));
        assert!(year_ok(Some(2024), Some(2022)));
        assert!(!year_ok(Some(2024), Some(2021)));
        assert!(year_ok(None, Some(2024)), "缺失年份视为相容");
        assert!(year_ok(Some(2024), None));
    }

    // ----- TMDB videos 筛选 -----

    #[test]
    fn selects_youtube_only_and_sorts_by_priority() {
        let videos = json!({"results": [
            {"key": "c1", "site": "YouTube", "type": "Clip", "name": "clip", "official": false},
            {"key": "toff", "site": "YouTube", "type": "Trailer", "name": "official", "official": true},
            {"key": "v1", "site": "Vimeo", "type": "Trailer", "name": "vimeo", "official": true},
            {"key": "te1", "site": "YouTube", "type": "Teaser", "name": "teaser", "official": true},
            {"key": "t1", "site": "YouTube", "type": "Trailer", "name": "trailer", "official": false},
            {"key": "b1", "site": "YouTube", "type": "Behind the Scenes", "name": "bts", "official": true},
        ]});
        let picked = select_trailers(&videos);
        let keys: Vec<&str> = picked.iter().map(|v| v.key.as_str()).collect();
        assert_eq!(keys, ["toff", "t1", "te1", "c1", "b1"]);
        assert_eq!(picked[0].official, true);
    }

    #[test]
    fn dedupes_by_key_and_caps_at_max() {
        let mut results = vec![
            json!({"key": "dup1", "site": "YouTube", "type": "Clip", "name": "a", "official": false}),
            json!({"key": "dup1", "site": "YouTube", "type": "Clip", "name": "b", "official": false}),
        ];
        for i in 0..20 {
            results.push(json!({"key": format!("k{i}"), "site": "YouTube", "type": "Clip", "name": format!("n{i}"), "official": false}));
        }
        let picked = select_trailers(&json!({"results": results}));
        assert_eq!(picked.iter().filter(|v| v.key == "dup1").count(), 1);
        assert_eq!(picked.len(), MAX_VIDEOS);
    }

    #[test]
    fn skips_non_youtube_empty_keys_and_bad_payloads() {
        assert!(select_trailers(&json!({})).is_empty());
        assert!(select_trailers(&json!({"results": []})).is_empty());
        let videos = json!({"results": [
            {"key": "", "site": "YouTube", "type": "Trailer", "name": "x", "official": true},
            {"site": "YouTube", "type": "Trailer", "name": "no key", "official": true},
            {"key": "ok1", "site": "YouTube", "name": "no type", "official": true},
        ]});
        let picked = select_trailers(&videos);
        assert_eq!(picked.len(), 1);
        assert_eq!(picked[0].key, "ok1");
    }

    // ----- 豆瓣 HTML 解析（真实页面结构裁剪成 fixture）-----

    const SEARCH_FIXTURE: &str = r##"
    <ul class="search-results"> <li class="search-module"> <span class="search-results-modules-name">电影</span>
    <ul class="search_results_subjects"> <li> <a href="/movie/subject/35575567/"> <img src="https://img9.doubanio.com/view/photo/s_ratio_poster/public/p2937594025.jpg"/>
    <div class="subject-info"> <span class="subject-title">沙丘2</span> <p class="rating"> <span>8.1</span> </p> </div> </a> </li>
    <li> <a href="/movie/subject/36787273/"> <img src="https://img9.doubanio.com/view/photo/s_ratio_poster/public/p2937021716.jpg"/>
    <div class="subject-info"> <span class="subject-title">沙丘3</span> <p class="rating"> <span>暂无评分</span> </p> </div> </a> </li>
    <li> <a href="/movie/subject/35575567/"> <span class="subject-title">沙丘2</span> </a> </li>
    </ul> </li> </ul>"##;

    #[test]
    fn parse_search_pairs_ids_with_titles_and_dedupes() {
        let hits = parse_search_hits(SEARCH_FIXTURE);
        assert_eq!(hits.len(), 2, "重复 id 去重");
        assert_eq!(hits[0], SubjectHit { id: "35575567".into(), title: "沙丘2".into() });
        assert_eq!(hits[1], SubjectHit { id: "36787273".into(), title: "沙丘3".into() });
    }

    #[test]
    fn parse_search_handles_missing_titles() {
        let html = r#"<a href="/movie/subject/123/">x</a> <a href="/movie/subject/456/"><span class="subject-title">某片</span></a>"#;
        let hits = parse_search_hits(html);
        assert_eq!(hits.len(), 2);
        assert_eq!(hits[0].id, "123");
        assert_eq!(hits[0].title, "", "无标题时留空");
        assert_eq!(hits[1].title, "某片");
    }

    const SUBJECT_FIXTURE: &str = r##"
    <div class="sub-title">沙丘2</div> <div class="sub-original-title">Dune: Part Two（2024）</div>
    <div class="sub-meta"> 美国 / 加拿大 / 剧情 / 2024-03-08(中国大陆)上映 / 片长166分钟 </div>
    <section class="subject-pics"> <div class="bd photo-list scope-movie"> <ul class="wx-preview">
    <li class="video video-trailer" data-src="https://img9.doubanio.com/img/trailer/medium/2905336464.jpg" data-type="cover">
    <a href="/movie/trailer/315028"><span><img src="https://img3.doubanio.com/f/talion/x/pics/card/movie_play_btn.svg" alt="沙丘2的预告片"></span></a>
    <div class="time">0:01:50</div> </li>
    <li class="video video-trailer" data-src="https://img3.doubanio.com/img/trailer/medium/1111111111.jpg" data-type="cover">
    <a href="/movie/trailer/315999"><span><img src="x.svg"></span></a> </li>
    <li class="pic"> <a href="/photos/photo/2905157593?type=S"> <img src="y.jpg" alt="剧照_1" /> </a> </li>
    </ul> </div> </section>"##;

    #[test]
    fn parse_subject_year_and_title() {
        assert_eq!(parse_subject_year(SUBJECT_FIXTURE), Some(2024));
        assert_eq!(parse_subject_title(SUBJECT_FIXTURE).as_deref(), Some("沙丘2"));
        // sub-original-title 缺失时退 sub-meta
        let html = r#"<div class="sub-meta"> 中国 / 2023-01-22上映 </div>"#;
        assert_eq!(parse_subject_year(html), Some(2023));
        assert_eq!(parse_subject_year("<div>2024</div>"), None);
    }

    #[test]
    fn parse_subject_trailers_extracts_id_cover_duration() {
        let trailers = parse_subject_trailers(SUBJECT_FIXTURE);
        assert_eq!(trailers.len(), 2, "只取 video-trailer，剧照不算");
        assert_eq!(trailers[0].trailer_id, "315028");
        assert_eq!(trailers[0].cover, "https://img9.doubanio.com/img/trailer/medium/2905336464.jpg");
        assert_eq!(trailers[0].duration, "0:01:50");
        assert_eq!(trailers[1].trailer_id, "315999");
        assert_eq!(trailers[1].duration, "", "缺时长留空");
    }

    #[test]
    fn parse_subject_trailers_fallback_pairs_ids_and_covers() {
        // 结构变化：没有 video-trailer class，只剩 trailer 链接与封面路径
        let html = r#"<a href="/movie/trailer/111">a</a> <a href="/movie/trailer/222">b</a>
        <img src="https://img3.doubanio.com/img/trailer/medium/aaa.jpg">
        <img src="https://img9.doubanio.com/img/trailer/medium/bbb.jpg">"#;
        let trailers = parse_subject_trailers(html);
        assert_eq!(trailers.len(), 2);
        assert_eq!(trailers[0].trailer_id, "111");
        assert_eq!(trailers[0].cover, "https://img3.doubanio.com/img/trailer/medium/aaa.jpg");
        assert_eq!(trailers[1].trailer_id, "222");
        assert_eq!(trailers[1].cover, "https://img9.doubanio.com/img/trailer/medium/bbb.jpg");
    }

    #[test]
    fn parse_subject_trailers_empty_when_absent() {
        assert!(parse_subject_trailers("<div>没有预告片</div>").is_empty());
    }

    #[test]
    fn parse_subject_trailers_chunk_cuts_on_char_boundary() {
        // 分段超过 2000 字节且截断点落在 3 字节汉字中间：
        // 旧版按字节硬切会 panic，修复后应正常解析出 id。
        let mut filler = String::from("x");
        for _ in 0..2000 {
            filler.push('中');
        }
        let html = format!(
            r#"<li class="video video-trailer"><a href="/movie/trailer/123">片名</a><span>{filler}</span>"#
        );
        let trailers = parse_subject_trailers(&html);
        assert_eq!(trailers.len(), 1);
        assert_eq!(trailers[0].trailer_id, "123");
    }

    const TRAILER_FIXTURE: &str = r##"
    <video controls poster="https://img9.doubanio.com/img/trailer/medium/2905336464.jpg">
    <source src="https://vt3.doubanio.com/202612301217/020272ab054684b6ee7422522bebd944/view/movie/M/703150028.mp4" type='video/mp4;codecs="avc1.42001E, mp4a.40.2"'></video>"##;

    #[test]
    fn parse_trailer_mp4_extracts_source_and_poster() {
        let (url, poster) = parse_trailer_mp4(TRAILER_FIXTURE).unwrap();
        assert!(url.starts_with("https://vt3.doubanio.com/") && url.ends_with(".mp4"));
        assert_eq!(poster, "https://img9.doubanio.com/img/trailer/medium/2905336464.jpg");
    }

    #[test]
    fn parse_trailer_mp4_falls_back_to_cdn_pattern() {
        let html = r#"<div>data-mp4="https://vt1.doubanio.com/abc/view/movie/M/1.mp4"</div>"#;
        let (url, poster) = parse_trailer_mp4(html).unwrap();
        assert_eq!(url, "https://vt1.doubanio.com/abc/view/movie/M/1.mp4");
        assert_eq!(poster, "");
    }

    #[test]
    fn parse_trailer_mp4_none_when_no_mp4() {
        assert!(parse_trailer_mp4("<video></video>").is_none());
    }

    // ----- 缓存与编码 -----

    #[test]
    fn cache_ttl_expires() {
        let mut map = HashMap::new();
        cache_put(&mut map, "k".to_string(), vec![1, 2, 3]);
        let now = Instant::now();
        assert_eq!(cache_get(&map, &"k".to_string(), now), Some(vec![1, 2, 3]));
        let later = now + CACHE_TTL + Duration::from_secs(1);
        // cache_get 用真实 Instant 比较：把条目时间改早再验证过期
        map.insert("k".to_string(), (now - CACHE_TTL - Duration::from_secs(1), vec![1]));
        assert_eq!(cache_get(&map, &"k".to_string(), now), None);
        let _ = later;
    }

    #[test]
    fn percent_encode_utf8() {
        assert_eq!(percent_encode("沙丘2"), "%E6%B2%99%E4%B8%982");
        assert_eq!(percent_encode("A B-c_d.e~f"), "A%20B-c_d.e~f");
    }

    /// 联网手测（默认跳过）：`cargo test -p dvplayer-media trailers -- --ignored --nocapture`。
    /// 豆瓣是国内站，直连即可，不需要代理。
    #[test]
    #[ignore]
    fn manual_douban_trailers() {
        let title = std::env::var("DB_TITLE").unwrap_or_else(|_| "沙丘2".to_string());
        let year = std::env::var("DB_YEAR").ok().and_then(|v| v.parse().ok());
        match douban_trailers(&title, year) {
            Ok(value) => println!("{title} => {value}"),
            Err(error) => println!("{title} 失败: {error}"),
        }
        let url = std::env::var("DB_TRAILER_ID").unwrap_or_else(|_| "315028".to_string());
        match douban_trailer_url(&url) {
            Ok(value) => println!("trailer {url} => {value}"),
            Err(error) => println!("trailer {url} 失败: {error}"),
        }
    }
}