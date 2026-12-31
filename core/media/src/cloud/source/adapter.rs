//! 把 115 / 夸克客户端适配成 [`MediaSource`](crate::sources::MediaSource)。
//!
//! 只做文件浏览器：目录 → 文件夹，视频文件 → 可播放条目；播放时才取直链，
//! 列目录不预取。进度只写本机 `data_dir`，不回写网盘。

use base64::Engine as _;
use std::sync::Arc;
use zeroize::Zeroize;

use crate::scrape::cache::ScrapeCache;

use crate::cloud::p115::{
    self, EntryFilter as P115Filter, P115, P115Options, P115Sort,
};
use crate::cloud::quark::{
    self, EntryFilter as QuarkFilter, Quark, QuarkOptions, QuarkSort,
};
use crate::catalog::presentation::{art_asset, Catalog, Watched};
use crate::error::{MediaError, Result};
use crate::models::{
    ImageSource, ItemSource, ListQuery, MediaBundle, MediaDetail, MediaInfo, MediaItem, MediaKind,
    MediaLibrary, Paged, PlayRecord, PlaySource,
};
use crate::sources::{MediaSource, SourceConfig};

use super::credential::CredentialFile;
use super::progress::ProgressStore;

/// 网盘类型。`as_str` 与 `SourceConfig.kind` / 三端注册表一致。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CloudKind {
    P115,
    Quark,
}

impl CloudKind {
    pub fn from_str(value: &str) -> Option<Self> {
        match value.trim().to_ascii_lowercase().as_str() {
            "p115" => Some(Self::P115),
            "quark" => Some(Self::Quark),
            _ => None,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::P115 => "p115",
            Self::Quark => "quark",
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            Self::P115 => "115 网盘",
            Self::Quark => "夸克网盘",
        }
    }
}

enum Client {
    P115(P115),
    Quark(Quark),
}

pub struct CloudSource {
    id: String,
    name: String,
    kind: CloudKind,
    root_id: String,
    proxy: String,
    client: Option<Client>,
    init_error: Option<String>,
    progress: ProgressStore,
    data_dir: String,
    catalog_owner: Option<String>,
    /// 手动刮削缓存（只读展示；写入由 `dv_scrape_run` 负责）。
    scrape: ScrapeCache,
}

impl CloudSource {
    fn new(config: &SourceConfig, kind: CloudKind) -> Self {
        let mut source = Self {
            id: config.id.clone(),
            name: config.name.clone(),
            kind,
            root_id: if config.root_id.trim().is_empty() {
                "0".to_owned()
            } else {
                config.root_id.trim().to_owned()
            },
            proxy: config.proxy.trim().to_owned(),
            client: None,
            init_error: None,
            progress: ProgressStore::new(&config.data_dir, &config.id),
            data_dir: config.data_dir.clone(),
            catalog_owner: catalog_account(config)
                .ok()
                .map(|owner| format!("{}:{owner}", config.kind)),
            scrape: ScrapeCache::open(std::path::Path::new(config.data_dir.trim())),
        };
        match build_client(kind, config, &source.proxy) {
            Ok(client) => source.client = Some(client),
            Err(error) => source.init_error = Some(error.to_string()),
        }
        source
    }

    #[cfg(test)]
    fn test_new(kind: CloudKind, client: Client, data_dir: &str) -> Self {
        Self {
            id: "cloud-test".to_owned(),
            name: "网盘".to_owned(),
            kind,
            root_id: "0".to_owned(),
            proxy: String::new(),
            client: Some(client),
            init_error: None,
            progress: ProgressStore::new(data_dir, "cloud-test"),
            data_dir: data_dir.to_owned(),
            catalog_owner: None,
            scrape: ScrapeCache::open(std::path::Path::new(data_dir)),
        }
    }

    fn client(&self) -> Result<&Client> {
        self.client.as_ref().ok_or_else(|| {
            MediaError::Other(
                self.init_error
                    .clone()
                    .unwrap_or_else(|| "网盘未登录，请先在源设置里登录".to_owned()),
            )
        })
    }

    fn catalog(&self) -> Option<Catalog> {
        let owner = self.catalog_owner.as_deref()?;
        Catalog::open(&self.data_dir, &self.id, owner)
    }

    fn watched(&self) -> Vec<(String, Watched)> {
        self.progress
            .entries()
            .into_iter()
            .map(|(id, entry)| {
                (
                    id,
                    Watched {
                        position: entry.position,
                        duration: entry.duration,
                        at: entry.at,
                        title: entry.title,
                        series: entry.series,
                        parent: entry.parent,
                        season: entry.season,
                        episode: entry.episode,
                        poster: entry.poster,
                    },
                )
            })
            .collect()
    }

    fn catalog_brief(&self, item_id: &str) -> Option<crate::catalog::presentation::Brief> {
        if !(item_id.starts_with("c:")
            || item_id.starts_with("s:")
            || item_id.starts_with("f:"))
        {
            return None;
        }
        self.catalog()?.brief(item_id, &self.watched())
    }

    fn catalog_image(&self, asset: i64, backdrop: bool) -> Option<ImageSource> {
        let path = self.catalog()?.art(asset, backdrop)?;
        self.art_source(path)
    }

    fn catalog_still(&self, asset: i64) -> Option<ImageSource> {
        let path = self.catalog()?.art_still(asset)?;
        self.art_source(path)
    }

    fn art_source(&self, path: String) -> Option<ImageSource> {
        if let Some(object_id) = path.strip_prefix("syncobj:") {
            if !crate::sync::object_store::is_valid_object_id(object_id) {
                return None;
            }
            if let Ok(Some(full)) =
                crate::sync::object_store::cache_touch(std::path::Path::new(&self.data_dir), object_id)
            {
                return Some(ImageSource {
                    url: file_url(&full),
                    headers: Vec::new(),
                    proxy: String::new(),
                    object_id: None,
                });
            }
            return Some(ImageSource {
                url: String::new(),
                headers: Vec::new(),
                proxy: String::new(),
                object_id: Some(object_id.to_owned()),
            });
        }
        if crate::sync::object_store::is_remote_image_url(&path) {
            return Some(ImageSource {
                url: path,
                headers: Vec::new(),
                proxy: self.proxy.clone(),
                object_id: None,
            });
        }
        let local = std::path::Path::new(&path);
        let full = if local.is_absolute() {
            local.to_path_buf()
        } else {
            std::path::Path::new(&self.data_dir).join(local)
        };
        let base = std::fs::canonicalize(&self.data_dir).ok()?;
        let canon = std::fs::canonicalize(&full).ok()?;
        if !canon.starts_with(&base) || !canon.is_file() {
            return None;
        }
        Some(ImageSource {
            url: file_url(&canon),
            headers: Vec::new(),
            proxy: String::new(),
            object_id: None,
        })
    }

