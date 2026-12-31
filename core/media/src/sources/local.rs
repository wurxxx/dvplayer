//! 本地文件源：把一个目录（或单个视频 / ISO）当成一个媒体库。
//!
//! 为什么放在核心里：卡片墙、详情、选集、进度这些界面两端都只认
//! [`MediaSource`] 这套模型。本地目录源如果写在界面里，Windows 和 macOS
//! 就要各写一遍目录扫描、文件名解析、季集推断，最后两边的「第几集」还对不上。
//!
//! 库里没有刮削信息，标题从文件名推：`某剧/S01E02.mkv` 是剧的第二集，
//! `电影名 (2023)/电影名.mkv` 是 2023 年的电影。海报找同名的
//! `<文件名>.jpg` / `poster.jpg` / `folder.jpg` / `cover.jpg`。
//!
//! 进度和「继续观看」存本地 JSON（`dataDir/local-progress.json`），
//! 因为本地文件没有服务器可以回写。

use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};

use crate::error::{percent_encode, MediaError, Result};
use crate::models::{
    Genre, ImageSource, ListQuery, MediaDetail, MediaInfo, MediaItem, MediaKind, MediaLibrary,
    Paged, Person, PlayRecord, PlaySource,
};
use crate::sources::fnos::parse_episode_number;
use crate::sources::MediaSource;
use crate::text::{clean_title, year_of};

/// 认作视频的扩展名。ISO 也算，播放时由界面决定走不走原盘流程。
const VIDEO_EXTS: &[&str] = &[
    "mkv", "mp4", "m4v", "ts", "m2ts", "m2t", "avi", "mov", "wmv", "flv", "webm", "rmvb", "rm",
    "mpg", "mpeg", "iso", "vob", "mts",
];

const IMAGE_EXTS: &[&str] = &["jpg", "jpeg", "png", "webp"];

/// 一部剧最多往下找几层（剧 / 季 / 集三层就够，再深多半是花絮）。
const MAX_DEPTH: usize = 4;

/// 本地源的媒体库 id。聚合层会再加源前缀，界面拿到的始终是 `源:local`。
const LIBRARY_ID: &str = "local";

/// 同一套扫描逻辑服务的两种源：
/// - `Local`：普通本地目录；
/// - `Strm`：把 `.strm` 也当视频，播放时解析出真实地址。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LocalFlavor {
    Local,
    Strm,
}

impl LocalFlavor {
    fn accepts(self, path: &Path) -> bool {
        is_video(path) || (self == Self::Strm && crate::strm::is_strm(path))
    }
}

pub struct LocalSource {
    id: String,
    name: String,
    flavor: LocalFlavor,
    /// 一个本地源可以有多个根目录。单根时前缀为空，条目 id 与进度文件和
    /// 老的「一个目录一个源」完全一致；多根时每个根带一段短哈希前缀，
    /// 避免两个根下同名目录/文件互相覆盖，也保证调整顺序不影响进度。
    roots: Vec<RootDir>,
    /// 进度文件放这里；留空就只记在内存里（重启丢失）。
    data_dir: Option<PathBuf>,
    index: Index,
    /// 进度是「读整个 JSON → 改一条 → 写回」：并发上报不加锁会互相覆盖。
    progress_gate: std::sync::Mutex<()>,
}

/// 一个根目录。`prefix` 形如 `r1a2b3c4d5e6f7a8b/`，只在多根时非空。
#[derive(Clone)]
struct RootDir {
    prefix: String,
    path: PathBuf,
}

#[derive(Default, Clone, Serialize, Deserialize)]
struct Index {
    films: Vec<Film>,
    shows: Vec<Show>,
}

impl Index {
    /// 多根合并时给所有 rel 加前缀，id / 进度 / 海报都靠它区分根。
    fn prefix(&mut self, prefix: &str) {
        fn bump(rel: &mut String, prefix: &str) {
            *rel = format!("{prefix}{rel}");
        }
        fn bump_meta(meta: &mut Scrape, prefix: &str) {
            for field in [&mut meta.poster, &mut meta.fanart, &mut meta.logo] {
                if let Some(path) = field {
                    *path = format!("{prefix}{path}");
                }
            }
            for person in &mut meta.people {
                if let Some(path) = person.image_path.as_mut() {
                    if let Some(rest) = path.strip_prefix("img/") {
                        *path = format!("img/{prefix}{rest}");
                    }
                }
            }
        }
        for film in &mut self.films {
            bump(&mut film.rel, prefix);
            bump_meta(&mut film.meta, prefix);
        }
        for show in &mut self.shows {
            bump(&mut show.rel, prefix);
            bump_meta(&mut show.meta, prefix);
            for season in &mut show.seasons {
                for episode in &mut season.episodes {
                    bump(&mut episode.rel, prefix);
                    bump_meta(&mut episode.meta, prefix);
                }
            }
        }
    }
}

#[derive(Clone, Serialize, Deserialize)]
struct Film {
    /// 相对根的路径，`/` 分隔。
    rel: String,
    title: String,
    year: Option<i32>,
    meta: Scrape,
}

#[derive(Clone, Serialize, Deserialize)]
struct Show {
    rel: String,
    title: String,
    year: Option<i32>,
    seasons: Vec<Season>,
    meta: Scrape,
}

#[derive(Clone, Serialize, Deserialize)]
struct Season {
    number: i32,
    episodes: Vec<Episode>,
}

#[derive(Clone, Serialize, Deserialize)]
struct Episode {
    /// 相对根的路径。
    rel: String,
    number: i32,
    title: String,
    meta: Scrape,
}

/// 同目录刮削出来的信息（Kodi / Emby / Jellyfin 的 `<视频名>.nfo`、`tvshow.nfo`
/// 以及海报图片）。核心不联网，只认磁盘上真实存在的文件。
#[derive(Default, Clone, Serialize, Deserialize)]
struct Scrape {
    title: Option<String>,
    original_title: Option<String>,
    overview: Option<String>,
    rating: Option<f64>,
    year: Option<i32>,
    runtime_seconds: Option<u64>,
    people: Vec<Person>,
    genres: Vec<String>,
    /// 下面三个都是相对根目录的路径；多根时由 `Index::prefix` 统一加前缀。
    poster: Option<String>,
    fanart: Option<String>,
    logo: Option<String>,
    tmdb_id: Option<String>,
    imdb_id: Option<String>,
}

/// 一条进度是否算「看完了」（95% 以上）。
/// 放在 impl 外面，调用方可以先读一次进度文件，再批量判断。
fn finished_entry(progress: &ProgressFile, rel: &str) -> bool {
    match progress.items.get(&format!("f/{}", encode_id(rel))) {
        Some(entry) if entry.duration > 0 => {
            entry.position as f64 / entry.duration as f64 >= 0.95
        }
        _ => false,
    }
}

fn position_in(progress: &ProgressFile, item_id: &str) -> (u64, u64) {
    let entry = progress.items.get(item_id);
    (
        entry.map(|e| e.position).unwrap_or(0),
        entry.map(|e| e.duration).unwrap_or(0),
    )
}

impl LocalSource {
    pub fn new(id: String, name: String, root: String, data_dir: String) -> Self {
        Self::new_with_roots(id, name, vec![root], data_dir)
    }

    /// 多个根目录合成同一个源。空字符串和重复项直接丢掉；
    /// 全空时留一个空路径，`login()` 会报「找不到这个路径」。
    pub fn new_with_roots(id: String, name: String, roots: Vec<String>, data_dir: String) -> Self {
        Self::new_with_flavor(id, name, roots, data_dir, LocalFlavor::Local)
    }

    /// STRM 库：目录里每个 `.strm`（以及普通视频）都是一条媒体。
    pub fn new_strm(id: String, name: String, roots: Vec<String>, data_dir: String) -> Self {
        Self::new_with_flavor(id, name, roots, data_dir, LocalFlavor::Strm)
    }

    fn new_with_flavor(
        id: String,
        name: String,
        roots: Vec<String>,
        data_dir: String,
        flavor: LocalFlavor,
    ) -> Self {
        let data_dir = if data_dir.trim().is_empty() {
            None
        } else {
            Some(PathBuf::from(data_dir))
        };

        let mut cleaned: Vec<PathBuf> = Vec::new();
        for raw in roots {
            let text = raw.trim();
            if text.is_empty() {
                continue;
            }
            let path = PathBuf::from(text);
            if !cleaned.contains(&path) {
                cleaned.push(path);
            }
        }
        if cleaned.is_empty() {
            cleaned.push(PathBuf::new());
        }

        let multi = cleaned.len() > 1;
        let roots = cleaned
            .into_iter()
            .map(|path| RootDir {
                prefix: if multi {
                    root_prefix(&path)
                } else {
                    String::new()
                },
                path,
            })
            .collect();

        // 这里不扫盘：接进 hub 时会调用 login()，那时再扫。
        // 以前 new 扫一遍、login 又扫一遍，网络挂载（SMB/NFS）的连接时间直接翻倍。
        Self {
            id,
            name,
            flavor,
            roots,
            data_dir,
            index: Index::default(),
            progress_gate: std::sync::Mutex::new(()),
        }
    }

    // —— 条目查找 ——

    fn film_by_id(&self, id: &str) -> Option<&Film> {
        let rel = id.strip_prefix("f/")?;
        let rel = &decode_id(rel);
        self.index.films.iter().find(|f| &f.rel == rel)
    }

    fn show_by_id(&self, id: &str) -> Option<&Show> {
        if id.contains('@') {
            return None;
        }
        let rel = id.strip_prefix("d/")?;
        let rel = &decode_id(rel);
        self.index.shows.iter().find(|s| &s.rel == rel)
    }

    /// 季 id 形如 `d/<剧路径>@<季号>`。
    fn season_by_id(&self, id: &str) -> Option<(&Show, &Season)> {
        let body = id.strip_prefix("d/")?;
        let (show_rel, number) = body.rsplit_once('@')?;
        let show_rel = decode_id(show_rel);
        let number: i32 = number.parse().ok()?;
        let show = self.index.shows.iter().find(|s| s.rel == show_rel)?;
        let season = show.seasons.iter().find(|s| s.number == number)?;
        Some((show, season))
    }

    fn episode_by_id(&self, id: &str) -> Option<(&Show, &Season, &Episode)> {
        let rel = decode_id(id.strip_prefix("f/")?);
        for show in &self.index.shows {
            for season in &show.seasons {
                for episode in &season.episodes {
                    if episode.rel == rel {
                        return Some((show, season, episode));
                    }
                }
            }
        }
        None
    }

