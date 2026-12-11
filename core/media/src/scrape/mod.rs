//! 手动刮削。
//!
//! 只处理调用方递进来的「已缓存条目」（id / 文件名 / 可选本地路径），
//! 不重新列目录、不访问 115 / 夸克。本地路径存在时读同目录 NFO 和海报；
//! 联网刮削是显式选项（默认关），只请求 TMDB。

pub mod cache;
pub mod name;
pub mod nfo;
pub mod tmdb;

use std::fs;
use std::path::{Path, PathBuf};

use cache::{CacheStats, CachedScrape, FileKind, ScrapeCache};
use name::ParsedName;

/// 单批手动刮削最多处理多少条；只是性能保护。调用方按 offset 循环，
/// 必须跑完 `total` 条，不能像旧版那样只处理前 200 条就结束。
pub const MAX_ITEMS: usize = 200;

#[derive(Debug, Clone, Default, serde::Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct ScrapeInput {
    pub source_id: String,
    pub item_id: String,
    /// 文件名或目录名（已缓存的显示名/路径最后一段）。
    pub name: String,
    /// 本地文件或目录；strm 库、本地源才有。
    pub local_path: Option<String>,
    /// 网盘缩略图，作为没有本地海报时的兜底。
    pub thumb_url: Option<String>,
    /// `movie` / `tv`，可空。
    pub kind: Option<String>,
}

#[derive(Debug, Clone, Default, serde::Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct ScrapeOptions {
    /// 联网刮削；默认 false。
    pub online: bool,
    pub tmdb_api_key: String,
    pub language: String,
    pub proxy: String,
}

#[derive(Debug, Clone, Default, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ScrapeReport {
    /// 本源的条目总数（所有批次一致）。
    pub total: usize,
    /// 本批起点。
    pub offset: usize,
    /// 下一批起点；等于 total 表示已跑完。
    pub next_offset: usize,
    pub done: bool,
    pub scraped: usize,
    pub skipped: usize,
    pub online: usize,
    pub warnings: Vec<String>,
    pub stats: CacheStats,
}

/// 执行一次手动刮削。任何单条失败只记 warning，不影响其它条目。
///
/// 一次性处理所有条目；需要分批/进度的调用方用 [`run_batch`]。
pub fn run(data_dir: &Path, inputs: &[ScrapeInput], options: &ScrapeOptions) -> ScrapeReport {
    run_batch(data_dir, inputs, options, 0, inputs.len())
}

/// 处理 `[offset, offset+limit)` 这一批。`total` 是整源条目数，供界面显示进度。
/// `limit` 至少按 1 算（防御钳制）：只要没跑完，批次就必须前进，
/// 避免调用方拿着 nextOffset 原地空转。
pub fn run_batch(
    data_dir: &Path,
    inputs: &[ScrapeInput],
    options: &ScrapeOptions,
    offset: usize,
    limit: usize,
) -> ScrapeReport {
    let total = inputs.len();
    let start = offset.min(total);
    let end = start.saturating_add(limit.max(1)).min(total);
    let mut report = ScrapeReport {
        total,
        offset: start,
        next_offset: end,
        done: end >= total,
        ..ScrapeReport::default()
    };
    let mut cache = ScrapeCache::open(data_dir);
    let mut online_client = if options.online && !options.tmdb_api_key.trim().is_empty() {
        Some(tmdb::TmdbClient::new(
            options.tmdb_api_key.trim(),
            if options.language.trim().is_empty() {
                "zh-CN"
            } else {
                options.language.trim()
            },
            options.proxy.trim(),
        ))
    } else {
        if options.online {
            report
                .warnings
                .push("联网刮削已开启但没有 TMDB API Key，本次只做本地刮削".to_owned());
        }
        None
    };

    for input in &inputs[start..end] {
        if input.source_id.trim().is_empty() || input.item_id.trim().is_empty() {
            report.skipped += 1;
            continue;
        }
        let parsed = name::parse(if input.name.trim().is_empty() {
            &input.item_id
        } else {
            &input.name
        });
        let mut entry = cache
            .get(&input.source_id, &input.item_id)
            .cloned()
            .unwrap_or_default();
        entry.source_id = input.source_id.clone();
        entry.item_id = input.item_id.clone();
        if let Some(thumb) = input.thumb_url.as_deref().filter(|url| is_http(url)) {
            entry.thumb_url = Some(thumb.to_owned());
        }
        if entry.origin.is_empty() {
            entry.origin = "name".into();
        }

        let mut from_nfo = false;
        if let Some(path) = input.local_path.as_deref().map(Path::new) {
            from_nfo = apply_local_sidecars(&cache, &mut entry, path, &mut report.warnings);
        }
        apply_parsed(&mut entry, &parsed);

        if let Some(client) = online_client.as_mut() {
            match client.enrich_with_cache(&cache, &mut entry, input.kind.as_deref()) {
                Ok(true) => report.online += 1,
                Ok(false) => {}
                Err(error) => report.warnings.push(format!(
                    "{}：联网刮削失败（{error}）",
                    input.name
                )),
            }
        }

        if from_nfo {
            entry.origin = "nfo".into();
        }
        entry.updated_at = now_seconds();
        cache.put(entry);
        report.scraped += 1;
    }

    cache.save();
    report.stats = cache.stats();
    report
}

