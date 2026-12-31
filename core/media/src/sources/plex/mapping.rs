use std::collections::HashSet;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde_json::Value;

use super::error::{provider_error, ApiError};
use crate::sources::{routing, MediaSource};
use crate::{HttpHeader, ImageSource, ItemSource, ListQuery, MediaDetail, MediaItem, MediaKind, MediaLibrary,
    Paged, Person, PlayRecord, PlaySource, Result};

use super::routes::Routes;

pub(crate) struct PlexSource {
    pub id: String,
    pub name: String,
    pub principal: String,
    pub routes: Arc<Routes>,
    search_cache: Mutex<Option<SearchCache>>,
    init_error: Option<ApiError>,
    proxy: String,
    /// 库统计每个请求的超时预算：生产恒为 `stats::FETCH_TIMEOUT`（8s）。
    /// 只有回归测试会调小它，用秒级预算验证超时回退（见 adapter_tests）。
    pub(crate) stats_timeout: Duration,
}

struct SearchCache {
    fetched: Instant,
    entries: Vec<SearchEntry>,
}

struct SearchEntry {
    item: MediaItem,
    title_norm: String,
    sort_norm: String,
}

impl PlexSource {
    /// 库统计：`/library/sections` 按类型汇总每个库的 `totalSize`。
    ///
    /// 一次 sections 请求 + 每个库一次「只要总数」的列表请求（`Size=1`，
    /// 只读 `totalSize`，不解析条目）。拿不到 `totalSize` 的库直接跳过，
    /// 两个数都没有时按「没有统计」处理。
    ///
    /// 1+N 个顺序请求各自带 `stats_timeout` 预算（默认 8s
    /// `stats::FETCH_TIMEOUT`，与 Emby/Jellyfin/飞牛统计请求的每请求超时口径一致）：多库 + 慢服务器时后台
    /// 刷新不该拖到客户端默认的 15s，长期占着 IO 线程。预算是每请求的，
    /// 不是整次 counts() 的总预算。超时/失败的库被跳过，其余库的数字照常
    /// 返回；回归测试调小 `stats_timeout` 配合假服务器的延迟注入来快速
    /// 验证这条链路（见 adapter_tests）。
    fn counts(&self) -> Result<crate::stats::SourceCounts> {
        let response = self.get_with_timeout("/library/sections", &[], Some(self.stats_timeout))?;
        let mut movies: Option<u64> = None;
        let mut series: Option<u64> = None;

        for section in rows(container(&response)?, "Directory")? {
            let category = match section["type"].as_str() {
                Some("movie") => "movie",
                Some("show") => "show",
                _ => continue,
            };
            let Some(key) = identifier(&section["key"]) else { continue };
            let total = self
                .get_with_timeout(
                    &format!("/library/sections/{key}/all"),
                    &[
                        ("X-Plex-Container-Start", "0".into()),
                        ("X-Plex-Container-Size", "1".into()),
                    ],
                    Some(self.stats_timeout),
                )
                .ok()
                .and_then(|value| {
                    let container = container(&value).ok()?;
                    // Plex 个别版本把 totalSize 回成字符串：用 number() 容错，
                    // 和同文件分页校验读 totalSize 的口径一致（别静默跳过导致统计偏低）。
                    number(&container["totalSize"])
                });
            let Some(total) = total else { continue };
            if category == "movie" {
                movies = Some(movies.unwrap_or(0).saturating_add(total));
            } else {
                series = Some(series.unwrap_or(0).saturating_add(total));
            }
        }

        let counts = crate::stats::SourceCounts::new(movies, series);
        if counts.is_empty() {
            return Err(crate::MediaError::Other("Plex 没有返回库统计".into()));
        }
        Ok(counts)
    }
}

impl MediaSource for PlexSource {
    fn kind(&self) -> &'static str { "plex" }
    fn name(&self) -> &str { &self.name }
    fn login(&mut self) -> Result<()> {
        if let Some(error) = self.init_error.clone() { return Err(error.into_media()); }
        self.routes.pick(false).map_err(ApiError::into_media)?;
        if crate::sources::is_placeholder_name(&self.name, "Plex") {
            if let Some(name) = self.routes.server_name().map_err(ApiError::into_media)? {
                self.name = name;
            }
        }
        Ok(())
    }