    fn list_dir(
        &self,
        dir_id: &str,
        dir_name: &str,
        page: i32,
        page_size: i32,
        query: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        let page = page.max(1);
        let client = self.client()?;
        // 夸克服务端每页硬上限 100（client.list_dir 内部会夹），适配器必须按
        // 同一个值夹取，否则 Paged.page_size 回报的是比实际生效更大的请求值，
        // UI 按它算页数会少算。115 的上限是 500，保持不变。
        let page_size = match client {
            Client::P115(_) => page_size.clamp(1, 500),
            Client::Quark(_) => page_size.clamp(1, quark::MAX_PAGE_SIZE as i32),
        };
        let parent = encode_dir(dir_id, dir_name);
        struct RawEntry {
            id: String,
            name: String,
            is_dir: bool,
            thumb: String,
        }
        let (entries, total): (Vec<RawEntry>, u64) = match client {
            Client::P115(client) => {
                let sort = match query.sort.as_deref() {
                    Some("name") => P115Sort::Name,
                    Some("size") => P115Sort::Size,
                    Some("added") | Some("release") | Some("rating") => P115Sort::UpdateTime,
                    _ => P115Sort::UpdateTime,
                };
                // 默认最近修改优先；显式排序才跟随 ascending / descending。
                let asc = query.sort.is_some() && !query.descending;
                let offset = (page as u64 - 1) * page_size as u64;
                let page = client
                    .list_dir(dir_id, offset, page_size as u32, sort, asc, P115Filter::All)
                    .map_err(cloud_error)?;
                (
                    page.entries
                        .into_iter()
                        .map(|entry| RawEntry {
                            id: entry.id,
                            name: entry.name,
                            is_dir: entry.is_dir,
                            thumb: entry.thumb_url,
                        })
                        .collect(),
                    page.total,
                )
            }
            Client::Quark(client) => {
                let sort = match query.sort.as_deref() {
                    Some("name") => QuarkSort::Name,
                    _ => QuarkSort::UpdatedAt,
                };
                let asc = query.sort.is_some() && !query.descending;
                let page = client
                    .list_dir(dir_id, page as u32, page_size as u32, sort, asc, QuarkFilter::All)
                    .map_err(cloud_error)?;
                (
                    page.entries
                        .into_iter()
                        .map(|entry| RawEntry {
                            id: entry.id,
                            name: entry.name,
                            is_dir: entry.is_dir,
                            thumb: entry.thumbnail,
                        })
                        .collect(),
                    page.total,
                )
            }
        };

        let want_dirs = query.kinds.is_empty()
            || query
                .kinds
                .iter()
                .any(|kind| matches!(kind.as_str(), "folder" | "directory"));
        let want_files = query.kinds.is_empty()
            || query.kinds.iter().any(|kind| {
                matches!(kind.as_str(), "video" | "movie" | "episode" | "tv" | "series")
            });

        let mut items = Vec::with_capacity(entries.len());
        for entry in entries {
            if entry.is_dir {
                if want_dirs {
                    items.push(self.entry_item(
                        &entry.id,
                        &entry.name,
                        true,
                        &entry.thumb,
                        &parent,
                    ));
                }
            } else if want_files && is_video(&entry.name) {
                items.push(self.entry_item(
                    &entry.id,
                    &entry.name,
                    false,
                    &entry.thumb,
                    &parent,
                ));
            }
        }

        Ok(Paged {
            items,
            total: total.min(i64::MAX as u64) as i64,
            page,
            page_size,
            has_more: None, next_cursor: None, meta: None,
        })
    }

    fn entry_item(
        &self,
        raw_id: &str,
        name: &str,
        is_dir: bool,
        thumb: &str,
        parent: &str,
    ) -> MediaItem {
        let id = if is_dir {
            encode_dir(raw_id, name)
        } else {
            encode_file(raw_id, name)
        };
        let progress = self.progress.get(&id);
        let cached = self.scrape.get(&self.id, &id);
        let poster = cached
            .and_then(|item| item.poster.as_ref())
            .map(|_| format!("scrape/{}", encode_cache_id(&id)))
            .or_else(|| (!thumb.trim().is_empty()).then(|| thumb.to_owned()));
        MediaItem {
            id,
            title: cached
                .and_then(|item| item.title.clone())
                .unwrap_or_else(|| clean_title(name)),
            kind: if is_dir { MediaKind::Folder } else { MediaKind::Video },
            source_id: self.id.clone(),
            poster_path: poster,
            parent_id: Some(parent.to_owned()),
            parent_title: None,
            year: cached.and_then(|item| item.year).or_else(|| year_of(name)),
            runtime_seconds: cached
                .and_then(|item| item.runtime_seconds)
                .or_else(|| (progress.duration > 0).then_some(progress.duration)),
            progress: if progress.duration == 0 {
                0.0
            } else {
                (progress.position as f64 / progress.duration as f64).clamp(0.0, 1.0)
            },
            is_favorite: false,
            is_watched: None,
            overview: None,
            resolution: resolution_label(name),
            last_played: (progress.at > 0).then_some(progress.at as i64),
            season_number: None,
            episode_number: None,
            episode_count: None,
            local_episode_count: None,
            season_count: None,
            rating: cached.and_then(|item| item.rating),
            release_date: cached
                .and_then(|item| item.year)
                .map(|year| format!("{year}-01-01")),
            status: None,
            backdrop_path: None,
            group_key: None,
            single_child_id: None,
            sources: Vec::new(),
            tmdb_id: None,
            imdb_id: None,
        }
    }