/// 读取本地 NFO/海报并复制进缓存。返回是否读到了 NFO。
fn apply_local_sidecars(
    cache: &ScrapeCache,
    entry: &mut CachedScrape,
    path: &Path,
    warnings: &mut Vec<String>,
) -> bool {
    let Some(nfo_path) = find_nfo(path) else {
        copy_poster(cache, entry, path);
        return false;
    };
    let base = if path.is_dir() {
        path
    } else {
        path.parent().unwrap_or(path)
    };
    let meta = nfo::read(&nfo_path, base);
    if meta.is_empty() && meta.title.is_none() {
        copy_poster(cache, entry, path);
        return false;
    }
    if let Some(title) = meta.title {
        entry.title = Some(title);
    }
    if let Some(original) = meta.original_title {
        entry.original_title = Some(original);
    }
    if let Some(overview) = meta.overview {
        entry.overview = Some(overview);
    }
    if let Some(year) = meta.year {
        entry.year = Some(year);
    }
    if let Some(rating) = meta.rating {
        entry.rating = Some(rating);
    }
    if let Some(runtime) = meta.runtime_seconds {
        entry.runtime_seconds = Some(runtime);
    }
    if !meta.genres.is_empty() {
        entry.genres = meta.genres;
    }
    if !meta.people.is_empty() {
        entry.people = meta.people;
    }
    if let Some(id) = meta.tmdb_id {
        entry.tmdb_id = Some(id);
    }
    if let Some(id) = meta.imdb_id {
        entry.imdb_id = Some(id);
    }
    if let Some(nfo) = cache.store_file(FileKind::Nfo, &nfo_path) {
        entry.nfo = Some(nfo);
    }
    if let Some(poster) = meta
        .poster
        .as_deref()
        .and_then(|poster| cache.store_file(FileKind::Poster, poster))
    {
        entry.poster = Some(poster);
    } else {
        copy_poster(cache, entry, path);
    }
    let _ = warnings;
    true
}

fn apply_parsed(entry: &mut CachedScrape, parsed: &ParsedName) {
    if entry.title.as_deref().unwrap_or("").trim().is_empty()
        && !parsed.title.trim().is_empty()
    {
        entry.title = Some(parsed.title.clone());
    }
    if entry.year.is_none() {
        entry.year = parsed.year;
    }
    if entry.season.is_none() {
        entry.season = parsed.season;
    }
    if entry.episode.is_none() {
        entry.episode = parsed.episode;
    }
    if entry.tmdb_id.is_none() {
        entry.tmdb_id = parsed.tmdb_id.clone();
    }
}

fn copy_poster(cache: &ScrapeCache, entry: &mut CachedScrape, path: &Path) {
    if entry.poster.is_some() {
        return;
    }
    if let Some(poster) = find_poster(path) {
        entry.poster = cache.store_file(FileKind::Poster, &poster);
    }
}

fn find_nfo(path: &Path) -> Option<PathBuf> {
    if path.is_dir() {
        let name = path.file_name()?.to_string_lossy();
        for candidate in [
            format!("{name}.nfo"),
            "movie.nfo".to_string(),
            "tvshow.nfo".to_string(),
        ] {
            let file = path.join(candidate);
            if file.is_file() {
                return Some(file);
            }
        }
        return None;
    }
    let stem = path.file_stem()?.to_string_lossy();
    let dir = path.parent()?;
    for candidate in [format!("{stem}.nfo"), "movie.nfo".to_string()] {
        let file = dir.join(candidate);
        if file.is_file() {
            return Some(file);
        }
    }
    let show = dir.join("tvshow.nfo");
    show.is_file().then_some(show)
}