    fn libraries(&self) -> Result<Vec<MediaLibrary>> {
        let response = self.get("/library/sections", &[])?;
        Ok(rows(container(&response)?, "Directory")?.iter().filter_map(|value| {
            let category = match value["type"].as_str()? { "movie" => "movie", "show" => "tv", _ => return None };
            Some(MediaLibrary { id: identifier(&value["key"])?, title: required(value, "title")?.into(),
                source_id: self.id.clone(), poster_path: text(value, "composite").or_else(|| text(value, "thumb")), item_count: None, category: category.into() })
        }).collect())
    }

    fn items(&self, library: &str, page: i32, size: i32, query: &ListQuery) -> Result<Paged<MediaItem>> {
        self.page(BrowseTarget::Library(library),page,size,query)
    }

    fn children(&self, id: &str, page: i32, size: i32, query: &ListQuery) -> Result<Paged<MediaItem>> {
        self.page(BrowseTarget::Parent(id),page,size,query)
    }

    fn counts(&self) -> Result<crate::stats::SourceCounts> {
        PlexSource::counts(self)
    }

    fn search(&self, query: &str) -> Result<Vec<MediaItem>> {
        // Plex 的 /hubs/search 只按它自己的索引查 title；用户把拼音首字母写进
        // titleSort（例如 axcw → 爱笑会议室）时查不到。先查本地目录的 title/titleSort，
        // 再合并 provider 结果，保证标题、排序标题和拼音首字母都能模糊匹配。
        let mut items = self.local_search(query).unwrap_or_else(|error| {
            eprintln!("[plex] {}: {}", "plex.search", format!("local catalog unavailable: {:?}", error));
            Vec::new()
        });
        let response = self.get("/hubs/search", &[("query", query.to_owned()), ("limit", "50".into()), ("includeGuids", "1".into())])?;
        let container = container(&response)?;
        for hub in rows(container, "Hub")? {
            for value in rows(hub, "Metadata")? {
                // 搜索结果只要最外层：Plex 的季 / 集 / 合集不单独出卡。
                // （episode 的 parentRatingKey 是季；先 promote 会变成“第几季”卡片。）
                if !matches!(value["type"].as_str(), Some("movie" | "show" | "video")) {
                    continue;
                }
                if let Some(item) = item(&self.id,value) {
                    if !items.iter().any(|existing| existing.id == item.id) {
                        items.push(item);
                    }
                }
            }
        }
        items.truncate(50);
        Ok(items)
    }

    fn detail(&self, id: &str) -> Result<MediaDetail> {
        let base = routing::base(id);
        let response = self.get(&format!("/library/metadata/{}", path_id(base)?), &[("includeGuids","1".into())])?;
        let item = detail_item(&response, base)?;
        let kind = kind(item);
        let playable = matches!(kind, MediaKind::Movie | MediaKind::Episode | MediaKind::Video);
        Ok(MediaDetail { id:id.to_owned(), title:required(item, "title").ok_or_else(invalid)?.into(),
            kind,
            season_number: positive_int(item, "parentIndex"),
            episode_number: if kind == MediaKind::Episode { positive_int(item, "index") } else { None },
            original_title:text(item, "originalTitle"), overview:text(item, "summary"),
            poster_path:text(item, "thumb"), backdrop_path:text(item, "art"), logo_path:None,
            rating:rating(item), release_date:text(item, "originallyAvailableAt"),
            runtime_seconds:number(&item["duration"]).map(|ms| ms / 1000),
            season_count:if kind == MediaKind::Series { positive_int(item, "childCount") } else { None },
            local_season_count:None, episode_count:positive_int(item, "leafCount"), local_episode_count:None,
            status:None, resolution:None, audio_type:None, color_range:None,
            next_item_id: None,
            play_item_id:playable.then(|| id.to_owned()), single_child_id:None,
            parent_id:identifier(&item["parentRatingKey"]), is_favorite:None,
            is_watched:number(&item["viewCount"]).map(|count| count > 0),
            tmdb_id:guid(item,"tmdb://"), imdb_id:guid(item,"imdb://"), genres:genre_names(item),
            series_id:None, series_name:None, season_name:None })
    }