    fn playable(&self, item_id: &str) -> Result<PlaySource> {
        let node = decode_node(item_id)?;
        let name = match &node {
            Node::Dir { name, .. } => {
                return Err(MediaError::Other(format!(
                    "{} 是文件夹，不能直接播放",
                    clean_title(name)
                )))
            }
            Node::File { name, .. } => name,
        };
        let client = self.client()?;
        struct Link {
            url: String,
            headers: Vec<crate::models::HttpHeader>,
        }
        let link = match client {
            Client::P115(client) => {
                let Node::File { raw, .. } = &node else {
                    unreachable!()
                };
                let info = client.file_info(Some(raw), None).map_err(cloud_error)?;
                if info.pickcode.trim().is_empty() {
                    return Err(MediaError::Other("115 没有返回这个文件的 pickcode".into()));
                }
                let link = client.play_url(&info.pickcode).map_err(cloud_error)?;
                Link {
                    url: link.url,
                    headers: link.headers,
                }
            }
            Client::Quark(client) => {
                let Node::File { raw, .. } = &node else {
                    unreachable!()
                };
                let link = client.play_url(raw).map_err(cloud_error)?;
                Link {
                    url: link.url,
                    headers: link.headers,
                }
            }
        };
        let progress = self.progress.get(item_id);
        let cached = self.scrape.get(&self.id, item_id);
        Ok(PlaySource {
            item_id: item_id.to_owned(),
            title: cached
                .and_then(|item| item.title.clone())
                .unwrap_or_else(|| clean_title(name)),
            url: link.url,
            headers: link.headers,
            is_direct: true,
            disc: false,
            media_guid: String::new(),
            video_guid: None,
            audio_guid: None,
            subtitle_guid: None,
            position_seconds: progress.position,
            duration_seconds: progress.duration,
            overview: cached.and_then(|item| item.overview.clone()),
            poster_path: cached
                .and_then(|item| item.poster.as_ref())
                .map(|_| format!("scrape/{}", encode_cache_id(item_id))),
            resolution: resolution_label(name),
            color_range: None,
            dolby_vision: false,
            dv_profile: None,
            video_codec: None,
            audio_codec: None,
            audio_streams: Vec::new(),
            subtitle_streams: Vec::new(),
            proxy: self.proxy.clone(),
            audio_url: String::new(),
            decryption_key: String::new(),
        })
    }
}

fn encode_cache_id(item_id: &str) -> String {
    base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(item_id.as_bytes())
}

fn decode_cache_id(encoded: &str) -> Option<String> {
    let bytes = base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(encoded)
        .ok()?;
    String::from_utf8(bytes).ok()
}

fn file_url(path: &std::path::Path) -> String {
    let raw = path.to_string_lossy().replace('\\', "/");
    let mut out = String::from("file://");
    for part in raw.split('/').filter(|part| !part.is_empty()) {
        out.push('/');
        out.push_str(&crate::error::percent_encode(part));
    }
    out
}

fn build_client(kind: CloudKind, config: &SourceConfig, proxy: &str) -> crate::cloud::CloudResult<Client> {
    let mut credential = CredentialFile::parse(&config.credential)?;
    if credential.kind != kind.as_str() {
        return Err(crate::cloud::CloudError::new(
            crate::cloud::CloudErrorKind::InvalidInput,
            "网盘凭据类型与源类型不一致，请重新登录",
        ));
    }
    let mut cookie = std::mem::take(&mut credential.cookie);
    let result = match kind {
        CloudKind::P115 => {
            let credential = p115::Credential::parse(&cookie)?;
            P115::with_credential(
                credential,
                P115Options {
                    proxy: proxy.to_owned(),
                    ..P115Options::default()
                },
            )
            .map(Client::P115)
        }
        CloudKind::Quark => {
            let credential = quark::Credential::parse(&cookie)?;
            Quark::with_credential(
                credential,
                QuarkOptions {
                    proxy: proxy.to_owned(),
                    ..QuarkOptions::default()
                },
            )
            .map(Client::Quark)
        }
    };
    cookie.zeroize();
    result
}

pub(crate) fn catalog_account(config: &SourceConfig) -> std::result::Result<String, String> {
    catalog_account_for(&config.kind, &config.credential)
}

pub(crate) fn catalog_account_for(kind: &str, credential: &str) -> std::result::Result<String, String> {
    use sha2::{Digest, Sha256};
    let credential = CredentialFile::parse(credential).map_err(|e| e.to_string())?;
    if credential.kind != kind {
        return Err("网盘账号类型不匹配".into());
    }
    // 旧凭据不含用户 ID 时宁可重新确认，也不按可重复的昵称合并账号。
    let identity = if credential.user_id.is_empty() {
        &credential.cookie
    } else {
        &credential.user_id
    };
    Ok(format!("{:x}", Sha256::digest(identity.as_bytes())))
}

/// 一次扫描内复用同一个云端 client、连接池和共享限速器。
///
/// 会话只借用现有 [`SourceConfig`] 注入凭据；不保存、复制或打印 Cookie。
/// 扫描任务结束时随会话一起释放。
pub(crate) struct CloudScanSession {
    source_id: String,
    account: String,
    limiter: Arc<crate::cloud::RateLimiter>,
    client: Client,
}

impl std::fmt::Debug for CloudScanSession {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let account = if self.account.is_empty() { "missing" } else { "bound" };
        f.debug_struct("CloudScanSession")
            .field("source_id", &self.source_id)
            .field("account", &account)
            .field("limiter", &self.limiter)
            .finish_non_exhaustive()
    }
}

impl CloudScanSession {
    pub(crate) fn open(config: &SourceConfig) -> std::result::Result<Self, String> {
        let kind = CloudKind::from_str(&config.kind).ok_or("未知网盘类型")?;
        let client = build_client(kind, config, &config.proxy).map_err(|e| e.to_string())?;
        let account = catalog_account(config)?;
        let limiter = client_limiter(&client);
        Ok(Self {
            source_id: config.id.clone(),
            account,
            limiter,
            client,
        })
    }

    pub(crate) fn source_id(&self) -> &str {
        &self.source_id
    }

    pub(crate) fn max_page_limit(&self) -> u32 {
        match &self.client {
            Client::P115(_) => p115::MAX_PAGE_LIMIT,
            Client::Quark(_) => quark::MAX_PAGE_SIZE,
        }
    }

    pub(crate) fn page(
        &self,
        raw: &str,
        cursor: u64,
        limit: u32,
        sort: &str,
        descending: bool,
    ) -> std::result::Result<crate::catalog::Page, String> {
        read_catalog_page(&self.client, &self.source_id, raw, cursor, limit, sort, descending)
    }

    #[cfg(test)]
    fn test_new(kind: CloudKind, source_id: &str, client: Client) -> Self {
        let limiter = client_limiter(&client);
        Self {
            source_id: source_id.to_owned(),
            account: format!("{}:test-account", kind.as_str()),
            limiter,
            client,
        }
    }

    #[cfg(test)]
    fn limiter(&self) -> Arc<crate::cloud::RateLimiter> {
        self.limiter.clone()
    }
}

fn client_limiter(client: &Client) -> Arc<crate::cloud::RateLimiter> {
    match client {
        Client::P115(client) => client.http.limiter.clone(),
        Client::Quark(client) => client.http.limiter.clone(),
    }
}

pub(crate) fn catalog_page(
    config: &SourceConfig, raw: &str, cursor: u64, limit: u32, sort: &str, descending: bool,
) -> std::result::Result<crate::catalog::Page, String> {
    let kind = CloudKind::from_str(&config.kind).ok_or("未知网盘类型")?;
    let client = build_client(kind, config, &config.proxy).map_err(|e| e.to_string())?;
    read_catalog_page(&client, &config.id, raw, cursor, limit, sort, descending)
}