    /// 详情页 / 续播要播的那一集：第一集没看完的；全看完了就第一集。
    fn next_episode<'a>(&self, show: &'a Show) -> Option<&'a Episode> {
        // 进度文件只读一次：以前每集各读一遍，100 集就要解析 100 次 JSON。
        let progress = self.load_progress();
        let all = show.seasons.iter().flat_map(|s| s.episodes.iter());
        let mut first = None;
        for episode in all {
            if first.is_none() {
                first = Some(episode);
            }
            if !finished_entry(&progress, &episode.rel) {
                return Some(episode);
            }
        }
        first
    }

    fn is_finished(&self, rel: &str) -> bool {
        finished_entry(&self.load_progress(), rel)
    }

    // —— 进度 ——

    fn progress_file(&self) -> Option<PathBuf> {
        // 文件名不能叫 local-progress.json：两端「直接打开原盘」的续播点
        // 用的是那个名字（结构也不一样），放同一个文件会互相覆盖。
        // 也不能所有本地源共用一个文件：多个目录源的条目 id 都是 f/… / d/…，
        // 共用会读到对方的进度。按源 id 分文件，id 里的非法字符换成下划线。
        self.data_dir.as_ref().map(|dir| {
            dir.join(format!(
                "local-library-progress-{}.json",
                safe_file_stem(&self.id)
            ))
        })
    }

    fn load_progress(&self) -> ProgressFile {
        let Some(path) = self.progress_file() else {
            return ProgressFile::default();
        };

        if let Ok(bytes) = fs::read(&path) {
            return serde_json::from_slice(&bytes).unwrap_or_default();
        }

        // 升级兼容：旧版本所有本地源共用 local-library-progress.json。
        // 新文件还没写出来时先读一次旧的，别让升级把进度清空。
        let legacy = path.with_file_name("local-library-progress.json");
        fs::read(legacy)
            .ok()
            .and_then(|bytes| serde_json::from_slice(&bytes).ok())
            .unwrap_or_default()
    }

    fn save_progress(&self, progress: &ProgressFile) {
        let Some(path) = self.progress_file() else {
            return;
        };
        if let Some(parent) = path.parent() {
            let _ = fs::create_dir_all(parent);
        }
        let Ok(text) = serde_json::to_vec_pretty(progress) else {
            return;
        };
        // 先写临时文件再换名：中途断电不会留下半个 JSON。
        let tmp = path.with_extension("json.tmp");
        if fs::write(&tmp, text).is_ok() {
            let _ = fs::rename(&tmp, &path);
        }
    }

    // —— 索引缓存 ——

    /// 这次登录要不要读写索引缓存。
    ///
    /// 两种情况不缓存：
    /// - **根里有单个文件**：它的刮削信息来自同目录的 NFO / 海报（`meta_for_video`），
    ///   只签这个文件覆盖不到，缓存会一直返回旧标题。单文件根的扫描本身很便宜，
    ///   每次重扫即可。
    /// - **数据目录就是某个根**：缓存文件会落在被扫描的目录里，签名永远对不上，
    ///   白走一遍签名还永远不命中。
    fn cache_enabled(&self) -> bool {
        self.data_dir.as_ref().is_some_and(|dir| {
            !self
                .roots
                .iter()
                .any(|root| root.path.is_file() || &root.path == dir)
        })
    }

    /// 扫描结果放这里。和进度文件分开：进度是用户的，索引可以随时重建。
    fn index_cache_file(&self) -> Option<PathBuf> {
        self.data_dir.as_ref().map(|dir| {
            dir.join(format!(
                "local-library-index-{}.json",
                safe_file_stem(&self.id)
            ))
        })
    }

    fn index_cache_version(&self) -> String {
        let flavor = match self.flavor {
            LocalFlavor::Local => "local",
            LocalFlavor::Strm => "strm",
        };
        format!("{INDEX_CACHE_FORMAT}-{flavor}-{}", env!("CARGO_PKG_VERSION"))
    }

    /// 根集合、前缀、内容签名都对得上才复用上次的索引。
    fn load_index_cache(&self, roots: &[(&RootDir, u64)]) -> Option<Index> {
        let path = self.index_cache_file()?;
        let bytes = fs::read(&path).ok()?;
        let cached: CachedIndex = serde_json::from_slice(&bytes).ok()?;
        if cached.version != self.index_cache_version() || cached.roots.len() != roots.len() {
            return None;
        }
        for (root, signature) in roots {
            let path = root.path.to_string_lossy();
            let hit = cached.roots.iter().any(|entry| {
                entry.path == path && entry.prefix == root.prefix && entry.signature == *signature
            });
            if !hit {
                return None;
            }
        }
        Some(cached.index)
    }

    fn save_index_cache(&self, roots: &[(&RootDir, u64)], index: &Index) {
        let Some(path) = self.index_cache_file() else {
            return;
        };
        if let Some(parent) = path.parent() {
            let _ = fs::create_dir_all(parent);
        }
        let cached = CachedIndex {
            version: self.index_cache_version(),
            roots: roots
                .iter()
                .map(|(root, signature)| CachedRoot {
                    path: root.path.to_string_lossy().into_owned(),
                    prefix: root.prefix.clone(),
                    signature: *signature,
                })
                .collect(),
            index: index.clone(),
        };
        let Ok(text) = serde_json::to_vec(&cached) else {
            return;
        };
        let tmp = path.with_extension("json.tmp");
        if fs::write(&tmp, text).is_ok() {
            let _ = fs::rename(&tmp, &path);
        }
    }

    /// 把所有可用根扫一遍，多根时给每个根加前缀再合并。
    fn scan_roots(&self, roots: &[(&RootDir, u64)]) -> Index {
        let mut merged = Index::default();
        for (root, _) in roots {
            let mut one = scan(&root.path, self.flavor);
            if !root.prefix.is_empty() {
                one.prefix(&root.prefix);
            }
            merged.films.extend(one.films);
            merged.shows.extend(one.shows);
        }
        merged
    }

    /// 加 / 删目录后修正进度里的 rel 前缀：多根补前缀，回到单根剥前缀。
    /// 对不上盘的条目清掉，避免「继续观看 / 记录」留下点不开的死卡片。
    fn migrate_progress_prefixes(&self) {
        if self.roots.is_empty() {
            return;
        }
        let _guard = self
            .progress_gate
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let mut progress = self.load_progress();
        if progress.items.is_empty() {
            return;
        }

        let changed = if self.roots.len() > 1 {
            self.migrate_to_multi(&mut progress)
        } else {
            self.migrate_to_single(&mut progress)
        };
        if changed {
            self.save_progress(&progress);
        }
    }

    /// 某个根这次真的扫到了东西。只是挂载点还在、共享掉线时目录是空的，
    /// 这时不能把旧进度当死记录删掉。
    fn root_has_content(&self, prefix: &str) -> bool {
        self.index.films.iter().any(|film| film.rel.starts_with(prefix))
            || self.index.shows.iter().any(|show| show.rel.starts_with(prefix))
    }

    /// 单根 → 多根：旧 rel 没有前缀，补上它实际所在根的前缀。
    fn migrate_to_multi(&self, progress: &mut ProgressFile) -> bool {
        let prefixed = |rel: &str| {
            self.roots
                .iter()
                .any(|root| !root.prefix.is_empty() && rel.starts_with(&root.prefix))
        };
        let keys: Vec<String> = progress.items.keys().cloned().collect();
        let mut changed = false;

        for key in keys {
            let Some((kind, rest)) = key.split_once('/') else {
                continue;
            };
            let (rel, season) = match kind {
                "f" => (rest, None),
                "d" => match rest.rsplit_once('@') {
                    Some((rel, season)) => (rel, Some(season)),
                    None => (rest, None),
                },
                _ => continue,
            };
            if prefixed(rel) {
                continue;
            }

            let decoded = decode_id(rel);
            let found = self.roots.iter().find(|root| {
                if root.path.is_file() {
                    // 文件根只能认它自己那一个 rel，否则任何 f/ 都会命中它；
                    // 它下面也不可能有剧目录。
                    return kind == "f" && decoded == file_name(&root.path);
                }
                let path = root.path.join(&decoded);
                if kind == "f" {
                    // 原盘目录的 rel 是目录（根本身是盘时为空），不能只看文件。
                    path.is_file() || is_disc_path(&path)
                } else {
                    path.is_dir()
                }
            });
            // 老配置的 base 就是 roots[0]；它没扫到内容（没挂上 / 共享掉线）时
            // 不要清进度，等它回来还能用。
            let root = found.or_else(|| {
                self.roots
                    .first()
                    .filter(|root| !self.root_has_content(&root.prefix))
            });
            let Some(root) = root else {
                progress.items.remove(&key);
                changed = true;
                continue;
            };

            let Some(mut entry) = progress.items.remove(&key) else {
                continue;
            };
            // 集 / 季的父 id 和海报跟视频在同一个根，直接补同一个前缀。
            if let Some(parent) = entry.parent.as_mut() {
                if let Some((parent_rel, parent_season)) =
                    parent.strip_prefix("d/").and_then(|p| p.rsplit_once('@'))
                {
                    if !prefixed(parent_rel) {
                        *parent = format!("d/{}{parent_rel}@{parent_season}", root.prefix);
                    }
                }
            }
            if let Some(poster) = entry.poster.as_mut() {
                if let Some(poster_rel) = poster.strip_prefix("img/") {
                    if !prefixed(poster_rel) {
                        *poster = format!("img/{}{poster_rel}", root.prefix);
                    }
                }
            }

            let mut new_key = format!("{kind}/{}{rel}", root.prefix);
            if let Some(season) = season {
                new_key.push('@');
                new_key.push_str(season);
            }
            progress.items.insert(new_key, entry);
            changed = true;
        }

        changed
    }

    /// 多根 → 单根：剥掉这个根以前的前缀；被删掉的根留下的条目清掉。
    fn migrate_to_single(&self, progress: &mut ProgressFile) -> bool {
        let prefix = root_prefix(&self.roots[0].path);
        let keys: Vec<String> = progress.items.keys().cloned().collect();
        let mut changed = false;

        for key in keys {
            let Some((kind, rest)) = key.split_once('/') else {
                continue;
            };
            let (rel, season) = match kind {
                "f" => (rest, None),
                "d" => match rest.rsplit_once('@') {
                    Some((rel, season)) => (rel, Some(season)),
                    None => (rest, None),
                },
                _ => continue,
            };
            let new_rel = if let Some(stripped) = rel.strip_prefix(prefix.as_str()) {
                stripped.to_string()
            } else if looks_like_root_prefix(rel) {
                // 这条属于已经被删掉的目录，单根状态下永远打不开。
                progress.items.remove(&key);
                changed = true;
                continue;
            } else {
                // 已经是单根键。
                continue;
            };

            let Some(mut entry) = progress.items.remove(&key) else {
                continue;
            };
            if let Some(mut parent) = entry.parent.take() {
                if let Some((parent_rel, parent_season)) =
                    parent.strip_prefix("d/").and_then(|p| p.rsplit_once('@'))
                {
                    if let Some(stripped) = parent_rel.strip_prefix(prefix.as_str()) {
                        parent = format!("d/{stripped}@{parent_season}");
                    } else if looks_like_root_prefix(parent_rel) {
                        parent.clear();
                    }
                }
                if !parent.is_empty() {
                    entry.parent = Some(parent);
                }
            }
            if let Some(mut poster) = entry.poster.take() {
                if let Some(poster_rel) = poster.strip_prefix("img/") {
                    if let Some(stripped) = poster_rel.strip_prefix(prefix.as_str()) {
                        poster = format!("img/{stripped}");
                    } else if looks_like_root_prefix(poster_rel) {
                        poster.clear();
                    }
                }
                if !poster.is_empty() {
                    entry.poster = Some(poster);
                }
            }

            let mut new_key = format!("{kind}/{new_rel}");
            if let Some(season) = season {
                new_key.push('@');
                new_key.push_str(season);
            }
            progress.items.insert(new_key, entry);
            changed = true;
        }

        changed
    }

    fn position_of(&self, item_id: &str) -> (u64, u64) {
        position_in(&self.load_progress(), item_id)
    }

    /// 写一条进度；`meta` 带上标题、所属剧等，`records()` 直接用。
    fn put_progress(&self, item_id: &str, position: u64, duration: u64) {
        // 同一进程里两个上报并发时，读-改-写会丢掉后写的那一条。
        let _guard = self
            .progress_gate
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let mut progress = self.load_progress();
        self.write_progress(&mut progress, item_id, position, duration);
        self.save_progress(&progress);
    }

    /// 在已加载的进度表上改一条（调用方负责 `progress_gate` 与落盘）。
    /// `put_progress` 与 `set_watched` 的整剧批量写共用，语义保持一致。
    fn write_progress(
        &self,
        progress: &mut ProgressFile,
        item_id: &str,
        position: u64,
        duration: u64,
    ) {
        let meta = self.meta_of(item_id);
        let at = now();
        let entry = progress.items.entry(item_id.to_string()).or_default();
        entry.position = position;
        entry.duration = duration.max(entry.duration);
        entry.at = at;
        if let Some(meta) = meta {
            entry.title = meta.title;
            entry.series = meta.series;
            entry.parent = meta.parent;
            entry.season = meta.season;
            entry.episode = meta.episode;
            entry.poster = meta.poster;
        }
    }

    /// 条目的展示信息（进度表里冗余一份，读记录时不用再扫盘）。
    fn meta_of(&self, item_id: &str) -> Option<Meta> {
        if let Some(film) = self.film_by_id(item_id) {
            return Some(Meta {
                title: Some(film.title.clone()),
                series: None,
                parent: None,
                season: None,
                episode: None,
                poster: film.meta.poster.as_deref().map(qualify_img),
            });
        }

        if let Some((show, season, episode)) = self.episode_by_id(item_id) {
            let parent = Some(format!(
                "d/{}@{}",
                encode_id(&show.rel),
                season.number
            ));
            return Some(Meta {
                title: Some(format!("第 {} 集 · {}", episode.number, episode.title)),
                series: Some(show.title.clone()),
                parent,
                season: Some(season.number),
                episode: Some(episode.number),
                poster: episode
                    .meta
                    .poster
                    .clone()
                    .or_else(|| show.meta.poster.clone())
                    .as_deref()
                    .map(qualify_img),
            });
        }

        None
    }

    // —— 展示用的转换 ——

    /// rel → 绝对路径。多根时 rel 带 `r<hash>/` 前缀；单根直接相对根目录。
    fn path_of(&self, rel: &str) -> PathBuf {
        let (root, rest) = self.root_of(rel);
        if !root.path.is_file() {
            // 原盘目录当条目时 rel 可能就是空的（根本身就是一张盘）。
            return if rest.is_empty() {
                root.path.clone()
            } else {
                root.path.join(rest)
            };
        }
        // 根目录本身就是一个视频 / ISO：只有它自己的 rel 指向这个文件，
        // 海报、背景图这些同目录资源要相对它的父目录。
        if rest == file_name(&root.path) {
            root.path.clone()
        } else {
            root.path
                .parent()
                .map(|dir| dir.join(rest))
                .unwrap_or_else(|| root.path.clone())
        }
    }

    /// 找出 rel 属于哪个根，以及去掉前缀后的相对路径。
    fn root_of<'a>(&'a self, rel: &'a str) -> (&'a RootDir, &'a str) {
        for root in &self.roots {
            if root.prefix.is_empty() {
                continue;
            }
            if let Some(rest) = rel.strip_prefix(root.prefix.as_str()) {
                return (root, rest);
            }
        }
        // 单根（无前缀），或前缀对不上时退回第一个根。
        (&self.roots[0], rel)
    }

    /// 剧的封面：剧目录的海报优先，其次第一集同目录的图。
    fn show_poster(show: &Show) -> Option<String> {
        show.meta.poster.clone().or_else(|| {
            show.seasons
                .iter()
                .flat_map(|season| season.episodes.iter())
                .find_map(|episode| episode.meta.poster.clone())
        })
    }

    fn film_item(&self, film: &Film) -> MediaItem {
        let id = format!("f/{}", encode_id(&film.rel));
        // 一次读进度：以前 position_of + load_progress 各读一次文件。
        let progress = self.load_progress();
        let (position, duration) = position_in(&progress, &id);
        let last_played = progress.items.get(&id).map(|e| e.at);
        let runtime = if duration > 0 { Some(duration) } else { None };

        MediaItem {
            id,
            title: film.title.clone(),
            kind: MediaKind::Movie,
            source_id: self.id.clone(),
            tmdb_id: film.meta.tmdb_id.clone(),
            imdb_id: film.meta.imdb_id.clone(),
            poster_path: film.meta.poster.as_deref().map(qualify_img),
            parent_id: None,
            parent_title: None,
            year: film.year,
            runtime_seconds: runtime,
            progress: if duration == 0 {
                0.0
            } else {
                (position as f64 / duration as f64).clamp(0.0, 1.0)
            },
            is_favorite: false,
            // 看完 → Some(true)，否则 None（不发 Some(false)）；进度已读过，不再加 IO。
            is_watched: finished_entry(&progress, &film.rel).then_some(true),
            overview: film.meta.overview.clone(),
            resolution: resolution_label(&film.rel),
            last_played,
            season_number: None,
            episode_number: None,
            episode_count: None,
            local_episode_count: None,
            season_count: None,
            rating: film.meta.rating,
            release_date: film.year.map(|y| format!("{y}-01-01")),
            status: None,
            backdrop_path: film.meta.fanart.as_deref().map(qualify_img),
            group_key: None,
            single_child_id: None,
            sources: Vec::new(),
        }
    }

    fn show_item(&self, show: &Show) -> MediaItem {
        let episodes: Vec<&Episode> = show
            .seasons
            .iter()
            .flat_map(|s| s.episodes.iter())
            .collect();

        // 整部剧只读一次进度：以前每集判断一次「看完」，100 集读 100 次文件。
        let progress = self.load_progress();
        let watched = episodes
            .iter()
            .filter(|e| finished_entry(&progress, &e.rel))
            .count();
        let progress_ratio = if episodes.is_empty() {
            0.0
        } else {
            watched as f64 / episodes.len() as f64
        };

        let last_played = progress
            .items
            .values()
            .filter(|e| e.series.as_deref() == Some(show.title.as_str()))
            .map(|e| e.at)
            .max();

        MediaItem {
            id: format!("d/{}", encode_id(&show.rel)),
            title: show.title.clone(),
            kind: MediaKind::Series,
            source_id: self.id.clone(),
            tmdb_id: show.meta.tmdb_id.clone(),
            imdb_id: show.meta.imdb_id.clone(),
            poster_path: Self::show_poster(show).as_deref().map(qualify_img),
            parent_id: None,
            parent_title: None,
            year: show.year,
            runtime_seconds: None,
            progress: progress_ratio,
            is_favorite: false,
            // 整部剧看完（每集 ≥95%）且至少有一集才标已看；复用上面的计数。
            is_watched: (!episodes.is_empty() && watched == episodes.len()).then_some(true),
            overview: show.meta.overview.clone(),
            resolution: None,
            last_played,
            season_number: None,
            episode_number: None,
            episode_count: Some(episodes.len() as i32),
            local_episode_count: Some(episodes.len() as i32),
            season_count: Some(show.seasons.len() as i32),
            rating: show.meta.rating,
            release_date: show.year.map(|y| format!("{y}-01-01")),
            status: None,
            backdrop_path: show.meta.fanart.as_deref().map(qualify_img),
            group_key: None,
            single_child_id: (show.seasons.len() == 1)
                .then(|| format!("d/{}@{}", encode_id(&show.rel), show.seasons[0].number)),
            sources: Vec::new(),
        }
    }

    fn season_item(&self, show: &Show, season: &Season) -> MediaItem {
        // 一季只读一次进度。
        let progress = self.load_progress();
        let watched = season
            .episodes
            .iter()
            .filter(|e| finished_entry(&progress, &e.rel))
            .count();
        MediaItem {
            id: format!("d/{}@{}", encode_id(&show.rel), season.number),
            title: format!("第 {} 季", season.number),
            kind: MediaKind::Season,
            source_id: self.id.clone(),
            poster_path: Self::show_poster(show).as_deref().map(qualify_img),
            parent_id: Some(format!("d/{}", encode_id(&show.rel))),
            parent_title: Some(show.title.clone()),
            year: show.year,
            runtime_seconds: None,
            progress: if season.episodes.is_empty() {
                0.0
            } else {
                watched as f64 / season.episodes.len() as f64
            },
            is_favorite: false,
            // 整季看完才标已看，口径与剧集一致；复用上面的计数。
            is_watched: (!season.episodes.is_empty() && watched == season.episodes.len())
                .then_some(true),
            overview: None,
            resolution: None,
            last_played: None,
            season_number: Some(season.number),
            episode_number: None,
            tmdb_id: show.meta.tmdb_id.clone(),
            imdb_id: show.meta.imdb_id.clone(),
            episode_count: Some(season.episodes.len() as i32),
            local_episode_count: Some(season.episodes.len() as i32),
            season_count: None,
            rating: None,
            release_date: None,
            status: None,
            backdrop_path: None,
            group_key: None,
            single_child_id: None,
            sources: Vec::new(),
        }
    }

    fn episode_item(&self, show: &Show, season: &Season, episode: &Episode) -> MediaItem {
        let id = format!("f/{}", encode_id(&episode.rel));
        let progress = self.load_progress();
        let (position, duration) = position_in(&progress, &id);
        let last_played = progress.items.get(&id).map(|e| e.at);

        MediaItem {
            id,
            title: episode.title.clone(),
            kind: MediaKind::Episode,
            source_id: self.id.clone(),
            poster_path: episode
                .meta
                .poster
                .clone()
                .or_else(|| show.meta.poster.clone())
                .as_deref()
                .map(qualify_img),
            parent_id: Some(format!("d/{}@{}", encode_id(&show.rel), season.number)),
            parent_title: Some(show.title.clone()),
            year: show.year,
            runtime_seconds: (duration > 0).then_some(duration),
            progress: if duration == 0 {
                0.0
            } else {
                (position as f64 / duration as f64).clamp(0.0, 1.0)
            },
            is_favorite: false,
            // 单集与电影同口径：看完 → Some(true)，否则 None。
            is_watched: finished_entry(&progress, &episode.rel).then_some(true),
            overview: episode
                .meta
                .overview
                .clone()
                .or_else(|| show.meta.overview.clone()),
            resolution: resolution_label(&episode.rel),
            last_played,
            season_number: Some(season.number),
            tmdb_id: show.meta.tmdb_id.clone(),
            imdb_id: show.meta.imdb_id.clone(),
            episode_number: Some(episode.number),
            episode_count: Some(season.episodes.len() as i32),
            local_episode_count: Some(season.episodes.len() as i32),
            season_count: Some(show.seasons.len() as i32),
            rating: episode.meta.rating.or(show.meta.rating),
            release_date: episode
                .meta
                .year
                .map(|y| format!("{y}-01-01"))
                .or_else(|| show.year.map(|y| format!("{y}-01-01"))),
            status: None,
            backdrop_path: episode
                .meta
                .fanart
                .clone()
                .or_else(|| show.meta.fanart.clone())
                .as_deref()
                .map(qualify_img),
            group_key: None,
            single_child_id: None,
            sources: Vec::new(),
        }
    }

    /// 手动刮削：电影 + 剧 + 单集，带绝对路径，核心直接读 sidecar。
    fn scrape_inputs(&self) -> Vec<crate::scrape::ScrapeInput> {
        let mut out = Vec::new();
        for film in &self.index.films {
            out.push(crate::scrape::ScrapeInput {
                source_id: self.id.clone(),
                item_id: format!("f/{}", encode_id(&film.rel)),
                name: film.title.clone(),
                local_path: Some(self.path_of(&film.rel).to_string_lossy().into_owned()),
                thumb_url: None,
                kind: Some("movie".into()),
            });
        }
        for show in &self.index.shows {
            out.push(crate::scrape::ScrapeInput {
                source_id: self.id.clone(),
                item_id: format!("d/{}", encode_id(&show.rel)),
                name: show.title.clone(),
                local_path: Some(self.path_of(&show.rel).to_string_lossy().into_owned()),
                thumb_url: None,
                kind: Some("tv".into()),
            });
            for season in &show.seasons {
                for episode in &season.episodes {
                    out.push(crate::scrape::ScrapeInput {
                        source_id: self.id.clone(),
                        item_id: format!("f/{}", encode_id(&episode.rel)),
                        name: format!("{} S{:02}E{:02}", show.title, season.number, episode.number),
                        local_path: Some(self.path_of(&episode.rel).to_string_lossy().into_owned()),
                        thumb_url: None,
                        kind: Some("tv".into()),
                    });
                }
            }
        }
        // 不在源层截断：批次大小由 scrape::run_source 的 limit 控制，
        // 否则大库永远只暴露前 200 条，界面拿不到真实总数。
        out
    }

    /// 播放地址。本地源不用 HTTP，直接给绝对路径，mpv 能开。
    fn play_episode(&self, show: &Show, episode: &Episode) -> Result<PlaySource> {
        self.play_file(&episode.rel, Some(show), Some(episode))
    }

    fn play_file(
        &self,
        rel: &str,
        show: Option<&Show>,
        episode: Option<&Episode>,
    ) -> Result<PlaySource> {
        let path = self.path_of(rel);
        let disc = is_disc_path(&path);
        if !path.is_file() && !disc {
            return Err(MediaError::Other(format!("文件不存在：{}", path.display())));
        }

        let id = format!("f/{}", encode_id(rel));
        let (position, duration) = self.position_of(&id);
        let title = match (show, episode) {
            (Some(show), Some(episode)) => format!("{} · 第 {} 集", show.title, episode.number),
            _ => self
                .film_by_id(&id)
                .map(|film| film.title.clone())
                .unwrap_or_else(|| clean_title(&file_stem(&path))),
        };
        let poster = episode
            .and_then(|item| item.meta.poster.as_deref())
            .or_else(|| show.and_then(|item| item.meta.poster.as_deref()))
            .or_else(|| self.film_by_id(&id).and_then(|film| film.meta.poster.as_deref()))
            .map(qualify_img);

        // STRM：文件本身不是媒体，播放时才读内容解析真实地址。
        if self.flavor == LocalFlavor::Strm && crate::strm::is_strm(&path) {
            let (url, headers, disc) = self.resolve_strm(rel, &path)?;
            return Ok(PlaySource {
                item_id: id,
                title,
                url,
                headers,
                is_direct: true,
                disc,
                media_guid: String::new(),
                video_guid: None,
                audio_guid: None,
                subtitle_guid: None,
                position_seconds: position,
                duration_seconds: duration,
                overview: None,
                poster_path: poster,
                resolution: resolution_label(rel),
                color_range: None,
                dolby_vision: false,
                // STRM 里没有 DV 元数据。
                dv_profile: None,
                video_codec: None,
                audio_codec: None,
                audio_streams: Vec::new(),
                subtitle_streams: Vec::new(),
                proxy: String::new(),
                audio_url: String::new(),
                decryption_key: String::new(),
            });
        }

        Ok(PlaySource {
            item_id: id,
            title,
            url: path.to_string_lossy().into_owned(),
            headers: Vec::new(),
            is_direct: true,
            disc,
            media_guid: String::new(),
            video_guid: None,
            audio_guid: None,
            subtitle_guid: None,
            position_seconds: position,
            duration_seconds: duration,
            overview: None,
            poster_path: poster,
            resolution: resolution_label(rel),
            color_range: None,
            dolby_vision: false,
            // 本地 DV 由播放端起播前的 DolbyVisionProbe 探（dvcC / dvvC），
            // 核心不读码流。
            dv_profile: None,
            video_codec: None,
            audio_codec: None,
            audio_streams: Vec::new(),
            subtitle_streams: Vec::new(),
            proxy: String::new(),
            audio_url: String::new(),
            decryption_key: String::new(),
        })
    }

    /// 读 `.strm` 并解析成播放器能直接用的 URL / 本地路径。
    fn resolve_strm(
        &self,
        rel: &str,
        path: &Path,
    ) -> Result<(String, Vec<crate::models::HttpHeader>, bool)> {
        let size = fs::metadata(path).map(|meta| meta.len()).unwrap_or(0);
        if size == 0 || size > crate::strm::MAX_STRM_BYTES as u64 {
            return Err(MediaError::Other(format!(
                "strm 文件为空或过大：{}",
                path.display()
            )));
        }
        let bytes = fs::read(path)
            .map_err(|error| MediaError::Other(format!("读不了 strm：{error}")))?;
        let target = crate::strm::parse(&bytes).map_err(|error| {
            MediaError::Other(format!("{}：{error}", path.display()))
        })?;
        match target.kind {
            crate::strm::TargetKind::Url => {
                for warning in &target.warnings {
                    eprintln!("strm「{rel}」：{warning}");
                }
                Ok((target.target, target.headers, false))
            }
            crate::strm::TargetKind::LocalPath => {
                let base = path.parent().unwrap_or_else(|| Path::new(""));
                let full = crate::strm::resolve_local(base, &target.target).map_err(|error| {
                    MediaError::Other(format!("{}：{error}", path.display()))
                })?;
                let disc = is_disc_path(&full);
                if !full.is_file() && !disc {
                    return Err(MediaError::Other(format!(
                        "strm 指向的文件不存在：{}",
                        full.display()
                    )));
                }
                Ok((full.to_string_lossy().into_owned(), target.headers, disc))
            }
            crate::strm::TargetKind::Pickcode => Err(MediaError::Other(
                "strm 指向 115 pickcode：请改用 AList/OpenList 的 302 链接，或先连接 115 网盘".into(),
            )),
        }
    }
}