    fn people(&self, id: &str) -> Result<Vec<Person>> {
        let base = routing::base(id);
        let response = self.get(&format!("/library/metadata/{}", path_id(base)?), &[("includeGuids","1".into())])?;
        let item = detail_item(&response,base)?;
        let mut people = Vec::new();
        for (shape, job) in [("Role", "演员"), ("Director", "导演"), ("Writer", "编剧")] {
            people.extend(rows(item, shape)?.iter().filter_map(|person| {
                Some(Person { id:identifier(&person["id"]).unwrap_or_default(),
                    name:required(person,"tag")?.to_owned(), role:text(person,"role"), job:Some(job.into()),
                    image_path:text(person,"thumb").filter(|value| value.starts_with('/')) })
            }));
        }
        Ok(people)
    }

    fn records(&self) -> Result<Vec<PlayRecord>> {
        let response = self.get("/hubs/continueWatching/items", &[("X-Plex-Container-Size", "50".into())])?;
        Ok(rows(container(&response)?, "Metadata")?.iter().filter_map(|item| {
            let item_id = identifier(&item["ratingKey"])?;
            Some(PlayRecord { item_id, title:required(item,"title")?.into(), source_id:self.id.clone(),
                series_title:text(item,"grandparentTitle"), parent_id:identifier(&item["parentRatingKey"]),
                series_id:identifier(&item["grandparentRatingKey"]), season_number:positive_int(item,"parentIndex"),
                episode_number:positive_int(item,"index"), poster_path:text(item,"thumb"),
                backdrop_path:text(item,"art"),
                position_seconds:number(&item["viewOffset"]).unwrap_or(0) / 1000,
                duration_seconds:number(&item["duration"]).unwrap_or(0) / 1000,
                last_played:item["lastViewedAt"].as_i64() })
        }).collect())
    }

    fn versions(&self, item_id: &str) -> Result<Vec<ItemSource>> {
        let base = routing::base(item_id);
        let response = self.get(&format!("/library/metadata/{}", path_id(base)?), &[("includeGuids","1".into())])?;
        let item = detail_item(&response, base)?;
        let mut rows_out = Vec::new();
        for media in rows(item, "Media")? {
            let parts = rows(media, "Part")?;
            let playable = parts.len() == 1 && parts.first().and_then(|p| required(p, "key"))
                .is_some_and(|key| key.starts_with("/library/parts/") && !key.contains('?'));
            let media_id = identifier(&media["id"]).unwrap_or_default();
            let duration = number(&media["duration"]).or_else(|| number(&item["duration"])).unwrap_or(0);
            let offset = number(&item["viewOffset"]).unwrap_or(0);
            let progress = if duration > 0 { (offset as f64 / duration as f64).clamp(0.0, 1.0) } else { 0.0 };
            let resolution = text(media, "videoResolution").or_else(|| text(media, "container"));
            let label = text(media, "title").or_else(|| {
                match (text(media, "videoResolution"), text(media, "container")) {
                    (Some(r), Some(c)) => Some(format!("{r} · {c}")),
                    (Some(r), None) => Some(r),
                    (None, Some(c)) => Some(c),
                    _ => None,
                }
            });
            rows_out.push(ItemSource {
                item_id: if media_id.is_empty() { base.to_owned() }
                    else { routing::route(base, &[("media", &media_id)]) },
                source_id: self.id.clone(),
                source_name: self.name.clone(),
                resolution,
                progress,
                label: Some(if playable { label.unwrap_or_else(|| "Plex 版本".into()) }
                    else { "分段媒体暂不支持".into() }),
                available: playable,
            });
        }
        if rows_out.is_empty() {
            rows_out.push(ItemSource {
                item_id: base.to_owned(), source_id: self.id.clone(), source_name: self.name.clone(),
                resolution: None, progress: 0.0, label: Some("没有可播放版本".into()), available: false,
            });
        }
        Ok(rows_out)
    }

    fn report_progress(&self, item_id: &str, position: i64, duration: i64) -> Result<()> {
        self.report_timeline(routing::base(item_id), position, duration, "playing")
    }