pub(crate) fn catalog_sidecar(config: &SourceConfig, node: &crate::catalog::Node) -> std::result::Result<Vec<u8>, String> {
    use std::io::Read;
    let ext = node.name.rsplit('.').next().unwrap_or("").to_ascii_lowercase();
    let limit = match (node.kind.as_str(), ext.as_str()) {
        ("nfo", "nfo") => crate::scrape::nfo::MAX_NFO_BYTES,
        ("image", "jpg" | "jpeg" | "png" | "webp") => 8 * 1024 * 1024,
        _ => return Err("不是受支持的元数据文件".into()),
    };
    if node.size == 0 || node.size > limit || node.source != config.id {
        return Err("侧车文件大小或账号无效".into());
    }
    let kind = CloudKind::from_str(&config.kind).ok_or("未知网盘类型")?;
    let client = build_client(kind, config, &config.proxy).map_err(|_| "网盘未连接")?;
    let (url, headers) = match client {
        Client::P115(c) => {
            let f = c.file_info(Some(&node.raw), None).map_err(|_| "无法核对 115 侧车文件")?;
            if f.is_dir || f.id != node.raw || f.name != node.name || f.size != node.size {
                return Err("侧车文件有变化，请重新扫描".into());
            }
            let link = c.play_url(&f.pickcode).map_err(|_| "无法读取 115 侧车文件")?;
            (p115::trusted_115_url(&link.url).map_err(|_| "115 文件地址不可信")?, link.headers)
        }
        Client::Quark(c) => {
            let link = c.play_url(&node.raw).map_err(|_| "无法读取夸克侧车文件")?;
            (quark::trusted_quark_url(&link.url).map_err(|_| "夸克文件地址不可信")?, link.headers)
        }
    };
    let mut http = reqwest::blocking::Client::builder().timeout(std::time::Duration::from_secs(10))
        .redirect(reqwest::redirect::Policy::none());
    if let Some(proxy) = crate::sources::normalize_proxy(&config.proxy) {
        http = http.proxy(reqwest::Proxy::all(proxy).map_err(|_| "代理地址无效")?);
    }
    let mut request = http.build().map_err(|_| "无法建立侧车连接")?.get(url);
    for header in headers { request = request.header(header.name, header.value); }
    let response = request.send().map_err(|_| "侧车下载失败")?;
    if !response.status().is_success() { return Err(format!("侧车下载失败：HTTP {}", response.status().as_u16())); }
    let mut bytes = Vec::new();
    response.take(node.size + 1).read_to_end(&mut bytes).map_err(|_| "侧车读取中断")?;
    if bytes.len() as u64 != node.size { return Err("侧车文件长度不符".into()); }
    Ok(bytes)
}

fn read_catalog_page(
    client: &Client, source: &str, raw: &str, cursor: u64, limit: u32, sort: &str, descending: bool,
) -> std::result::Result<crate::catalog::Page, String> {
    use crate::catalog::{Node as Entry, Page};
    let make = |raw: String, name: String, folder: bool, size: u64, modified: i64| {
        let kind = if folder { "folder" } else if is_video(&name) { "video" } else {
            match name.rsplit('.').next().unwrap_or("").to_ascii_lowercase().as_str() {
                "nfo" => "nfo",
                "jpg" | "jpeg" | "png" | "webp" => "image",
                "srt" | "sub" | "ass" | "ssa" | "vtt" | "sup" => "subtitle",
                _ => "other",
            }
        };
        let id = if folder { encode_dir(&raw,&name) } else { encode_file(&raw,&name) };
        Entry { source: source.to_owned(), raw, name, size, modified, kind:kind.into(),
            item_id:format!("{source}:{id}"), thumb:String::new() }
    };
    // 游标基于原始列表而非视频数量。纯字幕页也要继续翻页。
    let page = match client {
        Client::P115(c) => {
            let order = match sort { "size"=>P115Sort::Size, "modified"=>P115Sort::UpdateTime, _=>P115Sort::Name };
            let p = c.list_dir(raw,cursor,limit,order,!descending,P115Filter::All).map_err(|e|e.to_string())?;
            if p.offset != cursor || p.next_offset != cursor.saturating_add(p.entries.len() as u64) {
                return Err("115 分页内容不完整，请刷新目录".into());
            }
            Page { next:p.has_more.then_some(p.next_offset), nodes:p.entries.into_iter()
                .map(|e|make(e.id,e.name,e.is_dir,e.size,e.updated_at.parse().unwrap_or(0))).collect() }
        }
        Client::Quark(c) => {
            let order = if sort=="modified" {QuarkSort::UpdatedAt} else {QuarkSort::Name};
            let number = u32::try_from(cursor.max(1)).map_err(|_|"页码超出范围")?;
            let p = c.list_dir(raw,number,limit,order,!descending,QuarkFilter::All).map_err(|e|e.to_string())?;
            if p.has_more && p.entries.len() < p.size as usize {
                return Err("夸克分页内容不完整，请刷新目录".into());
            }
            Page { next:p.has_more.then_some(p.next_page as u64), nodes:p.entries.into_iter()
                .map(|e|make(e.id,e.name,e.is_dir,e.size,if e.updated_at>10_000_000_000 {e.updated_at/1000} else {e.updated_at})).collect() }
        }
    };
    if page.next.is_some_and(|next|next<=cursor || page.nodes.is_empty()) {
        return Err("网盘分页没有前进，请稍后重试".into());
    }
    Ok(page)
}

fn cloud_error(error: crate::cloud::CloudError) -> MediaError {
    MediaError::Other(format!("{}: {}", error.code(), error.message()))
}