fn find_poster(path: &Path) -> Option<PathBuf> {
    let dir = if path.is_dir() { path } else { path.parent()? };
    let stem = if path.is_dir() {
        path.file_name()?.to_string_lossy().into_owned()
    } else {
        path.file_stem()?.to_string_lossy().into_owned()
    };
    let names = [
        format!("{stem}-poster"),
        stem.clone(),
        "poster".to_string(),
        "folder".to_string(),
        "cover".to_string(),
    ];
    for name in names {
        for ext in ["jpg", "jpeg", "png", "webp"] {
            let file = dir.join(format!("{name}.{ext}"));
            if file.is_file() {
                return Some(file);
            }
        }
    }
    None
}

fn is_http(url: &str) -> bool {
    url.starts_with("http://") || url.starts_with("https://")
}

fn now_seconds() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

/// 直接刮一个本地 / STRM 源：登录（扫描目录）后把扫描结果交给 [`run`]。
pub fn run_source(
    config: &crate::sources::SourceConfig,
    online: bool,
    tmdb_api_key: &str,
    language: &str,
    proxy: &str,
    offset: Option<usize>,
    limit: Option<usize>,
) -> Result<ScrapeReport, String> {
    let mut source = crate::sources::create(config)
        .ok_or_else(|| format!("不支持的源类型：{}", config.kind))?;
    source.login().map_err(|error| error.to_string())?;
    let inputs = source.scrape_inputs();
    if inputs.is_empty() {
        return Err("这个源没有可刮削的条目".to_owned());
    }
    let data_dir = if config.data_dir.trim().is_empty() {
        std::path::PathBuf::from(".")
    } else {
        std::path::PathBuf::from(config.data_dir.trim())
    };
    let total = inputs.len();
    let start = offset.unwrap_or(0).min(total);
    // 不传 limit（旧调用方）时一次跑完，绝不静默丢数据；传了才按批上限截断。
    let batch = match limit {
        Some(value) => value.min(MAX_ITEMS),
        None => total - start,
    };
    Ok(run_batch(
        &data_dir,
        &inputs,
        &ScrapeOptions {
            online,
            tmdb_api_key: tmdb_api_key.to_owned(),
            language: language.to_owned(),
            proxy: proxy.to_owned(),
        },
        start,
        batch,
    ))
}

pub fn cache_stats(data_dir: &Path) -> CacheStats {
    ScrapeCache::open(data_dir).stats()
}

pub fn export_sync_section(data_dir: &Path) -> serde_json::Value {
    ScrapeCache::open(data_dir).section()
}