impl MediaSource for LocalSource {
    fn kind(&self) -> &'static str {
        match self.flavor {
            LocalFlavor::Local => "local",
            LocalFlavor::Strm => "strm",
        }
    }

    fn name(&self) -> &str {
        &self.name
    }

    /// 具体实现写在 `impl LocalSource` 里；这里必须显式转发，否则
    /// `Box<dyn MediaSource>` 会落到 trait 的默认空实现，STRM 刮削永远
    /// 报「没有可刮削的条目」。
    fn scrape_inputs(&self) -> Vec<crate::scrape::ScrapeInput> {
        LocalSource::scrape_inputs(self)
    }

    fn login(&mut self) -> Result<()> {
        let mut missing: Vec<String> = Vec::new();
        // 每个可用根带一个内容签名：签名没变就说明上次的索引还能用。
        // 不缓存的源（单文件根 / 数据目录就是根）连签名都不算，别白走一遍。
        let cache_enabled = self.cache_enabled();
        let mut available: Vec<(&RootDir, u64)> = Vec::new();
        for root in &self.roots {
            if !root.path.exists() {
                missing.push(root.path.display().to_string());
                continue;
            }
            let signature = if cache_enabled {
                // 数据目录写在根里面时（测试 / 便携用法），它自己的读写不能算进签名，
                // 否则写一次缓存就让下次登录失效。
                let ignore = self
                    .data_dir
                    .as_deref()
                    .filter(|dir| dir.starts_with(&root.path) && *dir != root.path);
                tree_signature(&root.path, ignore)
            } else {
                0
            };
            available.push((root, signature));
        }

        // 一个可用目录都没有才算失败；某个移动硬盘没插时其它目录照常能用。
        if missing.len() == self.roots.len() {
            let text = missing.join("、");
            return Err(MediaError::Other(if self.roots.len() == 1 {
                format!("找不到这个路径：{text}")
            } else {
                format!("找不到这些路径：{text}")
            }));
        }
        if !missing.is_empty() {
            eprintln!(
                "本地源「{}」有 {} 个目录暂时不可用：{}",
                self.name,
                missing.len(),
                missing.join("、")
            );
        }

        // 签名全对得上就直接复用；否则整棵重扫并写回缓存。
        let cached = if cache_enabled {
            self.load_index_cache(&available)
        } else {
            None
        };
        let from_cache = cached.is_some();
        let scanned = cached.unwrap_or_else(|| self.scan_roots(&available));

        if scanned.films.is_empty() && scanned.shows.is_empty() {
            return Err(MediaError::Other(format!(
                "这些目录里没有认得的视频文件：{}",
                self.roots
                    .iter()
                    .map(|r| r.path.display().to_string())
                    .collect::<Vec<_>>()
                    .join("、")
            )));
        }
        if !from_cache && cache_enabled {
            self.save_index_cache(&available, &scanned);
        }
        self.index = scanned;
        self.migrate_progress_prefixes();
        Ok(())
    }

    fn libraries(&self) -> Result<Vec<MediaLibrary>> {
        Ok(vec![MediaLibrary {
            id: LIBRARY_ID.to_string(),
            title: self.name.clone(),
            source_id: self.id.clone(),
            poster_path: None,
            item_count: None,
            category: "local".into(),
        }])
    }

    fn items(
        &self,
        _library_id: &str,
        page: i32,
        page_size: i32,
        query: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        let all = query.kinds.is_empty();
        let want_movie = all || query.kinds.iter().any(|k| k == "movie");
        let want_tv = all
            || query
                .kinds
                .iter()
                .any(|k| k == "tv" || k == "series" || k == "episode");

        let mut list = Vec::new();
        if want_movie {
            list.extend(self.index.films.iter().map(|f| self.film_item(f)));
        }
        if want_tv {
            list.extend(self.index.shows.iter().map(|s| self.show_item(s)));
        }

        // 默认按标题；「最近」按播放时间。其它排序值先当标题。
        match query.sort.as_deref() {
            Some("last_played") | Some("recent") => {
                list.sort_by(|a, b| b.last_played.unwrap_or(0).cmp(&a.last_played.unwrap_or(0)))
            }
            Some("year") => list.sort_by(|a, b| b.year.unwrap_or(0).cmp(&a.year.unwrap_or(0))),
            _ => list.sort_by(|a, b| a.title.cmp(&b.title)),
        }
        if query.descending && !matches!(query.sort.as_deref(), Some("last_played") | Some("recent") | Some("year")) {
            list.reverse();
        }

        let total = list.len() as i64;
        let page = page.max(1);
        let page_size = page_size.max(1);
        let start = (page as usize - 1) * page_size as usize;
        let items = list.into_iter().skip(start).take(page_size as usize).collect();

        Ok(Paged {
            items,
            total,
            page,
            page_size,
            has_more: None, next_cursor: None, meta: None,
        })
    }

    fn children(
        &self,
        parent_id: &str,
        page: i32,
        page_size: i32,
        _query: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        let mut items = Vec::new();

        if let Some(show) = self.show_by_id(parent_id) {
            if show.seasons.len() > 1 {
                items.extend(show.seasons.iter().map(|s| self.season_item(show, s)));
            } else if let Some(season) = show.seasons.first() {
                items.extend(
                    season
                        .episodes
                        .iter()
                        .map(|e| self.episode_item(show, season, e)),
                );
            }
        } else if let Some((show, season)) = self.season_by_id(parent_id) {
            items.extend(
                season
                    .episodes
                    .iter()
                    .map(|e| self.episode_item(show, season, e)),
            );
        }

        let total = items.len() as i64;
        let start = ((page.max(1) - 1) as usize) * page_size.max(1) as usize;
        let items = items
            .into_iter()
            .skip(start)
            .take(page_size.max(1) as usize)
            .collect();
        Ok(Paged {
            items,
            total,
            page,
            page_size,
            has_more: None, next_cursor: None, meta: None,
        })
    }

    fn genres(&self, _scope_id: &str) -> Result<Vec<Genre>> {
        Ok(Vec::new())
    }

    /// 演职人员来自同目录 NFO（`<actor>` / `<director>`）。
    fn people(&self, item_id: &str) -> Result<Vec<Person>> {
        if let Some(film) = self.film_by_id(item_id) {
            return Ok(film.meta.people.clone());
        }
        if let Some(show) = self.show_by_id(item_id) {
            return Ok(show.meta.people.clone());
        }
        if let Some((show, _, episode)) = self.episode_by_id(item_id) {
            return Ok(if episode.meta.people.is_empty() {
                show.meta.people.clone()
            } else {
                episode.meta.people.clone()
            });
        }
        if let Some((show, _)) = self.season_by_id(item_id) {
            return Ok(show.meta.people.clone());
        }
        Ok(Vec::new())
    }

    fn search_library(&self, library_id: &str, query: &str, page: i32, page_size: i32, _options: &ListQuery) -> Result<Paged<MediaItem>> {
        if library_id != LIBRARY_ID {
            return Err(MediaError::Other("本地库不存在".into()));
        }
        let hits = self.search(query)?;
        let total = hits.len() as i64;
        let offset = (page - 1).max(0) as usize * page_size as usize;
        let items = hits.into_iter().skip(offset).take(page_size as usize).collect();
        Ok(Paged { items, total, page, page_size, has_more: None, next_cursor: None, meta: None })
    }

    fn search(&self, query: &str) -> Result<Vec<MediaItem>> {
        let needle = query.trim().to_lowercase();
        if needle.is_empty() {
            return Ok(Vec::new());
        }

        let mut out = Vec::new();
        for film in &self.index.films {
            if film.title.to_lowercase().contains(&needle) {
                out.push(self.film_item(film));
            }
        }
        for show in &self.index.shows {
            if show.title.to_lowercase().contains(&needle) {
                out.push(self.show_item(show));
                continue;
            }
            for season in &show.seasons {
                for episode in &season.episodes {
                    if episode.title.to_lowercase().contains(&needle) {
                        out.push(self.episode_item(show, season, episode));
                    }
                }
            }
        }
        Ok(out)
    }

    fn detail(&self, item_id: &str) -> Result<MediaDetail> {
        if let Some(film) = self.film_by_id(item_id) {
            let (_, duration) = self.position_of(item_id);
            return Ok(MediaDetail {
                id: item_id.to_string(),
                title: film.title.clone(),
                kind: MediaKind::Movie,
                season_number: None,
                episode_number: None,
                original_title: film.meta.original_title.clone(),
                overview: film.meta.overview.clone(),
                poster_path: film.meta.poster.as_deref().map(qualify_img),
                backdrop_path: film.meta.fanart.as_deref().map(qualify_img),
                logo_path: film.meta.logo.as_deref().map(qualify_img),
                rating: film.meta.rating,
                release_date: film.year.map(|y| format!("{y}-01-01")),
                runtime_seconds: film
                    .meta
                    .runtime_seconds
                    .or_else(|| (duration > 0).then_some(duration)),
                season_count: None,
                local_season_count: None,
                episode_count: None,
                local_episode_count: None,
                status: None,
                resolution: resolution_label(&film.rel),
                audio_type: None,
                color_range: None,
                next_item_id: None,
                play_item_id: Some(item_id.to_string()),
                single_child_id: None,
                parent_id: None,
                is_favorite: None,
                is_watched: self.is_finished(&film.rel).then_some(true),
                tmdb_id: film.meta.tmdb_id.clone(),
                imdb_id: film.meta.imdb_id.clone(),
                genres: film.meta.genres.clone(),
                series_id: None,
                series_name: None,
                season_name: None,
            });
        }

        // 单集也是 `f/` 前缀，但不在 films 里：单独认一次。
        // 以前这里直接落到最后返回「本地源没有这个条目」，
        // 而 play_source / media_info 都认单集，三处行为不一致。
        if let Some((show, season, episode)) = self.episode_by_id(item_id) {
            let (_, duration) = self.position_of(item_id);
            return Ok(MediaDetail {
                id: item_id.to_string(),
                title: episode.title.clone(),
                kind: MediaKind::Episode,
                season_number: Some(season.number),
                episode_number: Some(episode.number),
                original_title: None,
                overview: episode
                    .meta
                    .overview
                    .clone()
                    .or_else(|| show.meta.overview.clone()),
                poster_path: episode
                    .meta
                    .poster
                    .clone()
                    .or_else(|| show.meta.poster.clone())
                    .as_deref()
                    .map(qualify_img),
                backdrop_path: episode
                    .meta
                    .fanart
                    .clone()
                    .or_else(|| show.meta.fanart.clone())
                    .as_deref()
                    .map(qualify_img),
                logo_path: show.meta.logo.as_deref().map(qualify_img),
                rating: episode.meta.rating.or(show.meta.rating),
                release_date: episode
                    .meta
                    .year
                    .map(|y| format!("{y}-01-01"))
                    .or_else(|| show.year.map(|y| format!("{y}-01-01"))),
                runtime_seconds: episode
                    .meta
                    .runtime_seconds
                    .or_else(|| (duration > 0).then_some(duration)),
                season_count: None,
                local_season_count: None,
                episode_count: Some(season.episodes.len() as i32),
                local_episode_count: Some(season.episodes.len() as i32),
                status: None,
                resolution: resolution_label(&episode.rel),
                audio_type: None,
                color_range: None,
                next_item_id: None,
                play_item_id: Some(item_id.to_string()),
                single_child_id: None,
                parent_id: Some(format!("d/{}@{}", encode_id(&show.rel), season.number)),
                is_favorite: None,
                is_watched: self.is_finished(&episode.rel).then_some(true),
                tmdb_id: episode.meta.tmdb_id.clone().or_else(|| show.meta.tmdb_id.clone()),
                imdb_id: episode.meta.imdb_id.clone().or_else(|| show.meta.imdb_id.clone()),
                // 单集 NFO 通常不写 genre，退回整剧的。
                genres: if episode.meta.genres.is_empty() {
                    show.meta.genres.clone()
                } else {
                    episode.meta.genres.clone()
                },
                series_id: None,
                series_name: None,
                season_name: None,
            });
        }

        if let Some((show, season)) = self.season_by_id(item_id) {
            // 这一季里第一集没看完的。以前用全剧的 next_episode，
            // 从第 2 季点进去，播放键可能指向第 1 季的集。
            let progress = self.load_progress();
            let play = season
                .episodes
                .iter()
                .find(|e| !finished_entry(&progress, &e.rel))
                .or_else(|| season.episodes.first())
                .map(|e| format!("f/{}", encode_id(&e.rel)));
            // 整季看完（每集 ≥95%）且至少有一集：与列表项同口径，进度只读这一次。
            let all_watched = !season.episodes.is_empty()
                && season
                    .episodes
                    .iter()
                    .all(|e| finished_entry(&progress, &e.rel));
            return Ok(MediaDetail {
                id: item_id.to_string(),
                title: format!("{} · 第 {} 季", show.title, season.number),
                kind: MediaKind::Season,
                season_number: Some(season.number),
                episode_number: None,
                original_title: None,
                overview: show.meta.overview.clone(),
                poster_path: Self::show_poster(show).as_deref().map(qualify_img),
                backdrop_path: show.meta.fanart.as_deref().map(qualify_img),
                logo_path: show.meta.logo.as_deref().map(qualify_img),
                rating: show.meta.rating,
                release_date: show.year.map(|y| format!("{y}-01-01")),
                runtime_seconds: None,
                season_count: None,
                local_season_count: None,
                episode_count: Some(season.episodes.len() as i32),
                local_episode_count: Some(season.episodes.len() as i32),
                status: None,
                resolution: None,
                audio_type: None,
                color_range: None,
                next_item_id: None,
                play_item_id: play,
                single_child_id: None,
                parent_id: Some(format!("d/{}", encode_id(&show.rel))),
                is_favorite: None,
                is_watched: all_watched.then_some(true),
                tmdb_id: show.meta.tmdb_id.clone(),
                imdb_id: show.meta.imdb_id.clone(),
                genres: show.meta.genres.clone(),
                series_id: None,
                series_name: None,
                season_name: None,
            });
        }

        if let Some(show) = self.show_by_id(item_id) {
            let episodes = show.seasons.iter().flat_map(|s| s.episodes.iter()).count();
            let play = self
                .next_episode(show)
                .map(|e| format!("f/{}", encode_id(&e.rel)));
            // 整部剧看完（每集 ≥95%）且至少有一集：与列表项同口径，进度只读一次。
            let progress = self.load_progress();
            let all_watched = show
                .seasons
                .iter()
                .flat_map(|s| s.episodes.iter())
                .all(|e| finished_entry(&progress, &e.rel));
            return Ok(MediaDetail {
                id: item_id.to_string(),
                title: show.title.clone(),
                kind: MediaKind::Series,
                season_number: None,
                episode_number: None,
                original_title: show.meta.original_title.clone(),
                overview: show.meta.overview.clone(),
                poster_path: Self::show_poster(show).as_deref().map(qualify_img),
                backdrop_path: show.meta.fanart.as_deref().map(qualify_img),
                logo_path: show.meta.logo.as_deref().map(qualify_img),
                rating: show.meta.rating,
                release_date: show.year.map(|y| format!("{y}-01-01")),
                runtime_seconds: None,
                season_count: Some(show.seasons.len() as i32),
                local_season_count: Some(show.seasons.len() as i32),
                episode_count: Some(episodes as i32),
                local_episode_count: Some(episodes as i32),
                status: None,
                resolution: None,
                audio_type: None,
                color_range: None,
                next_item_id: None,
                play_item_id: play,
                single_child_id: (show.seasons.len() == 1)
                    .then(|| format!("d/{}@{}", encode_id(&show.rel), show.seasons[0].number)),
                parent_id: None,
                is_favorite: None,
                is_watched: (episodes > 0 && all_watched).then_some(true),
                tmdb_id: show.meta.tmdb_id.clone(),
                imdb_id: show.meta.imdb_id.clone(),
                genres: show.meta.genres.clone(),
                series_id: None,
                series_name: None,
                season_name: None,
            });
        }

        Err(MediaError::Other(format!("本地源没有这个条目：{item_id}")))
    }

    fn records(&self) -> Result<Vec<PlayRecord>> {
        let progress = self.load_progress();
        let mut out: Vec<PlayRecord> = progress
            .items
            .iter()
            .map(|(id, entry)| PlayRecord {
                item_id: id.clone(),
                title: entry
                    .title
                    .clone()
                    .unwrap_or_else(|| id.clone()),
                source_id: self.id.clone(),
                series_title: entry.series.clone(),
                parent_id: entry.parent.clone(),
                // 本地源的 parent 是季 id `d/<剧>@<季号>`：截掉 `@` 后半段就是整部剧。
                series_id: entry
                    .parent
                    .as_deref()
                    .and_then(|p| p.split_once('@'))
                    .map(|(show, _)| show.to_string()),
                season_number: entry.season,
                episode_number: entry.episode,
                poster_path: entry.poster.clone(),
                backdrop_path: None,
                position_seconds: entry.position,
                duration_seconds: entry.duration,
                last_played: Some(entry.at),
            })
            .collect();

        out.sort_by(|a, b| b.last_played.unwrap_or(0).cmp(&a.last_played.unwrap_or(0)));
        Ok(out)
    }

    fn report_progress(&self, item_id: &str, position: i64, duration: i64) -> Result<()> {
        self.put_progress(item_id, position.max(0) as u64, duration.max(0) as u64);
        Ok(())
    }

    fn set_watched(&self, item_id: &str, watched: bool) -> Result<()> {
        // 剧 / 季（d/…）：标记要落到每一集的进度上——「已看」推导只看集级
        // f/… 条目，只写 d/… 自身的话标了也不亮。电影 / 单集仍写条目自身。
        let episodes: Vec<&Episode> = if let Some((_show, season)) = self.season_by_id(item_id) {
            season.episodes.iter().collect()
        } else if let Some(show) = self.show_by_id(item_id) {
            show.seasons
                .iter()
                .flat_map(|s| s.episodes.iter())
                .collect()
        } else {
            let (_, duration) = self.position_of(item_id);
            if watched {
                // 还不知道时长（没播过）就记个 1 秒，至少能进「看过」。
                self.put_progress(item_id, duration.max(1), duration.max(1));
            } else {
                self.put_progress(item_id, 0, duration.max(1));
            }
            return Ok(());
        };

        // 整剧 / 整季只读一次、写回一次进度文件；与上报共用 progress_gate。
        let _guard = self
            .progress_gate
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let mut progress = self.load_progress();
        for episode in episodes {
            let key = format!("f/{}", encode_id(&episode.rel));
            // 已知时长就保留（取消标记也不清）；没播过的记 1 秒，1/1 即 100%。
            let duration = progress.items.get(&key).map(|e| e.duration).unwrap_or(0);
            if watched {
                self.write_progress(&mut progress, &key, duration.max(1), duration.max(1));
            } else {
                self.write_progress(&mut progress, &key, 0, duration.max(1));
            }
        }
        self.save_progress(&progress);
        Ok(())
    }

    fn remove_play_record(&self, item_id: &str) -> Result<()> {
        let _guard = self
            .progress_gate
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let mut progress = self.load_progress();
        progress.items.remove(item_id);
        self.save_progress(&progress);
        Ok(())
    }

    fn play_source(&self, item_id: &str) -> Result<PlaySource> {
        if let Some(film) = self.film_by_id(item_id) {
            return self.play_file(&film.rel, None, None);
        }
        if let Some((show, season)) = self.season_by_id(item_id) {
            // 播这一季里第一集没看完的，别跳到别的季去。
            let progress = self.load_progress();
            let episode = season
                .episodes
                .iter()
                .find(|e| !finished_entry(&progress, &e.rel))
                .or_else(|| season.episodes.first())
                .ok_or_else(|| MediaError::Other("这一季里没有视频".into()))?;
            return self.play_episode(show, episode);
        }
        if let Some(show) = self.show_by_id(item_id) {
            let episode = self
                .next_episode(show)
                .ok_or_else(|| MediaError::Other("这部剧里没有视频".into()))?;
            return self.play_episode(show, episode);
        }
        if let Some((show, _season, episode)) = self.episode_by_id(item_id) {
            return self.play_episode(show, episode);
        }

        Err(MediaError::Other(format!("本地源播不了这个条目：{item_id}")))
    }

    /// 详情页「位置」：电影 / 单集给文件路径，剧 / 季给所在目录。
    /// 本地源没有服务器那套轨道信息，只回路径（界面会自己判断要不要显示媒体信息卡）。
    fn media_info(&self, item_id: &str) -> Result<MediaInfo> {
        let path = if let Some(film) = self.film_by_id(item_id) {
            self.path_of(&film.rel)
        } else if let Some((_, _, episode)) = self.episode_by_id(item_id) {
            self.path_of(&episode.rel)
        } else if let Some((_show, season)) = self.season_by_id(item_id) {
            let episode = season
                .episodes
                .first()
                .ok_or_else(|| MediaError::Other("这一季里没有视频".into()))?;
            self.path_of(&episode.rel)
        } else if let Some(show) = self.show_by_id(item_id) {
            let episode = show
                .seasons
                .iter()
                .find_map(|s| s.episodes.first())
                .ok_or_else(|| MediaError::Other("这部剧里没有视频".into()))?;
            self.path_of(&episode.rel)
        } else {
            return Err(MediaError::Other(format!("本地源不认识这个条目：{item_id}")));
        };

        // 文件信息：大小 + 添加日期（本地取创建时间；系统不支持 birthtime 时退回 mtime）。
        let metadata = std::fs::metadata(&path).ok();
        let size_bytes = metadata.as_ref().map(|m| m.len()).filter(|v| *v > 0);
        let added_at = metadata
            .as_ref()
            .and_then(|m| m.created().or_else(|_| m.modified()).ok())
            .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
            .map(|d| d.as_secs() as i64)
            .filter(|v| *v > 0);

        Ok(MediaInfo {
            path: Some(path.to_string_lossy().into_owned()),
            size_bytes,
            added_at,
            ..MediaInfo::default()
        })
    }

    fn image_source(&self, path: &str) -> Result<ImageSource> {
        let rel = decode_id(path.strip_prefix("img/").unwrap_or(path));
        let full = self.path_of(&rel);
        if !full.is_file() {
            return Err(MediaError::Other(format!("图片不存在：{}", full.display())));
        }
        Ok(ImageSource {
            url: file_url(&full),
            headers: Vec::new(),
            proxy: String::new(),
            object_id: None,
        })
    }
}