impl MediaSource for CloudSource {
    fn kind(&self) -> &'static str {
        self.kind.as_str()
    }

    fn name(&self) -> &str {
        &self.name
    }

    fn login(&mut self) -> Result<()> {
        let client = self.client()?;
        // 登录只验证凭据。来源名保持用户配置的名称，账号资料由 catalog::profile
        // 单独展示，避免把接口返回的掩码手机号写进所有资源卡片和版本标签。
        match client {
            Client::P115(client) => { client.check_login().map_err(cloud_error)?; }
            Client::Quark(client) => { client.check_login().map_err(cloud_error)?; }
        }
        Ok(())
    }

    fn libraries(&self) -> Result<Vec<MediaLibrary>> {
        Ok(vec![MediaLibrary {
            id: "root".to_owned(),
            title: self.name.clone(),
            source_id: self.id.clone(),
            poster_path: None,
            item_count: None,
            category: "cloud".to_owned(),
        }])
    }

    fn items(
        &self,
        _library_id: &str,
        page: i32,
        page_size: i32,
        query: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        self.list_dir(&self.root_id, &self.name, page, page_size, query)
    }

    fn children(
        &self,
        parent_id: &str,
        page: i32,
        page_size: i32,
        query: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        if let Some(catalog) = self.catalog() {
            let offset = ((page.max(1) - 1) as usize) * page_size.max(1) as usize;
            if let Some(paged) = catalog
                .children(
                    &self.id,
                    &self.watched(),
                    parent_id,
                    offset,
                    page_size.max(1) as usize,
                    query,
                )
                .map_err(MediaError::Other)?
            {
                return Ok(paged);
            }
        }
        let node = decode_node(parent_id)?;
        match node {
            Node::Dir { raw, name } => {
                self.list_dir(&raw, &name, page, page_size, query)
            }
            Node::File { .. } => Ok(Paged::empty(page, page_size)),
        }
    }

    fn search(&self, query: &str) -> Result<Vec<MediaItem>> {
        self.indexed_items(query, &[], 0, 200)
    }

    fn search_library(&self, library_id: &str, query: &str, page: i32, page_size: i32, _options: &ListQuery) -> Result<Paged<MediaItem>> {
        let Some(catalog) = self.catalog() else {
            return Ok(Paged::empty(page, page_size));
        };
        let lib = library_id
            .strip_prefix("catalog:")
            .unwrap_or(library_id)
            .parse::<i64>()
            .map_err(|_| MediaError::Other("媒体库编号无效".into()))?;
        let size = page_size.max(1) as usize;
        let offset = ((page.max(1) - 1) as usize) * size;
        let watched = self.watched();
        let mut items = catalog
            .items(&self.id, &watched, query, &[lib], offset, size + 1)
            .map_err(MediaError::Other)?;
        let more = items.len() > size;
        items.truncate(size);
        Ok(Paged {
            total: (offset + items.len()) as i64 + i64::from(more),
            items,
            page: page.max(1),
            page_size: page_size.max(1),
            has_more: None, next_cursor: None, meta: None,
        })
    }

    fn indexed_items(
        &self,
        query: &str,
        libraries: &[i64],
        offset: usize,
        limit: usize,
    ) -> Result<Vec<MediaItem>> {
        let Some(catalog) = self.catalog() else {
            return Ok(Vec::new());
        };
        catalog
            .items(&self.id, &self.watched(), query, libraries, offset, limit)
            .map_err(MediaError::Other)
    }

    fn versions(&self, item_id: &str) -> Result<Vec<ItemSource>> {
        let Some(brief) = self.catalog_brief(item_id) else {
            return Ok(Vec::new());
        };
        Ok(vec![ItemSource {
            item_id: brief.item_id,
            source_id: self.id.clone(),
            source_name: self.name.clone(),
            resolution: brief.resolution,
            progress: brief.progress,
            label: None,
            available: true,
        }])
    }

    fn detail(&self, item_id: &str) -> Result<MediaDetail> {
        if let Some(catalog) = self.catalog() {
            if let Some(detail) = catalog
                .detail(&self.id, &self.watched(), item_id)
                .map_err(MediaError::Other)?
            {
                return Ok(detail);
            }
        }
        let node = decode_node(item_id)?;
        let (name, kind, playable) = match node {
            Node::Dir { name, .. } => (name, MediaKind::Folder, false),
            Node::File { name, .. } => (name, MediaKind::Video, true),
        };
        let progress = self.progress.get(item_id);
        let cached = self.scrape.get(&self.id, item_id);
        Ok(MediaDetail {
            id: item_id.to_owned(),
            title: cached
                .and_then(|item| item.title.clone())
                .unwrap_or_else(|| clean_title(&name)),
            kind,
            season_number: None,
            episode_number: None,
            original_title: cached.and_then(|item| item.original_title.clone()),
            overview: cached.and_then(|item| item.overview.clone()),
            poster_path: cached
                .and_then(|item| item.poster.as_ref())
                .map(|_| format!("scrape/{}", encode_cache_id(item_id))),
            backdrop_path: None,
            logo_path: None,
            rating: cached.and_then(|item| item.rating),
            release_date: cached
                .and_then(|item| item.year)
                .map(|year| format!("{year}-01-01")),
            runtime_seconds: cached
                .and_then(|item| item.runtime_seconds)
                .or_else(|| (progress.duration > 0).then_some(progress.duration)),
            season_count: None,
            local_season_count: None,
            episode_count: None,
            local_episode_count: None,
            status: None,
            resolution: resolution_label(&name),
            audio_type: None,
            color_range: None,
            next_item_id: None,
            play_item_id: playable.then(|| item_id.to_owned()),
            single_child_id: None,
            parent_id: None,
            is_favorite: None,
            is_watched: (progress.duration > 0
                && progress.position * 100 >= progress.duration.saturating_mul(95))
            .then_some(true),
            tmdb_id: cached.and_then(|item| item.tmdb_id.clone()),
            imdb_id: cached.and_then(|item| item.imdb_id.clone()),
            genres: cached.map(|item| item.genres.clone()).unwrap_or_default(),
            series_id: None,
            series_name: None,
            season_name: None,
        })
    }

    fn records(&self) -> Result<Vec<PlayRecord>> {
        if let Some(catalog) = self.catalog() {
            return Ok(catalog.records(&self.id, self.watched()));
        }
        let mut out: Vec<PlayRecord> = self
            .progress
            .entries()
            .into_iter()
            .map(|(id, entry)| PlayRecord {
                title: entry.title.clone().unwrap_or_else(|| id.clone()),
                item_id: id,
                source_id: self.id.clone(),
                series_title: entry.series,
                parent_id: entry.parent,
                series_id: None,
                season_number: entry.season,
                episode_number: entry.episode,
                poster_path: entry.poster,
                backdrop_path: None,
                position_seconds: entry.position,
                duration_seconds: entry.duration,
                last_played: (entry.at > 0).then_some(entry.at as i64),
            })
            .collect();
        out.sort_by(|a, b| b.last_played.unwrap_or(0).cmp(&a.last_played.unwrap_or(0)));
        Ok(out)
    }

    fn report_progress(&self, item_id: &str, position: i64, duration: i64) -> Result<()> {
        let brief = self.catalog_brief(item_id);
        let key = brief.as_ref().map(|b| b.item_id.as_str()).unwrap_or(item_id);
        let title = brief
            .as_ref()
            .map(|b| b.title.clone())
            .or_else(|| decode_node(item_id).ok().map(|node| clean_title(node.name())));
        self.progress
            .put(key, position.max(0) as u64, duration.max(0) as u64, title);
        if let Some(brief) = brief.as_ref().filter(|brief| brief.legacy_id != key) {
            self.progress.remove(&brief.legacy_id);
        }
        Ok(())
    }

    fn remove_play_record(&self, item_id: &str) -> Result<()> {
        if let Some(catalog) = self.catalog() {
            for key in catalog.progress_keys(item_id) {
                self.progress.remove(&key);
            }
            return Ok(());
        }
        self.progress.remove(item_id);
        Ok(())
    }

    fn play_source(&self, item_id: &str) -> Result<PlaySource> {
        if let Some(brief) = self.catalog_brief(item_id) {
            let encoded = encode_file(&brief.raw, &brief.name);
            let mut play = self.playable(&encoded)?;
            let progress = self.progress.get_first(&[&brief.item_id, &brief.legacy_id]);
            play.item_id = brief.item_id;
            play.title = brief.title;
            play.position_seconds = progress.position;
            play.duration_seconds = if progress.duration > 0 {
                progress.duration
            } else {
                play.duration_seconds
            };
            return Ok(play);
        }
        self.playable(item_id)
    }

    fn media_info(&self, _item_id: &str) -> Result<MediaInfo> {
        Err(MediaError::Other("网盘源没有轨道信息".into()))
    }

    /// 详情页不预取直链：进详情不该触发一次取链请求。
    fn media_bundle(&self, _item_id: &str) -> Result<MediaBundle> {
        Ok(MediaBundle {
            info: None,
            play: None,
        })
    }

    fn image_source(&self, path: &str) -> Result<ImageSource> {
        if path.starts_with("syncobj:") {
            return self
                .art_source(path.to_owned())
                .ok_or_else(|| MediaError::Other("同步图片对象 ID 无效".into()));
        }
        if let Some(rest) = path.strip_prefix("catalog-still/") {
            if let Ok(asset) = rest.parse::<i64>() {
                if let Some(source) = self.catalog_still(asset) {
                    return Ok(source);
                }
                if let Some(source) = self.catalog_image(asset, false) {
                    return Ok(source);
                }
            }
            return Err(MediaError::Other("索引里没有这张图片".into()));
        }
        if let Some((asset, backdrop)) = art_asset(path) {
            if let Some(source) = self.catalog_image(asset, backdrop) {
                return Ok(source);
            }
            return Err(MediaError::Other("索引里没有这张图片".into()));
        }
        if let Some(encoded) = path.strip_prefix("scrape/") {
            let item_id = decode_cache_id(encoded)
                .ok_or_else(|| MediaError::Other("刮削海报路径无效".into()))?;
            let entry = self
                .scrape
                .get(&self.id, &item_id)
                .ok_or_else(|| MediaError::Other("刮削缓存里没有这张海报".into()))?;
            let poster = entry
                .poster
                .as_ref()
                .ok_or_else(|| MediaError::Other("这条没有本地海报".into()))?;
            let full = self.scrape.absolute_path(poster);
            return Ok(ImageSource {
                url: file_url(&full),
                headers: Vec::new(),
                proxy: String::new(),
                object_id: None,
            });
        }
        if !path.starts_with("http://") && !path.starts_with("https://") {
            return Err(MediaError::Other("网盘缩略图地址无效".into()));
        }
        Ok(ImageSource {
            url: path.to_owned(),
            headers: Vec::new(),
            proxy: self.proxy.clone(),
            object_id: None,
        })
    }
}