    fn report_stopped(&self, item_id: &str, position: i64, duration: i64) -> Result<()> {
        self.report_timeline(routing::base(item_id), position, duration, "stopped")
    }

    fn play_source(&self, item_id: &str) -> Result<PlaySource> {
        let played = super::playback::resolve(&self.routes, item_id).map_err(ApiError::into_media)?;
        let duration = played.duration_ms.unwrap_or(0) / 1000;
        let position = played.start_ms.unwrap_or(0) / 1000;
        Ok(PlaySource {
            item_id: item_id.to_string(),
            title: played.title,
            url: played.url,
            headers: vec![HttpHeader { name: "X-Plex-Token".into(), value: played.token }],
            is_direct: true,
            disc: false,
            media_guid: item_id.to_string(),
            video_guid: None,
            audio_guid: None,
            subtitle_guid: None,
            position_seconds: position,
            duration_seconds: duration,
            overview: played.overview,
            poster_path: played.poster_path,
            resolution: None,
            color_range: None,
            dolby_vision: false,
            dv_profile: None,
            video_codec: played.video_codec,
            audio_codec: played.audio_codec,
            audio_streams: Vec::new(),
            subtitle_streams: Vec::new(),
            proxy: self.proxy.clone(),
            audio_url: String::new(),
            decryption_key: String::new(),
        })
    }

    fn image_source(&self, path: &str) -> Result<ImageSource> {
        if !path.starts_with("/library/") && !path.starts_with("/photo/") && !path.starts_with("/:/resources/") {
            return Err(ApiError::invalid("image_path").into_media());
        }
        let route = self.routes.pick(false).map_err(ApiError::into_media)?;
        let (url, token) = self.routes.plan_url(&route, path).map_err(ApiError::into_media)?;
        Ok(ImageSource { url, headers:vec![HttpHeader { name:"X-Plex-Token".into(), value:token.to_str().map_err(|_| invalid())?.into() }], proxy:self.proxy.clone(), object_id:None })
    }
}

/// Existing v1 UI supplies an explicit PMS URL and token. Cloud login/resource
/// discovery remains a separate, currently unconnected v2 capability.
/// SourceConfig.id identifies the local card, not the PMS machineIdentifier.
pub(crate) fn create(config: &crate::sources::SourceConfig) -> PlexSource {
    let routes = Routes::manual(config.id.clone(), config.password.trim(), config.base.trim(), &config.proxy);
    let (routes, init_error) = match routes {
        Ok(routes) => (routes, None),
        Err(error) => (
            Routes::new(String::new(), config.id.clone(), "invalid", Vec::new(), false)
                .expect("an empty route set with a valid placeholder token is valid"),
            Some(error),
        ),
    };
    let mut source = PlexSource::new(config.id.clone(), config.name.clone(), config.username.clone(), Arc::new(routes));
    source.init_error = init_error;
    source.proxy = config.proxy.clone();
    source
}

impl PlexSource {
    pub(crate) fn new(id: String, name: String, principal: String, routes: Arc<Routes>) -> Self {
        Self { id, name, principal, routes, search_cache: Mutex::new(None), init_error: None, proxy: String::new(),
            stats_timeout: crate::stats::FETCH_TIMEOUT }
    }

    fn report_timeline(&self, item_id: &str, position: i64, duration: i64, state: &'static str) -> Result<()> {
        let item_id = path_id(item_id)?;
        let milliseconds = |seconds: i64| (seconds.max(0) as u64).checked_mul(1000)
            .ok_or_else(|| ApiError::invalid("position_or_duration").into_media());
        let report = super::timeline::Report {
            session_id: self.id.clone(),
            key: format!("/library/metadata/{item_id}"),
            rating_key: item_id.to_owned(),
            state,
            time_ms: milliseconds(position)?,
            duration_ms: if duration > 0 { Some(milliseconds(duration)?) } else { None },
            offline: false,
            updated_ms: None,
        };
        self.routes.timeline(&report.parameters()).map_err(ApiError::into_media)
    }

    fn get(&self, path: &str, query: &[(&str, String)]) -> Result<Value> {
        self.routes.get(path, query).map_err(ApiError::into_media)
    }