// —— 进度文件 ——

#[derive(Default, Serialize, Deserialize)]
struct ProgressFile {
    #[serde(default)]
    items: BTreeMap<String, ProgressEntry>,
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct ProgressEntry {
    position: u64,
    duration: u64,
    /// unix 秒。
    at: i64,
    #[serde(skip_serializing_if = "Option::is_none")]
    title: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    series: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    parent: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    season: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    episode: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    poster: Option<String>,
}

struct Meta {
    title: Option<String>,
    series: Option<String>,
    parent: Option<String>,
    season: Option<i32>,
    episode: Option<i32>,
    poster: Option<String>,
}

// —— 扫描 ——

/// 读一层目录，顺带拿到「是不是目录」。
///
/// 不逐个 `Path::is_dir()`：那会对每个文件发一次 stat，SMB / NFS 上一个 579 集的
/// 剧目录要几百次往返；`DirEntry::file_type()` 直接用 readdir 返回的类型。
fn read_children(dir: &Path) -> Vec<(PathBuf, bool)> {
    let Ok(entries) = fs::read_dir(dir) else {
        return Vec::new();
    };
    let mut children: Vec<(PathBuf, bool)> = entries
        .filter_map(|e| e.ok())
        .map(|e| {
            let is_dir = e.file_type().map(|t| t.is_dir()).unwrap_or(false);
            (e.path(), is_dir)
        })
        .filter(|(path, _)| !is_hidden(path))
        .collect();
    children.sort_by(|a, b| a.0.cmp(&b.0));
    children
}

/// 本地源索引缓存的格式版本。改了缓存结构或 `scan()` 的产出就 +1；
/// 核心版本也进 key，升级后会自动重扫一次。
const INDEX_CACHE_FORMAT: u32 = 1;

#[derive(Serialize, Deserialize)]
struct CachedIndex {
    version: String,
    roots: Vec<CachedRoot>,
    index: Index,
}

#[derive(Serialize, Deserialize)]
struct CachedRoot {
    path: String,
    prefix: String,
    signature: u64,
}

fn fnv1a(hash: &mut u64, bytes: &[u8]) {
    for byte in bytes {
        *hash ^= u64::from(*byte);
        *hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
}

fn hash_meta(hash: &mut u64, meta: &fs::Metadata) {
    fnv1a(hash, &meta.len().to_le_bytes());
    if let Ok(modified) = meta.modified() {
        if let Ok(since) = modified.duration_since(UNIX_EPOCH) {
            fnv1a(hash, &since.as_nanos().to_le_bytes());
        }
    }
}

/// 目录树的内容签名：只 readdir + 取元数据，不读文件内容。
///
/// 判断上次扫出来的索引还能不能用。目录里的条目列表覆盖增删改名，文件的
/// mtime + 大小覆盖同名替换。BDMV 里几千个 m2ts 不展开：盘目录自己的
/// mtime 变了就已经能看出来，而盘里换一个 m2ts 不影响标题。
///
/// `ignore` 是源自己的数据目录（缓存 / 进度写在这里），不能让写缓存
/// 把签名改掉，否则每次登录都会重扫。
///
/// 只给目录根用：单文件根的刮削信息在它旁边的 NFO / 海报里，只签这个
/// 文件覆盖不到，那种源本来就不缓存（见 `cache_enabled`）。
fn tree_signature(root: &Path, ignore: Option<&Path>) -> u64 {
    fn walk(dir: &Path, depth: usize, hash: &mut u64, ignore: Option<&Path>) {
        if depth == 0 {
            return;
        }
        let Ok(entries) = fs::read_dir(dir) else {
            return;
        };

        let mut items: Vec<(String, PathBuf, bool, Option<fs::Metadata>)> = Vec::new();
        for entry in entries.filter_map(|e| e.ok()) {
            let path = entry.path();
            if is_hidden(&path) || ignore.is_some_and(|ig| path == ig) {
                continue;
            }
            let is_dir = entry.file_type().map(|t| t.is_dir()).unwrap_or(false);
            items.push((file_name(&path), path, is_dir, entry.metadata().ok()));
        }

        // readdir 顺序不保证稳定，按名字排好再哈希。
        items.sort_by(|a, b| a.0.cmp(&b.0));
        for (name, path, is_dir, meta) in items {
            fnv1a(hash, name.as_bytes());
            fnv1a(hash, if is_dir { b"d" } else { b"f" });
            if let Some(meta) = &meta {
                hash_meta(hash, meta);
            }
            if is_dir && !name.eq_ignore_ascii_case("BDMV") {
                walk(&path, depth - 1, hash, ignore);
            }
        }
    }

    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    walk(root, 8, &mut hash, ignore);
    hash
}

fn scan(root: &Path, flavor: LocalFlavor) -> Index {
    let mut index = Index::default();

    if root.is_file() {
        if let Some(film) = film_from_file(root, root, None, flavor) {
            index.films.push(film);
        }
        return index;
    }

    // 根目录自己就是一整张盘：`<根>/BDMV`，或者用户直接把 BDMV 加进源。
    if bdmv_in(root).is_some() || is_bdmv_dir(root) {
        if let Some(film) = film_from_disc(root, root) {
            index.films.push(film);
        }
        return index;
    }

    let children = read_children(root);
    if children.is_empty() {
        return index;
    }

    // 网络挂载（SMB / NFS / WebDAV）上每次 readdir 都是一次往返，串行扫十几个
    // 剧目录能拖到几十秒。顶层目录并发扫，结果按原顺序放回去。
    for entries in scan_top_entries(root, &children, flavor) {
        for entry in entries {
            match entry {
                TopEntry::Show(show) => index.shows.push(show),
                TopEntry::Film(film) => index.films.push(film),
            }
        }
    }

    index
}

enum TopEntry {
    Show(Show),
    Film(Film),
}

/// 顶层并发扫描，最多 8 个线程（本地盘也能顺带加速）。
fn scan_top_entries(
    root: &Path,
    children: &[(PathBuf, bool)],
    flavor: LocalFlavor,
) -> Vec<Vec<TopEntry>> {
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::sync::Mutex;

    // 一个顶层项可能产出多个条目（合集里的多张原盘），所以每格是一个列表。
    let mut slots: Vec<Vec<TopEntry>> = Vec::new();
    slots.resize_with(children.len(), Vec::new);

    let workers = children.len().clamp(1, 8);
    if workers == 1 {
        for (i, (path, is_dir)) in children.iter().enumerate() {
            slots[i] = top_entries(root, path, *is_dir, flavor);
        }
        return slots;
    }

    let cursor = AtomicUsize::new(0);
    let done: Mutex<Vec<(usize, Vec<TopEntry>)>> = Mutex::new(Vec::new());

    std::thread::scope(|scope| {
        for _ in 0..workers {
            scope.spawn(|| loop {
                let i = cursor.fetch_add(1, Ordering::Relaxed);
                let Some((path, is_dir)) = children.get(i) else { break };
                let entries = top_entries(root, path, *is_dir, flavor);
                if !entries.is_empty() {
                    // 扫描没有顺序依赖，锁只保护结果列表。
                    if let Ok(mut list) = done.lock() {
                        list.push((i, entries));
                    }
                }
            });
        }
    });

    let mut collected = done.into_inner().unwrap_or_default();
    collected.sort_by_key(|(i, _)| *i);
    for (i, entries) in collected {
        slots[i] = entries;
    }
    slots
}

fn top_entries(root: &Path, path: &Path, is_dir: bool, flavor: LocalFlavor) -> Vec<TopEntry> {
    if is_dir {
        // BDMV 目录本身由它所在的那一层认领，不能当剧集展开 STREAM 里的 m2ts。
        if is_bdmv_dir(path) {
            return Vec::new();
        }
        if bdmv_in(path).is_some() {
            return film_from_disc(root, path)
                .map(|film| vec![TopEntry::Film(film)])
                .unwrap_or_default();
        }
        // 这一层的目录只读一次：找合集盘、找视频、判剧集都要用，
        // 以前三个地方各 readdir 一遍，网络挂载上等于乘三。
        let children = read_children(path);

        // 合集：直接子目录各是一张原盘（`合集/Disc1/BDMV`、`Disc2/BDMV`）。
        // 合集里还可能夹着花絮视频，不能因为 collect_videos 非空就把盘全丢掉。
        let mut discs: Vec<PathBuf> = children
            .iter()
            .filter(|(child, child_is_dir)| {
                *child_is_dir && !is_bdmv_dir(child) && bdmv_in(child).is_some()
            })
            .map(|(child, _)| child.clone())
            .collect();
        discs.sort();
        let mut entries: Vec<TopEntry> = discs
            .into_iter()
            .filter_map(|child| film_from_disc(root, &child))
            .map(TopEntry::Film)
            .collect();

        let videos = collect_videos_in(&children, MAX_DEPTH, flavor);
        if videos.is_empty() {
            return entries;
        }
        if looks_like_show(&videos, &children) {
            entries.push(TopEntry::Show(build_show(root, path, flavor)));
        } else if let Some(film) = film_from_dir(root, path, &videos) {
            entries.push(TopEntry::Film(film));
        }
        entries
    } else if flavor.accepts(path) {
        film_from_file(root, path, None, flavor)
            .map(|film| vec![TopEntry::Film(film)])
            .unwrap_or_default()
    } else {
        Vec::new()
    }
}

fn film_from_file(
    root: &Path,
    path: &Path,
    title_override: Option<&str>,
    flavor: LocalFlavor,
) -> Option<Film> {
    if !flavor.accepts(path) {
        return None;
    }
    let stem = file_stem(path);
    let meta = meta_for_video(root, path);
    let title = title_override
        .map(|t| t.to_string())
        .or_else(|| meta.title.clone())
        .unwrap_or_else(|| clean_title(&stem));
    // root 本身就是这个文件时，相对路径是空的，用文件名当 rel。
    let mut rel = rel_of(root, path);
    if rel.is_empty() {
        rel = file_name(path);
    }
    let year = meta.year.or_else(|| year_of(&stem));
    Some(Film {
        rel,
        title,
        year,
        meta,
    })
}

/// 只有一两个文件的目录当电影：标题优先用 NFO，其次视频文件名，再次目录名。
fn film_from_dir(root: &Path, dir: &Path, videos: &[PathBuf]) -> Option<Film> {
    let biggest = videos
        .iter()
        .max_by_key(|p| fs::metadata(p).map(|m| m.len()).unwrap_or(0))?;
    let dir_name = dir
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_default();
    let stem = file_stem(biggest);
    let meta = meta_for_video(root, biggest);
    let cleaned = clean_title(&stem);
    let title = meta
        .title
        .clone()
        .unwrap_or_else(|| if cleaned.is_empty() { clean_title(&dir_name) } else { cleaned });
    let year = meta
        .year
        .or_else(|| year_of(&stem))
        .or_else(|| year_of(&dir_name));

    Some(Film {
        rel: rel_of(root, biggest),
        title,
        year,
        meta,
    })
}

/// 一张蓝光原盘（目录形态）：标题优先 NFO，其次目录名；图同目录找。
/// `dir` 是含 `BDMV` 的那一层；用户直接把 BDMV 加进源时用它的上一级名字。
fn film_from_disc(root: &Path, dir: &Path) -> Option<Film> {
    let name = if is_bdmv_dir(dir) {
        dir.parent().map(file_name).unwrap_or_else(|| file_name(dir))
    } else {
        file_name(dir)
    };
    if name.is_empty() {
        return None;
    }

    let meta = meta_for_disc(root, dir);
    let title = meta
        .title
        .clone()
        .unwrap_or_else(|| clean_title(&name));
    let year = meta.year.or_else(|| year_of(&name));

    Some(Film {
        rel: rel_of(root, dir),
        title,
        year,
        meta,
    })
}

/// 原盘目录的刮削信息：`movie.nfo` / `<目录名>.nfo`，图在同目录找。
fn meta_for_disc(root: &Path, dir: &Path) -> Scrape {
    let name = file_name(dir);
    let mut meta = Scrape::default();

    for candidate in [format!("{name}.nfo"), "movie.nfo".to_string()] {
        let nfo = dir.join(&candidate);
        if nfo.is_file() {
            apply_nfo(&mut meta, &nfo, root);
            break;
        }
    }

    if meta.poster.is_none() {
        meta.poster = find_image(
            dir,
            &[
                format!("{name}-poster"),
                "poster".into(),
                "folder".into(),
                "cover".into(),
            ],
        )
        .map(|path| rel_str(root, &path));
    }
    if meta.fanart.is_none() {
        meta.fanart = find_image(
            dir,
            &[
                format!("{name}-fanart"),
                format!("{name}-backdrop"),
                "fanart".into(),
                "backdrop".into(),
            ],
        )
        .map(|path| rel_str(root, &path));
    }
    if meta.logo.is_none() {
        meta.logo = find_image(
            dir,
            &[format!("{name}-logo"), "logo".into(), "clearlogo".into()],
        )
        .map(|path| rel_str(root, &path));
    }
    meta
}

fn build_show(root: &Path, dir: &Path, flavor: LocalFlavor) -> Show {
    let dir_name = dir
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_default();
    let meta = meta_for_show(root, dir);
    let mut seasons: Vec<Season> = Vec::new();
    let mut loose: Vec<PathBuf> = Vec::new();

    for (child, is_dir) in read_children(dir) {
        if is_dir {
            if let Some(number) = parse_season_dir(&file_name(&child)) {
                let mut found = collect_videos(&child, MAX_DEPTH, flavor);
                found.sort();
                seasons.push(Season {
                    number,
                    episodes: build_episodes(root, &found),
                });
            } else {
                loose.extend(collect_videos(&child, MAX_DEPTH, flavor));
            }
        } else if flavor.accepts(&child) {
            loose.push(child);
        }
    }

    // 剧目录根层 / 非季子目录里的视频都算第一季。
    if !loose.is_empty() {
        loose.sort();
        let extra = build_episodes(root, &loose);
        if let Some(first) = seasons.iter_mut().find(|s| s.number == 1) {
            first.episodes.extend(extra);
            first.episodes.sort_by_key(|e| e.number);
        } else {
            seasons.push(Season {
                number: 1,
                episodes: extra,
            });
        }
    }

    seasons.sort_by_key(|s| s.number);
    // 空季（目录里没视频）不显示。
    seasons.retain(|s| !s.episodes.is_empty());

    let title = meta.title.clone().unwrap_or_else(|| clean_title(&dir_name));
    let year = meta.year.or_else(|| year_of(&dir_name));
    Show {
        rel: rel_of(root, dir),
        title,
        year,
        seasons,
        meta,
    }
}

fn build_episodes(root: &Path, videos: &[PathBuf]) -> Vec<Episode> {
    let mut list: Vec<Episode> = videos
        .iter()
        .enumerate()
        .map(|(index, path)| {
            let stem = file_stem(path);
            let meta = meta_for_video(root, path);
            let title = meta.title.clone().unwrap_or_else(|| clean_title(&stem));
            Episode {
                rel: rel_of(root, path),
                // 文件名里认不出集号，就按排序位置编号，至少顺序不会乱。
                number: parse_episode_number(&stem).unwrap_or(index as i32 + 1),
                title,
                meta,
            }
        })
        .collect();

    list.sort_by_key(|e| e.number);
    list
}

/// 收集目录下（含子目录）的视频，跳过隐藏项和 BDMV 里的 `STREAM`（原盘应打成 ISO）。
fn collect_videos(dir: &Path, depth: usize, flavor: LocalFlavor) -> Vec<PathBuf> {
    if depth == 0 {
        return Vec::new();
    }
    collect_videos_in(&read_children(dir), depth, flavor)
}

/// 已经 readdir 过一层时用这个，省掉对同一目录的重复读取。
fn collect_videos_in(
    children: &[(PathBuf, bool)],
    depth: usize,
    flavor: LocalFlavor,
) -> Vec<PathBuf> {
    if depth == 0 {
        return Vec::new();
    }
    let mut out = Vec::new();

    for (child, is_dir) in children {
        if *is_dir {
            // 解开的蓝光目录：`BDMV/STREAM` 里是一堆 m2ts，按 ISO 处理更合适，
            // 这里不展开，避免一个原盘变成几千个「集」。
            if file_name(child).eq_ignore_ascii_case("BDMV") {
                continue;
            }
            out.extend(collect_videos(child, depth - 1, flavor));
        } else if flavor.accepts(child) {
            out.push(child.clone());
        }
    }
    out
}

/// 目录像「剧」而不是「电影」：有季子目录、有两个以上视频，或唯一视频带集号。
fn looks_like_show(videos: &[PathBuf], children: &[(PathBuf, bool)]) -> bool {
    if videos.len() >= 2 {
        return true;
    }
    if children
        .iter()
        .any(|(path, is_dir)| *is_dir && parse_season_dir(&file_name(path)).is_some())
    {
        return true;
    }
    videos
        .iter()
        .any(|p| parse_episode_number(&file_stem(p)).is_some())
}

// —— 文件名解析 ——

/// `Season 01` / `S01` / `第 1 季` / `第一季` → 季号。
fn parse_season_dir(name: &str) -> Option<i32> {
    let lower = name.to_lowercase();

    if let Some(rest) = lower.strip_prefix("season") {
        let digits: String = rest.chars().filter(|c| c.is_ascii_digit()).collect();
        if let Ok(number) = digits.parse::<i32>() {
            if (1..=99).contains(&number) {
                return Some(number);
            }
        }
    }

    // S01 / s1（要求开头是 s + 数字，别再让标题里的 s 混进来）
    if let Some(rest) = lower.strip_prefix('s') {
        let digits: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();
        if digits.len() == rest.chars().take_while(|c| c.is_ascii_digit()).count()
            && !digits.is_empty()
        {
            if let Ok(number) = digits.parse::<i32>() {
                if (1..=99).contains(&number) {
                    return Some(number);
                }
            }
        }
    }

    // 第 1 季 / 第一季
    if let Some(rest) = name.strip_prefix('第') {
        if let Some(body) = rest.split(['季', '期']).next() {
            let body = body.trim();
            if let Ok(number) = body.parse::<i32>() {
                return (1..=99).contains(&number).then_some(number);
            }
            if let Some(number) = chinese_number(body) {
                return (1..=99).contains(&number).then_some(number);
            }
        }
    }

    None
}

fn chinese_number(text: &str) -> Option<i32> {
    let digits = ['零', '一', '二', '三', '四', '五', '六', '七', '八', '九'];
    let chars: Vec<char> = text.chars().collect();
    if chars.len() == 1 {
        let first = chars[0];
        return digits
            .iter()
            .position(|c| *c == first)
            .map(|n| n as i32)
            .or_else(|| (first == '十').then_some(10));
    }
    // 十一 ~ 十九
    if chars.first() == Some(&'十') {
        return chars
            .get(1)
            .and_then(|c| digits.iter().position(|d| d == c))
            .map(|n| 10 + n as i32);
    }
    None
}

// —— 路径小工具 ——

fn is_video(path: &Path) -> bool {
    ext_of(path)
        .map(|ext| VIDEO_EXTS.contains(&ext.as_str()))
        .unwrap_or(false)
}

fn is_iso(path: &Path) -> bool {
    ext_of(path)
        .map(|ext| ext == "iso")
        .unwrap_or(false)
}

/// `<dir>/BDMV` 里有 index.bdmv / MovieObject.bdmv：`dir` 是一张解开的原盘。
fn bdmv_in(dir: &Path) -> Option<PathBuf> {
    let bdmv = dir.join("BDMV");
    let looks_disc = bdmv.join("index.bdmv").is_file()
        || bdmv.join("MovieObject.bdmv").is_file();
    looks_disc.then_some(bdmv)
}

/// 目录自己就是 `BDMV`（用户直接把 BDMV 加进源，或扫描到 BDMV 子项）。
fn is_bdmv_dir(dir: &Path) -> bool {
    file_name(dir).eq_ignore_ascii_case("BDMV")
        && (dir.join("index.bdmv").is_file() || dir.join("MovieObject.bdmv").is_file())
}

/// 实际要交给播放器的原盘：存在的 ISO 文件，或含 BDMV 的目录。
fn is_disc_path(path: &Path) -> bool {
    (path.is_file() && is_iso(path)) || bdmv_in(path).is_some() || is_bdmv_dir(path)
}

fn ext_of(path: &Path) -> Option<String> {
    path.extension()
        .map(|e| e.to_string_lossy().to_lowercase())
}

fn file_stem(path: &Path) -> String {
    path.file_stem()
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_default()
}

fn file_name(path: &Path) -> String {
    path.file_name()
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_default()
}

fn is_hidden(path: &Path) -> bool {
    file_name(path).starts_with('.')
}

/// `root` 到 `path` 的相对路径，统一用 `/`。
fn rel_of(root: &Path, path: &Path) -> String {
    let rel = path.strip_prefix(root).unwrap_or(path);
    rel.to_string_lossy().replace('\\', "/")
}

/// 多根时每个根的 rel 前缀：路径的 FNV-1a 哈希，换了顺序也不会错位进度。
/// 16 位十六进制，两个不同目录撞上的概率可以忽略。
fn root_prefix(path: &Path) -> String {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for byte in path.to_string_lossy().as_bytes() {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    format!("r{hash:016x}/")
}

/// 看起来像多根前缀：`r` + 16 位十六进制 + `/`。
fn looks_like_root_prefix(rel: &str) -> bool {
    let bytes = rel.as_bytes();
    bytes.len() > 17
        && bytes[0] == b'r'
        && bytes[1..17].iter().all(u8::is_ascii_hexdigit)
        && bytes[17] == b'/'
}

// —— 同目录刮削（NFO 与图片）——

/// 一次 NFO 扫描里取出来的叶子文本。`path` 是标签路径，如 `movie/actor/name`。
struct NfoTag {
    path: String,
    text: String,
    attrs: Vec<(String, String)>,
}

fn rel_str(root: &Path, path: &Path) -> String {
    let rel = rel_of(root, path);
    if rel.is_empty() {
        file_name(path)
    } else {
        rel
    }
}

/// 按给定的文件名（不含扩展名，按优先级）在目录里找第一张图。
fn find_image(dir: &Path, names: &[String]) -> Option<PathBuf> {
    for name in names {
        if name.is_empty() {
            continue;
        }
        for ext in IMAGE_EXTS {
            let path = dir.join(format!("{name}.{ext}"));
            if path.is_file() {
                return Some(path);
            }
        }
    }
    None
}

/// 视频旁边的 NFO 与海报。找不到就是空 Meta，界面回退到渐变占位。
fn meta_for_video(root: &Path, video: &Path) -> Scrape {
    let dir = video.parent().unwrap_or(root);
    // 根目录是单个视频 / ISO 时，同目录图片相对它的父目录，不是相对文件本身。
    let image_root = if root.is_file() {
        root.parent().unwrap_or(root)
    } else {
        root
    };
    let stem = file_stem(video);
    let mut meta = Scrape::default();

    for name in [format!("{stem}.nfo"), "movie.nfo".to_string()] {
        let nfo = dir.join(&name);
        if nfo.is_file() {
            apply_nfo(&mut meta, &nfo, image_root);
            break;
        }
    }

    if meta.poster.is_none() {
        meta.poster = find_image(
            dir,
            &[
                format!("{stem}-poster"),
                stem.clone(),
                "poster".into(),
                "folder".into(),
                "cover".into(),
            ],
        )
        .map(|path| rel_str(image_root, &path));
    }
    if meta.fanart.is_none() {
        meta.fanart = find_image(
            dir,
            &[
                format!("{stem}-fanart"),
                format!("{stem}-backdrop"),
                "fanart".into(),
                "backdrop".into(),
            ],
        )
        .map(|path| rel_str(image_root, &path));
    }
    if meta.logo.is_none() {
        meta.logo = find_image(
            dir,
            &[format!("{stem}-logo"), "logo".into(), "clearlogo".into()],
        )
        .map(|path| rel_str(image_root, &path));
    }
    meta
}

/// 剧目录（含 `tvshow.nfo`）的刮削信息。
fn meta_for_show(root: &Path, dir: &Path) -> Scrape {
    let name = file_name(dir);
    let mut meta = Scrape::default();

    let nfo = dir.join("tvshow.nfo");
    if nfo.is_file() {
        apply_nfo(&mut meta, &nfo, root);
    }

    if meta.poster.is_none() {
        meta.poster = find_image(
            dir,
            &[
                format!("{name}-poster"),
                "poster".into(),
                "folder".into(),
                "cover".into(),
                "show".into(),
            ],
        )
        .map(|path| rel_str(root, &path));
    }
    if meta.fanart.is_none() {
        meta.fanart = find_image(
            dir,
            &[
                format!("{name}-fanart"),
                format!("{name}-backdrop"),
                "fanart".into(),
                "backdrop".into(),
            ],
        )
        .map(|path| rel_str(root, &path));
    }
    if meta.logo.is_none() {
        meta.logo = find_image(
            dir,
            &[format!("{name}-logo"), "logo".into(), "clearlogo".into()],
        )
        .map(|path| rel_str(root, &path));
    }
    meta
}

/// NFO 里的图片只认本地存在的相对路径；远程 URL 不下载（核心不联网）。
fn resolve_nfo_image(dir: &Path, root: &Path, text: &str) -> Option<String> {
    let text = text.trim();
    if text.is_empty() || text.starts_with("http://") || text.starts_with("https://") {
        return None;
    }
    let path = PathBuf::from(text);
    let full = if path.is_absolute() {
        path
    } else {
        dir.join(path)
    };
    let image = full
        .extension()
        .and_then(|ext| ext.to_str())
        .map(|ext| IMAGE_EXTS.iter().any(|known| known.eq_ignore_ascii_case(ext)))
        .unwrap_or(false);
    if !image || !full.is_file() || !full.starts_with(root) {
        return None;
    }
    Some(rel_str(root, &full))
}

fn apply_nfo(meta: &mut Scrape, nfo: &Path, root: &Path) {
    let Ok(bytes) = fs::read(nfo) else {
        return;
    };
    let text = String::from_utf8_lossy(&bytes);
    let dir = nfo.parent().unwrap_or(root);
    let tags = parse_nfo(&text);
    let mut last_actor: Option<usize> = None;

    for tag in &tags {
        let path = tag.path.as_str();

        if path.ends_with("/title") || path == "title" {
            if meta.title.is_none() {
                meta.title = Some(tag.text.clone());
            }
        } else if path.ends_with("/originaltitle") {
            meta.original_title = Some(tag.text.clone());
        } else if path.ends_with("/plot") || path.ends_with("/outline") {
            if meta.overview.is_none() && !tag.text.trim().is_empty() {
                meta.overview = Some(tag.text.trim().to_string());
            }
        } else if path.ends_with("/year") {
            meta.year = tag.text.trim().parse::<i32>().ok().or(meta.year);
        } else if path.ends_with("/rating") {
            let value = tag.text.split('/').next().unwrap_or("").trim();
            if let Ok(rating) = value.parse::<f64>() {
                if rating > 0.0 {
                    meta.rating = Some(rating);
                }
            }
        } else if path.ends_with("/runtime") {
            if let Ok(minutes) = tag.text.trim().parse::<u64>() {
                if minutes > 0 {
                    meta.runtime_seconds = Some(minutes * 60);
                }
            }
        } else if path.ends_with("/genre") {
            let name = tag.text.trim();
            if !name.is_empty() && !meta.genres.iter().any(|g| g == name) {
                meta.genres.push(name.to_string());
            }
        } else if path.ends_with("/director") {
            let name = tag.text.trim();
            if !name.is_empty()
                && !meta
                    .people
                    .iter()
                    .any(|p| p.name == name && p.job.as_deref() == Some("导演"))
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
            meta.people.push(Person {
                id: String::new(),
                name: tag.text.trim().to_string(),
                role: None,
                job: Some("演员".into()),
                image_path: None,
            });
            last_actor = Some(meta.people.len() - 1);
        } else if path.ends_with("/actor/role") || path == "actor/role" {
            if let Some(index) = last_actor {
                if let Some(person) = meta.people.get_mut(index) {
                    let role = tag.text.trim();
                    if !role.is_empty() {
                        person.role = Some(role.to_string());
                    }
                }
            }
        } else if path.ends_with("/actor/thumb") || path == "actor/thumb" {
            if let Some(index) = last_actor {
                if let Some(found) = resolve_nfo_image(dir, root, &tag.text) {
                    if let Some(person) = meta.people.get_mut(index) {
                        person.image_path = Some(qualify_img(&found));
                    }
                }
            }
        } else if path.ends_with("/fanart/thumb") || path == "fanart/thumb" {
            if meta.fanart.is_none() {
                meta.fanart = resolve_nfo_image(dir, root, &tag.text);
            }
        } else if path.ends_with("/thumb") || path == "thumb" {
            if path == "set/thumb" || path.starts_with("set/") {
                continue;
            }
            let is_poster = tag
                .attrs
                .iter()
                .any(|(key, value)| key == "aspect" && value == "poster");
            if meta.poster.is_none() || is_poster {
                if let Some(found) = resolve_nfo_image(dir, root, &tag.text) {
                    meta.poster = Some(found);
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
        }
    }

    // 界面用 person.id 做列表身份，全空会让 ForEach 只渲染第一张卡。
    // NFO 里没有人物 id，用「序号 + 名字」凑一个，重扫也稳定。
    for (index, person) in meta.people.iter_mut().enumerate() {
        if person.id.is_empty() {
            person.id = format!("p{index}-{}", person.name);
        }
    }
}

/// 极简 NFO 解析：只取叶子文本与开始标签的属性，足够 Kodi / Emby 的格式。
fn parse_nfo(xml: &str) -> Vec<NfoTag> {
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
            let text = decode_xml_entities(xml[pos..lt].trim());
            if !text.is_empty() {
                if let Some(top) = stack.last() {
                    out.push(NfoTag {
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
                            out.push(NfoTag {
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
                attrs: parse_nfo_attrs(&body[name_end..]),
            });
        }
    }
    out
}

fn parse_nfo_attrs(text: &str) -> Vec<(String, String)> {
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
            out.push((key.to_string(), decode_xml_entities(&after[1..1 + end])));
        }
        rest = &after[1 + end + 1..];
    }
    out
}

fn decode_xml_entities(text: &str) -> String {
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
            _ if entity.starts_with('#') => entity[1..].parse::<u32>().ok().and_then(char::from_u32),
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

/// 海报路径对外统一加 `img/` 前缀，`image_source` 靠它区分「是不是本地图」。
fn qualify_img(rel: &str) -> String {
    format!("img/{}", encode_id(rel))
}

/// 条目 id 里只用 `/` 分隔路径，冒号会被聚合层当源分隔符，所以转义掉。
fn encode_id(rel: &str) -> String {
    rel.replace('%', "%25").replace(':', "%3A").replace('@', "%40")
}

fn decode_id(id: &str) -> String {
    id.replace("%3A", ":").replace("%40", "@").replace("%25", "%")
}

/// 源 id → 能安全放进文件名的片段（进度文件按源分开存）。
fn safe_file_stem(id: &str) -> String {
    let mut out = String::with_capacity(id.len());
    for c in id.chars() {
        if c.is_ascii_alphanumeric() || c == '-' || c == '_' {
            out.push(c);
        } else {
            out.push('_');
        }
    }

    if out.is_empty() {
        "default".to_string()
    } else {
        out
    }
}

/// `file://` + 百分号编码，中文路径也能被两端的图片加载器打开。
fn file_url(path: &Path) -> String {
    let raw = path.to_string_lossy();
    let text = raw.replace('\\', "/");
    let parts: Vec<&str> = text.split('/').filter(|p| !p.is_empty()).collect();

    // UNC（`\\server\share\a`）要保留主机位：`file://server/share/a`。
    // 以前一律按「绝对路径」拼成 `file:///server/share/a`，主机名变成了路径的一部分，
    // Windows 上从网络共享打开的图片/ISO 全部打不开。
    if raw.starts_with("\\\\") || raw.starts_with("//") {
        let mut out = String::from("file://");
        if let Some((host, rest)) = parts.split_first() {
            out.push_str(&percent_encode(host));
            for part in rest {
                out.push('/');
                out.push_str(&percent_encode(part));
            }
        }
        return out;
    }

    let mut out = String::from("file://");
    for part in parts {
        out.push('/');
        out.push_str(&percent_encode(part));
    }
    if out == "file://" {
        out.push('/');
    }
    out
}

fn resolution_label(rel: &str) -> Option<String> {
    let lower = rel.to_lowercase();
    if lower.contains("2160p") || lower.contains("4k") {
        Some("4K".into())
    } else if lower.contains("1080p") {
        Some("1080p".into())
    } else if lower.contains("720p") {
        Some("720p".into())
    } else {
        None
    }
}

fn now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_root(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "dvplayer-local-{}-{}",
            tag,
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn touch(path: &Path) {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent).unwrap();
        }
        fs::write(path, b"x").unwrap();
    }

    fn make_source(root: &Path) -> LocalSource {
        let mut source = LocalSource::new(
            "local-1".into(),
            "本地文件".into(),
            root.to_string_lossy().into_owned(),
            root.join(".data").to_string_lossy().into_owned(),
        );
        source.login().unwrap();
        source
    }

    #[test]
    fn season_and_episode_numbers() {
        assert_eq!(parse_season_dir("Season 01"), Some(1));
        assert_eq!(parse_season_dir("S02"), Some(2));
        assert_eq!(parse_season_dir("第 3 季"), Some(3));
        assert_eq!(parse_season_dir("第二季"), Some(2));
        assert_eq!(parse_season_dir("第十一季"), Some(11));
        assert_eq!(parse_season_dir("Extras"), None);
    }

    #[test]
    fn title_cleaning_and_year() {
        assert_eq!(clean_title("Some.Movie.2023.2160p.BluRay.x265"), "Some Movie 2023");
        assert_eq!(year_of("Some.Movie.2023.2160p"), Some(2023));
        assert_eq!(year_of("电影 (2021)"), Some(2021));
        assert_eq!(year_of("1080p"), None);
    }

    #[test]
    fn scans_movies_and_shows() {
        let root = temp_root("scan");
        touch(&root.join("电影A (2021)/电影A.2021.1080p.mkv"));
        touch(&root.join("某剧/Season 01/S01E02.mkv"));
        touch(&root.join("某剧/Season 01/S01E01.mkv"));
        touch(&root.join("某剧/Season 02/S02E01.mkv"));

        let source = make_source(&root);
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(page.total, 2);

        let movie = page
            .items
            .iter()
            .find(|i| i.kind == MediaKind::Movie)
            .unwrap();
        assert_eq!(movie.year, Some(2021));
        assert!(movie.title.contains("电影A"));

        let show = page
            .items
            .iter()
            .find(|i| i.kind == MediaKind::Series)
            .unwrap();
        assert_eq!(show.season_count, Some(2));
        assert_eq!(show.episode_count, Some(3));

        // 两季 → children 先给季。
        let seasons = source
            .children(&show.id, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(seasons.total, 2);
        assert_eq!(seasons.items[0].season_number, Some(1));

        let episodes = source
            .children(&seasons.items[0].id, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(episodes.total, 2);
        assert_eq!(episodes.items[0].episode_number, Some(1));
        assert_eq!(episodes.items[1].episode_number, Some(2));

        // 播第二集时能拿到正确文件。
        let play = source.play_source(&episodes.items[1].id).unwrap();
        assert!(play.url.ends_with("S01E02.mkv"), "{}", play.url);
        assert!(!play.disc);

        let _ = fs::remove_dir_all(&root);
    }

    /// 单文件旁的 `<视频名>.nfo` 里的 `<genre>` 要进详情 genres。
    #[test]
    fn detail_reads_genres_from_sidecar_nfo() {
        let root = temp_root("genres-nfo");
        touch(&root.join("GenreTest.mkv"));
        fs::write(
            root.join("GenreTest.nfo"),
            "<?xml version=\"1.0\"?>\n<movie><title>Genre Test</title>\
             <genre>科幻</genre><genre>动作</genre></movie>\n",
        )
        .unwrap();

        let source = make_source(&root);
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        let movie = page.items.iter().find(|i| i.kind == MediaKind::Movie).unwrap();
        let detail = source.detail(&movie.id).unwrap();
        assert_eq!(detail.genres, vec!["科幻".to_string(), "动作".to_string()]);

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn index_cache_is_reused_until_the_tree_changes() {
        let root = temp_root("index-cache");
        touch(&root.join("A.mkv"));

        // 数据目录故意放在根里，而且不叫 `.data`：这样 `is_hidden` 不会跳过它，
        // 真正验证 `tree_signature` 的 ignore 逻辑。
        let data = root.join("data-cache");
        let mut source = LocalSource::new(
            "local-1".into(),
            "本地文件".into(),
            root.to_string_lossy().into_owned(),
            data.to_string_lossy().into_owned(),
        );
        source.login().unwrap();

        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(page.total, 1);
        let film_id = page.items[0].id.clone();

        // 偷偷改缓存里的标题：第二次登录若走缓存，标题会跟着变；
        // 若重扫了磁盘，还会是文件名。
        let file = source.index_cache_file().unwrap();
        let mut cached: CachedIndex =
            serde_json::from_slice(&fs::read(&file).unwrap()).unwrap();
        cached.index.films[0].title = "缓存标题".into();
        fs::write(&file, serde_json::to_vec(&cached).unwrap()).unwrap();

        source.login().unwrap();
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(page.items[0].title, "缓存标题", "签名没变却没走缓存");

        // 进度文件写在数据目录里，不该改变签名。
        source.report_progress(&film_id, 10, 100).unwrap();
        source.login().unwrap();
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(page.items[0].title, "缓存标题", "写进度把缓存顶掉了");

        // 加了新片子，签名变了，必须重扫。
        touch(&root.join("B.mkv"));
        source.login().unwrap();
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(page.total, 2);
        assert!(page.items.iter().any(|i| i.title == "B"));

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn single_file_root_is_not_cached_so_nfo_changes_show_up() {
        let dir = temp_root("file-cache");
        let video = dir.join("影片.mkv");
        touch(&video);
        let nfo = dir.join("影片.nfo");
        fs::write(&nfo, r#"<movie><title>旧标题</title></movie>"#).unwrap();

        let mut source = LocalSource::new(
            "local-file".into(),
            "单文件".into(),
            video.to_string_lossy().into_owned(),
            dir.join(".data").to_string_lossy().into_owned(),
        );
        source.login().unwrap();
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(page.items[0].title, "旧标题");
        assert!(
            source.index_cache_file().is_some_and(|path| !path.exists()),
            "单文件根不该写索引缓存"
        );

        // 同目录 NFO 改了，第二次登录必须读到新标题（不能被缓存挡住）。
        fs::write(&nfo, r#"<movie><title>新标题</title></movie>"#).unwrap();
        source.login().unwrap();
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(page.items[0].title, "新标题");

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn single_season_skips_the_season_level() {
        let root = temp_root("single");
        touch(&root.join("一部剧/S01E01.mkv"));
        touch(&root.join("一部剧/S01E02.mkv"));

        let source = make_source(&root);
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        let show = &page.items[0];
        assert_eq!(show.single_child_id.is_some(), true);

        let children = source
            .children(&show.id, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(children.total, 2);
        assert_eq!(children.items[0].kind, MediaKind::Episode);

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn progress_is_persisted_and_listed_as_records() {
        let root = temp_root("progress");
        touch(&root.join("某剧/S01E01.mkv"));

        let source = make_source(&root);
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        let show = &page.items[0];
        let episodes = source
            .children(&show.id, 1, 60, &ListQuery::default())
            .unwrap();
        let episode_id = episodes.items[0].id.clone();

        source.report_progress(&episode_id, 120, 1440).unwrap();

        let records = source.records().unwrap();
        assert_eq!(records.len(), 1);
        assert_eq!(records[0].item_id, episode_id);
        assert_eq!(records[0].position_seconds, 120);
        assert_eq!(records[0].series_title.as_deref(), Some("某剧"));

        // 重新建一个源（模拟重启）也能读到。
        let again = make_source(&root);
        let play = again.play_source(&episode_id).unwrap();
        assert_eq!(play.position_seconds, 120);

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn iso_is_a_movie_with_disc_flag() {
        let root = temp_root("iso");
        touch(&root.join("原盘.iso"));

        let source = make_source(&root);
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(page.total, 1);
        assert_eq!(page.items[0].kind, MediaKind::Movie);

        let play = source.play_source(&page.items[0].id).unwrap();
        assert!(play.disc);
    }

    #[test]
    fn local_poster_is_found_next_to_the_video() {
        let root = temp_root("poster");
        touch(&root.join("电影.mkv"));
        touch(&root.join("电影.jpg"));

        let source = make_source(&root);
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        let poster = page.items[0].poster_path.clone().unwrap();
        assert!(poster.starts_with("img/"));

        let image = source.image_source(&poster).unwrap();
        assert!(image.url.starts_with("file://"));

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn multiple_roots_merge_without_id_collisions() {
        let first = temp_root("multi-first");
        let second = temp_root("multi-second");
        // 两个根下有完全相同的相对路径，id 不能撞。
        touch(&first.join("同一部电影/Movie.2020.1080p.mkv"));
        touch(&second.join("同一部电影/Movie.2020.1080p.mkv"));
        touch(&second.join("同一部电影/演员.jpg"));
        fs::write(
            second.join("同一部电影/Movie.2020.1080p.nfo"),
            r#"<movie><title>第二根电影</title>
<actor><name>演员乙</name><thumb>演员.jpg</thumb></actor></movie>"#,
        )
        .unwrap();
        touch(&second.join("另一部剧/S01E01.mkv"));
        touch(&second.join("另一部剧/S01E02.mkv"));

        let mut source = LocalSource::new_with_roots(
            "local-multi".into(),
            "多目录".into(),
            vec![
                first.to_string_lossy().into_owned(),
                second.to_string_lossy().into_owned(),
            ],
            first.join(".data").to_string_lossy().into_owned(),
        );
        source.login().unwrap();

        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(page.total, 3, "两部电影 + 一部剧");
        let ids: std::collections::HashSet<_> = page.items.iter().map(|i| i.id.clone()).collect();
        assert_eq!(ids.len(), 3);

        // 每个条目 id 都要能还原成真实文件/目录。
        for item in &page.items {
            let rel = decode_id(item.id.split_once('/').map(|(_, r)| r).unwrap());
            assert!(source.path_of(&rel).exists(), "解析不到路径：{rel}");
        }

        // NFO 里的演员头像也要带第二个根的前缀，不能回落到第一个根。
        let second_film = page.items.iter().find(|i| i.title == "第二根电影").unwrap();
        let people = source.people(&second_film.id).unwrap();
        let avatar = people[0].image_path.as_deref().unwrap();
        assert!(
            avatar.starts_with(&format!("img/{}", root_prefix(&second))),
            "演员头像没带根前缀：{avatar}"
        );
        assert!(source.image_source(avatar).is_ok(), "头像路径解析不到：{avatar}");

        // 某个根没了，其它根照常能扫。
        let _ = fs::remove_dir_all(&second);
        source.login().unwrap();
        let kept = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(kept.total, 1);

        let _ = fs::remove_dir_all(&first);
    }

    #[test]
    fn single_file_root_reads_sibling_nfo_and_art() {
        let dir = temp_root("single-file-root");
        let video = dir.join("孤片.mkv");
        touch(&video);
        touch(&dir.join("poster.jpg"));
        touch(&dir.join("fanart.jpg"));
        fs::write(
            dir.join("孤片.nfo"),
            r#"<movie><title>孤片</title>
<thumb>poster.jpg</thumb>
<fanart><thumb>fanart.jpg</thumb></fanart></movie>"#,
        )
        .unwrap();

        let mut source = LocalSource::new(
            "local-file".into(),
            "单文件".into(),
            video.to_string_lossy().into_owned(),
            dir.join(".data").to_string_lossy().into_owned(),
        );
        source.login().unwrap();

        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(page.total, 1);
        let item = &page.items[0];
        assert_eq!(item.title, "孤片");
        assert_eq!(item.poster_path.as_deref(), Some("img/poster.jpg"));

        let image = source.image_source("img/poster.jpg").unwrap();
        assert!(image.url.ends_with("poster.jpg"), "{}", image.url);
        let detail = source.detail(&item.id).unwrap();
        assert_eq!(detail.backdrop_path.as_deref(), Some("img/fanart.jpg"));

        // 播放地址仍然指向那个视频文件本身。
        let play = source.play_source(&item.id).unwrap();
        assert!(play.url.ends_with("孤片.mkv"), "{}", play.url);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn nfo_thumb_must_be_an_image() {
        let root = temp_root("nfo-thumb-ext");
        touch(&root.join("电影.mkv"));
        touch(&root.join("poster.jpg"));
        fs::write(
            root.join("电影.nfo"),
            r#"<movie><title>电影</title><thumb>电影.mkv</thumb></movie>"#,
        )
        .unwrap();

        let source = make_source(&root);
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(page.items[0].poster_path.as_deref(), Some("img/poster.jpg"));

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn adding_a_second_root_rebases_legacy_progress() {
        let first = temp_root("legacy-progress");
        let second = temp_root("legacy-progress-second");
        touch(&first.join("某剧/S01E01.mkv"));
        touch(&first.join("某剧/S01E02.mkv"));
        touch(&first.join("某剧/poster.jpg"));
        let data = first.join(".data");

        let mut single = LocalSource::new(
            "local-1".into(),
            "本地文件".into(),
            first.to_string_lossy().into_owned(),
            data.to_string_lossy().into_owned(),
        );
        single.login().unwrap();
        let page = single
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        let show = &page.items[0];
        let episodes = single
            .children(&show.id, 1, 60, &ListQuery::default())
            .unwrap();
        let episode_id = episodes.items[0].id.clone();
        single.report_progress(&episode_id, 90, 600).unwrap();
        // 旧版本的剧级「已观看」标记（d/<剧>，没有 @集号）：现在 set_watched
        // 写集层级，但老进度文件里可能还有这种条目，迁移要保住并补前缀。
        single.put_progress("d/某剧", 1, 1);
        // 一条文件早已删掉的老记录，迁移后不该继续留在记录里。
        single.put_progress("f/已经删掉.mkv", 10, 20);

        let mut multi = LocalSource::new_with_roots(
            "local-1".into(),
            "本地文件".into(),
            vec![
                first.to_string_lossy().into_owned(),
                second.to_string_lossy().into_owned(),
            ],
            data.to_string_lossy().into_owned(),
        );
        multi.login().unwrap();

        let prefix = root_prefix(&first);
        let records = multi.records().unwrap();
        assert_eq!(records.len(), 2, "死记录清掉，能对上盘的进度保留");

        let record = records.iter().find(|r| r.item_id.starts_with("f/")).unwrap();
        assert_eq!(record.item_id, format!("f/{prefix}某剧/S01E01.mkv"));
        assert_eq!(record.parent_id.as_deref(), Some(format!("d/{prefix}某剧@1").as_str()));
        assert_eq!(record.poster_path.as_deref(), Some(format!("img/{prefix}某剧/poster.jpg").as_str()));

        // 剧级「已观看」（d/<剧>，没有 @）仍然要留在剧上，不能改写成 f/。
        let watched = records.iter().find(|r| r.item_id.starts_with("d/")).unwrap();
        assert_eq!(watched.item_id, format!("d/{prefix}某剧"));

        // 迁移后的 id 能直接打开，进度也还在。
        assert!(multi.detail(&record.item_id).is_ok());
        assert!(multi.detail(&watched.item_id).is_ok());
        let play = multi.play_source(&record.item_id).unwrap();
        assert_eq!(play.position_seconds, 90);

        // 再登录一次不会重复加前缀。
        multi.login().unwrap();
        assert_eq!(multi.records().unwrap().len(), 2);
        assert_eq!(
            multi
                .records()
                .unwrap()
                .iter()
                .find(|r| r.item_id.starts_with("f/"))
                .unwrap()
                .item_id,
            record.item_id
        );

        let _ = fs::remove_dir_all(&first);
        let _ = fs::remove_dir_all(&second);
    }

    #[test]
    fn nfo_metadata_and_local_art_are_picked_up() {
        let root = temp_root("nfo-movie");
        touch(&root.join("刮削.mkv"));
        touch(&root.join("刮削-poster.jpg"));
        touch(&root.join("fanart.jpg"));
        fs::write(
            root.join("刮削.nfo"),
            r#"<?xml version="1.0" encoding="UTF-8"?>
<movie>
  <title>刮削标题</title>
  <originaltitle>Original Title</originaltitle>
  <year>2021</year>
  <plot>这是&amp;简介</plot>
  <rating>8.6</rating>
  <runtime>120</runtime>
  <genre>动作</genre>
  <genre>科幻</genre>
  <director>某导演</director>
  <actor><name>演员甲</name><role>主角</role></actor>
  <uniqueid type="tmdb">12345</uniqueid>
  <thumb aspect="poster">刮削-poster.jpg</thumb>
  <fanart><thumb>fanart.jpg</thumb></fanart>
</movie>"#,
        )
        .unwrap();

        let source = make_source(&root);
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(page.total, 1);
        let item = &page.items[0];
        assert_eq!(item.title, "刮削标题");
        assert_eq!(item.year, Some(2021));
        assert_eq!(item.overview.as_deref(), Some("这是&简介"));
        assert_eq!(item.rating, Some(8.6));
        assert_eq!(item.poster_path.as_deref(), Some("img/刮削-poster.jpg"));

        let detail = source.detail(&item.id).unwrap();
        assert_eq!(detail.backdrop_path.as_deref(), Some("img/fanart.jpg"));
        assert_eq!(detail.tmdb_id.as_deref(), Some("12345"));
        assert_eq!(detail.runtime_seconds, Some(120 * 60));

        let people = source.people(&item.id).unwrap();
        assert_eq!(people.len(), 2, "一个导演 + 一个演员");
        // 界面靠 Person.id 做列表身份，不能全空 / 重复。
        let ids: std::collections::HashSet<_> = people.iter().map(|p| p.id.as_str()).collect();
        assert_eq!(ids.len(), people.len());
        assert!(people.iter().all(|p| !p.id.is_empty()));
        assert!(people.iter().any(|p| p.name == "某导演" && p.job.as_deref() == Some("导演")));
        assert!(people
            .iter()
            .any(|p| p.name == "演员甲" && p.role.as_deref() == Some("主角")));

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn tvshow_nfo_and_episode_overview() {
        let root = temp_root("nfo-show");
        let show_dir = root.join("某部剧");
        touch(&show_dir.join("S01E01.mkv"));
        touch(&show_dir.join("poster.jpg"));
        fs::write(
            show_dir.join("tvshow.nfo"),
            r#"<tvshow><title>刮削剧名</title><year>2022</year>
<plot>剧集简介</plot><genre>剧情</genre></tvshow>"#,
        )
        .unwrap();
        fs::write(
            show_dir.join("S01E01.nfo"),
            r#"<episodedetails><title>第一集标题</title><plot>本集简介</plot></episodedetails>"#,
        )
        .unwrap();

        let source = make_source(&root);
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(page.total, 1);
        let show = &page.items[0];
        assert_eq!(show.kind, MediaKind::Series);
        assert_eq!(show.title, "刮削剧名");
        assert_eq!(show.overview.as_deref(), Some("剧集简介"));
        assert_eq!(show.poster_path.as_deref(), Some("img/某部剧/poster.jpg"));

        let detail = source.detail(&show.id).unwrap();
        let season_id = detail.single_child_id.expect("单季直接给季 id");
        let season = source.children(&season_id, 1, 60, &ListQuery::default()).unwrap();
        assert_eq!(season.total, 1);
        assert_eq!(season.items[0].title, "第一集标题");
        assert_eq!(season.items[0].overview.as_deref(), Some("本集简介"));

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn single_file_root_does_not_rescue_deleted_records() {
        let first = temp_root("migrate-file-root");
        let outside = temp_root("migrate-file-root-outside");
        let data = outside.join(".data");
        touch(&first.join("留下.mkv"));
        touch(&outside.join("单个.iso"));

        let mut single = LocalSource::new(
            "local-1".into(),
            "本地文件".into(),
            first.to_string_lossy().into_owned(),
            data.to_string_lossy().into_owned(),
        );
        single.login().unwrap();
        single.put_progress("f/留下.mkv", 30, 100);
        single.put_progress("f/已经删掉.mkv", 10, 20);

        // 第二个根是单个 ISO：它只能收下自己那一个 rel，
        // 不能让目录里删掉的旧记录挂到它身上活下来。
        let mut multi = LocalSource::new_with_roots(
            "local-1".into(),
            "本地文件".into(),
            vec![
                first.to_string_lossy().into_owned(),
                outside.join("单个.iso").to_string_lossy().into_owned(),
            ],
            data.to_string_lossy().into_owned(),
        );
        multi.login().unwrap();

        let records = multi.records().unwrap();
        assert_eq!(records.len(), 1, "单文件根不能救活已删记录");
        assert_eq!(records[0].item_id, format!("f/{}留下.mkv", root_prefix(&first)));
        assert!(multi.detail(&records[0].item_id).is_ok());

        let _ = fs::remove_dir_all(&first);
        let _ = fs::remove_dir_all(&outside);
    }

    #[test]
    fn offline_root_keeps_its_progress() {
        let first = temp_root("offline-first");
        let second = temp_root("offline-second");
        let data = second.join(".data");
        touch(&first.join("掉线的电影.mkv"));

        let mut single = LocalSource::new(
            "local-1".into(),
            "本地文件".into(),
            first.to_string_lossy().into_owned(),
            data.to_string_lossy().into_owned(),
        );
        single.login().unwrap();
        single.put_progress("f/掉线的电影.mkv", 40, 100);

        // 移动硬盘拔掉：目录整个不在。
        fs::remove_dir_all(&first).unwrap();
        touch(&second.join("在线的电影.mkv"));

        let mut multi = LocalSource::new_with_roots(
            "local-1".into(),
            "本地文件".into(),
            vec![
                first.to_string_lossy().into_owned(),
                second.to_string_lossy().into_owned(),
            ],
            data.to_string_lossy().into_owned(),
        );
        multi.login().unwrap();

        let prefix = root_prefix(&first);
        let records = multi.records().unwrap();
        assert_eq!(records.len(), 1, "根只是没挂上，进度不能当死记录清掉");
        assert_eq!(records[0].item_id, format!("f/{prefix}掉线的电影.mkv"));

        // 硬盘插回来，这条进度还能打开、还能续播。
        touch(&first.join("掉线的电影.mkv"));
        multi.login().unwrap();
        assert!(multi.detail(&records[0].item_id).is_ok());
        assert_eq!(
            multi.play_source(&records[0].item_id).unwrap().position_seconds,
            40
        );

        let _ = fs::remove_dir_all(&first);
        let _ = fs::remove_dir_all(&second);
    }

    #[test]
    fn dropping_a_root_rebases_progress_back_to_single() {
        let first = temp_root("back-single-first");
        let second = temp_root("back-single-second");
        let data = second.join(".data");
        touch(&first.join("剧一/poster.jpg"));
        touch(&first.join("剧一/S01E01.mkv"));
        touch(&first.join("剧一/S01E02.mkv"));
        touch(&second.join("另一部.mkv"));

        let mut multi = LocalSource::new_with_roots(
            "local-1".into(),
            "本地文件".into(),
            vec![
                first.to_string_lossy().into_owned(),
                second.to_string_lossy().into_owned(),
            ],
            data.to_string_lossy().into_owned(),
        );
        multi.login().unwrap();

        let page = multi
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        let show = page
            .items
            .iter()
            .find(|item| item.kind == MediaKind::Series)
            .unwrap();
        let episodes = multi
            .children(&show.id, 1, 60, &ListQuery::default())
            .unwrap();
        multi
            .report_progress(&episodes.items[0].id, 120, 600)
            .unwrap();
        // 旧版本的剧级「已观看」标记（d/<剧>，没有 @集号）：现在 set_watched
        // 写集层级，但老进度文件里可能还有这种条目，迁移要保住并剥前缀。
        multi.put_progress("d/剧一", 1, 1);
        let other = page
            .items
            .iter()
            .find(|item| item.kind == MediaKind::Movie)
            .unwrap();
        multi.report_progress(&other.id, 60, 300).unwrap();

        let prefix = root_prefix(&first);
        assert!(multi
            .records()
            .unwrap()
            .iter()
            .any(|r| r.item_id == format!("f/{prefix}剧一/S01E01.mkv")));

        // 用户把第二个目录删掉，回到单根：只保留这个根里还有的进度。
        let mut single = LocalSource::new(
            "local-1".into(),
            "本地文件".into(),
            first.to_string_lossy().into_owned(),
            data.to_string_lossy().into_owned(),
        );
        single.login().unwrap();

        let records = single.records().unwrap();
        assert_eq!(records.len(), 2, "被删掉的根留下的进度要清掉");
        assert!(records.iter().any(|r| r.item_id == "d/剧一"));
        let record = records
            .iter()
            .find(|r| r.item_id.starts_with("f/"))
            .unwrap();
        assert_eq!(record.item_id, "f/剧一/S01E01.mkv");
        assert_eq!(record.parent_id.as_deref(), Some("d/剧一@1"));
        assert_eq!(record.poster_path.as_deref(), Some("img/剧一/poster.jpg"));
        assert!(single.detail(&record.item_id).is_ok());
        assert_eq!(
            single.play_source(&record.item_id).unwrap().position_seconds,
            120
        );

        // 再登录一次不会重复剥前缀。
        single.login().unwrap();
        assert_eq!(single.records().unwrap().len(), 2);
        assert!(single
            .records()
            .unwrap()
            .iter()
            .any(|r| r.item_id == record.item_id));

        let _ = fs::remove_dir_all(&first);
        let _ = fs::remove_dir_all(&second);
    }

    fn make_disc(folder: &Path) {
        touch(&folder.join("BDMV/index.bdmv"));
        touch(&folder.join("BDMV/MovieObject.bdmv"));
        touch(&folder.join("BDMV/PLAYLIST/00001.mpls"));
        touch(&folder.join("BDMV/STREAM/00001.m2ts"));
    }

    #[test]
    fn bdmv_folder_is_one_disc_item() {
        let root = temp_root("bdmv-folder");
        let film = root.join("星际穿越 (2014)");
        make_disc(&film);
        touch(&film.join("poster.jpg"));
        fs::write(
            film.join("movie.nfo"),
            r#"<movie><title>星际穿越</title><year>2014</year>
<plot>穿越虫洞。</plot><rating>9.4</rating></movie>"#,
        )
        .unwrap();

        let source = make_source(&root);
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(page.total, 1, "一张盘只能是一个条目，不能展开 STREAM");
        let item = &page.items[0];
        assert_eq!(item.title, "星际穿越");
        assert_eq!(item.kind, MediaKind::Movie);
        assert_eq!(item.poster_path.as_deref(), Some("img/星际穿越 (2014)/poster.jpg"));

        let play = source.play_source(&item.id).unwrap();
        assert!(play.disc, "BDMV 目录要标成原盘");
        assert_eq!(Path::new(&play.url), film);
        assert!(source.detail(&item.id).is_ok());

        // 进度按目录条目存，能续播。
        source.report_progress(&item.id, 300, 7200).unwrap();
        let play = source.play_source(&item.id).unwrap();
        assert_eq!(play.position_seconds, 300);

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn root_that_contains_bdmv_is_the_movie() {
        let root = temp_root("bdmv-root-folder");
        make_disc(&root);
        touch(&root.join("poster.jpg"));

        let source = make_source(&root);
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(page.total, 1);
        assert_eq!(page.items[0].title, clean_title(&file_name(&root)));
        assert_eq!(page.items[0].poster_path.as_deref(), Some("img/poster.jpg"));

        let play = source.play_source(&page.items[0].id).unwrap();
        assert!(play.disc);
        assert_eq!(Path::new(&play.url), root);

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn root_that_is_a_bdmv_dir_uses_parent_name() {
        let outer = temp_root("bdmv-self");
        let bdmv = outer.join("星际穿越 (2014)/BDMV");
        make_disc(outer.join("星际穿越 (2014)").as_path());

        let source = make_source(&bdmv);
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(page.total, 1, "BDMV 根不能再展开 STREAM");
        assert_eq!(page.items[0].title, "星际穿越");

        let play = source.play_source(&page.items[0].id).unwrap();
        assert!(play.disc);
        assert_eq!(Path::new(&play.url), bdmv);

        let _ = fs::remove_dir_all(&outer);
    }

    #[test]
    fn multi_disc_collection_lists_each_disc() {
        let root = temp_root("bdmv-collection");
        make_disc(&root.join("合集/Disc1"));
        make_disc(&root.join("合集/Disc2"));

        let source = make_source(&root);
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(page.total, 2);
        let titles: Vec<_> = page.items.iter().map(|i| i.title.clone()).collect();
        assert!(titles.contains(&"Disc1".to_string()));
        assert!(titles.contains(&"Disc2".to_string()));
        for item in &page.items {
            let play = source.play_source(&item.id).unwrap();
            assert!(play.disc, "{} 应该是原盘", item.title);
            assert!(Path::new(&play.url).is_dir());
        }

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn bdmv_in_the_second_root_gets_its_prefix() {
        let first = temp_root("bdmv-multi-first");
        let second = temp_root("bdmv-multi-second");
        touch(&first.join("普通电影.mkv"));
        make_disc(&second.join("原盘电影"));
        touch(&second.join("原盘电影/poster.jpg"));

        let mut source = LocalSource::new_with_roots(
            "local-multi".into(),
            "多目录".into(),
            vec![
                first.to_string_lossy().into_owned(),
                second.to_string_lossy().into_owned(),
            ],
            first.join(".data").to_string_lossy().into_owned(),
        );
        source.login().unwrap();

        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(page.total, 2);
        let disc = page
            .items
            .iter()
            .find(|item| item.title == "原盘电影")
            .unwrap();
        let prefix = root_prefix(&second);
        assert!(disc.id.starts_with(&format!("f/{prefix}")), "{}", disc.id);
        assert_eq!(
            disc.poster_path.as_deref(),
            Some(format!("img/{prefix}原盘电影/poster.jpg").as_str())
        );

        let play = source.play_source(&disc.id).unwrap();
        assert!(play.disc);
        assert_eq!(Path::new(&play.url), second.join("原盘电影"));

        let _ = fs::remove_dir_all(&first);
        let _ = fs::remove_dir_all(&second);
    }

    #[test]
    fn bdmv_progress_survives_adding_second_root() {
        let first = temp_root("bdmv-migrate-first");
        let second = temp_root("bdmv-migrate-second");
        make_disc(&first.join("原盘电影"));
        let data = first.join(".data");

        let mut single = LocalSource::new(
            "local-1".into(),
            "本地文件".into(),
            first.to_string_lossy().into_owned(),
            data.to_string_lossy().into_owned(),
        );
        single.login().unwrap();
        let page = single
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        let item_id = page.items[0].id.clone();
        single.report_progress(&item_id, 300, 7200).unwrap();

        let prefix = root_prefix(&first);
        let mut multi = LocalSource::new_with_roots(
            "local-1".into(),
            "本地文件".into(),
            vec![
                first.to_string_lossy().into_owned(),
                second.to_string_lossy().into_owned(),
            ],
            data.to_string_lossy().into_owned(),
        );
        multi.login().unwrap();

        // 目录型原盘的 f/ 条目也要补上所在根的前缀，不能当死记录删掉。
        let expected = format!("f/{prefix}原盘电影");
        let record = multi
            .records()
            .unwrap()
            .into_iter()
            .find(|record| record.item_id == expected)
            .expect("BDMV 进度应该保留并迁移到新前缀");
        assert_eq!(record.position_seconds, 300);

        let play = multi.play_source(&expected).unwrap();
        assert!(play.disc);
        assert_eq!(play.position_seconds, 300);
        assert_eq!(Path::new(&play.url), first.join("原盘电影"));

        let _ = fs::remove_dir_all(&first);
        let _ = fs::remove_dir_all(&second);
    }

    #[test]
    fn multi_disc_collection_keeps_discs_next_to_extras() {
        let root = temp_root("bdmv-collection-mixed");
        make_disc(&root.join("合集/Disc1"));
        make_disc(&root.join("合集/Disc2"));
        touch(&root.join("合集/花絮.mkv"));

        let source = make_source(&root);
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(page.total, 3, "两张盘 + 一条花絮视频都要在库里");

        for title in ["Disc1", "Disc2"] {
            let item = page.items.iter().find(|item| item.title == title).unwrap();
            let play = source.play_source(&item.id).unwrap();
            assert!(play.disc, "{title} 应该是原盘");
            assert!(Path::new(&play.url).is_dir());
        }
        assert!(page.items.iter().any(|item| item.title == "花絮"));

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn deleted_iso_is_not_a_playable_disc() {
        let root = temp_root("iso-deleted");
        let iso = root.join("电影.iso");
        touch(&iso);

        let source = make_source(&root);
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        let item_id = page.items[0].id.clone();
        fs::remove_file(&iso).unwrap();

        let error = source.play_source(&item_id).unwrap_err();
        assert!(
            error.to_string().contains("文件不存在"),
            "删掉的 ISO 不能继续返回原盘地址：{error}"
        );

        let _ = fs::remove_dir_all(&root);
    }

    // —— 本地库「已观看」推导与标记 ——

    /// 直接读源自己的进度文件（测试断言写入内容用）。
    fn read_progress(source: &LocalSource) -> ProgressFile {
        let path = source.progress_file().unwrap();
        let bytes = fs::read(&path).unwrap();
        serde_json::from_slice(&bytes).unwrap()
    }

    /// 在列表结果里按 id 查 `is_watched`（UI 消费角标同款：重拉列表再查）。
    fn watched_of(items: &[MediaItem], id: &str) -> Option<bool> {
        items.iter().find(|i| i.id == id).and_then(|i| i.is_watched)
    }

    /// 从进度文件读某集条目的 (position, duration)。
    fn episode_progress(source: &LocalSource, rel: &str) -> (u64, u64) {
        let progress = read_progress(source);
        let key = format!("f/{}", encode_id(rel));
        let entry = &progress.items[&key];
        (entry.position, entry.duration)
    }

    #[test]
    fn film_and_episode_list_items_report_watched() {
        let root = temp_root("watched-film-episode");
        touch(&root.join("电影甲.mkv"));
        touch(&root.join("电影乙.mkv"));
        touch(&root.join("一部剧/Season 01/S01E01.mkv"));
        touch(&root.join("一部剧/Season 01/S01E02.mkv"));

        let source = make_source(&root);
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        let film_a = page
            .items
            .iter()
            .find(|i| i.title == "电影甲")
            .unwrap()
            .id
            .clone();
        let film_b = page
            .items
            .iter()
            .find(|i| i.title == "电影乙")
            .unwrap()
            .id
            .clone();

        // 无进度 → None（不发 Some(false)）。
        assert_eq!(watched_of(&page.items, &film_a), None);
        assert_eq!(watched_of(&page.items, &film_b), None);

        // 恰好 95% 算看完；94% 不算。
        source.report_progress(&film_a, 95, 100).unwrap();
        source.report_progress(&film_b, 94, 100).unwrap();
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(watched_of(&page.items, &film_a), Some(true));
        assert_eq!(watched_of(&page.items, &film_b), None);

        // 单集与电影同口径。
        let show = page
            .items
            .iter()
            .find(|i| i.kind == MediaKind::Series)
            .unwrap();
        let episodes = source
            .children(&show.id, 1, 60, &ListQuery::default())
            .unwrap();
        let ep1 = episodes.items[0].id.clone();
        let ep2 = episodes.items[1].id.clone();
        assert!(episodes.items.iter().all(|i| i.is_watched.is_none()));
        source.report_progress(&ep1, 100, 100).unwrap();
        source.report_progress(&ep2, 50, 100).unwrap();
        let episodes = source
            .children(&show.id, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(watched_of(&episodes.items, &ep1), Some(true));
        assert_eq!(watched_of(&episodes.items, &ep2), None);

        // 回归：detail() 电影 / 单集的行为与之前一致。
        assert_eq!(source.detail(&film_a).unwrap().is_watched, Some(true));
        assert_eq!(source.detail(&film_b).unwrap().is_watched, None);
        assert_eq!(source.detail(&ep1).unwrap().is_watched, Some(true));
        assert_eq!(source.detail(&ep2).unwrap().is_watched, None);

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn show_and_season_items_report_watched() {
        let root = temp_root("watched-show-season");
        touch(&root.join("两季剧/Season 01/S01E01.mkv"));
        touch(&root.join("两季剧/Season 01/S01E02.mkv"));
        touch(&root.join("两季剧/Season 02/S02E01.mkv"));

        let source = make_source(&root);
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        let show = page
            .items
            .iter()
            .find(|i| i.kind == MediaKind::Series)
            .unwrap();
        let show_id = show.id.clone();
        // 什么都没看 → None。
        assert_eq!(show.is_watched, None);

        let seasons = source
            .children(&show_id, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(seasons.total, 2);
        let s1 = seasons
            .items
            .iter()
            .find(|i| i.season_number == Some(1))
            .unwrap()
            .id
            .clone();
        let s2 = seasons
            .items
            .iter()
            .find(|i| i.season_number == Some(2))
            .unwrap()
            .id
            .clone();
        assert!(seasons.items.iter().all(|i| i.is_watched.is_none()));

        let eps1 = source.children(&s1, 1, 60, &ListQuery::default()).unwrap();
        let e11 = eps1.items[0].id.clone();
        let e12 = eps1.items[1].id.clone();

        // 差一集：第 1 季没看完 → 季 None；剧更没有。
        source.report_progress(&e11, 100, 100).unwrap();
        source.report_progress(&e12, 50, 100).unwrap();
        let seasons = source
            .children(&show_id, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(watched_of(&seasons.items, &s1), None);

        // 第 1 季全看完 → 季 Some(true)；剧还差第 2 季一集，仍 None。
        source.report_progress(&e12, 100, 100).unwrap();
        let seasons = source
            .children(&show_id, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(watched_of(&seasons.items, &s1), Some(true));
        assert_eq!(watched_of(&seasons.items, &s2), None);
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(watched_of(&page.items, &show_id), None);

        // 第 2 季也看完 → 季与剧都 Some(true)。
        let eps2 = source.children(&s2, 1, 60, &ListQuery::default()).unwrap();
        source.report_progress(&eps2.items[0].id, 95, 100).unwrap();
        let seasons = source
            .children(&show_id, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(watched_of(&seasons.items, &s2), Some(true));
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(watched_of(&page.items, &show_id), Some(true));

        // detail() 的季 / 剧与列表同口径。
        assert_eq!(source.detail(&s1).unwrap().is_watched, Some(true));
        assert_eq!(source.detail(&s2).unwrap().is_watched, Some(true));
        assert_eq!(source.detail(&show_id).unwrap().is_watched, Some(true));

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn show_without_episodes_is_never_watched() {
        let root = temp_root("watched-empty");
        touch(&root.join("一部电影.mkv"));

        let mut source = make_source(&root);
        // 扫描不会产出没有集的剧，但推导不能把它们误判成已看（空集 all 为 true）。
        source.index.shows.push(Show {
            rel: "空剧".into(),
            title: "空剧".into(),
            year: None,
            seasons: Vec::new(),
            meta: Scrape::default(),
        });
        source.index.shows.push(Show {
            rel: "两季空剧".into(),
            title: "两季空剧".into(),
            year: None,
            seasons: vec![
                Season {
                    number: 1,
                    episodes: Vec::new(),
                },
                Season {
                    number: 2,
                    episodes: Vec::new(),
                },
            ],
            meta: Scrape::default(),
        });

        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        let empty_show = page.items.iter().find(|i| i.title == "空剧").unwrap();
        assert_eq!(empty_show.is_watched, None);
        let two_empty = page
            .items
            .iter()
            .find(|i| i.title == "两季空剧")
            .unwrap()
            .id
            .clone();

        // 多季全空 → 季条目也是 None。
        let seasons = source
            .children(&two_empty, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(seasons.total, 2);
        assert!(seasons.items.iter().all(|i| i.is_watched.is_none()));

        // detail() 同样给 None。
        assert_eq!(source.detail(&empty_show.id).unwrap().is_watched, None);
        assert_eq!(source.detail(&two_empty).unwrap().is_watched, None);
        for season in &seasons.items {
            assert_eq!(source.detail(&season.id).unwrap().is_watched, None);
        }

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn set_watched_marks_and_unmarks_every_episode() {
        let root = temp_root("watched-set");
        touch(&root.join("一部电影.mkv"));
        touch(&root.join("两季剧/Season 01/S01E01.mkv"));
        touch(&root.join("两季剧/Season 01/S01E02.mkv"));
        touch(&root.join("两季剧/Season 02/S02E01.mkv"));

        let source = make_source(&root);
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        let film = page
            .items
            .iter()
            .find(|i| i.kind == MediaKind::Movie)
            .unwrap()
            .id
            .clone();
        let show_id = page
            .items
            .iter()
            .find(|i| i.kind == MediaKind::Series)
            .unwrap()
            .id
            .clone();
        let seasons = source
            .children(&show_id, 1, 60, &ListQuery::default())
            .unwrap();
        let s1 = seasons
            .items
            .iter()
            .find(|i| i.season_number == Some(1))
            .unwrap()
            .id
            .clone();
        let s2 = seasons
            .items
            .iter()
            .find(|i| i.season_number == Some(2))
            .unwrap()
            .id
            .clone();

        // 第 1 季第 1 集先有点进度：验证取消标记保留时长、只清位置。
        let eps1 = source.children(&s1, 1, 60, &ListQuery::default()).unwrap();
        let e11 = eps1.items[0].id.clone();
        source.report_progress(&e11, 120, 600).unwrap();

        // 标记整部剧：每一集都写满（没播过的记 1 秒），写的是集级 f/ 条目。
        source.set_watched(&show_id, true).unwrap();
        assert_eq!(
            episode_progress(&source, "两季剧/Season 01/S01E01.mkv"),
            (600, 600),
            "已知时长的集应写满原时长"
        );
        assert_eq!(
            episode_progress(&source, "两季剧/Season 01/S01E02.mkv"),
            (1, 1),
            "没播过的集应记 1 秒即 100%"
        );
        assert_eq!(
            episode_progress(&source, "两季剧/Season 02/S02E01.mkv"),
            (1, 1)
        );

        // 列表项随之已看：剧、两季、每一集。
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(watched_of(&page.items, &show_id), Some(true));
        let seasons = source
            .children(&show_id, 1, 60, &ListQuery::default())
            .unwrap();
        assert!(seasons.items.iter().all(|i| i.is_watched == Some(true)));
        for season_id in [&s1, &s2] {
            let episodes = source
                .children(season_id, 1, 60, &ListQuery::default())
                .unwrap();
            assert!(episodes.items.iter().all(|i| i.is_watched == Some(true)));
        }
        assert_eq!(source.detail(&show_id).unwrap().is_watched, Some(true));

        // 取消标记：各集进度清零、时长保留，全部回到 None。
        source.set_watched(&show_id, false).unwrap();
        assert_eq!(
            episode_progress(&source, "两季剧/Season 01/S01E01.mkv"),
            (0, 600),
            "取消标记只清位置，时长要保留"
        );
        assert_eq!(
            episode_progress(&source, "两季剧/Season 01/S01E02.mkv"),
            (0, 1)
        );
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(watched_of(&page.items, &show_id), None);
        let episodes = source.children(&s1, 1, 60, &ListQuery::default()).unwrap();
        assert!(episodes.items.iter().all(|i| i.is_watched.is_none()));

        // 只标记第 2 季：不碰第 1 季，剧仍差第 1 季 → None。
        source.set_watched(&s2, true).unwrap();
        let episodes = source.children(&s1, 1, 60, &ListQuery::default()).unwrap();
        assert!(episodes.items.iter().all(|i| i.is_watched.is_none()));
        let episodes = source.children(&s2, 1, 60, &ListQuery::default()).unwrap();
        assert!(episodes.items.iter().all(|i| i.is_watched == Some(true)));
        let page = source
            .items(LIBRARY_ID, 1, 60, &ListQuery::default())
            .unwrap();
        assert_eq!(watched_of(&page.items, &show_id), None);
        // 取消第 2 季标记 → 复位。
        source.set_watched(&s2, false).unwrap();
        assert_eq!(
            episode_progress(&source, "两季剧/Season 02/S02E01.mkv"),
            (0, 1)
        );

        // 回归：电影 / 单集仍写条目自身，行为不变。
        source.set_watched(&film, true).unwrap();
        assert_eq!(source.detail(&film).unwrap().is_watched, Some(true));
        source.set_watched(&film, false).unwrap();
        assert_eq!(source.detail(&film).unwrap().is_watched, None);
        source.set_watched(&e11, true).unwrap();
        assert_eq!(source.detail(&e11).unwrap().is_watched, Some(true));
        source.set_watched(&e11, false).unwrap();
        assert_eq!(source.detail(&e11).unwrap().is_watched, None);

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn strm_flavor_scans_and_resolves_url() {
        let root = temp_root("strm-flavor");
        let movie = root.join("沙丘 (2021)");
        fs::create_dir_all(&movie).unwrap();
        fs::write(
            movie.join("Dune.2021.strm"),
            b"#EXTVLCOPT:http-user-agent=Test/1.0\nhttps://cdn.example/dune.mkv\n",
        )
        .unwrap();
        fs::write(
            movie.join("Dune.2021.nfo"),
            b"<movie><title>Dune</title><year>2021</year></movie>",
        )
        .unwrap();
        fs::write(movie.join("poster.jpg"), b"img").unwrap();

        let mut source = LocalSource::new_strm(
            "strm-1".into(),
            "STRM 库".into(),
            vec![root.to_string_lossy().into_owned()],
            root.join(".data").to_string_lossy().into_owned(),
        );
        source.login().unwrap();
        assert_eq!(source.kind(), "strm");
        let page = source
            .items("local", 1, 20, &ListQuery::default())
            .unwrap();
        assert_eq!(page.items.len(), 1);
        assert_eq!(page.items[0].title, "Dune");
        assert_eq!(page.items[0].year, Some(2021));
        assert!(page.items[0].poster_path.as_deref().unwrap_or("").starts_with("img/"));

        let inputs = source.scrape_inputs();
        assert_eq!(inputs.len(), 1);
        // 走 trait 的路径（FFI/run_source 实际用的就是 Box<dyn MediaSource>）：
        // 只测具体类型会漏掉「trait 默认空实现盖住固有方法」这种错。
        assert_eq!(MediaSource::scrape_inputs(&source).len(), 1);
        assert_eq!(inputs[0].item_id, page.items[0].id);
        assert!(inputs[0].local_path.as_deref().unwrap_or("").ends_with("Dune.2021.strm"));

        let play = source.play_source(&page.items[0].id).unwrap();
        assert_eq!(play.url, "https://cdn.example/dune.mkv");
        assert_eq!(play.headers.len(), 1);
        assert_eq!(play.headers[0].name, "User-Agent");
        assert_eq!(play.headers[0].value, "Test/1.0");
    }

    #[test]
    fn local_flavor_ignores_strm_files() {
        let root = temp_root("strm-local");
        touch(&root.join("movie.strm"));
        let mut source = LocalSource::new(
            "local-1".into(),
            "本地".into(),
            root.to_string_lossy().into_owned(),
            root.join(".data").to_string_lossy().into_owned(),
        );
        assert!(source.login().is_err());
    }

}