/// 条目的稳定 id：`f:` 文件 / `d:` 目录，中间是端口原始 id，最后是名字的
/// URL-safe Base64。名字带着走，详情页和进度记录不必再发一次列表请求。
enum Node {
    Dir { raw: String, name: String },
    File { raw: String, name: String },
}

impl Node {
    fn name(&self) -> &str {
        match self {
            Self::Dir { name, .. } | Self::File { name, .. } => name,
        }
    }
}

fn encode_dir(raw: &str, name: &str) -> String {
    format!("d:{raw}:{}", b64(name))
}

fn encode_file(raw: &str, name: &str) -> String {
    format!("f:{raw}:{}", b64(name))
}

fn decode_node(id: &str) -> Result<Node> {
    let mut parts = id.splitn(3, ':');
    let tag = parts.next().unwrap_or_default();
    let raw = parts.next().unwrap_or_default().trim();
    let name = parts
        .next()
        .map(|value| String::from_utf8_lossy(&b64_decode(value)).into_owned())
        .unwrap_or_default();
    if raw.is_empty() {
        return Err(MediaError::Other(format!("网盘条目 id 无效：{id}")));
    }
    match tag {
        "d" => Ok(Node::Dir {
            raw: raw.to_owned(),
            name,
        }),
        "f" => Ok(Node::File {
            raw: raw.to_owned(),
            name,
        }),
        _ => Err(MediaError::Other(format!("网盘条目 id 无效：{id}"))),
    }
}

fn b64(value: &str) -> String {
    base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(value.as_bytes())
}

fn b64_decode(value: &str) -> Vec<u8> {
    base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(value)
        .unwrap_or_default()
}

fn clean_title(name: &str) -> String {
    let stem = name.rsplit_once('.').map(|(stem, _)| stem).unwrap_or(name);
    let cleaned = crate::text::clean_title(stem);
    if cleaned.trim().is_empty() {
        stem.trim().to_owned()
    } else {
        cleaned
    }
}

fn year_of(name: &str) -> Option<i32> {
    crate::text::year_of(name)
}

fn resolution_label(name: &str) -> Option<String> {
    let lower = name.to_lowercase();
    if lower.contains("2160p") || lower.contains("4k") {
        Some("4K".to_owned())
    } else if lower.contains("1080p") {
        Some("1080p".to_owned())
    } else if lower.contains("720p") {
        Some("720p".to_owned())
    } else {
        None
    }
}

fn is_video(name: &str) -> bool {
    let Some((_, ext)) = name.rsplit_once('.') else {
        return false;
    };
    matches!(
        ext.to_ascii_lowercase().as_str(),
        "mkv"
            | "mp4"
            | "m4v"
            | "mov"
            | "avi"
            | "wmv"
            | "flv"
            | "webm"
            | "ts"
            | "m2ts"
            | "mts"
            | "tp"
            | "trp"
            | "iso"
            | "rmvb"
            | "rm"
            | "mpg"
            | "mpeg"
            | "3gp"
            | "ogv"
            | "divx"
            | "vob"
            | "asf"
            | "f4v"
    )
}