    /// 同 [`get`](Self::get)，但给每个 HTTP 请求一个显式超时预算；`None` 为
    /// 客户端默认。库统计等后台刷新用它套 `stats::FETCH_TIMEOUT`。
    fn get_with_timeout(&self, path: &str, query: &[(&str, String)], timeout: Option<Duration>) -> Result<Value> {
        self.routes.get_with_timeout(path, query, timeout).map_err(ApiError::into_media)
    }

    /// 本地模糊搜索：title + titleSort。Plex 的 /hubs/search 不索引 titleSort，
    /// 所以拼音首字母（用户写在排序标题里）只能在这里匹配。
    ///
    /// 锁纪律：`search_cache` 只在「查缓存」和「写回」时短暂持有；缓存未命中 /
    /// 过期时的全目录抓取（逐页最多 ~200 个 HTTP 请求）在锁外做。旧实现在持锁
    /// 期间抓取，并发搜索会被串行阻塞到分钟级。两个线程同时错过缓存时会各抓
    /// 一份、后写覆盖先写——可接受，重复抓取远好于全局排队。
    fn local_search(&self, query: &str) -> Result<Vec<MediaItem>> {
        let needle = normalize(query);
        if needle.is_empty() {
            return Ok(Vec::new());
        }
        let fresh = self
            .search_cache
            .lock()
            .map_err(|_| invalid())?
            .as_ref()
            .is_some_and(|value| value.fetched.elapsed() < Duration::from_secs(300));
        if !fresh {
            let entries = self.fetch_search_catalog()?;
            *self.search_cache.lock().map_err(|_| invalid())? =
                Some(SearchCache { fetched: Instant::now(), entries });
        }
        let cache = self.search_cache.lock().map_err(|_| invalid())?;
        let Some(cache) = cache.as_ref() else {
            return Ok(Vec::new());
        };
        let mut matched: Vec<(u8, MediaItem)> = cache
            .entries
            .iter()
            .filter_map(|entry| {
                match_score(&needle, &entry.title_norm, &entry.sort_norm)
                    .map(|score| (score, entry.item.clone()))
            })
            .collect();
        matched.sort_by(|left, right| {
            left.0.cmp(&right.0).then_with(|| left.1.title.cmp(&right.1.title))
        });
        Ok(matched.into_iter().map(|(_, item)| item).take(50).collect())
    }