pub fn apply_sync_section(data_dir: &Path, section: &serde_json::Value) -> (usize, usize) {
    let mut cache = ScrapeCache::open(data_dir);
    let result = cache.apply_section(section);
    cache.save();
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    fn write(path: &Path, bytes: &[u8]) {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent).unwrap();
        }
        let mut file = fs::File::create(path).unwrap();
        file.write_all(bytes).unwrap();
    }

    #[test]
    fn scrapes_name_and_sidecars() {
        let dir = tempfile::tempdir().unwrap();
        let data = dir.path().join("data");
        let movies = dir.path().join("movies");
        let movie_dir = movies.join("沙丘 (2021)");
        write(
            &movie_dir.join("movie.nfo"),
            "<movie><title>沙丘</title><year>2021</year><uniqueid type=\"tmdb\">438631</uniqueid></movie>".as_bytes(),
        );
        write(&movie_dir.join("poster.jpg"), b"poster");
        write(&movie_dir.join("Dune.2021.mkv"), b"video");

        let report = run(
            &data,
            &[ScrapeInput {
                source_id: "strm-1".into(),
                item_id: "f/Dune.2021.mkv".into(),
                name: "Dune.2021.mkv".into(),
                local_path: Some(movie_dir.join("Dune.2021.mkv").display().to_string()),
                ..ScrapeInput::default()
            }],
            &ScrapeOptions::default(),
        );
        assert_eq!(report.scraped, 1);
        assert_eq!(report.online, 0);
        assert_eq!(report.stats.items, 1);

        let cache = ScrapeCache::open(&data);
        let entry = cache.get("strm-1", "f/Dune.2021.mkv").unwrap();
        assert_eq!(entry.title.as_deref(), Some("沙丘"));
        assert_eq!(entry.year, Some(2021));
        assert_eq!(entry.tmdb_id.as_deref(), Some("438631"));
        assert!(entry.poster.is_some());
        assert!(entry.nfo.is_some());

        // 同步导出/应用。
        let section = export_sync_section(&data);
        let other = tempfile::tempdir().unwrap();
        let (applied, _) = apply_sync_section(other.path(), &section);
        assert_eq!(applied, 1);
        let restored = ScrapeCache::open(other.path());
        assert_eq!(
            restored.get("strm-1", "f/Dune.2021.mkv").unwrap().title.as_deref(),
            Some("沙丘")
        );
    }

    #[test]
    fn keeps_existing_metadata_when_re_scraped_without_sidecars() {
        let dir = tempfile::tempdir().unwrap();
        let data = dir.path().join("data");
        let first = run(
            &data,
            &[ScrapeInput {
                source_id: "s".into(),
                item_id: "f/a".into(),
                name: "Some.Movie.2020.mkv".into(),
                ..ScrapeInput::default()
            }],
            &ScrapeOptions::default(),
        );
        assert_eq!(first.scraped, 1);
        let second = run(
            &data,
            &[ScrapeInput {
                source_id: "s".into(),
                item_id: "f/a".into(),
                name: "Some.Movie.2020.mkv".into(),
                ..ScrapeInput::default()
            }],
            &ScrapeOptions::default(),
        );
        assert_eq!(second.scraped, 1);
        let cache = ScrapeCache::open(&data);
        assert_eq!(cache.get("s", "f/a").unwrap().year, Some(2020));
    }

    fn many_inputs(count: usize) -> Vec<ScrapeInput> {
        (0..count)
            .map(|index| ScrapeInput {
                source_id: "s".into(),
                item_id: format!("f/{index}"),
                name: format!("Movie.{index}.mkv"),
                ..ScrapeInput::default()
            })
            .collect()
    }

    #[test]
    fn one_shot_run_processes_all_inputs() {
        let dir = tempfile::tempdir().unwrap();
        let inputs = many_inputs(MAX_ITEMS + 50);
        let report = run(dir.path(), &inputs, &ScrapeOptions::default());
        assert_eq!(report.total, MAX_ITEMS + 50);
        assert_eq!(report.scraped, MAX_ITEMS + 50);
        assert!(report.done);
    }

    #[test]
    fn batched_scrape_covers_every_item_with_monotonic_progress() {
        let dir = tempfile::tempdir().unwrap();
        let inputs = many_inputs(MAX_ITEMS + 50);
        let mut offset = 0;
        let mut scraped = 0;
        let mut progress = Vec::new();
        loop {
            let report = run_batch(dir.path(), &inputs, &ScrapeOptions::default(), offset, MAX_ITEMS);
            assert_eq!(report.total, MAX_ITEMS + 50);
            assert_eq!(report.offset, offset);
            assert!(report.next_offset > report.offset);
            progress.push(report.next_offset);
            scraped += report.scraped;
            if report.done {
                break;
            }
            offset = report.next_offset;
        }
        assert_eq!(progress, vec![MAX_ITEMS, MAX_ITEMS + 50]);
        assert_eq!(scraped, MAX_ITEMS + 50, "分批不能静默丢条目");
    }

    #[test]
    fn zero_limit_clamps_to_one_and_still_advances() {
        let dir = tempfile::tempdir().unwrap();
        let inputs = many_inputs(3);
        let report = run_batch(dir.path(), &inputs, &ScrapeOptions::default(), 0, 0);
        assert_eq!(report.offset, 0);
        assert_eq!(report.next_offset, 1, "limit=0 钳到 1，批次必须前进");
        assert!(!report.done);
    }

    #[test]
    fn empty_strm_source_still_reports_error() {
        let root = tempfile::tempdir().unwrap();
        let config: crate::sources::SourceConfig = serde_json::from_value(serde_json::json!({
            "id": "empty",
            "name": "空库",
            "kind": "strm",
            "base": root.path().to_string_lossy(),
            "paths": [root.path().to_string_lossy()],
            "dataDir": root.path().join("data").to_string_lossy(),
        }))
        .unwrap();
        let error = run_source(&config, false, "", "zh-CN", "", None, None).unwrap_err();
        assert!(error.contains("没有认得的视频文件"), "{error}");
    }
}