/// 工厂：`sources::create` 只加一条分支，网盘细节都在这个模块里。
pub fn create(config: &SourceConfig) -> Option<Box<dyn MediaSource>> {
    let kind = CloudKind::from_str(&config.kind)?;
    Some(Box::new(CloudSource::new(config, kind)))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ids_round_trip_with_chinese_names() {
        let id = encode_file("abc123", "流浪地球 (2019) 2160p.mkv");
        let Node::File { raw, name } = decode_node(&id).unwrap() else {
            panic!("应该是文件");
        };
        assert_eq!(raw, "abc123");
        assert_eq!(name, "流浪地球 (2019) 2160p.mkv");

        let id = encode_dir("cid9", "电影");
        let Node::Dir { raw, name } = decode_node(&id).unwrap() else {
            panic!("应该是目录");
        };
        assert_eq!(raw, "cid9");
        assert_eq!(name, "电影");
    }

    #[test]
    fn invalid_ids_are_rejected() {
        assert!(decode_node("").is_err());
        assert!(decode_node("x:1:2").is_err());
        assert!(decode_node("f::2").is_err());
    }

    #[test]
    fn video_extensions_are_case_insensitive() {
        assert!(is_video("a.MKV"));
        assert!(is_video("b.mp4"));
        assert!(is_video("c.m2ts"));
        assert!(!is_video("d.srt"));
        assert!(!is_video("noext"));
    }

    #[test]
    fn scan_session_reuses_client_and_limiter_across_pages() {
        use crate::cloud::quark::{Credential, Quark, QuarkEndpoints, QuarkOptions};
        use crate::cloud::test_http::{MockServer, Reply};

        let server = MockServer::start(vec![
            Reply::json(
                200,
                r#"{"status":200,"code":0,"data":{"list":[{"fid":"a","file_name":"film.nfo","file":true}]},"metadata":{"_total":2,"_page":1,"_size":1}}"#,
            ),
            Reply::json(
                200,
                r#"{"status":200,"code":0,"data":{"list":[{"fid":"b","file_name":"film.mkv","file":true}]},"metadata":{"_total":2,"_page":2,"_size":1}}"#,
            ),
        ]);
        let client = Quark::with_credential(
            Credential::parse("__puus=secret-cookie-value").unwrap(),
            QuarkOptions {
                endpoints: QuarkEndpoints {
                    uop: server.base().into(),
                    pan: server.base().into(),
                    drive: server.base().into(),
                },
                ..Default::default()
            },
        )
        .unwrap();
        let expected_limiter = client.http.limiter.clone();
        let session = CloudScanSession::test_new(CloudKind::Quark, "source", Client::Quark(client));
        assert_eq!(session.source_id(), "source");
        assert!(Arc::ptr_eq(&session.limiter(), &expected_limiter));
        let debug = format!("{session:?}");
        assert!(!debug.contains("secret-cookie-value"));

        let first = session.page("0", 0, 1, "name", false).unwrap();
        assert_eq!(first.nodes[0].kind, "nfo");
        let second = session.page("0", first.next.unwrap(), 1, "name", false).unwrap();
        assert_eq!(second.nodes[0].kind, "video");
        assert_eq!(server.requests().len(), 2);
        assert!(Arc::ptr_eq(&session.limiter(), &expected_limiter));
        assert!(server.requests().iter().all(|r| r.path.contains("/file/sort?")));
    }

    #[test]
    fn catalog_keeps_sidecars_and_follows_raw_cursor_without_resolving_video() {
        use crate::cloud::quark::{Credential, QuarkEndpoints};
        use crate::cloud::test_http::{MockServer, Reply};
        let server=MockServer::start(vec![
            Reply::json(200,r#"{"status":200,"code":0,"data":{"list":[{"fid":"a","file_name":"film.nfo","file":true}]}}"#),
            Reply::json(200,r#"{"status":200,"code":0,"data":{"list":[{"fid":"b","file_name":"film.mkv","file":true}]},"metadata":{"_total":2}}"#),
        ]);
        let client=Client::Quark(Quark::with_credential(Credential::parse("__puus=test").unwrap(),
            QuarkOptions { endpoints:QuarkEndpoints {drive:server.base().into(),pan:server.base().into(),
                uop:server.base().into()},..Default::default() }).unwrap());
        let first=read_catalog_page(&client,"source","0",0,1,"name",false).unwrap();
        assert_eq!(first.nodes[0].kind,"nfo");
        let second=read_catalog_page(&client,"source","0",first.next.unwrap(),1,"name",false).unwrap();
        assert_eq!(second.nodes[0].item_id,format!("source:{}",encode_file("b","film.mkv")));
        assert!(second.next.is_none());
        assert_eq!(server.requests().len(),2);
        assert!(server.requests().iter().all(|r|r.path.contains("/file/sort?")));
    }

    #[test]
    fn lists_folders_and_videos_then_play_uses_headers() {
        use crate::cloud::quark::{Credential, Quark, QuarkEndpoints, QuarkOptions};
        use crate::cloud::test_http::{MockServer, Reply};

        let dir = std::env::temp_dir().join(format!("dvplayer-cloud-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();

        let list = r#"{"status":200,"code":0,"message":"ok","data":{"list":[
            {"fid":"dir-1","pdir_fid":"0","file_name":"电影","file":false,"updated_at":1765000000000},
            {"fid":"file-1","pdir_fid":"0","file_name":"流浪地球2.2023.2160p.mkv","file":true,"size":123,"category":1,"format_type":"video/x-matroska","thumbnail":"https://thumb.quark.cn/x","updated_at":1765000000000},
            {"fid":"file-2","pdir_fid":"0","file_name":"说明.txt","file":true,"size":1,"category":0,"format_type":"text/plain","updated_at":1765000000000}
        ]},"metadata":{"_total":3,"_page":1,"_size":60}}"#;
        let link = r#"{"status":200,"code":0,"data":[{"fid":"file-1","download_url":"https://cdn.quark.cn/file?sign=abc"}]}"#;
        let server = MockServer::start(vec![
            Reply::json(200, list),
            Reply::json(200, list),
            Reply::json(200, link),
            Reply::json(200, link),
        ]);
        let options = QuarkOptions {
            endpoints: QuarkEndpoints {
                uop: server.base().to_owned(),
                pan: server.base().to_owned(),
                drive: server.base().to_owned(),
            },
            ..QuarkOptions::default()
        };
        let quark = Quark::with_credential(Credential::parse("__puus=old").unwrap(), options).unwrap();
        let source = CloudSource::test_new(CloudKind::Quark, Client::Quark(quark), dir.to_str().unwrap());

        let page = source.items("root", 1, 60, &ListQuery::default()).unwrap();
        assert_eq!(page.total, 3);
        assert_eq!(page.items.len(), 2, "非视频文件不该出现在列表里");
        assert_eq!(page.items[0].kind, MediaKind::Folder);
        assert_eq!(page.items[0].title, "电影");
        assert_eq!(page.items[1].kind, MediaKind::Video);
        assert_eq!(page.items[1].resolution.as_deref(), Some("4K"));
        assert_eq!(page.items[1].poster_path.as_deref(), Some("https://thumb.quark.cn/x"));

        // 文件夹能继续往下列。
        let children = source.children(&page.items[0].id, 1, 60, &ListQuery::default()).unwrap();
        assert_eq!(children.page, 1);

        // 点视频才取直链，请求头原样带上 Cookie / UA / Referer。
        let play = source.play_source(&page.items[1].id).unwrap();
        assert_eq!(play.url, "https://cdn.quark.cn/file?sign=abc");
        assert!(play.is_direct);
        assert!(play
            .headers
            .iter()
            .any(|header| header.name == "Cookie" && header.value.contains("__puus=old")));
        assert!(play.headers.iter().any(|header| header.name == "User-Agent"));
        assert!(play
            .headers
            .iter()
            .any(|header| header.name == "Referer" && header.value == "https://pan.quark.cn/"));

        // 进度只落本机。
        source.report_progress(&page.items[1].id, 30, 100).unwrap();
        let play = source.play_source(&page.items[1].id).unwrap();
        assert_eq!(play.position_seconds, 30);
        assert_eq!(source.records().unwrap().len(), 1);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn titles_and_years_come_from_file_names() {
        assert_eq!(clean_title("流浪地球2.2023.2160p.mkv"), "流浪地球2 2023");
        assert_eq!(year_of("流浪地球2.2023.2160p.mkv"), Some(2023));
        assert_eq!(resolution_label("a.2160p.mkv").as_deref(), Some("4K"));
    }

    /// M-3 回归：夸克每页硬上限 100，Paged.page_size 必须回报实际生效值，
    /// 否则 UI 按请求值算页数会少算。
    #[test]
    fn quark_page_size_is_clamped_to_the_effective_limit() {
        use crate::cloud::quark::{Credential, Quark, QuarkEndpoints, QuarkOptions};
        use crate::cloud::test_http::{MockServer, Reply};

        let dir = std::env::temp_dir().join(format!(
            "dvplayer-cloud-pagesize-{}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();

        let list = r#"{"status":200,"code":0,"message":"ok","data":{"list":[]},"metadata":{"_total":0,"_page":1,"_size":100}}"#;
        let server = MockServer::start(vec![Reply::json(200, list), Reply::json(200, list)]);
        let options = QuarkOptions {
            endpoints: QuarkEndpoints {
                uop: server.base().to_owned(),
                pan: server.base().to_owned(),
                drive: server.base().to_owned(),
            },
            ..QuarkOptions::default()
        };
        let quark =
            Quark::with_credential(Credential::parse("__puus=old").unwrap(), options).unwrap();
        let source =
            CloudSource::test_new(CloudKind::Quark, Client::Quark(quark), dir.to_str().unwrap());

        // 请求 500：夸克实际每页最多 100，page_size 与真实请求都要夹到 100。
        let page = source.items("root", 1, 500, &ListQuery::default()).unwrap();
        assert_eq!(page.page_size, 100);
        assert!(
            server.requests()[0].path.contains("_size=100"),
            "{}",
            server.requests()[0].path
        );

        // 请求小于上限时原样生效。
        let page = source.items("root", 1, 60, &ListQuery::default()).unwrap();
        assert_eq!(page.page_size, 60);
        assert!(server.requests()[1].path.contains("_size=60"));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn catalog_play_source_falls_back_to_legacy_progress_and_migrates_it() {
        use crate::cloud::quark::{Credential, Quark, QuarkEndpoints, QuarkOptions};
        use crate::cloud::test_http::{MockServer, Reply};
        use rusqlite::Connection;

        let dir = tempfile::tempdir().unwrap();
        let db = Connection::open(dir.path().join("cloud-library.sqlite3")).unwrap();
        db.execute_batch(
            "CREATE TABLE catalog_account(source TEXT PRIMARY KEY, owner TEXT NOT NULL);",
        )
        .unwrap();
        crate::catalog::init_schema_for_test(&db).unwrap();
        db.execute_batch(
            "INSERT INTO catalog_account VALUES('src','p115:hash');
             INSERT INTO library VALUES(1,'电影','auto',1,1,'[]');
             INSERT INTO root VALUES(1,1,'src','dro','{}');
             INSERT INTO asset VALUES(10,'src','f1','{\"name\":\"流浪地球 (2019) 2160p.mkv\"}');
             INSERT INTO member(root,asset,title,kind,season,episode,series,parent,poster,details,added,seen,missing,online)
             VALUES(1,10,'流浪地球','movie',NULL,NULL,NULL,'dro','','{}',5,5,0,0);",
        )
        .unwrap();

        let link = r#"{"status":200,"code":0,"data":[{"fid":"f1","download_url":"https://cdn.quark.cn/file?sign=abc"}]}"#;
        let server = MockServer::start(vec![Reply::json(200, link), Reply::json(200, link)]);
        let options = QuarkOptions {
            endpoints: QuarkEndpoints {
                uop: server.base().to_owned(),
                pan: server.base().to_owned(),
                drive: server.base().to_owned(),
            },
            ..QuarkOptions::default()
        };
        let quark =
            Quark::with_credential(Credential::parse("__puus=old").unwrap(), options).unwrap();
        let mut source = CloudSource::test_new(
            CloudKind::Quark,
            Client::Quark(quark),
            dir.path().to_str().unwrap(),
        );
        source.id = "src".to_owned();
        source.catalog_owner = Some("p115:hash".to_owned());

        let catalog = source.catalog().unwrap();
        let legacy = catalog
            .progress_keys("c:10")
            .into_iter()
            .find(|key| key.starts_with("f:"))
            .unwrap();
        source.progress.put(&legacy, 600, 7200, None);

        let play = source.play_source("c:10").unwrap();
        assert_eq!(play.item_id, "c:10");
        assert_eq!(play.position_seconds, 600);
        assert_eq!(play.duration_seconds, 7200);

        source.report_progress("c:10", 630, 7200).unwrap();
        assert_eq!(
            source
                .progress
                .entries()
                .into_iter()
                .map(|(key, _)| key)
                .collect::<Vec<_>>(),
            vec!["c:10".to_owned()]
        );
        let play = source.play_source("c:10").unwrap();
        assert_eq!(play.position_seconds, 630);
    }
}