    fn fetch_search_catalog(&self) -> Result<Vec<SearchEntry>> {
        const PAGE_SIZE: usize = 200;
        const MAX_ROWS: usize = 20_000;
        const MAX_REQUESTS: usize = 200;

        let libraries = self.libraries()?;
        let mut entries = Vec::new();
        // Both budgets cover the complete refresh, including rows that cannot
        // be mapped and empty pages used to confirm the end of a library.
        let mut fetched_rows = 0;
        let mut requests = 0;
        for library in libraries {
            let kind = if library.category == "movie" { "1" } else { "2" };
            let mut offset = 0usize;
            let mut total: Option<u64> = None;
            let mut seen_items = HashSet::new();
            loop {
                if fetched_rows == MAX_ROWS || requests == MAX_REQUESTS {
                    return Err(ApiError::new("PROVIDER_RESPONSE_INVALID",
                        "Plex search catalog did not finish within the refresh budget").into_media());
                }
                let size = PAGE_SIZE.min(MAX_ROWS - fetched_rows);
                requests += 1;
                let response = self.get(
                    &format!("/library/sections/{}/all", library.id),
                    &[
                        ("type", kind.to_owned()),
                        ("sort", "titleSort:asc".to_owned()),
                        ("X-Plex-Container-Start", offset.to_string()),
                        ("X-Plex-Container-Size", size.to_string()),
                    ],
                )?;
                let data = container(&response)?;
                let raw = rows(data, "Metadata")?;
                let reported = |field: &str| -> Result<Option<u64>> {
                    data.get(field).map(|value| number(value).ok_or_else(invalid)).transpose()
                };
                if reported("offset")?.is_some_and(|actual| actual != offset as u64) {
                    return Err(ApiError::new("PROVIDER_RESPONSE_INVALID",
                        "Plex returned a search page for a different offset").into_media());
                }
                if raw.len() > size {
                    return Err(ApiError::new("PROVIDER_RESPONSE_INVALID",
                        "Plex returned more search items than requested").into_media());
                }
                if let Some(reported_total) = reported("totalSize")? {
                    if total.is_some_and(|previous| previous != reported_total) {
                        return Err(ApiError::new("PROVIDER_RESPONSE_INVALID",
                            "Plex changed the search catalog total during pagination").into_media());
                    }
                    total = Some(reported_total);
                }
                let end = offset + raw.len();
                if total.is_some_and(|total| end as u64 > total
                    || (raw.is_empty() && (offset as u64) < total))
                {
                    return Err(ApiError::new("PROVIDER_RESPONSE_INVALID",
                        "Plex search page contradicts the catalog total").into_media());
                }
                if raw.is_empty() {
                    break;
                }
                // A replay can be shorter or reordered. Require at least one
                // new identity per page, but keep the existing behavior of
                // skipping malformed rows, including repeated ones on a new page.
                let page_ids: Vec<_> = raw.iter().map(|row| {
                    identifier(&row["ratingKey"])
                        .map(|id| format!("id:{id}"))
                        .unwrap_or_else(|| format!("row:{row}"))
                }).collect();
                if !page_ids.iter().any(|identity| !seen_items.contains(identity)) {
                    return Err(ApiError::new("PROVIDER_RESPONSE_INVALID",
                        "Plex repeated items while paging the search catalog").into_media());
                }
                seen_items.extend(page_ids);
                for row in raw {
                    let Some(item) = item(&self.id, row) else { continue; };
                    let title = required(row, "title")
                        .map(str::to_owned)
                        .unwrap_or_else(|| item.title.clone());
                    let sort = text(row, "titleSort").unwrap_or_else(|| title.clone());
                    entries.push(SearchEntry {
                        item,
                        title_norm: normalize(&title),
                        sort_norm: normalize(&sort),
                    });
                }
                fetched_rows += raw.len();
                offset = end;
                // A short page is not an end marker. Without a known total,
                // only a subsequent empty page can confirm completion.
                if total == Some(offset as u64) {
                    break;
                }
            }
        }
        Ok(entries)
    }

    fn page(&self, target: BrowseTarget<'_>, page: i32, size: i32, query: &ListQuery) -> Result<Paged<MediaItem>> {
        let page = page.max(1);
        let size = size.clamp(1, 200);
        let offset = i64::from(page - 1) * i64::from(size);
        let window = fetch_page(&self.routes,&self.id,target,offset,size,query).map_err(ApiError::into_media)?;
        Ok(Paged { items:window.items,total:window.total.unwrap_or(window.next.unwrap_or(offset)),page,page_size:size,has_more: None, next_cursor: None, meta: None })
    }

}

pub(crate) enum BrowseTarget<'a> { Library(&'a str), Parent(&'a str) }

pub(crate) struct PageWindow {
    pub items: Vec<MediaItem>,
    pub next: Option<i64>,
    pub(crate) incomplete: bool,
    total: Option<i64>,
}

pub(crate) fn fetch_page(routes: &Routes, source_id: &str, target: BrowseTarget<'_>, offset: i64,
    size: i32, query: &ListQuery,
) -> std::result::Result<PageWindow,ApiError> {
    let path = match target {
        BrowseTarget::Library(library) => format!("/library/sections/{}/all",path_id(library).map_err(provider_error)?),
        BrowseTarget::Parent(id) => {
            let path = if query.recursive { "allLeaves" } else { "children" };
            format!("/library/metadata/{}/{path}",path_id(id).map_err(provider_error)?)
        }
    };
    let mut parameters = vec![("X-Plex-Container-Start",offset.to_string()),("X-Plex-Container-Size",size.to_string())];
    parameters.push(("includeGuids","1".into()));
    if let Some(genre) = &query.genre { parameters.push(("genre",genre.clone())); }
    if let Some(sort) = query.sort.as_deref().and_then(|name| match name {
        "name" => Some("titleSort"), "added" => Some("addedAt"), "release" => Some("originallyAvailableAt"),
        "rating" => Some("rating"), "episode" => Some("index"), _ => None,
    }) { parameters.push(("sort",format!("{sort}:{}",if query.descending { "desc" } else { "asc" }))); }
    let response = routes.get(&path,&parameters)?;
    let data = container(&response).map_err(provider_error)?;
    let raw = rows(data,"Metadata").map_err(provider_error)?;
    let end = offset + raw.len() as i64;
    if !raw.is_empty() && number(&data["offset"]).is_some_and(|actual| actual != offset as u64) {
        return Err(ApiError::new("PROVIDER_RESPONSE_INVALID", "Plex returned a page for a different offset"));
    }
    if raw.len() > size as usize {
        return Err(ApiError::new("PROVIDER_RESPONSE_INVALID", "Plex returned more items than requested"));
    }
    let total = number(&data["totalSize"]).and_then(|value| i64::try_from(value).ok());
    let next = (!raw.is_empty() && total.is_none_or(|total| end < total)).then_some(end);
    let items: Vec<_> = raw.iter().filter_map(|row| item(source_id,row)).filter(|item| query.kinds.is_empty() || query.kinds.iter().any(|kind| match kind.as_str() {
        "movie" => item.kind == MediaKind::Movie, "tv" => item.kind == MediaKind::Series,
        "episode" => item.kind == MediaKind::Episode, "folder" => item.kind == MediaKind::Folder, _ => false,
    })).collect();
    let incomplete = (query.kinds.is_empty() && items.len() != raw.len())
        || total.is_some_and(|total| (raw.is_empty() && offset < total) || (!raw.is_empty() && end > total));
    Ok(PageWindow { items, next, total, incomplete })
}

fn item(source_id: &str, row: &Value) -> Option<MediaItem> {
        let duration = number(&row["duration"]);
        let progress = match (number(&row["viewOffset"]), duration) {
            (Some(position), Some(length)) if length > 0 => (position as f64 / length as f64).clamp(0.0, 1.0),
            _ => 0.0,
        };
        let kind = kind(row);
        Some(MediaItem { id:identifier(&row["ratingKey"])?, title:required(row,"title")?.into(), kind,
            tmdb_id:matches!(kind, MediaKind::Movie | MediaKind::Series).then(|| guid(row,"tmdb://")).flatten(),
            imdb_id:matches!(kind, MediaKind::Movie | MediaKind::Series).then(|| guid(row,"imdb://")).flatten(),
            source_id:source_id.into(), poster_path:text(row,"thumb"), parent_id:identifier(&row["parentRatingKey"]),
            parent_title:text(row,"parentTitle"), year:positive_int(row,"year"), runtime_seconds:duration.map(|ms| ms / 1000),
            progress, is_favorite:false, is_watched:number(&row["viewCount"]).map(|count| count > 0),
            overview:text(row,"summary"), resolution:None, last_played:row["lastViewedAt"].as_i64(),
            season_number:if kind == MediaKind::Season { positive_int(row,"index") } else { positive_int(row,"parentIndex") },
            episode_number:if kind == MediaKind::Episode { positive_int(row,"index") } else { None },
            episode_count:positive_int(row,"leafCount"), local_episode_count:None,
            season_count:if kind == MediaKind::Series { positive_int(row,"childCount") } else { None },
            rating:rating(row), release_date:text(row,"originallyAvailableAt"), status:None,
            backdrop_path:text(row,"art"), group_key: None, single_child_id:None, sources:Vec::new() })
    }

fn kind(value: &Value) -> MediaKind {
    match value["type"].as_str() { Some("show") => MediaKind::Series, Some(value) => MediaKind::from_raw(value), None => MediaKind::Unknown }
}
pub(super) fn container(response: &Value) -> Result<&Value> {
    response.get("MediaContainer").filter(|value| value.is_object()).ok_or_else(invalid)
}
pub(super) fn rows<'a>(object: &'a Value, name: &str) -> Result<&'a [Value]> {
    match object.get(name) { Some(Value::Array(items)) => Ok(items), None => Ok(&[]), _ => Err(invalid()) }
}
pub(super) fn detail_item<'a>(response: &'a Value, id: &str) -> Result<&'a Value> {
    rows(container(response)?,"Metadata")?.iter().find(|item| identifier(&item["ratingKey"]).as_deref() == Some(id)).ok_or_else(|| {
        ApiError::new("NOT_FOUND","Plex item is not visible to this account").into_media()
    })
}
pub(super) fn identifier(value: &Value) -> Option<String> {
    value.as_str().filter(|value| !value.is_empty()).map(str::to_owned).or_else(|| value.as_u64().map(|number| number.to_string()))
}
pub(super) fn required<'a>(value: &'a Value, field: &str) -> Option<&'a str> { value.get(field)?.as_str().filter(|field| !field.is_empty()) }
fn text(value: &Value, field: &str) -> Option<String> { required(value,field).map(str::to_owned) }
/// Plex 的 `Genre` 通常是 `{tag}` 对象数组，个别版本给字符串数组；都认，没数据为空。
fn genre_names(item: &Value) -> Vec<String> {
    match item.get("Genre") {
        Some(Value::Array(items)) => items.iter().filter_map(|g| {
            g.as_str()
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
                .or_else(|| g.get("tag").and_then(|t| t.as_str()).filter(|s| !s.is_empty()).map(str::to_owned))
        }).collect(),
        _ => Vec::new(),
    }
}
pub(super) fn number(value: &Value) -> Option<u64> { value.as_u64().or_else(|| value.as_str()?.parse().ok()) }
fn positive_int(value: &Value, field: &str) -> Option<i32> { i32::try_from(number(value.get(field)?)?).ok().filter(|number| *number > 0) }
fn rating(value: &Value) -> Option<f64> { value["rating"].as_f64().filter(|rating| (0.0..=10.0).contains(rating)) }
pub(super) fn guid(value: &Value, prefix: &str) -> Option<String> {
    value["Guid"].as_array()?.iter().find_map(|guid| guid["id"].as_str()?.strip_prefix(prefix).map(str::to_owned))
}
pub(super) fn path_id(id: &str) -> Result<&str> {
    if id.is_empty() || id.len() > 2048 || matches!(id,"."|"..") || id.contains(['/','\\','?','#','%']) || id.chars().any(char::is_control) {
        Err(ApiError::invalid("provider_item_id").into_media())
    } else { Ok(id) }
}
fn invalid() -> crate::MediaError { ApiError::new("PROVIDER_RESPONSE_INVALID", "Plex returned an invalid media response").into_media() }

fn normalize(value: &str) -> String {
    value.chars()
        .flat_map(char::to_lowercase)
        .filter(|character| character.is_alphanumeric())
        .collect()
}

/// 0 = 完全相等，1 = 前缀，2 = 子串。输入必须已 normalize。
fn match_score(needle: &str, title: &str, sort: &str) -> Option<u8> {
    if needle.is_empty() {
        return None;
    }
    if title == needle || sort == needle {
        return Some(0);
    }
    if title.starts_with(needle) || sort.starts_with(needle) {
        return Some(1);
    }
    if title.contains(needle) || sort.contains(needle) {
        return Some(2);
    }
    None
}

#[cfg(test)]
#[path = "search_catalog_tests.rs"]
mod search_catalog_tests;

#[cfg(test)]
mod search_tests {
    use super::{match_score, normalize};

    #[test]
    fn pinyin_initials_in_sort_title_match() {
        let needle = normalize("axcw");
        assert_eq!(match_score(&needle, &normalize("爱笑会议室"), &normalize("axcw")), Some(0));
        assert_eq!(match_score(&normalize("axc"), &normalize("爱笑会议室"), &normalize("axcw")), Some(1));
        assert_eq!(match_score(&normalize("axs"), &normalize("爱笑会议室"), &normalize("axhys")), None);
    }

    #[test]
    fn title_substring_and_normalization_match() {
        assert_eq!(match_score(&normalize("笑会"), &normalize("爱笑会议室"), &normalize("")), Some(2));
        assert_eq!(normalize("The Matrix"), "thematrix");
        assert_eq!(match_score(&normalize("matrix"), &normalize("The Matrix"), &normalize("")), Some(2));
    }

    #[test]
    fn unrelated_query_does_not_match() {
        assert_eq!(match_score(&normalize("zzz"), &normalize("爱笑会议室"), &normalize("axcw")), None);
    }
}
